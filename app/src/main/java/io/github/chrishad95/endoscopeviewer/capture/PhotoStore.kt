package io.github.chrishad95.endoscopeviewer.capture

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves JPG photos to Pictures/EndoscopeViewer/ through MediaStore, so they show up in the
 * gallery straight away.
 *
 * Android 10+ (API 29+): scoped storage, no storage permission needed.
 * Android 8–9 (API 26–28): apps can't choose a folder without WRITE_EXTERNAL_STORAGE, so the
 * manifest asks for it on those versions only (maxSdkVersion="28") and MainActivity requests it
 * before the first photo.
 */
class PhotoStore(context: Context) {

    private val resolver = context.applicationContext.contentResolver

    /**
     * Writes [jpeg] to a new file named endo_YYYYMMDD_HHMMSS.jpg and returns its MediaStore URI.
     * Runs on the IO dispatcher and is not cancellable, so leaving the screen mid-save never
     * leaves a half-written file behind.
     */
    suspend fun save(jpeg: ByteArray, takenAt: Long = System.currentTimeMillis()): Uri =
        withContext(Dispatchers.IO + NonCancellable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveScoped(jpeg, takenAt) else saveLegacy(jpeg, takenAt)
        }

    /** True if [uri] still exists (the user may have deleted the photo in the gallery). */
    suspend fun exists(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            resolver.query(uri, arrayOf(MediaStore.Images.Media._ID), null, null, null)?.use { it.count > 0 } ?: false
        } catch (e: Exception) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveScoped(jpeg: ByteArray, takenAt: Long): Uri {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, uniqueName(baseName(takenAt)) { nameTakenScoped(collection, it) })
            put(MediaStore.Images.Media.MIME_TYPE, MIME_JPEG)
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_DIR)
            put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
            // Hidden from other apps until the bytes are written.
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("The system refused to create the file.")
        try {
            resolver.openOutputStream(uri)?.use { it.write(jpeg) } ?: throw IOException("Couldn't open the new file.")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null) // don't leave a broken, hidden entry behind
            throw e
        }
    }

    /** Apps only see their own files here, which is enough to avoid clashing with our earlier photos. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun nameTakenScoped(collection: Uri, name: String): Boolean =
        resolver.query(
            collection,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.RELATIVE_PATH} = ?",
            arrayOf(name, RELATIVE_DIR),
            null,
        )?.use { it.count > 0 } ?: false

    @Suppress("DEPRECATION") // the only way to pick a folder before Android 10
    private fun saveLegacy(jpeg: ByteArray, takenAt: Long): Uri {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Couldn't create the folder $dir.")
        val file = File(dir, uniqueName(baseName(takenAt)) { File(dir, it).exists() })
        try {
            file.writeBytes(jpeg)
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DATA, file.absolutePath)
                put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Images.Media.MIME_TYPE, MIME_JPEG)
                put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
            }
            return resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("The system refused to add the photo to the gallery.")
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    private fun baseName(takenAt: Long) = "endo_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(takenAt))

    /** Two photos in the same second get _2, _3, ... instead of overwriting each other. */
    private inline fun uniqueName(base: String, taken: (String) -> Boolean): String {
        var name = "$base.jpg"
        var n = 2
        while (taken(name)) name = "${base}_${n++}.jpg"
        return name
    }

    private companion object {
        const val FOLDER = "EndoscopeViewer"
        const val MIME_JPEG = "image/jpeg"
        // MediaStore stores RELATIVE_PATH with a trailing slash; the query above must match that.
        val RELATIVE_DIR = "${Environment.DIRECTORY_PICTURES}/$FOLDER/"
    }
}
