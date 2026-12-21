package com.leaplink.app.audio

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.storage.StorageManager
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Explicit diagnostics capture, never telemetry. Off after every process restart. */
internal object CallAudioCapture {
    data class State(val enabled: Boolean = false, val stopping: Boolean = false, val message: String = "Gravação desligada.")
    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    @Volatile private var session: CallPcmRecording? = null

    fun savedTree(context: Context): Uri? = context.getSharedPreferences("call_recording", Context.MODE_PRIVATE)
        .getString("usb_tree", null)?.let(Uri::parse)

    fun saveTree(context: Context, uri: Uri) {
        check(!state.value.enabled && !state.value.stopping) { "Encerre a gravação antes de trocar o pendrive." }
        validateRemovable(context, uri)
        val resolver = context.contentResolver
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val previous = savedTree(context)
        context.getSharedPreferences("call_recording", Context.MODE_PRIVATE).edit().putString("usb_tree", uri.toString()).apply()
        if (previous != null && previous != uri) runCatching {
            resolver.releasePersistableUriPermission(previous, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        mutableState.value = State(message = "Pasta do pendrive selecionada.")
    }

    private fun validateRemovable(context: Context, uri: Uri) {
        require(uri.authority == "com.android.externalstorage.documents") { "Selecione uma pasta no pendrive pelo armazenamento externo." }
        val volume = DocumentsContract.getTreeDocumentId(uri).substringBefore(':')
        val manager = context.getSystemService(StorageManager::class.java)
        require(manager.storageVolumes.any { it.isRemovable && it.uuid.equals(volume, ignoreCase = true) }) {
            "A pasta selecionada precisa estar em um volume removível conectado."
        }
    }

    @Synchronized fun start(context: Context) {
        if (session != null || state.value.stopping) return
        val app = context.applicationContext
        val tree = savedTree(app) ?: error("Selecione a pasta do pendrive.")
        validateRemovable(app, tree)
        require(app.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }) {
            "Selecione novamente o pendrive para conceder acesso."
        }
        val resolver = app.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val prefix = "LeapLink_chamada_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date()) + "_" + UUID.randomUUID().toString().take(8)
        // The URI/provider is accessed only on the WAV worker, never by streaming threads.
        mutableState.value = State(enabled = true, message = "Aguardando áudio da chamada. Dois sentidos em WAV; envio após AEC, antes da codificação.")
        session = CallPcmRecording(open = { name ->
            val document = DocumentsContract.createDocument(resolver, parent, "audio/wav", "${prefix}_$name")
                ?: error("Não foi possível criar o WAV")
            val descriptor = resolver.openFileDescriptor(document, "rw") ?: error("Pendrive indisponível")
            val stream = ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
            try { stream.channel.position(0) } catch (error: Exception) { stream.close(); throw error }
            object : CallPcmRecording.WavTarget {
                override fun write(data: ByteArray) { stream.write(data) }
                override fun header(data: ByteArray) {
                    val position = stream.channel.position()
                    stream.channel.position(0); stream.write(data); stream.channel.force(false)
                    stream.channel.position(position)
                }
                override fun close() { stream.close() }
            }
        }, onFinished = { message -> synchronized(this) {
            session = null
            mutableState.value = State(message = message)
        } })
    }

    @Synchronized fun stop() {
        val current = session ?: return
        mutableState.value = State(stopping = true, message = "Finalizando os dois WAVs…")
        current.close()
    }
    fun received(rate: Int, channels: Int, data: ByteArray) {
        session?.offer(CallPcmRecording.Direction.RECEIVED, rate, channels, data)
    }
    fun sent(rate: Int, channels: Int, data: ByteArray) {
        session?.offer(CallPcmRecording.Direction.SENT, rate, channels, data)
    }
}
