package com.byd.smarthotspot

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.service.FloatingWidgetService
import com.byd.smarthotspot.service.HotspotService

/**
 * Lightweight transparent launcher Activity:
 * Opens the floating popup widget directly without any full-screen UI
 * and excludes itself from Recent Apps so Clear-All does not kill the hotspot.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_LOCATION = 1002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HotspotStore.load(this)

        // Always start background HotspotService (handles ADB auto-connect & background permissions)
        HotspotService.start(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }
            finish()
            return
        }

        HotspotStore.update { it.copy(floatingWidgetEnabled = true) }
        HotspotStore.savePrefs(this)
        FloatingWidgetService.start(this, expand = true)

        // Ensure Location + Background Location permissions are granted for Android 10 Wi-Fi Direct / SSID
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }

        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_LOCATION)
        } else {
            finish()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        finish()
    }
}
