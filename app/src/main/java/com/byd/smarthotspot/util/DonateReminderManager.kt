package com.byd.smarthotspot.util

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.ceil
import kotlin.random.Random

/**
 * Manages the friendly 7-day reminder / 1-month (30-day) donate unlock cycle.
 * - First install (or reinstall after uninstall): 7 days before the first donate popup.
 * - Every 7 days: shows a skippable PromptPay donate popup (voluntary amount).
 * - Valid unlock code bound to Device ID + month: hides popup for 30 days (1 month),
 *   then automatically resumes the 7-day reminder cycle.
 */
object DonateReminderManager {

    private const val PREFS_NAME = "byd_donate_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_NEXT_PROMPT_MS = "next_prompt_ms"
    private const val KEY_IS_SUPPORTER = "is_supporter_period"
    private const val KEY_USED_CODES = "used_unlock_codes"

    private const val SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L
    private const val THIRTY_DAYS_MS = 30L * 24L * 60L * 60L * 1000L

    // Must match docs/unlock-admin.html identically
    private const val CODE_SALT = "BYD-EVHS-PARTIT-2026-V33"

    const val LINE_OPENCHAT_URL =
        "https://line.me/ti/g2/BfC3RcJ534_DymvxybFsgyGkmiW3jZyIyST1cQ?utm_source=invitation&utm_medium=link_copy&utm_campaign=default"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        val p = prefs(context)
        val saved = p.getString(KEY_DEVICE_ID, null)
        if (!saved.isNullOrBlank()) return saved

        val rawId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()

        val generated = if (rawId.isNotBlank()) {
            "EV-" + sha256Hex("ID:$rawId").take(6)
        } else {
            val rnd = Random.nextInt(0x100000, 0xFFFFFF).toString(16).uppercase(Locale.US)
            "EV-$rnd"
        }
        p.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    fun ensureInitialized(context: Context) {
        val p = prefs(context)
        if (!p.contains(KEY_NEXT_PROMPT_MS)) {
            p.edit()
                .putLong(KEY_NEXT_PROMPT_MS, System.currentTimeMillis() + SEVEN_DAYS_MS)
                .putBoolean(KEY_IS_SUPPORTER, false)
                .apply()
        }
    }

    fun shouldShowPopup(context: Context): Boolean {
        ensureInitialized(context)
        val nextMs = prefs(context).getLong(KEY_NEXT_PROMPT_MS, 0L)
        return System.currentTimeMillis() >= nextMs
    }

    fun defer7Days(context: Context) {
        prefs(context).edit()
            .putLong(KEY_NEXT_PROMPT_MS, System.currentTimeMillis() + SEVEN_DAYS_MS)
            .putBoolean(KEY_IS_SUPPORTER, false)
            .apply()
    }

    fun verifyAndUnlock30Days(context: Context, rawCode: String): Boolean {
        val clean = rawCode.trim().uppercase(Locale.US).replace("-", "").replace(" ", "")
        if (clean.length != 8) return false

        val p = prefs(context)
        val used = p.getStringSet(KEY_USED_CODES, emptySet()).orEmpty()
        if (used.contains(clean)) return false

        val deviceId = getDeviceId(context)
        val validMonths = listOf(monthKey(0), monthKey(-1), monthKey(1))
        val matched = validMonths.any { ym -> computeUnlockCode(deviceId, ym) == clean }
        if (!matched) return false

        val newUsed = used.toMutableSet().apply { add(clean) }
        p.edit()
            .putLong(KEY_NEXT_PROMPT_MS, System.currentTimeMillis() + THIRTY_DAYS_MS)
            .putBoolean(KEY_IS_SUPPORTER, true)
            .putStringSet(KEY_USED_CODES, newUsed)
            .apply()
        return true
    }

    fun getStatusBadge(context: Context, isTh: Boolean): String {
        ensureInitialized(context)
        val p = prefs(context)
        val nextMs = p.getLong(KEY_NEXT_PROMPT_MS, 0L)
        val isSupporter = p.getBoolean(KEY_IS_SUPPORTER, false)
        val diffMs = nextMs - System.currentTimeMillis()
        if (diffMs <= 0L) {
            return if (isTh) "ครบกำหนดแจ้งเตือนโดเนท" else "Donate reminder ready"
        }
        val days = ceil(diffMs / 86_400_000.0).toInt().coerceAtLeast(1)
        return if (isSupporter) {
            if (isTh) "ขอบคุณที่สนับสนุน • เหลือ $days วัน" else "Supporter • $days d left"
        } else {
            if (isTh) "ทดลองใช้ • เหลือ $days วัน" else "Trial • $days d left"
        }
    }

    private fun monthKey(monthOffset: Int): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.MONTH, monthOffset)
        return SimpleDateFormat("yyyy-MM", Locale.US).format(cal.time)
    }

    fun computeUnlockCode(deviceId: String, yearMonth: String): String {
        val payload = "${deviceId.trim().uppercase(Locale.US)}|${yearMonth.trim()}|$CODE_SALT"
        return sha256Hex(payload).take(8)
    }

    private fun sha256Hex(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789ABCDEF"[v ushr 4])
            sb.append("0123456789ABCDEF"[v and 0x0F])
        }
        return sb.toString()
    }
}
