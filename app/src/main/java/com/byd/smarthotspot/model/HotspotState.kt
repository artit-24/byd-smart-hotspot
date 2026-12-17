package com.byd.smarthotspot.model

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AppLanguage {
    TH,
    EN
}

enum class WifiBand(val label: String, val shortLabel: String) {
    BAND_2_4("2.4 GHz", "2.4G"),
    BAND_5("5 GHz", "5G")
}

data class ConnectedClient(
    val macOrId: String,
    val ip: String,
    val deviceName: String
)

fun todayDisplayDate(): String = SimpleDateFormat("dd/MM/yyyy", Locale.US).format(Date())
fun todayIsoDate(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

fun daysSince(startDateStr: String): Int {
    return runCatching {
        val sdf = SimpleDateFormat("dd/MM/yyyy", Locale.US)
        val start = sdf.parse(startDateStr) ?: return 1
        val diffDays = ((System.currentTimeMillis() - start.time) / 86_400_000L).toInt()
        (diffDays + 1).coerceAtLeast(1)
    }.getOrDefault(1)
}

fun formatBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    return when {
        b >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", b / 1_073_741_824.0)
        b >= 1_048_576L -> String.format(Locale.US, "%.1f MB", b / 1_048_576.0)
        b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
        else -> "$b B"
    }
}

fun formatSpeed(bytesPerSec: Long): String {
    val b = bytesPerSec.coerceAtLeast(0L)
    return when {
        b >= 1_048_576L -> String.format(Locale.US, "%.2f MB/s", b / 1_048_576.0)
        b >= 1024L -> String.format(Locale.US, "%.1f KB/s", b / 1024.0)
        else -> "$b B/s"
    }
}

data class HotspotTelemetryState(
    val remainingSeconds: Int = 600,
    val downloadBytesPerSec: Long = 0L,
    val uploadBytesPerSec: Long = 0L,
    val usageDownloadTotalBytes: Long = 0L,
    val usageUploadTotalBytes: Long = 0L,
    val usageTodayBytes: Long = 0L,
    val usageTotalBytes: Long = 0L,
    val usageStartDate: String = todayDisplayDate(),
    val usageTodayDate: String = todayIsoDate()
)

data class HotspotUiState(
    val isHotspotOn: Boolean = false,
    val isTogglingHotspot: Boolean = false,
    val band: WifiBand = WifiBand.BAND_5,
    val language: AppLanguage = AppLanguage.TH,
    val ssid: String = "EV-Hotspot",
    val persistentPassword: String = "12345678",
    val liveDirectSsid: String = "",
    val liveDirectPassword: String = "",
    val p2pInterface: String = "",
    val lastDirectError: String = "",
    val isBluetoothOn: Boolean = false,
    val isSystemWifiOn: Boolean = false,
    val isWifiTempDisconnected: Boolean = false,
    val lastWifiSsid: String = "",
    val connectedWifiSsid: String = "",
    val autoOffMinutes: Int = 10,
    val isAdbConnected: Boolean = false,
    val isAdbConnecting: Boolean = false,
    val adbPort: Int = 5555,
    val floatingWidgetEnabled: Boolean = true,
    val backgroundServiceEnabled: Boolean = true,
    val widgetX: Int = 36,
    val widgetY: Int = 140,
    val clients: List<ConnectedClient> = emptyList(),
    val customDeviceNames: Map<String, String> = emptyMap(),
    val lastStatusMessage: String = ""
) {
    val displaySsid: String
        get() = liveDirectSsid.ifBlank { ssid }

    /**
     * Clean name shown in the UI (hides the Android-required DIRECT-xx- prefix).
     */
    val cleanDisplaySsid: String
        get() = displaySsid
            .replace(Regex("^DIRECT-[A-Za-z0-9]{2}-", RegexOption.IGNORE_CASE), "")
            .ifBlank { ssid }

    val displayPassword: String
        get() = liveDirectPassword.ifBlank { persistentPassword }

    val isLiveBroadcasting: Boolean
        get() = isHotspotOn && liveDirectSsid.isNotBlank()

    val qrPayload: String
        get() = "WIFI:T:WPA;S:${displaySsid};P:${displayPassword};;"
}

object HotspotStore {
    private const val PREFS_NAME = "byd_hotspot_prefs"
    private val _state = MutableStateFlow(HotspotUiState())
    val state: StateFlow<HotspotUiState> = _state.asStateFlow()

    private val _telemetry = MutableStateFlow(HotspotTelemetryState())
    val telemetry: StateFlow<HotspotTelemetryState> = _telemetry.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedSsid = prefs.getString("ssid", null)
        val ssid = if (savedSsid.isNullOrBlank()) "EV-Hotspot" else savedSsid
        val pass = prefs.getString("password", "12345678") ?: "12345678"
        val mins = prefs.getInt("auto_off_min", 10).coerceIn(1, 30)
        val port = prefs.getInt("adb_port", 5555).coerceIn(1, 65535)
        val bandName = prefs.getString("band", WifiBand.BAND_5.name)
        val band = runCatching { WifiBand.valueOf(bandName ?: "") }.getOrDefault(WifiBand.BAND_5)
        val langName = prefs.getString("app_lang", AppLanguage.TH.name)
        val lang = runCatching { AppLanguage.valueOf(langName ?: "") }.getOrDefault(AppLanguage.TH)
        val widget = prefs.getBoolean("floating_widget", true)
        val bg = prefs.getBoolean("bg_service", true)
        val wx = prefs.getInt("widget_x", 36)
        val wy = prefs.getInt("widget_y", 140)
        val lastWifi = prefs.getString("last_wifi_ssid", "").orEmpty()
        val namesMap = parseDeviceNames(prefs.getString("device_names_map", "").orEmpty())

        val todayIso = todayIsoDate()
        val savedTodayDate = prefs.getString("usage_today_date", todayIso) ?: todayIso
        val savedTodayBytes = if (savedTodayDate == todayIso) prefs.getLong("usage_today_bytes", 0L) else 0L
        val savedTotalBytes = prefs.getLong("usage_total_bytes", 0L)
        val savedDownTotal = prefs.getLong("usage_down_total_bytes", 0L)
        val savedUpTotal = prefs.getLong("usage_up_total_bytes", 0L)
        val savedStartDate = prefs.getString("usage_start_date", null)?.takeIf { it.isNotBlank() } ?: todayDisplayDate()

        _state.update {
            it.copy(
                ssid = ssid,
                persistentPassword = pass,
                autoOffMinutes = mins,
                adbPort = port,
                band = band,
                language = lang,
                floatingWidgetEnabled = widget,
                backgroundServiceEnabled = bg,
                widgetX = wx,
                widgetY = wy,
                lastWifiSsid = lastWifi,
                customDeviceNames = namesMap
            )
        }
        _telemetry.update {
            it.copy(
                remainingSeconds = mins * 60,
                usageDownloadTotalBytes = savedDownTotal,
                usageUploadTotalBytes = savedUpTotal,
                usageTodayBytes = savedTodayBytes,
                usageTotalBytes = savedTotalBytes,
                usageStartDate = savedStartDate,
                usageTodayDate = todayIso
            )
        }
    }

    private fun parseDeviceNames(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        raw.lineSequence().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) {
                val mac = line.substring(0, idx).trim().lowercase(Locale.US)
                val name = line.substring(idx + 1).trim()
                if (mac.isNotEmpty() && name.isNotEmpty()) map[mac] = name
            }
        }
        return map
    }

    private fun serializeDeviceNames(map: Map<String, String>): String {
        return map.entries.joinToString("\n") { "${it.key.lowercase(Locale.US)}=${it.value.replace("\n", " ").trim()}" }
    }

    fun getCustomDeviceName(mac: String): String? {
        return _state.value.customDeviceNames[mac.trim().lowercase(Locale.US)]
    }

    fun updateSsid(context: Context, rawName: String): String {
        val clean = rawName.trim()
            .replace(Regex("^DIRECT-[A-Za-z0-9]{2}-", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[^A-Za-z0-9_\\- ]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(22)
        if (clean.isEmpty()) return _state.value.ssid
        _state.update { it.copy(ssid = clean) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("ssid", clean)
            .apply()
        return clean
    }

    fun saveLastWifiSsid(context: Context, ssid: String) {
        val clean = ssid.trim()
        if (clean.isEmpty() || clean == _state.value.lastWifiSsid) return
        _state.update { it.copy(lastWifiSsid = clean) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("last_wifi_ssid", clean)
            .apply()
    }

    fun toggleLanguage(context: Context) {
        val next = if (_state.value.language == AppLanguage.TH) AppLanguage.EN else AppLanguage.TH
        _state.update { it.copy(language = next) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("app_lang", next.name)
            .apply()
    }

    fun renameDevice(context: Context, mac: String, newName: String) {
        val key = mac.trim().lowercase(Locale.US)
        val clean = newName.trim()
        if (key.isEmpty() || clean.isEmpty()) return
        _state.update { s ->
            val updatedMap = s.customDeviceNames.toMutableMap().apply { put(key, clean) }
            val updatedClients = s.clients.map { c ->
                if (c.macOrId.equals(key, ignoreCase = true)) c.copy(deviceName = clean) else c
            }
            s.copy(
                customDeviceNames = updatedMap,
                clients = updatedClients
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("device_names_map", serializeDeviceNames(_state.value.customDeviceNames))
            .apply()
    }

    fun removeDevice(context: Context, mac: String) {
        val key = mac.trim().lowercase(Locale.US)
        _state.update { s ->
            val updatedMap = s.customDeviceNames.toMutableMap().apply { remove(key) }
            val updatedClients = s.clients.filterNot { it.macOrId.equals(key, ignoreCase = true) }
            s.copy(
                customDeviceNames = updatedMap,
                clients = updatedClients
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("device_names_map", serializeDeviceNames(_state.value.customDeviceNames))
            .apply()
    }

    fun savePrefs(context: Context) {
        val s = _state.value
        val t = _telemetry.value
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("ssid", s.ssid)
            .putString("password", s.persistentPassword)
            .putInt("auto_off_min", s.autoOffMinutes)
            .putInt("adb_port", s.adbPort)
            .putString("band", s.band.name)
            .putString("app_lang", s.language.name)
            .putBoolean("floating_widget", s.floatingWidgetEnabled)
            .putBoolean("bg_service", s.backgroundServiceEnabled)
            .putInt("widget_x", s.widgetX)
            .putInt("widget_y", s.widgetY)
            .putString("device_names_map", serializeDeviceNames(s.customDeviceNames))
            .putLong("usage_down_total_bytes", t.usageDownloadTotalBytes)
            .putLong("usage_up_total_bytes", t.usageUploadTotalBytes)
            .putLong("usage_today_bytes", t.usageTodayBytes)
            .putLong("usage_total_bytes", t.usageTotalBytes)
            .putString("usage_start_date", t.usageStartDate)
            .putString("usage_today_date", t.usageTodayDate)
            .apply()
    }

    fun saveUsagePrefs(context: Context) {
        val t = _telemetry.value
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong("usage_down_total_bytes", t.usageDownloadTotalBytes)
            .putLong("usage_up_total_bytes", t.usageUploadTotalBytes)
            .putLong("usage_today_bytes", t.usageTodayBytes)
            .putLong("usage_total_bytes", t.usageTotalBytes)
            .putString("usage_start_date", t.usageStartDate)
            .putString("usage_today_date", t.usageTodayDate)
            .apply()
    }

    fun recordDataUsage(
        context: Context,
        deltaDownBytes: Long,
        deltaUpBytes: Long,
        downBps: Long,
        upBps: Long,
        persist: Boolean = false
    ) {
        val todayIso = todayIsoDate()
        val safeDown = deltaDownBytes.coerceAtLeast(0L)
        val safeUp = deltaUpBytes.coerceAtLeast(0L)
        val safeDelta = safeDown + safeUp
        _telemetry.update { t ->
            val baseToday = if (t.usageTodayDate == todayIso) t.usageTodayBytes else 0L
            t.copy(
                downloadBytesPerSec = downBps.coerceAtLeast(0L),
                uploadBytesPerSec = upBps.coerceAtLeast(0L),
                usageDownloadTotalBytes = t.usageDownloadTotalBytes + safeDown,
                usageUploadTotalBytes = t.usageUploadTotalBytes + safeUp,
                usageTodayBytes = baseToday + safeDelta,
                usageTotalBytes = t.usageTotalBytes + safeDelta,
                usageTodayDate = todayIso
            )
        }
        if (persist) saveUsagePrefs(context)
    }

    fun resetDataUsage(context: Context) {
        val startStr = todayDisplayDate()
        val todayIso = todayIsoDate()
        _telemetry.update {
            it.copy(
                downloadBytesPerSec = 0L,
                uploadBytesPerSec = 0L,
                usageDownloadTotalBytes = 0L,
                usageUploadTotalBytes = 0L,
                usageTodayBytes = 0L,
                usageTotalBytes = 0L,
                usageStartDate = startStr,
                usageTodayDate = todayIso
            )
        }
        saveUsagePrefs(context)
    }

    fun updateTelemetry(transform: (HotspotTelemetryState) -> HotspotTelemetryState) {
        _telemetry.update(transform)
    }

    fun saveWidgetPosition(context: Context, x: Int, y: Int) {
        _state.update { it.copy(widgetX = x, widgetY = y) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("widget_x", x)
            .putInt("widget_y", y)
            .apply()
    }

    fun update(transform: (HotspotUiState) -> HotspotUiState) {
        _state.update(transform)
    }
}
