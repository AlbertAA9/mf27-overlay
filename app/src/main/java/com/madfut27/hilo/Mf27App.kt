package com.madfut27.hilo

import android.app.Application
import com.madfut27.hilo.engine.StatsStore
import com.madfut27.hilo.util.LocaleHelper

/**
 * Ensures English ("en") is the default app language on first launch even when
 * the device OS locale is Russian or another language. Users can still switch
 * between EN and RU anytime via the in-app header buttons.
 */
class Mf27App : Application() {
    override fun onCreate() {
        super.onCreate()
        val lang = StatsStore(this).appLanguage
        LocaleHelper.applyLanguage(lang)
    }
}
