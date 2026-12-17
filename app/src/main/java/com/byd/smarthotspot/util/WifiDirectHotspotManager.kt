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
    val message: String = "",
    val errorDetail: String = ""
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
            .replace(Regex("^DIRECT-[A-Za-z0-9]{2}-", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[^A-Za-z0-9_\\- ]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { "EV-Hotspot" }
        return "DIRECT-01-$cleaned".take(32)
    }

    private fun reasonLabel(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED ($reason)"
        WifiP2pManager.BUSY -> "BUSY ($reason)"
        WifiP2pManager.ERROR -> "ERROR ($reason)"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS ($reason)"
        else -> "CODE_$reason"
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
                onResult(
                    DirectGroupResult(
                        success = false,
                        message = "Wi-Fi Direct not supported",
                        errorDetail = "WifiP2pManager or Channel is null"
                    )
                )
                return@post
            }

            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    mainHandler.postDelayed({
                        createGroupWithFallback(mgr, ch, desiredSsid, desiredPassword, band, onResult)
                    }, 350L)
                }

                override fun onFailure(reason: Int) {
                    createGroupWithFallback(mgr, ch, desiredSsid, desiredPassword, band, onResult)
                }
            })
        }
    }

    @SuppressLint("MissingPermission")
    private fun createGroupWithFallback(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        desiredSsid: String,
        desiredPassword: String,
        band: WifiBand,
        onResult: (DirectGroupResult) -> Unit
    ) {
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
                mgr.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        pollGroupInfo(mgr, ch, attemptsLeft = 10, note = "custom-config", onResult = onResult)
                    }

                    override fun onFailure(reason: Int) {
                        val firstErr = "custom createGroup failed: ${reasonLabel(reason)}"
                        mainHandler.postDelayed({
                            createLegacyGroup(mgr, ch, firstErr, onResult)
                        }, 300L)
                    }
                })
                return
            }
        }
        createLegacyGroup(mgr, ch, "", onResult)
    }

    @SuppressLint("MissingPermission")
    private fun createLegacyGroup(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        previousError: String,
        onResult: (DirectGroupResult) -> Unit
    ) {
        mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                pollGroupInfo(mgr, ch, attemptsLeft = 10, note = "legacy-fallback", onResult = onResult)
            }

            override fun onFailure(reason: Int) {
                val err = reasonLabel(reason)
                val fullErr = if (previousError.isNotBlank()) "$previousError | legacy: $err" else "legacy: $err"
                onResult(DirectGroupResult(false, message = "Wi-Fi Direct error ($err)", errorDetail = fullErr))
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun pollGroupInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        attemptsLeft: Int,
        note: String,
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
                        message = "OK (${group.networkName})",
                        errorDetail = "OK ($note, iface=$iface)"
                    )
                )
            } else if (attemptsLeft > 1) {
                mainHandler.postDelayed({
                    pollGroupInfo(mgr, ch, attemptsLeft - 1, note, onResult)
                }, 400L)
            } else {
                onResult(
                    DirectGroupResult(
                        success = false,
                        message = "Group info timeout",
                        errorDetail = "requestGroupInfo returned null ($note)"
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
