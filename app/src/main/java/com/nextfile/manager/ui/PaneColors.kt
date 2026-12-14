package com.nextfile.manager.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

/**
 * Single source of truth for every fill in the app.
 *
 * Two rules, in this order:
 *
 *  1. **Solid colours are identical everywhere they appear.** A breadcrumb bar,
 *     a selected row, a card or a divider resolves to one opaque value per pane
 *     level — never to a translucent tint that composites differently depending
 *     on what happens to sit underneath.
 *  2. **Gradients are allowed to vary along their own axis.** The theme's two
 *     end-points are painted as a vertical wash *inside each pane*, so a
 *     gradient theme still looks like a gradient instead of collapsing into a
 *     flat pastel.
 *
 * Every pane owns a fixed lightness step ([surface] for level 0 / level 1), and
 * the gradient is mixed *over that step*, which is what makes the two panes
 * clearly different in value while staying in exactly the same colour family.
 *
 * History: the app used to paint the whole window with the raw accent gradient
 * and then lay translucent `surfaceVariant.copy(alpha)` fills on top. The same
 * "colour" therefore rendered differently in the two panes (different position
 * in one global gradient) and the app bar picked up the saturated first stop.
 * Both problems are gone because gradients are now per-pane and every other
 * fill is an opaque value derived from that pane's step.
 */
object PanePalette {

    fun isDark(scheme: ColorScheme): Boolean = scheme.surface.luminance() < 0.5f

    // Light: level 0 keeps a visible hint of the theme tint, level 1 drops one
    // clear step darker (same hue, lower value) instead of turning grey.
    private const val LIGHT_L0_WHITE = 0.48f
    private const val LIGHT_L1_DARK = 0.055f
    // Dark: the two steps are a soft charcoal and an almost-black one.
    private const val DARK_L0_WHITE = 0.075f
    private const val DARK_L1_WHITE = 0.018f

    /** How much of a gradient end-point survives the mix into the pane. */
    private const val GRAD_KEEP_LIGHT = 0.44f
    private const val GRAD_KEEP_DARK = 0.30f

    /** Opaque pane background (level 0 = first / only pane, 1 = second pane). */
    fun surface(scheme: ColorScheme, level: Int): Color = if (isDark(scheme)) {
        if (level == 0) lerp(scheme.surface, Color.White, DARK_L0_WHITE)
        else lerp(scheme.surface, Color.White, DARK_L1_WHITE)
    } else {
        if (level == 0) lerp(scheme.surface, Color.White, LIGHT_L0_WHITE)
        else lerp(scheme.surface, Color.Black, LIGHT_L1_DARK)
    }

    /**
     * Top of the pane wash: the theme's first gradient stop mixed over this
     * pane's own step. Without a gradient theme it is simply [surface].
     */
    fun top(scheme: ColorScheme, level: Int, from: Color?): Color {
        val base = surface(scheme, level)
        if (from == null) return base
        return lerp(from, base, 1f - keep(scheme))
    }

    /** Bottom of the pane wash (second gradient stop, same pane step). */
    fun bottom(scheme: ColorScheme, level: Int, to: Color?): Color {
        val base = surface(scheme, level)
        if (to == null) return base
        return lerp(to, base, 1f - keep(scheme))
    }

    private fun keep(scheme: ColorScheme): Float =
        if (isDark(scheme)) GRAD_KEEP_DARK else GRAD_KEEP_LIGHT

    /**
     * Pane background brush: a vertical wash inside this pane for gradient
     * themes, a plain opaque colour otherwise.
     */
    fun brush(scheme: ColorScheme, level: Int, from: Color?, to: Color?): Brush {
        val t = top(scheme, level, from)
        val b = if (to == null) t else bottom(scheme, level, to)
        return if (t == b) SolidColor(t) else Brush.verticalGradient(listOf(t, b))
    }

    /**
     * App bar / breadcrumb fill.
     *
     * It equals the *top of the pane wash* (so a bar sits on the list with no
     * seam), nudged toward the accent while the pane is focused. Solid themes
     * get the same treatment, so switching theme families never changes how the
     * bars relate to the content.
     */
    fun header(scheme: ColorScheme, level: Int, active: Boolean, from: Color?): Color {
        val base = top(scheme, level, from)
        if (!active) return base
        return lerp(base, scheme.primary, if (isDark(scheme)) 0.26f else 0.14f)
    }

    /** Icon / label colour that belongs on [header]. */
    fun headerContent(scheme: ColorScheme, active: Boolean): Color = when {
        active && isDark(scheme) -> scheme.onSurface
        active -> scheme.onPrimaryContainer
        else -> scheme.onSurfaceVariant
    }

    /** De-emphasised glyph on [header] (breadcrumb chevrons, hints). */
    fun headerMuted(scheme: ColorScheme, level: Int, active: Boolean, from: Color?): Color =
        lerp(header(scheme, level, active, from), headerContent(scheme, active), 0.55f)

    /** Raised card inside a pane (album covers, list containers). */
    fun card(scheme: ColorScheme, level: Int): Color {
        val base = surface(scheme, level)
        return if (isDark(scheme)) lerp(base, Color.White, 0.045f)
        else lerp(base, Color.Black, 0.030f)
    }

    /** Selected-row fill: opaque accent blend, identical in every pane position. */
    fun selection(scheme: ColorScheme, level: Int): Color {
        val base = surface(scheme, level)
        return if (isDark(scheme)) lerp(base, scheme.primary, 0.30f)
        else lerp(base, scheme.primary, 0.18f)
    }

    /**
     * Fill behind selected *text* (as opposed to a selected row).
     *
     * A row highlight only needs a small step away from the pane; a text
     * selection has to stay readable under the glyphs, which are `onSurface` ?
     * near-black in light, near-white in dark. Reusing [selection] (18% / 30%
     * accent) left the light theme at luminance 0.69 against a 0.93 pane and
     * the dark theme at 0.07 against a 0.01 pane: the handles were visible but
     * the selection itself was not. User report, 1.38.6.
     *
     * Start with a deliberately strong accent blend and pull it back toward
     * the pane only while the body text would fall below 4.5:1. Every step is
     * an opaque mix, so both panes and both themes get one deterministic value
     * with no `copy(alpha)` compositing.
     */
    fun textSelection(scheme: ColorScheme, level: Int): Color {
        val base = surface(scheme, level)
        val text = scheme.onSurface
        var fill = lerp(base, scheme.primary, 0.52f)
        var guard = 0
        while (contrast(fill, text) < 4.5f && guard < 20) {
            fill = lerp(fill, base, 0.08f)
            guard++
        }
        return fill
    }

    private fun contrast(a: Color, b: Color): Float {
        val x = a.luminance()
        val y = b.luminance()
        return (maxOf(x, y) + 0.05f) / (minOf(x, y) + 0.05f)
    }

    /** 1 dp separator that stays visible on [surface]. */
    fun divider(scheme: ColorScheme, level: Int): Color =
        lerp(surface(scheme, level), scheme.outline, 0.42f)

    /** Small badge / chip behind a label; opaque so it never picks up the wash. */
    fun chip(scheme: ColorScheme, level: Int, accent: Boolean): Color {
        val base = surface(scheme, level)
        return if (accent) lerp(base, scheme.primary, 0.14f)
        else lerp(base, scheme.onSurfaceVariant, 0.13f)
    }

    /** Hairline between rows: same rule, weaker blend. */
    fun hairline(scheme: ColorScheme, level: Int): Color =
        lerp(surface(scheme, level), scheme.outline, 0.18f)

    /**
     * Highlight behind a matched term.
     *
     * Opaque, like every other fill in this file: the old wash was
     * `primary.copy(alpha = 0.22f)`, which composited against the pane and read
     * as a pale smudge on the light pane and as almost nothing on the dark one.
     * Amber rather than the accent colour because the accent is also the
     * selection colour, and a hit inside a selected row has to stay visible.
     */
    fun mark(scheme: ColorScheme, strong: Boolean): Color = if (isDark(scheme)) {
        if (strong) Color(0xFFFFC400) else Color(0xFFE0A800)
    } else {
        if (strong) Color(0xFFFFCE3D) else Color(0xFFFFDF85)
    }

    /**
     * Text colour on [mark]. Always dark: the fill is bright in both themes, so
     * `onSurface` (white in the dark theme) would vanish into it.
     */
    fun markContent(scheme: ColorScheme): Color = Color(0xFF241A00)

    /**
     * The whole line a hit sits on, in the preview.
     *
     * Accent-tinted rather than amber so it stays distinguishable from the
     * highlighted term inside it.
     */
    fun hitLine(scheme: ColorScheme, level: Int): Color {
        val base = surface(scheme, level)
        return lerp(base, scheme.primary, if (isDark(scheme)) 0.22f else 0.13f)
    }

    /** Nearest pane-level colour a piece of text is guaranteed to sit on. */
    fun backplate(scheme: ColorScheme, level: Int): Color = surface(scheme, level)
}

/**
 * The theme's gradient end-points, or null for solid themes.
 *
 * Provided once at the root so every pane can paint its own wash without each
 * call site having to look up the accent again.
 */
val LocalPaneGradient = compositionLocalOf<Pair<Color, Color>?> { null }

/** Which pane the current composition belongs to (0 = first / only pane). */
val LocalPaneLevel = compositionLocalOf { 0 }

@Composable
private fun grad(): Pair<Color, Color>? = LocalPaneGradient.current

@Composable
fun paneSurface(level: Int = LocalPaneLevel.current): Color =
    PanePalette.surface(MaterialTheme.colorScheme, level)

/** Background brush for a pane (gradient wash or flat colour). */
@Composable
fun paneBrush(level: Int = LocalPaneLevel.current): Brush {
    val g = grad()
    return PanePalette.brush(MaterialTheme.colorScheme, level, g?.first, g?.second)
}

/** Flat colour of the top of a pane — used by bars so they never show a seam. */
@Composable
fun paneTop(level: Int = LocalPaneLevel.current): Color =
    PanePalette.top(MaterialTheme.colorScheme, level, grad()?.first)

@Composable
fun paneBar(level: Int = LocalPaneLevel.current): Color =
    PanePalette.header(MaterialTheme.colorScheme, level, false, grad()?.first)

@Composable
fun paneHeader(active: Boolean, level: Int = LocalPaneLevel.current): Color =
    PanePalette.header(MaterialTheme.colorScheme, level, active, grad()?.first)

@Composable
fun paneHeaderContent(active: Boolean): Color =
    PanePalette.headerContent(MaterialTheme.colorScheme, active)

@Composable
fun paneHeaderMuted(active: Boolean, level: Int = LocalPaneLevel.current): Color =
    PanePalette.headerMuted(MaterialTheme.colorScheme, level, active, grad()?.first)

@Composable
fun paneCard(level: Int = LocalPaneLevel.current): Color =
    PanePalette.card(MaterialTheme.colorScheme, level)

@Composable
fun paneSelection(level: Int = LocalPaneLevel.current): Color =
    PanePalette.selection(MaterialTheme.colorScheme, level)

/** Opaque fill behind selected text; stronger than a selected row, see [PanePalette.textSelection]. */
@Composable
fun paneTextSelection(level: Int = LocalPaneLevel.current): Color =
    PanePalette.textSelection(MaterialTheme.colorScheme, level)

@Composable
fun paneDivider(level: Int = LocalPaneLevel.current): Color =
    PanePalette.divider(MaterialTheme.colorScheme, level)

@Composable
fun paneHairline(level: Int = LocalPaneLevel.current): Color =
    PanePalette.hairline(MaterialTheme.colorScheme, level)

@Composable
fun paneChip(accent: Boolean = false, level: Int = LocalPaneLevel.current): Color =
    PanePalette.chip(MaterialTheme.colorScheme, level, accent)

/** Fill behind a matched term in a search result or the preview. */
@Composable
fun paneMark(strong: Boolean = true): Color =
    PanePalette.mark(MaterialTheme.colorScheme, strong)

/** Text colour on [paneMark]. */
@Composable
fun paneMarkContent(): Color = PanePalette.markContent(MaterialTheme.colorScheme)

/** Whole-line tint for the hit the preview is centred on. */
@Composable
fun paneHitLine(level: Int = LocalPaneLevel.current): Color =
    PanePalette.hitLine(MaterialTheme.colorScheme, level)
