package com.omlight.ui.transfer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omlight.transfer.ParkReason
import com.omlight.transfer.TransferPhase
import com.omlight.transfer.TransferState
import com.omlight.transfer.Transfers
import com.omlight.formatSpeed

/** True when the transfer pill has something to say. */
fun TransferState.showsPill(): Boolean = headline(this) != null

/** One line that says what saving is doing. Null text = nothing to show. */
private fun headline(s: TransferState): String? = when {
    s.phase == TransferPhase.RUNNING -> "保存中 ${minOf(s.done + 1, s.total)}/${s.total}"
    s.phase == TransferPhase.WAITING -> "カメラを待っています"
    s.phase == TransferPhase.PAUSED -> "一時停止中 ・ 残り${s.pending}件"
    s.phase == TransferPhase.PARKED && s.pending > 0 ->
        when (s.parkReason) {
            ParkReason.LINK_LOST -> "接続が切れました"
            ParkReason.STORAGE_FULL -> "空き容量が足りません"
            ParkReason.USER, null -> "保存を中断中"
        } + " ・ 残り${s.pending}件"
    s.failed.isNotEmpty() -> "${s.failed.size}件を保存できませんでした"
    else -> null
}

/**
 * Floating pill above the navigation bar while there is transfer work.
 * Tap for details; the trailing button is the one obvious next action.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TransferPill(s: TransferState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val text = headline(s) ?: return
    val ctx = LocalContext.current
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        shadowElevation = 3.dp,
        modifier = modifier.height(56.dp),
    ) {
        Row(Modifier.padding(start = 12.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                when {
                    s.phase == TransferPhase.RUNNING ->
                        CircularWavyProgressIndicator(progress = { overall(s) }, modifier = Modifier.size(32.dp))
                    s.phase == TransferPhase.WAITING -> CircularWavyProgressIndicator(Modifier.size(32.dp))
                    s.failed.isNotEmpty() && s.pending == 0 ->
                        Icon(Icons.Filled.ErrorOutline, null, tint = MaterialTheme.colorScheme.error)
                    else -> Icon(Icons.Filled.Pause, null)
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(
                text,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false), // the button keeps its width
            )
            Spacer(Modifier.width(8.dp))
            when {
                s.isWorking -> FilledTonalIconButton(onClick = Transfers::pause, shapes = IconButtonDefaults.shapes()) {
                    Icon(Icons.Filled.Pause, "一時停止")
                }
                s.phase == TransferPhase.PAUSED -> FilledTonalIconButton(onClick = Transfers::unpause, shapes = IconButtonDefaults.shapes()) {
                    Icon(Icons.Filled.PlayArrow, "再開")
                }
                else -> TextButton(onClick = { Transfers.resume(ctx) }) { Text("再開") }
            }
        }
    }
}

private fun overall(s: TransferState): Float =
    if (s.total <= 0) 0f else ((s.done + s.activeProgress) / s.total).coerceIn(0f, 1f)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TransferSheet(s: TransferState, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(headline(s) ?: "保存は完了しています", style = MaterialTheme.typography.titleLarge)
            s.active?.let { a ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row {
                        Text(a.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        if (s.speedBps > 0 && s.phase == TransferPhase.RUNNING) {
                            Text(formatSpeed(s.speedBps), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    LinearWavyProgressIndicator(progress = { s.activeProgress }, modifier = Modifier.fillMaxWidth())
                }
            }
            if (s.done > 0 && s.pending == 0 && s.failed.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text("${s.done}件を保存しました")
                }
            }
            if (s.failed.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    s.failed.take(5).forEach {
                        Text(it.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    }
                    if (s.failed.size > 5) Text("ほか${s.failed.size - 5}件", style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    s.isWorking -> {
                        Button(onClick = Transfers::pause, shapes = ButtonDefaults.shapes()) { Text("一時停止") }
                        OutlinedButton(onClick = { Transfers.park() }) { Text("あとで続ける") }
                    }
                    s.phase == TransferPhase.PAUSED -> {
                        Button(onClick = Transfers::unpause, shapes = ButtonDefaults.shapes()) { Text("再開") }
                        OutlinedButton(onClick = { Transfers.park() }) { Text("あとで続ける") }
                    }
                    s.pending > 0 || s.failed.isNotEmpty() -> {
                        Button(onClick = { Transfers.resume(ctx) }, shapes = ButtonDefaults.shapes()) {
                            Text(if (s.pending == 0) "もう一度試す" else "再開")
                        }
                        TextButton(onClick = {
                            Transfers.discard()
                            onDismiss()
                        }) { Text("取り消す") }
                    }
                }
            }
        }
    }
}
