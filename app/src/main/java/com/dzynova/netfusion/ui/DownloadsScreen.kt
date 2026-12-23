package com.dzynova.netfusion.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Cable
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SignalCellular4Bar
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dzynova.netfusion.model.ActiveTransfer
import com.dzynova.netfusion.model.DownloadStatus
import com.dzynova.netfusion.model.DownloadTask
import com.dzynova.netfusion.model.EngineState
import com.dzynova.netfusion.model.FileCategory
import com.dzynova.netfusion.model.LinkSnapshot
import com.dzynova.netfusion.model.PauseReason
import com.dzynova.netfusion.model.DownloadLifecycle
import com.dzynova.netfusion.model.TaskSection
import com.dzynova.netfusion.model.Transport
import kotlin.math.max

private enum class TaskFilter(val label: String) {
    ALL("All"), ACTIVE("Active"), QUEUE("Queue"), DONE("Done");

    fun matches(task: DownloadTask): Boolean = when (this) {
        ALL -> true
        ACTIVE -> task.section == TaskSection.ACTIVE
        QUEUE -> task.section == TaskSection.QUEUE
        DONE -> task.section == TaskSection.FINISHED
    }
}

@Composable
fun DownloadsScreen(
    tasks: List<DownloadTask>,
    engine: EngineState,
    links: List<LinkSnapshot>,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onRecover: () -> Boolean,
    onCancel: (String) -> Unit,
    onOpen: (DownloadTask) -> Unit,
    onAddLink: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var filter by rememberSaveable { mutableStateOf(TaskFilter.ALL) }
    var pendingDelete by remember { mutableStateOf<DownloadTask?>(null) }

    // Rolling throughput history for the hero waveform (engine emits ~2x/s while running).
    val history = remember { mutableStateListOf<Long>() }
    LaunchedEffect(engine.bytesPerSecond, engine.activeTaskId) {
        history.add(engine.bytesPerSecond)
        while (history.size > 56) history.removeAt(0)
    }

    val animatedRate by animateFloatAsState(
        targetValue = engine.bytesPerSecond.toFloat(),
        animationSpec = tween(durationMillis = 550),
        label = "aggregate-rate",
    )

    val visible = tasks.filter { filter.matches(it) }
    val recoverable = if (android.os.Build.VERSION.SDK_INT >= 35) tasks.count(DownloadLifecycle::canRecover) else 0
    val active = visible.filter { it.section == TaskSection.ACTIVE }
    val waiting = visible.filter { it.section == TaskSection.QUEUE }
    val finished = visible.filter { it.section == TaskSection.FINISHED }
    val orderedCategories = listOf(
        FileCategory.VIDEO, FileCategory.AUDIO, FileCategory.IMAGE, FileCategory.ARCHIVE,
        FileCategory.DOCUMENT, FileCategory.APP, FileCategory.OTHER,
    )

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, top = 12.dp, end = 18.dp, bottom = 128.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Column {
                BrandBar(if (engine.running) "XFER / LIVE" else "XFER / IDLE")
                Spacer(Modifier.height(14.dp))
                Hairline()
                Spacer(Modifier.height(12.dp))
                Panel {
                    SpeedHero(
                        rate = animatedRate.toLong(),
                        running = engine.running,
                        activeCount = links.count { it.available && it.enabled },
                        runningCount = links.count { it.bytesPerSecond > 0L },
                        activeFileName = engine.activeFileName,
                        activeTransferCount = engine.activeTransfers.size,
                        history = history,
                    )
                }
            }
        }

        item {
            Panel {
                ChannelPanel(links)
            }
        }

        if (recoverable > 0) {
            item(key = "interrupted") {
                var blocked by remember { mutableStateOf(false) }
                Panel {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (recoverable == 1) "1 interrupted download" else "$recoverable interrupted downloads",
                            style = MaterialTheme.typography.titleMedium)
                        Text(if (blocked) "No usable connection. Check Links and your mobile data budget, then try again."
                            else "Resume across all filters. Downloads you paused will stay paused.",
                            style = MaterialTheme.typography.bodyMedium)
                        androidx.compose.material3.Button(onClick = { blocked = !onRecover() }) {
                            Text("Resume interrupted downloads")
                        }
                    }
                }
            }
        }

        if (tasks.isEmpty()) {
            item { EmptyState(onAddLink) }
        } else {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TaskFilter.entries.forEach { option ->
                        val count = tasks.count { option.matches(it) }
                        FilterChip(
                            selected = filter == option,
                            onClick = { filter = option },
                            label = {
                                Text(
                                    text = "${option.label} · $count",
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            },
                            shape = MaterialTheme.shapes.small,
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = colors.onSurface,
                                selectedLabelColor = colors.surface,
                                containerColor = colors.surface,
                                labelColor = colors.onSurfaceVariant,
                            ),
                        )
                    }
                }
            }

            if (visible.isEmpty()) {
                item { FilteredEmpty(filter.label) }
            }

            var sectionNo = 0
            if (active.isNotEmpty()) {
                sectionNo++
                item {
                    SectionHeader(
                        title = "Active transfers",
                        index = "%02d".format(sectionNo),
                        trailing = "%02d".format(active.size),
                    )
                }
                items(active, key = { it.id }) { task ->
                    TransferRow(
                        task = task,
                        engine = engine,
                        modifier = Modifier.animateItem(),
                        onPause = onPause,
                        onResume = onResume,
                        onCancel = onCancel,
                        onOpen = onOpen,
                        onDeleteRequest = { pendingDelete = it },
                    )
                }
            }

            if (waiting.isNotEmpty()) {
                sectionNo++
                item {
                    SectionHeader(
                        title = "Queue",
                        index = "%02d".format(sectionNo),
                        trailing = "%02d".format(waiting.size),
                    )
                }
                items(waiting, key = { it.id }) { task ->
                    TransferRow(
                        task = task,
                        engine = engine,
                        modifier = Modifier.animateItem(),
                        onPause = onPause,
                        onResume = onResume,
                        onCancel = onCancel,
                        onOpen = onOpen,
                        onDeleteRequest = { pendingDelete = it },
                    )
                }
            }

            orderedCategories.forEach { category ->
                val group = finished.filter {
                    FileCategory.categorize(it.fileName, it.contentType) == category
                }
                if (group.isNotEmpty()) {
                    sectionNo++
                    item {
                        SectionHeader(
                            title = category.label,
                            index = "%02d".format(sectionNo),
                            trailing = "%02d".format(group.size),
                        )
                    }
                    items(group, key = { it.id }) { task ->
                        TransferRow(
                            task = task,
                            engine = engine,
                            modifier = Modifier.animateItem(),
                            onPause = onPause,
                            onResume = onResume,
                            onCancel = onCancel,
                            onOpen = onOpen,
                            onDeleteRequest = { pendingDelete = it },
                        )
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(14.dp))
            Hairline()
            Spacer(Modifier.height(12.dp))
            MonoText(
                text = "DIRECT FROM THE HOST · NO RELAY · SPLIT BY RANGE",
                modifier = Modifier.fillMaxWidth(),
                size = 11.sp,
                letterSpacing = 0.4.sp,
                maxLines = 3,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }

    pendingDelete?.let { task ->
        InstrumentInfoDialog(
            eyebrow = "DOWNLOAD / DELETE",
            title = "Delete this download?",
            body = "${task.fileName}\n\nThe saved file will be removed. This cannot be undone.",
            confirm = "Delete",
            dismiss = "Keep",
            onConfirm = {
                onCancel(task.id)
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

@Composable
private fun SpeedHero(
    rate: Long,
    running: Boolean,
    activeCount: Int,
    runningCount: Int,
    activeFileName: String?,
    activeTransferCount: Int,
    history: List<Long>,
) {
    val colors = MaterialTheme.colorScheme
    val links = LocalLinkColors.current
    val badgeColor = when {
        !running -> colors.onSurfaceVariant
        runningCount > 1 -> links.wifi
        else -> colors.onSurface
    }
    val waveColor = if (runningCount > 1) links.wifi else colors.onSurface

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Aggregate throughput",
                modifier = Modifier.weight(1f).padding(end = 12.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
            Badge(
                label = when {
                    !running -> "IDLE"
                    runningCount == 1 -> "1 LINK"
                    else -> "$runningCount LINKS"
                },
                color = badgeColor,
            )
        }

        Spacer(Modifier.height(10.dp))

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 300.dp || LocalDensity.current.fontScale > 1.15f
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = formatMbPerSecond(rate),
                    modifier = Modifier.weight(1f, fill = false),
                    style = if (compact) MaterialTheme.typography.displaySmall else MaterialTheme.typography.displayMedium,
                    maxLines = 1,
                    color = colors.onSurface,
                )
                Spacer(Modifier.width(9.dp))
                MonoText(
                    text = "MB/S",
                    modifier = Modifier.padding(bottom = 7.dp),
                    size = 12.sp,
                    letterSpacing = 1.5.sp,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        ThroughputWaveform(history = history, color = waveColor, running = running)
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            MonoText(
                text = if (running) "LAST ~30 SECONDS" else "NO SIGNAL",
                size = 10.sp,
                letterSpacing = 1.sp,
                color = colors.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(10.dp))
        Hairline()
        Spacer(Modifier.height(12.dp))

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(
                    color = if (running) colors.onSurface else colors.onSurfaceVariant,
                    pulse = running,
                )
                Spacer(Modifier.width(6.dp))
                MonoText(
                    text = if (running) "TRANSFER ACTIVE" else "NO TRANSFER RUNNING",
                    size = 11.sp,
                    letterSpacing = 0.6.sp,
                    color = if (running) colors.onSurface else colors.onSurfaceVariant,
                )
            }
            if (running && activeTransferCount > 1) {
                MonoText(
                    text = "NOW · $activeTransferCount ACTIVE TRANSFERS",
                    size = 11.sp,
                    letterSpacing = 0.4.sp,
                    maxLines = 1,
                    color = colors.onSurfaceVariant,
                )
            } else if (running && !activeFileName.isNullOrBlank()) {
                MonoText(
                    text = "NOW · $activeFileName",
                    size = 11.sp,
                    letterSpacing = 0.4.sp,
                    maxLines = 1,
                    color = colors.onSurfaceVariant,
                )
            } else {
                MonoText(
                    text = "$activeCount CHANNEL${if (activeCount == 1) "" else "S"} READY",
                    size = 11.sp,
                    letterSpacing = 0.6.sp,
                )
            }
        }
    }
}

/** Live throughput trace: real measured samples, flat at zero when idle. */
@Composable
private fun ThroughputWaveform(history: List<Long>, color: Color, running: Boolean) {
    val colors = MaterialTheme.colorScheme
    val samples = history.ifEmpty { listOf(0L) }
    val peak = max(1024L * 1024L, samples.maxOrNull() ?: 0L)
    Canvas(Modifier.fillMaxWidth().height(46.dp)) {
        val w = size.width
        val h = size.height
        // Baseline + faint mid gridline, measured against the surface.
        drawLine(colors.outlineVariant, Offset(0f, h - 1f), Offset(w, h - 1f), strokeWidth = 1.dp.toPx())
        drawLine(
            colors.outlineVariant.copy(alpha = 0.45f),
            Offset(0f, h / 2f), Offset(w, h / 2f), strokeWidth = 1.dp.toPx(),
        )
        if (samples.size < 2) return@Canvas
        val stepX = w / (samples.size - 1).coerceAtLeast(1)
        fun pointAt(index: Int): Offset {
            val fraction = (samples[index].toFloat() / peak.toFloat()).coerceIn(0f, 1f)
            return Offset(index * stepX, h - 2.dp.toPx() - fraction * (h - 8.dp.toPx()))
        }
        val line = Path().apply {
            val first = pointAt(0)
            moveTo(first.x, first.y)
            for (i in 1 until samples.size) {
                val p = pointAt(i)
                val prev = pointAt(i - 1)
                quadraticTo(prev.x, prev.y, (prev.x + p.x) / 2f, (prev.y + p.y) / 2f)
            }
            lineTo(pointAt(samples.size - 1).x, pointAt(samples.size - 1).y)
        }
        val area = Path().apply {
            addPath(line)
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }
        drawPath(area, color.copy(alpha = if (running) 0.14f else 0.05f))
        drawPath(
            line,
            color = color.copy(alpha = if (running) 1f else 0.55f),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
        )
        if (running) {
            val last = pointAt(samples.size - 1)
            drawCircle(color, radius = 3.5.dp.toPx(), center = last)
        }
    }
}

@Composable
private fun ChannelPanel(links: List<LinkSnapshot>) {
    val colors = MaterialTheme.colorScheme
    val cell = links.firstOrNull { it.transport == Transport.CELLULAR }
    val cellBudget = cell?.dailyBudgetBytes
    val totalRate = links.sumOf { it.bytesPerSecond }
    val totalToday = links.sumOf { it.bytesToday }

    Column(Modifier.fillMaxWidth()) {
        links.forEach { link ->
            ChannelRow(link, totalRate)
            Spacer(Modifier.height(8.dp))
        }

        Spacer(Modifier.height(2.dp))
        Hairline()
        Spacer(Modifier.height(10.dp))

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MonoText(
                    text = "TODAY ${formatBytes(totalToday)}",
                    size = 11.sp,
                    letterSpacing = 0.3.sp,
                )
                MonoText(
                    text = "${formatMbPerSecond(totalRate)} MB/S",
                    size = 11.sp,
                    letterSpacing = 0.3.sp,
                )
            }
            MonoText(
                text = when {
                    cell == null -> "CELL —"
                    cellBudget == null -> "CELL BUDGET UNLIMITED"
                    else -> "CELL BUDGET ${formatBytes(cellBudget)}"
                },
                size = 11.sp,
                letterSpacing = 0.3.sp,
                maxLines = 2,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ChannelRow(link: LinkSnapshot, totalRate: Long) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalLinkColors.current
    val lit = link.available && link.enabled
    val channelColor = if (lit) linkColor(link.transport, palette) else palette.idle
    val share = if (totalRate <= 0L) 0f else link.bytesPerSecond.toFloat() / totalRate
    val value = when {
        link.bytesPerSecond > 0L -> formatMbPerSecond(link.bytesPerSecond)
        !link.available -> "N/A"
        !link.enabled -> "OFF"
        else -> "READY"
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.width(92.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(28.dp)
                    .background(channelColor.copy(alpha = 0.13f), RoundedCornerShape(8.dp))
                    .border(1.dp, channelColor.copy(alpha = 0.3f), RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = transportIcon(link.transport),
                    contentDescription = null,
                    tint = channelColor,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            MonoText(
                text = channelLabel(link.transport),
                size = 11.sp,
                letterSpacing = 0.4.sp,
                color = if (lit) colors.onSurface else colors.onSurfaceVariant,
            )
        }
        TickedMeter(
            fraction = share,
            color = channelColor,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.width(58.dp), horizontalAlignment = Alignment.End) {
            MonoText(
                text = value,
                size = 11.sp,
                weight = FontWeight.Medium,
                letterSpacing = 0.6.sp,
                color = if (link.bytesPerSecond > 0L) colors.onSurface else colors.onSurfaceVariant,
            )
            if (totalRate > 0L && link.bytesPerSecond > 0L) {
                MonoText(
                    text = "${(share * 100).toInt()}%",
                    size = 10.sp,
                    letterSpacing = 0.4.sp,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TransferRow(
    task: DownloadTask,
    engine: EngineState,
    modifier: Modifier = Modifier,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onCancel: (String) -> Unit,
    onOpen: (DownloadTask) -> Unit,
    onDeleteRequest: (DownloadTask) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalLinkColors.current
    val category = FileCategory.categorize(task.fileName, task.contentType)
    val transferred = task.wifiBytes + task.cellularBytes
    val liveTransfer = engine.transferFor(task.id)
    val isLive = liveTransfer != null

    Panel(modifier = modifier) {
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.Top) {
                FileTile(category = category, palette = palette)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = task.fileName,
                        fontFamily = InstrumentSans,
                        fontSize = 16.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(7.dp))
                    Badge(label = statusLabel(task.status), color = statusColor(task.status, colors, palette))
                }
                Spacer(Modifier.width(10.dp))
                MonoText(
                    text = formatPercent(task.progress),
                    modifier = Modifier.padding(top = 2.dp),
                    size = 15.sp,
                    weight = FontWeight.Medium,
                    letterSpacing = 0.2.sp,
                    color = colors.onSurface,
                )
            }

            Spacer(Modifier.height(10.dp))

            MonoText(
                text = taskStatusLine(task, liveTransfer),
                size = 11.5.sp,
                letterSpacing = 0.2.sp,
                color = if (task.status == DownloadStatus.FAILED) colors.error else colors.onSurfaceVariant,
                maxLines = if (task.status == DownloadStatus.FAILED) 6 else 2,
            )

            if (transferred > 0L) {
                Spacer(Modifier.height(7.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (task.wifiBytes > 0L) {
                        ShareLegend(
                            color = palette.wifi,
                            label = "Wi-Fi ${(task.wifiBytes * 100 / transferred)}% · ${formatBytes(task.wifiBytes)}",
                        )
                    }
                    if (task.cellularBytes > 0L) {
                        ShareLegend(
                            color = palette.cellular,
                            label = "Cell ${(task.cellularBytes * 100 / transferred)}% · ${formatBytes(task.cellularBytes)}",
                        )
                    }
                }
            }

            SplitProgress(
                task = task,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
            )

            if (task.status == DownloadStatus.PAUSED && PauseReason.isSystem(task.error)) {
                val note = if (task.error == PauseReason.FOREGROUND_BUDGET) {
                    "Android stops background transfers after six hours a day. Resume to continue from the last chunk."
                } else {
                    "Android blocked the background service. Resume to continue from the last chunk."
                }
                Spacer(Modifier.height(10.dp))
                MonoText(
                    text = note,
                    size = 11.sp,
                    letterSpacing = 0.3.sp,
                    color = colors.onSurfaceVariant,
                    maxLines = 3,
                )
            }

            Spacer(Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (task.status) {
                    DownloadStatus.DOWNLOADING,
                    DownloadStatus.PROBING,
                    DownloadStatus.QUEUED,
                    -> MiniButton(
                        label = "Pause",
                        onClick = { onPause(task.id) },
                        icon = Icons.Rounded.Pause,
                        filled = true,
                    )

                    DownloadStatus.PAUSED -> MiniButton(
                        label = "Resume",
                        onClick = { onResume(task.id) },
                        icon = Icons.Rounded.PlayArrow,
                        filled = true,
                    )

                    DownloadStatus.FAILED -> MiniButton(
                        label = "Retry",
                        onClick = { onResume(task.id) },
                        icon = Icons.Rounded.Refresh,
                        filled = true,
                    )

                    DownloadStatus.COMPLETED -> MiniButton(
                        label = "Open",
                        onClick = { onOpen(task) },
                        icon = Icons.AutoMirrored.Rounded.OpenInNew,
                        filled = true,
                    )

                    DownloadStatus.CANCELED -> Unit
                }

                Spacer(Modifier.weight(1f))

                if (task.status == DownloadStatus.COMPLETED) {
                    GlyphButton(
                        icon = Icons.Rounded.Delete,
                        contentDescription = "Delete download",
                        onClick = { onDeleteRequest(task) },
                    )
                } else if (task.status != DownloadStatus.CANCELED) {
                    GlyphButton(
                        icon = Icons.Rounded.Close,
                        contentDescription = "Cancel download",
                        onClick = { onCancel(task.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ShareLegend(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
        Spacer(Modifier.width(6.dp))
        MonoText(text = label, size = 11.sp, letterSpacing = 0.3.sp)
    }
}

@Composable
private fun FileTile(category: FileCategory, palette: InstrumentLinkColors) {
    val colors = MaterialTheme.colorScheme
    val tint = when (category) {
        FileCategory.VIDEO -> palette.wifi
        FileCategory.AUDIO -> palette.cellular
        FileCategory.IMAGE -> palette.ethernet
        FileCategory.APP -> palette.cellular
        else -> colors.onSurface
    }
    val icon: ImageVector = when (category) {
        FileCategory.VIDEO -> Icons.Rounded.Movie
        FileCategory.AUDIO -> Icons.Rounded.MusicNote
        FileCategory.IMAGE -> Icons.Rounded.Image
        FileCategory.ARCHIVE -> Icons.Rounded.Archive
        FileCategory.DOCUMENT -> Icons.Rounded.Description
        FileCategory.APP -> Icons.Rounded.Android
        FileCategory.OTHER -> Icons.AutoMirrored.Rounded.InsertDriveFile
    }
    Box(
        Modifier
            .size(44.dp)
            .background(tint.copy(alpha = 0.13f), RoundedCornerShape(12.dp))
            .border(1.dp, tint.copy(alpha = 0.32f), RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
    }
}

/** Fill split by the real bytes each radio carried for this task. */
@Composable
private fun SplitProgress(task: DownloadTask, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalLinkColors.current
    val transferred = task.wifiBytes + task.cellularBytes
    val progress = task.progress.coerceIn(0f, 1f)
    val animated by animateFloatAsState(
        targetValue = progress,
        animationSpec = spring(dampingRatio = 0.9f, stiffness = 320f),
        label = "split-progress",
    )
    val description = buildString {
        append("${formatPercent(progress)} downloaded")
        if (transferred > 0L) {
            append(", ${task.wifiBytes * 100 / transferred}% over Wi-Fi")
            append(", ${task.cellularBytes * 100 / transferred}% over mobile data")
        }
    }

    Box(
        modifier.height(8.dp)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                contentDescription = description
            }
            .clip(RoundedCornerShape(4.dp))
            .background(colors.outlineVariant),
    ) {
        Row(Modifier.fillMaxHeight().fillMaxWidth(animated.coerceIn(0f, 1f))) {
            if (transferred > 0L) {
                if (task.wifiBytes > 0L) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .weight(task.wifiBytes.toFloat())
                            .background(palette.wifi),
                    )
                }
                if (task.wifiBytes > 0L && task.cellularBytes > 0L) {
                    Box(Modifier.fillMaxHeight().width(2.dp).background(colors.outlineVariant))
                }
                if (task.cellularBytes > 0L) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .weight(task.cellularBytes.toFloat())
                            .background(palette.cellular),
                    )
                }
            } else {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth()
                        .background(colors.onSurface),
                )
            }
        }
    }
}

@Composable
private fun EmptyState(onAddLink: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.large)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FusionMark(size = 36.dp)
        Spacer(Modifier.height(16.dp))
        MonoText(
            text = "NO TRANSFERS",
            size = 12.sp,
            weight = FontWeight.SemiBold,
            letterSpacing = 2.2.sp,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Paste a direct file link. NetFusion splits it into ranges and fetches " +
                "them over Wi-Fi and mobile data at the same time.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        InstrumentButton(label = "Add a link", onClick = onAddLink)
        Spacer(Modifier.height(10.dp))
        MonoText(
            text = "OR SHARE A LINK TO NETFUSION FROM ANY APP",
            size = 10.5.sp,
            letterSpacing = 0.8.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

@Composable
private fun FilteredEmpty(filterLabel: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.large)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            .padding(vertical = 22.dp, horizontal = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        MonoText(
            text = "NOTHING IN $filterLabel",
            size = 11.sp,
            weight = FontWeight.SemiBold,
            letterSpacing = 1.6.sp,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun statusLabel(status: DownloadStatus): String = when (status) {
    DownloadStatus.QUEUED -> "Queued"
    DownloadStatus.PROBING -> "Probing"
    DownloadStatus.DOWNLOADING -> "Downloading"
    DownloadStatus.PAUSED -> "Paused"
    DownloadStatus.COMPLETED -> "Done"
    DownloadStatus.FAILED -> "Failed"
    DownloadStatus.CANCELED -> "Canceled"
}

private fun statusColor(
    status: DownloadStatus,
    colors: androidx.compose.material3.ColorScheme,
    palette: InstrumentLinkColors,
): Color = when (status) {
    DownloadStatus.DOWNLOADING, DownloadStatus.PROBING -> palette.wifi
    DownloadStatus.COMPLETED -> colors.secondary
    DownloadStatus.FAILED -> colors.error
    DownloadStatus.PAUSED -> palette.ethernet
    else -> colors.onSurfaceVariant
}

private fun taskStatusLine(
    task: DownloadTask,
    live: ActiveTransfer?,
): String = when (task.status) {
    DownloadStatus.DOWNLOADING -> buildString {
        val isLive = live != null
        val rate = live?.bytesPerSecond ?: 0L
        append(formatBytes(task.downloadedBytes))
        if (task.totalBytes > 0L) {
            append(" / ${formatBytes(task.totalBytes)}")
            if (isLive) {
                append(" · ${formatEta(task.totalBytes - task.downloadedBytes, rate)} LEFT")
                append(" · ${formatSpeed(rate)}")
            }
        } else if (isLive) {
            append(" · SIZE UNKNOWN · ${formatSpeed(rate)}")
        } else {
            append(" · SIZE UNKNOWN")
        }
    }

    DownloadStatus.PROBING -> "PROBING RANGE SUPPORT"
    DownloadStatus.QUEUED -> "WAITING FOR A FREE SLOT"
    DownloadStatus.PAUSED -> buildString {
        append(formatBytes(task.downloadedBytes))
        if (task.totalBytes > 0L) append(" / ${formatBytes(task.totalBytes)}")
        append(" · PAUSED")
    }
    DownloadStatus.COMPLETED -> {
        val label = if (task.expectedSha256 != null) "SHA-256 VERIFIED" else "SAVED"
        "$label · ${formatBytes(max(task.totalBytes, task.downloadedBytes))}"
    }
    DownloadStatus.FAILED -> task.error?.uppercase() ?: "FAILED"
    DownloadStatus.CANCELED -> "CANCELED · ${formatBytes(task.downloadedBytes)} RECEIVED"
}

private fun channelLabel(transport: Transport): String = when (transport) {
    Transport.WIFI -> "WIFI"
    Transport.CELLULAR -> "CELL"
    Transport.ETHERNET -> "ETH"
    Transport.OTHER -> "LINK"
}

private fun transportIcon(transport: Transport): ImageVector = when (transport) {
    Transport.WIFI -> Icons.Rounded.Wifi
    Transport.CELLULAR -> Icons.Rounded.SignalCellular4Bar
    Transport.ETHERNET -> Icons.Rounded.Cable
    Transport.OTHER -> Icons.Rounded.Link
}

private fun linkColor(transport: Transport, palette: InstrumentLinkColors): Color = when (transport) {
    Transport.WIFI -> palette.wifi
    Transport.CELLULAR -> palette.cellular
    Transport.ETHERNET -> palette.ethernet
    Transport.OTHER -> palette.idle
}
