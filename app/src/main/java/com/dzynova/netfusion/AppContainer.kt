package com.dzynova.netfusion

import android.content.Context
import com.dzynova.netfusion.download.DownloadEngine
import com.dzynova.netfusion.download.DownloadRepository
import com.dzynova.netfusion.download.SettingsStore
import com.dzynova.netfusion.download.SpeedLimiter
import com.dzynova.netfusion.model.PauseReason
import com.dzynova.netfusion.net.LinkProvider
import com.dzynova.netfusion.net.TrafficLedger
import com.dzynova.netfusion.service.DownloadService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.ZonedDateTime

/** Manual composition root. One per process. */
class AppContainer(context: Context) {

    val appContext = context.applicationContext

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val ledger = TrafficLedger(appContext)
    val settings = SettingsStore(appContext)
    val links = LinkProvider(appContext, scope)
    val repo = DownloadRepository(appContext)
    val speedLimiter = SpeedLimiter()
    val engine = DownloadEngine(appContext, repo, links, ledger, settings, scope, speedLimiter)

    private val _routingActive = MutableStateFlow(false)
    val routingActive: StateFlow<Boolean> = _routingActive.asStateFlow()

    private val _routingStarting = MutableStateFlow(false)
    val routingStarting: StateFlow<Boolean> = _routingStarting.asStateFlow()

    private val _routingError = MutableStateFlow<String?>(null)
    val routingError: StateFlow<String?> = _routingError.asStateFlow()

    fun setRoutingActive(active: Boolean) {
        _routingActive.value = active
        if (active) {
            _routingStarting.value = false
            _routingError.value = null
        }
    }

    fun setRoutingStarting(starting: Boolean) {
        _routingStarting.value = starting
        if (starting) _routingError.value = null
    }

    fun setRoutingError(message: String?) {
        _routingError.value = message
        if (message != null) {
            _routingActive.value = false
            _routingStarting.value = false
        }
    }

    /** Completes once persisted tasks are loaded and the engine worker loop has started. */
    val ready = CompletableDeferred<Unit>()

    init {
        // Routing never auto-starts. A leftover preference can only come from a process
        // that died with its tunnel, so clear it instead of showing stale intent.
        if (settings.settings.value.fusionRouting) settings.setFusionRouting(false)

        links.start()
        links.setCellularAssist(settings.settings.value.cellularAssist)

        scope.launch {
            repo.load()
            engine.start()
            ready.complete(Unit)
        }

        scope.launch {
            settings.settings
                .map { it.cellularAssist }
                .distinctUntilChanged()
                .collect { links.setCellularAssist(it) }
        }

        // Start the foreground service when a task becomes active. Stopping is owned by
        // the service's own collector: a boot-started service may legitimately sit in the
        // foreground with no active task while it waits for the network to come up.
        scope.launch {
            engine.state
                .map { it.running }
                .distinctUntilChanged()
                .collect { running ->
                    if (running) startTransferService()
                }
        }

        scope.launch {
            while (true) {
                // Batch traffic writes, but wake at local midnight even on an idle day.
                val now = ZonedDateTime.now()
                val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
                withTimeoutOrNull(Duration.between(now, midnight).toMillis().coerceAtLeast(1)) {
                    ledger.awaitChanges()
                    kotlinx.coroutines.delay(5_000)
                }
                ledger.flush()
            }
        }
    }

    /**
     * Starts the transfer service, and pauses instead of running unsupervised when Android
     * refuses the start — [ForegroundServiceStartNotAllowedException] (an
     * [IllegalStateException]) when the app is in the background or the daily `dataSync`
     * budget is spent, or a [SecurityException] when the service type is not allowed.
     * A transfer that outlives its service has no notification and can be killed at will.
     */
    private fun startTransferService() {
        val failure = runCatching { DownloadService.start(appContext) }.exceptionOrNull() ?: return
        if (failure is IllegalStateException || failure is SecurityException) {
            engine.pauseAllForSystem(PauseReason.SERVICE_REFUSED)
        }
    }
}
