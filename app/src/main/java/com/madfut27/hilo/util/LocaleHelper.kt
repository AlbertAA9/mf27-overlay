package com.madfut27.hilo.util

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * Applies the user's chosen UI language ("en" or "ru") consistently across
 * both Activities (via AppCompatDelegate) and Services (via ConfigurationContext).
 */
object LocaleHelper {

    fun applyLanguage(langTag: String) {
        val safeTag = if (langTag == "ru") "ru" else "en"
        val current = AppCompatDelegate.getApplicationLocales()
        if (current.isEmpty || current[0]?.language != safeTag) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(safeTag))
        }
    }

    fun localizedContext(context: Context, langTag: String): Context {
        val safeTag = if (langTag == "ru") "ru" else "en"
        val locale = Locale.forLanguageTag(safeTag)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        return context.createConfigurationContext(config)
    }
}
