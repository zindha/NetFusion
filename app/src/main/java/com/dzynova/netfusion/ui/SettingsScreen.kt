package com.dzynova.netfusion.ui

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dzynova.netfusion.BuildConfig
import com.dzynova.netfusion.R
import com.dzynova.netfusion.download.AppSettings
import com.dzynova.netfusion.download.RoutingApps
import com.dzynova.netfusion.download.storageFolderLabel
import com.dzynova.netfusion.download.FolderFailure
import java.io.File

@Composable
fun SettingsScreen(
    settings: AppSettings,
    routingActive: Boolean,
    routingStarting: Boolean,
    routingError: String?,
    onRoutingApps: (RoutingApps) -> Unit,
    onAdaptiveRouting: (Boolean) -> Unit,
    onParallelDownloads: (Int) -> Unit,
    onAdaptiveDownloads: (Boolean) -> Unit,
    onNotifications: (Boolean) -> Unit,
    onRouting: (Boolean) -> Unit,
    onRetryRouting: () -> Unit,
    onDismissRoutingError: () -> Unit,
    onResetTraffic: () -> Unit,
    onChooseFolder: () -> Unit,
    folderBusy: Boolean,
    folderError: FolderFailure?,
    onResetFolder: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val privacyUrl = stringResource(R.string.privacy_policy_url)
    val customFolder = remember(settings.downloadTreeUri) {
        storageFolderLabel(settings.downloadTreeUri)
    }
    val downloadsFolder = remember(context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Internal storage/Download/NetFusion"
        } else {
            val dir = context.getExternalFilesDir(null)?.let { File(it, "downloads") }
                ?: File(context.filesDir, "downloads")
            dir.absolutePath.replace("/storage/emulated/0/", "Internal storage/")
        }
    }
    var showRoutingInfo by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, top = 12.dp, end = 18.dp, bottom = 32.dp),
    ) {
        item {
            BrandBar("SETTINGS / 04")
            Spacer(Modifier.height(16.dp))
            Hairline()
            Spacer(Modifier.height(18.dp))
            Text(
                "Set the limits.",
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "No account, no cloud, no server. Only the rules you set here.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        item {
            SectionHeader(title = "Interface", index = "01", trailing = "Local")

            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Download notifications", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(2.dp))
                    Text("PROGRESS WHILE A TRANSFER RUNS", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                LineSwitch(
                    checked = settings.notifications,
                    onCheckedChange = onNotifications,
                    contentDescription = "Download notifications",
                )
            }
        }

        item {
            SectionHeader(title = "Data", index = "02", trailing = "On device")

            Text("Simultaneous downloads", style = MaterialTheme.typography.titleSmall)
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (count in AppSettings.PARALLEL_RANGE) {
                    FilterChip(
                        selected = settings.parallelDownloads == count,
                        onClick = { onParallelDownloads(count) },
                        label = { Text("$count", Modifier.fillMaxWidth(), textAlign = TextAlign.Center) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Text(if (settings.adaptiveDownloads) "Adaptive downloads can use up to this many slots."
                else "Raising the limit starts queued files. Lowering it lets active downloads finish.",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Adaptive downloads", style = MaterialTheme.typography.titleSmall)
                    Text("Adjusts how many files start based on download speed. Active files keep running.",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                LineSwitch(
                    checked = settings.adaptiveDownloads,
                    onCheckedChange = onAdaptiveDownloads,
                    contentDescription = "Adaptive downloads",
                )
            }
            Spacer(Modifier.height(12.dp))
            Hairline()

            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Reset today's counters", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(2.dp))
                    Text("CLEARS PER-LINK FIGURES ON LINKS", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                MiniButton(label = "Reset", onClick = { confirmReset = true })
            }

            Hairline()

            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Downloads folder", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(3.dp))
                    MonoText(
                        text = customFolder ?: downloadsFolder,
                        size = 11.5.sp,
                        letterSpacing = 0.4.sp,
                        maxLines = 2,
                    )
                    if (customFolder != null) {
                        Spacer(Modifier.height(4.dp))
                        MonoText(
                            text = "CUSTOM FOLDER",
                            size = 10.sp,
                            letterSpacing = 1.sp,
                            maxLines = 1,
                            color = colors.secondary,
                        )
                    }
                }
                MiniButton(label = "Change", onClick = onChooseFolder, enabled = !folderBusy)
            }
            if (customFolder != null) {
                MiniButton(label = "Use default folder", onClick = onResetFolder, enabled = !folderBusy)
                Spacer(Modifier.height(8.dp))
            }
            if (folderError != null) {
                val reason = when (folderError) {
                    FolderFailure.ACCESS -> "Couldn’t verify random writes. Try a writable folder on your device or SD card."
                    FolderFailure.CLEANUP -> "Couldn’t remove the test file. Delete NetFusion-check-*.tmp in the chosen folder and try another folder."
                    FolderFailure.PERMISSION -> "Android couldn’t keep access. Choose the folder again and allow read and write access."
                }
                Text("Folder unchanged. $reason", color = colors.error, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                if (folderBusy) {
                    "Checking folder access…"
                } else if (customFolder != null) {
                    "New downloads are saved directly in the folder you chose. Existing files " +
                        "stay where they are. Android grants access through its folder picker, " +
                        "so NetFusion still needs no storage permission."
                } else {
                    "Files land in the device Downloads folder under NetFusion, so any file " +
                        "manager can reach them. Choose Change to save new downloads in another " +
                        "folder. NetFusion never asks for storage permission."
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            if (!folderBusy) Text("Choosing a folder creates and removes a small test file.",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }

        item {
            SectionHeader(
                title = "Routing",
                index = "03",
                trailing = when {
                    routingActive -> "On"
                    routingStarting -> "Starting"
                    else -> "Beta"
                },
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Fusion Routing",
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.onSurface,
                        )
                        Spacer(Modifier.width(8.dp))
                        Badge(
                            label = when {
                                routingActive -> "Active"
                                routingStarting -> "Starting"
                                else -> "Beta"
                            },
                            color = when {
                                routingActive -> colors.secondary
                                routingStarting -> colors.primary
                                else -> colors.onSurfaceVariant
                            },
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    MonoText(
                        text = when {
                            routingActive -> "ON · LOCAL VPN · PER-CONNECTION"
                            routingStarting -> "STARTING · LOCAL VPN · PER-CONNECTION"
                            else -> "OFF · LOCAL VPN · PER-CONNECTION"
                        },
                        size = 10.5.sp,
                        letterSpacing = 0.8.sp,
                        maxLines = 2,
                        color = colors.onSurfaceVariant,
                    )
                }
                LineSwitch(
                    checked = routingActive || routingStarting,
                    onCheckedChange = onRouting,
                    contentDescription = "Fusion Routing",
                )
            }

            if (routingError != null) {
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.error.copy(alpha = 0.06f), MaterialTheme.shapes.small)
                        .border(1.dp, colors.error.copy(alpha = 0.45f), MaterialTheme.shapes.small)
                        .padding(12.dp),
                ) {
                    MonoText(
                        text = "ROUTING\nFAULT",
                        size = 11.sp,
                        weight = FontWeight.Medium,
                        letterSpacing = 1.2.sp,
                        color = colors.error,
                        maxLines = 2,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = routingError,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MiniButton(label = "Try again", onClick = onRetryRouting)
                        Spacer(Modifier.width(8.dp))
                        MiniButton(label = "Dismiss", onClick = onDismissRoutingError)
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                "Routes other apps' TCP and UDP connections through the links enabled on the " +
                    "Links tab. Each connection is pinned to one link; new connections spread " +
                    "across eligible links. It needs Android's VPN permission, is off by " +
                    "default, and never uses a relay. NetFusion's own downloads stay outside " +
                    "the tunnel so they keep fusing both links.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Adaptive link selection", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        if (settings.adaptiveRouting) {
                            "New connections favor links with faster TCP setup and fewer timeouts. " +
                                "This can increase mobile data use in ALWAYS mode."
                        } else {
                            "New connections rotate evenly across eligible links."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                LineSwitch(
                    checked = settings.adaptiveRouting,
                    onCheckedChange = onAdaptiveRouting,
                    contentDescription = "Adaptive link selection",
                )
            }
            RoutingAppPicker(settings.routingApps, routingActive || routingStarting, onRoutingApps)
            Spacer(Modifier.height(12.dp))
            MiniButton(
                label = "What it does and does not do",
                onClick = { showRoutingInfo = true },
            )
        }

        item {
            SectionHeader(title = "Privacy", index = "04", trailing = "No relay")

            Spacer(Modifier.height(10.dp))
            Text(
                "Links never leave the device.",
                style = MaterialTheme.typography.titleSmall,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "The download URL is sent directly to the host that serves it. No relay sees " +
                    "it, no analytics are collected, and no account exists to tie the file to you.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )

            Spacer(Modifier.height(14.dp))
            Hairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = "Open the privacy policy") {
                        openUrl(context, privacyUrl)
                    }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Privacy policy", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(3.dp))
                    MonoText(
                        text = privacyUrl.removePrefix("https://"),
                        size = 11.sp,
                        letterSpacing = 0.4.sp,
                        maxLines = 1,
                    )
                }
                MonoText(
                    text = "OPEN",
                    size = 11.5.sp,
                    weight = FontWeight.Medium,
                    letterSpacing = 1.4.sp,
                    color = colors.secondary,
                )
            }
            Hairline()
        }

        item {
            SectionHeader(
                title = "About",
                index = "05",
                trailing = "v${BuildConfig.VERSION_NAME}",
            )

            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("NetFusion", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(2.dp))
                    MonoText("SERVERLESS CHUNK DOWNLOADER", size = 11.sp, letterSpacing = 0.3.sp, maxLines = 2)
                }
                MonoText(
                    text = "MINSDK 26",
                    size = 11.sp,
                    letterSpacing = 1.2.sp,
                )
            }

            Spacer(Modifier.height(12.dp))
            Hairline()
            Spacer(Modifier.height(10.dp))
            Text(
                "One TCP or QUIC stream cannot span two networks without a relay. NetFusion " +
                    "splits the file instead, which keeps every byte direct.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        item {
            Spacer(Modifier.height(22.dp))
            Text(
                "BUILT FOR ANDROID ${android.os.Build.VERSION.RELEASE} · ${BuildConfig.VERSION_NAME}",
                modifier = Modifier.fillMaxWidth(),
                fontFamily = InstrumentMono,
                fontSize = 11.sp,
                letterSpacing = 1.sp,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }

    if (showRoutingInfo) {
        InstrumentInfoDialog(
            eyebrow = "ROUTING / BETA",
            title = "Fusion Routing",
            body = "Fusion Routing is an optional local VPN inside NetFusion. It picks one " +
                "enabled link for each new TCP or UDP connection from other apps and keeps " +
                "that connection on the link it picked. There is no relay or NetFusion server; " +
                "traffic leaves directly over the chosen link.\n\n" +
                "In BOOST mode other apps use Wi-Fi or Ethernet whenever one is usable, with " +
                "mobile data only when no fixed link works. In ALWAYS mode, with your mobile " +
                "consent, new connections can use any eligible link. Adaptive selection uses " +
                "recent TCP setup times and timeouts to choose links for new TCP and UDP " +
                "connections. Turn it off for even rotation. Per-link and " +
                "global speed caps, the daily mobile budget, and today's counters apply to " +
                "relayed traffic too. IPv4 and IPv6 are supported. If no eligible link has " +
                "IPv6, apps can try IPv4.\n\n" +
                "What it will not do:\n" +
                "• split one TCP or QUIC stream across both links\n" +
                "• route through a relay or server of any kind\n" +
                "• run without your explicit VPN permission\n" +
                "• turn on automatically at boot\n" +
                "• relay ping, fragments or IPv6 extensions beyond skippable Hop-by-Hop and Destination Options\n\n" +
                "NetFusion's own downloads are excluded and keep fusing both links.",
            confirm = "Got it",
            onDismiss = { showRoutingInfo = false },
        )
    }

    if (confirmReset) {
        InstrumentInfoDialog(
            eyebrow = "DATA / RESET",
            title = "Reset today's counters?",
            body = "This clears the Wi-Fi and mobile data figures shown on the Links tab. " +
                "Your files and downloads are not touched.",
            confirm = "Reset",
            dismiss = "Cancel",
            onConfirm = {
                onResetTraffic()
                confirmReset = false
            },
            onDismiss = { confirmReset = false },
        )
    }
}

/** Opens an external URL in whatever handles it; a device with no handler stays put. */
private fun openUrl(context: Context, url: String) {
    val view = Intent(Intent.ACTION_VIEW, url.toUri())
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(view) }
}

@Composable
fun InstrumentInfoDialog(
    eyebrow: String,
    title: String,
    body: String,
    confirm: String,
    onDismiss: () -> Unit,
    dismiss: String? = null,
    onConfirm: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = {
            Column {
                MonoText(eyebrow, size = 11.sp, letterSpacing = 1.sp, maxLines = 2)
                Spacer(Modifier.height(6.dp))
                Text(title, style = MaterialTheme.typography.headlineSmall)
            }
        },
        text = {
            Text(
                body,
                modifier = Modifier.verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (onConfirm != null) onConfirm() else onDismiss()
                },
            ) {
                Text(
                    text = confirm,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
        dismissButton = if (dismiss != null) {
            {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = dismiss,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        } else {
            null
        },
    )
}
