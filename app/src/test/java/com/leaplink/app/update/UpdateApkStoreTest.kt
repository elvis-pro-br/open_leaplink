package com.leaplink.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class UpdateApkStoreTest {

    private fun cacheDir(name: String): File =
        Files.createTempDirectory(name).toFile()

    private fun stage(cache: File, fileName: String, bytes: Int = 16): File {
        val dir = UpdateApkStore.directory(cache)!!
        val file = File(dir, fileName)
        file.writeBytes(ByteArray(bytes))
        return file
    }

    @Test fun `the directory is created on first use`() {
        val cache = cacheDir("update-mkdir")
        val dir = UpdateApkStore.directory(cache)
        assertNotNull(dir)
        assertTrue(dir!!.isDirectory)
        assertEquals(UpdateApkStore.DIR_NAME, dir.name)
    }

    @Test fun `asking twice gives the same directory`() {
        val cache = cacheDir("update-mkdir-twice")
        assertEquals(UpdateApkStore.directory(cache), UpdateApkStore.directory(cache))
    }

    @Test fun `the file name carries the version code`() {
        val cache = cacheDir("update-name")
        // Um download interrompido de uma versao antiga nao pode ser
        // confundido com o atual.
        val a = UpdateApkStore.apkFile(cache, 2003070000L)!!
        val b = UpdateApkStore.apkFile(cache, 2003080000L)!!
        assertFalse(a.name == b.name)
        assertTrue(a.name.endsWith(UpdateApkStore.APK_SUFFIX))
    }

    @Test fun `deleting removes the staged installer`() {
        val cache = cacheDir("update-delete")
        val file = stage(cache, "leaplink-1.apk")
        assertTrue(file.exists())
        assertTrue(UpdateApkStore.delete(file))
        assertFalse(file.exists())
    }

    @Test fun `deleting something already gone is not a failure`() {
        // O caminho normal apaga ao fim da escrita na sessao; as varreduras de
        // reserva passam depois. A segunda nao pode reportar erro.
        val cache = cacheDir("update-delete-twice")
        val file = stage(cache, "leaplink-1.apk")
        assertTrue(UpdateApkStore.delete(file))
        assertTrue(UpdateApkStore.delete(file))
    }

    @Test fun `the sweep removes every leftover apk`() {
        val cache = cacheDir("update-sweep")
        stage(cache, "leaplink-1.apk")
        stage(cache, "leaplink-2.apk")
        stage(cache, "leaplink-3.APK")  // sufixo em maiuscula tambem
        assertEquals(3, UpdateApkStore.sweep(cache))
        assertEquals(0, UpdateApkStore.directory(cache)!!.listFiles()!!.size)
    }

    @Test fun `the sweep leaves anything that is not an apk`() {
        // Se um dia algo mais guardar estado aqui, a varredura nao o leva
        // junto por acidente.
        val cache = cacheDir("update-sweep-keep")
        stage(cache, "leaplink-1.apk")
        stage(cache, "update-state.json")
        assertEquals(1, UpdateApkStore.sweep(cache))
        assertEquals(
            listOf("update-state.json"),
            UpdateApkStore.directory(cache)!!.listFiles()!!.map { it.name },
        )
    }

    @Test fun `the sweep leaves subdirectories alone`() {
        val cache = cacheDir("update-sweep-subdir")
        val nested = File(UpdateApkStore.directory(cache)!!, "nested.apk")
        assertTrue(nested.mkdirs())
        assertEquals(0, UpdateApkStore.sweep(cache))
        assertTrue(nested.isDirectory)
    }

    @Test fun `sweeping is idempotent and costs nothing when there is nothing`() {
        // Roda em todo inicio de processo; o caso comum e o diretorio vazio.
        val cache = cacheDir("update-sweep-empty")
        UpdateApkStore.directory(cache)
        assertEquals(0, UpdateApkStore.sweep(cache))
        assertEquals(0, UpdateApkStore.sweep(cache))
    }

    @Test fun `sweeping a cache that never held an installer creates nothing`() {
        // A varredura de inicio nao deve criar o diretorio so para olhar
        // dentro dele.
        val cache = cacheDir("update-sweep-absent")
        assertEquals(0, UpdateApkStore.sweep(cache))
        assertFalse(File(cache, UpdateApkStore.DIR_NAME).exists())
    }
}
