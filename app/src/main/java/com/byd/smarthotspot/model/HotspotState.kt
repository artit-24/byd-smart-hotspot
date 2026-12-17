package com.byd.smarthotspot.model

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.random.Random

enum class ShareMode {
    PERSISTENT,
    ONE_TIME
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

data class HotspotUiState(
    val isHotspotOn: Boolean = false,
    val band: WifiBand = WifiBand.BAND_5,
    val shareMode: ShareMode = ShareMode.PERSISTENT,
    val ssid: String = "BYD",
    val persistentPassword: String = "12345678",
    val oneTimePassword: String = generateOneTimePassword(),
    val isConfigVerified: Boolean = false,
    val canWriteApConfig: Boolean = true,
    val isTrafficMonitorDisabled: Boolean = false,
    val autoOffMinutes: Int = 10,
    val remainingSeconds: Int = 600,
    val isAdbConnected: Boolean = false,
    val isAdbConnecting: Boolean = false,
    val adbPort: Int = 5555,
    val adbLog: String = "กำลังเชื่อมต่อ Local ADB อัตโนมัติ...",
    val floatingWidgetEnabled: Boolean = true,
    val backgroundServiceEnabled: Boolean = true,
    val widgetX: Int = 36,
    val widgetY: Int = 140,
    val clients: List<ConnectedClient> = emptyList(),
    val lastStatusMessage: String = "พร้อมใช้งาน"
) {
    val activePassword: String
        get() = if (shareMode == ShareMode.ONE_TIME && canWriteApConfig) oneTimePassword else persistentPassword

    val isUsingUnverifiedDefault: Boolean
        get() = !isConfigVerified && (persistentPassword == "12345678" || persistentPassword.isBlank())

    val qrPayload: String
        get() = "WIFI:T:WPA;S:${ssid};P:${activePassword};;"
}

fun generateOneTimePassword(): String {
    val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    val suffix = (1..6).map { chars[Random.nextInt(chars.length)] }.joinToString("")
    return "BYD$suffix"
}

object HotspotStore {
    private const val PREFS_NAME = "byd_hotspot_prefs"
    private val _state = MutableStateFlow(HotspotUiState())
    val state: StateFlow<HotspotUiState> = _state.asStateFlow()

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedSsid = prefs.getString("ssid", null)
        // Default to "BYD" matching the real DiLink 3.0 Hotspot SSID
        val ssid = if (savedSsid.isNullOrBlank() || savedSsid == "BYD-ATTO3-WiFi") "BYD" else savedSsid
        val pass = prefs.getString("password", "12345678") ?: "12345678"
        val isVerified = prefs.getBoolean("is_config_verified", false)
        val canWrite = prefs.getBoolean("can_write_ap_config", true)
        val mins = prefs.getInt("auto_off_min", 10).coerceIn(1, 30)
        val port = prefs.getInt("adb_port", 5555).coerceIn(1, 65535)
        val bandName = prefs.getString("band", WifiBand.BAND_5.name)
        val band = runCatching { WifiBand.valueOf(bandName ?: "") }.getOrDefault(WifiBand.BAND_5)
        val modeName = prefs.getString("mode", ShareMode.PERSISTENT.name)
        val savedMode = runCatching { ShareMode.valueOf(modeName ?: "") }.getOrDefault(ShareMode.PERSISTENT)
        val mode = if (!canWrite && savedMode == ShareMode.ONE_TIME) ShareMode.PERSISTENT else savedMode
        val widget = prefs.getBoolean("floating_widget", true)
        val bg = prefs.getBoolean("bg_service", true)
        val wx = prefs.getInt("widget_x", 36)
        val wy = prefs.getInt("widget_y", 140)

        _state.update {
            it.copy(
                ssid = ssid,
                persistentPassword = pass,
                isConfigVerified = isVerified,
                canWriteApConfig = canWrite,
                autoOffMinutes = mins,
                remainingSeconds = mins * 60,
                adbPort = port,
                band = band,
                shareMode = mode,
                floatingWidgetEnabled = widget,
                backgroundServiceEnabled = bg,
                widgetX = wx,
                widgetY = wy
            )
        }
    }

    fun savePrefs(context: Context) {
        val s = _state.value
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("ssid", s.ssid)
            .putString("password", s.persistentPassword)
            .putBoolean("is_config_verified", s.isConfigVerified)
            .putBoolean("can_write_ap_config", s.canWriteApConfig)
            .putInt("auto_off_min", s.autoOffMinutes)
            .putInt("adb_port", s.adbPort)
            .putString("band", s.band.name)
            .putString("mode", s.shareMode.name)
            .putBoolean("floating_widget", s.floatingWidgetEnabled)
            .putBoolean("bg_service", s.backgroundServiceEnabled)
            .putInt("widget_x", s.widgetX)
            .putInt("widget_y", s.widgetY)
            .apply()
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
