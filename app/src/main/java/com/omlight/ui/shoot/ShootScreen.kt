package com.omlight.ui.shoot

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.omlight.opc.CamProp
import com.omlight.opc.CameraProfile
import com.omlight.opc.ZoomDir
import com.omlight.transfer.TransferPhase
import com.omlight.transfer.Transfers
import com.omlight.ui.common.rememberJpeg
import com.omlight.ui.common.rememberLiveFrame

/** Quick properties shown under the liveview. */
private val QUICK_PROPS = listOf("expcomp" to "露出", "isospeedvalue" to "ISO", "wbvalue" to "WB")

/**
 * Liveview on top, one big shutter. Tap the image to lock AF there.
 * Zoom, quick exposure settings and timers stay one tap away.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ShootScreen(vm: ShootViewModel, onOpenLast: () -> Unit) {
    var propSheet by remember { mutableStateOf<String?>(null) }
    var timerSheet by rememberSaveable { mutableStateOf(false) }
    val profile = vm.profile

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Liveview(vm)
        Spacer(Modifier.height(16.dp))
        // Quick settings the body exposes: current values; tap to pick.
        val quick = QUICK_PROPS.mapNotNull { (name, label) -> vm.controls.props.firstOrNull { it.name == name }?.let { Triple(name, label, it) } }
        if (quick.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((name, label, p) in quick) {
                    QuickProp(label, p, Modifier.weight(1f)) { propSheet = name }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        // Shutter row: last shot · shutter · movie.
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LastShot(vm.stills.lastShot, onOpenLast)
            ShutterButton(busy = vm.stills.busy || vm.stills.intervalLeft > 0, onClick = { vm.shoot() })
            FilledTonalIconToggleButton(
                checked = vm.controls.recording,
                onCheckedChange = { vm.toggleMovie() },
                modifier = Modifier.size(64.dp),
                shapes = IconButtonDefaults.toggleableShapes(),
            ) {
                Icon(if (vm.controls.recording) Icons.Filled.Stop else Icons.Outlined.Videocam, if (vm.controls.recording) "録画停止" else "録画")
            }
        }
        Spacer(Modifier.height(20.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (profile?.zoom == true) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ZoomButton("W", ZoomDir.WIDE, vm)
                    ZoomButton("T", ZoomDir.TELE, vm)
                }
            } else {
                Spacer(Modifier)
            }
            FilledTonalIconToggleButton(
                checked = vm.controls.selfTimer || vm.stills.intervalLeft > 0,
                onCheckedChange = { timerSheet = true },
                shapes = IconButtonDefaults.toggleableShapes(),
            ) { Icon(Icons.Outlined.Timer, "タイマー") }
        }
        if (vm.stills.intervalLeft > 0) {
            Spacer(Modifier.height(12.dp))
            Text("インターバル撮影中 ・ 残り ${vm.stills.intervalLeft} 枚", style = MaterialTheme.typography.bodyMedium)
        }
    }

    propSheet?.let { name ->
        vm.controls.props.firstOrNull { it.name == name }?.let { p ->
            PropSheet(QUICK_PROPS.first { it.first == name }.second, p, onPick = { vm.setProp(name, it) }, onDismiss = { propSheet = null })
        }
    }
    if (timerSheet) TimerSheet(vm, onDismiss = { timerSheet = false })
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Liveview(vm: ShootViewModel) {
    val img = rememberLiveFrame(vm.live.frame)
    val aspect = img?.let { it.width.toFloat() / it.height } ?: (4f / 3f)
    BoxWithConstraints(
        Modifier.fillMaxWidth().aspectRatio(aspect)
            .clip(RoundedCornerShape(24.dp))
            .background(Color.Black)
            .pointerInput(vm.live.on, vm.live.failed) {
                detectTapGestures { p ->
                    when {
                        vm.live.on -> vm.tapLiveview(p.x / size.width, p.y / size.height)
                        vm.live.failed -> vm.retryLive()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (img != null) {
            Image(img, "ライブビュー", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else if (vm.live.failed && vm.profile != null) { // else reconnecting: nothing to tap
            Text("ライブビューを受信できません\nタップで再試行", color = Color.White, textAlign = TextAlign.Center)
        } else {
            // The camera serves one mode at a time: a file being saved
            // finishes before the liveview (REC) can start.
            val transfer by Transfers.state.collectAsState()
            val saving = transfer.active != null && transfer.phase == TransferPhase.RUNNING
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                LoadingIndicator(color = Color.White)
                if (saving) {
                    Text(
                        "保存中のファイルが終わるまで待っています",
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 8.dp, start = 24.dp, end = 24.dp),
                    )
                }
            }
        }
        vm.controls.afPoint?.let { (fx, fy) -> AfMark(fx, fy, maxWidth, maxHeight) }
        if (vm.controls.recording) {
            Row(
                Modifier.align(Alignment.TopStart).padding(12.dp)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.FiberManualRecord, null, Modifier.size(12.dp), tint = Color.Red)
                Spacer(Modifier.size(4.dp))
                Text("REC", color = Color.White, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun AfMark(fx: Float, fy: Float, w: Dp, h: Dp) {
    val s = 56.dp
    Box(
        Modifier.fillMaxSize(),
    ) {
        Box(
            Modifier.offset(x = w * fx - s / 2, y = h * fy - s / 2)
                .size(s)
                .border(2.dp, Color(0xFF7CFC00), RoundedCornerShape(8.dp)),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ShutterButton(busy: Boolean, onClick: () -> Unit) {
    val shape = MaterialShapes.Cookie12Sided.toShape()
    Surface(
        onClick = onClick,
        enabled = !busy,
        shape = shape,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        modifier = Modifier.size(96.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (busy) {
                LoadingIndicator(color = MaterialTheme.colorScheme.onPrimary)
            } else {
                Box(Modifier.size(40.dp).border(3.dp, MaterialTheme.colorScheme.onPrimary, CircleShape))
            }
        }
    }
}

@Composable
private fun LastShot(jpeg: ByteArray?, onOpen: () -> Unit) {
    val img = rememberJpeg(null, jpeg, degrees = -1, maxEdge = 256)
    Box(
        Modifier.size(64.dp).clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(enabled = jpeg != null, onClick = onOpen),
    ) {
        if (img != null) Image(img, "直前の写真", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ZoomButton(label: String, dir: ZoomDir, vm: ShootViewModel) {
    FilledTonalIconButton(
        onClick = {},
        shapes = IconButtonDefaults.shapes(),
        modifier = Modifier.size(56.dp).pointerInput(dir) {
            detectTapGestures(onPress = {
                vm.zoom(dir, true)
                try {
                    awaitRelease()
                } finally {
                    vm.zoom(dir, false)
                }
            })
        },
    ) { Text(label, style = MaterialTheme.typography.titleMedium) }
}

@Composable
private fun QuickProp(label: String, prop: CamProp, modifier: Modifier, onClick: () -> Unit) {
    val enabled = prop.writable && prop.values.isNotEmpty()
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.height(56.dp),
    ) {
        Column(verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(prettyValue(prop.name, prop.value), style = MaterialTheme.typography.titleSmall)
        }
    }
}

/** Camera values are raw tokens ("+0.3", "Auto", WB codes…); show them readably. */
private fun prettyValue(name: String, v: String): String = when (name) {
    "wbvalue" -> WB_NAMES[v] ?: v
    "expcomp" -> if (v.toDoubleOrNull() == 0.0) "±0.0" else v
    else -> if (v.equals("auto", ignoreCase = true)) "AUTO" else v
}

/** OPC white-balance codes. */
private val WB_NAMES = mapOf(
    "0" to "AUTO", "18" to "晴天", "16" to "日陰", "17" to "曇天", "20" to "電球",
    "35" to "蛍光灯", "64" to "水中", "23" to "フラッシュ",
    "256" to "ワンタッチ1", "257" to "ワンタッチ2", "258" to "ワンタッチ3", "259" to "ワンタッチ4",
    "512" to "カスタム",
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun PropSheet(title: String, prop: CamProp, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                prop.values.forEach { v ->
                    ToggleButton(checked = v == prop.value, onCheckedChange = { onPick(v) }) {
                        Text(prettyValue(prop.name, v))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TimerSheet(vm: ShootViewModel, onDismiss: () -> Unit) {
    var count by rememberSaveable { mutableIntStateOf(10) }
    var secs by rememberSaveable { mutableIntStateOf(5) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("タイマー", style = MaterialTheme.typography.titleLarge)
            if (vm.profile?.canSelfTimer == true) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("セルフタイマー", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Switch(checked = vm.controls.selfTimer, onCheckedChange = { vm.toggleSelfTimer() })
                }
            }
            Text("インターバル撮影", style = MaterialTheme.typography.titleMedium)
            Stepper("枚数", count, listOf(5, 10, 30, 60, 100, 300)) { count = it }
            Stepper("間隔", secs, listOf(2, 5, 10, 30, 60, 300), suffix = "秒") { secs = it }
            if (vm.stills.intervalLeft > 0) {
                OutlinedButton(onClick = vm::stopInterval, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text("中止 (残り ${vm.stills.intervalLeft} 枚)")
                }
            } else {
                Button(
                    onClick = {
                        vm.startInterval(count, secs)
                        onDismiss()
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) { Text("開始") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun Stepper(label: String, value: Int, options: List<Int>, suffix: String = "枚", onPick: (Int) -> Unit) {
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { o ->
                ToggleButton(checked = o == value, onCheckedChange = { onPick(o) }) {
                    Text("$o$suffix", textAlign = TextAlign.Center)
                }
            }
        }
    }
}
