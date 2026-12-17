package com.byd.smarthotspot.util

import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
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
    private val adbLock = Any()

    @Volatile
    private var cachedDadb: Dadb? = null
    @Volatile
    private var cachedPort: Int = -1
    @Volatile
    private var cachedApkPath: String? = null

    fun disconnect() {
        val old: Dadb?
        synchronized(adbLock) {
            old = cachedDadb
            cachedDadb = null
            cachedPort = -1
        }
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

    private fun isPortOpen(host: String, port: Int, timeoutMs: Int = 1200): Boolean {
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            true
        }.getOrDefault(false)
    }

    private fun getApkPath(context: Context): String? {
        cachedApkPath?.let { return it }
        val (_, pathRaw) = runAdbShell(context, "pm path ${context.packageName}")
        val resolved = pathRaw.lineSequence()
            .firstOrNull { it.startsWith("package:") }
            ?.removePrefix("package:")
            ?.trim()
        if (!resolved.isNullOrBlank()) {
            cachedApkPath = resolved
        }
        return resolved
    }

    fun connectLocalAdb(
        context: Context,
        port: Int = HotspotStore.state.value.adbPort,
        onStep: ((String) -> Unit)? = null
    ): Pair<Boolean, String> {
        onStep?.invoke("[1/4] ปิดการเชื่อมต่อเดิม...")
        disconnect()

        onStep?.invoke("[2/4] ตรวจสอบพอร์ต Local ADB ...")
        if (!isPortOpen("127.0.0.1", port, 1200)) {
            return false to "ไม่พบพอร์ต Local ADB เปิดอยู่ในระบบรถ"
        }

        onStep?.invoke("[3/4] เชื่อมต่อ Local ADB...\n(หากมีป๊อบอัพ Allow ให้กด OK บนจอรถ)")
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<Pair<Boolean, String>> {
            runCatching {
                val keyPair = getOrCreateKeyPair(context)
                val dadb = Dadb.create("127.0.0.1", port, keyPair)
                onStep?.invoke("[4/4] ยืนยันสิทธิ์และตั้งค่าเริ่มต้น...")
                val idRes = synchronized(adbLock) {
                    val r = dadb.shell("id")
                    cachedDadb = dadb
                    cachedPort = port
                    r
                }

                // Single batched shell command to avoid slow sequential round-trips
                val pkg = context.packageName
                runAdbShell(
                    context,
                    "appops set $pkg SYSTEM_ALERT_WINDOW allow; " +
                        "pm grant $pkg android.permission.ACCESS_FINE_LOCATION; " +
                        "pm grant $pkg android.permission.ACCESS_COARSE_LOCATION; " +
                        "settings put secure location_mode 3; " +
                        "settings put global tether_dun_required 0; " +
                        "settings put global tether_offload_disabled 1"
                )

                val tmDisabled = checkTrafficMonitorDisabled(context)
                val (btOn, wifiOn) = queryLocalRadioStates(context)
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
                    appendLine("• เปิดสิทธิ์วิดเจ็ตลอย + Location + Wi-Fi Direct + dun=0 แล้ว")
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

    /**
     * Fast local check using Android APIs (zero ADB traffic, zero lag).
     */
    fun queryLocalRadioStates(context: Context): Pair<Boolean, Boolean> {
        val btOn = runCatching {
            @Suppress("DEPRECATION")
            BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
        }.getOrDefault(HotspotStore.state.value.isBluetoothOn)

        val wifiOn = runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.isWifiEnabled == true
        }.getOrDefault(HotspotStore.state.value.isSystemWifiOn)

        return btOn to wifiOn
    }

    /**
     * Fast local /proc/net/dev reader (zero ADB traffic!). Falls back to ADB only if SELinux blocks local read.
     */
    fun readInterfaceRxTxFast(context: Context, iface: String, allowAdbFallback: Boolean = false): Pair<Long, Long>? {
        if (iface.isBlank()) return null
        val local = runCatching {
            val file = File("/proc/net/dev")
            if (!file.canRead()) return@runCatching null
            file.useLines { lines ->
                val target = lines.firstOrNull { it.trimStart().startsWith("$iface:") } ?: return@useLines null
                parseNetDevLine(target)
            }
        }.getOrNull()
        if (local != null) return local

        if (!allowAdbFallback || cachedDadb == null) return null
        val (ok, out) = runAdbShell(context, "grep '$iface:' /proc/net/dev")
        if (!ok || !out.contains(":")) return null
        return parseNetDevLine(out)
    }

    private fun parseNetDevLine(line: String): Pair<Long, Long>? {
        val afterColon = line.substringAfter(":").trim()
        val cols = afterColon.split(Regex("\\s+"))
        val rx = cols.getOrNull(0)?.toLongOrNull() ?: return null
        val tx = cols.getOrNull(8)?.toLongOrNull() ?: return null
        return rx to tx
    }

    fun prepareForWifiDirect(context: Context): Pair<Boolean, String> {
        if (cachedDadb == null) return false to "ยังไม่ได้เชื่อม ADB"
        val pkg = context.packageName
        return runAdbShell(
            context,
            "svc wifi enable; " +
                "svc data enable; " +
                "settings put secure location_mode 3; " +
                "pm grant $pkg android.permission.ACCESS_FINE_LOCATION; " +
                "pm grant $pkg android.permission.ACCESS_COARSE_LOCATION"
        )
    }

    fun checkTrafficMonitorDisabled(context: Context): Boolean {
        if (cachedDadb == null) return HotspotStore.state.value.isTrafficMonitorDisabled
        val (_, disabledPkgs) = runAdbShell(context, "pm list packages -d")
        return disabledPkgs.contains(TRAFFIC_MONITOR_PKG)
    }

    fun toggleBluetooth(context: Context, enable: Boolean): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return false to connMsg
        val action = if (enable) "enable" else "disable"
        val (cmdOk, _) = runAdbShell(context, "svc bluetooth $action")
        HotspotStore.update { it.copy(isBluetoothOn = if (cmdOk) enable else it.isBluetoothOn) }
        return cmdOk to if (enable) "เปิดบลูทูธแล้ว" else "ปิดบลูทูธแล้ว"
    }

    fun toggleSystemWifi(context: Context, enable: Boolean): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return false to connMsg
        val action = if (enable) "enable" else "disable"
        val (cmdOk, _) = runAdbShell(context, "svc wifi $action")
        HotspotStore.update { it.copy(isSystemWifiOn = if (cmdOk) enable else it.isSystemWifiOn) }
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
            runAdbShell(
                context,
                "svc data enable; settings put global tether_dun_required 0; settings put global tether_offload_disabled 1"
            )
        }
        val apkPath = getApkPath(context) ?: return false to "ไม่พบพาธ APK"
        val action = if (enable) "tether" else "untether"
        val (cmdOk, out) = runAdbShell(
            context,
            "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner $action '$iface'"
        )
        return (cmdOk && out.contains("OK:")) to out
    }

    fun setTrafficMonitorUnlocked(context: Context, unlock: Boolean): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return false to connMsg

        return if (unlock) {
            val (pmOk, pmOut) = runAdbShell(
                context,
                "pm disable-user --user 0 $TRAFFIC_MONITOR_PKG 2>&1; " +
                    "settings put global private_dns_mode off; " +
                    "settings put global tether_dun_required 0; " +
                    "settings put global tether_offload_disabled 1"
            )
            val disabledNow = checkTrafficMonitorDisabled(context)
            HotspotStore.update { it.copy(isTrafficMonitorDisabled = disabledNow) }
            if (disabledNow || pmOk) {
                true to "✅ สั่งปิด BYD TrafficMonitor + private_dns_mode=off แล้ว\n($pmOut)"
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

        return synchronized(adbLock) {
            runCatching {
                val res = dadb.shell(command)
                val out = (res.output + res.errorOutput).trim()
                (res.exitCode == 0) to out.ifEmpty { "(ไม่มีข้อความตอบกลับ, exit=${res.exitCode})" }
            }.getOrElse { e ->
                cachedDadb = null
                cachedPort = -1
                Thread { runCatching { dadb.close() } }.start()
                false to "รันคำสั่งไม่สำเร็จ: ${e.message}"
            }
        }
    }

    /**
     * Fast batched diagnostics including Wi-Fi Direct, p2p, Tethering, bydwifi, and Hotspot settings probe.
     */
    fun runDiagnostics(context: Context): String {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return connMsg

        val (_, summaryOut) = runAdbShell(
            context,
            "echo \"ADB: \$(id)\"; " +
                "echo \"data=\$(settings get global mobile_data) | wifi=\$(settings get global wifi_on) | bt=\$(settings get global bluetooth_on) | loc=\$(settings get secure location_mode) | dun=\$(settings get global tether_dun_required) | fwd=\$(cat /proc/sys/net/ipv4/ip_forward)\"; " +
                "ping -c 1 -W 2 8.8.8.8 >/dev/null 2>&1 && echo \"ping=OK\" || echo \"ping=FAIL\""
        )

        val (_, p2pOut) = runAdbShell(
            context,
            "echo '--- p2p & wlan0 ---'; " +
                "ip addr show | grep -A 3 'p2p-' | head -n 12; " +
                "ip addr show wlan0 2>/dev/null | grep 'inet '; " +
                "echo '--- dumpsys wifi_p2p ---'; " +
                "dumpsys wifi_p2p 2>&1 | head -n 22; " +
                "echo '--- Connected Neigh (43/49) ---'; " +
                "ip neigh show | grep -E '192\\.168\\.(43|49)\\.'"
        )

        val (_, bydOut) = runAdbShell(
            context,
            "echo '--- Tethering ---'; " +
                "dumpsys connectivity | grep -i -E 'TetheredState|p2p-|Upstream wanted|Current upstream|lastError' | grep -v 'getForwardedStats' | head -n 12; " +
                "echo '--- dumpsys bydwifi ---'; " +
                "dumpsys bydwifi 2>&1 | head -n 20; " +
                "echo '--- BYD/Hotspot Settings ---'; " +
                "settings list global | grep -iE 'hotspot|softap|tether|byd.*wifi|ap_' | head -n 15; " +
                "settings list system | grep -iE 'hotspot|softap|byd.*wifi|ap_' | head -n 10"
        )

        val directNote = HotspotStore.state.value.lastDirectError.ifBlank { "none" }
        return buildString {
            appendLine("=== BYD Smart Hotspot v3.1.4 Diagnostics ===")
            appendLine("DirectStatus: $directNote")
            appendLine(summaryOut)
            appendLine()
            appendLine(p2pOut)
            appendLine()
            appendLine(bydOut)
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
            runAdbShell(
                context,
                "svc wifi disable; svc data enable; settings put global tether_dun_required 0; settings put global tether_offload_disabled 1"
            )
        }

        val apkPath = getApkPath(context)
        if (!apkPath.isNullOrEmpty()) {
            val action = if (enable) "start" else "stop"
            val cmd = "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner $action"
            val (tetherOk, tetherOut) = runAdbShell(context, cmd)
            if (tetherOk && tetherOut.contains("OK:")) {
                val label = if (enable) "เปิดแชร์เน็ตซิมเป็น Wi-Fi สำเร็จ" else "ปิด Wi-Fi Hotspot สำเร็จ"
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
        output.lineSequence().forEach { line ->
            if (line.contains("REACHABLE") || line.contains("STALE") || line.contains("DELAY")) {
                val parts = line.trim().split(Regex("\\s+"))
                val ip = parts.firstOrNull() ?: return@forEach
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
