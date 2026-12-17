package com.byd.smarthotspot.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.service.FloatingWidgetService
import com.byd.smarthotspot.service.HotspotService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            HotspotStore.load(context)
            val s = HotspotStore.state.value
            if (s.backgroundServiceEnabled) {
                HotspotService.start(context)
            }
            if (s.floatingWidgetEnabled) {
                FloatingWidgetService.start(context)
            }
        }
    }
}
