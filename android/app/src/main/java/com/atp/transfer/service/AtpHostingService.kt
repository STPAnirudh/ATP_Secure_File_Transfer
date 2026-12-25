package com.atp.transfer.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.atp.transfer.AtpApplication
import com.atp.transfer.R
import com.atp.transfer.identity.DeviceIdentity
import com.atp.transfer.server.AtpHttpServer
import com.atp.transfer.server.AtpTcpServer
import com.atp.transfer.settings.HostSettings
import com.atp.transfer.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

class AtpHostingService : Service() {

    companion object {
        private const val TAG = "AtpHostingService"
        const val NOTIFICATION_ID = 9001
        const val PAIRING_NOTIFICATION_ID = 9002

        const val ACTION_START = "com.atp.transfer.action.START_HOSTING"
        const val ACTION_STOP = "com.atp.transfer.action.STOP_HOSTING"

        private val _isServerRunning = MutableStateFlow(false)
        val isServerRunning = _isServerRunning.asStateFlow()

        /** Reachable LAN address, or null when not on Wi-Fi/hotspot/ethernet. */
        private val _serverIp = MutableStateFlow<String?>(null)
        val serverIp = _serverIp.asStateFlow()

        /**
         * Devices active in the session (heartbeat within 60s), including
         * this phone itself. This is the count shown as "Clients".
         */
        private val _activeDevices = MutableStateFlow(0)
        val activeDevices = _activeDevices.asStateFlow()

        /** Live TCP transfer sessions right now — a different thing from active devices. */
        private val _transferringNow = MutableStateFlow(0)
        val transferringNow = _transferringNow.asStateFlow()

        /** Devices waiting for host approval (pairing requests). */
        private val _pendingPairing = MutableStateFlow(0)
        val pendingPairing = _pendingPairing.asStateFlow()

        fun startService(context: Context) {
            val intent = Intent(context, AtpHostingService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, AtpHostingService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var tcpServer: AtpTcpServer? = null
    private var httpServer: AtpHttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
    private var monitorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "Received ACTION_STOP")
                stopHosting()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                Log.i(TAG, "Received ACTION_START")
                startHosting()
            }
        }
        return START_STICKY
    }

    private fun startHosting() {
        if (_isServerRunning.value) {
            Log.d(TAG, "Hosting is already running.")
            return
        }

        try {
            // 1. Enter foreground immediately with persistent notification
            val notification = buildNotification(AtpHttpServer.getLocalIpAddress(), 0, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }

            // 2. Acquire PowerManager WakeLock
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "ATP:HostingWakeLock"
            ).apply {
                acquire(24 * 60 * 60 * 1000L) // up to 24 hours
            }

            // 3. Acquire WifiLock (LOW_LATENCY for Android 10+ to maintain socket response in screen-off)
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(lockMode, "ATP:HostingWifiLock").apply {
                acquire()
            }

            // 4. Resolve storage directory (prefer app-specific external files so users can inspect if needed, fallback to internal files)
            val baseDir = getExternalFilesDir(null) ?: filesDir
            val atpStorageDir = File(baseDir, "atp").apply { if (!exists()) mkdirs() }

            // Seed/refresh the host pairing row from this phone's
            // identity so approvals and presence agree from the start.
            AtpApplication.database.syncHostIdentity()

            // 5. Start ATP TCP Server (Port 9000)
            tcpServer = AtpTcpServer(
                port = 9000,
                storageDir = atpStorageDir,
                settingsProvider = { HostSettings.load(applicationContext) }
            ).apply {
                start()
            }

            // 6. Start ATP HTTP Server (Port 8000)
            httpServer = AtpHttpServer(
                httpPort = 8000,
                tcpPort = 9000,
                context = applicationContext,
                storageDir = atpStorageDir,
                tcpActiveConnectionsProvider = {
                    tcpServer?.activeConnectionsCount ?: 0
                }
            ).apply {
                start()
            }

            val ip = AtpHttpServer.getLocalIpAddress()
            _serverIp.value = ip
            _isServerRunning.value = true

            // The hosting phone is a normal participant: register its own
            // presence immediately so counts include it from the start.
            registerSelfPresence(ip)
            val initialActive = AtpApplication.database.getActiveDeviceCount()
            _activeDevices.value = initialActive

            // 7. Update notification with real IP (or no-LAN warning)
            updateNotification(ip, initialActive, 0)

            // 8. Monitoring loop: self-presence heartbeat, active-device
            // count, LAN address changes, notification updates.
            monitorJob = serviceScope.launch {
                var lastNotifiedIp: String? = ip
                var lastNotifiedActive = initialActive
                var lastNotifiedTransferring = 0
                var knownPendingIds: Set<String> =
                    pendingPairingDeviceIds()
                _pendingPairing.value = knownPendingIds.size
                while (isActive && _isServerRunning.value) {
                    val currentIp = AtpHttpServer.getLocalIpAddress()
                    if (currentIp != _serverIp.value) {
                        _serverIp.value = currentIp
                    }

                    // Refresh own heartbeat (also picks up name changes).
                    registerSelfPresence(currentIp)

                    val activeCount = AtpApplication.database.getActiveDeviceCount()
                    _activeDevices.value = activeCount
                    val transferring = tcpServer?.activeConnectionsCount ?: 0
                    _transferringNow.value = transferring

                    // New pairing requests get their own alert so the
                    // host can approve without watching the Host tab.
                    val pendingIds = pendingPairingDeviceIds()
                    _pendingPairing.value = pendingIds.size
                    val newPending = pendingIds - knownPendingIds
                    if (newPending.isNotEmpty()) {
                        notifyPendingPairing(pendingIds.size)
                    } else if (pendingIds.isEmpty() && knownPendingIds.isNotEmpty()) {
                        cancelPairingNotification()
                    }
                    knownPendingIds = pendingIds

                    if (currentIp != lastNotifiedIp ||
                        activeCount != lastNotifiedActive ||
                        transferring != lastNotifiedTransferring
                    ) {
                        lastNotifiedIp = currentIp
                        lastNotifiedActive = activeCount
                        lastNotifiedTransferring = transferring
                        updateNotification(currentIp, activeCount, transferring)
                    }
                    delay(3000)
                }
            }

            if (ip != null) {
                Log.i(TAG, "ATP Hosting successfully active on http://$ip:8000 (TCP :9000)")
            } else {
                Log.w(TAG, "ATP Hosting started without a LAN address (not on Wi-Fi/hotspot); " +
                    "servers are up locally and will become reachable when Wi-Fi connects")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start hosting service: ${e.message}", e)
            stopHosting()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun registerSelfPresence(ip: String?) {
        try {
            AtpApplication.database.syncHostIdentity()
            AtpApplication.database.recordHeartbeat(
                deviceId = DeviceIdentity.getDeviceId(applicationContext),
                deviceName = DeviceIdentity.getDeviceName(applicationContext),
                deviceType = "mobile",
                clientIp = ip ?: "127.0.0.1"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error registering self presence: ${e.message}")
        }
    }

    private fun stopHosting() {
        monitorJob?.cancel()
        monitorJob = null

        try {
            tcpServer?.stop()
            tcpServer = null
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping TCP server: ${e.message}")
        }

        try {
            httpServer?.stop()
            httpServer = null
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping HTTP server: ${e.message}")
        }

        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing WakeLock: ${e.message}")
        }

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
            wifiLock = null
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing WifiLock: ${e.message}")
        }

        // Leave presence immediately instead of lingering until expiry.
        try {
            AtpApplication.database.removeDevice(DeviceIdentity.getDeviceId(applicationContext))
        } catch (e: Exception) {
            Log.e(TAG, "Error removing self presence: ${e.message}")
        }

        _isServerRunning.value = false
        _activeDevices.value = 0
        _transferringNow.value = 0
        _pendingPairing.value = 0
        cancelPairingNotification()
        Log.i(TAG, "ATP Hosting Service fully shut down")
    }

    private fun pendingPairingDeviceIds(): Set<String> = try {
        AtpApplication.database.listPairedDevices()
            .filter { it.status == "pending" }
            .map { it.deviceId }
            .toSet()
    } catch (e: Exception) {
        Log.e(TAG, "Error reading pairing requests: ${e.message}")
        emptySet()
    }

    private fun notifyPendingPairing(pendingCount: Int) {
        try {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("tab", "host")
            }
            val openPendingIntent = PendingIntent.getActivity(
                this,
                2,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        PendingIntent.FLAG_IMMUTABLE
                    } else {
                        0
                    })
            )
            val notification = NotificationCompat.Builder(
                this, AtpApplication.PAIRING_CHANNEL_ID
            )
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.notification_pairing_title))
                .setContentText(
                    if (pendingCount == 1) {
                        "1 device is waiting for approval — tap to review"
                    } else {
                        "$pendingCount devices are waiting for approval — tap to review"
                    }
                )
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_SOCIAL)
                .setAutoCancel(true)
                .setContentIntent(openPendingIntent)
                .build()
            val notificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            notificationManager.notify(PAIRING_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Error posting pairing notification: ${e.message}")
        }
    }

    private fun cancelPairingNotification() {
        try {
            val notificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            notificationManager.cancel(PAIRING_NOTIFICATION_ID)
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun buildNotification(ip: String?, activeDevices: Int, transferringNow: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("tab", "host")
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val stopIntent = Intent(this, AtpHostingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val addressText = if (ip != null) {
            "http://$ip:8000"
        } else {
            "No Wi-Fi/LAN — connect to Wi-Fi or enable hotspot"
        }
        val contentText = "$addressText • Active devices: $activeDevices"

        return NotificationCompat.Builder(this, AtpApplication.CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notification_server_running))
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "Hosting ATP Node at $addressText\n" +
                    "TCP transfer port: 9000\n" +
                    "Active devices: $activeDevices" +
                    if (transferringNow > 0) "\nTransferring now: $transferringNow" else ""
            ))
            .setOngoing(true)
            .setContentIntent(openPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.action_stop), stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(ip: String?, activeDevices: Int, transferringNow: Int) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.notify(NOTIFICATION_ID, buildNotification(ip, activeDevices, transferringNow))
    }

    override fun onDestroy() {
        stopHosting()
        super.onDestroy()
    }
}
