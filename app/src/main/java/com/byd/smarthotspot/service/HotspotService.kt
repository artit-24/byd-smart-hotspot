package com.byd.smarthotspot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.byd.smarthotspot.MainActivity
import com.byd.smarthotspot.model.HotspotMode
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.ShareMode
import com.byd.smarthotspot.model.formatSpeed
import com.byd.smarthotspot.model.generateOneTimePassword
import com.byd.smarthotspot.util.AdbHotspotBridge
import com.byd.smarthotspot.util.DirectGroupResult
import com.byd.smarthotspot.util.WifiDirectHotspotManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class HotspotService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var lastRxBytes: Long = -1L
    private var lastTxBytes: Long = -1L
    private var lastSampleMs: Long = 0L

    companion object {
        const val CHANNEL_ID = "byd_hotspot_channel"
        const val NOTIF_ID = 1001
        const val ACTION_START_SERVICE = "com.byd.smarthotspot.START_SERVICE"
        const val ACTION_TOGGLE_HOTSPOT = "com.byd.smarthotspot.TOGGLE_HOTSPOT"
        const val ACTION_TOGGLE_BT = "com.byd.smarthotspot.TOGGLE_BT"
        const val ACTION_TOGGLE_WIFI = "com.byd.smarthotspot.TOGGLE_WIFI"
        const val ACTION_RESET_USAGE = "com.byd.smarthotspot.RESET_USAGE"
        const val ACTION_STOP_SERVICE = "com.byd.smarthotspot.STOP_SERVICE"

        private fun sendAction(context: Context, action: String) {
            val intent = Intent(context, HotspotService::class.java).apply {
                this.action = action
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun start(context: Context) = sendAction(context, ACTION_START_SERVICE)
        fun toggleHotspot(context: Context) = sendAction(context, ACTION_TOGGLE_HOTSPOT)
        fun toggleBluetooth(context: Context) = sendAction(context, ACTION_TOGGLE_BT)
        fun toggleSystemWifi(context: Context) = sendAction(context, ACTION_TOGGLE_WIFI)
        fun resetUsage(context: Context) = sendAction(context, ACTION_RESET_USAGE)

        fun stop(context: Context) {
            context.stopService(Intent(context, HotspotService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        HotspotStore.load(this)
        createChannel()
        startForeground(NOTIF_ID, buildNotification())
        startMonitorLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_HOTSPOT -> performToggleHotspot()
            ACTION_TOGGLE_BT -> performToggleBluetooth()
            ACTION_TOGGLE_WIFI -> performToggleWifi()
            ACTION_RESET_USAGE -> {
                lastRxBytes = -1L
                lastTxBytes = -1L
                HotspotStore.resetDataUsage(this)
            }
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        updateNotification()
        return START_STICKY
    }

    private fun performToggleBluetooth() {
        scope.launch {
            val target = !HotspotStore.state.value.isBluetoothOn
            val (_, msg) = AdbHotspotBridge.toggleBluetooth(this@HotspotService, target)
            HotspotStore.update { it.copy(lastStatusMessage = msg) }
        }
    }

    private fun performToggleWifi() {
        scope.launch {
            val target = !HotspotStore.state.value.isSystemWifiOn
            val (_, msg) = AdbHotspotBridge.toggleSystemWifi(this@HotspotService, target)
            HotspotStore.update { it.copy(lastStatusMessage = msg) }
        }
    }

    private fun performToggleHotspot() {
        scope.launch {
            val current = HotspotStore.state.value
            val targetOn = !current.isHotspotOn

            if (current.hotspotMode == HotspotMode.WIFI_DIRECT) {
                toggleWifiDirectHotspot(current, targetOn)
            } else {
                toggleStandardHotspot(current, targetOn)
            }
            updateNotification()
        }
    }

    private suspend fun toggleWifiDirectHotspot(
        current: com.byd.smarthotspot.model.HotspotUiState,
        targetOn: Boolean
    ) {
        if (targetOn) {
            val passToUse = if (current.shareMode == ShareMode.ONE_TIME) {
                generateOneTimePassword()
            } else {
                current.persistentPassword
            }

            HotspotStore.update { it.copy(lastStatusMessage = "กำลังเปิด Wi-Fi Direct...") }

            // Wi-Fi must be enabled for WifiP2pManager to create a group
            if (AdbHotspotBridge.isConnected()) {
                AdbHotspotBridge.toggleSystemWifi(this@HotspotService, true)
                delay(700L)
            }

            val deferred = CompletableDeferred<DirectGroupResult>()
            WifiDirectHotspotManager.startDirectGroup(
                context = this@HotspotService,
                desiredSsid = current.ssid,
                desiredPassword = passToUse,
                band = current.band
            ) { res ->
                if (!deferred.isCompleted) deferred.complete(res)
            }

            val res = deferred.await()
            if (res.success) {
                var p2pIface = res.ifaceName
                if (p2pIface.isBlank() && AdbHotspotBridge.isConnected()) {
                    delay(400L)
                    p2pIface = AdbHotspotBridge.findP2pInterface(this@HotspotService).orEmpty()
                }

                var tetherNote = ""
                if (p2pIface.isNotBlank() && AdbHotspotBridge.isConnected()) {
                    val (tOk, tOut) = AdbHotspotBridge.tetherInterface(this@HotspotService, p2pIface, true)
                    tetherNote = if (tOk) " • ผูกเน็ตซิม ($p2pIface) สำเร็จ" else " • $tOut"
                }

                lastRxBytes = -1L
                lastTxBytes = -1L
                HotspotStore.update {
                    it.copy(
                        isHotspotOn = true,
                        isAdbConnected = AdbHotspotBridge.isConnected(),
                        oneTimePassword = if (it.shareMode == ShareMode.ONE_TIME) passToUse else it.oneTimePassword,
                        liveDirectSsid = res.networkName,
                        liveDirectPassword = res.passphrase.ifBlank { passToUse },
                        p2pInterface = p2pIface,
                        remainingSeconds = it.autoOffMinutes * 60,
                        lastStatusMessage = "เปิด Wi-Fi Direct แล้ว$tetherNote",
                        adbLog = "Wi-Fi Direct: ${res.networkName} ($p2pIface)$tetherNote"
                    )
                }
            } else {
                HotspotStore.update {
                    it.copy(
                        isHotspotOn = false,
                        lastStatusMessage = res.message,
                        adbLog = res.message
                    )
                }
            }
        } else {
            val iface = current.p2pInterface
            if (iface.isNotBlank() && AdbHotspotBridge.isConnected()) {
                AdbHotspotBridge.tetherInterface(this@HotspotService, iface, false)
            }
            val done = CompletableDeferred<Boolean>()
            WifiDirectHotspotManager.stopDirectGroup(this@HotspotService) {
                if (!done.isCompleted) done.complete(it)
            }
            done.await()
            lastRxBytes = -1L
            lastTxBytes = -1L
            HotspotStore.update {
                it.copy(
                    isHotspotOn = false,
                    liveDirectSsid = "",
                    liveDirectPassword = "",
                    p2pInterface = "",
                    downloadBytesPerSec = 0L,
                    uploadBytesPerSec = 0L,
                    clients = emptyList(),
                    remainingSeconds = it.autoOffMinutes * 60,
                    lastStatusMessage = "ปิด Wi-Fi Direct แล้ว"
                )
            }
        }
    }

    private fun toggleStandardHotspot(
        current: com.byd.smarthotspot.model.HotspotUiState,
        targetOn: Boolean
    ) {
        val (usedPrivileged, msg) = AdbHotspotBridge.setHotspotEnabled(
            context = this@HotspotService,
            enable = targetOn,
            band = current.band,
            ssid = current.ssid,
            password = current.persistentPassword
        )

        lastRxBytes = -1L
        lastTxBytes = -1L
        HotspotStore.update {
            it.copy(
                isAdbConnected = AdbHotspotBridge.isConnected(),
                isHotspotOn = if (usedPrivileged) targetOn else it.isHotspotOn,
                remainingSeconds = it.autoOffMinutes * 60,
                downloadBytesPerSec = if (!targetOn) 0L else it.downloadBytesPerSec,
                uploadBytesPerSec = if (!targetOn) 0L else it.uploadBytesPerSec,
                clients = if (!targetOn && usedPrivileged) emptyList() else it.clients,
                lastStatusMessage = msg,
                adbLog = msg
            )
        }

        if (!usedPrivileged) {
            AdbHotspotBridge.openSystemHotspotSettings(this@HotspotService)
        }
    }

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var tickCounter = 0
            while (isActive) {
                delay(1000L)
                tickCounter++
                val s = HotspotStore.state.value

                // Sync Bluetooth & Wi-Fi state periodically
                if (tickCounter % 10 == 0 && s.isAdbConnected) {
                    val (btOn, wifiOn) = AdbHotspotBridge.queryRadioStates(this@HotspotService)
                    HotspotStore.update { it.copy(isBluetoothOn = btOn, isSystemWifiOn = wifiOn) }
                }

                if (!s.isHotspotOn) continue

                // Sample live Download/Upload speed & data usage every 2 seconds
                if (tickCounter % 2 == 0 && s.isAdbConnected) {
                    val activeIface = if (s.hotspotMode == HotspotMode.WIFI_DIRECT) {
                        s.p2pInterface.ifBlank {
                            AdbHotspotBridge.findP2pInterface(this@HotspotService).orEmpty()
                        }
                    } else {
                        "wlan0"
                    }
                    if (activeIface.isNotBlank()) {
                        val sample = AdbHotspotBridge.readInterfaceRxTx(this@HotspotService, activeIface)
                        val now = System.currentTimeMillis()
                        if (sample != null) {
                            val (rx, tx) = sample
                            if (lastRxBytes >= 0L && lastTxBytes >= 0L && now > lastSampleMs) {
                                val elapsedSec = ((now - lastSampleMs) / 1000.0).coerceAtLeast(0.5)
                                // Car txBytes = phone download; car rxBytes = phone upload
                                val dDown = (tx - lastTxBytes).coerceAtLeast(0L)
                                val dUp = (rx - lastRxBytes).coerceAtLeast(0L)
                                val downBps = (dDown / elapsedSec).toLong()
                                val upBps = (dUp / elapsedSec).toLong()
                                HotspotStore.recordDataUsage(
                                    context = this@HotspotService,
                                    deltaBytes = dDown + dUp,
                                    downBps = downBps,
                                    upBps = upBps,
                                    persist = (tickCounter % 10 == 0)
                                )
                            }
                            lastRxBytes = rx
                            lastTxBytes = tx
                            lastSampleMs = now
                        }
                    }
                }

                // Poll real ARP clients every 10s
                if (tickCounter % 10 == 0 && s.isAdbConnected) {
                    val found = AdbHotspotBridge.getConnectedClients(this@HotspotService)
                    HotspotStore.update {
                        it.copy(
                            clients = found,
                            remainingSeconds = if (found.isNotEmpty()) it.autoOffMinutes * 60 else it.remainingSeconds
                        )
                    }
                }

                val latest = HotspotStore.state.value
                if (latest.clients.isEmpty()) {
                    val nextSec = (latest.remainingSeconds - 1).coerceAtLeast(0)
                    if (nextSec == 0) {
                        if (latest.hotspotMode == HotspotMode.WIFI_DIRECT) {
                            toggleWifiDirectHotspot(latest, false)
                            HotspotStore.update {
                                it.copy(lastStatusMessage = "ไม่มีการเชื่อมต่อครบ ${it.autoOffMinutes} นาที — ปิดอัตโนมัติแล้ว")
                            }
                        } else if (latest.isAdbConnected) {
                            toggleStandardHotspot(latest, false)
                            HotspotStore.update {
                                it.copy(lastStatusMessage = "ไม่มีการเชื่อมต่อครบ ${it.autoOffMinutes} นาที — ปิดอัตโนมัติแล้ว")
                            }
                        } else {
                            HotspotStore.update {
                                it.copy(
                                    remainingSeconds = it.autoOffMinutes * 60,
                                    lastStatusMessage = "ครบ ${it.autoOffMinutes} นาทีแล้ว — กรุณากดปิด Hotspot"
                                )
                            }
                        }
                    } else {
                        HotspotStore.update { it.copy(remainingSeconds = nextSec) }
                    }
                }
                if (tickCounter % 5 == 0) {
                    updateNotification()
                }
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "BYD Smart Hotspot Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "คงการทำงาน Wi-Fi Direct Hotspot และตัวนับข้อมูลในพื้นหลัง"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val s = HotspotStore.state.value
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, HotspotService::class.java).apply { action = ACTION_TOGGLE_HOTSPOT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val mm = s.remainingSeconds / 60
        val ss = s.remainingSeconds % 60
        val content = if (s.isHotspotOn) {
            "${s.hotspotMode.label} • ↓${formatSpeed(s.downloadBytesPerSec)} • ${s.clients.size} เครื่อง • ${String.format("%02d:%02d", mm, ss)}"
        } else {
            "สแตนด์บายในพื้นหลัง • แตะเพื่อจัดการ Hotspot"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("BYD Smart Hotspot")
            .setContentText(content)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .addAction(
                0,
                if (s.isHotspotOn) "ปิด Hotspot" else "เปิด Hotspot",
                toggleIntent
            )
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
