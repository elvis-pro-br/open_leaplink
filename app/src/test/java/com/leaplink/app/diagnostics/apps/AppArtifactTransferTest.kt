package com.leaplink.app.diagnostics.apps

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppArtifactTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val inventory = "{\"schema\":1,\"type\":\"leapos_app_inventory\",\"packages\":[]}".toByteArray()
    private val delivered = mutableListOf<Pair<String, ByteArray>>()
    private var accept = true
    private var running = true
    private val checkpoint get() = ArtifactCheckpointStore(File(temp.root, "state/checkpoint.json"))
    private fun source(name: String = "diagnostic.log", bytes: ByteArray = "diagnostic-content".toByteArray(),
                       pkg: String = "com.leapmotor.appcenter"): AppArtifact {
        val file = File(temp.root, name).apply { writeBytes(bytes) }
        return AppArtifact(pkg, 123, if (name.endsWith("apk")) "base_apk" else "install_companion", file)
    }
    private fun transfer(files: List<AppArtifact>, destination: String = "receiver-a",
                         sender: ((File, String, () -> Unit) -> Boolean)? = null,
                         recovered: CollectedArtifactIndex = CollectedArtifactIndex.EMPTY): AppArtifactTransfer =
        AppArtifactTransfer(files, inventory, File(temp.root, "cache"), checkpoint, destination,
            sender ?: { zip, _, check ->
                check()
                if (accept) ZipFile(zip).use { archive ->
                    archive.entries().asSequence().forEach { entry ->
                        delivered += entry.name to archive.getInputStream(entry).readBytes()
                    }
                }
                accept
            }, { if (!running) throw CollectionPaused() }, recoveredFiles = recovered)

    @Test fun apkAndOverTwentyMiBFilesOnlyAppearInTheSummaryWhileImagesStillUpload() {
        val apk = source("ignored.apk", "apk content stays local".toByteArray())
        val largeFile = source("huge.log").file
        RandomAccessFile(largeFile, "rw").use {
            it.setLength(com.leaplink.app.diagnostics.TelemetryAttachmentPolicy.MAX_FILE_BYTES + 1)
        }
        val large = AppArtifact("com.leapmotor.appcenter", 123, "diagnostic_text", largeFile)
        val imageBytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
        val image = source("face.jpg", imageBytes)
        val worker = transfer(listOf(apk, large, image))
        repeat(3) { assertEquals(ArtifactStep.SENT, worker.step()) }
        assertEquals(ArtifactStep.COMPLETE, worker.step())
        assertArrayEquals(imageBytes, delivered.single { it.first == "payload.bin" }.second)
        val metadata = Json.parseToJsonElement(delivered.first().second.toString(Charsets.UTF_8)).jsonObject
        val omitted = metadata.getValue("omittedArtifacts").jsonArray.map { it.jsonObject }
        assertEquals(setOf("ignored.apk", "huge.log"), omitted.map { it.getValue("name").jsonPrimitive.content }.toSet())
        assertEquals(large.size.toString(), omitted.single { it.getValue("name").jsonPrimitive.content == "huge.log" }
            .getValue("size").jsonPrimitive.content)
        assertTrue(omitted.all { it.getValue("contentCollected").jsonPrimitive.content == "false" })
        assertFalse(checkpoint.load("receiver-a").files.containsKey(apk.id))
        assertFalse(checkpoint.load("receiver-a").files.containsKey(large.id))
        assertTrue(apk.file.exists())
        assertEquals(large.size, largeFile.length())
    }

    @Test fun previousApkCheckpointIsDiscardedWithoutResumingItsPayload() {
        val apk = source("previous.apk")
        checkpoint.save(ArtifactCheckpoint(destination = "receiver-a",
            files = mapOf(apk.id to ArtifactProgress("a".repeat(64), nextPart = 1))))
        val worker = transfer(listOf(apk))
        assertEquals(ArtifactStep.SENT, worker.step())
        assertEquals(ArtifactStep.SENT, worker.step())
        assertEquals(ArtifactStep.COMPLETE, worker.step())
        assertEquals(listOf("inventory.json", "collection_status.json"), delivered.map { it.first })
        assertTrue(checkpoint.load("receiver-a").files.isEmpty())
        val status = Json.parseToJsonElement(delivered.last().second.toString(Charsets.UTF_8)).jsonObject
        assertEquals("false", status.getValue("allReadableArtifactsConfirmed").jsonPrimitive.content)
        assertEquals("true", status.getValue("allEligibleArtifactsConfirmed").jsonPrimitive.content)
    }

    @Test fun oversizedInventoryDetailsAreReducedToMetadataInsteadOfCreatingAnOversizedUpload() {
        val bytes = ("{\"packages\":[],\"note\":\"" +
            "x".repeat(com.leaplink.app.diagnostics.TelemetryAttachmentPolicy.MAX_FILE_BYTES.toInt()) + "\"}").toByteArray()
        var transmitted: ByteArray? = null
        val worker = AppArtifactTransfer(emptyList(), bytes, File(temp.root, "cache"), checkpoint, "receiver-a",
            send = { archive, _, _ ->
                ZipFile(archive).use { zip -> transmitted = zip.getInputStream(zip.getEntry("inventory.json")).readBytes() }
                true
            }, checkRunning = {})
        assertEquals(ArtifactStep.SENT, worker.step())
        assertTrue(requireNotNull(transmitted).size < 4096)
        val summary = Json.parseToJsonElement(requireNotNull(transmitted).toString(Charsets.UTF_8)).jsonObject
        assertEquals(bytes.size.toString(), summary.getValue("inventoryOriginalBytes").jsonPrimitive.content)
        assertEquals("true", summary.getValue("inventoryDetailsOmitted").jsonPrimitive.content)
    }

    @Test fun recoveredFilesDoNotUploadPayloadOrClaimServerAcknowledgement() {
        val file = source()
        val index = CollectedArtifactIndex.parse("${file.packageName}\t${file.versionCode}\t${sha256(file.file.readBytes())}\n")
        val worker = transfer(listOf(file), recovered = index)
        assertEquals(ArtifactStep.SENT, worker.step())
        assertEquals(ArtifactStep.SENT, worker.step())
        assertEquals(ArtifactStep.COMPLETE, worker.step())
        assertEquals(listOf("inventory.json", "collection_status.json"), delivered.map { it.first })
        assertEquals(0, checkpoint.load("receiver-a").files.getValue(file.id).nextPart)
        val status = Json.parseToJsonElement(delivered.last().second.toString(Charsets.UTF_8)).jsonObject
        assertEquals("false", status.getValue("allReadableArtifactsConfirmed").jsonPrimitive.content)
        assertEquals("true", status.getValue("allReadableArtifactsAvailable").jsonPrimitive.content)
        assertTrue(status.getValue("alreadyRecoveredArtifactIds").toString().contains(file.id))
    }

    @Test fun anUnknownFileIsStillTransferredWhenACollectionIndexExists() {
        val file = source()
        val index = CollectedArtifactIndex.parse("\t\t${sha256("different old content".toByteArray())}\n")
        val worker = transfer(listOf(file), recovered = index)
        assertEquals(ArtifactStep.SENT, worker.step())
        assertEquals(ArtifactStep.SENT, worker.step())
        assertTrue(delivered.any { it.first == "payload.bin" })
    }

    @Test fun recoveredContentRemainsSkippedAfterPathTimestampOrDestinationChanges() {
        val old = source("old.log")
        val index = CollectedArtifactIndex.parse("${old.packageName}\t123\t${sha256(old.file.readBytes())}\n")
        val moved = source("new.log").copy(modified = old.modified + 5_000)
        assertTrue(moved.file.setLastModified(moved.modified))
        val worker = transfer(listOf(moved), destination = "receiver-b", recovered = index)
        assertEquals(ArtifactStep.SENT, worker.step())
        assertEquals(ArtifactStep.SENT, worker.step())
        assertEquals(ArtifactStep.COMPLETE, worker.step())
        assertFalse(delivered.any { it.first == "payload.bin" })
    }

    @Test fun priorityIncludesLocalizedStoresSettingsAndResolvedOemPackages() {
        assertEquals(0, AppCollectionPriority.rank("com.leapmotor.appcenter", "应用中心"))
        assertEquals(0, AppCollectionPriority.rank("com.oem.catalog", "Loja"))
        assertEquals(0, AppCollectionPriority.rank("unknown.market", "应用", marketPackage = true))
        assertEquals(1, AppCollectionPriority.rank("com.oem.car", "Configurações"))
        assertEquals(1, AppCollectionPriority.rank("com.oem.car", "Car", settingsPackage = true))
        assertEquals(1, AppCollectionPriority.rank("com.leapmotor.permission", "OEM permissions"))
        assertEquals(1, AppCollectionPriority.rank("com.leapmotor.carcontrol", "Car Control"))
        assertEquals(3, AppCollectionPriority.rank("com.leapmotor.systemui", "Central"))
        assertEquals(4, AppCollectionPriority.rank("com.thirdparty.player", "Player"))
        for (pkg in listOf("com.spotify.music", "tunein.player", "com.fce.onlinemedia",
            "cn.manstep.phonemirrorBox", "com.neusoft.na.navigation")) {
            val media = AppCollectionPriority.rank(pkg, "")
            assertTrue(media > AppCollectionPriority.rank("com.leapmotor.carcontrol", ""))
            assertTrue(media < AppCollectionPriority.rank("com.leapmotor.systemui", ""))
        }
    }

    @Test fun inventoryAlwaysPrecedesPackagesAndConfirmedFilesAreNotSentAgain() {
        val files = listOf(source(), source("settings.xml", pkg = "com.android.settings"))
        val first = transfer(files)
        repeat(4) { assertEquals(ArtifactStep.SENT, first.step()) }
        assertEquals(ArtifactStep.COMPLETE, first.step())
        assertEquals("inventory.json", delivered.first().first)
        val manifests = delivered.filter { it.first == "manifest.json" }.map {
            Json.decodeFromString<AppChunkManifest>(it.second.toString(Charsets.UTF_8))
        }
        assertEquals(listOf("com.leapmotor.appcenter", "com.android.settings"), manifests.map { it.packageName })
        assertEquals("collection_status.json", delivered.last().first)
        val count = delivered.size
        assertEquals(ArtifactStep.COMPLETE, transfer(files).step())
        assertEquals(count, delivered.size)
        assertTrue(files.all { it.file.exists() })
        assertTrue(File(temp.root, "cache").listFiles()!!.isEmpty())
    }

    @Test fun resumesLargeTextAtNextAcknowledgedPartAndReconstructsExactBytes() {
        val data = ByteArray(AppArtifactTransfer.PART_BYTES + 83) { (it * 31).toByte() }
        val artifact = source(bytes = data)
        val first = transfer(listOf(artifact))
        assertEquals(ArtifactStep.SENT, first.step()) // inventory
        assertEquals(ArtifactStep.SENT, first.step()) // part zero
        assertEquals(1, checkpoint.load("receiver-a").files.getValue(artifact.id).nextPart)
        val resumed = transfer(listOf(artifact))
        assertEquals(ArtifactStep.SENT, resumed.step())
        assertEquals(ArtifactStep.SENT, resumed.step()) // status
        assertEquals(ArtifactStep.COMPLETE, resumed.step())
        val manifests = delivered.filter { it.first == "manifest.json" }.map {
            Json.decodeFromString<AppChunkManifest>(it.second.toString(Charsets.UTF_8))
        }
        assertEquals(listOf(0, 1), manifests.map { it.part })
        assertTrue(manifests.all { it.parts == 2 && it.sha256 == sha256(data) })
        val body = delivered.filter { it.first == "payload.bin" }.map { it.second }
        assertEquals(AppArtifactTransfer.PART_BYTES, body[0].size)
        assertEquals(83, body[1].size)
        assertArrayEquals(data, body[0] + body[1])
        body.forEachIndexed { index, part -> assertEquals(sha256(part), manifests[index].partSha256) }
    }

    @Test fun emitsExplicitWireDefaultsAndRealZipFixtureForPythonReceiver() {
        val bytes = ByteArray(AppArtifactTransfer.PART_BYTES + 13) { (it * 17).toByte() }
        val artifact = source(bytes = bytes)
        val fixture = System.getenv("LEAPOS_TRANSFER_FIXTURE_DIR")?.let { File(it).apply { mkdirs() } }
        fixture?.resolve("expected.bin")?.writeBytes(bytes)
        val sender = transfer(listOf(artifact), sender = { file, name, _ ->
            ZipFile(file).use { archive ->
                archive.getEntry("manifest.json")?.let { entry ->
                    val manifest = Json.parseToJsonElement(archive.getInputStream(entry).reader().readText()).jsonObject
                    assertEquals("1", manifest.getValue("schema").jsonPrimitive.content)
                    assertEquals("leapos_app_part", manifest.getValue("type").jsonPrimitive.content)
                }
            }
            fixture?.let { file.copyTo(File(it, name), overwrite = true) }
            true
        })
        repeat(4) { assertEquals(ArtifactStep.SENT, sender.step()) }
        assertEquals(ArtifactStep.COMPLETE, sender.step())
    }

    @Test fun newlyPrioritizedPolicyPrecedesResumedTextWithoutResendingAcknowledgedPart() {
        val artifact = source(bytes = ByteArray(AppArtifactTransfer.PART_BYTES + 5) { 7 })
        val old = transfer(listOf(artifact))
        old.step()
        old.step()
        val policy = source("basicwhitelist", "policy-content".toByteArray(), "__system_policy__")
        delivered.clear()
        val resumed = transfer(listOf(policy, artifact))
        assertEquals(ArtifactStep.SENT, resumed.step())
        assertEquals(ArtifactStep.SENT, resumed.step())
        val manifests = delivered.filter { it.first == "manifest.json" }.map {
            Json.decodeFromString<AppChunkManifest>(it.second.toString(Charsets.UTF_8))
        }
        assertEquals(listOf("__system_policy__", artifact.packageName), manifests.map { it.packageName })
        assertEquals(listOf(0, 1), manifests.map { it.part })
    }

    @Test fun rejectedPartRetainsOffsetAcrossRestart() {
        val artifact = source()
        val first = transfer(listOf(artifact))
        first.step()
        accept = false
        assertEquals(ArtifactStep.RETRY, first.step())
        assertEquals(0, checkpoint.load("receiver-a").files.getValue(artifact.id).nextPart)
        accept = true
        assertEquals(ArtifactStep.SENT, transfer(listOf(artifact)).step())
        assertEquals(1, checkpoint.load("receiver-a").files.getValue(artifact.id).nextPart)
    }

    @Test fun phoneReturnDuringUploadLeavesPartPendingAndDeletesTemporaryZip() {
        val artifact = source()
        transfer(listOf(artifact)).step()
        val paused = transfer(listOf(artifact), sender = { _, _, check -> running = false; check(); true })
        assertThrows(CollectionPaused::class.java) { paused.step() }
        assertEquals(0, checkpoint.load("receiver-a").files.getValue(artifact.id).nextPart)
        assertTrue(File(temp.root, "cache").listFiles()!!.isEmpty())
    }

    @Test fun changedOrRemovedTextDoesNotBlockOtherPackagesOrMixTwoVersions() {
        val stale = source()
        val good = source("settings.xml", pkg = "com.android.settings")
        val first = transfer(listOf(stale, good))
        first.step()
        stale.file.appendText("new version")
        assertEquals(ArtifactStep.SKIPPED, first.step())
        assertEquals(ArtifactStep.SENT, first.step())
        assertEquals(ArtifactStep.SENT, first.step())
        val status = Json.parseToJsonElement(delivered.last().second.toString(Charsets.UTF_8)).jsonObject
        assertEquals("false", status.getValue("allReadableArtifactsConfirmed").jsonPrimitive.content)
        val fresh = AppArtifact(stale.packageName, 124, stale.kind, stale.file)
        assertNotEquals(stale.id, fresh.id)
        assertEquals(ArtifactStep.SENT, transfer(listOf(fresh, good)).step())
        assertEquals(sha256(stale.file.readBytes()), checkpoint.load("receiver-a").files.getValue(fresh.id).sha256)
    }

    @Test fun newReceiverAndCorruptCheckpointNeverInheritPreviousAcknowledgements() {
        val artifact = source()
        val first = transfer(listOf(artifact))
        repeat(3) { first.step() }
        assertEquals(ArtifactStep.SENT, transfer(listOf(artifact), "receiver-b").step())
        File(temp.root, "state/checkpoint.json").writeText("incomplete JSON")
        assertEquals(ArtifactStep.SENT, transfer(listOf(artifact)).step())
        assertTrue(checkpoint.load("receiver-a").files.isEmpty())
    }

    @Test fun photoAndAndroidScriptUseExistingConfirmedResumableProtocol() {
        val photo = File(temp.root, "photo.jpg").apply { writeBytes(byteArrayOf(-1, -40, 1, 2, -1, -39)) }
        val script = File(temp.root, "init.leap.rc").apply { writeText("on boot\n    start adbd\n") }
        val artifacts = listOf(AppArtifact("com.oem.gallery", 60, "public_image", photo),
            AppArtifact("__android_research__", 0, "android_script_configuration", script))
        val fixture = System.getenv("LEAPOS_TRANSFER_FIXTURE_DIR")?.let { File(it, "new-types").apply { mkdirs() } }
        val upload = transfer(artifacts, sender = { zip, name, check ->
            check()
            fixture?.let { zip.copyTo(File(it, name), overwrite = true) }
            ZipFile(zip).use { archive ->
                val entry = archive.getEntry("manifest.json")
                if (entry != null) {
                    val manifest = Json.decodeFromString<AppChunkManifest>(archive.getInputStream(entry).reader().readText())
                    val original = artifacts.single { it.kind == manifest.kind }
                    assertEquals(original.id, manifest.artifactId)
                    assertEquals(sha256(original.file.readBytes()), manifest.sha256)
                }
            }
            true
        })
        repeat(4) { assertEquals(ArtifactStep.SENT, upload.step()) }
        assertEquals(ArtifactStep.COMPLETE, upload.step())
        assertEquals(ArtifactStep.COMPLETE, transfer(artifacts).step())
    }

    @Test fun checkpointFromFailedUploadContainsNoFileBodyAndScratchIsCleaned() {
        val artifact = source(bytes = "unique-payload-text".toByteArray())
        transfer(listOf(artifact)).step()
        val failure = transfer(listOf(artifact), sender = { _, _, _ -> throw java.io.IOException("offline") })
        assertThrows(java.io.IOException::class.java) { failure.step() }
        assertFalse(File(temp.root, "state/checkpoint.json").readText().contains("unique-payload-text"))
        assertTrue(File(temp.root, "cache").listFiles()!!.isEmpty())
    }

    @Test fun transportRequiresServerCommitAndPreservesHttpsCredentialsRedirectPolicy() {
        val archive = File(temp.root, "upload.zip").apply { writeBytes(byteArrayOf(80, 75, 3, 4)) }
        val body = ByteArrayOutputStream()
        var response = "<html>login</html>"
        var status = 200
        val connection = object : HttpURLConnection(URL("https://test.invalid/ingest")) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getOutputStream() = body
            override fun getResponseCode() = status
            override fun getInputStream() = response.byteInputStream()
        }
        val transport = AppArtifactTransport("https://test.invalid/ingest", "test-token", "car", { connection })
        assertFalse(transport.send(archive, "part.zip", {}))
        response = "{\"ok\":true,\"stored\":\"part.zip\",\"bytes\":99}"
        assertFalse(transport.send(archive, "part.zip", {}))
        response = "{\"ok\":true,\"stored\":\"part.zip\",\"bytes\":4}"
        assertTrue(transport.send(archive, "part.zip", {}))
        assertEquals("test-token", connection.getRequestProperty("X-Upload-Token"))
        assertEquals("part.zip", connection.getRequestProperty("X-Orig-Name"))
        assertFalse(connection.instanceFollowRedirects)
        status = 302
        assertFalse(transport.send(archive, "part.zip", {}))
        assertThrows(IllegalArgumentException::class.java) {
            AppArtifactTransport("http://test.invalid", "test-token", "car").send(archive, "x.zip", {})
        }
    }
}
