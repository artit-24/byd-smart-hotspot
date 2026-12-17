package com.byd.smarthotspot.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.byd.smarthotspot.MainActivity
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.ShareMode
import com.byd.smarthotspot.model.WifiBand
import com.byd.smarthotspot.model.generateOneTimePassword
import com.byd.smarthotspot.util.QrCodeHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class FloatingWidgetService : Service() {

    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var qrOverlayView: LinearLayout? = null
    private var expanded = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var collectJob: Job? = null

    private lateinit var compactRow: LinearLayout
    private lateinit var expandedCol: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var metaText: TextView
    private lateinit var powerBtn: Button
    private lateinit var bandBtn: Button
    private lateinit var modeBtn: Button

    companion object {
        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            context.startService(Intent(context, FloatingWidgetService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingWidgetService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        buildFloatingWidget()
        collectJob = scope.launch {
            HotspotStore.state.collectLatest { updateUi() }
        }
    }

    private fun buildFloatingWidget() {
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 180
        }

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#E60F172A"))
            cornerRadius = 36f
            setStroke(2, Color.parseColor("#6606B6D4"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(24, 18, 24, 18)
        }

        // Compact Pill Row
        compactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dragIcon = TextView(this).apply {
            text = "⋮⋮ "
            textSize = 16f
            setTextColor(Color.parseColor("#94A3B8"))
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(8, 0, 16, 0)
        }

        statusText = TextView(this).apply {
            text = "Hotspot ปิด"
            textSize = 13f
            setTextColor(Color.WHITE)
        }
        metaText = TextView(this).apply {
            text = "5G • 0 เครื่อง"
            textSize = 11f
            setTextColor(Color.parseColor("#67E8F9"))
        }
        infoCol.addView(statusText)
        infoCol.addView(metaText)

        val expandBtn = Button(this).apply {
            text = "ขยาย"
            textSize = 11f
            setTextColor(Color.parseColor("#0F172A"))
            setBackgroundColor(Color.parseColor("#22D3EE"))
            setOnClickListener {
                expanded = !expanded
                expandedCol.visibility = if (expanded) View.VISIBLE else View.GONE
                text = if (expanded) "ย่อ" else "ขยาย"
            }
        }

        compactRow.addView(dragIcon)
        compactRow.addView(infoCol)
        compactRow.addView(expandBtn)

        // Expanded Panel
        expandedCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 16, 0, 0)
        }

        powerBtn = Button(this).apply {
            text = "เปิด Hotspot"
            textSize = 12f
            setOnClickListener { HotspotService.toggleHotspot(this@FloatingWidgetService) }
        }
        bandBtn = Button(this).apply {
            text = "คลื่น: 5 GHz"
            textSize = 12f
            setOnClickListener {
                HotspotStore.update {
                    it.copy(band = if (it.band == WifiBand.BAND_5) WifiBand.BAND_2_4 else WifiBand.BAND_5)
                }
                HotspotStore.savePrefs(this@FloatingWidgetService)
            }
        }
        modeBtn = Button(this).apply {
            text = "โหมด: ต่อเนื่อง"
            textSize = 12f
            setOnClickListener {
                HotspotStore.update {
                    val next = if (it.shareMode == ShareMode.PERSISTENT) ShareMode.ONE_TIME else ShareMode.PERSISTENT
                    it.copy(
                        shareMode = next,
                        oneTimePassword = if (next == ShareMode.ONE_TIME) generateOneTimePassword() else it.oneTimePassword
                    )
                }
                HotspotStore.savePrefs(this@FloatingWidgetService)
            }
        }
        val qrBtn = Button(this).apply {
            text = "ดู QR Code ด่วน"
            textSize = 12f
            setOnClickListener { showQuickQrOverlay(layoutType) }
        }
        val openFullBtn = Button(this).apply {
            text = "เปิดแอปเต็มหน้าจอ"
            textSize = 12f
            setOnClickListener {
                val intent = Intent(this@FloatingWidgetService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(intent)
            }
        }

        expandedCol.addView(powerBtn)
        expandedCol.addView(bandBtn)
        expandedCol.addView(modeBtn)
        expandedCol.addView(qrBtn)
        expandedCol.addView(openFullBtn)

        root.addView(compactRow)
        root.addView(expandedCol)

        // Smooth drag-to-move touch listener
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        compactRow.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    runCatching { windowManager?.updateViewLayout(root, params) }
                    true
                }
                else -> false
            }
        }

        rootView = root
        runCatching { windowManager?.addView(root, params) }
    }

    private fun showQuickQrOverlay(layoutType: Int) {
        if (qrOverlayView != null) {
            runCatching { windowManager?.removeView(qrOverlayView) }
            qrOverlayView = null
        }
        val s = HotspotStore.state.value
        val qrBitmap = QrCodeHelper.generateBitmap(s.qrPayload, 420)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(32, 28, 32, 24)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F50F172A"))
                cornerRadius = 40f
                setStroke(3, Color.parseColor("#22D3EE"))
            }
        }

        val title = TextView(this).apply {
            text = "สแกนเชื่อมต่อ ${s.ssid}"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        }
        val img = ImageView(this).apply {
            setImageBitmap(qrBitmap)
            setPadding(12, 12, 12, 12)
            setBackgroundColor(Color.WHITE)
        }
        val passTv = TextView(this).apply {
            text = "รหัสผ่าน: ${s.activePassword} (${s.band.label})"
            textSize = 12f
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(0, 12, 0, 12)
        }
        val closeBtn = Button(this).apply {
            text = "ปิดหน้าต่าง"
            setOnClickListener {
                runCatching { windowManager?.removeView(card) }
                qrOverlayView = null
            }
        }

        card.addView(title)
        card.addView(img)
        card.addView(passTv)
        card.addView(closeBtn)

        qrOverlayView = card
        runCatching { windowManager?.addView(card, params) }
    }

    private fun updateUi() {
        val s = HotspotStore.state.value
        val mm = s.remainingSeconds / 60
        val ss = s.remainingSeconds % 60
        statusText.text = if (s.isHotspotOn) "เปิดอยู่ (${String.format("%02d:%02d", mm, ss)})" else "ปิดอยู่"
        metaText.text = "${s.band.shortLabel} • ${s.clients.size} เครื่อง"
        powerBtn.text = if (s.isHotspotOn) "ปิด Hotspot" else "เปิด Hotspot"
        bandBtn.text = "คลื่น: ${s.band.label}"
        modeBtn.text = if (s.shareMode == ShareMode.ONE_TIME) "โหมด: ครั้งเดียว" else "โหมด: ต่อเนื่อง"
    }

    override fun onDestroy() {
        collectJob?.cancel()
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        qrOverlayView?.let { runCatching { windowManager?.removeView(it) } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
