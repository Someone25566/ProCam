package app.procam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Post-capture still processing.
 *
 * The 0.7.0 version died with OutOfMemoryError on a real photo because it held the whole image
 * several times over: an ARGB int array for the source, three planes, the upscaled planes, an ARGB
 * int array for the output and the output bitmap. On a phone heap that is 300+ MB.
 *
 * Now the memory cost is fixed and small:
 *  - the source bitmap is read one row pair at a time and never converted to a whole-image array,
 *  - the pipeline streams finished rows out (Enhance.processToSink), so the upscale and the
 *    sharpening happen in strips and no full-size output buffer exists,
 *  - the output resolution is chosen from the device's own heap class and from the native budget
 *    the two bitmaps have to share, not from a fixed 24 MP.
 *
 * The fallback to the untouched camera JPEG is still there, but it is now the exception rather
 * than the normal path.
 */
object PhotoProcessor {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "photo-enhance") }

    data class Job(
        val jpeg: ByteArray,
        val stamp: String,
        val slot: Int,
        val returnUri: Uri?,
        val exifSource: ByteArray,
        /** Front camera: the preview is mirrored, so the saved photo is mirrored the same way. */
        val mirror: Boolean = false,
        /** Which camera took it, so its own dead-pixel map is used. */
        val lensId: String = "",
        /** The orientation written into the JPEG, needed to place the map on the stored pixels. */
        val exifRotation: Int = 0
    )

    fun submit(ctx: Context, job: Job, done: (String, Uri?) -> Unit) {
        exec.execute {
            val prefs = ctx.getSharedPreferences("pc", Context.MODE_PRIVATE)
            // When another app asked for a photo and named its destination, hand it over as the
            // camera produced it: the caller is waiting, and it asked for a photo, not a retouch.
            val on = prefs.getBoolean("enhance", true) && CaptureAnswer.shouldProcess(job.returnUri == null)
            val upscale = prefs.getFloat("upscale", 1.5f)
            val level = prefs.getInt("enhance_level", 1)
            val userCap = prefs.getInt("enhance_cap", 0)      // 0 = let the device decide
            val name = "PC_${job.stamp}${if (job.slot > 0) "_F" else ""}.jpg"
            var result = job.jpeg
            var note = ""
            if (on) {
                try {
                    val enhanced = process(ctx, job, upscale, level, userCap, prefs.getBoolean("hp", false))
                    if (enhanced != null) { result = enhanced; note = " enhanced" }
                    else note = " (left as shot)"
                } catch (t: Throwable) {
                    note = " (processing skipped: ${t.javaClass.simpleName})"
                }
            }
            val outBytes = try { copyExif(ctx, job.exifSource, result) } catch (t: Throwable) { result }
            try {
                val uri = if (job.returnUri != null) {
                    if (Media.writeTo(ctx, job.returnUri, outBytes)) job.returnUri else null
                } else {
                    val o = Media.open(ctx, name, "image/jpeg", false)
                    o.stream.use { it.write(outBytes) }
                    o.uri
                }
                done(if (job.returnUri != null) "Saved to the requesting app$note" else "Saved: $name$note", uri)
            } catch (t: Throwable) {
                done("Save failed: ${t.message}", null)
            }
        }
    }

    /** Runs the shipping pipeline over the camera JPEG. Null when the JPEG cannot be decoded. */
    private fun process(ctx: Context, job: Job, upscale: Float, level: Int, userCapMp: Int, highlightProtect: Boolean = false): ByteArray? {
        val jpeg = job.jpeg
        val mirror = job.mirror
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val maxHeap = Runtime.getRuntime().maxMemory()

        // Decode down only if the source alone would not leave room for the working planes.
        var sample = 1
        while ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) * 3 > maxHeap * 0.45 && sample < 8) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = sample
        }
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return null
        val w = bmp.width
        val h = bmp.height
        val srcPixels = w.toLong() * h

        // Budget: the source and the output bitmap both live in native memory. Leave headroom for
        // both, and never plan an output bigger than the heap can feed.
        val nativeBudget = minOf(220L * 1024 * 1024, maxHeap * 2)
        val capByNative = ((nativeBudget / 4) - srcPixels).coerceAtLeast(2_000_000L)
        val capByHeap = (maxHeap / 6).coerceAtLeast(2_000_000L)
        // 24 MP is the ceiling. Upscaling to 48 MP quadrupled the work for no visible gain and is
        // what made a shot feel slow; the pipeline itself measures 1.2 s at 12 MP on a desktop JVM.
        val cap = if (userCapMp > 0) minOf(userCapMp * 1_000_000L, minOf(capByNative, capByHeap))
                  else minOf(capByNative, capByHeap).coerceAtMost(24_000_000L)

        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val y = ByteArray(w * h)
        val u = ByteArray(cw * ch)
        val v = ByteArray(cw * ch)
        val row0 = IntArray(w)
        val row1 = IntArray(w)
        var yy = 0
        while (yy < h) {
            bmp.getPixels(row0, 0, w, 0, yy, w, 1)
            if (yy + 1 < h) bmp.getPixels(row1, 0, w, 0, yy + 1, w, 1) else System.arraycopy(row0, 0, row1, 0, w)
            if (mirror) { reverse(row0); reverse(row1) }
            Enhance.fromArgbRows(row0, row1, w, yy, h, y, u, v, cw)
            yy += 2
        }
        bmp.recycle()

        // Dead sensor pixels are corrected from the per-camera map before anything else touches
        // the luma, so the tone curve and the sharpener never amplify them.
        val dmap = if (job.lensId.isNotEmpty()) DefectMap.load(ctx, job.lensId) else null
        if (dmap != null && dmap.count > 0) {
            // Same pixel space as the map was built in: the decoded still, before anything else.
            try { DefectFix.apply(y, w, h, dmap) } catch (_: Throwable) {}
        }

        val s = Enhance.Settings.preset(level)
        // With highlight protection on, the capture is exposed lower, so the midtones are lifted
        // afterwards to keep a face from going muddy. The lift is deliberately modest: the point is
        // to hold the window, not to turn the shot into a different one.
        if (highlightProtect) {
            s.shadowLift = (s.shadowLift * 1.45f).coerceAtMost(0.55f)
            s.localContrast = (s.localContrast * 1.15f).coerceAtMost(0.7f)
            s.highlightRoll = (s.highlightRoll * 1.2f).coerceAtMost(0.85f)
        }
        s.scale = upscale
        s.maxPixels = cap.toInt()
        val wh = Enhance.plan(w, h, upscale, cap.toInt())
        val W = wh[0]
        val H = wh[1]
        val dst = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val row = IntArray(W)
        try {
            Enhance.processToSink(y, u, v, w, h, s) { yy2, argb ->
                System.arraycopy(argb, 0, row, 0, W)
                dst.setPixels(row, 0, W, 0, yy2, W, 1)
            }
            val bos = java.io.ByteArrayOutputStream(jpeg.size + (1 shl 20))
            dst.compress(Bitmap.CompressFormat.JPEG, 96, bos)
            return bos.toByteArray()
        } finally {
            dst.recycle()
        }
    }

    private fun reverse(a: IntArray) {
        var i = 0; var j = a.size - 1
        while (i < j) { val t = a[i]; a[i] = a[j]; a[j] = t; i++; j-- }
    }

    /** Copies the camera's EXIF block onto the processed bytes. */
    private fun copyExif(ctx: Context, original: ByteArray, processed: ByteArray): ByteArray {
        val a = File(ctx.cacheDir, "exif_src.jpg")
        val b = File(ctx.cacheDir, "exif_dst.jpg")
        return try {
            a.writeBytes(original)
            b.writeBytes(processed)
            val src = ExifInterface(a.absolutePath)
            val dst = ExifInterface(b.absolutePath)
            for (tag in TAGS) {
                val value = src.getAttribute(tag) ?: continue
                dst.setAttribute(tag, value)
            }
            dst.saveAttributes()
            b.readBytes()
        } finally {
            a.delete(); b.delete()
        }
    }

    private val TAGS = listOf(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH,
        "LensModel",
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF
    )

    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
}
