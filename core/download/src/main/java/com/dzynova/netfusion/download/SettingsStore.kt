package com.dzynova.netfusion.download

import android.content.Context
import com.dzynova.netfusion.model.LinkIds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RoutingApps(
    val includeOnly: Boolean = false,
    val packages: Set<String> = emptySet(),
) {
    fun filterPackages(self: String): Set<String> =
        if (includeOnly) packages - self else packages + self

    // Android treats an empty allowlist as unrestricted routing.
    fun canStart(added: Int): Boolean = !includeOnly || added > 0
}

data class AppSettings(
    val cellularAssist: Boolean = false,
    val wifiEnabled: Boolean = true,
    val cellularEnabled: Boolean = true,
    val cellularConsent: Boolean = false,
    /**
     * True: cellular is a boost lane that joins only when Wi-Fi stays slow.
     * False: cellular fetches from the first byte alongside Wi-Fi.
     */
    val cellularBoostOnly: Boolean = true,
    val wifiCapBytesPerSecond: Long? = null,
    val cellularCapBytesPerSecond: Long? = null,
    val cellularDailyBudgetBytes: Long? = null,
    val globalCapBytesPerSecond: Long? = null,
    /** Persisted read/write grant for a user-chosen SAF folder; null means the default location. */
    val downloadTreeUri: String? = null,
    val notifications: Boolean = true,
    /** Whether the user enabled Fusion Routing; the service itself starts only from the UI. */
    val fusionRouting: Boolean = false,
    val routingApps: RoutingApps = RoutingApps(),
    val adaptiveRouting: Boolean = true,
    val parallelDownloads: Int = DEFAULT_PARALLEL_DOWNLOADS,
    val adaptiveDownloads: Boolean = false,
) {
    companion object {
        const val DEFAULT_PARALLEL_DOWNLOADS = 3
        val PARALLEL_RANGE = 1..5
    }

    fun isEnabled(linkId: String): Boolean = when (linkId) {
        LinkIds.WIFI -> wifiEnabled
        LinkIds.CELLULAR -> cellularEnabled
        else -> true
    }

    fun capFor(linkId: String): Long? = when (linkId) {
        LinkIds.WIFI -> wifiCapBytesPerSecond
        LinkIds.CELLULAR -> cellularCapBytesPerSecond
        else -> null
    }
}

class SettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences("netfusion_settings", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun setCellularAssist(enabled: Boolean) = update {
        it.copy(cellularAssist = enabled, cellularConsent = it.cellularConsent || enabled)
    }

    fun setWifiEnabled(enabled: Boolean) = update { it.copy(wifiEnabled = enabled) }

    fun setCellularEnabled(enabled: Boolean) = update { it.copy(cellularEnabled = enabled) }

    fun setCellularBoostOnly(boostOnly: Boolean) = update { it.copy(cellularBoostOnly = boostOnly) }

    fun setWifiCap(bytesPerSecond: Long?) = update { it.copy(wifiCapBytesPerSecond = bytesPerSecond) }

    fun setCellularCap(bytesPerSecond: Long?) =
        update { it.copy(cellularCapBytesPerSecond = bytesPerSecond) }

    fun setCellularDailyBudget(bytes: Long?) =
        update { it.copy(cellularDailyBudgetBytes = bytes) }

    fun setGlobalCap(bytesPerSecond: Long?) =
        update { it.copy(globalCapBytesPerSecond = bytesPerSecond) }

    fun setDownloadTreeUri(uri: String?) =
        update { it.copy(downloadTreeUri = uri?.takeIf { value -> value.isNotBlank() }) }

    fun setNotifications(enabled: Boolean) = update { it.copy(notifications = enabled) }

    fun setFusionRouting(enabled: Boolean) = update { it.copy(fusionRouting = enabled) }

    fun setRoutingApps(apps: RoutingApps) = update { it.copy(routingApps = apps) }

    fun setAdaptiveRouting(enabled: Boolean) = update { it.copy(adaptiveRouting = enabled) }

    fun setParallelDownloads(count: Int) = update {
        it.copy(parallelDownloads = count.coerceIn(AppSettings.PARALLEL_RANGE))
    }

    fun setAdaptiveDownloads(enabled: Boolean) = update { it.copy(adaptiveDownloads = enabled) }

    @Synchronized
    private fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        write(next)
    }

    private fun write(value: AppSettings) {
        prefs.edit()
            .putBoolean(KEY_CELLULAR_ASSIST, value.cellularAssist)
            .putBoolean(KEY_WIFI_ENABLED, value.wifiEnabled)
            .putBoolean(KEY_CELLULAR_ENABLED, value.cellularEnabled)
            .putBoolean(KEY_CELLULAR_CONSENT, value.cellularConsent)
            .putBoolean(KEY_CELLULAR_BOOST_ONLY, value.cellularBoostOnly)
            .putLongOrRemove(KEY_WIFI_CAP, value.wifiCapBytesPerSecond)
            .putLongOrRemove(KEY_CELLULAR_CAP, value.cellularCapBytesPerSecond)
            .putLongOrRemove(KEY_CELLULAR_BUDGET, value.cellularDailyBudgetBytes)
            .putLongOrRemove(KEY_GLOBAL_CAP, value.globalCapBytesPerSecond)
            .putStringOrRemove(KEY_DOWNLOAD_TREE_URI, value.downloadTreeUri)
            .putBoolean(KEY_NOTIFICATIONS, value.notifications)
            .putBoolean(KEY_FUSION_ROUTING, value.fusionRouting)
            .putBoolean(KEY_ADAPTIVE_ROUTING, value.adaptiveRouting)
            .putInt(KEY_PARALLEL, value.parallelDownloads)
            .putBoolean(KEY_ADAPTIVE_DOWNLOADS, value.adaptiveDownloads)
            .putBoolean("routing_include_only", value.routingApps.includeOnly)
            .putStringSet("routing_packages", value.routingApps.packages)
            .apply()
    }

    private fun read(): AppSettings = AppSettings(
        cellularAssist = prefs.getBoolean(KEY_CELLULAR_ASSIST, false),
        wifiEnabled = prefs.getBoolean(KEY_WIFI_ENABLED, true),
        cellularEnabled = prefs.getBoolean(KEY_CELLULAR_ENABLED, true),
        cellularConsent = prefs.getBoolean(KEY_CELLULAR_CONSENT, false),
        cellularBoostOnly = prefs.getBoolean(KEY_CELLULAR_BOOST_ONLY, true),
        wifiCapBytesPerSecond = prefs.getLongOrNull(KEY_WIFI_CAP),
        cellularCapBytesPerSecond = prefs.getLongOrNull(KEY_CELLULAR_CAP),
        cellularDailyBudgetBytes = prefs.getLongOrNull(KEY_CELLULAR_BUDGET),
        globalCapBytesPerSecond = prefs.getLongOrNull(KEY_GLOBAL_CAP),
        downloadTreeUri = prefs.getString(KEY_DOWNLOAD_TREE_URI, null),
        notifications = prefs.getBoolean(KEY_NOTIFICATIONS, true),
        fusionRouting = prefs.getBoolean(KEY_FUSION_ROUTING, false),
        adaptiveRouting = prefs.getBoolean(KEY_ADAPTIVE_ROUTING, true),
        parallelDownloads = prefs.getInt(KEY_PARALLEL, AppSettings.DEFAULT_PARALLEL_DOWNLOADS)
            .coerceIn(AppSettings.PARALLEL_RANGE),
        adaptiveDownloads = prefs.getBoolean(KEY_ADAPTIVE_DOWNLOADS, false),
        routingApps = RoutingApps(
            prefs.getBoolean("routing_include_only", false),
            prefs.getStringSet("routing_packages", null).orEmpty().toSet(),
        ),
    )

    private fun android.content.SharedPreferences.getLongOrNull(key: String): Long? =
        if (contains(key)) getLong(key, 0L).takeIf { it > 0L } else null

    private fun android.content.SharedPreferences.Editor.putLongOrRemove(key: String, value: Long?):
        android.content.SharedPreferences.Editor =
        if (value != null && value > 0L) putLong(key, value) else remove(key)

    private fun android.content.SharedPreferences.Editor.putStringOrRemove(key: String, value: String?):
        android.content.SharedPreferences.Editor =
        if (!value.isNullOrBlank()) putString(key, value) else remove(key)

    private companion object {
        const val KEY_CELLULAR_ASSIST = "cellular_assist"
        const val KEY_WIFI_ENABLED = "wifi_enabled"
        const val KEY_CELLULAR_ENABLED = "cellular_enabled"
        const val KEY_CELLULAR_CONSENT = "cellular_consent"
        const val KEY_CELLULAR_BOOST_ONLY = "cellular_boost_only"
        const val KEY_WIFI_CAP = "wifi_cap"
        const val KEY_CELLULAR_CAP = "cellular_cap"
        const val KEY_CELLULAR_BUDGET = "cellular_daily_budget"
        const val KEY_GLOBAL_CAP = "global_cap"
        const val KEY_DOWNLOAD_TREE_URI = "download_tree_uri"
        const val KEY_NOTIFICATIONS = "notifications"
        const val KEY_FUSION_ROUTING = "fusion_routing"
        const val KEY_ADAPTIVE_ROUTING = "adaptive_routing"
        const val KEY_PARALLEL = "parallel_downloads"
        const val KEY_ADAPTIVE_DOWNLOADS = "adaptive_downloads"
    }
}
