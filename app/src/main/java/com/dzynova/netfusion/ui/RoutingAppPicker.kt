package com.dzynova.netfusion.ui

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dzynova.netfusion.download.RoutingApps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun RoutingApps.summary(): String = when {
    includeOnly -> "Only selected apps (${packages.size})"
    packages.isEmpty() -> "All other apps"
    else -> "All except selected apps (${packages.size})"
}

internal data class AppEntry(val name: String, val id: String)

internal class RoutingCatalog(self: String, launcher: List<AppEntry>, extra: List<AppEntry>, saved: Set<String>) {
    private val launcherIds = launcher.mapTo(mutableSetOf()) { it.id }
    private val available = (launcher + extra).filter { it.id != self }.distinctBy { it.id }
        .sortedBy { it.name.lowercase() }
    private val availableIds = available.mapTo(mutableSetOf()) { it.id }
    private val missing = (saved - self - availableIds).map { AppEntry("Unavailable", it) }

    fun hasAvailableSelection(selected: Set<String>) = selected.any { it in availableIds }

    fun results(showExtra: Boolean, selected: Set<String>, query: String): List<AppEntry> {
        val term = query.trim()
        val visible = available.filter { showExtra || it.id in launcherIds || it.id in selected }
        return (missing + visible).filter { it.name.contains(term, true) || it.id.contains(term, true) }
    }
}

@Composable
internal fun RoutingAppPicker(saved: RoutingApps, running: Boolean, onSave: (RoutingApps) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text(saved.summary(), style = MaterialTheme.typography.titleSmall)
    if (running) {
        Text("Saved changes apply next time you start routing.", style = MaterialTheme.typography.bodySmall)
    }
    MiniButton(label = "Choose apps", onClick = { open = true })
    if (!open) return

    val context = LocalContext.current
    var showExtra by remember { mutableStateOf(false) }
    var loadExtra by remember { mutableStateOf(false) }
    val apps by produceState<RoutingCatalog?>(null, context, loadExtra, saved.packages) {
        value = null
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            val launcher = pm.queryIntentActivities(intent, 0)
                .distinctBy { it.activityInfo.packageName }
                .filter { it.activityInfo.packageName != context.packageName }
                .map { AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            val launcherIds = launcher.mapTo(mutableSetOf()) { it.id }
            // Resolve saved apps even before the user expands the list.
            @Suppress("DEPRECATION")
            val extra = if (loadExtra || saved.packages.any { it !in launcherIds }) {
                // Android 11+ visibility filtering is intentional; never request QUERY_ALL_PACKAGES.
                @android.annotation.SuppressLint("QueryPermissionsNeeded")
                val visible = pm.getInstalledApplications(0)
                visible.asSequence()
                    .filter { it.enabled && it.packageName != context.packageName && it.packageName !in launcherIds }
                    .filter { loadExtra || it.packageName in saved.packages }
                    .map { AppEntry(it.loadLabel(pm).toString(), it.packageName) }.toList()
            } else emptyList()
            RoutingCatalog(context.packageName, launcher, extra, saved.packages)
        }
    }
    var query by remember { mutableStateOf("") }
    var only by remember { mutableStateOf(saved.includeOnly) }
    var selected by remember { mutableStateOf(saved.packages) }
    val valid = !only || apps?.hasAvailableSelection(selected) == true
    Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Routing apps", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = { open = false }) { Text("Cancel") }
                    Button(enabled = valid && apps != null, onClick = {
                        onSave(RoutingApps(only, selected))
                        open = false
                    }) { Text("Save") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(only, { only = true }, { Text("Include only") })
                    FilterChip(!only, { only = false }, { Text("Exclude") })
                }
                Text(
                    when {
                        only -> "Only checked apps use Fusion Routing. Select at least one."
                        else -> "Checked apps bypass Fusion Routing. Leave all unchecked to route all other apps."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    label = { Text("Search by app or package") }, modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.fillMaxWidth().toggleable(showExtra, role = Role.Checkbox) {
                        showExtra = it
                        if (it) loadExtra = true
                    }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(showExtra, onCheckedChange = null)
                    Text("Show apps without launcher icons", Modifier.padding(start = 8.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${selected.size} selected", Modifier.weight(1f))
                    TextButton(onClick = { selected = emptySet() }) { Text("Clear all") }
                }
                val results = remember(apps, query, showExtra, selected) {
                    apps?.results(showExtra, selected, query).orEmpty()
                }
                when {
                    apps == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    results.isEmpty() -> Text("No matching apps")
                    else -> LazyColumn(Modifier.weight(1f)) {
                        items(results, key = { it.id }) { app ->
                            val checked = app.id in selected
                            Row(
                                Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                                    selected = if (it) selected + app.id else selected - app.id
                                }.padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(app.name, maxLines = 2)
                                    Text(app.id, style = MaterialTheme.typography.bodySmall)
                                }
                                Checkbox(checked, onCheckedChange = null)
                            }
                        }
                    }
                }
            }
        }
    }
}
