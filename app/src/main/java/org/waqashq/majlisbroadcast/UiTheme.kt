package org.waqashq.majlisbroadcast

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import androidx.core.graphics.ColorUtils

/**
 * "Noor" -- the app's shared palette/drawable helpers, redesigned at the
 * user's request for a sleeker, flatter look: one confident emerald accent
 * instead of the old green + teal + amber mix, flat bordered cards instead
 * of a thick colored outline, and a quieter neutral status chip instead of
 * a loud solid-color pill. No gradients or glow anywhere -- the flatness
 * itself is the point.
 *
 * Constant names are kept from the previous "studio" palette even where
 * their values changed, to avoid touching every call site across the app
 * for a pure re-theme -- e.g. STUDIO_BORDER_TEAL is no longer literally
 * teal, it's just PRIMARY_GREEN's value again, reused so every screen that
 * already referenced it (section titles, active nav tab, slider tint)
 * automatically picks up the new single-accent look with zero code change.
 *
 * The Broadcast screen renders dark independent of system light/dark mode
 * (a deliberate "studio" look, unchanged in this redesign); Settings stays
 * on the system DayNight theme. This app's UI is built programmatically in
 * Kotlin rather than XML layouts, so styling lives here too.
 */
object UiTheme {
    // The one accent used everywhere something needs to read as "the app's
    // color": Go Live button, active nav tab, section titles, slider tint,
    // the on-air/share accents. Reused by name below instead of duplicated,
    // so the whole app shares a single hue.
    const val PRIMARY_GREEN = 0xFF3FAE84.toInt()

    const val STUDIO_BG = 0xFF0B0D0E.toInt()
    const val STUDIO_CARD_BG = 0xFF141718.toInt()
    const val STUDIO_CARD_BORDER = 0xFF24282A.toInt()
    /** Phase 11s: the lighter card used for Recordings rows -- see recordingCard(). */
    const val STUDIO_CARD_LIGHT_BG = 0xFF1E2325.toInt()
    const val STUDIO_CARD_LIGHT_BORDER = 0xFF343A3D.toInt()
    const val STUDIO_INSET_BG = 0xFF0F1112.toInt()
    const val STUDIO_DIVIDER = 0xFF2E3436.toInt()
    const val STUDIO_BORDER_TEAL = 0xFF3FAE84.toInt() // = PRIMARY_GREEN, see class doc
    const val STUDIO_TEXT_PRIMARY = 0xFFF2F2F0.toInt()
    const val STUDIO_TEXT_SECONDARY = 0xFFC9CDC9.toInt()
    const val STUDIO_TEXT_MUTED = 0xFF6E7470.toInt()
    const val STUDIO_ON_AIR_GREEN = 0xFF3FAE84.toInt() // = PRIMARY_GREEN, see class doc
    const val STUDIO_ON_AIR_BG = 0xFF141718.toInt()
    const val STUDIO_AMBER = 0xFFE8A33D.toInt()
    const val STUDIO_STOP_RED = 0xFFE0453A.toInt()

    // Phase 11f: level-meter zones for the frequency visualizer -- the
    // conventional green/amber/red of a hardware level meter, slightly
    // brighter than the flat UI accents so the meter reads as an
    // instrument rather than as more chrome.
    const val METER_GREEN_LIGHT = 0xFF8AF0B4.toInt()
    const val METER_GREEN = 0xFF2FD67E.toInt()
    const val METER_AMBER = 0xFFF2B33D.toInt()
    const val METER_RED = 0xFFF0483C.toInt()

    /**
     * Phase 11f: the round, domed Go Live / REC buttons. Same trick as
     * StatusLightView: a radial gradient whose centre sits up and to the
     * left reads as a lit dome, a darker rim grounds it, and the pressed
     * state dims the whole thing so the tap is felt.
     *
     * [diameterPx] is needed because a radial gradient's radius set from
     * code is in pixels (only XML-inflated drawables can express it as a
     * fraction of the bounds).
     */
    fun round3dButton(base: Int, diameterPx: Float): StateListDrawable {
        fun face(color: Int) = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                ColorUtils.blendARGB(color, Color.WHITE, 0.42f),
                color,
                ColorUtils.blendARGB(color, Color.BLACK, 0.42f)
            )
        ).apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.RADIAL_GRADIENT
            setGradientCenter(0.34f, 0.28f)
            gradientRadius = diameterPx * 0.85f
            setStroke(3, ColorUtils.blendARGB(color, Color.BLACK, 0.55f))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), face(ColorUtils.blendARGB(base, Color.BLACK, 0.22f)))
            addState(intArrayOf(), face(base))
        }
    }

    /** Flat circular outline, for the round secondary (REC-when-idle) state. */
    fun roundOutline(strokeColor: Int, strokeWidthPx: Int = 3): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(STUDIO_INSET_BG)
        setStroke(strokeWidthPx, strokeColor)
    }

    fun pillButtonBackground(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 56f
        setColor(color)
    }

    fun outlinePillBackground(strokeColor: Int, strokeWidthPx: Int = 3): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 56f
        setColor(0x00000000)
        setStroke(strokeWidthPx, strokeColor)
    }

    /** The flat bordered card used everywhere: thin hairline border, no thick colored outline like before. */
    fun studioCard(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 40f
        setColor(STUDIO_CARD_BG)
        setStroke(2, STUDIO_CARD_BORDER)
    }

    /**
     * Phase 11s: a lighter card for the Recordings list. Side by side on one
     * long scroll, the standard studioCard() sat too close to the page
     * background to read as separate items ("the cards separation is not too
     * obvious"); this lifts the fill and the border a step, and the list
     * spaces them further apart.
     */
    fun recordingCard(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 40f
        setColor(STUDIO_CARD_LIGHT_BG)
        setStroke(2, STUDIO_CARD_LIGHT_BORDER)
    }

    /** Neutral bordered chip background for the status indicator -- color now comes from the dot inside it, not the chip itself. */
    fun studioPillBadge(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 60f
        setColor(STUDIO_CARD_BG)
        setStroke(2, STUDIO_DIVIDER)
    }

    /** Sunken bordered strip background, darker than a card -- used behind the mic level meter. */
    fun insetBackground(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 28f
        setColor(STUDIO_INSET_BG)
        setStroke(2, STUDIO_CARD_BORDER)
    }

    /** Small filled rounded chip behind the active bottom-nav tab. */
    fun navActiveChip(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 28f
        setColor(0xFF1B2E27.toInt())
    }
}
