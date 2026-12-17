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
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.ShareMode
import com.byd.smarthotspot.model.generateOneTimePassword
import com.byd.smarthotspot.util.AdbHotspotBridge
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

    companion object {
        const val CHANNEL_ID = "byd_hotspot_channel"
        const val NOTIF_ID = 1001
        const val ACTION_START_SERVICE = "com.byd.smarthotspot.START_SERVICE"
        const val ACTION_TOGGLE_HOTSPOT = "com.byd.smarthotspot.TOGGLE_HOTSPOT"
        const val ACTION_STOP_SERVICE = "com.byd.smarthotspot.STOP_SERVICE"

        fun start(context: Context) {
            val intent = Intent(context, HotspotService::class.java).apply {
                action = ACTION_START_SERVICE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun toggleHotspot(context: Context) {
            val intent = Intent(context, HotspotService::class.java).apply {
                action = ACTION_TOGGLE_HOTSPOT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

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
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        updateNotification()
        return START_STICKY
    }

    private fun performToggleHotspot() {
        scope.launch {
            val current = HotspotStore.state.value
            val targetOn = !current.isHotspotOn

            val allowOneTime = current.shareMode == ShareMode.ONE_TIME && current.canWriteApConfig
            val passToUse = if (targetOn && allowOneTime) {
                generateOneTimePassword()
            } else {
                current.activePassword
            }

            val (usedPrivileged, msg) = AdbHotspotBridge.setHotspotEnabled(
                context = this@HotspotService,
                enable = targetOn,
                band = current.band,
                ssid = current.ssid,
                password = passToUse
            )

            HotspotStore.update {
                it.copy(
                    isAdbConnected = AdbHotspotBridge.isConnected(),
                    isHotspotOn = if (usedPrivileged) targetOn else it.isHotspotOn,
                    oneTimePassword = if (targetOn && allowOneTime && it.canWriteApConfig) passToUse else it.oneTimePassword,
                    remainingSeconds = it.autoOffMinutes * 60,
                    clients = if (!targetOn && usedPrivileged) emptyList() else it.clients,
                    lastStatusMessage = msg,
                    adbLog = msg
                )
            }

            if (!usedPrivileged) {
                AdbHotspotBridge.openSystemHotspotSettings(this@HotspotService)
            }
            updateNotification()
        }
    }

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var tickCounter = 0
            while (isActive) {
                delay(1000L)
                val s = HotspotStore.state.value
                if (!s.isHotspotOn) continue

                tickCounter++
                // Poll real ARP clients every 15s when ADB/privileged access exists
                if (tickCounter % 15 == 0 && s.isAdbConnected) {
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
                        if (latest.isAdbConnected) {
                            AdbHotspotBridge.setHotspotEnabled(
                                context = this@HotspotService,
                                enable = false,
                                band = latest.band,
                                ssid = latest.ssid,
                                password = latest.activePassword
                            )
                            HotspotStore.update {
                                val canRotate = it.shareMode == ShareMode.ONE_TIME && it.canWriteApConfig
                                it.copy(
                                    isHotspotOn = false,
                                    remainingSeconds = it.autoOffMinutes * 60,
                                    oneTimePassword = if (canRotate) generateOneTimePassword() else it.oneTimePassword,
                                    lastStatusMessage = "ไม่มีการเชื่อมต่อครบ ${it.autoOffMinutes} นาที — ปิดอัตโนมัติแล้ว"
                                )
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
                description = "คงการทำงาน Hotspot และตัวจับเวลา 10 นาทีในพื้นหลัง"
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
            "ปล่อย ${s.band.label} • ${s.clients.size} เครื่อง • ตัดใน ${String.format("%02d:%02d", mm, ss)}"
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
