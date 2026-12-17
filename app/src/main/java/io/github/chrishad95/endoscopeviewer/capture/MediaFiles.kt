package io.github.chrishad95.endoscopeviewer.capture

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves photos to Pictures/EndoscopeViewer/ and videos to Movies/EndoscopeViewer/ through
 * MediaStore, so they show up in the gallery straight away.
 *
 * Android 10+ (API 29+): scoped storage, no storage permission needed. New files are inserted
 * as "pending" (hidden from other apps) until they are complete.
 * Android 8–9 (API 26–28): apps can't choose a folder without WRITE_EXTERNAL_STORAGE, so the
 * manifest asks for it on those versions only (maxSdkVersion="28") and MainActivity requests it
 * before the first photo or video.
 */
class MediaFiles(context: Context) {

    private enum class Kind(val mime: String, val extension: String, val directory: String) {
        PHOTO("image/jpeg", "jpg", Environment.DIRECTORY_PICTURES),
        VIDEO("video/mp4", "mp4", Environment.DIRECTORY_MOVIES),
        ;

        /** MediaStore stores RELATIVE_PATH with a trailing slash; queries must match that. */
        val relativeDir get() = "$directory/$FOLDER/"

        @RequiresApi(Build.VERSION_CODES.Q)
        fun scopedCollection(): Uri = when (this) {
            PHOTO -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

        @Suppress("DEPRECATION")
        fun legacyCollection(): Uri = when (this) {
            PHOTO -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
    }

    /**
     * A file being written. [fileDescriptor] is open for reading and writing (MediaMuxer needs
     * that). Finish with [publish] or [discard].
     */
    class Pending internal constructor(
        internal val uri: Uri?,   // Android 10+: the pending MediaStore entry
        internal val file: File?, // Android 8–9: the file on disk, added to MediaStore on publish
        internal val takenAt: Long,
        private val pfd: ParcelFileDescriptor,
    ) {
        val fileDescriptor get() = pfd.fileDescriptor
        internal fun close() = runCatching { pfd.close() }
    }

    private val resolver = context.applicationContext.contentResolver

    /**
     * Writes [jpeg] to a new file named endo_YYYYMMDD_HHMMSS.jpg and returns its MediaStore URI.
     * Runs on the IO dispatcher and is not cancellable, so leaving the screen mid-save never
     * leaves a half-written file behind.
     */
    suspend fun savePhoto(jpeg: ByteArray, takenAt: Long = System.currentTimeMillis()): Uri =
        withContext(Dispatchers.IO + NonCancellable) {
            val pending = create(Kind.PHOTO, takenAt)
            try {
                // Not closed here: publish() closes the descriptor, which the stream doesn't own.
                FileOutputStream(pending.fileDescriptor).write(jpeg)
                publish(pending, Kind.PHOTO)
            } catch (e: Exception) {
                discard(pending)
                throw e
            }
        }

    /** Creates a new, still hidden endo_YYYYMMDD_HHMMSS.mp4 for the recorder to write into. */
    suspend fun createVideo(takenAt: Long = System.currentTimeMillis()): Pending =
        withContext(Dispatchers.IO) { create(Kind.VIDEO, takenAt) }

    /** Makes a finished video visible in the gallery and returns its URI. */
    suspend fun publishVideo(pending: Pending): Uri =
        withContext(Dispatchers.IO + NonCancellable) { publish(pending, Kind.VIDEO) }

    /** Deletes an unfinished file. */
    suspend fun discard(pending: Pending) = withContext(Dispatchers.IO + NonCancellable) {
        pending.close()
        runCatching {
            pending.uri?.let { resolver.delete(it, null, null) }
            pending.file?.delete()
        }
        Unit
    }

    /** True if [uri] still exists (the user may have deleted it in the gallery). */
    suspend fun exists(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.count > 0 } ?: false
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------ internals (IO thread)

    private fun create(kind: Kind, takenAt: Long): Pending =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) createScoped(kind, takenAt) else createLegacy(kind, takenAt)

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createScoped(kind: Kind, takenAt: Long): Pending {
        val collection = kind.scopedCollection()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueName(kind, takenAt) { nameTakenScoped(kind, collection, it) })
            put(MediaStore.MediaColumns.MIME_TYPE, kind.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, kind.relativeDir)
            put(MediaStore.MediaColumns.DATE_TAKEN, takenAt)
            // Hidden from other apps until the file is complete.
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("The system refused to create the file.")
        val pfd = try {
            resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Couldn't open the new file.")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return Pending(uri, null, takenAt, pfd)
    }

    /** Apps only see their own files here, which is enough to avoid clashing with our earlier ones. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun nameTakenScoped(kind: Kind, collection: Uri, name: String): Boolean =
        resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
            arrayOf(name, kind.relativeDir),
            null,
        )?.use { it.count > 0 } ?: false

    @Suppress("DEPRECATION") // the only way to pick a folder before Android 10
    private fun createLegacy(kind: Kind, takenAt: Long): Pending {
        val dir = File(Environment.getExternalStoragePublicDirectory(kind.directory), FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Couldn't create the folder $dir.")
        val file = File(dir, uniqueName(kind, takenAt) { File(dir, it).exists() })
        val pfd = ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
        )
        return Pending(null, file, takenAt, pfd)
    }

    @Suppress("DEPRECATION")
    private fun publish(p: Pending, kind: Kind): Uri {
        p.close()
        if (p.uri != null) {
            resolver.update(p.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return p.uri
        }
        val file = p.file!!
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DATA, file.absolutePath)
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, kind.mime)
            put(MediaStore.MediaColumns.DATE_TAKEN, p.takenAt)
        }
        return resolver.insert(kind.legacyCollection(), values)
            ?: throw IOException("The system refused to add the file to the gallery.")
    }

    private fun baseName(takenAt: Long) = "endo_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(takenAt))

    /** Two files in the same second get _2, _3, ... instead of overwriting each other. */
    private inline fun uniqueName(kind: Kind, takenAt: Long, taken: (String) -> Boolean): String {
        val base = baseName(takenAt)
        var name = "$base.${kind.extension}"
        var n = 2
        while (taken(name)) name = "${base}_${n++}.${kind.extension}"
        return name
    }

    private companion object {
        const val FOLDER = "EndoscopeViewer"
    }
}
