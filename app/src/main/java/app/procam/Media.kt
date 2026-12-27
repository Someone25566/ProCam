package app.procam

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.OutputStream

object Media {
    /** Where a new file went: the stream to write it, a label for the user, and its Uri. */
    data class Out(val stream: OutputStream, val label: String, val uri: Uri?)

    /** Opens an output stream for a new media file; returns stream + label + uri. */
    fun open(ctx: Context, name: String, mime: String, video: Boolean): Out {
        if (Build.VERSION.SDK_INT >= 29) {
            val rel = (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_DCIM) + "/ProCam"
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            }
            val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val uri = ctx.contentResolver.insert(base, cv) ?: error("MediaStore insert failed")
            return Out(ctx.contentResolver.openOutputStream(uri)!!, "$rel/$name", uri)
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_DCIM), "ProCam")
        dir.mkdirs()
        val f = File(dir, name)
        return Out(f.outputStream(), f.absolutePath, null)
    }

    /** Opens a non-media document (JSON sidecar) in Download/ProCam. */
    fun openDoc(ctx: Context, name: String): Out {
        if (Build.VERSION.SDK_INT >= 29) {
            val rel = Environment.DIRECTORY_DOWNLOADS + "/ProCam"
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("MediaStore insert failed")
            return Out(ctx.contentResolver.openOutputStream(uri)!!, "$rel/$name", uri)
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ProCam")
        dir.mkdirs()
        val f = File(dir, name)
        return Out(f.outputStream(), f.absolutePath, null)
    }

    /** Writes bytes to a Uri a caller handed us (ACTION_IMAGE_CAPTURE and friends). */
    fun writeTo(ctx: Context, uri: Uri, bytes: ByteArray): Boolean = try {
        ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } != null
    } catch (e: Exception) { false }

    /** Thumbnail for the last-shot chip. */
    fun thumbnail(ctx: Context, uri: Uri, size: Int): android.graphics.Bitmap? = try {
        if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(uri, android.util.Size(size, size), null)
        else {
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 }
            ctx.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
        }
    } catch (e: Exception) { null }
}
