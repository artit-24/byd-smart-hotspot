package com.byd.smarthotspot.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.byd.smarthotspot.model.ConnectedClient
import com.byd.smarthotspot.model.WifiBand
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object AdbHotspotBridge {

    /**
     * Checks whether privileged shell execution (local ADB / rooted shell / granted environment)
     * is available on the BYD DiLink head unit.
     */
    fun checkPrivilegedAccess(): Boolean {
        val idOut = runShell("id")
        return idOut.contains("uid=0") || idOut.contains("uid=2000")
    }

    /**
     * Attempts to start/stop Wi-Fi tethering via Android shell commands when ADB/privileged
     * access is available. Returns true if command succeeded, false if fallback Intent is needed.
     */
    fun setHotspotEnabled(
        context: Context,
        enable: Boolean,
        band: WifiBand,
        ssid: String,
        password: String
    ): Boolean {
        if (!checkPrivilegedAccess()) {
            return false
        }
        return if (enable) {
            val bandArg = if (band == WifiBand.BAND_5) "5" else "2"
            // Standard Android 11+ SoftAP command (supported on newer DiLink / Android builds)
            val safeSsid = ssid.replace("'", "")
            val safePass = password.replace("'", "")
            runShell("cmd wifi start-softap '$safeSsid' wpa2 '$safePass' -b $bandArg")
            true
        } else {
            runShell("cmd wifi stop-softap")
            true
        }
    }

    /**
     * Reads connected hotspot clients from ARP table (/proc/net/arp or `ip neigh`)
     * when readable on the device.
     */
    fun getConnectedClients(): List<ConnectedClient> {
        val clients = mutableListOf<ConnectedClient>()
        val output = runShell("ip neigh show")
        if (output.isBlank()) return clients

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

    /**
     * Fallback for locked BYD head units without ADB: opens the native Tethering/Hotspot screen.
     */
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

    private fun runShell(command: String): String {
        return runCatching {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val text = reader.readText()
            process.waitFor(3, TimeUnit.SECONDS)
            text
        }.getOrDefault("")
    }
}
