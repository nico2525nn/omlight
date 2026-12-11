package com.omlight.ui.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.omlight.opc.CamEntry
import com.omlight.transfer.TransferState
import com.omlight.ui.common.dayLabel
import com.omlight.ui.common.rememberJpeg

/**
 * The camera roll: justified rows per day, nothing else on screen.
 * Tap opens the viewer, long-press (or a day's check) starts selection,
 * pinch changes the row height. One floating action saves what's new.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PhotosScreen(
    vm: GalleryViewModel,
    transfer: TransferState,
    selection: Selection,
    hideFab: Boolean,
) {
    BackHandler(enabled = selection.active) { selection.clear() }
    Box(Modifier.fillMaxSize()) {
        PullToRefreshBox(vm.refreshing, onRefresh = vm::refresh, Modifier.fillMaxSize()) {
            when {
                !vm.loaded -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
                vm.entries.isEmpty() -> EmptyState(vm)
                else -> Grid(vm, transfer, selection)
            }
        }
        // Primary action: save what isn't saved yet (or the selection).
        val targets = if (selection.active) selection.paths.toList() else vm.unsaved().map { it.path }
        val show = !hideFab && targets.isNotEmpty() && vm.loaded
        AnimatedVisibility(
            visible = show,
            enter = scaleIn() + fadeIn(),
            exit = scaleOut() + fadeOut(),
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
        ) {
            ExtendedFloatingActionButton(
                onClick = {
                    vm.download(targets)
                    selection.clear()
                },
                icon = { Icon(Icons.Outlined.Download, null) },
                text = { Text(if (selection.active) "${targets.size}件を保存" else "新しい${targets.size}件を保存") },
            )
        }
    }
}

/** Selection set shared with the top bar. */
class Selection {
    var paths by mutableStateOf<Set<String>>(emptySet())
        private set
    val active: Boolean get() = paths.isNotEmpty()
    fun toggle(p: String) {
        paths = if (p in paths) paths - p else paths + p
    }
    fun set(all: Collection<String>) {
        paths = all.toSet()
    }
    fun toggleDay(day: List<String>) {
        paths = if (day.all { it in paths }) paths - day.toSet() else paths + day
    }
    fun clear() {
        paths = emptySet()
    }
}

@Composable
private fun EmptyState(vm: GalleryViewModel) {
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        item {
            Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("写真がありません", style = MaterialTheme.typography.titleMedium)
                if (vm.oneTime) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "ワンタイム接続ではシェア予約した写真だけが表示されます",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun Grid(vm: GalleryViewModel, transfer: TransferState, selection: Selection) {
    val haptics = LocalHapticFeedback.current
    BoxWithConstraints(
        Modifier.fillMaxSize().pointerInput(Unit) {
            // Pinch steps the row height one level per 25% of spread.
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                var acc = 1f
                do {
                    val e = awaitPointerEvent()
                    if (e.changes.count { it.pressed } >= 2) {
                        acc *= e.calculateZoom()
                        val step = when {
                            acc > 1.25f -> 1
                            acc < 0.8f -> -1
                            else -> 0
                        }
                        if (step != 0) {
                            acc = 1f
                            vm.stepZoom(step)
                            e.changes.forEach { it.consume() }
                        }
                    }
                } while (e.changes.any { it.pressed })
            }
        },
    ) {
        val density = LocalDensity.current
        val gap = 3.dp
        val gapPx = with(density) { gap.toPx() }
        val widthPx = with(density) { (maxWidth - 8.dp).toPx() }
        val targetPx = with(density) { GalleryViewModel.ROW_HEIGHTS_DP[vm.zoom].dp.toPx() }
        val thumbCount = vm.thumbs.size
        val rows = remember(vm.sections, widthPx, targetPx, thumbCount) {
            vm.sections.map { s ->
                s to Justify.pack(s.items.map { Justify.Cell(it.path, vm.aspect(it.path)) }, widthPx, targetPx, gapPx)
            }
        }
        val byPath = remember(vm.entries) { vm.entries.associateBy { it.path } }
        val listState = rememberLazyListState()
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(gap),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (vm.oneTime) {
                item(key = "onetime") { OneTimeBanner(vm) }
            }
            for ((section, packed) in rows) {
                item(key = "d${section.dayStart}") {
                    val paths = section.items.map { it.path }
                    DayHeader(
                        label = dayLabel(section.dayStart),
                        selecting = selection.active,
                        allSelected = paths.all { it in selection.paths },
                        onToggle = { selection.toggleDay(paths) },
                    )
                }
                packed.forEachIndexed { i, row ->
                    item(key = "r${section.dayStart}-$i") {
                        Row(
                            Modifier.fillMaxWidth().height(with(density) { row.height.toDp() }),
                            horizontalArrangement = Arrangement.spacedBy(gap),
                        ) {
                            for (cell in row.cells) {
                                val e = byPath[cell.key] ?: continue
                                key(e.path) {
                                LaunchedEffect(e.path) { vm.needThumb(e) }
                                Cell(
                                    entry = e,
                                    vm = vm,
                                    saved = e.path in vm.saved,
                                    queued = e.path in transfer.pendingPaths,
                                    progress = if (transfer.active?.path == e.path) transfer.activeProgress else null,
                                    selecting = selection.active,
                                    selected = e.path in selection.paths,
                                    onClick = {
                                        if (selection.active) selection.toggle(e.path) else vm.openViewer(e.path)
                                    },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        selection.toggle(e.path)
                                    },
                                    modifier = Modifier.weight(cell.aspect).fillMaxHeight(),
                                )
                                }
                            }
                            if (!row.justified) {
                                val used = row.cells.sumOf { it.aspect.toDouble() }.toFloat() * row.height +
                                    gapPx * (row.cells.size - 1)
                                val rest = widthPx - used
                                if (rest > 1f) Spacer(Modifier.width(with(density) { rest.toDp() }))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayHeader(label: String, selecting: Boolean, allSelected: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, top = 16.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        IconButton(onClick = onToggle) {
            SelectMark(selected = allSelected, visible = selecting, overImage = false)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Cell(
    entry: CamEntry,
    vm: GalleryViewModel,
    saved: Boolean,
    queued: Boolean,
    progress: Float?,
    selecting: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier,
) {
    val thumb = vm.thumbs[entry.path]
    val img = rememberJpeg(entry.path, thumb?.jpeg, thumb?.degrees ?: 0, maxEdge = 480)
    val pad by androidx.compose.animation.core.animateDpAsState(if (selected) 10.dp else 0.dp, label = "sel")
    Box(
        modifier
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        if (img != null) {
            Image(
                img, entry.name,
                Modifier.fillMaxSize().padding(pad).clip(RoundedCornerShape(if (selected) 12.dp else 0.dp)),
                contentScale = ContentScale.Crop,
            )
        }
        if (entry.isMovie) {
            Icon(
                Icons.Filled.PlayArrow, "動画",
                Modifier.align(Alignment.Center).size(32.dp).background(Color.Black.copy(alpha = 0.35f), CircleShape).padding(4.dp),
                tint = Color.White,
            )
        }
        if (entry.isRaw) Badge("RAW", Modifier.align(Alignment.BottomStart).padding(6.dp))
        when {
            progress != null -> Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp)
                    .background(Color.Black.copy(alpha = 0.3f)),
            ) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(MaterialTheme.colorScheme.primary))
            }
            queued -> Icon(
                Icons.Outlined.Download, "保存待ち",
                Modifier.align(Alignment.BottomEnd).padding(6.dp).size(18.dp),
                tint = Color.White,
            )
            saved && !selecting -> Icon(
                Icons.Filled.CheckCircle, "保存済み",
                Modifier.align(Alignment.BottomEnd).padding(6.dp).size(18.dp),
                tint = Color.White.copy(alpha = 0.9f),
            )
        }
        if (selecting) {
            Box(Modifier.align(Alignment.TopStart).padding(6.dp)) {
                SelectMark(selected = selected, visible = true, overImage = true)
            }
        }
    }
}

@Composable
private fun Badge(text: String, modifier: Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
        modifier = modifier.background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
            .padding(horizontal = 4.dp, vertical = 1.dp),
    )
}

@Composable
fun SelectMark(selected: Boolean, visible: Boolean, overImage: Boolean) {
    if (!visible && !selected) {
        Box(Modifier.size(24.dp).border(2.dp, MaterialTheme.colorScheme.outline, CircleShape))
        return
    }
    if (selected) {
        Icon(
            Icons.Filled.Check, "選択中",
            Modifier.size(24.dp).background(MaterialTheme.colorScheme.primary, CircleShape).padding(3.dp),
            tint = MaterialTheme.colorScheme.onPrimary,
        )
    } else {
        Box(
            Modifier.size(24.dp)
                .background(if (overImage) Color.Black.copy(alpha = 0.25f) else Color.Transparent, CircleShape)
                .border(2.dp, if (overImage) Color.White else MaterialTheme.colorScheme.outline, CircleShape),
        )
    }
}

@Composable
private fun OneTimeBanner(vm: GalleryViewModel) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(4.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "ワンタイム接続: シェア予約した写真のみ",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            if (vm.canClearReservations) {
                TextButton(onClick = vm::clearReservations) { Text("予約を解除") }
            }
        }
    }
}
