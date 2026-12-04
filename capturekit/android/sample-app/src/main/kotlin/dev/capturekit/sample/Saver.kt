package dev.capturekit.sample

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * Saves a result where the user finds it: models and files in Downloads/RoomScan, videos in Movies/RoomScan (Android 10+,
 * through MediaStore: no storage permission). Returns where it went, as words for the user. Blocking: worker thread.
 * Older Android has no permission-free public folder: the caller shares the file instead.
 */
object Saver {
    private const val FOLDER = "RoomScan"

    fun canSave(): Boolean = Build.VERSION.SDK_INT >= 29

    /** [displayName] e.g. "Kitchen.glb". Throws [IOException] when the phone refuses. */
    fun save(ctx: Context, file: File, displayName: String, mime: String): String {
        if (!canSave()) throw IOException("Saving needs Android 10 or newer: use Share instead.")
        val video = mime.startsWith("video/")
        val collection: Uri = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val dir = (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_DOWNLOADS) + "/" + FOLDER
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safe(displayName))
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(collection, values) ?: throw IOException("The phone did not accept the file.")
        try {
            r.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 16) } } ?: throw IOException("The file could not be written.")
            r.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: IOException) {
            r.delete(uri, null, null)
            throw e
        }
        return "$dir/${safe(displayName)}"
    }

    /** A file name without characters other apps choke on. */
    fun safe(name: String): String = name.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().ifEmpty { "RoomScan" }
}
