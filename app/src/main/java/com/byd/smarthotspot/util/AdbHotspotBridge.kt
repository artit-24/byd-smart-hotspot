package com.byd.smarthotspot.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.byd.smarthotspot.model.ConnectedClient
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.ShareMode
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

        onStep?.invoke("[2/4] ตรวจสอบพอร์ต 127.0.0.1:$port ...")
        if (!isPortOpen("127.0.0.1", port, 1500)) {
            return false to "ไม่พบพอร์ต ADB เปิดอยู่ที่ 127.0.0.1:$port"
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

                // Auto-grant floating widget overlay, route hotspot via main SIM APN, and disable broken HW tether offload
                runCatching {
                    dadb.shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
                    dadb.shell("settings put global tether_dun_required 0")
                    dadb.shell("settings put global tether_offload_disabled 1")
                }

                // Attempt to read real Hotspot SSID/Password from DiLink 3.0
                val (_, cfgNote) = syncRealHotspotConfigIfPossible(context)

                true to buildString {
                    appendLine("✅ เชื่อมต่อ Local ADB สำเร็จ")
                    appendLine(idRes.output.trim())
                    appendLine("• เปิดสิทธิ์วิดเจ็ตลอย, dun=0 & offload_disabled=1 แล้ว")
                    if (cfgNote.isNotEmpty()) append("• $cfgNote")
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
     * Reads real Hotspot SSID & Password from the car's SoftAP configuration via TetherRunner.
     * Can be invoked automatically on ADB connect or manually from the Settings button.
     */
    fun syncRealHotspotConfigIfPossible(context: Context): Pair<Boolean, String> {
        if (cachedDadb == null) {
            val (ok, msg) = connectLocalAdb(context)
            if (!ok) return false to "ยังไม่ได้เชื่อมต่อ ADB: $msg"
        }
        val apkPath = getApkPath(context)
            ?: return false to "ไม่พบพาธ APK สำหรับดึงชื่อ/รหัสจากรถ"
        val (ok, out) = runAdbShell(
            context,
            "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner getconfig"
        )
        if (ok && out.contains("OK_CFG:")) {
            val raw = out.substringAfter("OK_CFG:").trim()
            val parts = raw.split("\t")
            val realSsid = parts.getOrNull(0)?.trim().orEmpty()
            val realPass = parts.getOrNull(1)?.trim().orEmpty()
            if (realSsid.isNotEmpty() && realPass.length >= 8) {
                HotspotStore.update {
                    it.copy(
                        ssid = realSsid,
                        persistentPassword = realPass,
                        isConfigVerified = true
                    )
                }
                HotspotStore.savePrefs(context)
                return true to "ดึงชื่อ/รหัสจริงจากรถสำเร็จ: $realSsid ✅"
            }
            return false to "รถส่งค่าชื่อ/รหัสไม่สมบูรณ์ ($raw) — กรุณากรอกให้ตรงกับหน้าตั้งค่ารถ"
        }
        return false to "ไม่สามารถดึงชื่อ/รหัสจริงจากรถได้ ($out) — กรุณากรอกให้ตรงกับหน้าตั้งค่ารถ"
    }

    /**
     * Attempts to push custom SSID, Password, and Band directly to the car's SoftAP via TetherRunner.
     * If DiLink 3.0 rejects modification, locks One-Time random password generation so QR stays valid.
     */
    fun applyHotspotConfig(
        context: Context,
        ssid: String,
        password: String,
        band: WifiBand
    ): Pair<Boolean, String> {
        if (cachedDadb == null) {
            return false to "บันทึกในแอปแล้ว (ยังไม่ได้เชื่อม ADB — กดเปิดหน้าตั้งค่ารถเพื่อตั้งชื่อ/รหัสให้ตรงกัน)"
        }
        val apkPath = getApkPath(context) ?: return false to "บันทึกในแอปแล้ว (ไม่พบพาธ APK สำหรับส่งค่าไปยังรถ)"
        val safeSsid = ssid.replace("'", "").trim()
        val safePass = password.replace("'", "").trim()
        val bandArg = if (band == WifiBand.BAND_5) "5" else "2"
        val cmd = "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner config '$safeSsid' '$safePass' $bandArg"
        val (ok, out) = runAdbShell(context, cmd)
        return if (ok && out.contains("OK:")) {
            HotspotStore.update {
                it.copy(
                    isConfigVerified = true,
                    canWriteApConfig = true
                )
            }
            HotspotStore.savePrefs(context)
            true to "อัปเดตชื่อ '$safeSsid' และรหัสผ่านไปยังระบบรถสำเร็จ ✅"
        } else {
            HotspotStore.update {
                it.copy(
                    canWriteApConfig = false,
                    shareMode = ShareMode.PERSISTENT
                )
            }
            HotspotStore.savePrefs(context)
            false to "บันทึกในแอปแล้ว แต่ระบบ DiLink 3.0 จำกัดสิทธิ์การเปลี่ยนชื่อจาก ADB\n($out)\n→ ระบบล็อกโหมดสุ่มรหัสชั่วคราวแล้ว เพื่อกัน QR Code สแกนไม่ติด"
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
        val (_, ver) = runAdbShell(context, "getprop ro.build.version.release")
        val (_, model) = runAdbShell(context, "getprop ro.product.model")
        val (_, sdk) = runAdbShell(context, "getprop ro.build.version.sdk")
        val (_, buildType) = runAdbShell(context, "getprop ro.build.type")
        val (_, debuggable) = runAdbShell(context, "getprop ro.debuggable")
        val (_, adbRoot) = runAdbShell(context, "getprop service.adb.root")
        val (_, suCheck) = runAdbShell(context, "which su; ls -l /system/xbin/su /system/bin/su 2>&1")
        val (_, simData) = runAdbShell(context, "settings get global mobile_data")
        val (_, dun) = runAdbShell(context, "settings get global tether_dun_required")
        val (_, offload) = runAdbShell(context, "settings get global tether_offload_disabled")
        val (pingOk, _) = runAdbShell(context, "ping -c 1 -W 2 8.8.8.8")
        val (rmnetPingOk, _) = runAdbShell(context, "ping -c 1 -W 2 -I rmnet_data0 8.8.8.8")
        val (_, ipFwd) = runAdbShell(context, "cat /proc/sys/net/ipv4/ip_forward")
        val (_, wlanIp) = runAdbShell(context, "ip addr show wlan0 | grep 'inet '")
        val (_, connInfo) = runAdbShell(
            context,
            "dumpsys connectivity | grep -i -E 'TetheredState|Upstream wanted|Current upstream|lastError|Active default|NetworkAgentInfo.*rmnet' | grep -v 'getForwardedStats' | head -n 20"
        )
        val (_, netDev) = runAdbShell(context, "grep -E 'wlan0|rmnet_data0|r_rmnet_data0' /proc/net/dev")
        val (_, neighWlan) = runAdbShell(context, "ip neigh show dev wlan0")
        val (_, ipRulesFull) = runAdbShell(context, "ip rule show")
        val (_, t10) = runAdbShell(context, "ip route show table 10")
        val (_, t20) = runAdbShell(context, "ip route show table 20")
        val (_, t30) = runAdbShell(context, "ip route show table 30")
        val (_, t1010) = runAdbShell(context, "ip route show table 1010")
        val (_, t1021) = runAdbShell(context, "ip route show table 1021")
        val (_, tMain) = runAdbShell(context, "ip route show table main")
        val (_, iptablesNat) = runAdbShell(context, "iptables -t nat -L -n -v 2>&1 | head -n 40")
        val (_, iptablesFwd) = runAdbShell(context, "iptables -L FORWARD -n -v 2>&1 | head -n 40")
        val (_, settingsDump) = runAdbShell(
            context,
            "settings list global | grep -i -E 'tether|wifi|ap|data|byd|net|proxy|dun'"
        )
        val (_, propsDump) = runAdbShell(
            context,
            "getprop | grep -i -E 'byd.*(tether|wifi|ap|net|sim)|tether|softap'"
        )
        val apkPath = getApkPath(context)
        val methodsDump = if (!apkPath.isNullOrEmpty()) {
            runAdbShell(
                context,
                "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner inspect"
            ).second
        } else {
            "(ไม่พบพาธ APK)"
        }

        return buildString {
            appendLine("=== BYD Smart Hotspot Deep Diagnostics ===")
            appendLine("ADB: $idOut")
            appendLine("Device: $model | Android $ver (SDK $sdk)")
            appendLine("Build: type=$buildType | debuggable=$debuggable | service.adb.root=$adbRoot")
            appendLine("data=$simData | dun=$dun | offload_dis=$offload | fwd=$ipFwd")
            appendLine("ping=" + (if (pingOk) "OK" else "FAIL") + " | rmnet_ping=" + (if (rmnetPingOk) "OK" else "FAIL"))
            appendLine("wlan0: " + wlanIp.ifEmpty { "none" })
            appendLine("\n--- SU Check ---")
            appendLine(suCheck)
            appendLine("\n--- Tethering (no spam) ---")
            appendLine(connInfo)
            appendLine("\n--- NetDev (rx/tx) ---")
            appendLine(netDev)
            appendLine("\n--- Neigh (wlan0) ---")
            appendLine(neighWlan)
            appendLine("\n--- IP Rule (FULL) ---")
            appendLine(ipRulesFull)
            appendLine("\n--- Routes ---")
            appendLine("[table 10]\n$t10")
            appendLine("[table 20]\n$t20")
            appendLine("[table 30]\n$t30")
            appendLine("[table 1010]\n$t1010")
            appendLine("[table 1021]\n$t1021")
            appendLine("[table main]\n$tMain")
            appendLine("\n--- iptables NAT ---")
            appendLine(iptablesNat)
            appendLine("\n--- iptables FORWARD ---")
            appendLine(iptablesFwd)
            appendLine("\n--- settings global ---")
            appendLine(settingsDump)
            appendLine("\n--- getprop (byd/tether/softap) ---")
            appendLine(propsDump)
            appendLine("\n--- TetherRunner inspect (Methods) ---")
            appendLine(methodsDump)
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
            runAdbShell(context, "svc data enable")
            runAdbShell(context, "settings put global tether_dun_required 0")
            runAdbShell(context, "settings put global tether_offload_disabled 1")
            // Best-effort push custom SSID/pass/band only when the car allows writing SoftAP config
            if (HotspotStore.state.value.canWriteApConfig) {
                applyHotspotConfig(context, ssid, password, band)
            }
        }

        val apkPath = getApkPath(context)
        if (!apkPath.isNullOrEmpty()) {
            val action = if (enable) "start" else "stop"
            val cmd = "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner $action"
            val (tetherOk, tetherOut) = runAdbShell(context, cmd)
            if (tetherOk && tetherOut.contains("OK:")) {
                val label = if (enable) {
                    "เปิดแชร์เน็ตซิมเป็น Wi-Fi สำเร็จ (offload_disabled=1)"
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
