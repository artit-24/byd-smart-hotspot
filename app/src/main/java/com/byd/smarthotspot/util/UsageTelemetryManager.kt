package com.byd.smarthotspot.util

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Lightweight, privacy-friendly daily heartbeat to a private Google Sheets Apps Script endpoint.
 * Sends ONLY anonymous technical info once per day (no GPS, no phone number, no Wi-Fi SSID/password).
 * Stays completely idle (no network call) until TELEMETRY_URL is filled in.
 */
object UsageTelemetryManager {

    // Paste your deployed Google Apps Script Web App URL here when ready:
    private const val TELEMETRY_URL = "https://script.google.com/macros/s/AKfycbxOyjSHetbxXNzukoWTj_P6ktggoTSCfCda47kTihE5quhA1wgT3r9qSBJKw3T9s301pw/exec"

    private const val PREFS_NAME = "byd_telemetry_prefs"
    private const val KEY_LAST_PING_DATE = "last_ping_date"

    fun pingIfNeeded(context: Context) {
        if (TELEMETRY_URL.isBlank() || !TELEMETRY_URL.startsWith("https://")) return

        val appContext = context.applicationContext
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_LAST_PING_DATE, null) == today) return

        thread(name = "byd-telemetry-ping") {
            runCatching {
                val versionName = runCatching {
                    appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
                }.getOrNull().orEmpty().ifBlank { "unknown" }

                val payload = JSONObject().apply {
                    put("deviceId", DonateReminderManager.getDeviceId(appContext))
                    put("version", versionName)
                    put("android", Build.VERSION.RELEASE ?: "")
                    put("sdk", Build.VERSION.SDK_INT)
                    put("model", Build.MODEL ?: "")
                    put("date", today)
                }

                val conn = (URL(TELEMETRY_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    instanceFollowRedirects = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }

                try {
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                        writer.write(payload.toString())
                        writer.flush()
                    }
                    val code = conn.responseCode
                    if (code in 200..399) {
                        prefs.edit().putString(KEY_LAST_PING_DATE, today).apply()
                    }
                } finally {
                    conn.disconnect()
                }
            }
        }
    }
}
