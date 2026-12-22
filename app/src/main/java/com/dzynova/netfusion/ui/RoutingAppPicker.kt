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

private data class AppEntry(val name: String, val id: String)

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
    val apps by produceState<List<AppEntry>?>(null, context) {
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
                .distinctBy { it.activityInfo.packageName }
                .filter { it.activityInfo.packageName != context.packageName }
                .map { AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
                .sortedBy { it.name.lowercase() }
        }
    }
    var query by remember { mutableStateOf("") }
    var only by remember { mutableStateOf(saved.includeOnly) }
    var selected by remember { mutableStateOf(saved.packages) }
    val available = apps.orEmpty()
    val valid = !only || available.any { it.id in selected }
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${selected.size} selected", Modifier.weight(1f))
                    TextButton(onClick = { selected = emptySet() }) { Text("Clear all") }
                }
                val results = remember(apps, query, saved) {
                    val missing = saved.packages - available.map { it.id }.toSet()
                    (missing.map { AppEntry("Unavailable", it) } + available).filter {
                        it.name.contains(query.trim(), true) || it.id.contains(query.trim(), true)
                    }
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
