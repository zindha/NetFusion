package com.dzynova.netfusion.model

/**
 * Reasons the system itself paused a transfer. The value is stored in
 * [DownloadTask.error] while the task rests, so it doubles as the persisted marker:
 * a task carrying one is never auto-resumed by a connectivity change, because Android
 * would refuse the foreground-service start that resuming requires.
 */
object PauseReason {

    /**
     * Android 15 caps `dataSync` foreground services at six hours in a 24-hour window.
     * When the cap is hit the system stops the running service (or refuses a new one),
     * and the transfer is paused cleanly instead of being killed mid-chunk.
     */
    const val FOREGROUND_BUDGET = "Android's six-hour background limit"

    /**
     * The foreground-service start itself was refused — the app was in the background,
     * or the daily `dataSync` budget made the system refuse it. A transfer without a
     * service has no notification and can be killed at will, so it pauses instead.
     */
    const val SERVICE_REFUSED = "Android blocked the background service"

    /** True when [reason] is one of the pauses Android imposed rather than the user. */
    fun isSystem(reason: String?): Boolean =
        reason == FOREGROUND_BUDGET || reason == SERVICE_REFUSED
}
