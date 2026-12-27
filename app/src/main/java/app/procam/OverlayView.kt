package app.procam

import android.content.Context
import android.graphics.*
import android.view.View

/** Draws grid, zebra, focus peaking and histogram on top of the preview. */
class OverlayView(context: Context) : View(context) {
    var showGrid = true
    var showZebra = false
    var showPeaking = false
    var showHistogram = true
    var showLetterbox = false
    /** Draws the exact rectangle the preview is drawn into - a visual check of the container. */
    var showBounds = true
    /**
     * The decoded code's box in window pixels. Set from the detector's own result points, mapped
     * through QrMap. Nothing here reaches the still capture: this is a view drawn over the preview.
     */
    var qrBox: RectF? = null

    private val gridPaint = Paint().apply { color = 0x88FFFFFF.toInt(); strokeWidth = 2f }
    private val boundsPaint = Paint().apply {
        color = 0xFFFFB300.toInt(); style = Paint.Style.STROKE; strokeWidth = 4f
    }
    private val histFill = Paint().apply { color = 0xCCFFFFFF.toInt(); style = Paint.Style.FILL }
    private val histBg = Paint().apply { color = 0x66000000 }
    private val bmpPaint = Paint().apply { isFilterBitmap = false }
    private val qrPaint = Paint().apply {
        color = 0xFFFFD60A.toInt()          // the yellow iOS uses for a recognised code
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
        isAntiAlias = true
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private var maskBmp: Bitmap? = null
    private var hist: IntArray? = null

    fun update(mask: Bitmap?, histogram: IntArray?) {
        maskBmp = mask
        hist = histogram
        postInvalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        maskBmp?.let { if (showZebra || showPeaking) c.drawBitmap(it, null, RectF(0f, 0f, w, h), bmpPaint) }
        if (showBounds) c.drawRect(2f, 2f, w - 2f, h - 2f, boundsPaint)
        if (showGrid) {
            for (i in 1..2) {
                c.drawLine(w * i / 3, 0f, w * i / 3, h, gridPaint)
                c.drawLine(0f, h * i / 3, w, h * i / 3, gridPaint)
            }
        }
        if (showLetterbox) {
            val bar = (h - w / 2.39f) / 2f
            if (bar > 0) { c.drawRect(0f, 0f, w, bar, histBg); c.drawRect(0f, h - bar, w, h, histBg) }
        }
        val hs = hist
        if (showHistogram && hs != null) {
            val bw = w * 0.32f
            val bh = h * 0.10f
            val left = 16f
            val top = 16f
            c.drawRect(left, top, left + bw, top + bh, histBg)
            var max = 1
            for (v in hs) if (v > max) max = v
            val step = bw / hs.size
            for (i in hs.indices) {
                val bar = bh * (hs[i].toFloat() / max)
                c.drawRect(left + i * step, top + bh - bar, left + (i + 1) * step, top + bh, histFill)
            }
        }
        qrBox?.let { b ->
            // Rounded frame round the code itself, radius scaled to the code so a small code gets
            // a small radius rather than a squashed square.
            val r = (minOf(b.width(), b.height()) * 0.12f).coerceIn(6f * resources.displayMetrics.density, 30f * resources.displayMetrics.density)
            c.drawRoundRect(b, r, r, qrPaint)
        }
    }
}

/** Luma analysis on a small bitmap grabbed from the preview (no extra camera stream needed). */
class Analyzer(val w: Int, val h: Int) {
    val frame: Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(w * h)
    private val luma = IntArray(w * h)
    val mask: Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    private val maskPixels = IntArray(w * h)
    val histogram = IntArray(64)
    var mean = 0f
    var clipFrac = 0f

    fun run(zebra: Boolean, peaking: Boolean) {
        frame.getPixels(pixels, 0, w, 0, 0, w, h)
        java.util.Arrays.fill(histogram, 0)
        for (i in pixels.indices) {
            val p = pixels[i]
            val y = (((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8
            luma[i] = y
            histogram[y shr 2]++
        }
        var sum = 0L; var clip = 0
        for (v in luma) { sum += v; if (v >= 250) clip++ }
        mean = sum.toFloat() / luma.size; clipFrac = clip.toFloat() / luma.size
        java.util.Arrays.fill(maskPixels, 0)
        if (zebra) {
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (luma[i] >= 242 && ((x + y) shr 2) and 1 == 0) maskPixels[i] = 0xCCFF3030.toInt()
            }
        }
        if (peaking) {
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                val g = Math.abs(luma[i + 1] - luma[i - 1]) + Math.abs(luma[i + w] - luma[i - w])
                if (g > 70) maskPixels[i] = 0xFF00FF66.toInt()
            }
        }
        mask.setPixels(maskPixels, 0, w, 0, 0, w, h)
    }
}
