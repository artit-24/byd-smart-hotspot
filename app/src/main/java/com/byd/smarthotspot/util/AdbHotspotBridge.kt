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

    fun connectLocalAdb(
        context: Context,
        port: Int = HotspotStore.state.value.adbPort,
        onStep: ((String) -> Unit)? = null
    ): Pair<Boolean, String> {
        onStep?.invoke("[1/4] ปิดการเชื่อมต่อเดิม (ถ้ามี)...")
        disconnect()

        onStep?.invoke("[2/4] ตรวจสอบพอร์ต 127.0.0.1:$port ...")
        if (!isPortOpen("127.0.0.1", port, 1500)) {
            return false to "ไม่พบพอร์ต ADB เปิดอยู่ที่ 127.0.0.1:$port"
        }

        onStep?.invoke("[3/4] สร้าง/อ่านกุญแจ RSA และเชื่อมต่อ ADB...\n(หากมีป๊อบอัพ Allow ให้กด OK บนจอรถ)")
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<Pair<Boolean, String>> {
            runCatching {
                val keyPair = getOrCreateKeyPair(context)
                val dadb = Dadb.create("127.0.0.1", port, keyPair)
                onStep?.invoke("[4/4] ยืนยันสิทธิ์ด้วยคำสั่ง id ...")
                val idRes = dadb.shell("id")
                cachedDadb = dadb
                cachedPort = port

                runCatching {
                    dadb.shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
                }

                true to "เชื่อมต่อ Local ADB สำเร็จ!\n${idRes.output.trim()}\n(เปิดสิทธิ์วิดเจ็ตลอยให้อัตโนมัติแล้ว)"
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

    fun runDiagnostics(context: Context): String {
        val (ok, connMsg) = connectLocalAdb(context)
        if (!ok) return connMsg

        val (_, ver) = runAdbShell(context, "getprop ro.build.version.release")
        val (_, model) = runAdbShell(context, "getprop ro.product.model")
        val (_, sdk) = runAdbShell(context, "getprop ro.build.version.sdk")
        val (_, simData) = runAdbShell(context, "settings get global mobile_data")
        val (_, dun) = runAdbShell(context, "settings get global tether_dun_required")
        val (pingOk, pingOut) = runAdbShell(context, "ping -c 1 -W 2 8.8.8.8")
        val (_, connInfo) = runAdbShell(context, "dumpsys connectivity | grep -i -E 'Active default|Tethered|upstream|rmnet' | head -n 10")
        val (_, arp) = runAdbShell(context, "ip neigh show | head -n 8")

        return buildString {
            appendLine("✅ เชื่อมต่อ Local ADB สำเร็จ")
            appendLine("รุ่น: $model | Android: $ver (SDK $sdk)")
            appendLine("mobile_data=$simData | tether_dun_required=$dun")
            appendLine("เน็ตจากซิมรถ (ping 8.8.8.8): " + if (pingOk) "ผ่าน ✅" else "ไม่ผ่าน ❌ ($pingOut)")
            appendLine("--- Connectivity ---")
            appendLine(connInfo.ifEmpty { "ไม่มีข้อมูล" })
            appendLine("--- อุปกรณ์ที่เชื่อมอยู่ (ARP) ---")
            appendLine(arp.ifEmpty { "ยังไม่มีอุปกรณ์เชื่อมต่อ" })
        }.trim()
    }

    /**
     * Starts or stops real SIM-to-Wi-Fi Hotspot tethering on BYD DiLink 3.0 (Android 10)
     * using TetherRunner via `app_process` under uid=2000 (shell), without requiring root.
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

        // 1. Ensure cellular mobile data is enabled & route Hotspot via normal SIM APN (no separate DUN APN)
        if (enable) {
            runAdbShell(context, "svc data enable")
            runAdbShell(context, "settings put global tether_dun_required 0")
        }

        // 2. Locate our APK path to invoke TetherRunner via app_process
        val (_, pathRaw) = runAdbShell(context, "pm path ${context.packageName}")
        val apkPath = pathRaw.lineSequence()
            .firstOrNull { it.startsWith("package:") }
            ?.removePrefix("package:")
            ?.trim()

        if (!apkPath.isNullOrEmpty()) {
            val action = if (enable) "start" else "stop"
            val cmd = "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner $action"
            val (tetherOk, tetherOut) = runAdbShell(context, cmd)
            if (tetherOk && tetherOut.contains("OK:")) {
                val label = if (enable) {
                    "เปิดแชร์เน็ตซิมเป็น Wi-Fi Hotspot สำเร็จ (Tethering)"
                } else {
                    "ปิด Wi-Fi Hotspot สำเร็จ"
                }
                return true to "$label\n$tetherOut"
            } else {
                // Report exact output for diagnostics and fall back to System Hotspot Settings
                return false to "สั่ง TetherRunner ไม่ผ่าน: $tetherOut\n→ กำลังเปิดหน้าตั้งค่า Hotspot ของรถให้แทน"
            }
        }

        return false to "ไม่พบพาธ APK สำหรับรัน TetherRunner\n→ กำลังเปิดหน้าตั้งค่า Hotspot ของรถให้แทน"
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
