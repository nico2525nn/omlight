package com.omlight.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.SdCard
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.omlight.opc.CameraProfile
import com.omlight.formatBytes
import com.omlight.ui.shoot.ShootViewModel

/** Camera sheet: identity + card, the full property list, and the exits. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraSheet(
    profile: CameraProfile,
    vm: SettingsViewModel,
    shoot: ShootViewModel,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(Unit) {
        vm.load()
        if (shoot.controls.props.isEmpty()) shoot.loadProps()
    }
    var showProps by remember { mutableStateOf(false) }
    var confirmOff by remember { mutableStateOf(false) }
    val transparent = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState()) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text(profile.model, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp))
            Spacer(Modifier.height(8.dp))
            if (vm.freeBytes != null || vm.slot != null) ListItem(
                headlineContent = { Text(if (vm.freeBytes != null) "カードの空き" else "カード") },
                supportingContent = vm.freeBytes?.let { free -> { Text(formatBytes(free)) } },
                leadingContent = { Icon(Icons.Outlined.SdCard, null) },
                trailingContent = if (vm.slot != null) {
                    { TextButton(onClick = vm::switchSlot) { Text("スロット${vm.slot} ↔") } }
                } else null,
                colors = transparent,
            )
            ListItem(
                headlineContent = { Text("カメラの設定") },
                supportingContent = { Text(if (showProps) "閉じる" else "露出・画質などの設定値") },
                leadingContent = { Icon(Icons.Outlined.Tune, null) },
                modifier = Modifier.clickableRow { showProps = !showProps },
                colors = transparent,
            )
            if (showProps) {
                if (shoot.controls.props.isEmpty()) {
                    Text("取得できませんでした", Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                shoot.controls.props.forEach { p ->
                    var open by remember(p.name) { mutableStateOf(false) }
                    Box {
                        ListItem(
                            headlineContent = { Text(p.name, style = MaterialTheme.typography.bodyMedium) },
                            trailingContent = { Text(p.value, style = MaterialTheme.typography.bodyMedium) },
                            modifier = if (p.writable && p.values.isNotEmpty()) Modifier.clickableRow { open = true } else Modifier,
                            colors = transparent,
                        )
                        DropdownMenu(open, onDismissRequest = { open = false }) {
                            p.values.forEach { v ->
                                DropdownMenuItem(text = { Text(v) }, onClick = {
                                    open = false
                                    shoot.setProp(p.name, v)
                                })
                            }
                        }
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            ListItem(
                headlineContent = { Text("切断") },
                leadingContent = { Icon(Icons.AutoMirrored.Outlined.Logout, null) },
                modifier = Modifier.clickableRow {
                    onDismiss()
                    onDisconnect()
                },
                colors = transparent,
            )
            if (profile.canPowerOff) {
                ListItem(
                    headlineContent = { Text("カメラの電源を切る") },
                    leadingContent = { Icon(Icons.Outlined.PowerSettingsNew, null) },
                    modifier = Modifier.clickableRow { confirmOff = true },
                    colors = transparent,
                )
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = vm::clearHistory) { Text("保存履歴を消去") }
            }
        }
    }
    if (confirmOff) {
        AlertDialog(
            onDismissRequest = { confirmOff = false },
            title = { Text("カメラの電源を切りますか?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmOff = false
                    onDismiss()
                    vm.powerOff()
                }) { Text("電源を切る") }
            },
            dismissButton = { TextButton(onClick = { confirmOff = false }) { Text("キャンセル") } },
        )
    }
}

private fun Modifier.clickableRow(onClick: () -> Unit) = clickable(onClick = onClick)
