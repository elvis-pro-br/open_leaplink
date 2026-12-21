package com.leaplink.app.media

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Serve a capa atual em `content://<pacote>.albumart/art-<chave>.png`.
 *
 * O painel e a central do Android Automotive leem a capa só pelo link
 * (`METADATA_KEY_ALBUM_ART_URI`): a `car-media-common` do AOSP ignora o bitmap da
 * sessão de mídia ("Bitmaps are not supported because they slow down the binder"),
 * e o guia de mídia para carros pede um URI `content://`. Com só o bitmap, que era o
 * que o app mandava, o painel do C10 nunca mostrava a capa.
 *
 * Cada capa nova ganha um nome novo, para o painel não reaproveitar a anterior do
 * cache dele. Ficam no disco a atual e a anterior, para quem ainda estiver lendo a
 * anterior quando a música troca. Só leitura, e só arquivos com o nome que o
 * [publish] gera.
 */
class AlbumArtProvider : ContentProvider() {

    companion object {
        private const val DIRECTORY = "albumart"
        private const val KEPT_FILES = 2
        private val NAME = Regex("art-[0-9a-f]{1,8}\\.png")

        fun authority(context: Context): String = "${context.packageName}.albumart"

        internal fun fileName(key: Int): String = "art-${Integer.toHexString(key)}.png"

        internal fun isServedName(name: String?): Boolean = name != null && NAME.matches(name)

        /** Grava [bitmap] e devolve o link para a sessão de mídia, ou `null` se falhar. */
        fun publish(context: Context, bitmap: Bitmap, key: Int): Uri? = runCatching {
            val directory = File(context.cacheDir, DIRECTORY).apply { mkdirs() }
            val name = fileName(key)
            val target = File(directory, name)
            if (!target.exists()) {
                val partial = File(directory, "$name.tmp")
                partial.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                if (!partial.renameTo(target)) error("não renomeou $name")
            }
            target.setLastModified(System.currentTimeMillis())
            directory.listFiles()?.filter { it.name != name }?.sortedByDescending { it.lastModified() }
                ?.drop(KEPT_FILES - 1)?.forEach { it.delete() }
            Uri.Builder().scheme("content").authority(authority(context)).appendPath(name).build()
        }.getOrNull()

        /** Apaga as capas: a sessão voltou ao padrão e não há música. */
        fun clear(context: Context) {
            runCatching { File(context.cacheDir, DIRECTORY).listFiles()?.forEach { it.delete() } }
        }
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("a capa é só leitura")
        val name = uri.lastPathSegment
        if (uri.pathSegments.size != 1 || !isServedName(name)) throw FileNotFoundException(uri.toString())
        val directory = File(context?.cacheDir ?: throw FileNotFoundException(uri.toString()), DIRECTORY)
        val file = File(directory, name!!)
        if (!file.isFile) throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = if (isServedName(uri.lastPathSegment)) "image/png" else null

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0
}
