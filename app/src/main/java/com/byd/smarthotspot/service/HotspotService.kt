package com.byd.smarthotspot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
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
import kotlinx.coroutines.withTimeoutOrNull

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
        val target = !HotspotStore.state.value.isBluetoothOn
        // Instant optimistic feedback
        HotspotStore.update {
            it.copy(
                isBluetoothOn = target,
                lastStatusMessage = if (target) "กำลังเปิดบลูทูธ..." else "กำลังปิดบลูทูธ..."
            )
        }
        scope.launch {
            val (_, msg) = AdbHotspotBridge.toggleBluetooth(this@HotspotService, target)
            HotspotStore.update { it.copy(lastStatusMessage = msg) }
        }
    }

    private fun performToggleWifi() {
        val target = !HotspotStore.state.value.isSystemWifiOn
        HotspotStore.update {
            it.copy(
                isSystemWifiOn = target,
                lastStatusMessage = if (target) "กำลังเปิด Wi-Fi..." else "กำลังปิด Wi-Fi..."
            )
        }
        scope.launch {
            val (_, msg) = AdbHotspotBridge.toggleSystemWifi(this@HotspotService, target)
            HotspotStore.update { it.copy(lastStatusMessage = msg) }
        }
    }

    private fun performToggleHotspot() {
        val current = HotspotStore.state.value
        if (current.isTogglingHotspot) return
        val targetOn = !current.isHotspotOn

        // Instant UI feedback so touch feels snappy
        HotspotStore.update {
            it.copy(
                isTogglingHotspot = true,
                lastStatusMessage = if (targetOn) {
                    "กำลังเปิด ${current.hotspotMode.label}..."
                } else {
                    "กำลังปิด ${current.hotspotMode.label}..."
                }
            )
        }

        scope.launch {
            try {
                if (current.hotspotMode == HotspotMode.WIFI_DIRECT) {
                    toggleWifiDirectHotspot(current, targetOn)
                } else {
                    toggleStandardHotspot(current, targetOn)
                }
            } finally {
                HotspotStore.update { it.copy(isTogglingHotspot = false) }
                updateNotification()
            }
        }
    }

    private suspend fun waitUntilWifiEnabled(maxWaitMs: Long = 4000L): Boolean {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            if (wm.isWifiEnabled) return true
            delay(250L)
        }
        return wm.isWifiEnabled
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

            HotspotStore.update { it.copy(lastStatusMessage = "กำลังเตรียม Wi-Fi และ Location ของรถ...") }

            // Ensure Wi-Fi + Location are enabled before WifiP2pManager.createGroup()
            if (AdbHotspotBridge.isConnected()) {
                AdbHotspotBridge.prepareForWifiDirect(this@HotspotService)
            } else {
                runCatching {
                    @Suppress("DEPRECATION")
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    @Suppress("DEPRECATION")
                    if (wm != null && !wm.isWifiEnabled) wm.isWifiEnabled = true
                }
            }

            val wifiReady = waitUntilWifiEnabled(4000L)
            HotspotStore.update { it.copy(isSystemWifiOn = wifiReady) }
            if (wifiReady) {
                // Give wpa_supplicant & p2p subsystem time to initialize after Wi-Fi turns on
                delay(550L)
            }

            HotspotStore.update { it.copy(lastStatusMessage = "กำลังสร้างจุดปล่อยสัญญาณ Wi-Fi Direct...") }

            val deferred = CompletableDeferred<DirectGroupResult>()
            WifiDirectHotspotManager.startDirectGroup(
                context = this@HotspotService,
                desiredSsid = current.ssid,
                desiredPassword = passToUse,
                band = current.band
            ) { res ->
                if (!deferred.isCompleted) deferred.complete(res)
            }

            val res = withTimeoutOrNull(8000L) { deferred.await() } ?: DirectGroupResult(
                success = false,
                message = "หมดเวลารอ Wi-Fi Direct — ลองกดเปิดอีกครั้ง",
                errorDetail = "startDirectGroup timeout (8s)"
            )

            if (res.success) {
                var p2pIface = res.ifaceName
                if (p2pIface.isBlank() && AdbHotspotBridge.isConnected()) {
                    delay(350L)
                    p2pIface = AdbHotspotBridge.findP2pInterface(this@HotspotService).orEmpty()
                }

                var tetherNote = ""
                if (p2pIface.isNotBlank() && AdbHotspotBridge.isConnected()) {
                    val (tOk, tOut) = AdbHotspotBridge.tetherInterface(this@HotspotService, p2pIface, true)
                    tetherNote = if (tOk) " • ผูกเน็ตซิม ($p2pIface) สำเร็จ" else " • $tOut"
                }

                lastRxBytes = -1L
                lastTxBytes = -1L
                HotspotStore.updateTelemetry { it.copy(remainingSeconds = current.autoOffMinutes * 60) }
                HotspotStore.update {
                    it.copy(
                        isHotspotOn = true,
                        isAdbConnected = AdbHotspotBridge.isConnected(),
                        oneTimePassword = if (it.shareMode == ShareMode.ONE_TIME) passToUse else it.oneTimePassword,
                        liveDirectSsid = res.networkName,
                        liveDirectPassword = res.passphrase.ifBlank { passToUse },
                        p2pInterface = p2pIface,
                        lastDirectError = "${res.errorDetail}$tetherNote",
                        lastStatusMessage = "พร้อมสแกน QR (${res.networkName})$tetherNote",
                        adbLog = "Wi-Fi Direct: ${res.networkName} ($p2pIface)$tetherNote"
                    )
                }
            } else {
                HotspotStore.update {
                    it.copy(
                        isHotspotOn = false,
                        liveDirectSsid = "",
                        liveDirectPassword = "",
                        p2pInterface = "",
                        lastDirectError = res.errorDetail,
                        lastStatusMessage = res.message,
                        adbLog = "${res.message}\n(${res.errorDetail})"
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
            withTimeoutOrNull(3000L) { done.await() }
            lastRxBytes = -1L
            lastTxBytes = -1L
            HotspotStore.updateTelemetry {
                it.copy(
                    remainingSeconds = current.autoOffMinutes * 60,
                    downloadBytesPerSec = 0L,
                    uploadBytesPerSec = 0L
                )
            }
            HotspotStore.update {
                it.copy(
                    isHotspotOn = false,
                    liveDirectSsid = "",
                    liveDirectPassword = "",
                    p2pInterface = "",
                    clients = emptyList(),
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
        HotspotStore.updateTelemetry {
            it.copy(
                remainingSeconds = current.autoOffMinutes * 60,
                downloadBytesPerSec = if (!targetOn) 0L else it.downloadBytesPerSec,
                uploadBytesPerSec = if (!targetOn) 0L else it.uploadBytesPerSec
            )
        }
        HotspotStore.update {
            it.copy(
                isAdbConnected = AdbHotspotBridge.isConnected(),
                isHotspotOn = if (usedPrivileged) targetOn else it.isHotspotOn,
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

                // Local Android API radio sync every 5s (zero ADB traffic!)
                if (tickCounter % 5 == 0) {
                    val (btOn, wifiOn) = AdbHotspotBridge.queryLocalRadioStates(this@HotspotService)
                    if (btOn != s.isBluetoothOn || wifiOn != s.isSystemWifiOn) {
                        HotspotStore.update { it.copy(isBluetoothOn = btOn, isSystemWifiOn = wifiOn) }
                    }
                }

                if (!s.isHotspotOn || s.isTogglingHotspot) continue

                // Read live Download/Upload speed locally every 2s (zero ADB lag); ADB fallback only every 6s if needed
                if (tickCounter % 2 == 0) {
                    val activeIface = if (s.hotspotMode == HotspotMode.WIFI_DIRECT) {
                        s.p2pInterface
                    } else {
                        "wlan0"
                    }
                    if (activeIface.isNotBlank()) {
                        val sample = AdbHotspotBridge.readInterfaceRxTxFast(
                            context = this@HotspotService,
                            iface = activeIface,
                            allowAdbFallback = (tickCounter % 6 == 0)
                        )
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
                                    persist = (tickCounter % 16 == 0)
                                )
                            }
                            lastRxBytes = rx
                            lastTxBytes = tx
                            lastSampleMs = now
                        }
                    }
                }

                // Poll real ARP clients every 15s (reduced frequency to avoid ADB contention)
                if (tickCounter % 15 == 0 && s.isAdbConnected) {
                    val found = AdbHotspotBridge.getConnectedClients(this@HotspotService)
                    if (found != s.clients) {
                        HotspotStore.update { it.copy(clients = found) }
                    }
                    if (found.isNotEmpty()) {
                        HotspotStore.updateTelemetry { it.copy(remainingSeconds = s.autoOffMinutes * 60) }
                    }
                }

                val latest = HotspotStore.state.value
                val tel = HotspotStore.telemetry.value
                if (latest.clients.isEmpty()) {
                    val nextSec = (tel.remainingSeconds - 1).coerceAtLeast(0)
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
                            HotspotStore.updateTelemetry { it.copy(remainingSeconds = latest.autoOffMinutes * 60) }
                            HotspotStore.update {
                                it.copy(lastStatusMessage = "ครบ ${it.autoOffMinutes} นาทีแล้ว — กรุณากดปิด Hotspot")
                            }
                        }
                    } else {
                        HotspotStore.updateTelemetry { it.copy(remainingSeconds = nextSec) }
                    }
                }
                if (tickCounter % 10 == 0) {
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
        val t = HotspotStore.telemetry.value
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
        val mm = t.remainingSeconds / 60
        val ss = t.remainingSeconds % 60
        val content = if (s.isHotspotOn) {
            "${s.hotspotMode.label} • ↓${formatSpeed(t.downloadBytesPerSec)} • ${s.clients.size} เครื่อง • ${String.format("%02d:%02d", mm, ss)}"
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
