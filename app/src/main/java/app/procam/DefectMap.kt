package app.procam

import android.graphics.Bitmap

/**
 * A per-camera map of pixels that come out dark.
 *
 * Built from the still capture path and applied to the still capture path, in the same pixel space,
 * so a correction can never land on the wrong pixel because of a crop, a scale or a rotation
 * difference between the preview and the photo. Coordinates are normalised against the frame the
 * map was built from and scaled to whatever size the photo is decoded at.
 */
class DefectMap(
    /** Normalised x, y pairs of the pixels that came out dark in every calibration frame. */
    val points: FloatArray,
    val createdAt: Long,
    val fieldMean: Int,
    val fieldContrast: Int,
    /** How many pixels each calibration frame found on its own, for the report. */
    val perFrame: IntArray,
    /** Frame size the map was built from. */
    val srcW: Int,
    val srcH: Int
) {
    val count: Int get() = points.size / 2

    fun save(ctx: android.content.Context, lensId: String) {
        val sb = StringBuilder()
        sb.append(createdAt).append('|').append(fieldMean).append('|').append(fieldContrast).append('|')
            .append(srcW).append('x').append(srcH).append('|')
            .append(perFrame.joinToString(",")).append('|')
        for (i in points.indices) {
            if (i > 0) sb.append(' ')
            sb.append(String.format(java.util.Locale.US, "%.5f", points[i]))
        }
        ctx.getSharedPreferences("pc", android.content.Context.MODE_PRIVATE).edit()
            .putString("dmap_" + lensId, sb.toString()).apply()
    }

    companion object {
        fun load(ctx: android.content.Context, lensId: String): DefectMap? {
            val s = ctx.getSharedPreferences("pc", android.content.Context.MODE_PRIVATE).getString("dmap_" + lensId, null) ?: return null
            return try {
                val parts = s.split('|', limit = 6)
                val wh = parts[3].split('x')
                val nums = parts[5].trim().split(' ').filter { it.isNotEmpty() }.map { it.toFloat() }.toFloatArray()
                if (nums.size < 2) null else DefectMap(
                    nums, parts[0].toLong(), parts[1].toInt(), parts[2].toInt(),
                    parts[4].split(',').filter { it.isNotEmpty() }.map { it.toInt() }.toIntArray(),
                    wh[0].toInt(), wh[1].toInt()
                )
            } catch (_: Throwable) { null }
        }

        fun clear(ctx: android.content.Context, lensId: String) {
            ctx.getSharedPreferences("pc", android.content.Context.MODE_PRIVATE).edit().remove("dmap_" + lensId).apply()
        }

        /**
         * Finds the pixels that come out dark in EVERY calibration frame.
         *
         * A pixel qualifies when, in every frame, it sits well below the median of its 7x7
         * neighbourhood and that neighbourhood is bright. Requiring agreement across frames taken
         * with the framing changed between them is the repeatability check: a speck in the scene
         * moves and drops out, while a pixel that is dark because of the camera stays put.
         */
        fun build(frames: List<Bitmap>): DefectMap? {
            if (frames.isEmpty()) return null
            val w = frames[0].width
            val h = frames[0].height
            if (frames.any { it.width != w || it.height != h }) return null
            val n = frames.size
            val luma = Array(n) { ByteArray(w * h) }
            for (f in 0 until n) {
                val px = IntArray(w * h)
                frames[f].getPixels(px, 0, w, 0, 0, w, h)
                for (i in 0 until w * h) {
                    val c = px[i]
                    luma[f][i] = (((c shr 16 and 255) * 77 + (c shr 8 and 255) * 150 + (c and 255) * 29) shr 8).toByte()
                }
            }
            var sumMean = 0L
            var sumContrast = 0L
            for (f in 0 until n) {
                var s = 0L
                for (v in luma[f]) s += (v.toInt() and 255)
                sumMean += s / (w * h)
                var d = 0L
                for (y in 0 until h) {
                    val o = y * w
                    for (x in 1 until w) d += Math.abs((luma[f][o + x].toInt() and 255) - (luma[f][o + x - 1].toInt() and 255))
                }
                sumContrast += d / (w * h)
            }
            val perFrame = IntArray(n)
            val all = Array(n) { BooleanArray(w * h) }
            for (f in 0 until n) {
                val win = IntArray(49)
                for (y in 3 until h - 3) {
                    for (x in 3 until w - 3) {
                        val i = y * w + x
                        val v = luma[f][i].toInt() and 255
                        var k = 0
                        for (dy in -3..3) {
                            val b = (y + dy) * w + x
                            for (dx in -3..3) win[k++] = luma[f][b + dx].toInt() and 255
                        }
                        for (a in 0..24) {
                            var m = a
                            for (b2 in a + 1 until 49) if (win[b2] < win[m]) m = b2
                            val t = win[a]; win[a] = win[m]; win[m] = t
                        }
                        val med = win[24]
                        if (med >= 150 && med - v > 45) { all[f][i] = true; perFrame[f]++ }
                    }
                }
            }
            val out = ArrayList<Float>(256)
            for (i in 0 until w * h) {
                var every = true
                for (f in 0 until n) if (!all[f][i]) { every = false; break }
                if (every) { out.add((i % w).toFloat() / w); out.add((i / w).toFloat() / h) }
            }
            return DefectMap(out.toFloatArray(), System.currentTimeMillis(), (sumMean / n).toInt(),
                    (sumContrast / n).toInt(), perFrame, w, h)
        }
    }
}
