package com.omlight.ui.connect

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.omlight.net.CameraNetwork
import com.omlight.net.WifiQr
import com.omlight.opc.Diag
import com.omlight.opc.tolerate
import com.omlight.session.SessionState

/**
 * Not connected: one big action. Joining the camera Wi-Fi from the app
 * (QR or typed) lives in a sheet behind a secondary button.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConnectScreen(state: SessionState, onConnect: () -> Unit, onJoin: (String, String, Boolean) -> Unit) {
    var showJoin by rememberSaveable { mutableStateOf(false) }
    val connecting = state is SessionState.Connecting
    val failed = state as? SessionState.Failed

    Column(
        Modifier.fillMaxSize().padding(24.dp).navigationBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(132.dp), contentAlignment = Alignment.Center) {
            if (connecting) {
                LoadingIndicator(Modifier.size(132.dp))
            } else {
                Box(
                    Modifier.fillMaxSize()
                        .clip(MaterialShapes.Cookie9Sided.toShape())
                        .background(
                            if (failed != null) MaterialTheme.colorScheme.errorContainer
                            else MaterialTheme.colorScheme.primaryContainer
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.PhotoCamera, null, Modifier.size(56.dp),
                        tint = if (failed != null) MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
        Spacer(Modifier.height(32.dp))
        Text(
            when {
                connecting -> "接続しています"
                failed != null -> ConnectionViewModel.title(failed.problem)
                else -> "カメラに接続"
            },
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            when {
                connecting -> "カメラを探しています…"
                failed != null -> ConnectionViewModel.hint(failed.problem)
                else -> "カメラのWi-Fiにつないでから接続してください"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 320.dp),
        )
        Spacer(Modifier.height(40.dp))
        Button(
            onClick = onConnect,
            enabled = !connecting,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.height(56.dp).widthIn(min = 200.dp),
            contentPadding = ButtonDefaults.contentPaddingFor(56.dp),
        ) {
            Text(if (failed != null) "再試行" else "接続", style = MaterialTheme.typography.titleMedium)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            Spacer(Modifier.height(12.dp))
            TextButton(onClick = { showJoin = true }, enabled = !connecting) {
                Text("アプリからWi-Fiに参加")
            }
        }
    }
    if (showJoin) {
        JoinSheet(
            onDismiss = { showJoin = false },
            onJoin = { ssid, pass, wpa3 ->
                showJoin = false
                onJoin(ssid, pass, wpa3)
            },
        )
    }
}

/** QR first (the camera shows one), typed credentials as the fallback. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun JoinSheet(onDismiss: () -> Unit, onJoin: (String, String, Boolean) -> Unit) {
    val ctx = LocalContext.current
    var ssid by rememberSaveable { mutableStateOf("") }
    var pass by rememberSaveable { mutableStateOf("") }
    var wpa3 by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<Pair<String, String>?>(null) }

    val joinPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val p = pending
        pending = null
        if (ok && p != null) onJoin(p.first, p.second, wpa3)
        else if (!ok) error = "Wi-Fiの権限が必要です"
    }

    fun join(s: String, p: String) {
        if (ContextCompat.checkSelfPermission(ctx, CameraNetwork.joinPermission()) == PackageManager.PERMISSION_GRANTED) {
            onJoin(s, p, wpa3)
        } else {
            pending = s to p
            joinPerm.launch(CameraNetwork.joinPermission())
        }
    }

    fun scan() {
        val activity = ctx as? ComponentActivity ?: return
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        val failed = "QRスキャナーを使えません。SSIDとパスワードを入力してください"
        tolerate("start QR scanner") {
            GmsBarcodeScanning.getClient(activity, opts).startScan()
                .addOnSuccessListener { code ->
                    val cred = code.rawValue?.let(WifiQr::parse)
                    if (cred == null) {
                        error = "カメラのWi-Fi QRコードではありません"
                    } else {
                        ssid = cred.ssid
                        pass = cred.pass
                        wpa3 = cred.wpa3
                        join(cred.ssid, cred.pass)
                    }
                }
                // The scanner module can fail asynchronously (download, no GMS).
                .addOnFailureListener { e ->
                    Diag.warn("QR scan failed", e)
                    error = failed
                }
        } ?: run { error = failed }
    }

    val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) scan()
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Wi-Fiに参加", style = MaterialTheme.typography.titleLarge)
            Text(
                "カメラに表示されるQRコードを読み取るか、SSIDとパスワードを入力します",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(
                onClick = {
                    error = null
                    if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        scan()
                    } else {
                        camPerm.launch(Manifest.permission.CAMERA)
                    }
                },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Icon(Icons.Outlined.QrCodeScanner, null)
                Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                Text("QRコードを読み取る")
            }
            OutlinedTextField(
                ssid, { ssid = it; error = null; wpa3 = false },
                label = { Text("SSID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                pass, { pass = it; error = null },
                label = { Text("パスワード") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Button(
                onClick = { join(ssid.trim(), pass) },
                enabled = ssid.isNotBlank() && (pass.isEmpty() || pass.length >= 8),
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) { Text("参加") }
        }
    }
}
