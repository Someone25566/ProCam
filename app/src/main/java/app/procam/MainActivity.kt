package app.procam

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PointF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.app.AlertDialog
import android.content.Intent
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.*
import android.widget.*
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraController.Listener {
    private enum class Param { ISO, SHUTTER, FOCUS, EV }

    // Every colour the UI uses comes from the theme, so a skin change never touches the layout.
    private var themeIdx = Themes.DEFAULT_THEME
    private var accentIdx = Themes.DEFAULT_ACCENT
    private var t = Themes.forIndex(Themes.DEFAULT_THEME, Themes.ACCENTS[Themes.DEFAULT_ACCENT])
    private val AMBER get() = t.accent
    private val PANEL get() = t.panel
    private val CHIP get() = t.chip
    private val TEXT get() = t.text
    private val DIM get() = t.dim
    private val ONACCENT get() = t.onAccent
    private val ROW get() = t.row
    private val STROKE get() = t.stroke

    private fun loadTheme() {
        themeIdx = prefs.getInt("theme", Themes.DEFAULT_THEME).coerceIn(0, Themes.PRESETS.size - 1)
        accentIdx = prefs.getInt("accentIdx", Themes.DEFAULT_ACCENT).coerceIn(0, Themes.ACCENTS.size - 1)
        t = Themes.forIndex(themeIdx, Themes.ACCENTS[accentIdx])
    }

    private lateinit var root: FrameLayout
    private lateinit var holder: FrameLayout
    private lateinit var previewBox: FrameLayout
    private lateinit var texture: TextureView
    private lateinit var overlay: OverlayView
    private lateinit var slider: SeekBar
    private lateinit var sliderLabel: TextView
    private lateinit var status: TextView
    private lateinit var shutter: Button
    private lateinit var lensBtn: Button
    private lateinit var typeBtn: Button
    private lateinit var autoAdjBtn: Button
    private lateinit var manualPanel: LinearLayout
    private var capsInfo = ""
    private var diag = ""
    private lateinit var lensRow: LinearLayout
    private lateinit var hud: TextView
    private val anThread = android.os.HandlerThread("analysis").also { it.start() }
    private val anHandler = Handler(anThread.looper)
    @Volatile private var anBusy = false
    private lateinit var ble: BleFlash
    private lateinit var screenFlash: View
    private var pendingBle: (() -> Unit)? = null
    private lateinit var wbBtn: Button
    private lateinit var flashBtn: Button
    private lateinit var timerBtn: Button
    private lateinit var modeScroll: HorizontalScrollView
    private lateinit var lensScroll: HorizontalScrollView
    private lateinit var settingsPage: FrameLayout
    private lateinit var settingsList: LinearLayout
    private lateinit var prefs: SharedPreferences
    private var timerSec = 0
    private var genFps = 0
    private var genBusy = false
    private lateinit var modeViews: Map<CamMode, TextView>
    private val ui = Handler(Looper.getMainLooper())

    // ---- QR / barcode reading. Reads a bitmap grabbed from the preview and draws on the overlay;
    // it never touches the still capture path.
    private var qrOn = true
    private var qrBusy = false
    private var qrDeep = false
    private var qrFrameBmp: android.graphics.Bitmap? = null
    private var qrMisses = 0
    private var qrShown = ""
    private var qrShownUrl = false
    private val qrRecent = ArrayDeque<String>()
    private var qrBoxUsed: android.graphics.RectF? = null
    private lateinit var qrPill: TextView
    private lateinit var bottomStackView: LinearLayout
    private var cam: CameraController? = null
    private var cam2: CameraController? = null
    private var texture2: TextureView? = null
    private var orientationTracker: OrientationTracker? = null
    private lateinit var thumbBtn: ImageView
    private lateinit var procBar: android.widget.ProgressBar
    private lateinit var procLabel: TextView
    private lateinit var captureFlash: View
    private lateinit var procHolder: LinearLayout
    private var shutterSound: android.media.MediaActionSound? = null
    private lateinit var lockChip: TextView
    private lateinit var brightBox: LinearLayout
    private lateinit var brightLabel: TextView
    private lateinit var brightBar: SeekBar
    private var gesture: android.view.GestureDetector? = null
    private var evMin = 0
    private var evMax = 0
    private var lastPhotoUri: android.net.Uri? = null
    private var returnUri: android.net.Uri? = null
    private var captureIntent = false
    private var videoIntent = false
    private var dualOn = false
    private var dualSupported = false
    private var torchOn = false
    private var previewInfo = "preview: not measured yet"
    private var lastDerivedRot = 0
    private var lastFinalRot = 0
    private var analyzer: Analyzer? = null
    private var selected = Param.EV
    private var surface: SurfaceTexture? = null
    private lateinit var scale: ScaleGestureDetector
    private val wbModes = listOf(
        "AWB" to CaptureRequest.CONTROL_AWB_MODE_AUTO,
        "Daylight" to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
        "Cloudy" to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
        "Tungsten" to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
        "Fluor." to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
        "Shade" to CaptureRequest.CONTROL_AWB_MODE_SHADE
    )
    private var wbIdx = 0
    private val meterNames = listOf("Average", "Center", "Spot")
    private var currentMode = CamMode.AUTO
    private var manualOn = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = getSharedPreferences("pc", Context.MODE_PRIVATE)
        loadTheme()
        // The rotation offset used to be the only way to correct a wrong derived angle, which is
        // fixed now. A value saved back then would be added on top of a correct angle and leave the
        // preview upside down, so it is cleared once on the first run of this version.
        if (!prefs.getBoolean("rotmig1", false)) {
            prefs.edit().putInt("rot_offset", 0).putBoolean("rotmig1", true).apply()
        }
        // The angle is now derived from what the surface actually draws, so any offset saved while
        // chasing the old bug is cleared once more.
        if (!prefs.getBoolean("rotmig2", false)) {
            prefs.edit().putInt("rot_offset", 0).putBoolean("rotmig2", true).apply()
        }
        ble = BleFlash(this) { m -> runOnUiThread { msg(m) } }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        readLaunchIntent(intent)
        orientationTracker = OrientationTracker(this)
        buildUi()
    }

    /**
     * Other apps and the system can ask us for a camera. IMAGE_CAPTURE wants one photo written to
     * the Uri it supplies; VIDEO_CAPTURE wants a clip. STILL_IMAGE_CAMERA is the "just open the
     * camera" action the system uses for lock-screen and quick-launch shortcuts.
     */
    private fun readLaunchIntent(i: android.content.Intent?) {
        if (i == null) return
        when (i.action) {
            android.provider.MediaStore.ACTION_IMAGE_CAPTURE -> {
                captureIntent = true
                returnUri = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(android.provider.MediaStore.EXTRA_OUTPUT, android.net.Uri::class.java)
                             else @Suppress("DEPRECATION") i.getParcelableExtra(android.provider.MediaStore.EXTRA_OUTPUT)
            }
            android.provider.MediaStore.ACTION_VIDEO_CAPTURE -> { videoIntent = true }
            android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE -> {
                // launched above the lock screen: show, shoot, but keep the file private
                if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true) else window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(color: Int, r: Int = 20) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    private fun chip(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 11f
        setTextColor(TEXT); background = round(CHIP)
        setPadding(dp(9), 0, dp(9), 0); minimumWidth = 0; minWidth = 0; minHeight = 0; minimumHeight = 0
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
        setOnClickListener { onClick() }
    }
    private fun setOn(b: Button, on: Boolean) { b.background = round(if (on) AMBER else CHIP); b.setTextColor(if (on) ONACCENT else TEXT) }

    private fun hscroll(vararg v: View): HorizontalScrollView {
        val ll = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        v.forEach { ll.addView(it) }
        return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(ll) }
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(t.bg) }
        // No intermediate container: the preview and its overlay are children of the window itself,
        // so there is no box of its own that can be measured smaller than the window.
        holder = root
        texture = TextureView(this)
        overlay = OverlayView(this)
        // The preview lives in a full-window box that clips it. The TextureView inside is laid out
        // at the buffer's own aspect and rotated as a view, so the buffer is never stretched and
        // the result is a plain centre crop. The box carries the selfie mirror, because a mirror
        // has to be in screen space, not in the rotated view's space.
        previewBox = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
        }
        previewBox.addView(texture, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        holder.addView(previewBox, FrameLayout.LayoutParams(-1, -1))
        holder.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        lockChip = TextView(this).apply {
            text = "LOCKED"
            textSize = 11f
            setTextColor(t.onAccent)
            setBackgroundColor(t.accent)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            visibility = View.GONE
            setOnClickListener { toggleLock() }
        }
        holder.addView(lockChip, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            topMargin = dp(150); leftMargin = dp(10)
        })
        // Brightness, opened by a long press on the preview.
        brightBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }
        brightLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f }
        brightBar = SeekBar(this).apply { max = 1000 }
        brightBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, user: Boolean) {
                if (!user) return
                val c = cam ?: return
                c.manual.evIndex = evMin + ((evMax - evMin) * p / 1000f).toInt()
                brightLabel.text = "Brightness " + String.format("%+.1f", c.manual.evIndex * c.evStep())
                c.applyRepeating()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        val autoBtn = Button(this).apply {
            text = "Auto"
            isAllCaps = false
            textSize = 12f
            setTextColor(t.accent)
            setOnClickListener {
                cam?.let { c -> c.manual.evIndex = 0; c.applyRepeating(); brightBar.progress = 500
                    brightLabel.text = "Brightness +0.0" }
            }
        }
        brightBox.addView(brightLabel)
        brightBox.addView(brightBar)
        brightBox.addView(autoBtn)
        holder.addView(brightBox, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            leftMargin = dp(30); rightMargin = dp(30); bottomMargin = dp(220)
        })
        captureFlash = View(this).apply {
            setBackgroundColor(Color.WHITE)
            alpha = 0f
            isClickable = false
            isFocusable = false
        }
        holder.addView(captureFlash, FrameLayout.LayoutParams(-1, -1))
        val procBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(t.topBar)
            setPadding(dp(8), dp(4), dp(10), dp(4))
        }
        procBar = android.widget.ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(AMBER)
        }
        procBox.addView(procBar, LinearLayout.LayoutParams(dp(20), dp(20)))
        procLabel = TextView(this).apply {
            text = "Processing"
            setTextColor(TEXT)
            textSize = 12f
            setPadding(dp(8), 0, 0, 0)
        }
        procBox.addView(procLabel)
        procHolder = procBox
        holder.addView(procBox, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(12); bottomMargin = dp(150)
        })

        // Top bar
        autoAdjBtn = chip("Auto adjust: off") { toggleAutoAdjust() }
        flashBtn = chip("Flash: off") { cycleFlash() }
        timerBtn = chip("Timer: off") { timerSec = when (timerSec) { 0 -> 3; 3 -> 10; else -> 0 }; timerBtn.text = "Timer: " + if (timerSec == 0) "off" else "${timerSec}s"; prefs.edit().putInt("timer", timerSec).apply() }
        val gear = chip("Settings") { renderSettings(); settingsPage.visibility = View.VISIBLE }
        status = TextView(this).apply { setTextColor(AMBER); textSize = 11f; maxLines = 2; setPadding(dp(10), 0, dp(10), 0) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(t.topBar) }
        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(28), dp(8), 0) }
        topRow.addView(autoAdjBtn)
        topRow.addView(flashBtn)
        topRow.addView(timerBtn)
        topRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        topRow.addView(gear)
        lensRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        lensScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(lensRow)
            setPadding(dp(4), 0, dp(14), 0)
            clipToPadding = false
        }
        top.addView(topRow); top.addView(lensScroll); top.addView(status)

        // Manual panel
        sliderLabel = TextView(this).apply { setTextColor(TEXT); textSize = 14f; setPadding(dp(12), dp(4), 0, 0) }
        slider = SeekBar(this).apply { max = 1000 }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) onSlider(p / 1000f) }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        wbBtn = chip("WB AWB") { cycleWb() }
        manualPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(PANEL); setPadding(dp(6), dp(4), dp(6), dp(4)); visibility = View.GONE }
        manualPanel.addView(sliderLabel); manualPanel.addView(slider)
        manualPanel.addView(hscroll(
            chip("ISO") { select(Param.ISO) }, chip("Shutter") { select(Param.SHUTTER) },
            chip("Focus") { select(Param.FOCUS) }, chip("EV") { select(Param.EV) }, wbBtn,
            chip("AF reset") { cam?.manual?.focusDiopter = null; cam?.manual?.tapAf = null; cam?.applyRepeating(); select(selected) }
        ))

        hud = TextView(this).apply { setTextColor(TEXT); textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE; setShadowLayer(4f, 0f, 0f, Color.BLACK); setPadding(dp(8), dp(4), dp(8), 0); gravity = Gravity.END }
        holder.addView(hud, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(150); rightMargin = dp(6)
        })
        // Zoom quick chips (over preview)
        val zoomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for (z in listOf(1f, 2f, 3f, 5f)) zoomRow.addView(chip(if (z == 1f) "1x" else "${z.toInt()}x") { cam?.let { c -> c.manual.zoom = z.coerceIn(1f, c.maxZoom()); c.applyRepeating(); msg("Zoom " + String.format("%.1fx", c.manual.zoom)) } })
        // zoomRow is added to the bottom stack below, so it never covers the preview centre

        // Last shot: the usual thumbnail in the corner of the preview, tap to open it
        thumbBtn = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = round(ROW, 10)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            setOnClickListener { openRecent() }
        }
        thumbBtn.layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply { setMargins(dp(4), 0, dp(4), 0) }

        // Second camera preview, only added when the phone supports two at once
        texture2 = TextureView(this).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { cam2?.open(st) }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { cam2?.close(); return true }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
            visibility = View.GONE
        }
        // below the top bar, otherwise the bar covers it
        holder.addView(texture2, FrameLayout.LayoutParams(dp(110), dp(146), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(150); rightMargin = dp(8)
        })

        // Settings page
        settingsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(24)) }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(32), dp(16), dp(8)) }
        head.addView(TextView(this).apply { text = "Settings"; textSize = 22f; setTextColor(TEXT) }, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(chip("Close") { settingsPage.visibility = View.GONE })
        val sv = ScrollView(this).apply { addView(settingsList) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(head); col.addView(sv)
        settingsPage = FrameLayout(this).apply { setBackgroundColor(t.settingsBg); visibility = View.GONE; isClickable = true; addView(col) }

        // Mode carousel
        val mv = LinkedHashMap<CamMode, TextView>()
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        for (m in CamMode.values()) {
            val t = TextView(this).apply {
                text = m.label.uppercase(); textSize = 11.5f; setTextColor(DIM); setPadding(dp(9), dp(8), dp(9), dp(8))
                setOnClickListener { selectMode(m) }
            }
            mv[m] = t; modeRow.addView(t)
        }
        modeViews = mv
        modeScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(modeRow) }

        // Bottom row: lens | shutter | photo/video
        lensBtn = chip("Lens") { pickLens() }
        typeBtn = chip("PHOTO") { toggleType() }
        shutter = Button(this).apply {
            text = ""; background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(5), 0xFF444444.toInt()) }
            setOnClickListener { onShutter() }
        }
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(8), dp(6), dp(8), dp(14)) }
        bottom.addView(thumbBtn)
        bottom.addView(lensBtn, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(6), 0, dp(6), 0) })
        bottom.addView(shutter, LinearLayout.LayoutParams(dp(72), dp(72)).apply { setMargins(dp(10), 0, dp(10), 0) })
        bottom.addView(typeBtn, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(6), 0, dp(6), 0) })

        val bottomBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(t.bottomBar) }
        bottomBox.addView(manualPanel); bottomBox.addView(modeScroll); bottomBox.addView(bottom)
        bottomStackView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bottomStackView.addView(zoomRow)
        bottomStackView.addView(bottomBox)

        // The preview is the whole window; the bars float over it.
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(bottomStackView, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // The decoded content sits in a pill above the controls, the way a phone shows a code it
        // has read. It does nothing on its own: tapping it offers Open / Copy / Share.
        qrPill = TextView(this).apply {
            visibility = View.GONE
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(0xFF111111.toInt())
            background = round(0xF2FFFFFF.toInt(), 22)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            maxWidth = (resources.displayMetrics.widthPixels * 0.8f).toInt()
            setOnClickListener { qrPillTapped() }
        }
        root.addView(qrPill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(120) })
        // Keep it just above whatever the bottom controls currently are (the manual panel changes
        // their height), instead of guessing a fixed margin.
        bottomStackView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val lp = qrPill.layoutParams as FrameLayout.LayoutParams
            val want = bottomStackView.height + dp(10)
            if (lp.bottomMargin != want) { lp.bottomMargin = want; qrPill.layoutParams = lp }
        }
        screenFlash = View(this).apply { setBackgroundColor(Color.WHITE); visibility = View.GONE }
        root.addView(screenFlash, FrameLayout.LayoutParams(-1, -1))
        root.addView(settingsPage, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        loadPrefs()
        refreshModeTabs()

        scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val c = cam ?: return true
                c.manual.zoom = (c.manual.zoom * d.scaleFactor).coerceIn(1f, c.maxZoom())
                c.applyRepeating(); msg("Zoom " + String.format("%.1fx", c.manual.zoom)); return true
            }
        })
        previewBox.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l > 0 && (r - l != or - ol || b - t != ob - ot)) ui.post { configureTransform() }
        }
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { surface = st; startCamera() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { surface = null; cam?.close(); return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        // One tap returns everything to auto and meters where he tapped; a double tap holds the
        // camera still; a long press opens brightness. Single taps wait for the double-tap window
        // so the first tap of a double tap does not also reset the exposure.
        gesture = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (brightBox.visibility == View.VISIBLE) { brightBox.visibility = View.GONE; return true }
                val c = cam ?: return true
                c.backToAuto(e.x / texture.width, e.y / texture.height)
                msg("Auto exposure, focus and white balance, metered where you tapped")
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean { toggleLock(); return true }
            override fun onLongPress(e: MotionEvent) { showBrightness() }
        })
        texture.setOnTouchListener { v, e ->
            scale.onTouchEvent(e)
            gesture?.onTouchEvent(e)
            true
        }
    }

    // ---- permissions / lifecycle ----
    private fun needed(): List<String> {
        val l = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= 28) l.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return l.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    override fun onResume() {
        super.onResume()
        orientationTracker?.enable()
        if (needed().isNotEmpty()) { requestPermissions(needed().toTypedArray(), 1); return }
        if (texture.isAvailable) { surface = texture.surfaceTexture; startCamera() }
        ui.removeCallbacks(analysisLoop); ui.post(analysisLoop)
        ui.removeCallbacks(qrLoop); ui.post(qrLoop)
        Meta.startLocation(this)
    }

    override fun onPause() {
        orientationTracker?.disable()
        ui.removeCallbacks(analysisLoop)
        ui.removeCallbacks(qrLoop)
        clearQr()
        Meta.stopLocation()
        cam?.release(); cam = null
        super.onPause()
    }

    override fun onDestroy() {
        anThread.quitSafely(); ble.disconnect(); orientationTracker?.disable()
        try { shutterSound?.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    /** The activity is no longer locked to portrait, so the preview has to be re-laid-out. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        cam?.displayRotation = windowManager.defaultDisplay.rotation
        layoutPreview()
        ui.postDelayed({ configureTransform() }, 120)
    }

    /**
     * Preview transform. The maths lives in PreviewFit.java so it can be tested on a desktop and
     * the phone uses the same numbers: rotate the sensor buffer upright for the current display
     * rotation, mirror the front camera preview, then scale by ONE factor so the image covers the
     * view and is cropped, never stretched.
     */
    private fun configureTransform() {
        val c = cam ?: return
        applyFit(texture, c)
        val c2 = cam2
        val t2 = texture2
        if (c2 != null && t2 != null && t2.isAvailable) {
            t2.pivotX = t2.width / 2f
            t2.pivotY = t2.height / 2f
            t2.rotation = c2.previewRotationDegrees().toFloat()
        }
    }

    /**
     * The transform TextureView already applies to the camera's buffer, read from the matrix it
     * reports. On his phone the buffer is 1920x1440 but the picture is upright with nothing added,
     * so the surface transform is carrying a quarter turn. The angle this app adds has to be
     * worked out from what the surface produces, never from the sensor orientation.
     */
    private fun surfaceTransform(view: TextureView): Boolean {
        // The camera writes a 1920x1440 landscape buffer but the picture is upright with no
        // rotation added, so something in the draw path is already turning it: that something is
        // the SurfaceTexture transform matrix, which TextureView applies in its shader. The
        // TextureView's own getTransform matrix is only the view-fit scale and carries no rotation,
        // which is why reading it told us nothing.
        return try {
            val st = surface ?: return false
            val m = FloatArray(16)
            st.getTransformMatrix(m)
            // A quarter turn shows up as swapped basis vectors in the 2x2 part of the matrix.
            Math.abs(m[1]) > Math.abs(m[0]) && Math.abs(m[4]) > Math.abs(m[5])
        } catch (_: Throwable) { false }
    }

    private fun applyFit(view: TextureView, c: CameraController) {
        // The clipping box is the whole window; the fit mode only sizes the child inside it, so
        // the bars around a fitted frame are simply uncovered window.
        val box = view.parent as? android.view.View ?: return
        val vw = box.width
        val vh = box.height
        if (vw <= 0 || vh <= 0) return
        val ps = c.previewBufferSize()
        // What actually reaches the screen is the buffer AFTER the surface transform, so both the
        // angle and the layout are worked out from that shape. This is what was wrong before: the
        // app rotated a picture that was already upright and then laid it out at the buffer's own
        // aspect, which stretched it.
        val surfQuarter = surfaceTransform(view)
        val drawn = PreviewFit.drawnSize(surfQuarter, ps.width, ps.height)
        val dw = drawn[0]
        val dh = drawn[1]
        val derived = PreviewFit.requiredViewRotation(surfQuarter, ps.width, ps.height, vw, vh)
        val rot = ((derived + prefs.getInt("rot_offset", 0)) % 360 + 360) % 360
        val frame = PreviewFit.frameSize(vw, vh, prefs.getInt("pv_aspect", 0), dw, dh)
        val fw = frame[0].toInt()
        val fh = frame[1].toInt()
        val size = PreviewFit.layoutSize(dw, dh, fw, fh, rot)
        val lp = view.layoutParams as FrameLayout.LayoutParams
        lp.width = size[0].toInt()
        lp.height = size[1].toInt()
        lp.gravity = Gravity.CENTER
        view.layoutParams = lp
        view.pivotX = size[0] / 2f
        view.pivotY = size[1] / 2f
        view.rotation = rot.toFloat()
        previewBox.scaleX = if (c.isFront()) -1f else 1f
        lastDerivedRot = derived
        lastFinalRot = rot
        previewInfo = String.format(Locale.US,
                "buffer %dx%d, drawn %dx%d, rot %d (derived %d, offset %d, sensor %d, display %d, surf %s), applied %.0f, frame %dx%d, view %dx%d, scale %.3f, window %dx%d, cam %s",
                ps.width, ps.height, dw, dh, rot, derived, prefs.getInt("rot_offset", 0),
                c.sensorOrientation(), c.displayRotation, if (surfQuarter) "90" else "0",
                view.rotation, fw, fh, size[0].toInt(), size[1].toInt(), size[2],
                root.width, root.height, c.lenses.getOrNull(c.lensIndex)?.id ?: "?")
        android.util.Log.i("ProCam", "preview fit: $previewInfo")
        if (c.videoMode) {
            val opt = c.videoOption
            if (opt != null) previewInfo += String.format(Locale.US, ", video %dx%d @%d", opt.size.width, opt.size.height, opt.fps)
        }
    }

    /** The preview fills the window; the transform inside it does the cropping. */
    private fun layoutPreview() {
        // holder is the window itself now, nothing to size
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) && prefs.getBoolean("volkey", true)) {
            if (event?.repeatCount == 0) onShutter(); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        if (rc == 3) { if (r.isNotEmpty() && r[0] == PackageManager.PERMISSION_GRANTED) Meta.startLocation(this) else msg("Location permission denied, GPS tags will be skipped"); return }
        if (rc == 2) { val a = pendingBle; pendingBle = null; if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) a?.invoke() else msg("Bluetooth permission denied"); return }
        if (needed().isEmpty()) onResume() else msg("Camera and microphone permissions are required")
    }

    private fun startCamera() {
        if (needed().isNotEmpty()) return
        val st = surface ?: return
        if (cam == null) {
            try { cam = CameraController(this, this); cam?.let { applyCamPrefs(it) }; cam?.setMode(currentMode); cam?.let { cc -> prefs.getString("lens", null)?.let { id -> val i = cc.lenses.indexOfFirst { l -> l.id == id }; if (i >= 0 && currentMode != CamMode.MACRO) cc.lensIndex = i } } } catch (e: Exception) { msg("Camera init failed: ${e.message}"); return }
        }
        cam?.displayRotation = windowManager.defaultDisplay.rotation
        cam?.open(st)
    }

    override fun onOpened() = runOnUiThread {
        val c = cam ?: return@runOnUiThread
        val ps = c.previewSize()
        layoutPreview()
        ui.post { configureTransform() }
        analyzer = Analyzer(240, 240 * ps.width / ps.height)
        lensBtn.text = c.lenses.getOrNull(c.lensIndex)?.label ?: "Lens"
        typeBtn.text = if (c.videoMode) "VIDEO" else "PHOTO"
        shutter.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (c.videoMode) 0xFFE53935.toInt() else TEXT); setStroke(dp(5), STROKE) }
        val all = c.videoOptions()
        capsInfo = "Camera: ${c.lenses[c.lensIndex].label}\nCameras found: ${c.lenses.size}\nRAW: ${if (c.hasRaw()) "yes" else "not exposed"}\nManual ISO/shutter: ${if (c.hasManualSensor()) "yes" else "not exposed"}\nFlash unit: ${if (c.hasFlash()) "yes" else "no"}\nVideo modes: " + (if (all.isEmpty()) "none reported" else all.joinToString(", "))
        if (!c.hasFlash() && c.flashMode != 0) { c.flashMode = 0 }
        updateFlashBtn()
        diag = c.lenses.joinToString("\n") { (if (it.id == c.lenses[c.lensIndex].id) "> " else "  ") + it.details }
        lensRow.removeAllViews()
        for ((i, l) in c.lenses.withIndex()) {
            val b = chip(l.short) { if (i != c.lensIndex) selectLens(i) }
            setOn(b, i == c.lensIndex)
            lensRow.addView(b)
        }
        c.orientation = orientationTracker
        lensScroll.post { lensRow.getChildAt(c.lensIndex)?.let { v -> lensScroll.smoothScrollTo((v.left - dp(40)).coerceAtLeast(0), 0) } }
        if (c.camMode == CamMode.MACRO && c.macroMissing) ui.postDelayed({ msg("No macro camera is exposed by this phone to apps. Using the closest-focus camera (no zoom). See Settings > Device > Camera list") }, 900)
        val opening = c.lenses[c.lensIndex].label + "  |  " + (if (c.videoMode) c.videoOption?.toString() ?: "" else c.photoFormat.label) + "  |  best quality processing on"
        msg(opening)
        ui.postDelayed({ if (previewInfo.startsWith("buffer")) msg(previewInfo) }, 700)
        ui.postDelayed({ msg(opening) }, 9000)
        // When another app asked for a photo and named a destination, the photo goes there and
        // nowhere else.
        c.captureReturnUri = if (captureIntent) returnUri else null
        if (currentMode == CamMode.MANUAL && c.hasManualSensor() && !manualOn) toggleManualSensor(true)
        select(selected)
    }

    override fun onVideoSaved() {
        if (genFps > 0) runOnUiThread { generateFrames() }
        if (videoIntent) runOnUiThread {
            val uri = cam?.lastVideoUri
            if (uri != null) {
                setResult(RESULT_OK, android.content.Intent().setData(uri))
                finish()
            }
        }
    }

    override fun onProcessing(running: Boolean) = runOnUiThread {
        procHolder.visibility = if (running) View.VISIBLE else View.GONE
    }

    private fun rememberShot(uri: android.net.Uri?) {
        if (uri == null) return
        val list = (prefs.getString("recent", "") ?: "").split('\n').filter { it.isNotBlank() }.toMutableList()
        list.remove(uri.toString())
        list.add(0, uri.toString())
        while (list.size > 24) list.removeAt(list.size - 1)
        prefs.edit().putString("recent", list.joinToString("\n")).apply()
    }

    override fun onPhotoSaved(uri: android.net.Uri?, label: String) = runOnUiThread {
        rememberShot(uri)
        msg(label)
        if (uri != null) {
            lastPhotoUri = uri
            prefs.edit().putString("lastshot", uri.toString()).apply()
            updateThumb(uri)
            if (captureIntent) returnResult(uri)
        } else if (captureIntent) {
            // Nothing was saved, so the caller must not be left waiting for a result that never comes.
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    /**
     * Answers the app that asked for the photo.
     *
     * Two shapes exist and they are not interchangeable: a caller that passed EXTRA_OUTPUT wants
     * RESULT_OK and its own URI back, while a caller that passed nothing expects a small bitmap in
     * the result's "data" extra. Returning the wrong one gives the other app a blank image or a
     * crash, which is worse than not offering the camera at all.
     */
    private fun returnResult(uri: android.net.Uri) {
        val bmp = if (returnUri == null) decodeOriented(uri, 512) else null
        when (CaptureAnswer.decide(returnUri != null, true, bmp != null)) {
            CaptureAnswer.Kind.URI -> setResult(RESULT_OK, android.content.Intent().setData(uri))
            CaptureAnswer.Kind.THUMBNAIL -> setResult(RESULT_OK,
                    android.content.Intent("inline-data").putExtra("data", bmp))
            else -> setResult(RESULT_CANCELED)
        }
        finish()
    }

    private fun updateThumb(uri: android.net.Uri?) {
        val b = uri?.let { decodeOriented(it, 256) ?: Media.thumbnail(this, it, 256) }
        if (b != null) thumbBtn.setImageBitmap(b)
    }

    /**
     * Decode a photo with its EXIF orientation applied, so the viewer shows the shape and the way
     * up the camera recorded rather than the raw landscape buffer. FIT_CENTER keeps the aspect.
     */
    private fun decodeOriented(uri: android.net.Uri, maxPx: Int = 0): android.graphics.Bitmap? {
        return try {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
            val longest = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
            var sample = 1
            if (maxPx > 0) while (longest / (sample * 2) >= maxPx) sample *= 2
            val b = contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null,
                        android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return null
            val deg = try {
                contentResolver.openInputStream(uri)?.use { s ->
                    when (android.media.ExifInterface(s).getAttributeInt(
                            android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                } ?: 0f
            } catch (_: Exception) { 0f }
            if (deg == 0f) b else {
                val mm = android.graphics.Matrix().apply { postRotate(deg) }
                android.graphics.Bitmap.createBitmap(b, 0, 0, b.width, b.height, mm, true).also { if (it !== b) b.recycle() }
            }
        } catch (_: Exception) { null }
    }

    /** Full-screen look at the last shot, with a way out to the gallery. */
    private fun openLastShot() {
        val uri = lastPhotoUri ?: prefs.getString("lastshot", null)?.let { android.net.Uri.parse(it) }
        if (uri == null) { msg("No photo yet"); return }
        showPhoto(uri)
    }

    private fun showPhoto(uri: android.net.Uri) {
        val list = (prefs.getString("recent", "") ?: "").split('\n')
            .filter { it.isNotBlank() }.map { android.net.Uri.parse(it) }.toMutableList()
        if (!list.contains(uri)) list.add(0, uri)
        PhotoViewer(this, list, list.indexOf(uri).coerceAtLeast(0),
                { u, px -> decodeOriented(u, px) },
                { u -> deleteShot(u) }).show()
    }

    private fun deleteShot(uri: android.net.Uri) {
        try { contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
        val list = (prefs.getString("recent", "") ?: "").split('\n')
            .filter { it.isNotBlank() && it != uri.toString() }
        prefs.edit().putString("recent", list.joinToString("\n")).apply()
        if (lastPhotoUri == uri) lastPhotoUri = null
        val next = list.firstOrNull()?.let { android.net.Uri.parse(it) }
        if (next != null) { lastPhotoUri = next; updateThumb(next) } else thumbBtn.setImageDrawable(null)
        msg("Photo deleted")
    }

    override fun onMessage(msg: String) { runOnUiThread { status.text = msg } }
    private fun msg(s: String) { status.text = s }

    override fun onRecordingState(recording: Boolean) = runOnUiThread {
        shutter.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (recording) 0xFFB71C1C.toInt() else 0xFFE53935.toInt()); setStroke(dp(if (recording) 12 else 5), STROKE) }
        typeBtn.isEnabled = !recording; lensBtn.isEnabled = !recording
    }

    private val analysisLoop = object : Runnable {
        var hudTick = 0
        override fun run() {
            val a = analyzer
            val c = cam
            val auto = c?.autoAdjust == true
            if (a != null && !anBusy && texture.isAvailable && (auto || overlay.showHistogram || overlay.showZebra || overlay.showPeaking)) {
                try {
                    texture.getBitmap(a.frame)
                    anBusy = true
                    val z = overlay.showZebra; val pk = overlay.showPeaking
                    anHandler.post {
                        try {
                            a.run(z, pk)
                            overlay.update(a.mask, a.histogram.copyOf())
                            if (auto || c?.highlightProtect == true) ui.post { c?.autoAdjustStep(a.mean, a.clipFrac) }
                        } catch (_: Exception) {} finally { anBusy = false }
                    }
                } catch (_: Exception) { anBusy = false }
            }
            if (c != null && ++hudTick >= (if (auto) 9 else 3)) {
                hudTick = 0
                val iso = c.lastIso(); val ex = c.lastExposure(); val fd = c.lastFocus(); val ev = c.lastEv()
                hud.text = (if (iso != null) "ISO $iso  " else "") + (if (ex != null && ex > 0) fmtShutter(ex) + "  " else "") + (if (ev != null) "EV " + String.format("%+.1f", ev * c.evStep()) + "  " else "") + String.format("%.1fx", c.manual.zoom) + (if (c.recording) "  REC" else "")
            }
            ui.postDelayed(this, if (auto) 50 else if (overlay.showPeaking || overlay.showZebra) 100 else 200)
        }
    }

    /**
     * Reads codes out of the preview. The only input is a bitmap grabbed from the TextureView, and
     * the only output is a box on the overlay and a pill on screen, so the still capture path is
     * untouched: a photo of a scene with a code in it is exactly the frame the camera delivered.
     */
    private val qrLoop = object : Runnable {
        override fun run() {
            val c = cam
            val ready = qrOn && c != null && !c.recording && texture.isAvailable &&
                    texture.width > 0 && texture.height > 0 && settingsPage.visibility != View.VISIBLE && !qrBusy
            if (ready && c != null) {
                val vw = texture.width
                val vh = texture.height
                val w = minOf(vw, 800).coerceAtLeast(240)
                val h = (w.toLong() * vh / vw).toInt().coerceAtLeast(1)
                var bmp = qrFrameBmp
                if (bmp == null || bmp.width != w || bmp.height != h) {
                    bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                    qrFrameBmp = bmp
                }
                try {
                    texture.getBitmap(bmp)
                    val px = IntArray(w * h)
                    bmp.getPixels(px, 0, w, 0, 0, w, h)
                    qrBusy = true
                    val rot = ((texture.rotation % 360 + 360) % 360).toInt()
                    val mirror = c.isFront()
                    // The rescue pass runs on alternate frames, so an empty frame never costs two
                    // full scans back to back.
                    qrDeep = !qrDeep
                    val deep = qrDeep
                    anHandler.post {
                        var hit: QrScan.Hit? = null
                        try { hit = QrScan.scanRobust(px, w, h, deep) } catch (_: Throwable) {}
                        ui.post { qrBusy = false; onQrFrame(hit, vw, vh, rot, mirror) }
                    }
                } catch (_: Throwable) { qrBusy = false }
            }
            ui.postDelayed(this, if (qrOn) 220 else 600)
        }
    }

    /**
     * One decoded frame. A code has to be seen twice inside the last few frames before anything
     * appears, and a code already on screen is kept while it is still being read, so a moving hand
     * or two codes in one frame do not make the frame jump or flicker between them.
     */
    private fun onQrFrame(hit: QrScan.Hit?, viewW: Int, viewH: Int, rot: Int, mirror: Boolean) {
        if (hit == null) {
            qrRecent.clear()
            qrMisses++
            if (qrMisses >= 3) clearQr()
            return
        }
        qrMisses = 0
        qrRecent.addLast(hit.text)
        while (qrRecent.size > 6) qrRecent.removeFirst()
        if (qrRecent.count { it == hit.text } < 2) return

        if (qrShown.isNotEmpty() && qrRecent.contains(qrShown) && hit.text != qrShown) {
            // Something else is being read too, but the code already framed is still there: keep it.
            return
        }
        val b = QrMap.toWindow(hit.left, hit.top, hit.right, hit.bottom, viewW, viewH, rot, mirror, root.width, root.height)
        if (b[2] - b[0] < 4f || b[3] - b[1] < 4f) return
        qrBoxUsed = android.graphics.RectF(b[0], b[1], b[2], b[3])
        overlay.qrBox = qrBoxUsed
        overlay.invalidate()
        if (hit.text != qrShown) {
            qrShown = hit.text
            qrShownUrl = hit.isUrl()
            qrPill.text = hit.text.replace('\n', ' ').trim()
            qrPill.visibility = View.VISIBLE
            android.util.Log.i("ProCam", "qr: " + hit.format + " box " + b[0].toInt() + "," + b[1].toInt() + " " + (b[2] - b[0]).toInt() + "x" + (b[3] - b[1]).toInt() + " rot " + rot + " mirror " + mirror)
        }
    }

    private fun clearQr() {
        if (overlay.qrBox != null) { overlay.qrBox = null; overlay.invalidate() }
        qrBoxUsed = null
        qrPill.visibility = View.GONE
        qrShown = ""
        qrRecent.clear()
    }

    /** Nothing opens on its own: the code is offered, and this is where the user chooses. */
    private fun qrPillTapped() {
        val text = qrShown
        if (text.isEmpty()) return
        val items = if (qrShownUrl) listOf("Open in browser", "Copy", "Share") else listOf("Copy", "Share")
        AlertDialog.Builder(this).setTitle(text.take(120)).setItems(items.toTypedArray()) { d, i ->
            d.dismiss()
            when (if (qrShownUrl) i else i + 1) {
                0 -> openUrl(text)
                1 -> { copyText(text); msg("Copied to the clipboard") }
                else -> shareText(text)
            }
        }.setNegativeButton("Close", null).show()
    }

    private fun openUrl(url: String) {
        val u = if (url.startsWith("http", true)) url else "https://" + url
        try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u))) }
        catch (_: Throwable) { msg("No app on this phone can open a link") }
    }

    private fun copyText(text: String) {
        try {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Scanned code", text))
        } catch (_: Throwable) {}
    }

    private fun shareText(text: String) {
        try {
            val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            startActivity(Intent.createChooser(i, "Share scanned code"))
        } catch (_: Throwable) { msg("No app on this phone can share text") }
    }

    // ---- modes ----
    private fun refreshModeTabs() {
        for ((m, v) in modeViews) { v.setTextColor(if (m == currentMode) AMBER else DIM); v.setTypeface(null, if (m == currentMode) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL) }
        manualPanel.visibility = if (currentMode == CamMode.MANUAL) View.VISIBLE else View.GONE
        // keep the selected mode visible instead of leaving the row scrolled to the start
        val sel = modeViews[currentMode] ?: return
        modeScroll.post { modeScroll.smoothScrollTo((sel.left - dp(36)).coerceAtLeast(0), 0) }
    }

    private fun selectMode(m: CamMode) {
        val c = cam ?: return
        if (c.recording) return
        currentMode = m
        manualOn = false
        c.setMode(m)
        refreshModeTabs()
        val hint = when (m) {
            CamMode.AUTO -> "Auto: camera decides, best-quality processing"
            CamMode.MANUAL -> "Manual: ISO, shutter, focus, EV and WB are yours"
            CamMode.CINEMATIC -> "Cinematic: 24fps video, flat profile, stabilization (use the 2.39:1 guide)"
            CamMode.NIGHT -> "Night: scene mode if the device has it, else longer exposure and +1 EV. Hold still"
            CamMode.MOTION -> "Motion: sports scene or highest frame rate, faster shutter"
            CamMode.PORTRAIT -> "Portrait: portrait scene, face detection, 2x zoom if available"
            CamMode.LANDSCAPE -> "Landscape: landscape scene, slightly lower exposure to protect highlights"
            CamMode.MACRO -> "Macro: picks the lens with the closest focus"
            CamMode.ASTRO -> "Astro: 4s manual exposure, high ISO. Needs a tripod"
        }
        startCamera()
        ui.postDelayed({ msg(hint) }, 600)
    }

    private fun toggleType() {
        val c = cam ?: return
        if (currentMode == CamMode.CINEMATIC) { msg("Cinematic is video only"); return }
        c.videoMode = !c.videoMode
        startCamera()
    }

    private fun toggleAutoAdjust() {
        val c = cam ?: return
        if (currentMode == CamMode.MANUAL) { msg("Auto adjust is off in Manual mode"); return }
        c.autoAdjust = !c.autoAdjust
        if (!c.autoAdjust) { c.resetAuto(); c.applyRepeating() }
        autoAdjBtn.text = "Auto adjust: " + if (c.autoAdjust) "on" else "off"
        setOn(autoAdjBtn, c.autoAdjust)
        if (c.autoAdjust) msg("Auto adjust: re-balances exposure from the live histogram every preview frame")
    }

    private fun onShutter() {
        val c = cam ?: return
        if (c.videoMode) {
            if (c.recording) { c.stopRecording(); try { cam2?.stopRecording() } catch (_: Exception) {} }
            else {
                c.startRecording()
                if (dualOn) try { cam2?.startRecording() } catch (e: Exception) { msg("Second camera could not record: ${e.message}") }
            }
            return
        }
        if (timerSec > 0) {
            var left = timerSec
            val tick = object : Runnable { override fun run() { if (left > 0) { msg("Photo in $left..."); left--; ui.postDelayed(this, 1000) } else c.takePhoto() } }
            tick.run()
        } else shoot(c)
    }

    /** Double tap: hold exposure, focus and white balance where they are, and show that it is held. */
    private fun toggleLock() {
        val c = cam ?: return
        if (c.aeLock || c.awbLock) {
            c.backToAuto()
            lockChip.visibility = View.GONE
            msg("Unlocked - back to auto")
        } else {
            val focused = c.lockFocusAtCurrent()
            c.aeLock = true
            c.awbLock = true
            c.applyRepeating()
            lockChip.visibility = View.VISIBLE
            msg(if (focused) "Locked: exposure, focus and white balance" else "Locked: exposure and white balance")
        }
    }

    /** Long press: exposure compensation he can drag, with a way straight back to auto. */
    private fun showBrightness() {
        val c = cam ?: return
        val r = c.evRange()
        evMin = r.lower
        evMax = r.upper
        val idx = c.manual.evIndex.coerceIn(evMin, evMax)
        brightBar.progress = if (evMax > evMin) ((idx - evMin).toFloat() / (evMax - evMin) * 1000).toInt() else 500
        brightLabel.text = "Brightness " + String.format("%+.1f", idx * c.evStep())
        brightBox.visibility = View.VISIBLE
    }

    private fun bleOn() = prefs.getBoolean("ble_on", false) && ble.connected

    /** Photo with optional external trigger and front-camera screen flash. */
    private fun shoot(c: CameraController) {
        captureFeedback()
        if (dualOn) try { cam2?.takePhoto() } catch (_: Exception) {}
        var delay = 0L
        if (bleOn()) {
            val pl = BleFlash.hex(prefs.getString("ble_payload", "") ?: "")
            if (pl == null) msg("External flash: payload is empty or not valid hex") else if (!ble.fire(pl)) msg("External flash: trigger write failed")
            delay = prefs.getInt("ble_delay", 0).toLong()
        }
        val screen = c.isFront() && prefs.getBoolean("screenflash", true) && c.flashMode in 1..2
        if (screen) {
            screenFlash.visibility = View.VISIBLE
            val lp = window.attributes; lp.screenBrightness = 1f; window.attributes = lp
            delay = maxOf(delay, 350L)
            ui.postDelayed({ screenFlash.visibility = View.GONE; val l2 = window.attributes; l2.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE; window.attributes = l2 }, delay + 900)
        }
        if (delay > 0) ui.postDelayed({ c.takePhoto() }, delay) else c.takePhoto()
    }

    /** Shutter sound, a short screen flicker and a button nudge, so a shot feels like a shot. */
    private fun captureFeedback() {
        if (prefs.getBoolean("shutter_sound", true)) {
            try {
                if (shutterSound == null) shutterSound = android.media.MediaActionSound()
                shutterSound?.play(android.media.MediaActionSound.SHUTTER_CLICK)
            } catch (_: Throwable) {}
        }
        captureFlash.animate().cancel()
        captureFlash.alpha = 0.55f
        captureFlash.animate().alpha(0f).setDuration(220).start()
        shutter.animate().scaleX(0.88f).scaleY(0.88f).setDuration(70).withEndAction {
            shutter.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
        }.start()
    }

    /** Recent shots, newest first; tap one to see it full screen. */
    private fun openRecent() {
        val list = (prefs.getString("recent", "") ?: "").split('\n').filter { it.isNotBlank() }
        if (list.isEmpty()) { openLastShot(); return }
        val cols = 3
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        var row: LinearLayout? = null
        list.take(18).forEachIndexed { i, u ->
            if (i % cols == 0) { row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }; grid.addView(row) }
            val uri = android.net.Uri.parse(u)
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(ROW)
                decodeOriented(uri, 320)?.let { setImageBitmap(it) }
                setOnClickListener { showPhoto(uri) }
            }
            row!!.addView(iv, LinearLayout.LayoutParams(0, dp(110), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
        }
        android.app.AlertDialog.Builder(this).setTitle("Recent shots")
            .setView(android.widget.ScrollView(this).apply { addView(grid) })
            .setNegativeButton("Close", null).show()
    }

    private fun askText(title: String, cur: String, onOk: (String) -> Unit) {
        val et = EditText(this).apply { setText(cur) }
        AlertDialog.Builder(this).setTitle(title).setView(et).setPositiveButton("OK") { _, _ -> onOk(et.text.toString().trim()); renderSettings() }.setNegativeButton("Cancel", null).show()
    }

    private fun blePerms(): List<String> = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else listOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun withBlePerms(action: () -> Unit) {
        val missing = blePerms().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) action() else { pendingBle = action; requestPermissions(missing.toTypedArray(), 2) }
    }

    private fun bleScanDialog() {
        if (!ble.available()) { msg("This phone has no Bluetooth LE"); return }
        withBlePerms {
            ble.scan { list ->
                if (list.isEmpty()) { msg("No Bluetooth devices found. Put the trigger in pairing/advertising mode and try again"); return@scan }
                val names = list.map { (it.name ?: "(unnamed)") + "  " + it.address }.toTypedArray()
                AlertDialog.Builder(this).setTitle("Choose trigger device").setItems(names) { _, i ->
                    prefs.edit().putString("ble_addr", list[i].address).putString("ble_name", list[i].name ?: list[i].address).apply()
                    bleConnect(); renderSettings()
                }.show()
            }
        }
    }

    private fun bleConnect() {
        val a = prefs.getString("ble_addr", null) ?: return
        val ch = prefs.getString("ble_char", "") ?: ""
        if (ch.isBlank()) { msg("Set the characteristic UUID first"); return }
        withBlePerms { ble.connect(a, prefs.getString("ble_service", "") ?: "", ch) }
    }


    private fun selectLens(i: Int) {
        val c = cam ?: return
        if (c.recording) return
        c.lensIndex = i; c.manual.zoom = 1f; c.manual.tapAf = null; c.manual.focusDiopter = null
        prefs.edit().putString("lens", c.lenses[i].id).apply()
        startCamera()
    }

    private fun editRoles() {
        val c = cam ?: return
        val names = c.lenses.map { "${it.short}  (id ${it.id})" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Which camera to rename?").setItems(names) { _, i ->
            val l = c.lenses[i]
            val roles = listOf("Main", "Ultra-wide", "Tele", "Macro", "Selfie", "Depth", "Reset to auto", "Custom name...")
            AlertDialog.Builder(this).setTitle("Role of camera id ${l.id}").setItems(roles.toTypedArray()) { _, r ->
                fun save(v: String?) {
                    val e = prefs.edit()
                    if (v == null) e.remove("role_${l.id}") else e.putString("role_${l.id}", v)
                    e.apply()
                    c.applyRoles(prefs.all.filterKeys { it.startsWith("role_") }.entries.associate { it.key.removePrefix("role_") to it.value.toString() })
                    onOpened(); renderSettings()
                }
                when (r) {
                    6 -> save(null)
                    7 -> { val et = EditText(this); AlertDialog.Builder(this).setTitle("Name").setView(et).setPositiveButton("OK") { _, _ -> val t = et.text.toString().trim(); if (t.isNotEmpty()) save(t) }.setNegativeButton("Cancel", null).show() }
                    else -> save(roles[r])
                }
            }.show()
        }.show()
    }

    private fun pickLens() {
        val c = cam ?: return
        val names = c.lenses.map { it.short + "  (" + it.label + ")" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Camera / lens").setSingleChoiceItems(names, c.lensIndex) { d, i ->
            d.dismiss(); c.lensIndex = i; c.manual.zoom = 1f; c.manual.tapAf = null; c.manual.focusDiopter = null; startCamera()
        }.show()
    }

    private fun cycleFlash() {
        val c = cam ?: return
        if (!c.hasFlash()) { msg("This camera has no flash unit (back cameras only usually)"); return }
        if (c.videoMode) {
            // In video the flash is the torch, and it has to switch on and off mid-recording
            // without touching the session or the recorder - setTorch only updates the request.
            val want = !c.isTorchOn()
            if (!c.setTorch(want)) { msg("This camera cannot run the torch"); return }
            torchOn = want
            prefs.edit().putInt("flash", c.flashMode).apply()
            updateFlashBtn()
            msg(if (want) (if (c.recording) "Flash on, still recording" else "Flash on (torch)")
                else (if (c.recording) "Flash off, still recording" else "Flash off"))
            return
        }
        val next = (c.flashMode + 1) % 6
        if (next == 4 && c.flashMaxLevel() <= 1 && !c.videoMode) { msg("Manual flash power is not supported by this phone (needs Android 15 camera HAL). Skipping"); c.setFlash(5); } else c.setFlash(next)
        prefs.edit().putInt("flash", c.flashMode).apply()
        updateFlashBtn()
    }
    private fun updateFlashBtn() {
        val c = cam ?: return
        flashBtn.text = if (c.videoMode) "Flash: " + if (c.isTorchOn()) "on" else "off"
                        else "Flash: " + listOf("off", "auto", "on", "torch", "manual", "strobe")[c.flashMode]
        setOn(flashBtn, if (c.videoMode) c.isTorchOn() else c.flashMode != 0)
    }

    private fun loadPrefs() {
        overlay.showGrid = prefs.getBoolean("grid", true); overlay.showHistogram = prefs.getBoolean("hist", true)
        overlay.showZebra = prefs.getBoolean("zebra", false); overlay.showPeaking = prefs.getBoolean("peak", false); overlay.showLetterbox = prefs.getBoolean("lbox", false)
        timerSec = prefs.getInt("timer", 0); timerBtn.text = "Timer: " + if (timerSec == 0) "off" else "${timerSec}s"
        genFps = prefs.getInt("genfps", 0)
        overlay.showBounds = prefs.getBoolean("pv_bounds", true)
        qrOn = prefs.getBoolean("qr", true)
        prefs.getString("lastshot", null)?.let { runCatching { lastPhotoUri = android.net.Uri.parse(it); updateThumb(lastPhotoUri) } }
        window.apply { if (!prefs.getBoolean("keepon", true)) clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    private fun applyCamPrefs(c: CameraController) {
        c.jpegQuality = prefs.getInt("jpegq", 97); c.codecPref = prefs.getInt("codec", 0); c.bitrateMult = prefs.getFloat("bitrate", 1f)
        c.videoStab = prefs.getBoolean("vstab", true); c.bracketOn = prefs.getBoolean("bracket", false)
        c.photoFormat = PhotoFormat.values()[prefs.getInt("fmt", 0)]
        c.flashMode = prefs.getInt("flash", 0).let { if (it >= 4) 0 else it }
        c.flashLevel = prefs.getInt("flashlevel", 1); c.strobeHz = prefs.getInt("strobehz", 4); c.preflashMs = prefs.getInt("preflash", 900)
        c.manual.metering = prefs.getInt("meter", 0)
        c.nrPref = prefs.getInt("nr", 0); c.edgePref = prefs.getInt("edge", 0); c.tonePref = prefs.getInt("tone", 0)
        c.distortionHQ = prefs.getBoolean("distort", true); c.aberrationHQ = prefs.getBoolean("aberr", true)
        c.hotPixelHQ = prefs.getBoolean("hotpx", true); c.shadingHQ = prefs.getBoolean("shading", true)
        c.ois = prefs.getBoolean("ois", true); c.antibanding = prefs.getInt("band", 0)
        c.highlightProtect = prefs.getBoolean("hp", false)
        c.steadyFps = prefs.getBoolean("steady", false)
        c.afPref = prefs.getInt("af", 0); c.faceDetect = prefs.getBoolean("face", false)
        c.audioBitrate = prefs.getInt("abr", 192000); c.previewCap = prefs.getInt("prev", 1280)
        c.autoAdjust = prefs.getBoolean("autoadj", false)
        c.applyRoles(prefs.all.filterKeys { it.startsWith("role_") }.entries.associate { it.key.removePrefix("role_") to it.value.toString() })
    }

    // ---- settings page ----
    private fun section(t: String) { settingsList.addView(TextView(this).apply { text = t.uppercase(); textSize = 12f; setTextColor(AMBER); setPadding(0, dp(20), 0, dp(6)) }) }
    private fun row(title: String, value: String, onClick: () -> Unit) {
        val l = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = round(ROW, 12); setPadding(dp(14), dp(12), dp(14), dp(12)); setOnClickListener { onClick() } }
        l.addView(TextView(this).apply { text = title; textSize = 15f; setTextColor(TEXT) }, LinearLayout.LayoutParams(0, -2, 1f))
        l.addView(TextView(this).apply { text = value; textSize = 14f; setTextColor(DIM) })
        settingsList.addView(l, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
    }
    private fun toggleRow(title: String, key: String, def: Boolean, after: (Boolean) -> Unit) {
        val l = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = round(ROW, 12); setPadding(dp(14), dp(6), dp(14), dp(6)) }
        l.addView(TextView(this).apply { text = title; textSize = 15f; setTextColor(TEXT) }, LinearLayout.LayoutParams(0, -2, 1f))
        val sw = Switch(this).apply { isChecked = prefs.getBoolean(key, def) }
        sw.setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean(key, v).apply(); after(v) }
        l.addView(sw)
        settingsList.addView(l, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
    }
    private fun choose(title: String, items: List<String>, cur: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(items.toTypedArray(), cur) { d, i -> d.dismiss(); onPick(i); renderSettings() }.show()
    }

    private fun renderSettings() {
        settingsList.removeAllViews()
        val c = cam ?: return
        section("Camera")
        row("Camera", c.lenses.getOrNull(c.lensIndex)?.short ?: "-") { pickLens() }
        row("Camera roles (rename / reassign)", "${c.lenses.size} cameras") { editRoles() }
        row("Preview quality", when (c.previewCap) { 960 -> "Smooth (lowest lag)"; 1920 -> "Sharp"; else -> "Balanced" }) { val v = listOf(960, 1280, 1920); choose("Preview quality (does not change photo/video quality)", listOf("Smooth", "Balanced", "Sharp"), v.indexOf(c.previewCap).coerceAtLeast(1)) { c.previewCap = v[it]; prefs.edit().putInt("prev", v[it]).apply(); startCamera() } }
        row("Autofocus", listOf("Continuous", "Single (tap)", "Macro-preferred")[c.afPref]) { choose("Autofocus", listOf("Continuous", "Single (tap)", "Macro-preferred"), c.afPref) { c.afPref = it; prefs.edit().putInt("af", it).apply(); c.applyRepeating() } }
        toggleRow("Face detection", "face", false) { c.faceDetect = it; c.applyRepeating() }
        toggleRow("Optical stabilization (OIS)", "ois", true) { c.ois = it; c.applyRepeating() }
        row("Recording rate", c.videoOption?.toString() ?: "no video modes reported") {
            val vo = c.videoOptions()
            if (vo.isEmpty()) {
                choose("This camera reports no video modes at all.", listOf("Close"), 0) {}
            } else {
                choose("What video is recorded at. The app asks the camera for this rate exactly; if the light is too low for it, the camera can still deliver fewer frames, which is what Steady frame rate is for.",
                        vo.map { it.toString() }, vo.indexOfFirst { it.toString() == c.videoOption.toString() }.coerceAtLeast(0)) {
                    c.videoOption = vo[it]; c.reconfigure()
                }
            }
        }
        row("Stabilisation", when {
            !c.hasOis() && !c.hasEis() -> "not offered by this camera"
            !c.ois -> "off"
            c.hasOis() -> "optical"
            else -> "electronic (video)"
        }) {
            val hasO = c.hasOis()
            val hasE = c.hasEis()
            val labels = listOf("On", "Off")
            choose("Optical stabilisation is used when the camera offers it; electronic stabilisation is used for video only when optics are not available, because running both at once is not supported everywhere. This camera reports optical: " +
                    (if (hasO) "yes" else "no") + ", electronic: " + (if (hasE) "yes" else "no"),
                    labels, if (c.ois) 0 else 1) {
                c.ois = it == 0
                c.videoStab = it == 0
                prefs.edit().putBoolean("ois", c.ois).apply()
                c.applyRepeating()
            }
        }
        row("Anti-flicker", listOf("Auto", "50 Hz", "60 Hz", "Off")[c.antibanding]) { choose("Anti-flicker", listOf("Auto", "50 Hz", "60 Hz", "Off"), c.antibanding) { c.antibanding = it; prefs.edit().putInt("band", it).apply(); c.applyRepeating() } }
        toggleRow("Lock exposure (AE lock)", "aelock", false) { c.aeLock = it; c.applyRepeating() }
        toggleRow("Lock white balance (AWB lock)", "awblock", false) { c.awbLock = it; c.applyRepeating() }
        section("Image quality")
        val q4 = listOf("Auto", "Off", "Fast", "High quality")
        row("Noise reduction", q4[c.nrPref]) { choose("Noise reduction", q4, c.nrPref) { c.nrPref = it; prefs.edit().putInt("nr", it).apply(); c.applyRepeating() } }
        row("Sharpening", q4[c.edgePref]) { choose("Sharpening", q4, c.edgePref) { c.edgePref = it; prefs.edit().putInt("edge", it).apply(); c.applyRepeating() } }
        row("Tone mapping", listOf("High quality (stills)", "Fast")[c.tonePref]) { choose("Tone mapping", listOf("High quality (stills)", "Fast"), c.tonePref) { c.tonePref = it; prefs.edit().putInt("tone", it).apply() } }
        toggleRow("Lens distortion correction", "distort", true) { c.distortionHQ = it }
        toggleRow("Chromatic aberration correction", "aberr", true) { c.aberrationHQ = it }
        toggleRow("Hot pixel correction", "hotpx", true) { c.hotPixelHQ = it }
        toggleRow("Lens shading correction", "shading", true) { c.shadingHQ = it }
        section("Photo")
        row("Format", c.photoFormat.label) {
            val all = if (c.hasRaw()) PhotoFormat.values().toList() else listOf(PhotoFormat.JPEG)
            if (all.size == 1) msg("This device does not expose RAW to apps")
            choose("Photo format", all.map { it.label }, all.indexOf(c.photoFormat).coerceAtLeast(0)) { c.photoFormat = all[it]; prefs.edit().putInt("fmt", c.photoFormat.ordinal).apply(); c.reconfigure() }
        }
        row("JPEG quality", "${c.jpegQuality}") { val q = listOf(80, 90, 97, 100); choose("JPEG quality", q.map { "$it" }, q.indexOf(c.jpegQuality).coerceAtLeast(0)) { c.jpegQuality = q[it]; prefs.edit().putInt("jpegq", q[it]).apply() } }
        row("Metering", meterNames[c.manual.metering]) { choose("Metering", meterNames, c.manual.metering) { c.manual.metering = it; prefs.edit().putInt("meter", it).apply(); c.applyRepeating() } }
        toggleRow("Exposure bracket (3 shots, -2/0/+2 EV)", "bracket", false) { c.bracketOn = it }
        section("Photo processing")
        toggleRow("Process every photo (tone, colour, denoise, upscale)", "enhance", true) {}
        row("Processing strength", listOf("Natural", "Balanced", "Strong")[prefs.getInt("enhance_level", 1)]) {
            choose("Processing strength", listOf("Natural", "Balanced", "Strong"), prefs.getInt("enhance_level", 1)) {
                prefs.edit().putInt("enhance_level", it).apply()
            }
        }
        row("Upscale", when (prefs.getFloat("upscale", 1.5f)) { 1f -> "Off (process only)"; 1.5f -> "1.5x"; else -> "2x" }) {
            val v = listOf(1f, 1.5f, 2f)
            choose("Upscale after processing", listOf("Off", "1.5x", "2x"), v.indexOf(prefs.getFloat("upscale", 1.5f)).coerceAtLeast(0)) {
                prefs.edit().putFloat("upscale", v[it]).apply()
            }
        }
        val capNow = prefs.getInt("enhance_cap", 0)
        row("Output size", if (capNow == 0) "auto (this phone)" else "$capNow MP") {
            val v = listOf(0, 12, 24)
            choose("Largest output file", listOf("Auto (this phone)", "12 MP", "24 MP"), v.indexOf(capNow).coerceAtLeast(0)) {
                prefs.edit().putInt("enhance_cap", v[it]).apply()
            }
        }
        section("Two cameras")
        row("Front and back together", if (!dualSupported()) "not supported by this phone" else if (dualOn) "on" else "off") {
            setDual(!dualOn)
        }
        section("Camera app")
        row("Use ProCam as the camera app", "open system settings") {
            try {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            } catch (_: Exception) { msg("Open Settings > Apps > Default apps > Camera and pick ProCam") }
        }
        section("Video")
        val vo = c.videoOptions()
        row("Resolution and frame rate", c.videoOption?.toString() ?: "none") {
            if (vo.isEmpty()) msg("No video modes reported") else choose("Resolution / fps", vo.map { it.toString() }, vo.indexOfFirst { it.toString() == c.videoOption.toString() }.coerceAtLeast(0)) { c.videoOption = vo[it]; c.reconfigure() }
        }
        row("Codec", listOf("Auto", "HEVC (H.265)", "H.264")[c.codecPref]) { choose("Codec", listOf("Auto", "HEVC (H.265)", "H.264"), c.codecPref) { c.codecPref = it; prefs.edit().putInt("codec", it).apply(); c.reconfigure() } }
        row("Bitrate", when { c.bitrateMult < 1f -> "Standard"; c.bitrateMult > 1.5f -> "Max"; else -> "High" }) { val v = listOf(0.7f, 1f, 1.8f); choose("Bitrate", listOf("Standard", "High", "Max"), v.indexOf(c.bitrateMult).coerceAtLeast(1)) { c.bitrateMult = v[it]; prefs.edit().putFloat("bitrate", v[it]).apply(); c.reconfigure() } }
        toggleRow("Video stabilization", "vstab", true) { c.videoStab = it; c.applyRepeating() }
        row("Audio bitrate", "${c.audioBitrate / 1000} kbps") { val v = listOf(128000, 192000, 320000); choose("Audio bitrate", v.map { "${it / 1000} kbps" }, v.indexOf(c.audioBitrate).coerceAtLeast(1)) { c.audioBitrate = v[it]; prefs.edit().putInt("abr", v[it]).apply(); c.reconfigure() } }
        row("Frame generation (beta)", if (genFps == 0) "Off" else "${genFps} fps after recording") { choose("Generate frames after recording", listOf("Off", "45 fps", "60 fps"), when (genFps) { 45 -> 1; 60 -> 2; else -> 0 }) { genFps = listOf(0, 45, 60)[it]; prefs.edit().putInt("genfps", genFps).apply() } }
        row("Generate frames now for last video", if (genBusy) "working..." else "Run") { settingsPage.visibility = View.GONE; generateFrames() }
        section("Assist")
        toggleRow("Grid", "grid", true) { overlay.showGrid = it; overlay.invalidate() }
        toggleRow("Histogram", "hist", true) { overlay.showHistogram = it; overlay.invalidate() }
        toggleRow("Zebra (clipped highlights)", "zebra", false) { overlay.showZebra = it }
        toggleRow("Focus peaking", "peak", false) { overlay.showPeaking = it }
        toggleRow("2.39:1 cinema guide", "lbox", false) { overlay.showLetterbox = it; overlay.invalidate() }
        toggleRow("Read QR codes and barcodes", "qr", true) { qrOn = it; if (!it) clearQr() else { ui.removeCallbacks(qrLoop); ui.post(qrLoop) } }
        section("Flash")
        val fnames = listOf("Off", "Auto", "On (fires with photo)", "Torch (continuous)", "Manual power (photo)", "Strobe (blinking torch)")
        row("Phone flash mode (also on main screen)", fnames[c.flashMode]) { if (!c.hasFlash()) msg("This camera has no flash unit") else choose("Flash", fnames, c.flashMode) { if (it == 4 && c.flashMaxLevel() <= 1) msg("Manual flash power needs an Android 15 camera driver; this phone does not offer it") else { c.setFlash(it); prefs.edit().putInt("flash", it).apply(); updateFlashBtn() } } }
        val maxL = c.flashMaxLevel()
        row("Torch / flash brightness", if (maxL > 1) "${c.flashLevel} of $maxL" else "fixed (not supported by this phone)") { if (maxL <= 1) msg("This phone's flash has a single brightness level") else choose("Brightness level", (1..maxL).map { "$it" }, c.flashLevel - 1) { c.flashLevel = it + 1; prefs.edit().putInt("flashlevel", it + 1).apply(); c.applyRepeating() } }
        row("Pre-flash wait before photo", "${c.preflashMs} ms") { askText("Milliseconds (200 to 3000). Time given to the camera to meter the flash before the shot", "${c.preflashMs}") { v -> c.preflashMs = (v.toIntOrNull() ?: 900).coerceIn(200, 3000); prefs.edit().putInt("preflash", c.preflashMs).apply() } }
        row("Strobe rate", "${c.strobeHz} Hz") { choose("Strobe blinks per second", listOf("1", "2", "4", "6", "8", "10"), listOf(1, 2, 4, 6, 8, 10).indexOf(c.strobeHz).coerceAtLeast(2)) { c.strobeHz = listOf(1, 2, 4, 6, 8, 10)[it]; prefs.edit().putInt("strobehz", c.strobeHz).apply() } }
        toggleRow("Screen flash for selfies (flash Auto/On on the front camera)", "screenflash", true) {}
        section("External flash (Bluetooth LE trigger)")
        toggleRow("Fire external trigger with every photo", "ble_on", false) {}
        row("Trigger device", prefs.getString("ble_name", null) ?: "none (tap to scan)") { bleScanDialog() }
        row("Service UUID (blank = search all)", prefs.getString("ble_service", "")?.ifBlank { "any" } ?: "any") { askText("Service UUID", prefs.getString("ble_service", "") ?: "") { prefs.edit().putString("ble_service", it).apply() } }
        row("Characteristic UUID", prefs.getString("ble_char", "")?.ifBlank { "not set" } ?: "not set") { askText("Characteristic UUID", prefs.getString("ble_char", "") ?: "") { prefs.edit().putString("ble_char", it).apply() } }
        row("Fire payload (hex bytes)", prefs.getString("ble_payload", "")?.ifBlank { "not set" } ?: "not set") { askText("Payload, for example 01 or A5 01", prefs.getString("ble_payload", "") ?: "") { prefs.edit().putString("ble_payload", it).apply() } }
        row("Delay before shot (ms)", "${prefs.getInt("ble_delay", 0)}") { askText("Delay in milliseconds (0 to 3000)", "${prefs.getInt("ble_delay", 0)}") { v -> prefs.edit().putInt("ble_delay", (v.toIntOrNull() ?: 0).coerceIn(0, 3000)).apply() } }
        row("Connect", if (ble.connected) "connected" else "not connected") { bleConnect() }
        row("Test fire", "Fire now") { val pl = BleFlash.hex(prefs.getString("ble_payload", "") ?: ""); msg(if (pl == null) "Payload is empty or not valid hex" else if (ble.fire(pl)) "Trigger sent" else "Not connected or write failed") }
        section("Metadata saved with every photo / video")
        toggleRow("Save metadata (master switch)", "md_on", true) { Meta.startLocation(this); if (!it) Meta.stopLocation() }
        for ((k, label, d) in Meta.FIELDS) toggleRow(label, k, d) { v ->
            if (k == "md_gps") { if (v && !Meta.hasLocPerm(this)) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 3) else Meta.startLocation(this) }
        }
        settingsList.addView(TextView(this).apply { text = "JPEG gets EXIF tags. DNG gets location and a description. Video gets date and location. Only what Android and this camera expose can be saved. Location is never uploaded anywhere."; textSize = 12f; setTextColor(DIM); setPadding(dp(4), dp(4), dp(4), dp(4)) })
        section("Appearance")
        row("Theme", Themes.PRESETS[themeIdx]) {
            choose("The look of the app. The layout and the controls stay exactly where they are.",
                    Themes.PRESETS, themeIdx) {
                prefs.edit().putInt("theme", it).apply()
                recreate()
            }
        }
        row("Accent colour", Themes.ACCENT_NAMES[accentIdx]) {
            choose("Used for the selected mode, section headings and the active chip.",
                    Themes.ACCENT_NAMES, accentIdx) {
                prefs.edit().putInt("accentIdx", it).apply()
                recreate()
            }
        }
        section("Behavior")
        toggleRow("Volume buttons take photo / record", "volkey", true) {}
        toggleRow("Keep screen on", "keepon", true) { if (it) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        toggleRow("Auto adjust on at start", "autoadj", false) { c.autoAdjust = it; autoAdjBtn.text = "Auto adjust: " + if (it) "on" else "off"; setOn(autoAdjBtn, it); if (!it) { c.resetAuto(); c.applyRepeating() } }
        toggleRow("Protect highlights", "hp", false) {
            c.highlightProtect = it
            if (!it) { c.resetAuto(); c.applyRepeating() }
            msg(if (it) "Protect highlights on: exposure comes down when the frame clips, midtones lifted after"
                else "Protect highlights off")
        }
        settingsList.addView(TextView(this).apply {
            text = "Protect highlights lowers the exposure when more than about 2% of the frame is clipping, so a bright window does not burn out, and lifts the midtones afterwards so a face does not go muddy. Off by default because it makes the whole picture slightly darker."
            textSize = 12f; setTextColor(DIM); setPadding(dp(4), dp(4), dp(4), dp(8))
        })
        toggleRow("Steady frame rate", "steady", false) {
            c.steadyFps = it
            c.applyRepeating()
            msg(if (it) "Steady frame rate on: exposure held to 1/" + (c.videoOption?.fps ?: 30) + " s in video, ISO carries the rest"
                else "Steady frame rate off")
        }
        settingsList.addView(TextView(this).apply {
            text = "Steady frame rate stops the camera from slowing down in low light: exposure is held to one frame's worth of time and ISO makes up the brightness. It keeps the video cadence even at the cost of more noise. Off by default."
            textSize = 12f; setTextColor(DIM); setPadding(dp(4), dp(4), dp(4), dp(8))
        })
        row("Reset all settings", "Reset") { AlertDialog.Builder(this).setTitle("Reset all settings?").setPositiveButton("Reset") { _, _ -> prefs.edit().clear().apply(); settingsPage.visibility = View.GONE; cam?.release(); cam = null; loadPrefs(); startCamera() }.setNegativeButton("Cancel", null).show() }
        section("Device")
        row("Camera list (diagnostics)", "${c.lenses.size} cameras") { AlertDialog.Builder(this).setTitle("Cameras visible to apps").setMessage(diag).setPositiveButton("OK", null).show() }
        row("Dead-pixel map", defectMapStatus()) { calibrateDefects() }
        row("Preview diagnostics", "buffer, rotation, view, matrix") { AlertDialog.Builder(this).setTitle("Preview fit").setMessage(previewInfo).setPositiveButton("OK", null).show() }
        toggleRow("Show preview bounds", "pv_bounds", true) { overlay.showBounds = it; overlay.invalidate() }
        row("Preview fit", listOf("Fit (whole image)", "4:3", "16:9", "1:1", "Fill screen (crop)")[prefs.getInt("pv_aspect", 0).coerceIn(0, 4)]) {
            choose("Fit shows the whole picture with black bars where the screen does not match it - nothing is cut off. 4:3, 16:9 and 1:1 crop to that shape. Fill screen crops to the window. None of them stretch the image.",
                    listOf("Fit (whole image)", "4:3", "16:9", "1:1", "Fill screen (crop)"), prefs.getInt("pv_aspect", 0).coerceIn(0, 4)) {
                prefs.edit().putInt("pv_aspect", it).apply()
                ui.post { configureTransform() }
            }
        }
        row("Preview rotation offset", "${prefs.getInt("rot_offset", 0)} deg  (preview ${lastFinalRot} deg)") {
            val v = listOf(0, 90, 180, 270)
            choose("Added to the angle the app derives for this camera and display. The derived angle is ${lastDerivedRot} deg here, so the preview becomes ${v.map { (lastDerivedRot + it) % 360 }.joinToString(" / ")} for the four choices.",
                    v.map { "$it deg" }, v.indexOf(prefs.getInt("rot_offset", 0)).coerceAtLeast(0)) {
                prefs.edit().putInt("rot_offset", v[it]).apply()
                ui.post { configureTransform() }
                msg("Preview rotation offset " + v[it] + " deg, preview " + ((lastDerivedRot + v[it]) % 360) + " deg")
            }
        }
        settingsList.addView(TextView(this).apply { text = capsInfo; textSize = 12f; setTextColor(DIM); setPadding(dp(4), dp(4), dp(4), dp(4)) })
        section("About")
        settingsList.addView(TextView(this).apply { text = "ProCam 1.0.1"; textSize = 12f; setTextColor(DIM) })
    }

    private val calibFrames = ArrayList<android.graphics.Bitmap>()

    private fun currentLensId(): String = cam?.lenses?.getOrNull(cam?.lensIndex ?: 0)?.id ?: ""

    private fun defectMapStatus(): String {
        val m = DefectMap.load(this, currentLensId()) ?: return "not mapped - tap to map"
        val when_ = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                .format(java.util.Date(m.createdAt))
        return "${m.count} pixels, " + when_
    }

    /**
     * Builds the map of pixels that come out dark, from the still capture path itself.
     *
     * The preview is only ever used to aim: a map taken from the preview could sit on different
     * pixels once a photo is cropped, scaled or rotated, and would then put corrections in the
     * wrong places. These shots are the camera's own JPEGs, the same bytes the still path processes,
     * and the photos themselves are not saved.
     */
    private fun calibrateDefects() {
        val lensId = currentLensId()
        val existing = DefectMap.load(this, lensId)
        android.app.AlertDialog.Builder(this)
                .setTitle("Map pixels that come out dark")
                .setMessage("Take 3 photos of a plain bright surface - a white wall, a ceiling, or the sky - " +
                        "moving the phone slightly between them.\n\n" +
                        "The photos are not saved. Only the map is kept, for this camera.\n\n" +
                        (if (existing != null) "This camera already has a map of ${existing.count} pixels; " +
                                "mapping again replaces it." else "This camera has no map yet."))
                .setPositiveButton("Start") { _, _ -> startCalibration(lensId) }
                .setNeutralButton("Delete map") { _, _ ->
                    DefectMap.clear(this, lensId)
                    msg("Map deleted for this camera")
                }
                .setNegativeButton("Cancel", null)
                .show()
    }

    private fun startCalibration(lensId: String) {
        val c = cam ?: return
        calibFrames.clear()
        c.calibSink = { bytes ->
            ui.post {
                val bmp = try {
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                } catch (_: Throwable) { null }
                if (bmp == null) {
                    msg("That shot could not be read - try again")
                } else {
                    calibFrames.add(bmp)
                    val n = calibFrames.size
                    if (n < 3) msg("Shot $n of 3 - move the phone slightly and shoot the same plain surface again")
                    else { cam?.calibSink = null; finishCalibration(lensId) }
                }
            }
        }
        msg("Shot 1 of 3: a plain bright surface. Move the phone slightly before each shot.")
    }

    private fun finishCalibration(lensId: String) {
        val frames = ArrayList(calibFrames)
        calibFrames.clear()
        if (frames.size < 3) { msg("Mapping stopped - ${frames.size} of 3 shots"); return }
        val map = DefectMap.build(frames)
        if (map == null) { msg("Mapping failed - the shots were different sizes"); return }
        val per = map.perFrame.joinToString("/")
        if (map.fieldMean < 120) {
            msg("Too dark to map (brightness ${map.fieldMean}). Point at a bright wall or the sky and try again")
            return
        }
        if (map.fieldContrast > 22) {
            msg("That surface is too busy (contrast ${map.fieldContrast}). Use a plain, flat, bright surface")
            return
        }
        val best = map.perFrame.maxOrNull() ?: 0
        if (map.count == 0) {
            msg("No pixel came out dark in all 3 shots (per shot $per). Nothing stored")
            return
        }
        // Repeatability: a spot that is really in the camera lands on the same pixels in every shot.
        // If the shots disagree, the specks are in the scene and a map would put corrections on the
        // wrong pixels.
        if (best > 0 && map.count < best * 0.4) {
            msg("The dark spots moved between shots ($per, common ${map.count}), so they are in what you " +
                    "were pointing at rather than in the camera. Nothing stored")
            return
        }
        map.save(this, lensId)
        msg("Mapped ${map.count} pixels that come out dark (per shot $per, brightness ${map.fieldMean})")
        android.util.Log.i("ProCam", "defect map lens=$lensId count=${map.count} perFrame=$per")
    }

    private fun generateFrames() {
        val c = cam ?: return
        if (genBusy) return
        val src = c.lastVideoFile()
        if (!src.exists()) { msg("No recorded video to process yet"); return }
        val target = if (genFps > 0) genFps else 45
        genBusy = true
        Thread {
            val out = java.io.File(cacheDir, "gen_tmp.mp4")
            var ok = false
            try { ok = FrameGen.run(src, out, target) { p -> ui.post { msg("Generating $target fps... $p%") } } } catch (e: Throwable) { ui.post { msg("Frame generation failed: ${e.message}. Original video is untouched") } }
            if (ok) {
                try {
                    val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
                    val (os, label) = Media.open(this, "PC_${stamp}_${target}fps.mp4", "video/mp4", true)
                    out.inputStream().use { i -> os.use { o -> i.copyTo(o) } }
                    ui.post { msg("Saved generated video: $label") }
                } catch (e: Exception) { ui.post { msg("Save failed: ${e.message}") } }
            } else ui.post { if (!status.text.startsWith("Frame generation failed")) msg("Frame generation did not complete. Original video is untouched") }
            out.delete()
            genBusy = false
        }.start()
    }

    private val cam2Listener = object : CameraController.Listener {
        override fun onMessage(m: String) { ui.post { msg("Front camera: $m") } }
        override fun onOpened() { ui.post { configureTransform() }; ui.postDelayed({ configureTransform() }, 350) }
        override fun onRecordingState(recording: Boolean) {}
        override fun onVideoSaved() {}
        override fun onPhotoSaved(uri: android.net.Uri?, label: String) { ui.post { msg("Front: $label") } }
    }

    /** True when this phone advertises a concurrent combination for our camera plus one opposite. */
    private fun dualSupported(): Boolean {
        val c = cam ?: return false
        return try { c.concurrentWith(front = !c.isFront()) != null } catch (_: Exception) { false }
    }

    private fun setDual(on: Boolean) {
        val c = cam ?: return
        if (on) {
            if (!dualSupported()) {
                msg("This phone does not report two cameras running at the same time. Nothing to switch on")
                return
            }
            val wantFront = !c.isFront()
            val c2 = CameraController(this, cam2Listener, 1)
            val idx = c2.lenses.indexOfFirst { it.front == wantFront }
            if (idx < 0) { msg("No second camera found for the pair"); return }
            c2.lensIndex = idx
            applyCamPrefs(c2)
            c2.orientation = orientationTracker
            c2.videoMode = c.videoMode
            cam2 = c2
            dualOn = true
            texture2?.visibility = View.VISIBLE
            val st = texture2?.surfaceTexture
            if (st != null && texture2?.isAvailable == true) c2.open(st)
            msg("Two cameras: " + c.lenses[c.lensIndex].short + " + " + c2.lenses[idx].short +
                ". Video records on the main one; the second one previews")
        } else {
            dualOn = false
            cam2?.release(); cam2 = null
            texture2?.visibility = View.GONE
            msg("Two cameras off")
        }
        prefs.edit().putBoolean("dual", dualOn).apply()
    }

    private fun nextLensUnused() {
        val c = cam ?: return
        c.lensIndex = (c.lensIndex + 1) % c.lenses.size
        c.manual.zoom = 1f; c.manual.tapAf = null; c.manual.focusDiopter = null
        startCamera()
    }

    private fun toggleManualSensor(on: Boolean) {
        val c = cam ?: return
        if (!c.hasManualSensor()) { msg("This camera does not allow manual ISO/shutter (EV, focus, WB still work)"); return }
        manualOn = on
        if (on) {
            c.manual.iso = (c.lastIso() ?: 200).coerceIn(c.isoRange().lower, c.isoRange().upper)
            c.manual.exposureNs = (c.lastExposure() ?: 10_000_000L)
        } else { c.manual.iso = null; c.manual.exposureNs = null }
        c.applyRepeating()
    }

    private fun cycleWb() { wbIdx = (wbIdx + 1) % wbModes.size; cam?.manual?.wb = wbModes[wbIdx].second; wbBtn.text = "WB " + wbModes[wbIdx].first; cam?.applyRepeating() }

    // ---- slider mapping ----
    private fun select(p: Param) {
        selected = p
        val c = cam ?: return
        when (p) {
            Param.ISO -> { val r = c.isoRange(); val v = c.manual.iso ?: c.lastIso() ?: r.lower; slider.progress = (log01(v.toDouble(), r.lower.toDouble(), r.upper.toDouble()) * 1000).toInt(); sliderLabel.text = "ISO $v" + if (!manualOn) " (not available)" else "" }
            Param.SHUTTER -> { val e = c.manual.exposureNs ?: c.lastExposure() ?: 10_000_000L; slider.progress = (log01(e.toDouble(), exMin(c), exMax(c)) * 1000).toInt(); sliderLabel.text = "Shutter ${fmtShutter(e)}" + if (!manualOn) " (not available)" else "" }
            Param.FOCUS -> { val mf = c.minFocusDiopter(); val d = c.manual.focusDiopter ?: c.lastFocus() ?: 0f; slider.progress = if (mf > 0) (d / mf * 1000).toInt() else 0; sliderLabel.text = if (mf <= 0) "Fixed focus lens" else "Focus " + fmtFocus(d) + if (c.manual.focusDiopter == null) " (AF)" else " (manual)" }
            Param.EV -> { val r = c.evRange(); slider.progress = if (r.upper > r.lower) ((c.manual.evIndex - r.lower).toFloat() / (r.upper - r.lower) * 1000).toInt() else 0; sliderLabel.text = "EV " + String.format("%+.1f", c.manual.evIndex * c.evStep()) + if (manualOn) " (ignored with manual ISO/shutter)" else "" }
        }
    }

    private fun onSlider(f: Float) {
        val c = cam ?: return
        when (selected) {
            Param.ISO -> { if (!manualOn) return; val r = c.isoRange(); val v = exp01(f, r.lower.toDouble(), r.upper.toDouble()).roundToInt(); c.manual.iso = v; sliderLabel.text = "ISO $v" }
            Param.SHUTTER -> { if (!manualOn) return; val e = exp01(f, exMin(c), exMax(c)).toLong(); c.manual.exposureNs = e; sliderLabel.text = "Shutter ${fmtShutter(e)}" }
            Param.FOCUS -> { val mf = c.minFocusDiopter(); if (mf <= 0f) return; val d = f * mf; c.manual.focusDiopter = d; c.manual.tapAf = null; sliderLabel.text = "Focus " + fmtFocus(d) + " (manual)" }
            Param.EV -> { val r = c.evRange(); c.manual.evIndex = r.lower + (f * (r.upper - r.lower)).roundToInt(); sliderLabel.text = "EV " + String.format("%+.1f", c.manual.evIndex * c.evStep()) }
        }
        c.applyRepeating()
    }

    private fun exMin(c: CameraController) = c.exposureRange().lower.toDouble()
    private fun exMax(c: CameraController): Double {
        val cap = if (c.videoMode) 1e9 / (c.videoOption?.fps ?: 30) else 1e9
        return minOf(c.exposureRange().upper.toDouble(), cap)
    }
    private fun log01(v: Double, lo: Double, hi: Double): Double = if (hi <= lo) 0.0 else (ln(v.coerceIn(lo, hi)) - ln(lo)) / (ln(hi) - ln(lo))
    private fun exp01(f: Float, lo: Double, hi: Double): Double = exp(ln(lo) + f * (ln(hi) - ln(lo)))
    private fun fmtShutter(ns: Long): String { val s = ns / 1e9; return if (s >= 0.5) String.format("%.1fs", s) else "1/" + (1.0 / s).roundToInt() }
    private fun fmtFocus(d: Float): String = if (d < 0.05f) "inf" else String.format("%.2fm", 1f / d)
}
