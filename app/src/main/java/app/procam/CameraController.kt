package app.procam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class LensInfo(val id: String, var label: String, val front: Boolean, var short: String = label, var macroScore: Float = 0f, val details: String = "") { var autoShort: String = short }
class VideoOption(val size: Size, val fps: Int) { override fun toString() = "${if (size.height >= 2160) "4K" else "${size.height}p"} ${fps}fps" }
enum class CamMode(val label: String) {
    AUTO("Auto"), MANUAL("Manual"), CINEMATIC("Cinematic"), NIGHT("Night"), MOTION("Motion"),
    PORTRAIT("Portrait"), LANDSCAPE("Landscape"), MACRO("Macro"), ASTRO("Astro")
}
enum class PhotoFormat(val label: String) { JPEG("JPEG"), RAW("RAW"), RAW_JPEG("RAW+JPG") }

/** Manual state. Null = automatic. */
class Manual {
    var iso: Int? = null
    var exposureNs: Long? = null
    var focusDiopter: Float? = null
    var wb: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO
    var evIndex: Int = 0
    var zoom: Float = 1f
    var metering: Int = 0 // 0 average, 1 center, 2 spot
    var tapAf: android.graphics.PointF? = null // normalized 0..1 in portrait view space
}

class CameraController(private val ctx: Context, private val listener: Listener, val slot: Int = 0) {
    interface Listener {
        fun onMessage(msg: String)
        fun onOpened()
        fun onRecordingState(recording: Boolean)
        fun onVideoSaved()
        /** Photo finished saving (processing included). uri is null when the save failed. */
        fun onPhotoSaved(uri: android.net.Uri?, label: String) {}
        /** A captured photo entered the processing queue, or finished. */
        fun onProcessing(running: Boolean) {}
    }

    /**
     * When set, a photo is handed over as the camera's own JPEG bytes and is not saved or
     * processed. Used to build the dead-pixel map from the same capture path that makes the stills.
     */
    var calibSink: ((ByteArray) -> Unit)? = null

    /** Set by the activity: where a capture intent wants its result written. */
    var captureReturnUri: android.net.Uri? = null

    /** True when this camera reports optical stabilisation as available. */
    fun hasOis(): Boolean = hasMode<Unit>(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)

    /** True when this camera reports electronic (video) stabilisation as available. */
    fun hasEis(): Boolean = hasMode<Unit>(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)

    /**
     * Freezes focus where it is now, so a double tap holds the whole camera still.
     * LENS_FOCUS_DISTANCE is in dioptres, the same unit the manual focus control uses.
     */
    fun lockFocusAtCurrent(): Boolean {
        val d = lastResult?.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: return false
        if (d <= 0f) return false
        manual.focusDiopter = d
        return true
    }

    /** Back to automatic exposure, focus and white balance, metering at the given point. */
    fun backToAuto(tapX: Float? = null, tapY: Float? = null) {
        manual.iso = null
        manual.exposureNs = null
        manual.focusDiopter = null
        aeLock = false
        awbLock = false
        if (tapX != null && tapY != null) manual.tapAf = android.graphics.PointF(tapX, tapY) else manual.tapAf = null
        applyRepeating()
    }

    /** Sensor-based device rotation, so a portrait shot is stored portrait. */
    var orientation: OrientationTracker? = null

    /** Set when a 60fps+ high-speed session is actually in use. */
    private var highSpeed = false
    private var highSpeedFailed = false

    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("cam").also { it.start() }
    private val handler = Handler(thread.looper)

    val lenses: List<LensInfo>
    var lensIndex = 0
    lateinit var chars: CameraCharacteristics
    var device: CameraDevice? = null
    var session: CameraCaptureSession? = null

    val manual = Manual()
    var videoMode = false
    var photoFormat = PhotoFormat.JPEG
    var videoOption: VideoOption? = null
    var displayRotation = 0
    var camMode = CamMode.AUTO
    var flashMode = 0 // 0 off, 1 auto, 2 on, 3 torch
    var jpegQuality = 97
    var codecPref = 0 // 0 auto, 1 HEVC, 2 H.264
    var bitrateMult = 1.0f
    var videoStab = true
    var bracketOn = false
    var nrPref = 0; var edgePref = 0 // 0 auto, 1 off, 2 fast, 3 high quality
    var tonePref = 0 // 0 auto(HQ for stills), 1 fast
    var distortionHQ = true; var aberrationHQ = true; var hotPixelHQ = true; var shadingHQ = true
    var ois = true
    /**
     * Off by default. When on, a frame that is clipping gets less exposure and the midtones are
     * lifted afterwards, so a bright window stops burning out at the cost of a slightly darker,
     * slightly noisier frame.
     */
    var highlightProtect = false
    /** How much of the last analysed frame was clipped, 0..1, fed by the analyser. */
    var clipFrac = 0f
    /**
     * Off by default. When on, the exposure is held to at most 1/fps for video and ISO carries the
     * brightness, so the camera cannot drop to a slower cadence in low light. Costs noise.
     */
    var steadyFps = false
    var antibanding = 0 // 0 auto, 1 50Hz, 2 60Hz, 3 off
    var aeLock = false; var awbLock = false
    var afPref = 0 // 0 continuous, 1 single (tap), 2 macro-prefer
    var faceDetect = false
    var audioBitrate = 192_000
    var previewCap = 1280
    var macroMissing = false
    var flashLevel = 1 // torch / manual flash power level, 1..max (Android 15+ devices only)
    var strobeHz = 4
    var preflashMs = 900
    private var strobePhase = false
    private val strobeRun = object : Runnable {
        override fun run() {
            if (flashMode != 5) return
            strobePhase = !strobePhase
            applyRepeating()
            handler.postDelayed(this, (500L / strobeHz.coerceIn(1, 10)))
        }
    }
    fun flashMaxLevel(): Int = if (Build.VERSION.SDK_INT >= 35) (chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1) else 1
    /** Modes: 0 off, 1 auto, 2 on, 3 torch, 4 manual power (photo), 5 strobe. */
    fun setFlash(mode: Int) {
        flashMode = mode
        handler.removeCallbacks(strobeRun)
        strobePhase = false
        if (mode == 5) handler.post(strobeRun) else applyRepeating()
    }
    /** Uri of the most recent saved clip, for capture intents and the thumbnail. */
    var lastVideoUri: android.net.Uri? = null

    fun lastVideoFile() = java.io.File(ctx.getExternalFilesDir(null), if (slot == 0) "last.mp4" else "last_$slot.mp4")
    var autoAdjust = false
    private var autoEv = 0
    private var autoEvF = 0f

    private var physId: String? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var recordFile: java.io.File? = null
    var recording = false
        private set
    private var lastResult: TotalCaptureResult? = null

    private val physicalParent = HashMap<String, String>()

    init {
        val ids = LinkedHashSet<String>()
        ids.addAll(mgr.cameraIdList)
        if (Build.VERSION.SDK_INT >= 28) {
            for (id in mgr.cameraIdList) {
                try {
                    for (pid in mgr.getCameraCharacteristics(id).physicalCameraIds) if (!ids.contains(pid)) { ids.add(pid); physicalParent[pid] = id }
                } catch (_: Exception) {}
            }
        }
        // Some vendors keep extra (macro/depth-less) cameras out of the public list but still answer queries.
        for (i in 0..9) {
            val id = i.toString()
            if (ids.contains(id)) continue
            try { mgr.getCameraCharacteristics(id); ids.add(id) } catch (_: Exception) {}
        }
        val list = mutableListOf<Pair<Float, LensInfo>>()
        for (id in ids) {
            val c = try { mgr.getCameraCharacteristics(id) } catch (_: Exception) { continue }
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue
            if (c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) == null) continue
            val front = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
            val ss = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val eq = if (ss != null && ss.width > 0) (fl * 36f / ss.width).toInt() else 0
            val mf = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val hyper = c.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE) ?: 0f
            val score = maxOf(mf, hyper)
            val arr = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val mp = if (arr != null) arr.width.toLong() * arr.height / 1_000_000f else 0f
            val tiny = !front && mp > 0.1f && mp <= 5.5f
            val close = if (tiny) " macro" else ""
            val label = (if (front) "Back".let { "Front" } else "Back") + (if (eq > 0) " ${eq}mm" else "") + close + " [$id]"
            val short = when {
                front -> "Selfie"
                tiny -> "Macro"
                eq in 1..19 -> "Ultra-wide"
                eq >= 60 -> "Tele"
                else -> "Main"
            }
            val details = "id $id${physicalParent[id]?.let { " (physical of $it)" } ?: ""}: ${if (front) "front" else "back"}, ${eq}mm eq, ${"%.1f".format(mp)}MP, minFocus ${"%.1f".format(mf)}D, hyperfocal ${"%.1f".format(hyper)}D, flash ${c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)}, level ${c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)}"
            list.add(Pair(if (front) 1000f else fl, LensInfo(id, label, front, short, if (tiny) 100f else 0f, details)))
        }
        lenses = list.sortedBy { it.first }.map { it.second }
        val firstBack = lenses.indexOfFirst { !it.front }
        lensIndex = if (firstBack >= 0) firstBack else 0
    }

    /** Applies user-chosen roles (camera id -> name). A role named Macro makes Macro mode use that camera. */
    fun applyRoles(roles: Map<String, String>) {
        for (l in lenses) {
            val r = roles[l.id]
            l.short = r ?: l.autoShort
            l.macroScore = if (r != null) (if (r.equals("Macro", true)) 100f else 0f) else if (l.autoShort == "Macro") 100f else 0f
        }
    }

    // ---- capabilities ----
    fun hasFlash() = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    fun hasManualSensor() = (chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf())
        .contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    fun hasRaw() = (chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf())
        .contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
        (chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true)
    fun isoRange(): Range<Int> = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 800)
    fun exposureRange(): Range<Long> = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(1_000_000L, 100_000_000L)
    fun minFocusDiopter(): Float = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    fun evRange(): Range<Int> = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    fun evStep(): Float = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    fun maxZoom(): Float {
        if (Build.VERSION.SDK_INT >= 30) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { return it.upper.coerceAtMost(10f) }
        }
        return (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f).coerceAtMost(10f)
    }
    private fun map(): StreamConfigurationMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
    fun sensorOrientation() = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    fun isFront() = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT

    /** True when this camera advertises a high-speed capture mode that matches size and fps. */
    fun highSpeedSupported(opt: VideoOption): Boolean = try {
        if (Build.VERSION.SDK_INT < 26) false else {
            val sizes = map().highSpeedVideoSizes ?: emptyArray()
            val ranges = map().highSpeedVideoFpsRanges ?: emptyArray()
            sizes.any { it.width == opt.size.width && it.height == opt.size.height } &&
                ranges.any { it.upper >= opt.fps && it.lower <= opt.fps }
        }
    } catch (_: Exception) { false }

    fun videoOptions(): List<VideoOption> {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
        val fpsList = listOf(24, 30, 60, 120).filter { f -> ranges.any { it.upper >= f && it.lower <= f } }
        val sizes = map().getOutputSizes(MediaRecorder::class.java)?.filter {
            (it.height == 4320 || it.height == 2160 || it.height == 1080 || it.height == 720) && it.width * 9 == it.height * 16
        }?.sortedByDescending { it.height } ?: emptyList()
        val out = mutableListOf<VideoOption>()
        for (s in sizes) for (f in fpsList) {
            // 4K60 is rarely supported with MediaRecorder; only offer when the frame duration allows it.
            val minDur = map().getOutputMinFrameDuration(MediaRecorder::class.java, s)
            if (minDur > 0 && 1_000_000_000L / minDur < f - 1) continue
            out.add(VideoOption(s, f))
        }
        return out
    }

    /** Preview size: 4:3 for photo, 16:9 for video, at most 1920x1080. */
    fun previewSize(): Size {
        val sizes = map().getOutputSizes(SurfaceTexture::class.java).filter { it.width <= previewCap && it.height <= (previewCap * 9 / 16).coerceAtLeast(720).let { h -> if (videoMode) h else previewCap * 3 / 4 } }
        val wantRatio = if (videoMode) 16.0 / 9 else 4.0 / 3
        val best = sizes.filter { abs(it.width.toDouble() / it.height - wantRatio) < 0.02 }.maxByOrNull { it.width * it.height }
        return best ?: sizes.maxByOrNull { it.width * it.height } ?: Size(1280, 720)
    }

    fun pickVideo(pref: Int): VideoOption? {
        val all = videoOptions()
        return all.firstOrNull { it.fps == pref } ?: all.firstOrNull { it.fps == 30 } ?: all.firstOrNull()
    }

    /** Applies a shooting-mode preset. Caller must reopen the camera afterwards. */
    fun setMode(mode: CamMode) {
        camMode = mode
        manual.iso = null; manual.exposureNs = null; manual.focusDiopter = null; manual.tapAf = null
        manual.evIndex = 0; manual.zoom = 1f; manual.metering = 0; manual.wb = CaptureRequest.CONTROL_AWB_MODE_AUTO
        autoEv = 0; autoEvF = 0f
        when (mode) {
            CamMode.CINEMATIC -> { videoMode = true }
            CamMode.PORTRAIT, CamMode.LANDSCAPE, CamMode.MACRO, CamMode.ASTRO -> videoMode = false
            else -> {}
        }
        macroMissing = false
        if (mode == CamMode.MACRO) {
            var best = -1; var bestScore = 0f
            for ((i, l) in lenses.withIndex()) if (!l.front && l.macroScore > bestScore) { bestScore = l.macroScore; best = i }
            if (best >= 0) lensIndex = best else {
                macroMissing = true
                var bf = -1; var bd = -1f
                for ((i, l) in lenses.withIndex()) {
                    if (l.front) continue
                    val d = mgr.getCameraCharacteristics(l.id).get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    if (d > bd) { bd = d; bf = i }
                }
                if (bf >= 0) lensIndex = bf
            }
        }
        if (mode == CamMode.PORTRAIT) pendingZoom = 2f
        pendingVideoPref = when (mode) { CamMode.CINEMATIC -> 24; CamMode.MOTION -> 60; else -> 30 }
    }
    private var pendingZoom: Float? = null
    private var pendingVideoPref = 30

    /** Feed luma stats of the preview; nudges exposure compensation toward a balanced histogram. */
    fun autoAdjustStep(mean: Float, clipFrac: Float) {
        this.clipFrac = clipFrac
        if (camMode == CamMode.MANUAL || manual.iso != null) return
        if (!autoAdjust && !highlightProtect) return
        val step = evStep()
        if (step <= 0f) return
        val m = mean.coerceAtLeast(8f)
        // Two independent reasons to move the exposure: keeping the histogram balanced, and keeping
        // the highlights off the ceiling. Either can be on without the other.
        var want = if (autoAdjust) (Math.log((118.0 / m)) / Math.log(2.0)).toFloat() * 0.8f else 0f
        if (autoAdjust) want -= clipFrac * 8f
        if (highlightProtect && clipFrac > 0.02f) want -= 0.35f + clipFrac * 4f
        want = want.coerceIn(-2f, 2f)
        autoEvF = autoEvF * 0.92f + want * 0.08f
        val idx = Math.round(autoEvF / step)
        if (idx != autoEv) { autoEv = idx; applyRepeating() }
    }
    fun resetAuto() { autoEv = 0; autoEvF = 0f }

    // ---- lifecycle ----
    @SuppressLint("MissingPermission")
    fun open(st: SurfaceTexture) {
        close()
        val lens = lenses.getOrNull(lensIndex) ?: run { listener.onMessage("No camera found"); return }
        chars = mgr.getCameraCharacteristics(lens.id)
        if (videoOption == null || !videoOptions().any { it.toString() == videoOption.toString() }) videoOption = pickVideo(30)
        if (!hasRaw() && photoFormat != PhotoFormat.JPEG) photoFormat = PhotoFormat.JPEG
        pendingZoom?.let { manual.zoom = it.coerceIn(1f, maxZoom()); pendingZoom = null }
        if (pendingVideoPref != 30 || camMode == CamMode.CINEMATIC) videoOption = pickVideo(pendingVideoPref)
        val ps = previewSize()
        st.setDefaultBufferSize(ps.width, ps.height)
        previewSurface = Surface(st)
        try {
            val openId = if (mgr.cameraIdList.contains(lens.id)) lens.id else (physicalParent[lens.id] ?: lens.id)
            physId = if (openId != lens.id) lens.id else null
            mgr.openCamera(openId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { device = d; createSession(); listener.onOpened() }
                override fun onDisconnected(d: CameraDevice) { d.close(); device = null }
                override fun onError(d: CameraDevice, e: Int) { d.close(); device = null; listener.onMessage("Camera error $e") }
            }, handler)
        } catch (e: Exception) { listener.onMessage("Open failed: ${e.message}") }
    }

    fun close() {
        handler.removeCallbacks(strobeRun)
        if (recording) stopRecording()
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        previewSurface?.release(); previewSurface = null
    }

    fun release() { close(); thread.quitSafely() }

    /** Re-create the session (mode / format / video option change). */
    fun reconfigure() { if (device != null) createSession() }

    private fun createSession() {
        val dev = device ?: return
        val ps = previewSurface ?: return
        try { session?.close() } catch (_: Exception) {}
        session = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        val targets = mutableListOf(ps)
        val st = null
        if (videoMode) {
            val opt = videoOption
            if (opt == null) { listener.onMessage("No video size available"); return }
            setupRecorder(opt)
            targets.add(recorder!!.surface)
        } else {
            val jsz = map().getOutputSizes(ImageFormat.JPEG).maxByOrNull { it.width.toLong() * it.height }!!
            jpegReader = ImageReader.newInstance(jsz.width, jsz.height, ImageFormat.JPEG, 3).also { targets.add(it.surface) }
            if (photoFormat != PhotoFormat.JPEG && hasRaw()) {
                val rsz = map().getOutputSizes(ImageFormat.RAW_SENSOR).maxByOrNull { it.width.toLong() * it.height }!!
                rawReader = ImageReader.newInstance(rsz.width, rsz.height, ImageFormat.RAW_SENSOR, 3).also { targets.add(it.surface) }
            }
        }
        val opt = if (videoMode) videoOption else null
        val wantHighSpeed = opt != null && opt.fps >= 60 && !highSpeedFailed && highSpeedSupported(opt)
        try {
            val cb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s; highSpeed = s is CameraConstrainedHighSpeedCaptureSession; applyRepeating()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (wantHighSpeed) {
                        // fall back to an ordinary session rather than leaving him with no preview
                        highSpeedFailed = true
                        listener.onMessage("60fps high-speed mode is not available on this camera; using the normal session")
                        handler.post { createSession() }
                    } else listener.onMessage("Session config failed for this mode; try another format/resolution")
                }
            }
            val pid = physId
            if (wantHighSpeed) {
                dev.createConstrainedHighSpeedCaptureSession(targets, cb, handler)
            } else if (pid != null && Build.VERSION.SDK_INT >= 28) {
                val cfgs = targets.map { t -> android.hardware.camera2.params.OutputConfiguration(t).also { it.setPhysicalCameraId(pid) } }
                dev.createCaptureSessionByOutputConfigurations(cfgs, cb, handler)
            } else dev.createCaptureSession(targets, cb, handler)
        } catch (e: Exception) {
            highSpeedFailed = true
            listener.onMessage("Session error: ${e.message}")
        }
    }

    // ---- request building ----
    private fun <T> hasMode(key: CameraCharacteristics.Key<IntArray>, v: Int) = (chars.get(key) ?: intArrayOf()).contains(v)

    private fun sceneFor(): Int? {
        val want = when (camMode) {
            CamMode.NIGHT -> CaptureRequest.CONTROL_SCENE_MODE_NIGHT
            CamMode.MOTION -> CaptureRequest.CONTROL_SCENE_MODE_SPORTS
            CamMode.PORTRAIT -> CaptureRequest.CONTROL_SCENE_MODE_PORTRAIT
            CamMode.LANDSCAPE -> CaptureRequest.CONTROL_SCENE_MODE_LANDSCAPE
            else -> return null
        }
        return if (hasMode<Unit>(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES, want)) want else null
    }

    private fun modeEvStops(): Float = when (camMode) {
        CamMode.NIGHT -> if (sceneFor() == null) 1.0f else 0f
        CamMode.LANDSCAPE -> -0.3f
        else -> 0f
    }

    private fun applyCommon(b: CaptureRequest.Builder, forVideo: Boolean, still: Boolean = false, highSpeed: Boolean = false) {
        val m = manual
        var iso = m.iso
        var exp = m.exposureNs
        if (camMode == CamMode.ASTRO && !forVideo && hasManualSensor()) {
            iso = isoRange().upper.coerceAtMost(3200)
            exp = exposureRange().upper.coerceAtMost(4_000_000_000L)
        }
        var pinned = false
        if (steadyFps && forVideo && !highSpeed && iso == null && exp == null && hasManualSensor()) {
            // AE keeps asking for a longer exposure than the frame rate allows in low light, and the
            // camera answers by slowing the cadence. Pin the exposure to the frame budget instead and
            // hand the difference to ISO. Only when AE is actually over budget, so a bright scene is
            // left to the camera.
            val fps = videoOption?.fps ?: 30
            val cap = 1_000_000_000L / fps
            val curE = lastExposure()
            val curI = lastIso()
            if (curE != null && curI != null && curE > cap) {
                val ratio = curE.toDouble() / cap.toDouble()
                val wantIso = Math.round(curI * ratio).toInt().coerceIn(isoRange().lower, isoRange().upper)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, cap)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, wantIso)
                pinned = true
            }
        }
        if (pinned) {
            // exposure already set above; nothing more to do for exposure
        } else if (hasManualSensor() && iso != null && exp != null) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(isoRange().lower, isoRange().upper))
            var e = exp.coerceIn(exposureRange().lower, exposureRange().upper)
            if (forVideo) { val fps = videoOption?.fps ?: 30; e = e.coerceAtMost(1_000_000_000L / fps) }
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, e)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            val extra = if (evStep() > 0f) Math.round(modeEvStops() / evStep()) else 0
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (m.evIndex + autoEv + extra).coerceIn(evRange().lower, evRange().upper))
        }
        applyModeAndQuality(b, forVideo, still, pinned || (iso != null && exp != null), highSpeed)
        if (forVideo) {
            val opt = videoOption
            if (opt != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(opt.fps, opt.fps))
        }
        val fd = m.focusDiopter
        if (fd != null && minFocusDiopter() > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd.coerceIn(0f, minFocusDiopter()))
        } else {
            val modes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            val want = if (forVideo) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            if ((camMode == CamMode.MACRO || afPref == 2) && modes.contains(CaptureRequest.CONTROL_AF_MODE_MACRO)) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO)
            else if (afPref == 1 && modes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)) b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            else if (modes.contains(want)) b.set(CaptureRequest.CONTROL_AF_MODE, want)
        }
        val wbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
        b.set(CaptureRequest.CONTROL_AWB_MODE, if (wbModes.contains(m.wb)) m.wb else CaptureRequest.CONTROL_AWB_MODE_AUTO)
        applyZoom(b)
        applyRegions(b)
    }

    private fun applyRegions(b: CaptureRequest.Builder) {
        val a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        fun region(nx: Float, ny: Float, frac: Float): android.hardware.camera2.params.MeteringRectangle {
            // Map portrait view coords to sensor coords (assumes sensor orientation 90 / 270).
            val so = sensorOrientation()
            var sx = nx; var sy = ny
            when (so) {
                90 -> { sx = ny; sy = 1f - nx }
                270 -> { sx = 1f - ny; sy = nx }
                180 -> { sx = 1f - nx; sy = 1f - ny }
            }
            if (isFront() && (so == 90 || so == 270)) sy = 1f - sy
            val half = (minOf(a.width(), a.height()) * frac / 2).toInt()
            val cx = a.left + (sx * a.width()).toInt(); val cy = a.top + (sy * a.height()).toInt()
            val r = Rect((cx - half).coerceAtLeast(a.left), (cy - half).coerceAtLeast(a.top), (cx + half).coerceAtMost(a.right - 1), (cy + half).coerceAtMost(a.bottom - 1))
            return android.hardware.camera2.params.MeteringRectangle(r, 1000)
        }
        val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val tap = manual.tapAf
        if (maxAe > 0) {
            val r = when {
                tap != null && manual.metering == 2 -> region(tap.x, tap.y, 0.08f)
                manual.metering == 2 -> region(0.5f, 0.5f, 0.08f)
                manual.metering == 1 -> region(0.5f, 0.5f, 0.5f)
                else -> null
            }
            if (r != null) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(r))
        }
        if (maxAf > 0 && tap != null && manual.focusDiopter == null) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region(tap.x, tap.y, 0.15f)))
    }

    private fun applyModeAndQuality(b: CaptureRequest.Builder, forVideo: Boolean, still: Boolean, manualExp: Boolean, highSpeed: Boolean = false) {
        if (hasFlash()) {
            val aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()
            val maxL = flashMaxLevel()
            fun lvl() { if (Build.VERSION.SDK_INT >= 35 && maxL > 1) b.set(CaptureRequest.FLASH_STRENGTH_LEVEL, flashLevel.coerceIn(1, maxL)) }
            if (flashMode == 3 || (flashMode == 5 && strobePhase)) { b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH); lvl() }
            else if (flashMode == 4 && still && !forVideo) { b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE); lvl() }
            else if (still && !forVideo && (flashMode == 1 || flashMode == 2)) {
                if (manualExp) { if (flashMode == 2) b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE) }
                else if (flashMode == 2 && aeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                else if (flashMode == 1 && aeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)) b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
            }
        }
        fun pick(pref: Int, hq: Int, fast: Int, off: Int, avail: CameraCharacteristics.Key<IntArray>, set: (Int) -> Unit) {
            val want = when (pref) { 1 -> off; 2 -> fast; 3 -> hq; else -> if (still) hq else return }
            if (hasMode<Unit>(avail, want)) set(want)
        }
        pick(nrPref, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY, CaptureRequest.NOISE_REDUCTION_MODE_FAST, CaptureRequest.NOISE_REDUCTION_MODE_OFF, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        pick(edgePref, CaptureRequest.EDGE_MODE_HIGH_QUALITY, CaptureRequest.EDGE_MODE_FAST, CaptureRequest.EDGE_MODE_OFF, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) { b.set(CaptureRequest.EDGE_MODE, it) }
        if (still) {
            if (hotPixelHQ && hasMode<Unit>(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
            if (tonePref == 0 && camMode != CamMode.CINEMATIC && hasMode<Unit>(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
            if (shadingHQ && hasMode<Unit>(CameraCharacteristics.SHADING_AVAILABLE_MODES, CaptureRequest.SHADING_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
            if (aberrationHQ && hasMode<Unit>(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
            if (Build.VERSION.SDK_INT >= 28 && distortionHQ && hasMode<Unit>(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        }
        // high-speed sessions reject several controls with IllegalArgumentException; skip them there
        // Optical stabilisation is the better of the two, and running both at once is not something
        // every device supports, so electronic stabilisation is only used when optics are absent.
        val useOis = !highSpeed && ois && hasOis()
        if (useOis) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        if (antibanding != 0) {
            val v = when (antibanding) { 1 -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ; 2 -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_60HZ; else -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_OFF }
            if (hasMode<Unit>(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, v)) b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, v)
        }
        if (aeLock && chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true) b.set(CaptureRequest.CONTROL_AE_LOCK, true)
        if (awbLock && chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        if (forVideo && !highSpeed && videoStab && !useOis && hasEis())
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        val scene = sceneFor()
        if (!forVideo && !manualExp && scene != null) {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
            b.set(CaptureRequest.CONTROL_SCENE_MODE, scene)
        }
        if (!forVideo && scene == null && !manualExp) {
            val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            if (ranges != null && ranges.isNotEmpty()) {
                if (camMode == CamMode.NIGHT) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, ranges.minWithOrNull(compareBy({ it.upper }, { it.lower }))!!)
                if (camMode == CamMode.MOTION) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, ranges.maxWithOrNull(compareBy({ it.upper }, { it.lower }))!!)
            }
        }
        if (camMode == CamMode.CINEMATIC && hasMode<Unit>(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)) {
            val c = floatArrayOf(0f, 0.04f, 0.25f, 0.27f, 0.5f, 0.5f, 0.75f, 0.73f, 1f, 0.96f)
            b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, android.hardware.camera2.params.TonemapCurve(c, c, c))
        }
        if ((camMode == CamMode.PORTRAIT || faceDetect) && hasMode<Unit>(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE))
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE)
    }

    private fun applyZoom(b: CaptureRequest.Builder) {
        val z = manual.zoom.coerceIn(1f, maxZoom())
        if (Build.VERSION.SDK_INT >= 30 && chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
        } else {
            val a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val cw = (a.width() / z).toInt(); val chh = (a.height() / z).toInt()
            val r = Rect(a.centerX() - cw / 2, a.centerY() - chh / 2, a.centerX() + cw / 2, a.centerY() + chh / 2)
            b.set(CaptureRequest.SCALER_CROP_REGION, r)
        }
    }

    fun applyRepeating() {
        val s = session ?: return
        val d = device ?: return
        try {
            val b = d.createCaptureRequest(if (videoMode) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface ?: return)
            if (videoMode && recording) recorder?.surface?.let { b.addTarget(it) }
            else if (videoMode) recorder?.surface?.let { b.addTarget(it) }
            applyCommon(b, videoMode, highSpeed = highSpeed)
            val cb = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) { lastResult = res }
            }
            val hs = s as? CameraConstrainedHighSpeedCaptureSession
            if (hs != null) hs.setRepeatingBurst(hs.createHighSpeedRequestList(b.build()), cb, handler)
            else s.setRepeatingRequest(b.build(), cb, handler)
        } catch (e: Exception) { listener.onMessage("Preview error: ${e.message}") }
    }

    /** Latest auto-exposure values, to seed manual sliders. */
    fun lastIso(): Int? = lastResult?.get(CaptureResult.SENSOR_SENSITIVITY)
    fun lastExposure(): Long? = lastResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
    fun lastEv(): Int? = lastResult?.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
    fun lastFocus(): Float? = lastResult?.get(CaptureResult.LENS_FOCUS_DISTANCE)

    // ---- photo ----
    /**
     * Rotation to write into the JPEG / video container.
     *
     * Uses the sensor, not the display: the activity can be locked, the screen can be off, and a
     * phone held flat still has a "which way is up". Formula is Google's Camera2 sample:
     * (sensor + device) for the front camera, (sensor - device) for the back camera, both mod 360.
     * displayRotation is only the fallback for the first moments before the sensor reports.
     */
    private fun jpegOrientation(): Int {
        val so = sensorOrientation()
        val t = orientation
        val deviceDeg = if (t != null && t.known) t.degrees else when (displayRotation) {
            Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
        }
        return if (isFront()) (so + deviceDeg) % 360 else (so - deviceDeg + 360) % 360
    }

    /**
     * Degrees the preview buffer must be rotated to be upright.
     *
     * This is the DISPLAY rotation, not the sensor one: the preview has to match the window it is
     * drawn in. The capture uses the sensor angle instead (see jpegOrientation), so a photo taken
     * with the phone turned still comes out landscape even when auto-rotate is off and the window
     * stayed portrait. Using the sensor angle for both is what left the preview sideways.
     */
    fun previewRotationDegrees(): Int {
        val so = sensorOrientation()
        val dev = when (displayRotation) {
            Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
        }
        // A front camera needs the INVERSE of the back camera's angle: with the sensor mounted at
        // 270 on his phone the preview is upright at 90, not 270. His own offset test measured
        // exactly that (base 0 + 90 = correct, 270 was upside down), so front is 360 - sensor.
        return if (isFront()) (360 - so + dev) % 360 else (so - dev + 360) % 360
    }

    /** Size the preview buffer is delivered at (sensor orientation). */
    fun previewBufferSize(): Size = previewSize()

    /** Torch on/off on the running session. Never touches the session or the recorder. */
    fun setTorch(on: Boolean): Boolean {
        if (!hasFlash()) return false
        flashMode = if (on) 3 else 0
        handler.removeCallbacks(strobeRun)
        strobePhase = false
        applyRepeating()
        return true
    }

    fun isTorchOn() = flashMode == 3 || flashMode == 5

    /** Cameras this phone will run at the same time, as pairs of ids. Empty means none. */
    fun concurrentPairs(): List<Set<String>> = try {
        if (Build.VERSION.SDK_INT >= 30) mgr.concurrentCameraIds.toList() else emptyList()
    } catch (_: Exception) { emptyList() }

    fun concurrentWith(front: Boolean): Set<String>? {
        val mine = lenses.getOrNull(lensIndex)?.id ?: return null
        for (pair in concurrentPairs()) {
            if (!pair.contains(mine)) continue
            for (id in pair) {
                if (id == mine) continue
                val c = try { mgr.getCameraCharacteristics(id) } catch (_: Exception) { continue }
                val isFront = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
                if (isFront == front) return pair
            }
        }
        return null
    }

    fun takePhoto() {
        if (bracketOn) { takeBracket(); return }
        val s = session; val d = device
        if (s != null && d != null && hasFlash() && (flashMode == 1 || flashMode == 2) && manual.iso == null) {
            try {
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(previewSurface ?: return)
                applyCommon(b, false, true)
                b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                s.capture(b.build(), null, handler)
                handler.postDelayed({ takePhotoNow() }, preflashMs.toLong())
                return
            } catch (_: Exception) {}
        }
        takePhotoNow()
    }

    private fun takePhotoNow() {
        val s = session ?: return
        val d = device ?: return
        val jr = jpegReader ?: return
        val rr = rawReader
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(jr.surface)
            if (rr != null) b.addTarget(rr.surface)
            applyCommon(b, false, true)
            b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
            b.set(CaptureRequest.JPEG_QUALITY, jpegQuality.toByte())
            var result: TotalCaptureResult? = null
            var jpegImg: Image? = null
            var rawImg: Image? = null
            val need = if (rr != null) 3 else 2
            var have = 0
            val lock = Any()
            fun done() {
                synchronized(lock) { have++; if (have < need) return }
                try {
                    val saved = mutableListOf<String>()
                    if (photoFormat != PhotoFormat.RAW || rr == null) jpegImg?.let { img ->
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        val sink = calibSink
                        if (sink != null) {
                            // Calibration: hand over the camera's own JPEG and stop here. Nothing is
                            // saved and nothing is processed, so the map is built from exactly the
                            // bytes the still path would have worked on.
                            sink(bytes)
                        } else {
                            // Metadata goes in first, so the file that gets processed already carries
                            // the orientation the camera chose. Processing runs off the UI thread.
                            val tagged = Meta.applyJpeg(ctx, bytes, chars, result, extraMeta(false))
                            val base = "PC_$stamp" + if (slot > 0) "_F" else ""
                            Meta.sidecar(ctx, base, Meta.collect(ctx, chars, result, extraMeta(false), false))?.let { saved.add(it) }
                            listener.onProcessing(true)
                            PhotoProcessor.submit(ctx, PhotoProcessor.Job(tagged, stamp, slot, captureReturnUri, bytes, isFront(),
                                    lenses.getOrNull(lensIndex)?.id ?: "", jpegOrientation())) { label, uri ->
                                listener.onProcessing(false)
                                listener.onPhotoSaved(uri, label)
                            }
                        }
                    }
                    if (rr != null && rawImg != null && result != null) {
                        val dng = DngCreator(chars, result!!)
                        dng.setOrientation(exifOrientation())
                        if (Meta.master(ctx)) {
                            Meta.location(ctx)?.let { dng.setLocation(it) }
                            dng.setDescription(Meta.asText(Meta.collect(ctx, chars, result, extraMeta(false), false)))
                        }
                        val (os, label) = Media.open(ctx, "PC_$stamp.dng", "image/x-adobe-dng", false)
                        os.use { dng.writeImage(it, rawImg!!) }; dng.close(); saved.add(label)
                    }
                    if (saved.isNotEmpty()) listener.onMessage("Saved: " + saved.joinToString(", "))
                } catch (e: Exception) {
                    listener.onMessage("Save failed: ${e.message}")
                } finally {
                    jpegImg?.close(); rawImg?.close()
                }
            }
            jr.setOnImageAvailableListener({ r -> jpegImg = r.acquireNextImage(); done() }, handler)
            rr?.setOnImageAvailableListener({ r -> rawImg = r.acquireNextImage(); done() }, handler)
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) { result = res; done() }
                override fun onCaptureFailed(ss: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) { listener.onMessage("Capture failed") }
            }, handler)
        } catch (e: Exception) { listener.onMessage("Capture error: ${e.message}") }
    }

    /** Exposure bracketing: fires 3 JPEG frames at -2/0/+2 EV (auto exposure only). */
    fun takeBracket() {
        val s = session ?: return
        val d = device ?: return
        val jr = jpegReader ?: return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val step = evStep().takeIf { it > 0f } ?: return
        val evs = listOf(-2f, 0f, 2f).map { Math.round(it / step).coerceIn(evRange().lower, evRange().upper) }
        try {
            val reqs = evs.map { ev ->
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(jr.surface)
                applyCommon(b, false, true)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
                b.set(CaptureRequest.JPEG_QUALITY, jpegQuality.toByte())
                b.build()
            }
            var n = 0
            jr.setOnImageAvailableListener({ r ->
                val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                try {
                    val buf = img.planes[0].buffer; val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                    n++
                    val (os, _) = Media.open(ctx, "PC_${stamp}_BKT$n.jpg", "image/jpeg", false)
                    os.use { it.write(Meta.applyJpeg(ctx, bytes, chars, lastResult, extraMeta(false))) }
                    if (n == 3) listener.onMessage("Saved bracket of 3")
                } finally { img.close() }
            }, handler)
            s.captureBurst(reqs, null, handler)
        } catch (e: Exception) { listener.onMessage("Bracket error: ${e.message}") }
    }

    private fun extraMeta(video: Boolean): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        try { m["lens"] = lenses[lensIndex].label + " (id " + lenses[lensIndex].id + ")" } catch (_: Exception) {}
        m["mode"] = camMode.name
        m["format"] = if (video) "video" else photoFormat.name
        if (!video) m["jpeg_quality"] = jpegQuality.toString()
        m["noise_reduction"] = nrPref.toString(); m["edge_mode"] = edgePref.toString(); m["tone_map"] = tonePref.toString()
        m["flash_mode"] = flashMode.toString(); m["ois"] = ois.toString()
        videoOption?.let { if (video) { m["video_size"] = "${it.size.width}x${it.size.height}"; m["video_fps"] = it.fps.toString() } }
        if (video) m["codec"] = when (codecPref) { 1 -> "HEVC"; 2 -> "H.264"; else -> "auto" }
        return m
    }

    private fun exifOrientation(): Int = when (jpegOrientation()) {
        90 -> android.media.ExifInterface.ORIENTATION_ROTATE_90
        180 -> android.media.ExifInterface.ORIENTATION_ROTATE_180
        270 -> android.media.ExifInterface.ORIENTATION_ROTATE_270
        else -> android.media.ExifInterface.ORIENTATION_NORMAL
    }

    // ---- video ----
    private fun setupRecorder(opt: VideoOption) {
        recorder?.release()
        val f = java.io.File(ctx.getExternalFilesDir(null), if (slot == 0) "rec_tmp.mp4" else "rec_tmp_$slot.mp4")
        recordFile = f
        val r = MediaRecorder()
        r.setAudioSource(MediaRecorder.AudioSource.MIC)
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setOutputFile(f.absolutePath)
        val px = opt.size.width.toLong() * opt.size.height
        // 60fps needs real bits: 0.10 bits/pixel was tuned for 30fps and starved the encoder,
        // which shows up as smeared detail and pulsing quality, not as dropped frames.
        val bpp = if (opt.fps >= 60) 0.15 else 0.11
        val floor = if (opt.fps >= 60) 20_000_000L else 10_000_000L
        val bitrate = (px.toDouble() * opt.fps * bpp * bitrateMult).toLong().coerceIn(floor, 200_000_000L).toInt()
        r.setVideoEncodingBitRate(bitrate)
        r.setVideoFrameRate(opt.fps)
        r.setVideoSize(opt.size.width, opt.size.height)
        r.setVideoEncoder(when (codecPref) { 1 -> MediaRecorder.VideoEncoder.HEVC; 2 -> MediaRecorder.VideoEncoder.H264; else -> if (opt.size.height >= 2160 || opt.fps > 60) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264 })
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        r.setAudioEncodingBitRate(audioBitrate)
        r.setAudioSamplingRate(48_000)
        r.setOrientationHint(jpegOrientation())
        Meta.location(ctx)?.let { try { r.setLocation(it.latitude.toFloat(), it.longitude.toFloat()) } catch (_: Exception) {} }
        r.prepare()
        recorder = r
    }

    fun startRecording() {
        if (!videoMode || recording) return
        try {
            recorder?.start()
            recording = true
            listener.onRecordingState(true)
        } catch (e: Exception) { listener.onMessage("Record start failed: ${e.message}") }
    }

    fun stopRecording() {
        if (!recording) return
        recording = false
        try { recorder?.stop() } catch (e: Exception) { listener.onMessage("Recording too short") }
        recorder?.release(); recorder = null
        listener.onRecordingState(false)
        val f = recordFile
        if (f != null && f.exists() && f.length() > 0) {
            try {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val out = Media.open(ctx, "PC_$stamp" + (if (slot > 0) "_F" else "") + ".mp4", "video/mp4", true)
                val label = out.label
                f.inputStream().use { i -> out.stream.use { o -> i.copyTo(o) } }
                lastVideoUri = out.uri
                try { f.copyTo(lastVideoFile(), true) } catch (_: Exception) {}
                f.delete()
                val sc = Meta.sidecar(ctx, "PC_$stamp", Meta.collect(ctx, chars, null, extraMeta(true), true))
                listener.onMessage("Saved: $label" + (sc?.let { ", $it" } ?: ""))
                listener.onVideoSaved()
            } catch (e: Exception) { listener.onMessage("Save failed: ${e.message}") }
        }
        // MediaRecorder surface is dead after stop; build a fresh session.
        createSession()
    }
}
