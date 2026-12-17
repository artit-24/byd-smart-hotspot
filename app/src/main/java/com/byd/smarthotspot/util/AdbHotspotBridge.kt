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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object AdbHotspotBridge {

    private const val TRAFFIC_MONITOR_PKG = "com.byd.trafficmonitor"

    @Volatile
    private var cachedDadb: Dadb? = null
    @Volatile
    private var cachedPort: Int = -1

    fun disconnect() {
        val old = cachedDadb
        cachedDadb = null
        cachedPort = -1
        if (old != null) {
            Thread { runCatching { old.close() } }.start()
        }
    }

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

    private fun getApkPath(context: Context): String? {
        val (_, pathRaw) = runAdbShell(context, "pm path ${context.packageName}")
        return pathRaw.lineSequence()
            .firstOrNull { it.startsWith("package:") }
            ?.removePrefix("package:")
            ?.trim()
    }

    fun connectLocalAdb(
        context: Context,
        port: Int = HotspotStore.state.value.adbPort,
        onStep: ((String) -> Unit)? = null
    ): Pair<Boolean, String> {
        onStep?.invoke("[1/4] ปิดการเชื่อมต่อเดิม...")
        disconnect()

        onStep?.invoke("[2/4] ตรวจสอบพอร์ต Local ADB ...")
        if (!isPortOpen("127.0.0.1", port, 1500)) {
            return false to "ไม่พบพอร์ต Local ADB เปิดอยู่ในระบบรถ"
        }

        onStep?.invoke("[3/4] เชื่อมต่อ Local ADB...\n(หากมีป๊อบอัพ Allow ให้กด OK บนจอรถ)")
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<Pair<Boolean, String>> {
            runCatching {
                val keyPair = getOrCreateKeyPair(context)
                val dadb = Dadb.create("127.0.0.1", port, keyPair)
                onStep?.invoke("[4/4] ยืนยันสิทธิ์และตั้งค่าเริ่มต้น...")
                val idRes = dadb.shell("id")
                cachedDadb = dadb
                cachedPort = port

                // Auto-grant floating overlay, location (for Wi-Fi Direct), and tether flags
                runCatching {
                    dadb.shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
                    dadb.shell("pm grant ${context.packageName} android.permission.ACCESS_FINE_LOCATION")
                    dadb.shell("pm grant ${context.packageName} android.permission.ACCESS_COARSE_LOCATION")
                    dadb.shell("settings put global tether_dun_required 0")
                    dadb.shell("settings put global tether_offload_disabled 1")
                }

                val tmDisabled = checkTrafficMonitorDisabled(context)
                val (btOn, wifiOn) = queryRadioStates(context)
                HotspotStore.update {
                    it.copy(
                        isTrafficMonitorDisabled = tmDisabled,
                        isBluetoothOn = btOn,
                        isSystemWifiOn = wifiOn
                    )
                }

                true to buildString {
                    appendLine("✅ เชื่อมต่อ Local ADB สำเร็จ")
                    appendLine(idRes.output.trim())
                    appendLine("• เปิดสิทธิ์วิดเจ็ตลอย + Wi-Fi Direct + dun=0 แล้ว")
                    append("• BYD TrafficMonitor: " + if (tmDisabled) "ปิดอยู่ (ปลดล็อกแล้ว)" else "ทำงานอยู่ (ค่าเดิม)")
                }.trim()
            }.getOrElse { e ->
                false to "เชื่อมต่อ ADB ไม่สำเร็จ: ${e.javaClass.simpleName} - ${e.message ?: "โปรดกด Allow บนจอรถแล้วลองอีกครั้ง"}"
            }
        }

        return try {
            future.get(10, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            disconnect()
            false to "หมดเวลารอตอบกลับ (10 วินาที) — กรุณากด Allow บนจอรถ แล้วลองกดเชื่อมต่อใหม่อีกครั้ง"
        } catch (e: Exception) {
            disconnect()
            false to "เชื่อมต่อ ADB ผิดพลาด: ${e.javaClass.simpleName} - ${e.message}"
        } finally {
            executor.shutdownNow()
        }
    }

    fun checkTrafficMonitorDisabled(context: Context): Boolean {
        if (cachedDadb == null) return HotspotStore.state.value.isTrafficMonitorDisabled
        val (_, disabledPkgs) = runAdbShell(context, "pm list packages -d")
        return disabledPkgs.contains(TRAFFIC_MONITOR_PKG)
    }

    fun queryRadioStates(context: Context): Pair<Boolean, Boolean> {
        if (cachedDadb == null) {
            val s = HotspotStore.state.value
            return s.isBluetoothOn to s.isSystemWifiOn
        }
        val (_, btRaw) = runAdbShell(context, "settings get global bluetooth_on")
        val (_, wifiRaw) = runAdbShell(context, "settings get global wifi_on")
        return (btRaw.trim() == "1") to (wifiRaw.trim() == "1")
    }

    fun toggleBluetooth(context: Context, enable: Boolean): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return false to connMsg
        val action = if (enable) "enable" else "disable"
        val (cmdOk, out) = runAdbShell(context, "svc bluetooth $action")
        val (btNow, wifiNow) = queryRadioStates(context)
        HotspotStore.update { it.copy(isBluetoothOn = if (cmdOk) enable else btNow, isSystemWifiOn = wifiNow) }
        return cmdOk to if (enable) "เปิดบลูทูธแล้ว" else "ปิดบลูทูธแล้ว"
    }

    fun toggleSystemWifi(context: Context, enable: Boolean): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return false to connMsg
        val action = if (enable) "enable" else "disable"
        val (cmdOk, _) = runAdbShell(context, "svc wifi $action")
        val (btNow, wifiNow) = queryRadioStates(context)
        HotspotStore.update { it.copy(isBluetoothOn = btNow, isSystemWifiOn = if (cmdOk) enable else wifiNow) }
        return cmdOk to if (enable) "เปิด Wi-Fi ของรถแล้ว" else "ปิด Wi-Fi ของรถแล้ว"
    }

    fun findP2pInterface(context: Context): String? {
        if (cachedDadb == null) return null
        val (ok, out) = runAdbShell(context, "ip -o link show | grep -o 'p2p-[^:@ ]*' | head -n 1")
        if (!ok) return null
        return out.trim().takeIf { it.startsWith("p2p-") }
    }

    fun tetherInterface(context: Context, iface: String, enable: Boolean): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return false to connMsg
        if (enable) {
            runAdbShell(context, "svc data enable")
            runAdbShell(context, "settings put global tether_dun_required 0")
            runAdbShell(context, "settings put global tether_offload_disabled 1")
        }
        val apkPath = getApkPath(context) ?: return false to "ไม่พบพาธ APK"
        val action = if (enable) "tether" else "untether"
        val (cmdOk, out) = runAdbShell(
            context,
            "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner $action '$iface'"
        )
        return (cmdOk && out.contains("OK:")) to out
    }

    /**
     * Reads rxBytes and txBytes for the given interface from /proc/net/dev.
     * Note: From a connected phone's perspective, car txBytes = phone Download, car rxBytes = phone Upload.
     */
    fun readInterfaceRxTx(context: Context, iface: String): Pair<Long, Long>? {
        if (cachedDadb == null || iface.isBlank()) return null
        val (ok, out) = runAdbShell(context, "grep '$iface:' /proc/net/dev")
        if (!ok || !out.contains(":")) return null
        val afterColon = out.substringAfter(":").trim()
        val cols = afterColon.split(Regex("\\s+"))
        val rx = cols.getOrNull(0)?.toLongOrNull() ?: return null
        val tx = cols.getOrNull(8)?.toLongOrNull() ?: return null
        return rx to tx
    }

    fun setTrafficMonitorUnlocked(context: Context, unlock: Boolean): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return false to connMsg

        return if (unlock) {
            val (pmOk, pmOut) = runAdbShell(context, "pm disable-user --user 0 $TRAFFIC_MONITOR_PKG 2>&1")
            runAdbShell(context, "settings put global private_dns_mode off")
            runAdbShell(context, "settings put global tether_dun_required 0")
            runAdbShell(context, "settings put global tether_offload_disabled 1")

            val disabledNow = checkTrafficMonitorDisabled(context)
            HotspotStore.update { it.copy(isTrafficMonitorDisabled = disabledNow) }

            if (disabledNow || pmOk) {
                true to "✅ ปิด BYD TrafficMonitor + private_dns_mode=off แล้ว\n($pmOut)"
            } else {
                false to "ปิด BYD TrafficMonitor ไม่สำเร็จ: $pmOut"
            }
        } else {
            val (pmOk, pmOut) = runAdbShell(context, "pm enable $TRAFFIC_MONITOR_PKG 2>&1")
            val disabledNow = checkTrafficMonitorDisabled(context)
            HotspotStore.update { it.copy(isTrafficMonitorDisabled = disabledNow) }
            if (!disabledNow || pmOk) {
                true to "✅ เปิดคืน BYD TrafficMonitor เป็นค่าเดิมเรียบร้อยแล้ว\n($pmOut)"
            } else {
                false to "เปิดคืน BYD TrafficMonitor ไม่สำเร็จ: $pmOut"
            }
        }
    }

    fun applyHotspotConfig(
        context: Context,
        ssid: String,
        password: String,
        band: WifiBand
    ): Pair<Boolean, String> {
        if (cachedDadb == null) {
            return false to "บันทึกชื่อ/รหัสลงแอปแล้ว"
        }
        val apkPath = getApkPath(context) ?: return false to "บันทึกชื่อ/รหัสลงแอปแล้ว"
        val safeSsid = ssid.replace("'", "").trim()
        val safePass = password.replace("'", "").trim()
        val bandArg = if (band == WifiBand.BAND_5) "5" else "2"
        val cmd = "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner config '$safeSsid' '$safePass' $bandArg"
        val (ok, out) = runAdbShell(context, cmd)
        return if (ok && out.contains("OK:")) {
            true to "อัปเดตชื่อ '$safeSsid' และรหัสผ่านไปยังระบบรถสำเร็จ ✅"
        } else {
            false to "บันทึกชื่อ '$safeSsid' ลงแอปแล้ว (โหมด Wi-Fi Direct จะใช้ชื่อ/รหัสนี้ทันทีตอนกดเปิด)"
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
            disconnect()
            false to "รันคำสั่งไม่สำเร็จ: ${e.message}"
        }
    }

    fun runDiagnostics(context: Context): String {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return connMsg

        val (_, idOut) = runAdbShell(context, "id")
        val (_, simData) = runAdbShell(context, "settings get global mobile_data")
        val (_, wifiOn) = runAdbShell(context, "settings get global wifi_on")
        val (_, btOn) = runAdbShell(context, "settings get global bluetooth_on")
        val (_, dun) = runAdbShell(context, "settings get global tether_dun_required")
        val (_, offload) = runAdbShell(context, "settings get global tether_offload_disabled")
        val (_, ipFwd) = runAdbShell(context, "cat /proc/sys/net/ipv4/ip_forward")
        val (pingOk, _) = runAdbShell(context, "ping -c 1 -W 2 8.8.8.8")
        val (_, p2pIp) = runAdbShell(context, "ip addr show | grep -A 3 'p2p-' | head -n 12")
        val (_, wlanIp) = runAdbShell(context, "ip addr show wlan0 | grep 'inet '")
        val (_, tetherInfo) = runAdbShell(
            context,
            "dumpsys connectivity | grep -i -E 'TetheredState|p2p-|Upstream wanted|Current upstream|lastError' | grep -v 'getForwardedStats' | head -n 16"
        )
        val (_, neighAll) = runAdbShell(context, "ip neigh show | grep -E '192\\.168\\.(43|49)\\.'")
        val (_, netDev) = runAdbShell(context, "grep -E 'p2p-|wlan0|rmnet_data0' /proc/net/dev")

        return buildString {
            appendLine("=== BYD Smart Hotspot Wi-Fi Direct Diagnostics ===")
            appendLine("ADB: $idOut")
            appendLine("data=$simData | wifi=$wifiOn | bt=$btOn | dun=$dun | offload_dis=$offload | fwd=$ipFwd | ping=" + (if (pingOk) "OK" else "FAIL"))
            appendLine("\n--- p2p Interface ---")
            appendLine(p2pIp.ifEmpty { "none" })
            appendLine("wlan0: " + wlanIp.ifEmpty { "none" })
            appendLine("\n--- Tethering ---")
            appendLine(tetherInfo)
            appendLine("\n--- NetDev (rx/tx) ---")
            appendLine(netDev)
            appendLine("\n--- Connected Neigh (43/49) ---")
            appendLine(neighAll.ifEmpty { "none" })
        }.trim()
    }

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

        if (enable) {
            runAdbShell(context, "svc wifi disable")
            runAdbShell(context, "svc data enable")
            runAdbShell(context, "settings put global tether_dun_required 0")
            runAdbShell(context, "settings put global tether_offload_disabled 1")
        }

        val apkPath = getApkPath(context)
        if (!apkPath.isNullOrEmpty()) {
            val action = if (enable) "start" else "stop"
            val cmd = "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner $action"
            val (tetherOk, tetherOut) = runAdbShell(context, cmd)
            if (tetherOk && tetherOut.contains("OK:")) {
                val label = if (enable) {
                    "เปิดแชร์เน็ตซิมเป็น Wi-Fi สำเร็จ"
                } else {
                    "ปิด Wi-Fi Hotspot สำเร็จ"
                }
                return true to label
            } else {
                return false to "สั่ง TetherRunner ไม่ผ่าน: $tetherOut"
            }
        }

        return false to "ไม่พบพาธ APK สำหรับรัน TetherRunner"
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
                if (ip.startsWith("192.168.49.") || ip.startsWith("192.168.43.") || ip.startsWith("192.168.")) {
                    val llIdx = parts.indexOf("lladdr")
                    val mac = if (llIdx != -1 && llIdx + 1 < parts.size) parts[llIdx + 1] else "unknown"
                    clients.add(
                        ConnectedClient(
                            macOrId = mac,
                            ip = ip,
                            deviceName = "อุปกรณ์ที่เชื่อมต่อ #${clients.size + 1}"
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
}
