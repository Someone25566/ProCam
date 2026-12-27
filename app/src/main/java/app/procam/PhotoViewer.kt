package app.procam

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Full-screen photo viewer in the style of the iPhone's.
 *
 * Black background, the photo fitted at first, pinch to zoom, drag to pan when zoomed, swipe left
 * and right between the recent shots, swipe down to dismiss, a top bar with back and share and a
 * bottom bar with delete and share. No other chrome.
 */
class PhotoViewer(
    private val act: Activity,
    private val uris: List<Uri>,
    startIndex: Int,
    private val decode: (Uri, Int) -> Bitmap?,
    private val onDelete: (Uri) -> Unit
) {
    private var index = startIndex.coerceIn(0, (uris.size - 1).coerceAtLeast(0))
    private val root = FrameLayout(act).apply { setBackgroundColor(Color.BLACK) }
    private val img = ImageView(act).apply { scaleType = ImageView.ScaleType.MATRIX }
    private val counter = TextView(act).apply {
        setTextColor(0xFFEEEEEE.toInt()); textSize = 12f
    }
    private val matrix = Matrix()
    private var base = Matrix()
    private var scale = 1f
    private var dialog: Dialog? = null
    private lateinit var shareBtn: TextView
    private lateinit var deleteBtn: TextView

    private val scaleDetector = ScaleGestureDetector(act, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val f = d.scaleFactor
            val target = (scale * f).coerceIn(1f, 6f)
            val real = target / scale
            scale = target
            matrix.postScale(real, real, d.focusX, d.focusY)
            clamp()
            img.imageMatrix = matrix
            return true
        }
    })

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f

    fun show() {
        val d = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog = d
        root.addView(img, FrameLayout.LayoutParams(-1, -1))
        root.addView(topBar(), FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(bottomBar(), FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        root.addView(counter, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(54) })
        img.setOnTouchListener { _, e -> onTouch(e) }
        d.setContentView(root)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        d.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        d.window?.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        load()
        d.show()
    }

    private fun topBar(): View {
        val bar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x66000000)
            setPadding(dp(10), dp(30), dp(10), dp(8))
        }
        val back = TextView(act).apply {
            text = "\u2190"
            setTextColor(Color.WHITE)
            textSize = 26f
            setPadding(dp(6), 0, dp(16), 0)
            setOnClickListener { dismiss() }
        }
        shareBtn = TextView(act).apply {
            text = "Share"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { share() }
        }
        bar.addView(back)
        bar.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(shareBtn)
        return bar
    }

    private fun bottomBar(): View {
        val bar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(0x66000000)
            setPadding(dp(10), dp(10), dp(10), dp(34))
        }
        deleteBtn = TextView(act).apply {
            text = "Delete"
            setTextColor(0xFFFF6B6B.toInt())
            textSize = 15f
            setPadding(dp(20), dp(6), dp(20), dp(6))
            setOnClickListener { deleteCurrent() }
        }
        val share2 = TextView(act).apply {
            text = "Share"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(20), dp(6), dp(20), dp(6))
            setOnClickListener { share() }
        }
        bar.addView(deleteBtn)
        bar.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(share2)
        return bar
    }

    private fun load() {
        if (uris.isEmpty()) { dismiss(); return }
        val b = decode(uris[index], 2048)
        if (b == null) { dismiss(); return }
        img.setImageBitmap(b)
        scale = 1f
        img.post {
            fitToView(b.width, b.height)
            img.imageMatrix = matrix
        }
        counter.text = "${index + 1} of ${uris.size}"
        counter.visibility = if (uris.size > 1) View.VISIBLE else View.GONE
    }

    private fun fitToView(iw: Int, ih: Int) {
        val vw = img.width.coerceAtLeast(1).toFloat()
        val vh = img.height.coerceAtLeast(1).toFloat()
        val s = minOf(vw / iw, vh / ih)
        matrix.reset()
        matrix.postScale(s, s)
        matrix.postTranslate((vw - iw * s) / 2f, (vh - ih * s) / 2f)
        base = Matrix(matrix)
    }

    private fun clamp() {
        val v = FloatArray(9)
        matrix.getValues(v)
        val tx = v[Matrix.MTRANS_X]
        val ty = v[Matrix.MTRANS_Y]
        val sc = v[Matrix.MSCALE_X]
        val dw = img.drawable?.intrinsicWidth?.times(sc) ?: 0f
        val dh = img.drawable?.intrinsicHeight?.times(sc) ?: 0f
        var dx = 0f
        var dy = 0f
        if (dw <= img.width) dx = (img.width - dw) / 2f - tx else {
            if (tx > 0) dx = -tx
            if (tx + dw < img.width) dx = img.width - (tx + dw)
        }
        if (dh <= img.height) dy = (img.height - dh) / 2f - ty else {
            if (ty > 0) dy = -ty
            if (ty + dh < img.height) dy = img.height - (ty + dh)
        }
        matrix.postTranslate(dx, dy)
    }

    private fun onTouch(e: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; lastX = e.x; lastY = e.y }
            MotionEvent.ACTION_MOVE -> {
                if (scale > 1.01f && !scaleDetector.isInProgress && e.pointerCount == 1) {
                    matrix.postTranslate(e.x - lastX, e.y - lastY)
                    clamp()
                    img.imageMatrix = matrix
                }
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP -> {
                val dx = e.x - downX
                val dy = e.y - downY
                if (scale <= 1.01f) {
                    if (dy > 140 && Math.abs(dy) > Math.abs(dx)) dismiss()
                    else if (Math.abs(dx) > 110 && Math.abs(dx) > Math.abs(dy)) {
                        if (dx < 0 && index < uris.size - 1) { index++; load() }
                        else if (dx > 0 && index > 0) { index--; load() }
                    }
                }
            }
        }
        return true
    }

    private fun share() {
        val uri = uris.getOrNull(index) ?: return
        try {
            act.startActivity(android.content.Intent(android.content.Intent.ACTION_SEND)
                .setType("image/*")
                .putExtra(android.content.Intent.EXTRA_STREAM, uri)
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Throwable) {}
    }

    private fun deleteCurrent() {
        val uri = uris.getOrNull(index) ?: return
        android.app.AlertDialog.Builder(act)
            .setTitle("Delete this photo?")
            .setPositiveButton("Delete") { _, _ ->
                onDelete(uri)
                if (uris.size <= 1) dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun dismiss() { dialog?.dismiss() }

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()
}
