package app.procam

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ExifInterface
import android.os.Build
import android.os.Bundle
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Per-field capture metadata: EXIF in JPEGs, DNG tags, video location, optional JSON sidecar. */
object Meta {
    /** key, label, default. Every key is a boolean pref. "md_on" is the master switch. */
    val FIELDS = listOf(
        Triple("md_time", "Date and time", true),
        Triple("md_gps", "Location (GPS)", false),
        Triple("md_device", "Phone make, model and Android version", true),
        Triple("md_app", "App name and version", true),
        Triple("md_exposure", "Exposure: ISO, shutter, aperture, focal length, EV, flash, white balance", true),
        Triple("md_lens", "Camera / lens used and capture mode", true),
        Triple("md_settings", "ProCam settings (format, quality, noise reduction, sharpening, resolution)", true),
        Triple("md_sidecar", "Also save a .json file with everything (Download/ProCam)", false)
    )

    private fun ver(ctx: Context): String = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" } catch (_: Exception) { "" }
    private fun dms(v: Double): String {
        val a = Math.abs(v); val d = a.toInt(); val mf = (a - d) * 60; val m = mf.toInt(); val sec = Math.round((mf - m) * 60 * 10000)
        return "$d/1,$m/1,$sec/10000"
    }
    private fun p(ctx: Context) = ctx.getSharedPreferences("pc", Context.MODE_PRIVATE)
    fun master(ctx: Context) = p(ctx).getBoolean("md_on", true)
    fun on(ctx: Context, key: String): Boolean {
        val d = FIELDS.firstOrNull { it.first == key }?.third ?: false
        return master(ctx) && p(ctx).getBoolean(key, d)
    }

    // ---- location ----
    @Volatile private var loc: Location? = null
    private var lm: LocationManager? = null
    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) { loc = l }
        @Deprecated("old API") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }
    fun hasLocPerm(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun startLocation(ctx: Context) {
        stopLocation()
        if (!on(ctx, "md_gps") || !hasLocPerm(ctx)) return
        try {
            val m = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm = m
            for (pr in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (m.isProviderEnabled(pr)) {
                    m.getLastKnownLocation(pr)?.let { if (loc == null || it.time > loc!!.time) loc = it }
                    m.requestLocationUpdates(pr, 5000L, 0f, listener, Looper.getMainLooper())
                }
            }
        } catch (_: Exception) {}
    }
    fun stopLocation() { try { lm?.removeUpdates(listener) } catch (_: Exception) {}; lm = null }

    /** Latest fix, or null when disabled, no permission, or no fix yet. */
    fun location(ctx: Context): Location? {
        if (!on(ctx, "md_gps") || !hasLocPerm(ctx)) return null
        return loc
    }

    // ---- description ----
    private fun fmtExp(ns: Long): String = if (ns >= 1_000_000_000L) "${ns / 1e9}s" else "1/${Math.round(1e9 / ns)}s"

    /** Everything we are allowed to record, as ordered key/value pairs. */
    fun collect(ctx: Context, chars: CameraCharacteristics?, r: CaptureResult?, extra: Map<String, String>, video: Boolean): LinkedHashMap<String, String> {
        val m = LinkedHashMap<String, String>()
        val now = Date()
        if (on(ctx, "md_time")) {
            m["date_time"] = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)
            m["timezone"] = java.util.TimeZone.getDefault().id
            m["unix_ms"] = now.time.toString()
        }
        location(ctx)?.let {
            m["latitude"] = it.latitude.toString(); m["longitude"] = it.longitude.toString()
            if (it.hasAltitude()) m["altitude_m"] = it.altitude.toString()
            if (it.hasAccuracy()) m["accuracy_m"] = it.accuracy.toString()
        }
        if (on(ctx, "md_device")) {
            m["make"] = Build.MANUFACTURER; m["model"] = Build.MODEL; m["device"] = Build.DEVICE
            m["android"] = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        }
        if (on(ctx, "md_app")) m["software"] = "ProCam ${ver(ctx)}"
        if (!video && on(ctx, "md_exposure") && r != null) {
            r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { m["iso"] = it.toString() }
            r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { m["exposure_time"] = fmtExp(it) }
            r.get(CaptureResult.LENS_APERTURE)?.let { m["aperture_f"] = it.toString() }
            r.get(CaptureResult.LENS_FOCAL_LENGTH)?.let { m["focal_length_mm"] = it.toString() }
            r.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { m["focus_distance_diopters"] = it.toString() }
            r.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)?.let { m["ev_compensation_steps"] = it.toString() }
            r.get(CaptureResult.CONTROL_AWB_MODE)?.let { m["awb_mode"] = it.toString() }
            r.get(CaptureResult.FLASH_STATE)?.let { m["flash_state"] = it.toString() }
        }
        if (on(ctx, "md_lens")) extra["lens"]?.let { m["lens"] = it }.also { extra["mode"]?.let { v -> m["capture_mode"] = v } }
        if (on(ctx, "md_settings")) for ((k, v) in extra) if (k != "lens" && k != "mode") m[k] = v
        return m
    }

    fun asText(m: Map<String, String>) = m.entries.joinToString("; ") { "${it.key}=${it.value}" }

    /** Writes EXIF into JPEG bytes. Returns the original bytes if anything fails. */
    fun applyJpeg(ctx: Context, bytes: ByteArray, chars: CameraCharacteristics?, r: CaptureResult?, extra: Map<String, String>): ByteArray {
        if (!master(ctx)) return bytes
        val tmp = File(ctx.cacheDir, "exif_tmp.jpg")
        return try {
            tmp.writeBytes(bytes)
            val m = collect(ctx, chars, r, extra, false)
            val e = ExifInterface(tmp.absolutePath)
            if (on(ctx, "md_time")) {
                val d = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
                e.setAttribute(ExifInterface.TAG_DATETIME, d)
                e.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, d)
                e.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, d)
            }
            location(ctx)?.let { l ->
                e.setAttribute(ExifInterface.TAG_GPS_LATITUDE, dms(l.latitude))
                e.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (l.latitude >= 0) "N" else "S")
                e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, dms(l.longitude))
                e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (l.longitude >= 0) "E" else "W")
                if (l.hasAltitude()) {
                    e.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, "${Math.round(Math.abs(l.altitude) * 100)}/100")
                    e.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, if (l.altitude >= 0) "0" else "1")
                }
            }
            if (on(ctx, "md_device")) { e.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER); e.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL) }
            if (on(ctx, "md_app")) e.setAttribute(ExifInterface.TAG_SOFTWARE, "ProCam ${ver(ctx)}")
            if (on(ctx, "md_exposure") && r != null) {
                r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { e.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, it.toString()) }
                r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { e.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
                r.get(CaptureResult.LENS_APERTURE)?.let { e.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
                r.get(CaptureResult.LENS_FOCAL_LENGTH)?.let { e.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${Math.round(it * 1000)}/1000") }
                r.get(CaptureResult.CONTROL_AWB_MODE)?.let { e.setAttribute(ExifInterface.TAG_WHITE_BALANCE, if (it == CaptureResult.CONTROL_AWB_MODE_AUTO) "0" else "1") }
                val fired = r.get(CaptureResult.FLASH_STATE) == CaptureResult.FLASH_STATE_FIRED
                e.setAttribute(ExifInterface.TAG_FLASH, if (fired) "1" else "0")
            }
            if (on(ctx, "md_lens")) extra["lens"]?.let { e.setAttribute("LensModel", it) }
            e.setAttribute(ExifInterface.TAG_USER_COMMENT, asText(m))
            e.saveAttributes()
            tmp.readBytes()
        } catch (_: Throwable) { bytes } finally { tmp.delete() }
    }

    /** Writes the .json sidecar when enabled. Returns a label or null. */
    fun sidecar(ctx: Context, baseName: String, m: Map<String, String>): String? {
        if (!on(ctx, "md_sidecar")) return null
        return try {
            val o = JSONObject(); for ((k, v) in m) o.put(k, v)
            val (os, label) = Media.openDoc(ctx, "$baseName.json")
            os.use { it.write(o.toString(2).toByteArray()) }
            label
        } catch (_: Throwable) { null }
    }
}
