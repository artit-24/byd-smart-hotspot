package com.byd.smarthotspot

import android.app.Activity
import android.content.Intent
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
        } else {
            FloatingWidgetService.start(this, expand = true)
        }

        finish()
    }
}
