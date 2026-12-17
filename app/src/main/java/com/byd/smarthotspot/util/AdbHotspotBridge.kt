package com.byd.smarthotspot.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.byd.smarthotspot.model.ConnectedClient
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.WifiBand
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

object AdbHotspotBridge {

    private var cachedDadb: Dadb? = null
    private var cachedPort: Int = -1

    private fun getOrCreateKeyPair(context: Context): AdbKeyPair {
        val priv = File(context.filesDir, "adbkey")
        val pub = File(context.filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) {
            AdbKeyPair.generate(priv, pub)
        }
        return AdbKeyPair.read(priv, pub)
    }

    private fun isPortOpen(host: String, port: Int, timeoutMs: Int = 1500): Boolean {
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Connects to the car's Local ADB daemon on 127.0.0.1:<port>.
     * This triggers the real "Allow ADB debugging?" RSA popup on BYD DiLink 3.0.
     * Must be called from a background thread (Dispatchers.IO).
     */
    fun connectLocalAdb(context: Context, port: Int = HotspotStore.state.value.adbPort): Pair<Boolean, String> {
        if (!isPortOpen("127.0.0.1", port)) {
            cachedDadb = null
            return false to "ไม่พบพอร์ต ADB เปิดอยู่ที่ 127.0.0.1:$port\n(กรุณาเปิด ADB over TCP/IP หรือตรวจสอบพอร์ตของ DiLink 3.0)"
        }

        return runCatching {
            val keyPair = getOrCreateKeyPair(context)
            val dadb = Dadb.create("127.0.0.1", port, keyPair)
            val idRes = dadb.shell("id")
            cachedDadb = dadb
            cachedPort = port
            true to "เชื่อมต่อ ADB สำเร็จ!\n${idRes.output.trim()}"
        }.getOrElse { e ->
            cachedDadb = null
            false to "เชื่อมต่อ ADB ไม่สำเร็จ: ${e.javaClass.simpleName} - ${e.message ?: "โปรดกด Allow บนจอรถแล้วลองอีกครั้ง"}"
        }
    }

    fun isConnected(): Boolean = cachedDadb != null

    fun runAdbShell(context: Context, command: String): Pair<Boolean, String> {
        val port = HotspotStore.state.value.adbPort
        val dadb = if (cachedDadb != null && cachedPort == port) {
            cachedDadb!!
        } else {
            val (ok, msg) = connectLocalAdb(context, port)
            if (!ok) return false to msg
            cachedDadb ?: return false to msg
        }

        return runCatching {
            val res = dadb.shell(command)
            val out = (res.output + res.errorOutput).trim()
            (res.exitCode == 0) to out.ifEmpty { "(ไม่มีข้อความตอบกลับ, exit=${res.exitCode})" }
        }.getOrElse { e ->
            cachedDadb = null
            false to "รันคำสั่งไม่สำเร็จ: ${e.message}"
        }
    }

    /**
     * Runs diagnostics tailored for BYD DiLink 3.0 (Android 10).
     */
    fun runDiagnostics(context: Context): String {
        val (ok, connMsg) = connectLocalAdb(context)
        if (!ok) return connMsg

        val (_, ver) = runAdbShell(context, "getprop ro.build.version.release")
        val (_, model) = runAdbShell(context, "getprop ro.product.model")
        val (_, sdk) = runAdbShell(context, "getprop ro.build.version.sdk")
        val (_, wifiState) = runAdbShell(context, "dumpsys wifi | grep -i -E 'SoftAp|mSoftApState' | head -n 5")
        val (_, arp) = runAdbShell(context, "ip neigh show | head -n 8")

        return buildString {
            appendLine("✅ เชื่อมต่อ Local ADB สำเร็จ")
            appendLine("รุ่น: $model | Android: $ver (SDK $sdk)")
            appendLine("--- SoftAP ---")
            appendLine(wifiState.ifEmpty { "ไม่พบข้อมูล SoftAP" })
            appendLine("--- อุปกรณ์ในวง (ARP) ---")
            appendLine(arp.ifEmpty { "ยังไม่มีอุปกรณ์เชื่อมต่อ" })
        }.trim()
    }

    /**
     * Attempts to start/stop Wi-Fi Hotspot over Local ADB.
     * Supports Android 11+ (`cmd wifi start-softap`) and gracefully falls back on DiLink 3.0 (Android 10).
     */
    fun setHotspotEnabled(
        context: Context,
        enable: Boolean,
        band: WifiBand,
        ssid: String,
        password: String
    ): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) {
            true to "connected"
        } else {
            connectLocalAdb(context)
        }
        if (!ok) return false to connMsg

        val safeSsid = ssid.replace("'", "")
        val safePass = password.replace("'", "")
        val bandArg = if (band == WifiBand.BAND_5) "5" else "2"

        return if (enable) {
            val (cmdOk, cmdOut) = runAdbShell(context, "cmd wifi start-softap '$safeSsid' wpa2 '$safePass' -b $bandArg")
            if (cmdOk && !cmdOut.contains("Unknown command", ignoreCase = true)) {
                true to "เปิด Hotspot ($bandArg GHz) สำเร็จ"
            } else {
                // DiLink 3.0 (Android 10) often doesn't have `cmd wifi start-softap`
                false to "DiLink 3.0 ไม่รองรับคำสั่ง cmd wifi โดยตรง: $cmdOut\n→ กำลังเปิดหน้าตั้งค่า Hotspot ของรถให้แทน"
            }
        } else {
            val (cmdOk, cmdOut) = runAdbShell(context, "cmd wifi stop-softap")
            if (cmdOk && !cmdOut.contains("Unknown command", ignoreCase = true)) {
                true to "ปิด Hotspot เรียบร้อย"
            } else {
                false to "DiLink 3.0 ไม่รองรับคำสั่งปิดอัตโนมัติ: $cmdOut\n→ กำลังเปิดหน้าตั้งค่า Hotspot ของรถให้แทน"
            }
        }
    }

    fun getConnectedClients(context: Context): List<ConnectedClient> {
        if (cachedDadb == null) return emptyList()
        val (ok, output) = runAdbShell(context, "ip neigh show")
        if (!ok || output.isBlank()) return emptyList()

        val clients = mutableListOf<ConnectedClient>()
        output.lineSequence().forEachIndexed { idx, line ->
            if (line.contains("REACHABLE") || line.contains("STALE") || line.contains("DELAY")) {
                val parts = line.trim().split(Regex("\\s+"))
                val ip = parts.firstOrNull() ?: return@forEachIndexed
                if (ip.startsWith("192.168.43.") || ip.startsWith("192.168.")) {
                    val llIdx = parts.indexOf("lladdr")
                    val mac = if (llIdx != -1 && llIdx + 1 < parts.size) parts[llIdx + 1] else "unknown"
                    clients.add(
                        ConnectedClient(
                            macOrId = mac,
                            ip = ip,
                            deviceName = "อุปกรณ์ที่เชื่อมต่อ #${idx + 1}"
                        )
                    )
                }
            }
        }
        return clients
    }

    fun openSystemHotspotSettings(context: Context) {
        val candidates = listOf(
            Intent().apply {
                component = ComponentName(
                    "com.android.settings",
                    "com.android.settings.TetherSettings"
                )
            },
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching { context.startActivity(intent) }.isSuccess
            if (ok) return
        }
    }

    fun openDeveloperSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
