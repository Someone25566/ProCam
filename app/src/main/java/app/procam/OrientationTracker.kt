package app.procam

import android.content.Context
import android.hardware.SensorManager
import android.view.OrientationEventListener

/**
 * Device rotation from the sensors, not from the display.
 *
 * The activity can be in any window orientation and the display rotation can be locked by the
 * system or by a car dock; the sensor still knows how the phone is being held. Values are rounded
 * to 0/90/180/270 with the same convention Google's Camera2 sample uses:
 *   0 = natural portrait, 90 = turned 90 degrees counter-clockwise, 180 = upside down, 270 = 90 clockwise
 *
 * A 30 degree dead zone around each cardinal angle keeps it from flickering between quadrants
 * when the phone is held at an angle.
 */
class OrientationTracker(ctx: Context) {
    @Volatile var degrees: Int = 0
        private set
    @Volatile var raw: Int = ORIENTATION_UNKNOWN
        private set
    @Volatile var known: Boolean = false
        private set

    private val listener = object : OrientationEventListener(ctx, SensorManager.SENSOR_DELAY_NORMAL) {
        override fun onOrientationChanged(orientation: Int) {
            raw = orientation
            if (orientation == ORIENTATION_UNKNOWN) return
            known = true
            val cand = when (orientation) {
                in 45..134 -> 90
                in 135..224 -> 180
                in 225..314 -> 270
                else -> 0
            }
            if (cand == degrees) return
            // only switch when the phone is within 30 degrees of that cardinal angle
            val off = Math.abs(((orientation - cand + 540) % 360) - 180)
            val dist = 180 - off
            if (dist <= 30) degrees = cand
        }
    }

    fun enable() { try { if (listener.canDetectOrientation()) listener.enable() } catch (_: Exception) {} }
    fun disable() { try { listener.disable() } catch (_: Exception) {} }

    companion object {
        const val ORIENTATION_UNKNOWN = -1
    }
}
