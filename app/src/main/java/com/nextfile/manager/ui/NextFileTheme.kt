package com.nextfile.manager.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.nextfile.manager.util.ThemeManager
import com.nextfile.manager.util.ThemeMode

/**
 * App typography.
 *
 * Material's defaults are tuned for English at 14 sp; on a file list that means
 * file names and their metadata end up almost the same weight and the hierarchy
 * is carried by colour alone. These overrides give every role one job:
 *  * titles are SemiBold and slightly larger (bar / dialog headers),
 *  * body text is 15 sp with a tighter line height and a hint of tracking,
 *  * the second line of a list row is 12 sp and clearly secondary,
 *  * labels are Medium so small 12 sp text does not look thin next to CJK.
 */
private fun nextFileTypography(): Typography {
    val base = Typography()
    fun TextStyle.tuned(
        size: Float,
        line: Float,
        weight: FontWeight? = null,
        tracking: Float = 0.1f,
        features: String? = null,
    ) = copy(
        fontSize = size.sp,
        lineHeight = line.sp,
        fontWeight = weight ?: fontWeight,
        letterSpacing = tracking.sp,
        fontFeatureSettings = features,
    )

    return Typography(
        displayLarge = base.displayLarge.tuned(52f, 60f, FontWeight.Normal, 0f),
        displayMedium = base.displayMedium.tuned(42f, 50f, FontWeight.Normal, 0f),
        displaySmall = base.displaySmall.tuned(34f, 42f, FontWeight.Normal, 0f),
        headlineLarge = base.headlineLarge.tuned(30f, 38f, FontWeight.SemiBold, 0f),
        headlineMedium = base.headlineMedium.tuned(26f, 34f, FontWeight.SemiBold, 0f),
        headlineSmall = base.headlineSmall.tuned(22f, 29f, FontWeight.SemiBold, 0f),
        titleLarge = base.titleLarge.tuned(20f, 27f, FontWeight.SemiBold, 0.1f),
        titleMedium = base.titleMedium.tuned(16f, 23f, FontWeight.SemiBold, 0.1f),
        titleSmall = base.titleSmall.tuned(14f, 20f, FontWeight.SemiBold, 0.1f),
        // Body text carries a little more air than Material's default: CJK
        // glyphs are full-height, so a 1.4x line height reads cramped next to
        // Latin. Numbers use tabular figures ("tnum") so file sizes, dates and
        // durations line up in a column instead of jittering per glyph width.
        bodyLarge = base.bodyLarge.tuned(15f, 22f, FontWeight.Normal, 0.1f),
        bodyMedium = base.bodyMedium.tuned(14f, 21f, FontWeight.Normal, 0.1f),
        bodySmall = base.bodySmall.tuned(12f, 17f, FontWeight.Normal, 0.12f, "tnum"),
        labelLarge = base.labelLarge.tuned(13f, 19f, FontWeight.Medium, 0.1f, "tnum"),
        labelMedium = base.labelMedium.tuned(12f, 17f, FontWeight.Medium, 0.12f, "tnum"),
        labelSmall = base.labelSmall.tuned(11f, 15f, FontWeight.Medium, 0.15f),
    )
}

private tailrec fun Context.findActivityOrNull(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivityOrNull()
    else -> null
}

/** App theme: chosen accent color + dark/light/system mode, both reactive to settings. */
@Composable
fun NextFileTheme(
    accentId: String,
    modeKey: String,
    content: @Composable () -> Unit,
) {
    val accent = ThemeManager.accent(accentId)
    val mode = ThemeMode.fromKey(modeKey)
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val scheme = ThemeManager.scheme(accent, dark)
    val typography = androidx.compose.runtime.remember { nextFileTypography() }

    // The activity theme only knows the *system* mode, so a user who forces
    // dark mode on a light device used to get dark status-bar icons on a dark
    // background. Re-apply the appearance from the resolved app mode instead.
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivityOrNull()?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
    }

    // Material3's MaterialTheme does NOT provide LocalContentColor (its default
    // is pure black), so un-colored Texts would stay black in dark mode. Provide
    // it globally from the scheme so every default text follows the theme.
    CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
        MaterialTheme(
            colorScheme = scheme,
            typography = typography,
            content = content,
        )
    }
}
