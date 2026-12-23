package com.dzynova.netfusion.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import com.dzynova.netfusion.download.validOptionalSha256
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow

@Composable
fun AppRoot(vm: AppViewModel, sharedLink: StateFlow<String?>) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var showAddSheet by rememberSaveable { mutableStateOf(false) }
    var prefill by rememberSaveable { mutableStateOf("") }
    var pendingAssist by remember { mutableStateOf(false) }
    var pendingRouting by remember { mutableStateOf(false) }
    var wasSubmitting by remember { mutableStateOf(false) }

    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val links by vm.links.collectAsStateWithLifecycle()
    val engine by vm.engine.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val routingActive by vm.routingActive.collectAsStateWithLifecycle()
    val routingStarting by vm.routingStarting.collectAsStateWithLifecycle()
    val routingError by vm.routingError.collectAsStateWithLifecycle()
    val linkError by vm.linkError.collectAsStateWithLifecycle()
    val submitting by vm.isSubmitting.collectAsStateWithLifecycle()
    val submitError by vm.submitError.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) vm.setDownloadTreeUri(uri)
    }
    val vpnConsent = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) vm.setFusionRouting(true)
    }

    fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val incoming by sharedLink.collectAsStateWithLifecycle()
    LaunchedEffect(incoming) {
        if (!incoming.isNullOrBlank()) {
            prefill = incoming.orEmpty()
            showAddSheet = true
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            InstrumentBottomBar(
                current = tab,
                onSelect = { tab = it },
                activeCount = tasks.count { it.isActive } +
                    tasks.count { it.status == com.dzynova.netfusion.model.DownloadStatus.QUEUED },
                running = engine.running,
            )
        },
        floatingActionButton = {
            if (tab == 0) {
                AddLinkButton(
                    onClick = {
                        prefill = ""
                        showAddSheet = true
                    },
                )
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when (tab) {
                0 -> DownloadsScreen(
                    tasks = tasks,
                    engine = engine,
                    links = links,
                    onPause = vm::pause,
                    onResume = vm::resume,
                    onRecover = vm::resumeInterrupted,
                    onCancel = vm::cancel,
                    onOpen = { task -> vm.open(context, task) },
                    onAddLink = {
                        prefill = ""
                        showAddSheet = true
                    },
                )

                1 -> LinksScreen(
                    links = links,
                    traffic = vm.liveTraffic.collectAsStateWithLifecycle(initialValue = emptyMap()).value,
                    settings = settings,
                    error = linkError,
                    onCellularAssist = { enabled ->
                        if (enabled && !settings.cellularConsent) {
                            pendingAssist = true
                        } else {
                            vm.setCellularAssist(enabled)
                        }
                    },
                    onWifiEnabled = vm::setWifiEnabled,
                    onCellularEnabled = vm::setCellularEnabled,
                    onCellularMode = vm::setCellularBoostOnly,
                    onWifiCap = vm::setWifiCap,
                    onCellularCap = vm::setCellularCap,
                    onGlobalCap = vm::setGlobalCap,
                    onBudget = vm::setCellularBudget,
                    onResetTraffic = vm::resetTraffic,
                )

                2 -> BrowserScreen(
                    vm = vm,
                    onDownloadStarted = { tab = 0 },
                )

                else -> SettingsScreen(
                    settings = settings,
                    routingActive = routingActive,
                    routingStarting = routingStarting,
                    routingError = routingError,
                    onRoutingApps = vm::setRoutingApps,
                    onAdaptiveRouting = vm::setAdaptiveRouting,
                    onParallelDownloads = vm::setParallelDownloads,
                    onAdaptiveDownloads = vm::setAdaptiveDownloads,
                    onNotifications = vm::setNotifications,
                    onRouting = { enabled ->
                        if (enabled) {
                            pendingRouting = true
                        } else {
                            vm.setFusionRouting(false)
                        }
                    },
                    onRetryRouting = {
                        val consent = VpnService.prepare(context)
                        if (consent != null) {
                            vpnConsent.launch(consent)
                        } else {
                            vm.setFusionRouting(true)
                        }
                    },
                    onDismissRoutingError = vm::clearRoutingError,
                    onResetTraffic = vm::resetTraffic,
                    onChooseFolder = { folderPicker.launch(null) },
                    folderBusy = vm.folderBusy.collectAsStateWithLifecycle().value,
                    folderError = vm.folderError.collectAsStateWithLifecycle().value,
                    onResetFolder = { vm.setDownloadTreeUri(null) },
                )
            }
        }
    }

    LaunchedEffect(submitting) {
        if (submitting) {
            wasSubmitting = true
        } else if (wasSubmitting && showAddSheet && submitError == null) {
            wasSubmitting = false
            showAddSheet = false
            prefill = ""
            vm.clearSubmitError()
        }
    }

    if (showAddSheet) {
        AddDownloadSheet(
            initialUrl = prefill,
            submitting = submitting,
            error = submitError,
            onDismiss = {
                showAddSheet = false
                prefill = ""
                vm.clearSubmitError()
            },
            onSubmit = { url, checksum ->
                ensureNotificationPermission()
                vm.add(url, expectedSha256 = checksum)
            },
        )
    }

    if (pendingRouting) {
        InstrumentInfoDialog(
            eyebrow = "ROUTING / VPN PERMISSION",
            title = "Turn on Fusion Routing?",
            body = "Fusion Routing creates a local VPN on this phone so other apps' TCP and " +
                "UDP connections can leave over the links enabled in NetFusion.\n\n" +
                "• Apps: ${settings.routingApps.summary()}.\n" +
                "• Each connection is pinned to one link for its lifetime.\n" +
                "• In BOOST mode other apps use Wi-Fi or Ethernet, with mobile data only when " +
                "no fixed link works. In ALWAYS mode, with your mobile consent, new " +
                "connections can use any eligible link.\n" +
                (if (settings.adaptiveRouting) {
                    "• Links with faster recent TCP connections get more new traffic.\n"
                } else {
                    "• New connections rotate evenly across eligible links.\n"
                }) +
                "• Per-link and global caps, the daily mobile budget, and today's counters " +
                "apply to relayed traffic too.\n" +
                "• NetFusion's own downloads stay outside the tunnel and keep fusing links.\n" +
                "• IPv4 and IPv6 use local forwarding without a NetFusion server. " +
                "Ping and fragments are unsupported. IPv6 supports only skippable Hop-by-Hop and Destination Options.\n\n" +
                "Android will now ask for VPN permission. You can stop routing from its " +
                "notification or this switch at any time.",
            confirm = "Continue",
            dismiss = "Not now",
            onConfirm = {
                pendingRouting = false
                val consent = VpnService.prepare(context)
                if (consent != null) {
                    vpnConsent.launch(consent)
                } else {
                    vm.setFusionRouting(true)
                }
            },
            onDismiss = { pendingRouting = false },
        )
    }

    if (pendingAssist) {
        InstrumentInfoDialog(
            eyebrow = "CONSENT / CELLULAR",
            title = "Use mobile data too?",
            body = "NetFusion will ask Android to keep mobile data alive while Wi-Fi is on, " +
                "and send part of each download over it.\n\n" +
                "• Uses your data plan\n" +
                "• Default: joins in only when Wi-Fi alone is too slow\n" +
                "• Only downloads started in NetFusion\n" +
                "• Set a daily budget any time\n" +
                "• Turn it off whenever you like",
            confirm = "Enable fusion",
            dismiss = "Not now",
            onConfirm = {
                vm.setCellularAssist(true)
                pendingAssist = false
            },
            onDismiss = { pendingAssist = false },
        )
    }
}

@Composable
private fun InstrumentBottomBar(
    current: Int,
    onSelect: (Int) -> Unit,
    activeCount: Int = 0,
    running: Boolean = false,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Hairline()
        NavigationBar(
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
        ) {
            val icons = listOf(Icons.Rounded.Download, Icons.Rounded.Wifi, Icons.Rounded.Language, Icons.Rounded.Settings)
            listOf("Downloads", "Links", "Browser", "Settings").forEachIndexed { index, label ->
                NavigationBarItem(
                    selected = current == index,
                    onClick = { onSelect(index) },
                    icon = {
                        if (index == 0 && (activeCount > 0 || running)) {
                            androidx.compose.material3.BadgedBox(
                                badge = {
                                    androidx.compose.material3.Badge(
                                        containerColor = MaterialTheme.colorScheme.secondary,
                                        contentColor = MaterialTheme.colorScheme.onSecondary,
                                    ) {
                                        Text(
                                            text = if (activeCount > 0) activeCount.toString() else "•",
                                            style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp),
                                        )
                                    }
                                },
                            ) {
                                Icon(icons[index], contentDescription = label)
                            }
                        } else {
                            Icon(icons[index], contentDescription = label)
                        }
                    },
                    label = {
                        Text(label, style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp), maxLines = 1)
                    },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = MaterialTheme.colorScheme.onSurface,
                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                        indicatorColor = MaterialTheme.colorScheme.surfaceVariant,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                )
            }
        }
    }
}

@Composable
private fun AddLinkButton(onClick: () -> Unit) {
    ExtendedFloatingActionButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = "Add link" },
        icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
        text = { Text("Add link", style = MaterialTheme.typography.labelLarge) },
        shape = androidx.compose.foundation.shape.RoundedCornerShape(percent = 50),
        containerColor = MaterialTheme.colorScheme.onSurface,
        contentColor = MaterialTheme.colorScheme.surface,
    )
}

/** User-facing warning shown when a download link is plain http (no transport encryption). */
internal fun cleartextWarning(url: String): String? =
    if (url.trim().startsWith("http://")) {
        "This link uses http, so the download is not encrypted. Anyone on the network " +
            "between you and the server could tamper with the file. Prefer an https link."
    } else {
        null
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddDownloadSheet(
    initialUrl: String,
    submitting: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSubmit: (String, String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val clipboard = LocalClipboardManager.current
    var url by rememberSaveable(initialUrl) { mutableStateOf(initialUrl) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    var checksum by rememberSaveable(initialUrl) { mutableStateOf("") }
    val validChecksum = validOptionalSha256(checksum)
    val canSubmit = url.isNotBlank() && validChecksum && !submitting
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(submitting, error, submitted) {
        if (submitted && !submitting && error == null) onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = {
            Box(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .width(34.dp)
                        .height(2.dp)
                        .background(colors.outlineVariant),
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MonoText("NEW TRANSFER / 01", size = 11.sp, letterSpacing = 1.sp)
                MonoText("DIRECT HTTP", size = 11.sp, letterSpacing = 1.sp)
            }
            Spacer(Modifier.height(10.dp))
            Hairline()
            Spacer(Modifier.height(18.dp))

            Text("Add a direct link", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(6.dp))
            Text(
                "NetFusion splits the file into ranges and fetches them over every link you allow.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )

            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("File URL") },
                placeholder = {
                    MonoText(
                        text = "https://example.com/file.iso",
                        size = 13.sp,
                        letterSpacing = 0.2.sp,
                    )
                },
                singleLine = true,
                enabled = !submitting,
                isError = error != null,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = InstrumentMono,
                    fontSize = 14.sp,
                ),
                shape = MaterialTheme.shapes.medium,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.onSurface,
                    unfocusedBorderColor = colors.outlineVariant,
                    errorBorderColor = colors.error,
                    focusedTextColor = colors.onSurface,
                    unfocusedTextColor = colors.onSurface,
                    cursorColor = colors.onSurface,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                ),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(
                    onGo = {
                        if (canSubmit) {
                            submitted = true
                            onSubmit(url, checksum)
                        }
                    },
                ),
                trailingIcon = {
                    IconButton(enabled = !submitting, onClick = {
                        clipboard.getText()?.text?.let { url = it }
                    }) {
                        Icon(
                            Icons.Rounded.ContentPaste,
                            contentDescription = "Paste from clipboard",
                            tint = colors.onSurfaceVariant,
                        )
                    }
                },
            )

            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = checksum,
                onValueChange = { checksum = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("SHA-256 (optional)") },
                supportingText = {
                    Text(if (validChecksum) "Paste the checksum from a trusted source."
                        else "Enter 64 hexadecimal characters (0–9, A–F).")
                },
                isError = !validChecksum,
                enabled = !submitting,
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = InstrumentMono),
            )

            val host = remember(url) {
                val trimmed = url.trim()
                if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                    runCatching { java.net.URL(trimmed).host }.getOrNull()?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
            if (host != null) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surfaceVariant.copy(alpha = 0.55f), MaterialTheme.shapes.small)
                        .border(1.dp, colors.outlineVariant, MaterialTheme.shapes.small)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = if (url.trim().startsWith("https://")) colors.onSurface else colors.error,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    MonoText(
                        text = host,
                        size = 12.sp,
                        letterSpacing = 0.3.sp,
                        color = colors.onSurface,
                        maxLines = 1,
                    )
                    Spacer(Modifier.weight(1f))
                    MonoText(
                        text = if (url.trim().startsWith("https://")) "ENCRYPTED" else "NOT ENCRYPTED",
                        size = 10.5.sp,
                        letterSpacing = 1.sp,
                        color = if (url.trim().startsWith("https://")) colors.onSurfaceVariant else colors.error,
                    )
                }
            }

            cleartextWarning(url)?.let { warning ->
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.error.copy(alpha = 0.06f), MaterialTheme.shapes.small)
                        .border(1.dp, colors.error.copy(alpha = 0.4f), MaterialTheme.shapes.small)
                        .padding(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    MonoText(
                        text = "HTTP",
                        modifier = Modifier.width(42.dp).padding(top = 1.dp),
                        size = 11.sp,
                        weight = androidx.compose.ui.text.font.FontWeight.Medium,
                        letterSpacing = 1.sp,
                        color = colors.error,
                    )
                    Text(
                        text = warning,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                }
            }

            if (error != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
            }

            Spacer(Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                InstrumentButton(
                    label = if (submitting) "Checking the file" else "Start download",
                    onClick = {
                        submitted = true
                        onSubmit(url, checksum)
                    },
                    modifier = Modifier.weight(1f),
                    enabled = canSubmit,
                    loading = submitting,
                )
                OutlineButton(label = "Cancel", onClick = onDismiss)
            }

            Spacer(Modifier.height(12.dp))
            Text(
                "Files under 1 MB, or servers that do not allow byte ranges, download " +
                    "normally over one link.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}
