package com.tailremote.android

import android.app.Application
import com.tailremote.android.data.PreferencesStore

class TailRemoteApp : Application() {
    lateinit var preferencesStore: PreferencesStore
        private set

    override fun onCreate() {
        super.onCreate()
        preferencesStore = PreferencesStore(this)
    }
}
