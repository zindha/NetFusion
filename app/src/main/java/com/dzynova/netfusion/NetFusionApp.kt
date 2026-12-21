package com.dzynova.netfusion

import android.app.Application

class NetFusionApp : Application(), Application.ActivityLifecycleCallbacks {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit

    override fun onActivityStarted(activity: android.app.Activity) = Unit

    override fun onActivityResumed(activity: android.app.Activity) {
        runCatching { container.links.setAppForeground(true) }
    }

    override fun onActivityPaused(activity: android.app.Activity) {
        runCatching { container.links.setAppForeground(false) }
    }

    override fun onActivityStopped(activity: android.app.Activity) = Unit

    override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit

    override fun onActivityDestroyed(activity: android.app.Activity) = Unit
}
