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
    val ssid: String = "BYD-ATTO3-WiFi",
    val persistentPassword: String = "BYD@2026Go",
    val oneTimePassword: String = generateOneTimePassword(),
    val autoOffMinutes: Int = 10,
    val remainingSeconds: Int = 600,
    val isAdbConnected: Boolean = false,
    val adbPort: Int = 5555,
    val adbLog: String = "กดปุ่ม 'เชื่อมต่อ Local ADB' เพื่อเด้งหน้าต่างอนุญาตบนจอ DiLink 3.0",
    val floatingWidgetEnabled: Boolean = true,
    val backgroundServiceEnabled: Boolean = true,
    val clients: List<ConnectedClient> = emptyList(),
    val lastStatusMessage: String = "พร้อมใช้งาน"
) {
    val activePassword: String
        get() = if (shareMode == ShareMode.ONE_TIME) oneTimePassword else persistentPassword

    val qrPayload: String
        get() = "WIFI:T:WPA;S:${ssid};P:${activePassword};;"
}

fun generateOneTimePassword(): String {
    val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    val suffix = (1..6).map { chars[Random.nextInt(chars.length)] }.joinToString("")
    return "TMP-$suffix"
}

object HotspotStore {
    private const val PREFS_NAME = "byd_hotspot_prefs"
    private val _state = MutableStateFlow(HotspotUiState())
    val state: StateFlow<HotspotUiState> = _state.asStateFlow()

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ssid = prefs.getString("ssid", "BYD-ATTO3-WiFi") ?: "BYD-ATTO3-WiFi"
        val pass = prefs.getString("password", "BYD@2026Go") ?: "BYD@2026Go"
        val mins = prefs.getInt("auto_off_min", 10).coerceIn(1, 30)
        val port = prefs.getInt("adb_port", 5555).coerceIn(1, 65535)
        val bandName = prefs.getString("band", WifiBand.BAND_5.name)
        val band = runCatching { WifiBand.valueOf(bandName ?: "") }.getOrDefault(WifiBand.BAND_5)
        val modeName = prefs.getString("mode", ShareMode.PERSISTENT.name)
        val mode = runCatching { ShareMode.valueOf(modeName ?: "") }.getOrDefault(ShareMode.PERSISTENT)
        val widget = prefs.getBoolean("floating_widget", true)
        val bg = prefs.getBoolean("bg_service", true)

        _state.update {
            it.copy(
                ssid = ssid,
                persistentPassword = pass,
                autoOffMinutes = mins,
                remainingSeconds = mins * 60,
                adbPort = port,
                band = band,
                shareMode = mode,
                floatingWidgetEnabled = widget,
                backgroundServiceEnabled = bg
            )
        }
    }

    fun savePrefs(context: Context) {
        val s = _state.value
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("ssid", s.ssid)
            .putString("password", s.persistentPassword)
            .putInt("auto_off_min", s.autoOffMinutes)
            .putInt("adb_port", s.adbPort)
            .putString("band", s.band.name)
            .putString("mode", s.shareMode.name)
            .putBoolean("floating_widget", s.floatingWidgetEnabled)
            .putBoolean("bg_service", s.backgroundServiceEnabled)
            .apply()
    }

    fun update(transform: (HotspotUiState) -> HotspotUiState) {
        _state.update(transform)
    }
}
