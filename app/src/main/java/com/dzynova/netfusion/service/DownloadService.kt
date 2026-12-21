package com.dzynova.netfusion.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dzynova.netfusion.AppContainer
import com.dzynova.netfusion.BuildConfig
import com.dzynova.netfusion.NetFusionApp
import com.dzynova.netfusion.R
import com.dzynova.netfusion.model.DownloadLifecycle
import com.dzynova.netfusion.model.DownloadTask
import com.dzynova.netfusion.model.EngineState
import com.dzynova.netfusion.model.LinkIds
import com.dzynova.netfusion.model.PauseReason
import com.dzynova.netfusion.ui.MainActivity
import com.dzynova.netfusion.ui.formatSpeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Foreground service so the transfer survives the app leaving the foreground.
 *
 * Android 15 limits dataSync foreground services to roughly six hours per day. The engine
 * checkpoints its journal continuously, so if the system stops us the task is resumed from
 * the last completed chunk rather than restarted.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collector: Job? = null
    private var bootPending = false
    private var bootDeadlineMs = 0L
    private var bootJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        runCatching { (application as NetFusionApp).container.links.setServiceActive("download", true) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Debug hook so the timeout path can be exercised without waiting six hours.
        if (BuildConfig.DEBUG && intent?.action == ACTION_SIMULATE_BUDGET_TIMEOUT) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                onTimeout(startId, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                onTimeout(startId)
            }
            return START_NOT_STICKY
        }

        val container = (application as NetFusionApp).container
        val bootResume = intent?.action == ACTION_BOOT_RESUME
        val promoted = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                if (bootResume) buildBootNotification() else buildNotification(null, null),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                },
            )
        }.isSuccess
        if (!promoted) {
            // Android refused the foreground promotion (for example the dataSync budget
            // is exhausted). Do not run transfers without their notification.
            container.engine.pauseAllForSystem(PauseReason.SERVICE_REFUSED)
            stopSelf()
            return START_NOT_STICKY
        }

        // A real start supersedes the notice left behind by a timed-out run.
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(BUDGET_NOTIFICATION_ID) }

        if (bootResume) {
            bootPending = true
            bootDeadlineMs = SystemClock.elapsedRealtime() + BOOT_RESUME_WAIT_MS
        }

        collector?.cancel()
        collector = scope.launch {
            combine(container.engine.state, container.repo.tasks) { state, tasks ->
                state to tasks
            }.collect { (state, tasks) ->
                if (!state.running) {
                    if (bootPending && SystemClock.elapsedRealtime() < bootDeadlineMs) {
                        // Waiting for the network after boot; hold the foreground slot
                        // while the engine's auto-resume path looks for a usable link.
                        runCatching {
                            getSystemService(NotificationManager::class.java)
                                ?.notify(NOTIFICATION_ID, buildBootNotification())
                        }
                        return@collect
                    }
                    if (bootPending) {
                        stopBootWait()
                    } else {
                        ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    return@collect
                }
                bootPending = false
                bootJob?.cancel()
                bootJob = null
                val task = tasks.firstOrNull { it.id == state.activeTaskId }
                val manager = getSystemService(NotificationManager::class.java)
                manager.notify(NOTIFICATION_ID, buildNotification(task, state))
            }
        }

        if (bootResume) watchBootResume(container)

        return START_NOT_STICKY
    }

    /**
     * Boot resume. The process was started by [BootReceiver]; the engine's existing
     * connectivity auto-resume decides whether anything actually runs (it honors user
     * pauses, system pauses, consent and budgets). This only keeps the service alive
     * while waiting for the network, and stops it promptly when there is nothing to
     * resume or the grace period expires.
     */
    private fun watchBootResume(container: AppContainer) {
        bootJob?.cancel()
        bootJob = scope.launch {
            container.ready.await()
            val hasWork = container.engine.state.value.running ||
                container.repo.tasks.value.any { DownloadLifecycle.isBootResumeCandidate(it) }
            if (!hasWork) {
                stopBootWait()
                return@launch
            }
            val remaining = (bootDeadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            delay(remaining)
            if (bootPending && !container.engine.state.value.running) stopBootWait()
        }
    }

    private fun stopBootWait() {
        bootPending = false
        bootJob?.cancel()
        bootJob = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        collector?.cancel()
        bootJob?.cancel()
        scope.cancel()
        runCatching { (application as NetFusionApp).container.links.setServiceActive("download", false) }
        super.onDestroy()
    }

    /**
     * Android 15 calls this once a dataSync service has used six hours inside a
     * 24-hour window. The system then expects the service to be gone by the time the
     * callback returns; returning with it still running raises
     * ForegroundServiceDidNotStopInTimeException, so the transfer is paused (which
     * cancels the sockets and journals the completed chunks) and the service stopped
     * unconditionally.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        pauseForBudgetExhaustion()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            super.onTimeout(startId, fgsType)
        }
    }

    /** Android 14's short-service variant; NetFusion only declares dataSync, so this is belt and braces. */
    override fun onTimeout(startId: Int) {
        pauseForBudgetExhaustion()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            super.onTimeout(startId)
        }
    }

    private fun pauseForBudgetExhaustion() {
        val container = runCatching { (application as NetFusionApp).container }.getOrNull()

        // Stop following engine updates first: the collector would otherwise repost the
        // ongoing "downloading" notification while the pause is still unwinding, leaving
        // it on screen next to the pause notice.
        collector?.cancel()
        collector = null

        // Pause first: the engine cancels the in-flight calls and writes the journal, so a
        // resume continues from the last completed chunk instead of refetching the file.
        container?.engine?.pauseAllForSystem(PauseReason.FOREGROUND_BUDGET)

        // Leave the foreground state before returning; onTimeout must come back with the
        // service stopped. Removing the foreground notification is safe only if the
        // replacement is posted afterwards, under its own id.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()

        // Then explain the pause. A separate id keeps it from sharing the foreground
        // notification's slot, which stopForeground has just cleared.
        if (container?.settings?.settings?.value?.notifications != false) {
            runCatching {
                getSystemService(NotificationManager::class.java)?.notify(
                    BUDGET_NOTIFICATION_ID,
                    buildBudgetNotification(),
                )
            }
        }
    }

    private fun buildBudgetNotification(): android.app.Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(getString(R.string.notification_budget_title))
            .setContentText(getString(R.string.notification_budget_text))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(getString(R.string.notification_budget_text)),
            )
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .setOngoing(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()

    override fun onBind(intent: Intent?): IBinder? = null

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Foreground notice shown while a boot-started service waits for interrupted work. */
    private fun buildBootNotification(): android.app.Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_boot_resume))
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun buildNotification(task: DownloadTask?, state: EngineState?): android.app.Notification {
        val openApp = openAppIntent()
        val activeCount = state?.activeTransfers?.size ?: 0
        val multiple = activeCount > 1

        val title = when {
            multiple -> "$activeCount downloads"
            else -> task?.fileName ?: getString(R.string.app_name)
        }
        val text = if (task != null && state != null) {
            buildString {
                if (multiple) append("$activeCount active · ")
                append(formatSpeed(state.bytesPerSecond))
                append(" · ")
                if (multiple) {
                    append(task.fileName)
                } else {
                    append("${(task.progress * 100f).toInt()}%")
                }
                val cellular = state.linkRates.firstOrNull { it.linkId == LinkIds.CELLULAR }
                    ?.bytesPerSecond ?: 0L
                if (cellular > 0L) append(" · mobile data")
            }
        } else {
            getString(R.string.notification_downloading)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (!multiple && task != null && task.totalBytes > 0L) {
            builder.setProgress(1_000, (task.progress * 1_000f).toInt(), false)
        }

        return builder.build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_downloads),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_downloads_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 0x4E46

        /** Separate from [NOTIFICATION_ID]: the foreground slot is removed on timeout. */
        private const val BUDGET_NOTIFICATION_ID = 0x4E47

        /** Debug-only: makes the service take the Android 15 timeout path on demand. */
        const val ACTION_SIMULATE_BUDGET_TIMEOUT =
            "com.dzynova.netfusion.action.SIMULATE_BUDGET_TIMEOUT"

        /** Boot receiver entry point: hold the process while interrupted tasks resume. */
        const val ACTION_BOOT_RESUME = "com.dzynova.netfusion.action.BOOT_RESUME"

        /** How long a boot-started service waits for a usable link before standing down. */
        private const val BOOT_RESUME_WAIT_MS = 60_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadService::class.java),
            )
        }

        fun startBootResume(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadService::class.java).setAction(ACTION_BOOT_RESUME),
            )
        }

        /** Debug-only entry point for [ACTION_SIMULATE_BUDGET_TIMEOUT]. */
        fun simulateBudgetTimeout(context: Context) {
            context.startService(
                Intent(context, DownloadService::class.java)
                    .setAction(ACTION_SIMULATE_BUDGET_TIMEOUT),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DownloadService::class.java))
        }
    }
}
