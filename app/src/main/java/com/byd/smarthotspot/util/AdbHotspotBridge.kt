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

                // Auto-grant floating widget overlay, route hotspot via main SIM APN & disable HW offload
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
     * Pushes custom SSID, Password, and Band to the car's SoftAP via TetherRunner.
     * Automatically restarts Hotspot if it is currently ON so the live broadcast matches the new QR Code.
     */
    fun applyHotspotConfig(
        context: Context,
        ssid: String,
        password: String,
        band: WifiBand,
        restartIfRunning: Boolean = true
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

            if (restartIfRunning && HotspotStore.state.value.isHotspotOn) {
                runAdbShell(context, "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner stop")
                runCatching { Thread.sleep(1500L) }
                runAdbShell(context, "svc wifi disable")
                runAdbShell(context, "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner start")
                true to "อัปเดตชื่อ '$safeSsid' และรีสตาร์ท Hotspot ใหม่สำเร็จ ✅\n($out)"
            } else {
                true to "อัปเดตชื่อ '$safeSsid' และรหัสผ่านไปยังระบบรถสำเร็จ ✅\n($out)"
            }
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
        val (_, simData) = runAdbShell(context, "settings get global mobile_data")
        val (_, wifiOn) = runAdbShell(context, "settings get global wifi_on")
        val (_, dun) = runAdbShell(context, "settings get global tether_dun_required")
        val (_, offload) = runAdbShell(context, "settings get global tether_offload_disabled")
        val (_, ipFwd) = runAdbShell(context, "cat /proc/sys/net/ipv4/ip_forward")
        val (pingOk, _) = runAdbShell(context, "ping -c 1 -W 2 8.8.8.8")
        val (_, wlanIp) = runAdbShell(context, "ip addr show wlan0 | grep 'inet '")
        val (_, sysSettings) = runAdbShell(
            context,
            "settings list system | grep -i -E 'wifi|tether|ap|net|byd|hotspot|share|sim|data'"
        )
        val (_, secSettings) = runAdbShell(
            context,
            "settings list secure | grep -i -E 'wifi|tether|ap|net|byd|hotspot|share|sim|data'"
        )
        val (_, netProcs) = runAdbShell(
            context,
            "ps -A | grep -i -E 'dns|tether|hostapd|byd.*net|netd|wpa'"
        )
        val (_, bydPkgs) = runAdbShell(
            context,
            "pm list packages | grep -i -E 'byd|wifi|tether|net|apn|hotspot|connect'"
        )
        val (_, initBydNet) = runAdbShell(
            context,
            "grep -rn -i -E 'byd_network_config|network.defense' /system/etc/init /vendor/etc/init 2>&1 | head -n 30"
        )

        return buildString {
            appendLine("=== BYD Smart Hotspot System/Secure/Pkg Inspect ===")
            appendLine("ADB: $idOut")
            appendLine("data=$simData | wifi_on=$wifiOn | dun=$dun | offload_dis=$offload | fwd=$ipFwd | ping=" + (if (pingOk) "OK" else "FAIL"))
            appendLine("wlan0: " + wlanIp.ifEmpty { "none" })
            appendLine("\n--- settings system ---")
            appendLine(sysSettings)
            appendLine("\n--- settings secure ---")
            appendLine(secSettings)
            appendLine("\n--- Network Processes (ps -A) ---")
            appendLine(netProcs)
            appendLine("\n--- BYD / Network Packages ---")
            appendLine(bydPkgs)
            appendLine("\n--- init byd_network_config ---")
            appendLine(initBydNet)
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
            // Best-effort push custom SSID/pass/band before starting (do not restart yet)
            if (HotspotStore.state.value.canWriteApConfig) {
                applyHotspotConfig(context, ssid, password, band, restartIfRunning = false)
            }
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
