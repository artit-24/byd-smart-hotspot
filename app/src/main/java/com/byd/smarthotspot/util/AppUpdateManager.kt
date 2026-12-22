package com.byd.smarthotspot.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

data class AppUpdateInfo(
    val versionName: String,
    val tagName: String,
    val releaseNotes: String,
    val apkName: String,
    val apkUrl: String,
    val apkSizeBytes: Long
)

/**
 * Lightweight zero-dependency GitHub Releases OTA updater.
 * - Auto-checks once per day (respects skipped version)
 * - Manual checks always hit GitHub Releases API
 * - Downloads APK to cacheDir/updates/ and opens Android's installer via FileProvider
 */
object AppUpdateManager {

    private const val RELEASES_LATEST_URL =
        "https://api.github.com/repos/artit-24/byd-smart-hotspot/releases/latest"

    private const val PREFS_NAME = "byd_update_prefs"
    private const val KEY_LAST_CHECK_DATE = "last_check_date"
    private const val KEY_SKIPPED_VERSION = "skipped_version"

    private val mainHandler = Handler(Looper.getMainLooper())

    fun getCurrentVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "0.0.0" }
    }

    fun skipVersion(context: Context, versionName: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SKIPPED_VERSION, normalizeVersion(versionName))
            .apply()
    }

    fun checkForUpdate(
        context: Context,
        force: Boolean = false,
        onResult: (update: AppUpdateInfo?, error: String?) -> Unit
    ) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

        if (!force && prefs.getString(KEY_LAST_CHECK_DATE, null) == today) {
            return
        }

        thread(name = "byd-update-check") {
            try {
                val conn = (URL(RELEASES_LATEST_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "BYD-Smart-Hotspot-Updater")
                }

                val bodyText = try {
                    if (conn.responseCode !in 200..299) {
                        throw IllegalStateException("HTTP ${conn.responseCode}")
                    }
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } finally {
                    conn.disconnect()
                }

                prefs.edit().putString(KEY_LAST_CHECK_DATE, today).apply()

                val json = JSONObject(bodyText)
                val tag = json.optString("tag_name", "").trim()
                val remoteVer = normalizeVersion(tag)
                val localVer = normalizeVersion(getCurrentVersionName(appContext))

                val assets = json.optJSONArray("assets")
                var apkName = ""
                var apkUrl = ""
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkName = name
                            apkUrl = a.optString("browser_download_url", "")
                            apkSize = a.optLong("size", 0L)
                            break
                        }
                    }
                }

                val notes = json.optString("body", "").trim()
                val skipped = prefs.getString(KEY_SKIPPED_VERSION, "").orEmpty()

                val isNewer = compareVersions(remoteVer, localVer) > 0
                if (isNewer && apkUrl.isNotBlank() && (force || skipped != remoteVer)) {
                    val info = AppUpdateInfo(
                        versionName = remoteVer,
                        tagName = tag.ifBlank { "v$remoteVer" },
                        releaseNotes = notes,
                        apkName = apkName.ifBlank { "BYD-Smart-Hotspot-v$remoteVer.apk" },
                        apkUrl = apkUrl,
                        apkSizeBytes = apkSize
                    )
                    mainHandler.post { onResult(info, null) }
                } else {
                    mainHandler.post { onResult(null, null) }
                }
            } catch (e: Exception) {
                mainHandler.post { onResult(null, e.message ?: "network error") }
            }
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }
    }

    fun downloadAndInstall(
        context: Context,
        info: AppUpdateInfo,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        val appContext = context.applicationContext
        thread(name = "byd-update-download") {
            try {
                val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
                val targetFile = File(updatesDir, "update.apk")
                if (targetFile.exists()) targetFile.delete()

                var currentUrl = info.apkUrl
                var redirects = 0
                var conn: HttpURLConnection

                while (true) {
                    conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 12000
                        readTimeout = 20000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "BYD-Smart-Hotspot-Updater")
                    }
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location")
                        conn.disconnect()
                        if (loc.isNullOrBlank() || ++redirects > 5) {
                            throw IllegalStateException("Redirect failed ($code)")
                        }
                        currentUrl = loc
                        continue
                    }
                    if (code !in 200..299) {
                        conn.disconnect()
                        throw IllegalStateException("HTTP $code")
                    }
                    break
                }

                try {
                    val contentLength = conn.contentLengthLong.let {
                        if (it > 0L) it else info.apkSizeBytes
                    }
                    var totalRead = 0L
                    var lastPct = -1
                    val buffer = ByteArray(16 * 1024)

                    conn.inputStream.use { input ->
                        FileOutputStream(targetFile).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                totalRead += read
                                val pct = if (contentLength > 0L) {
                                    ((totalRead * 100L) / contentLength).toInt().coerceIn(0, 100)
                                } else {
                                    0
                                }
                                if (pct != lastPct) {
                                    lastPct = pct
                                    val snapshotRead = totalRead
                                    mainHandler.post {
                                        onProgress(pct, snapshotRead, contentLength)
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                } finally {
                    conn.disconnect()
                }

                mainHandler.post {
                    onComplete()
                    launchApkInstaller(appContext, targetFile)
                }
            } catch (e: Exception) {
                mainHandler.post { onError(e.message ?: "download failed") }
            }
        }
    }

    private fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun normalizeVersion(v: String): String {
        return v.trim().removePrefix("v").removePrefix("V")
            .substringBefore("-")
            .substringBefore("+")
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
