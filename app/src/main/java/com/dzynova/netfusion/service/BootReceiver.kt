package com.dzynova.netfusion.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Brings the process up after a reboot so interrupted transfers can resume.
 *
 * Android normally does not start the app at boot. Starting the foreground service here
 * uses the boot-broadcast exemption and gives the existing auto-resume path (which runs
 * when a usable link appears) enough lifetime to start the transfer. Eligibility is
 * decided by the engine: user pauses, system pauses, missing consent, and exhausted
 * budgets are all left alone.
 *
 * Android 15+ forbids `BOOT_COMPLETED` receivers from launching `dataSync` foreground
 * services, so the receiver is disabled in the manifest on API 35+ (and guarded here as
 * well). Interrupted tasks still restore as paused and auto-resume once the app opens.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        runCatching { DownloadService.startBootResume(context.applicationContext) }
    }
}
