package com.nextfile.manager.util

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.nextfile.manager.data.Preferences
import java.util.Locale

/** Per-app locale: "system" follows the device, otherwise zh / zh-TW / en / ja / fr / de / es. */
object LocaleManager {

    fun languageTag(context: Context): String = when (Preferences.language(context)) {
        "zh" -> "zh"
        "zh-TW" -> "zh-TW"
        "en" -> "en"
        "ja" -> "ja"
        "fr" -> "fr"
        "de" -> "de"
        "es" -> "es"
        else -> ""
    }

    /** Applied in Application / Activity attachBaseContext so resources load in the app locale. */
    fun applyLocale(base: Context): Context {
        val tag = languageTag(base)
        if (tag.isEmpty()) return base
        val locale = Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }

    /** Persists the choice and recreates activities in the new locale. */
    fun applyAppLocale(context: Context, lang: String) {
        Preferences.setLanguage(context, lang)
        AppCompatDelegate.setApplicationLocales(
            if (lang == "system") LocaleListCompat.getEmptyLocaleList()
            else LocaleListCompat.forLanguageTags(lang)
        )
    }
}
