package com.dzynova.netfusion.ui

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dzynova.netfusion.AppContainer
import com.dzynova.netfusion.download.AppSettings
import com.dzynova.netfusion.download.FolderFailure
import com.dzynova.netfusion.download.checkDownloadFolder
import kotlinx.coroutines.withContext
import com.dzynova.netfusion.download.DownloadRequestContext
import com.dzynova.netfusion.download.RoutingApps
import com.dzynova.netfusion.model.DownloadTask
import com.dzynova.netfusion.model.EngineState
import com.dzynova.netfusion.model.LinkIds
import com.dzynova.netfusion.model.LinkSnapshot
import com.dzynova.netfusion.model.Transport
import com.dzynova.netfusion.net.AvailableLink
import com.dzynova.netfusion.net.TrafficSample
import com.dzynova.netfusion.service.FusionVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import android.net.Uri

class AppViewModel(private val container: AppContainer) : ViewModel() {

    val tasks: StateFlow<List<DownloadTask>> = container.repo.tasks
    val engine: StateFlow<EngineState> = container.engine.state
    val settings: StateFlow<AppSettings> = container.settings.settings
    val today: StateFlow<Map<String, Long>> = container.ledger.today
    // Each visible Links session starts with a fresh baseline, independent of disk flushes.
    val liveTraffic = flow {
        var previous: TrafficSample? = null
        while (true) {
            val current = container.ledger.sample(SystemClock.elapsedRealtime())
            emit(current.ratesSince(previous))
            previous = current
            delay(1_000)
        }
    }.flowOn(Dispatchers.Default)
    val linkError: StateFlow<String?> = container.links.error
    val routingActive: StateFlow<Boolean> = container.routingActive
    val routingStarting: StateFlow<Boolean> = container.routingStarting
    val routingError: StateFlow<String?> = container.routingError

    @Volatile
    private var routingStartAttempt = 0L

    val links: StateFlow<List<LinkSnapshot>> = combine(
        container.links.links,
        container.engine.state,
        container.settings.settings,
        container.ledger.today,
    ) { live, state, settingsNow, bytes ->
        snapshotLinks(live, state, settingsNow, bytes)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        snapshotLinks(emptyMap(), EngineState(), container.settings.settings.value, emptyMap()),
    )

    private val submission = MutableStateFlow<SubmissionState>(SubmissionState.Idle)

    // Project the explicit submission machine onto the existing public surface so the
    // UI keeps its current API while the flow's state lives in one machine.
    val isSubmitting: StateFlow<Boolean> = submission.map { s ->
        s is SubmissionState.Submitting
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val submitError: StateFlow<String?> = submission.map { s ->
        (s as? SubmissionState.Error)?.message
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun add(url: String, requestContext: DownloadRequestContext? = null, expectedSha256: String? = null) {
        // Pre-flight validation feeds the machine as data, so every way a submit can
        // fail is owned by the transition table, not scattered across branches.
        val message = SubmissionMachine.validate(url)
        step(SubmissionAction.Submit(url, valid = message == null, validationMessage = message))
        if (message != null) return

        viewModelScope.launch {
            try {
                container.engine.submit(url.trim(), requestContext, expectedSha256)
                step(SubmissionAction.Succeeded)
            } catch (t: Throwable) {
                step(SubmissionAction.Failed(t.message ?: "Could not start this download."))
            }
        }
    }

    fun clearSubmitError() = step(SubmissionAction.Dismissed)

    private fun step(action: SubmissionAction) {
        submission.value = SubmissionMachine.transition(submission.value, action)
    }

    fun pause(id: String) = container.engine.pause(id)

    fun resume(id: String) = container.engine.resume(id)
    fun resumeInterrupted() = container.engine.resumeInterrupted()

    fun cancel(id: String) = container.engine.cancel(id)

    fun remove(id: String) = container.engine.remove(id)

    fun setCellularAssist(enabled: Boolean) = container.settings.setCellularAssist(enabled)

    fun setWifiEnabled(enabled: Boolean) = container.settings.setWifiEnabled(enabled)

    fun setCellularEnabled(enabled: Boolean) = container.settings.setCellularEnabled(enabled)

    fun setCellularBoostOnly(boostOnly: Boolean) = container.settings.setCellularBoostOnly(boostOnly)

    fun setWifiCap(bytesPerSecond: Long?) = container.settings.setWifiCap(bytesPerSecond)

    fun setCellularCap(bytesPerSecond: Long?) = container.settings.setCellularCap(bytesPerSecond)

    fun setCellularBudget(bytes: Long?) = container.settings.setCellularDailyBudget(bytes)

    fun setGlobalCap(bytesPerSecond: Long?) = container.settings.setGlobalCap(bytesPerSecond)

    private val checkingFolder = MutableStateFlow(false)
    val folderBusy: StateFlow<Boolean> = checkingFolder
    private val folderFailure = MutableStateFlow<FolderFailure?>(null)
    val folderError: StateFlow<FolderFailure?> = folderFailure

    fun setDownloadTreeUri(uri: Uri?) {
        if (checkingFolder.value) return
        folderFailure.value = null
        if (uri == null) {
            container.settings.setDownloadTreeUri(null)
            return
        }
        checkingFolder.value = true
        viewModelScope.launch {
            try {
                val failure = withContext(Dispatchers.IO) {
                    checkDownloadFolder(container.appContext.contentResolver, uri)
                }
                if (failure == null) container.settings.setDownloadTreeUri(uri.toString())
                folderFailure.value = failure
            } finally {
                checkingFolder.value = false
            }
        }
    }

    fun setNotifications(enabled: Boolean) = container.settings.setNotifications(enabled)

    fun setAdaptiveRouting(enabled: Boolean) = container.settings.setAdaptiveRouting(enabled)
    fun setParallelDownloads(count: Int) = container.settings.setParallelDownloads(count)
    fun setAdaptiveDownloads(enabled: Boolean) = container.settings.setAdaptiveDownloads(enabled)

    fun setRoutingApps(apps: RoutingApps) =
        container.settings.setRoutingApps(apps)

    fun setFusionRouting(enabled: Boolean) {
        if (enabled) {
            if (container.routingActive.value || container.routingStarting.value) return
            val attempt = ++routingStartAttempt
            container.setRoutingError(null)
            container.setRoutingStarting(true)
            container.settings.setFusionRouting(true)
            val failure = runCatching {
                FusionVpnService.start(container.appContext)
            }.exceptionOrNull()
            if (failure != null) {
                failRouting(
                    "Could not start Fusion Routing. Check that another VPN is not active " +
                        "and try again.",
                )
                return
            }
            container.scope.launch {
                delay(ROUTING_START_TIMEOUT_MS)
                if (attempt == routingStartAttempt &&
                    container.routingStarting.value &&
                    !container.routingActive.value &&
                    container.routingError.value == null
                ) {
                    failRouting(
                        "Fusion Routing did not start. Check that another VPN is not active " +
                            "and try again.",
                    )
                    runCatching { FusionVpnService.stop(container.appContext) }
                }
            }
        } else {
            routingStartAttempt++
            container.settings.setFusionRouting(false)
            runCatching { FusionVpnService.stop(container.appContext) }
            container.setRoutingError(null)
            container.setRoutingActive(false)
            container.setRoutingStarting(false)
        }
    }

    fun clearRoutingError() = container.setRoutingError(null)

    private fun failRouting(message: String) {
        container.settings.setFusionRouting(false)
        container.setRoutingActive(false)
        container.setRoutingError(message)
        container.setRoutingStarting(false)
    }

    fun resetTraffic() = container.ledger.resetToday()

    fun open(context: Context, task: DownloadTask) {
        val path = task.localPath ?: return
        val appContext = context.applicationContext
        val contentUri = if (path.startsWith("content:")) path.toUri() else null
        val uri = when {
            contentUri != null && contentUri.authority == "media" -> contentUri
            contentUri != null -> Uri.Builder()
                .scheme("content")
                .authority("${appContext.packageName}.proxy")
                .appendPath("file")
                .appendQueryParameter("uri", path)
                .build()
            else -> {
                val file = File(path)
                if (!file.exists()) return
                FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", file)
            }
        }
        val type = task.contentType
            ?: contentUri?.let {
                runCatching { appContext.contentResolver.getType(it) }.getOrNull()
            }
            ?: "*/*"
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(view, "Open with")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { appContext.startActivity(chooser) }
    }

    companion object {
        private const val ROUTING_START_TIMEOUT_MS = 10_000L

        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AppViewModel(container) as T
            }
    }
}

private fun snapshotLinks(
    live: Map<String, AvailableLink>,
    state: EngineState,
    settings: AppSettings,
    today: Map<String, Long>,
): List<LinkSnapshot> {
    val rates = state.linkRates.associateBy { it.linkId }
    val known = listOf(
        Triple(LinkIds.WIFI, Transport.WIFI, "Wi-Fi"),
        Triple(LinkIds.CELLULAR, Transport.CELLULAR, "Mobile data"),
        Triple(LinkIds.ETHERNET, Transport.ETHERNET, "Ethernet"),
    )

    return known.mapNotNull { (id, transport, label) ->
        val link = live[id]
        if (transport == Transport.ETHERNET && link == null) return@mapNotNull null

        LinkSnapshot(
            id = id,
            label = link?.label ?: label,
            transport = transport,
            available = link != null,
            metered = link?.metered ?: (transport == Transport.CELLULAR),
            validated = link?.validated ?: false,
            downKbps = link?.downKbps ?: 0,
            upKbps = link?.upKbps ?: 0,
            enabled = settings.isEnabled(id),
            bytesPerSecond = rates[id]?.bytesPerSecond ?: 0L,
            bytesTransferred = rates[id]?.bytesTransferred ?: 0L,
            bytesToday = today[id] ?: 0L,
            capBytesPerSecond = settings.capFor(id),
            dailyBudgetBytes = if (transport == Transport.CELLULAR) {
                settings.cellularDailyBudgetBytes
            } else {
                null
            },
        )
    }
}
