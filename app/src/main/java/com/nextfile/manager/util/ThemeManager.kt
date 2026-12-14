package com.nextfile.manager.util

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

/** A named accent used to build the full Material 3 color scheme.
 *  Gradient accents additionally carry the two end-points used for the app
 *  background brush (light + dark variants); [isGradient] selects them. */
data class Accent(
    val id: String,
    val light: Color,
    val dark: Color,
    val gradFrom: Color? = null,
    val gradTo: Color? = null,
    val gradDarkFrom: Color? = null,
    val gradDarkTo: Color? = null,
) {
    val isGradient: Boolean get() = gradFrom != null
}

enum class ThemeMode(val key: String) {
    SYSTEM("system"), LIGHT("light"), DARK("dark");

    companion object {
        fun fromKey(k: String): ThemeMode = entries.firstOrNull { it.key == k } ?: SYSTEM
    }
}

/** Selectable theme colors + light/dark scheme derivation. */
object ThemeManager {

    val accents = listOf(
        Accent("blue", Color(0xFF1B6FF3), Color(0xFF9DC2FF)),
        Accent("green", Color(0xFF2E9E5B), Color(0xFF8DE0AE)),
        Accent("orange", Color(0xFFE07B1F), Color(0xFFFFC58F)),
        Accent("purple", Color(0xFF7C4DFF), Color(0xFFC9B6FF)),
        Accent("pink", Color(0xFFE14E7C), Color(0xFFFFAFC8)),
        Accent("teal", Color(0xFF009688), Color(0xFF7FDCD2)),
        Accent("red", Color(0xFFD93025), Color(0xFFFFAEA6)),
        Accent("indigo", Color(0xFF3F51B5), Color(0xFFAEB7FF)),
        // Warm / muted palette (tuned to match the color names)
        Accent("paper", Color(0xFFBE9F70), Color(0xFFE6D6B4)),
        Accent("graphite", Color(0xFF383D43), Color(0xFFA6ABB3)),
        Accent("haze", Color(0xFF7C91A7), Color(0xFFBCC8D6)),
        Accent("apple", Color(0xFF73A83E), Color(0xFFB5DC8F)),
        Accent("milk", Color(0xFFC98E82), Color(0xFFE5BFB5)),
        // Gradient palette (main accent = first gradient end; background uses
        // the two end-points, with a darker pair for dark mode)
        Accent(
            "rainbow", Color(0xFFE8544F), Color(0xFFF0A8A0),
            Color(0xFFFF9A8F), Color(0xFFC084FC),
            Color(0xFFC95C53), Color(0xFF7A66C8),
        ),
        Accent(
            "sunset", Color(0xFFF07A2A), Color(0xFFFFC58F),
            Color(0xFFFFA85C), Color(0xFFD98CF5),
            Color(0xFFD07A3C), Color(0xFFA960C8),
        ),
        Accent(
            "ocean", Color(0xFF1B6FF3), Color(0xFF9DC2FF),
            Color(0xFF5B9BFF), Color(0xFF35C2B6),
            Color(0xFF3E82D6), Color(0xFF0E9A96),
        ),
        Accent(
            "forest", Color(0xFF2E9E5B), Color(0xFF8DE0AE),
            Color(0xFF4CAF7D), Color(0xFF2BB39A),
            Color(0xFF3A925F), Color(0xFF0E8F82),
        ),
        Accent(
            "aurora", Color(0xFF00A08A), Color(0xFF7FDCD2),
            Color(0xFF2AD4B8), Color(0xFFA86BFF),
            Color(0xFF12A992), Color(0xFF6A56C8),
        ),
        Accent(
            "peach", Color(0xFFEF6F86), Color(0xFFFFAFC8),
            Color(0xFFFFA0B2), Color(0xFFFFB37A),
            Color(0xFFD06E82), Color(0xFFD48C50),
        ),
        Accent(
            "lavender", Color(0xFF7C4DFF), Color(0xFFC9B6FF),
            Color(0xFFA06BFF), Color(0xFFF26A95),
            Color(0xFF8256C8), Color(0xFFD84E78),
        ),
    )

    fun accent(id: String): Accent = accents.firstOrNull { it.id == id } ?: accents.first()

    fun accentLabelRes(id: String): Int = when (id) {
        "blue" -> com.nextfile.manager.R.string.theme_blue
        "green" -> com.nextfile.manager.R.string.theme_green
        "orange" -> com.nextfile.manager.R.string.theme_orange
        "purple" -> com.nextfile.manager.R.string.theme_purple
        "pink" -> com.nextfile.manager.R.string.theme_pink
        "teal" -> com.nextfile.manager.R.string.theme_teal
        "red" -> com.nextfile.manager.R.string.theme_red
        "paper" -> com.nextfile.manager.R.string.theme_paper
        "graphite" -> com.nextfile.manager.R.string.theme_graphite
        "haze" -> com.nextfile.manager.R.string.theme_haze
        "apple" -> com.nextfile.manager.R.string.theme_apple
        "milk" -> com.nextfile.manager.R.string.theme_milk
        "rainbow" -> com.nextfile.manager.R.string.theme_rainbow
        "sunset" -> com.nextfile.manager.R.string.theme_sunset
        "ocean" -> com.nextfile.manager.R.string.theme_ocean
        "forest" -> com.nextfile.manager.R.string.theme_forest
        "aurora" -> com.nextfile.manager.R.string.theme_aurora
        "peach" -> com.nextfile.manager.R.string.theme_peach
        "lavender" -> com.nextfile.manager.R.string.theme_lavender
        else -> com.nextfile.manager.R.string.theme_indigo
    }

    // ---------------------------------------------------------------- colour math

    private fun lighter(c: Color, f: Float) = lerp(c, Color.White, f)
    private fun darker(c: Color, f: Float) = lerp(c, Color.Black, f)

    /** WCAG relative contrast ratio between two colours (1…21). */
    fun contrast(a: Color, b: Color): Float {
        val la = a.luminance()
        val lb = b.luminance()
        return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
    }

    /**
     * Pushes [c] away from [against] until the pair reaches [ratio].
     *
     * The palette ships 19 accents and every one of them is used as text on a
     * very light (or very dark) surface. Fixed blends of the raw accent — the
     * old `darker(accent, 0.42f)` — happened to work for green and failed for
     * pastel "paper"/"milk", which is why some themes read washed-out. Solving
     * for the actual contrast ratio keeps every theme legible.
     */
    fun legible(c: Color, against: Color, ratio: Float = 4.5f): Color {
        var out = c
        val towardsBlack = against.luminance() > 0.5f
        var i = 0
        while (contrast(out, against) < ratio && i < 30) {
            out = if (towardsBlack) lerp(out, Color.Black, 0.06f) else lerp(out, Color.White, 0.06f)
            i++
        }
        return out
    }

    /** A saturated fill that still lets [onColor] read on top of it. */
    fun fillBehind(fill: Color, onColor: Color, ratio: Float = 4.6f): Color {
        var out = fill
        var i = 0
        while (contrast(out, onColor) < ratio && i < 40) {
            out = if (onColor.luminance() > 0.5f) lerp(out, Color.Black, 0.05f)
            else lerp(out, Color.White, 0.05f)
            i++
        }
        return out
    }

    /** [c] pulled most of the way to [base] — used for the soft gradient bars. */
    fun soft(c: Color, base: Color, amount: Float = 0.86f): Color = lerp(c, base, amount)

    // ---------------------------------------------------------------- schemes

    fun scheme(accent: Accent, dark: Boolean): ColorScheme =
        if (dark) darkScheme(accent) else lightScheme(accent)

    private fun darkScheme(accent: Accent): ColorScheme {
        // Not pure black: a very dark neutral keeps the bar/pane steps related
        // to each other instead of every surface collapsing onto #000000.
        val base = Color(0xFF0E0E11)
        val primary = legible(accent.dark, base, 4.5f)
        return darkColorScheme(
            primary = primary,
            // Primary is a pastel in dark mode, so text *on* it must be dark —
            // white on #8DE0AE only reached 1.9:1.
            onPrimary = Color(0xFF0B0B0D),
            primaryContainer = Color(0xFF27272C),
            onPrimaryContainer = lighter(accent.dark, 0.08f),
            secondary = lighter(accent.dark, 0.35f),
            onSecondary = Color(0xFF0B0B0D),
            secondaryContainer = Color(0xFF232328),
            onSecondaryContainer = lighter(accent.dark, 0.20f),
            tertiary = lighter(accent.light, 0.30f),
            onTertiary = Color(0xFF0B0B0D),
            background = base,
            onBackground = Color(0xFFF2F3F5),
            surface = base,
            onSurface = Color(0xFFF2F3F5),
            surfaceVariant = Color(0xFF1B1B1F),
            onSurfaceVariant = Color(0xFFCFD2D7),
            outline = Color(0xFF7C8189),
            surfaceTint = accent.dark,
            // Material3's defaults for these are neutral lavender greys, which
            // clashed with every accent (menus and dialogs looked like they
            // belonged to a different app). Derive them from the same base so
            // every container stays in the theme's colour family.
            surfaceDim = base,
            surfaceBright = lighter(base, 0.10f),
            surfaceContainerLowest = darker(base, 0.02f),
            surfaceContainerLow = lighter(base, 0.030f),
            surfaceContainer = lighter(base, 0.055f),
            surfaceContainerHigh = lighter(base, 0.085f),
            surfaceContainerHighest = lighter(base, 0.115f),
            inverseSurface = Color(0xFFE6E8EB),
            inverseOnSurface = Color(0xFF15171A),
        )
    }

    private fun lightScheme(accent: Accent): ColorScheme {
        // Base paper: a very light tint of the accent. Panes are built on top of
        // this (see PaneColors), so the accent never lands on screen raw.
        val paper = lerp(Color(0xFFF9FAFC), accent.light, 0.10f)
        // Deep accent used for icons/labels: solved for 4.5:1 on the lightest
        // pane, so pale accents (paper / milk / haze) stay readable too.
        val primary = legible(darker(accent.light, 0.12f), paper, 4.5f)
        return lightColorScheme(
            primary = primary,
            onPrimary = Color.White,
            primaryContainer = lighter(accent.light, 0.84f),
            onPrimaryContainer = legible(darker(accent.light, 0.22f), paper, 7.0f),
            secondary = legible(darker(accent.light, 0.20f), paper, 4.5f),
            onSecondary = Color.White,
            secondaryContainer = lighter(accent.light, 0.88f),
            onSecondaryContainer = legible(darker(accent.light, 0.28f), paper, 6.0f),
            tertiary = darker(accent.light, 0.30f),
            onTertiary = Color.White,
            background = paper,
            onBackground = Color(0xFF15171A),
            surface = paper,
            onSurface = Color(0xFF15171A),
            surfaceVariant = lerp(Color(0xFFE9ECF1), accent.light, 0.18f),
            // Secondary text: neutral-leaning deep accent, always ≥ 4.5:1.
            onSurfaceVariant = legible(lerp(Color(0xFF4A4F57), accent.light, 0.30f), paper, 4.5f),
            outline = lerp(Color(0xFF8B8F96), accent.light, 0.25f),
            surfaceTint = accent.light,
            // Same reasoning as the dark scheme: keep menus, dialogs, sheets and
            // text fields on the accent-tinted paper instead of Material's
            // default neutral surfaces.
            surfaceDim = lerp(paper, Color.Black, 0.06f),
            surfaceBright = lerp(paper, Color.White, 0.50f),
            surfaceContainerLowest = lerp(paper, Color.White, 0.70f),
            surfaceContainerLow = lerp(paper, Color.White, 0.56f),
            surfaceContainer = lerp(paper, Color.White, 0.44f),
            surfaceContainerHigh = lerp(paper, Color.White, 0.30f),
            surfaceContainerHighest = lerp(paper, Color.White, 0.16f),
            inverseSurface = Color(0xFF2B2F33),
            inverseOnSurface = Color(0xFFF1F3F5),
        )
    }
}
