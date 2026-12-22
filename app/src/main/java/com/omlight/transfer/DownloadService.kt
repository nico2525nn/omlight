package com.omlight.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.omlight.MainActivity
import com.omlight.R
import com.omlight.opc.tolerate
import com.omlight.session.CameraSession
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground host for [Transfers.run].
 *
 * Why an FGS and not WorkManager: the camera AP is an internet-less
 * network that exists only while the user is next to the camera; no
 * WorkManager constraint models "this specific Wi-Fi". A dataSync FGS with
 * a progress notification is the honest primitive. Wake + high-perf Wi-Fi
 * locks keep the throughput up with the screen off.
 */
class DownloadService : LifecycleService() {

    private var worker: Job? = null
    private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val initial = notification(Transfers.state.value)
        if (Build.VERSION.SDK_INT >= 29) {
            ServiceCompat.startForeground(this, NOTIF_ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, initial)
        }
        acquireLocks()
        CameraSession.retain(OWNER)
        lifecycleScope.launch {
            // The wake lock has a safety timeout; renew it for long queues.
            while (true) {
                delay(WAKE_RENEW_MS)
                tolerate("renew wake lock") { wakeLock?.acquire(WAKE_TIMEOUT_MS) }
            }
        }
        lifecycleScope.launch {
            Transfers.state
                .map { it.phase to (it.done to (it.pending to (it.activeBytes / (256 * 1024)))) }
                .distinctUntilChanged()
                .conflate()
                .collect {
                    notify(notification(Transfers.state.value))
                    // Stay well under the NotificationManager rate limit.
                    delay(NOTIFY_MIN_INTERVAL_MS)
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        lastStartId = startId
        when (intent?.action) {
            ACTION_PAUSE -> Transfers.pause()
            ACTION_RESUME -> Transfers.unpause()
            ACTION_PARK -> Transfers.park()
        }
        if (worker?.isActive != true) {
            worker = lifecycleScope.launch {
                try {
                    do Transfers.run() while (Transfers.hasRunnableWork)
                } finally {
                    // Not when a newer start is on its way: that one brings
                    // work for this instance, and gets its own worker.
                    stopSelf(lastStartId)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+ dataSync time limit: the system kills the app unless we stop right now. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Transfers.park()
        stopSelf()
    }

    override fun onDestroy() {
        // Only an interrupted worker leaves state to fix up; a finished one
        // already set the final phase.
        val interrupted = worker?.isActive == true
        worker?.cancel()
        if (interrupted) Transfers.onWorkerStopped()
        releaseLocks()
        CameraSession.release(OWNER)
        super.onDestroy()
    }

    // -- notification -------------------------------------------------------------

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel_transfer), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notify(n: Notification) =
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)

    private fun notification(s: TransferState): Notification {
        val notice = TransferNotice.of(s)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(1000, ((notice.progress ?: 0f) * 1000).toInt(), notice.progress == null)
        if (notice.paused) {
            b.addAction(0, "再開", action(1, ACTION_RESUME))
        } else {
            b.addAction(0, "一時停止", action(2, ACTION_PAUSE))
        }
        b.addAction(0, "あとで", action(3, ACTION_PARK))
        return b.build()
    }

    private fun action(req: Int, act: String): PendingIntent = PendingIntent.getService(
        this, req, Intent(this, DownloadService::class.java).setAction(act),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    // -- locks -------------------------------------------------------------------------

    // Locks only help throughput; a refused one is reported, not fatal.
    private fun acquireLocks() {
        tolerate("acquire wake lock") {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "omlight:transfer")
                .apply {
                    setReferenceCounted(false)
                    acquire(WAKE_TIMEOUT_MS)
                }
        }
        tolerate("acquire Wi-Fi lock") {
            // HIGH_PERF does nothing from Android 14 on; LOW_LATENCY (10+)
            // keeps Wi-Fi power save off at least while the app is visible.
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 34) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(mode, "omlight:transfer")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
    }

    private fun releaseLocks() {
        tolerate("release wake lock") { wakeLock?.takeIf { it.isHeld }?.release() }
        tolerate("release Wi-Fi lock") { wifiLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        wifiLock = null
    }

    companion object {
        private const val CHANNEL = "dl"
        internal const val NOTIF_ID = 1
        private const val OWNER = "transfer"
        private const val WAKE_TIMEOUT_MS = 60 * 60_000L
        private const val NOTIFY_MIN_INTERVAL_MS = 1_000L
        private const val WAKE_RENEW_MS = 50 * 60_000L
        internal const val ACTION_PAUSE = "com.omlight.transfer.PAUSE"
        internal const val ACTION_RESUME = "com.omlight.transfer.RESUME"
        internal const val ACTION_PARK = "com.omlight.transfer.PARK"

        fun start(ctx: Context) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java))
    }
}
