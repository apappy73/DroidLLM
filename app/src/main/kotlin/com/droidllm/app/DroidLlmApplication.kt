package com.droidllm.app

import android.app.Application

/**
 * Owns the app's manual dependency graph (`docs/00-architecture.md` §2) for the process lifetime.
 */
class DroidLlmApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
