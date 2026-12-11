package com.omlight.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.omlight.net.CameraNetwork
import com.omlight.session.SessionState
import com.omlight.transfer.TransferPhase
import com.omlight.transfer.Transfers
import com.omlight.ui.common.Messages
import com.omlight.ui.connect.ConnectScreen
import com.omlight.ui.connect.ConnectionViewModel
import com.omlight.ui.gallery.GalleryViewModel
import com.omlight.ui.gallery.PhotosScreen
import com.omlight.ui.gallery.Selection
import com.omlight.ui.gallery.ViewerScreen
import com.omlight.ui.settings.CameraSheet
import com.omlight.ui.settings.SettingsViewModel
import com.omlight.ui.shoot.ShootScreen
import com.omlight.ui.shoot.ShootViewModel
import com.omlight.ui.transfer.TransferPill
import com.omlight.ui.transfer.TransferSheet
import com.omlight.ui.transfer.showsPill

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppRoot() {
    val conn: ConnectionViewModel = viewModel()
    val gallery: GalleryViewModel = viewModel()
    val shoot: ShootViewModel = viewModel()
    val settings: SettingsViewModel = viewModel()
    val state by conn.state.collectAsStateWithLifecycle()
    val transfer by Transfers.state.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    val ctx = LocalContext.current

    LaunchedEffect(Unit) { Messages.flow.collect { snack.showSnackbar(it) } }

    // Android 17+: no LAN sockets without the local-network grant. Asked as
    // part of pressing "connect", never as a cold-start dialog.
    val lnp = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { conn.connect() }
    val connect = {
        if (needsLocalNetwork(ctx)) lnp.launch(CameraNetwork.PERM_LOCAL_NETWORK) else conn.connect()
    }
    LaunchedEffect(Unit) {
        if (state is SessionState.Idle && !needsLocalNetwork(ctx)) conn.connect()
    }
    NotificationPermission(transfer.phase == TransferPhase.RUNNING)

    val showContent = state is SessionState.Ready || (state as? SessionState.Connecting)?.isReconnect == true
    if (!showContent) {
        Scaffold(snackbarHost = { SnackbarHost(snack) }) { pad ->
            Box(Modifier.padding(pad)) { ConnectScreen(state, onConnect = connect, onJoin = conn::join) }
        }
        return
    }

    var tab by rememberSaveable { mutableIntStateOf(0) }
    val selection = remember { Selection() }
    var cameraSheet by remember { mutableStateOf(false) }
    var transferSheet by remember { mutableStateOf(false) }
    val profile = (state as? SessionState.Ready)?.camera?.profile
    val reconnecting = state is SessionState.Connecting

    LifecycleResumeEffect(tab, profile) {
        shoot.setVisible(tab == 1 && profile != null)
        onPauseOrDispose { shoot.setVisible(false) }
    }

    Scaffold(
        topBar = {
            if (selection.active && tab == 0) {
                TopAppBar(
                    navigationIcon = { IconButton(onClick = selection::clear) { Icon(Icons.Filled.Close, "選択を解除") } },
                    title = { Text("${selection.paths.size}件を選択") },
                    actions = {
                        TextButton(onClick = { selection.set(gallery.entries.map { it.path }) }) { Text("すべて") }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = androidx.compose.material3.MaterialTheme.colorScheme.secondaryContainer,
                    ),
                )
            } else {
                val title: @Composable () -> Unit = {
                    Text(profile?.model ?: (state as? SessionState.Connecting)?.model.orEmpty())
                }
                val actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
                    if (reconnecting) {
                        // Let the user give up instead of waiting out the backoff.
                        TextButton(onClick = conn::disconnect) { Text("切断") }
                    } else if (profile != null) {
                        IconButton(onClick = { cameraSheet = true }) { Icon(Icons.Outlined.CameraAlt, "カメラ") }
                    }
                }
                if (reconnecting) {
                    TopAppBar(title = title, subtitle = { Text("再接続しています…") }, actions = actions)
                } else {
                    TopAppBar(title = title, actions = actions)
                }
            }
        },
        bottomBar = {
            // Bodies without remote shooting (stock 5-command check) get no shoot tab.
            if (profile?.remote != false) ShortNavigationBar {
                ShortNavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(if (tab == 0) Icons.Filled.PhotoLibrary else Icons.Outlined.PhotoLibrary, null) },
                    label = { Text("写真") },
                )
                ShortNavigationBarItem(
                    selected = tab == 1,
                    onClick = {
                        tab = 1
                        selection.clear()
                    },
                    icon = { Icon(if (tab == 1) Icons.Filled.PhotoCamera else Icons.Outlined.PhotoCamera, null) },
                    label = { Text("撮影") },
                )
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> PhotosScreen(gallery, transfer, selection, hideFab = transfer.showsPill())
                else -> ShootScreen(shoot, onOpenLast = {
                    tab = 0
                    gallery.openNewest()
                })
            }
            if (reconnecting) {
                LinearWavyProgressIndicator(Modifier.align(Alignment.TopCenter).padding(horizontal = 16.dp))
            }
            TransferPill(
                transfer,
                onOpen = { transferSheet = true },
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
            )
        }
    }
    if (gallery.viewerIndex != null) ViewerScreen(gallery, transfer)
    if (cameraSheet && profile != null) {
        CameraSheet(profile, settings, shoot, onDisconnect = conn::disconnect, onDismiss = { cameraSheet = false })
    }
    if (transferSheet) TransferSheet(transfer, onDismiss = { transferSheet = false })
}

private fun needsLocalNetwork(ctx: Context) =
    Build.VERSION.SDK_INT >= 37 &&
        ContextCompat.checkSelfPermission(ctx, CameraNetwork.PERM_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

/** Android 13+: ask once, when the first transfer starts, so progress shows. */
@Composable
private fun NotificationPermission(trigger: Boolean) {
    if (Build.VERSION.SDK_INT < 33) return
    val ctx = LocalContext.current
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(trigger) {
        if (trigger && !asked &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            asked = true
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
