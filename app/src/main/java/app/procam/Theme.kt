package app.procam

import android.graphics.Color

/**
 * The app's skin. Layout never changes with the theme - only colours do - so a theme swap cannot
 * move a control or break the preview.
 */
data class UiTheme(
    val name: String,
    val bg: Int,          // window / viewer background
    val panel: Int,       // manual panel behind the sliders
    val chip: Int,        // chip and button background
    val text: Int,        // primary text
    val dim: Int,         // secondary text and inactive labels
    val accent: Int,      // selection, active mode, section headings
    val onAccent: Int,    // text drawn on the accent
    val topBar: Int,      // scrim behind the top controls
    val bottomBar: Int,   // scrim behind the bottom controls
    val settingsBg: Int,  // the settings page itself
    val row: Int,         // settings rows and the thumbnail tile
    val stroke: Int       // shutter ring and outlines
)

object Themes {
    val PRESETS = listOf("Dark", "Light", "iPhone", "Neon")
    val ACCENT_NAMES = listOf("Amber", "Green", "Blue", "Pink", "Orange", "Purple", "Cyan", "White")
    val ACCENTS = listOf(
        0xFFFFB300.toInt(), 0xFF34C759.toInt(), 0xFF0A84FF.toInt(), 0xFFFF375F.toInt(),
        0xFFFF9F0A.toInt(), 0xFFBF5AF2.toInt(), 0xFF64D2FF.toInt(), 0xFFFFFFFF.toInt()
    )
    const val DEFAULT_THEME = 0
    const val DEFAULT_ACCENT = 0

    fun forIndex(index: Int, accent: Int): UiTheme = when (index) {
        // Light: paper background, dark text, the accent carries selection.
        1 -> UiTheme(
            "Light", 0xFFF2F2F7.toInt(), 0xFFFFFFFF.toInt(), 0xFFE3E3E8.toInt(),
            0xFF1C1C1E.toInt(), 0xFF6C6C70.toInt(), accent, Color.WHITE,
            0xF2FFFFFF.toInt(), 0xF2FFFFFF.toInt(), 0xFFF2F2F7.toInt(), 0xFFFFFFFF.toInt(),
            0xFFB0B0B8.toInt()
        )
        // iPhone: the camera app's own look - black, graphite tiles, yellow selection.
        2 -> UiTheme(
            "iPhone", Color.BLACK, 0xFF1C1C1E.toInt(), 0xFF2C2C2E.toInt(),
            Color.WHITE, 0xFF8E8E93.toInt(), if (accent == 0xFFFFB300.toInt()) 0xFFFFD60A.toInt() else accent,
            Color.BLACK, 0xCC000000.toInt(), 0xCC000000.toInt(), Color.BLACK, 0xFF1C1C1E.toInt(),
            0xFF48484A.toInt()
        )
        // Neon: near-black with a violet cast, bright accent, everything else muted.
        3 -> UiTheme(
            "Neon", 0xFF07000E.toInt(), 0xFF12001F.toInt(), 0xFF1E0033.toInt(),
            0xFFEDE7FF.toInt(), 0xFF9A8FB8.toInt(),
            if (accent == 0xFFFFB300.toInt()) 0xFF00E5FF.toInt() else accent,
            0xFF07000E.toInt(), 0xCC07000E.toInt(), 0xCC07000E.toInt(), 0xFF07000E.toInt(),
            0xFF16002A.toInt(), 0xFF3A1060.toInt()
        )
        // Dark: the default, closest to a camera app.
        else -> UiTheme(
            "Dark", Color.BLACK, 0xF2101010.toInt(), 0xFF262626.toInt(),
            Color.WHITE, 0xFF9E9E9E.toInt(), accent, Color.BLACK,
            0x99000000.toInt(), 0x99000000.toInt(), 0xFA0A0A0A.toInt(), 0xFF1A1A1A.toInt(),
            0xFF444444.toInt()
        )
    }
}
