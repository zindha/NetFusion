package com.dzynova.netfusion.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SignalCellular4Bar
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dzynova.netfusion.download.AppSettings
import com.dzynova.netfusion.model.LinkIds
import com.dzynova.netfusion.model.LinkSnapshot
import com.dzynova.netfusion.net.LinkTraffic

@Composable
fun LinksScreen(
    links: List<LinkSnapshot>,
    traffic: Map<String, LinkTraffic>,
    settings: AppSettings,
    error: String?,
    onCellularAssist: (Boolean) -> Unit,
    onWifiEnabled: (Boolean) -> Unit,
    onCellularEnabled: (Boolean) -> Unit,
    onCellularMode: (Boolean) -> Unit,
    onWifiCap: (Long?) -> Unit,
    onCellularCap: (Long?) -> Unit,
    onGlobalCap: (Long?) -> Unit,
    onBudget: (Long?) -> Unit,
    onResetTraffic: () -> Unit,
) {
    val wifi = links.firstOrNull { it.id == LinkIds.WIFI }
    val cellular = links.firstOrNull { it.id == LinkIds.CELLULAR }
    val colors = MaterialTheme.colorScheme

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, top = 12.dp, end = 18.dp, bottom = 32.dp),
    ) {
        item {
            BrandBar("LINKS / 02")
            Spacer(Modifier.height(16.dp))
            Hairline()
            Spacer(Modifier.height(18.dp))
            Text(
                "Live traffic",
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "NetFusion downloads and Fusion Routing traffic. Rates update every second.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        item {
            Spacer(Modifier.height(12.dp))
            TrafficPanel(links, traffic)
        }

        if (error != null) {
            item {
                Spacer(Modifier.height(18.dp))
                if (cellular?.available == true) {
                    LinkFault(error)
                } else {
                    LinkInfo(error)
                }
            }
        }

        item {
            Spacer(Modifier.height(12.dp))
            WifiSection(wifi, onWifiEnabled)
            Spacer(Modifier.height(22.dp))
            CellularSection(
                cellular = cellular,
                usedToday = traffic[LinkIds.CELLULAR]?.bytesToday ?: 0L,
                settings = settings,
                wifiAvailable = links.any { it.id == LinkIds.WIFI && it.available },
                onCellularAssist = onCellularAssist,
                onCellularEnabled = onCellularEnabled,
                onCellularMode = onCellularMode,
            )
            Spacer(Modifier.height(22.dp))
            TuneSection(
                wifi = wifi,
                settings = settings,
                onWifiCap = onWifiCap,
                onCellularCap = onCellularCap,
                onGlobalCap = onGlobalCap,
                onBudget = onBudget,
                onResetTraffic = onResetTraffic,
            )
        }

        item {
            Spacer(Modifier.height(22.dp))
            Hairline()
            Spacer(Modifier.height(12.dp))
            MonoText(
                text = "SPLIT BY BYTE RANGE · EVERY BYTE DIRECT · NO ACCOUNT",
                modifier = Modifier.fillMaxWidth(),
                size = 11.sp,
                letterSpacing = 0.4.sp,
                maxLines = 3,
            )
        }
    }
}

@Composable
private fun TrafficPanel(links: List<LinkSnapshot>, traffic: Map<String, LinkTraffic>) {
    val palette = LocalLinkColors.current
    val rows = listOf(LinkIds.WIFI to "Wi-Fi", LinkIds.CELLULAR to "Mobile data", LinkIds.ETHERNET to "Ethernet")
    Panel {
        rows.forEachIndexed { index, (id, label) ->
            val link = links.firstOrNull { it.id == id }
            if (id == LinkIds.ETHERNET && link == null && id !in traffic) return@forEachIndexed
            val stats = traffic[id] ?: LinkTraffic(0, 0, 0)
            if (index > 0) {
                Spacer(Modifier.height(12.dp))
                Hairline()
                Spacer(Modifier.height(12.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val tint = when (id) {
                    LinkIds.WIFI -> palette.wifi
                    LinkIds.CELLULAR -> palette.cellular
                    else -> MaterialTheme.colorScheme.primary
                }
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = tint)
                Text("${formatBytes(stats.bytesToday)} today", style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth()) {
                StatPair("Download", formatSpeed(stats.downBytesPerSecond), Modifier.weight(1f))
                StatPair("Upload", formatSpeed(stats.upBytesPerSecond), Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun WifiSection(
    wifi: LinkSnapshot?,
    onWifiEnabled: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalLinkColors.current
    val connected = wifi != null && wifi.available

    val state = when {
        wifi == null || !wifi.available -> "ABSENT"
        !wifi.enabled -> "EXCLUDED"
        else -> "CONNECTED"
    }
    val subtitle = when {
        wifi == null -> "No Wi-Fi radio reported"
        !wifi.available -> "Not connected to a network"
        !wifi.enabled -> "Excluded from transfers"
        else -> "${formatMbpsFromKbps(wifi.downKbps)} · ${if (wifi.metered) "METERED" else "UNMETERED"}"
    }

    Column(Modifier.fillMaxWidth()) {
        SectionHeader(title = "Wi-Fi", index = "01", trailing = state)
        Spacer(Modifier.height(10.dp))
        Panel {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconTile(icon = Icons.Rounded.Wifi, tint = palette.wifi)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(
                        color = if (connected && wifi?.enabled == true) palette.wifi else palette.idle,
                        pulse = connected && wifi?.enabled == true,
                    )
                    Spacer(Modifier.width(7.dp))
                    Text("Wi-Fi", style = MaterialTheme.typography.titleMedium)
                }
                Spacer(Modifier.height(3.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            LineSwitch(
                checked = connected && wifi?.enabled == true,
                onCheckedChange = onWifiEnabled,
                enabled = connected,
                contentDescription = "Use Wi-Fi for downloads",
            )
        }

        }
    }
}

@Composable
private fun TuneSection(
    wifi: LinkSnapshot?,
    settings: AppSettings,
    onWifiCap: (Long?) -> Unit,
    onCellularCap: (Long?) -> Unit,
    onGlobalCap: (Long?) -> Unit,
    onBudget: (Long?) -> Unit,
    onResetTraffic: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        SectionHeader(title = "Tune", index = "03", trailing = "LIMITS")
        Spacer(Modifier.height(10.dp))
        Panel {
            LineSlider(
                label = "Wi-Fi speed cap",
                value = mbValue(wifi?.capBytesPerSecond),
                valueRange = 0f..MAX_CAP_MB,
                steps = CAP_STEPS,
                valueText = { if (it < 0.5f) "UNLIMITED" else "${it.toInt()} MB/S" },
                onCommit = { onWifiCap(if (it < 0.5f) null else (it * 1024.0 * 1024.0).toLong()) },
                enabled = wifi?.enabled == true,
            )
            Spacer(Modifier.height(16.dp))
            LineSlider(
                label = "Mobile speed cap",
                value = mbValue(settings.cellularCapBytesPerSecond),
                valueRange = 0f..MAX_CAP_MB,
                steps = CAP_STEPS,
                valueText = { if (it < 0.5f) "UNLIMITED" else "${it.toInt()} MB/S" },
                onCommit = { onCellularCap(if (it < 0.5f) null else (it * 1024.0 * 1024.0).toLong()) },
                enabled = settings.cellularEnabled,
            )
            Spacer(Modifier.height(16.dp))
            LineSlider(
                label = "Global speed cap",
                value = mbValue(settings.globalCapBytesPerSecond),
                valueRange = 0f..MAX_CAP_MB,
                steps = CAP_STEPS,
                valueText = { if (it < 0.5f) "UNLIMITED" else "${it.toInt()} MB/S" },
                onCommit = { onGlobalCap(if (it < 0.5f) null else (it * 1024.0 * 1024.0).toLong()) },
            )
            Spacer(Modifier.height(16.dp))
            LineSlider(
                label = "Daily data budget",
                value = gbValue(settings.cellularDailyBudgetBytes),
                valueRange = 0f..MAX_BUDGET_GB,
                steps = BUDGET_STEPS,
                valueText = { if (it < 0.5f) "NO LIMIT" else "${it.toInt()} GB" },
                onCommit = { onBudget(if (it < 0.5f) null else (it * 1024.0 * 1024.0 * 1024.0).toLong()) },
                enabled = settings.cellularEnabled,
            )
        }
        Spacer(Modifier.height(12.dp))
        Explainer(onResetTraffic)
    }
}

@Composable
private fun CellularSection(
    usedToday: Long,
    cellular: LinkSnapshot?,
    settings: AppSettings,
    wifiAvailable: Boolean,
    onCellularAssist: (Boolean) -> Unit,
    onCellularEnabled: (Boolean) -> Unit,
    onCellularMode: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalLinkColors.current
    val available = cellular?.available == true

    val subtitle = when {
        !settings.cellularAssist -> "Downloads use Wi-Fi only"
        cellular == null -> "Waiting for mobile data"
        !cellular.available -> "Not connected right now"
        !settings.cellularEnabled -> "Connected but excluded"
        else -> "${formatMbpsFromKbps(cellular.downKbps)} · METERED"
    }

    Column(Modifier.fillMaxWidth()) {
        SectionHeader(
            title = "Cellular",
            index = "02",
            trailing = if (settings.cellularAssist) "ASSIST ON" else "ASSIST OFF",
        )
        Spacer(Modifier.height(10.dp))
        Panel {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconTile(icon = Icons.Rounded.SignalCellular4Bar, tint = palette.cellular)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Fuse mobile data", style = MaterialTheme.typography.titleMedium)
                }
                Spacer(Modifier.height(3.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            LineSwitch(
                checked = settings.cellularAssist,
                onCheckedChange = onCellularAssist,
                contentDescription = "Fuse mobile data",
            )
        }

        if (!settings.cellularAssist) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Turn this on to add mobile data to your downloads. Android keeps the cellular " +
                    "connection alive under Wi-Fi only because NetFusion asks it to.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        } else {
            Spacer(Modifier.height(10.dp))
            Hairline()

            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Use this link", style = MaterialTheme.typography.bodyMedium)
                    MonoText(
                        text = when {
                            !available -> "NOT CONNECTED"
                            !settings.cellularEnabled -> "EXCLUDED FROM TRANSFERS"
                            !wifiAvailable -> "PRIMARY LINK — NO WI-FI"
                            settings.cellularBoostOnly -> "BOOSTS WI-FI WHEN IT FALLS BEHIND"
                            else -> "USED FOR EVERY DOWNLOAD"
                        },
                        size = 11.5.sp,
                        letterSpacing = 1.sp,
                        maxLines = 3,
                    )
                }
                LineSwitch(
                    checked = settings.cellularEnabled,
                    onCheckedChange = onCellularEnabled,
                    enabled = available,
                    contentDescription = "Use cellular for transfers",
                )
            }

            Hairline()

            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                Column {
                    Text("Cellular joins", style = MaterialTheme.typography.bodyMedium)
                    MonoText(
                        text = if (settings.cellularBoostOnly) {
                            "ONLY WHEN WI-FI FALLS BEHIND"
                        } else {
                            "FROM THE FIRST BYTE, WITH WI-FI"
                        },
                        size = 11.5.sp,
                        letterSpacing = 0.3.sp,
                        maxLines = 2,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModeOption(
                        label = "BOOST",
                        selected = settings.cellularBoostOnly,
                        onClick = { onCellularMode(true) },
                    )
                    ModeOption(
                        label = "ALWAYS",
                        selected = !settings.cellularBoostOnly,
                        onClick = { onCellularMode(false) },
                    )
                }
            }

            Hairline()
            Spacer(Modifier.height(12.dp))

            Row(Modifier.fillMaxWidth()) {
                StatPair(
                    label = "Used today",
                    value = formatBytes(usedToday),
                    modifier = Modifier.weight(1f),
                )
                StatPair(
                    label = "Daily budget",
                    value = settings.cellularDailyBudgetBytes?.let(::formatBytes) ?: "Unlimited",
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(Modifier.height(16.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .border(1.dp, colors.outlineVariant, MaterialTheme.shapes.small)
                    .padding(12.dp),
            ) {
                MonoText(
                    text = "METERED",
                    modifier = Modifier.width(58.dp).padding(top = 1.dp),
                    size = 11.sp,
                    weight = FontWeight.Medium,
                    letterSpacing = 1.2.sp,
                    color = colors.onSurface,
                )
                Text(
                    "Mobile data is metered. A 4 GB download spends 4 GB of your plan, and some " +
                        "carriers restrict using both radios at once.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            }
        }
    }
}

@Composable
private fun LinkInfo(message: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, MaterialTheme.shapes.small)
            .border(1.dp, colors.outlineVariant, MaterialTheme.shapes.small)
            .padding(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        MonoText(
            text = "LINK\nSTATE",
            modifier = Modifier.width(58.dp),
            size = 11.sp,
            weight = FontWeight.Medium,
            letterSpacing = 1.2.sp,
            color = colors.onSurface,
            maxLines = 2,
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = "Mobile data activates during downloads",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurface,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LinkFault(message: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.error.copy(alpha = 0.06f), MaterialTheme.shapes.small)
            .border(1.dp, colors.error.copy(alpha = 0.45f), MaterialTheme.shapes.small)
            .padding(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        MonoText(
            text = "LINK\nFAULT",
            modifier = Modifier.width(58.dp),
            size = 11.sp,
            weight = FontWeight.Medium,
            letterSpacing = 1.2.sp,
            color = colors.error,
            maxLines = 2,
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = colors.error,
        )
    }
}

@Composable
private fun Explainer(onResetTraffic: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val steps = listOf(
        "A file is split into byte ranges, not mirrored.",
        "Each link fetches different ranges at the same time.",
        "If one link drops, its unfinished ranges move to the other.",
        "Hosts that forbid byte ranges fall back to one link.",
    )

    Column(Modifier.fillMaxWidth()) {
        SectionHeader(title = "How fusion works", index = "04", trailing = "4 STEPS")

        steps.forEachIndexed { index, line ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                MonoText(
                    text = "%02d".format(index + 1),
                    modifier = Modifier.width(26.dp),
                    size = 11.sp,
                    letterSpacing = 1.sp,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    text = line,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface,
                )
            }
            if (index != steps.lastIndex) Hairline()
        }

        Spacer(Modifier.height(14.dp))
        MiniButton(label = "Reset today's counters", onClick = onResetTraffic)
    }
}

/** Segmented-mode control: the selected side fills, the idle side is a ghost outline. */
@Composable
private fun ModeOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelLarge) },
        modifier = Modifier.heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.medium,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = colors.onSurface,
            selectedLabelColor = colors.surface,
        ),
    )
}

private fun mbValue(bytesPerSecond: Long?): Float =
    ((bytesPerSecond ?: 0L) / MIB.toDouble()).toFloat().coerceIn(0f, MAX_CAP_MB)

private fun gbValue(bytes: Long?): Float =
    ((bytes ?: 0L) / GIB.toDouble()).toFloat().coerceIn(0f, MAX_BUDGET_GB)

private const val MAX_CAP_MB = 50f
private const val CAP_STEPS = 9
private const val MAX_BUDGET_GB = 20f
private const val BUDGET_STEPS = 3
private const val MIB = 1024f * 1024f
private const val GIB = 1024f * 1024f * 1024f
