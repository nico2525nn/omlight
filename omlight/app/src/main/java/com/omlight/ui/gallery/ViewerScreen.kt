package com.omlight.ui.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omlight.media.Histogram
import com.omlight.opc.CamEntry
import com.omlight.transfer.TransferState
import com.omlight.ui.common.rememberJpeg
import kotlin.math.sqrt

/**
 * Fullscreen viewer: swipe between photos, pinch/double-tap zoom, tap to
 * hide the chrome. Actions float at the bottom; details live in a sheet.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ViewerScreen(vm: GalleryViewModel, transfer: TransferState) {
    val start = vm.viewerIndex ?: return
    val entries = vm.entries
    if (entries.isEmpty()) return
    val pager = rememberPagerState(initialPage = start.coerceIn(0, entries.lastIndex)) { entries.size }
    var chrome by remember { mutableStateOf(true) }
    var infoFor by remember { mutableStateOf<CamEntry?>(null) }
    var confirmDelete by remember { mutableStateOf<CamEntry?>(null) }
    BackHandler(onBack = vm::closeViewer)
    // Light status-bar icons over the black viewer; restore on close.
    val view = LocalView.current
    DisposableEffect(Unit) {
        val window = (view.context as? android.app.Activity)?.window
        val ctl = window?.let { WindowCompat.getInsetsController(it, view) }
        val before = ctl?.isAppearanceLightStatusBars
        ctl?.isAppearanceLightStatusBars = false
        onDispose { if (before != null) ctl.isAppearanceLightStatusBars = before }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, key = { entries[it].path }) { page ->
            ZoomablePage(vm, entries[page], onTap = { chrome = !chrome })
        }
        val current = entries.getOrNull(pager.currentPage)
        AnimatedVisibility(chrome, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.35f))
                        .statusBarsPadding()
                        .padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = vm::closeViewer) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "閉じる", tint = Color.White)
                    }
                    Text(
                        current?.name.orEmpty(),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (current != null) {
                    val saved = current.path in vm.saved
                    val queued = current.path in transfer.pendingPaths || transfer.active?.path == current.path
                    var menu by remember { mutableStateOf(false) }
                    HorizontalFloatingToolbar(
                        expanded = true,
                        modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                            .padding(bottom = FloatingToolbarDefaults.ScreenOffset),
                        colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
                        floatingActionButton = {
                            FloatingToolbarDefaults.VibrantFloatingActionButton(
                                onClick = { if (!saved && !queued) vm.download(listOf(current.path)) },
                            ) {
                                when {
                                    queued -> LoadingIndicator()
                                    saved -> Icon(Icons.Filled.CheckCircle, "保存済み")
                                    else -> Icon(Icons.Outlined.Download, "保存")
                                }
                            }
                        },
                    ) {
                        IconButton(onClick = { infoFor = current }) { Icon(Icons.Outlined.Info, "情報") }
                        if (vm.canProtect || vm.canDelete) {
                            Box {
                                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "その他") }
                                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                                    if (vm.canProtect) {
                                        DropdownMenuItem(
                                            text = { Text("保護する") },
                                            leadingIcon = { Icon(Icons.Outlined.Lock, null) },
                                            onClick = { menu = false; vm.protect(current, true) },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("保護を解除") },
                                            leadingIcon = { Icon(Icons.Outlined.LockOpen, null) },
                                            onClick = { menu = false; vm.protect(current, false) },
                                        )
                                    }
                                    if (vm.canDelete) {
                                        DropdownMenuItem(
                                            text = { Text("カメラから削除") },
                                            leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                                            onClick = { menu = false; confirmDelete = current },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    infoFor?.let { InfoSheet(vm, it, onDismiss = { infoFor = null }) }
    confirmDelete?.let { e ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("カメラから削除しますか?") },
            text = { Text("${e.name} はカメラから完全に削除されます。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    vm.delete(e) { if (vm.entries.size <= 1) vm.closeViewer() }
                }) { Text("削除") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("キャンセル") } },
        )
    }
}

/** One page: grid thumb instantly, display JPEG when it lands; pinch zoom. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ZoomablePage(vm: GalleryViewModel, entry: CamEntry, onTap: () -> Unit) {
    val thumb = vm.thumbs[entry.path]
    val preview by produceState<ByteArray?>(null, entry.path) { value = vm.preview(entry.path) }
    val full = rememberJpeg("pv:${entry.path}", preview, degrees = -1, maxEdge = 2560)
    val seed = rememberJpeg(entry.path, thumb?.jpeg, thumb?.degrees ?: 0, maxEdge = 480)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    Box(
        Modifier.fillMaxSize()
            .pointerInput(entry.path) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { p ->
                        if (scale > 1.1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                            offset = (Offset(size.width / 2f, size.height / 2f) - p) * 1.5f
                        }
                    },
                )
            }
            .pointerInput(entry.path) {
                // Zoom/pan only for two fingers or when zoomed in: a plain
                // one-finger swipe at 1x must reach the pager.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val e = awaitPointerEvent()
                        if (e.changes.count { it.pressed } >= 2 || scale > 1f) {
                            val s = (scale * e.calculateZoom()).coerceIn(1f, 5f)
                            val pan = e.calculatePan()
                            scale = s
                            offset = if (s == 1f) Offset.Zero else {
                                val maxX = size.width * (s - 1) / 2
                                val maxY = size.height * (s - 1) / 2
                                Offset((offset.x + pan.x).coerceIn(-maxX, maxX), (offset.y + pan.y).coerceIn(-maxY, maxY))
                            }
                            e.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (e.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val img = full ?: seed
        if (img != null) {
            Image(
                img, entry.name,
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
                contentScale = ContentScale.Fit,
            )
        }
        if (full == null) LoadingIndicator()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun InfoSheet(vm: GalleryViewModel, entry: CamEntry, onDismiss: () -> Unit) {
    val details by produceState(FileDetails(), entry.path) { value = vm.details(entry) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState()) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(entry.name, style = MaterialTheme.typography.titleLarge)
            if (details.loading) {
                Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) { LoadingIndicator() }
                return@Column
            }
            details.movie?.let { m ->
                val parts = listOfNotNull(m.seconds?.let { "%d:%02d".format(it / 60, it % 60) }, m.size)
                if (parts.isNotEmpty()) InfoRow("動画", parts.joinToString(" ・ "))
            }
            details.histogram?.takeIf { !it.isEmpty }?.let { HistogramView(it) }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                details.info.rows.forEach { (k, v) -> InfoRow(k, v) }
            }
            if (details.info.isEmpty && details.movie == null) {
                Text("撮影情報はありません", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(120.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

/** RGB + luminance curves, sqrt scale so midtones stay visible. */
@Composable
private fun HistogramView(h: Histogram.Rgb) {
    val surface = MaterialTheme.colorScheme.surfaceContainerHighest
    val luma = MaterialTheme.colorScheme.onSurface
    Column {
        Canvas(
            Modifier.fillMaxWidth().height(96.dp)
                .background(surface, MaterialTheme.shapes.medium)
                .padding(8.dp),
        ) {
            val peak = h.max.toFloat().coerceAtLeast(1f)
            fun curve(d: IntArray, c: Color, w: Float) {
                val path = Path()
                val step = size.width / (Histogram.BINS - 1)
                d.forEachIndexed { i, v ->
                    val y = size.height * (1f - sqrt(v / peak))
                    if (i == 0) path.moveTo(0f, y) else path.lineTo(i * step, y)
                }
                drawPath(path, c, style = Stroke(w))
            }
            curve(h.b, Color(0xFF3B82F6), 1.5f)
            curve(h.g, Color(0xFF22C55E), 1.5f)
            curve(h.r, Color(0xFFEF4444), 1.5f)
            curve(h.y, luma, 2f)
        }
        val clips = buildList {
            if (h.blackClip > 0.005f) add("黒つぶれ %.1f%%".format(h.blackClip * 100))
            if (h.whiteClip > 0.005f) add("白とび %.1f%%".format(h.whiteClip * 100))
        }
        if (clips.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(clips.joinToString(" ・ "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}
