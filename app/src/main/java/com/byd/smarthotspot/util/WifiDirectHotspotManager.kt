package com.byd.smarthotspot.util

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.byd.smarthotspot.model.WifiBand

data class DirectGroupResult(
    val success: Boolean,
    val networkName: String = "",
    val passphrase: String = "",
    val ifaceName: String = "",
    val message: String = ""
)

object WifiDirectHotspotManager {

    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun ensureChannel(context: Context): Pair<WifiP2pManager?, WifiP2pManager.Channel?> {
        if (manager == null) {
            manager = context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        }
        if (channel == null && manager != null) {
            channel = manager?.initialize(context.applicationContext, Looper.getMainLooper(), null)
        }
        return manager to channel
    }

    private fun buildDirectSsid(rawSsid: String): String {
        val cleaned = rawSsid.trim()
            .replace(Regex("[^A-Za-z0-9_\\-]"), "")
            .ifEmpty { "BYD" }
        val prefixed = if (cleaned.startsWith("DIRECT-", ignoreCase = true) && cleaned.length >= 10) {
            cleaned
        } else {
            "DIRECT-BY-$cleaned"
        }
        return prefixed.take(32)
    }

    @SuppressLint("MissingPermission")
    fun startDirectGroup(
        context: Context,
        desiredSsid: String,
        desiredPassword: String,
        band: WifiBand,
        onResult: (DirectGroupResult) -> Unit
    ) {
        mainHandler.post {
            val (mgr, ch) = ensureChannel(context)
            if (mgr == null || ch == null) {
                onResult(DirectGroupResult(false, message = "อุปกรณ์นี้ไม่รองรับ Wi-Fi Direct"))
                return@post
            }

            // Clear any stale P2P group first, then create a fresh group
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    mainHandler.postDelayed({
                        createGroupInternal(mgr, ch, desiredSsid, desiredPassword, band, onResult)
                    }, 350L)
                }

                override fun onFailure(reason: Int) {
                    // Proceed even if no group existed previously
                    createGroupInternal(mgr, ch, desiredSsid, desiredPassword, band, onResult)
                }
            })
        }
    }

    @SuppressLint("MissingPermission")
    private fun createGroupInternal(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        desiredSsid: String,
        desiredPassword: String,
        band: WifiBand,
        onResult: (DirectGroupResult) -> Unit
    ) {
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                pollGroupInfo(mgr, ch, attemptsLeft = 6, onResult = onResult)
            }

            override fun onFailure(reason: Int) {
                val reasonText = when (reason) {
                    WifiP2pManager.P2P_UNSUPPORTED -> "ไม่รองรับ Wi-Fi Direct"
                    WifiP2pManager.BUSY -> "ระบบ Wi-Fi Direct กำลังยุ่ง ลองกดอีกครั้ง"
                    else -> "สร้างกลุ่ม Wi-Fi Direct ไม่สำเร็จ (code=$reason)"
                }
                onResult(DirectGroupResult(false, message = reasonText))
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val directSsid = buildDirectSsid(desiredSsid)
            val safePass = desiredPassword.trim().let {
                if (it.length in 8..63) it else "12345678"
            }
            val opBand = if (band == WifiBand.BAND_5) {
                WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
            } else {
                WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
            }
            val config = runCatching {
                WifiP2pConfig.Builder()
                    .setNetworkName(directSsid)
                    .setPassphrase(safePass)
                    .setGroupOperatingBand(opBand)
                    .build()
            }.getOrNull()

            if (config != null) {
                mgr.createGroup(ch, config, listener)
            } else {
                mgr.createGroup(ch, listener)
            }
        } else {
            mgr.createGroup(ch, listener)
        }
    }

    @SuppressLint("MissingPermission")
    private fun pollGroupInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        attemptsLeft: Int,
        onResult: (DirectGroupResult) -> Unit
    ) {
        mgr.requestGroupInfo(ch) { group ->
            if (group != null && !group.networkName.isNullOrBlank()) {
                val iface = group.`interface`.orEmpty()
                onResult(
                    DirectGroupResult(
                        success = true,
                        networkName = group.networkName.orEmpty(),
                        passphrase = group.passphrase.orEmpty(),
                        ifaceName = iface,
                        message = "เปิด Wi-Fi Direct สำเร็จ (${group.networkName})"
                    )
                )
            } else if (attemptsLeft > 1) {
                mainHandler.postDelayed({
                    pollGroupInfo(mgr, ch, attemptsLeft - 1, onResult)
                }, 400L)
            } else {
                onResult(
                    DirectGroupResult(
                        success = false,
                        message = "เปิด Wi-Fi Direct แล้วแต่ยังไม่ได้รับข้อมูลกลุ่ม — ลองเปิด Wi-Fi ของรถแล้วกดอีกครั้ง"
                    )
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stopDirectGroup(context: Context, onDone: ((Boolean) -> Unit)? = null) {
        mainHandler.post {
            val (mgr, ch) = ensureChannel(context)
            if (mgr == null || ch == null) {
                onDone?.invoke(false)
                return@post
            }
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    onDone?.invoke(true)
                }

                override fun onFailure(reason: Int) {
                    onDone?.invoke(true)
                }
            })
        }
    }
}
