package com.byd.smarthotspot.util

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.net.wifi.WifiManager
import com.byd.smarthotspot.model.ConnectedClient
import com.byd.smarthotspot.model.HotspotStore
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object AdbHotspotBridge {

    private val adbLock = Any()
    private val connectLock = Any()

    @Volatile
    private var cachedDadb: Dadb? = null
    @Volatile
    private var cachedPort: Int = -1
    @Volatile
    private var cachedApkPath: String? = null

    fun isConnected(): Boolean = cachedDadb != null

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
        port: Int = HotspotStore.state.value.adbPort
    ): Pair<Boolean, String> = synchronized(connectLock) {
        if (cachedDadb != null && cachedPort == port) {
            return@synchronized true to "ADB connected"
        }
        disconnect()

        if (!isPortOpen("127.0.0.1", port, 1200)) {
            return@synchronized false to "Local ADB port unavailable"
        }

        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<Pair<Boolean, String>> {
            runCatching {
                val keyPair = getOrCreateKeyPair(context)
                val dadb = Dadb.create("127.0.0.1", port, keyPair)
                synchronized(adbLock) {
                    dadb.shell("id")
                    cachedDadb = dadb
                    cachedPort = port
                }

                // Automatically unlock background execution, autostart, battery whitelist, overlay & location
                val pkg = context.packageName
                runAdbShell(
                    context,
                    "dumpsys deviceidle whitelist +$pkg; " +
                        "cmd appops set $pkg RUN_IN_BACKGROUND allow; " +
                        "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow; " +
                        "cmd appops set $pkg BOOT_COMPLETED allow 2>/dev/null; " +
                        "cmd appops set $pkg AUTO_START allow 2>/dev/null; " +
                        "appops set $pkg SYSTEM_ALERT_WINDOW allow; " +
                        "pm grant $pkg android.permission.ACCESS_FINE_LOCATION; " +
                        "pm grant $pkg android.permission.ACCESS_COARSE_LOCATION; " +
                        "pm grant $pkg android.permission.ACCESS_BACKGROUND_LOCATION; " +
                        "settings put secure location_mode 3; " +
                        "settings put global tether_dun_required 0; " +
                        "settings put global tether_offload_disabled 1"
                )
                clearAutostartBlacklistSettings(context, pkg)

                val (btOn, wifiOn) = queryLocalRadioStates(context)
                HotspotStore.update {
                    it.copy(
                        isBluetoothOn = btOn,
                        isSystemWifiOn = wifiOn
                    )
                }

                true to "ADB connected"
            }.getOrElse { e ->
                false to "ADB error: ${e.javaClass.simpleName}"
            }
        }

        try {
            future.get(10, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            disconnect()
            false to "ADB timeout"
        } catch (e: Exception) {
            disconnect()
            false to "ADB error: ${e.javaClass.simpleName}"
        } finally {
            executor.shutdownNow()
        }
    }


    private fun clearAutostartBlacklistSettings(context: Context, pkg: String) {
        val namespaces = listOf("system", "global", "secure")
        for (ns in namespaces) {
            val (ok, out) = runAdbShell(context, "settings list $ns")
            if (!ok || out.isBlank()) continue
            out.lineSequence().forEach { line ->
                val eq = line.indexOf('=')
                if (eq <= 0) return@forEach
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                if (!value.contains(pkg, ignoreCase = true)) return@forEach
                if (key.contains("whitelist", ignoreCase = true) || key.contains("allow", ignoreCase = true)) return@forEach
                val sep = when {
                    value.contains(";") -> ";"
                    value.contains(":") -> ":"
                    else -> ","
                }
                val cleaned = value.split(sep)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.equals(pkg, ignoreCase = true) }
                    .joinToString(sep)
                if (cleaned != value) {
                    runAdbShell(context, "settings put $ns '$key' '$cleaned'")
                }
            }
        }
    }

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

    @SuppressLint("MissingPermission")
    fun getLocalWifiSsid(context: Context): String {
        return runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm?.isWifiEnabled != true) return@runCatching ""
            @Suppress("DEPRECATION")
            val raw = wm.connectionInfo?.ssid.orEmpty().trim('"')
            if (raw.isBlank() || raw == "<unknown ssid>") "" else raw
        }.getOrDefault("")
    }

    @SuppressLint("MissingPermission")
    fun getPairedBluetoothNames(): List<String> {
        return runCatching {
            @Suppress("DEPRECATION")
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: return@runCatching emptyList()
            if (!adapter.isEnabled) return@runCatching emptyList()
            adapter.bondedDevices?.mapNotNull { it.name?.takeIf { n -> n.isNotBlank() } }?.take(4) ?: emptyList()
        }.getOrDefault(emptyList())
    }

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
        if (cachedDadb == null) return false to "ADB not connected"
        val pkg = context.packageName
        return runAdbShell(
            context,
            "svc wifi enable; " +
                "svc data enable; " +
                "settings put secure location_mode 3; " +
                "pm grant $pkg android.permission.ACCESS_FINE_LOCATION; " +
                "pm grant $pkg android.permission.ACCESS_COARSE_LOCATION; " +
                "pm grant $pkg android.permission.ACCESS_BACKGROUND_LOCATION"
        )
    }

    fun toggleBluetooth(context: Context, enable: Boolean): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return false to connMsg
        val action = if (enable) "enable" else "disable"
        val (cmdOk, _) = runAdbShell(context, "svc bluetooth $action")
        HotspotStore.update { it.copy(isBluetoothOn = if (cmdOk) enable else it.isBluetoothOn) }
        return cmdOk to ""
    }

    fun toggleSystemWifi(context: Context, enable: Boolean): Pair<Boolean, String> {
        val (ok, connMsg) = if (cachedDadb != null) true to "" else connectLocalAdb(context)
        if (!ok) return false to connMsg
        val action = if (enable) "enable" else "disable"
        val (cmdOk, _) = runAdbShell(context, "svc wifi $action")
        HotspotStore.update { it.copy(isSystemWifiOn = if (cmdOk) enable else it.isSystemWifiOn) }
        return cmdOk to ""
    }

    @SuppressLint("MissingPermission")
    fun disconnectSystemWifi(context: Context): Pair<Boolean, String> {
        val localOk = runCatching {
            @Suppress("DEPRECATION")
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wm?.configuredNetworks?.forEach { cfg -> wm.disableNetwork(cfg.networkId) }
            @Suppress("DEPRECATION")
            wm?.disconnect() == true
        }.getOrDefault(false)
        if (cachedDadb != null) {
            runAdbShell(
                context,
                "wpa_cli -i wlan0 disable_network all 2>/dev/null; " +
                    "wpa_cli -i wlan0 disconnect 2>/dev/null; " +
                    "cmd wifi disconnect 2>/dev/null"
            )
        }
        return localOk to ""
    }

    @SuppressLint("MissingPermission")
    fun reconnectSystemWifi(context: Context): Pair<Boolean, String> {
        val localOk = runCatching {
            @Suppress("DEPRECATION")
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wm?.configuredNetworks?.forEach { cfg -> wm.enableNetwork(cfg.networkId, false) }
            @Suppress("DEPRECATION")
            wm?.reconnect() == true
        }.getOrDefault(false)
        if (cachedDadb != null) {
            runAdbShell(
                context,
                "wpa_cli -i wlan0 enable_network all 2>/dev/null; " +
                    "wpa_cli -i wlan0 reconnect 2>/dev/null; " +
                    "wpa_cli -i wlan0 reassociate 2>/dev/null"
            )
        }
        return localOk to ""
    }

    fun getLocalIpAddresses(): Pair<String, String> {
        var p2pIp = ""
        var wlanIp = ""
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.orEmpty()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress.orEmpty()
                        if (name.startsWith("p2p") && p2pIp.isEmpty()) p2pIp = ip
                        if (name == "wlan0" && wlanIp.isEmpty()) wlanIp = ip
                    }
                }
            }
        }
        return p2pIp to wlanIp
    }

    fun findP2pInterface(context: Context): String? {
        if (cachedDadb == null) return null
        val (ok, out) = runAdbShell(context, "ip -o link show | grep -oE 'p2p[0-9a-zA-Z_-]*' | head -n 1")
        if (!ok) return null
        return out.trim().takeIf { it.startsWith("p2p") }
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
        val apkPath = getApkPath(context) ?: return false to "APK path not found"
        val action = if (enable) "tether" else "untether"
        val (cmdOk, out) = runAdbShell(
            context,
            "CLASSPATH='$apkPath' app_process /system/bin com.byd.smarthotspot.shell.TetherRunner $action '$iface'"
        )
        return (cmdOk && out.contains("OK")) to out
    }

    fun getConnectedClients(context: Context): List<ConnectedClient> {
        val activeIface = HotspotStore.state.value.p2pInterface
        val (ok, out) = runAdbShell(context, "ip neigh show")
        if (!ok || out.isBlank()) return emptyList()
        val list = mutableListOf<ConnectedClient>()
        out.lineSequence().forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 5) {
                val ip = parts[0]
                val devIdx = parts.indexOf("dev")
                val dev = if (devIdx >= 0 && devIdx + 1 < parts.size) parts[devIdx + 1] else ""
                val isClientSubnet = ip.startsWith("192.168.49.") ||
                    ip.startsWith("192.168.43.") ||
                    (activeIface.isNotBlank() && dev == activeIface)
                if (isClientSubnet && ip != "192.168.49.1" && ip != "192.168.43.1") {
                    val state = parts.lastOrNull().orEmpty()
                    if (state != "FAILED" && state != "INCOMPLETE") {
                        val llIdx = parts.indexOf("lladdr")
                        val mac = if (llIdx >= 0 && llIdx + 1 < parts.size) parts[llIdx + 1] else "unknown"
                        val customName = HotspotStore.getCustomDeviceName(mac)
                        val defaultName = "Device ${ip.substringAfterLast('.')}"
                        list.add(
                            ConnectedClient(
                                macOrId = mac,
                                ip = ip,
                                deviceName = customName ?: defaultName
                            )
                        )
                    }
                }
            }
        }
        return list.distinctBy { it.ip }
    }

    fun runAdbShell(context: Context, command: String): Pair<Boolean, String> {
        return synchronized(adbLock) {
            val dadb = cachedDadb ?: return@synchronized (false to "ADB not connected")
            runCatching {
                val res = dadb.shell(command)
                true to res.output.trim()
            }.getOrElse { e ->
                false to "ADB cmd error: ${e.message}"
            }
        }
    }
}
