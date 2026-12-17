package com.byd.smarthotspot.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.byd.smarthotspot.MainActivity
import com.byd.smarthotspot.R
import com.byd.smarthotspot.model.HotspotMode
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.ShareMode
import com.byd.smarthotspot.model.WifiBand
import com.byd.smarthotspot.model.formatBytes
import com.byd.smarthotspot.model.formatSpeed
import com.byd.smarthotspot.model.generateOneTimePassword
import com.byd.smarthotspot.model.todayDisplayDate
import com.byd.smarthotspot.util.QrCodeHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

class FloatingWidgetService : Service() {

    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var qrOverlayView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateCollectJob: Job? = null
    private var telemetryCollectJob: Job? = null

    private lateinit var compactRow: LinearLayout
    private lateinit var expandedCol: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var metaText: TextView
    private lateinit var quickPowerBtn: ImageView
    private lateinit var expandToggleBtn: ImageView

    // 3-Mode Toggles: Bluetooth, Wi-Fi, Wi-Fi Direct
    private lateinit var btModeBtn: TextView
    private lateinit var wifiModeBtn: TextView
    private lateinit var directModeBtn: TextView

    // Wi-Fi Direct Data Telemetry sub-panel
    private lateinit var speedDownText: TextView
    private lateinit var speedUpText: TextView
    private lateinit var usageTodayText: TextView
    private lateinit var usageTotalText: TextView
    private lateinit var usageDateRangeText: TextView

    // Quick controls
    private lateinit var bandChip: TextView
    private lateinit var modeChip: TextView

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
        HotspotStore.load(this)
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        buildFloatingWidget()
        stateCollectJob = scope.launch {
            HotspotStore.state.collectLatest { updateStateUi() }
        }
        telemetryCollectJob = scope.launch {
            HotspotStore.telemetry.collectLatest { updateTelemetryUi() }
        }
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun pillDrawable(
        fillColor: String,
        strokeColor: String? = null,
        strokeWidthDp: Int = 1,
        radiusDp: Int = 16
    ): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(fillColor))
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) {
            setStroke(dp(strokeWidthDp), Color.parseColor(strokeColor))
        }
    }

    private fun gradientPillDrawable(
        startColor: String,
        endColor: String,
        strokeColor: String? = null,
        radiusDp: Int = 20
    ): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.parseColor(startColor), Color.parseColor(endColor))
    ).apply {
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) {
            setStroke(dp(1), Color.parseColor(strokeColor))
        }
    }

    private fun makeChipButton(
        label: String,
        fillHex: String,
        strokeHex: String,
        textHex: String,
        textSp: Float = 11f,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        textSize = textSp
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor(textHex))
        background = pillDrawable(fillHex, strokeHex, 1, 12)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun attachDragListener(handle: View, onTap: (() -> Unit)? = null) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false
        val dragThreshold = dp(8)

        handle.setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            val root = rootView ?: return@setOnTouchListener false
            val dm = resources.displayMetrics

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!isDragging && (abs(dx) > dragThreshold || abs(dy) > dragThreshold)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val maxX = (dm.widthPixels - root.width).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - root.height).coerceAtLeast(0)
                        lp.x = (initialX + dx).coerceIn(0, maxX)
                        lp.y = (initialY + dy).coerceIn(0, maxY)
                        runCatching { windowManager?.updateViewLayout(root, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) {
                        HotspotStore.saveWidgetPosition(this@FloatingWidgetService, lp.x, lp.y)
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        onTap?.invoke()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun buildFloatingWidget() {
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val s = HotspotStore.state.value
        val t = HotspotStore.telemetry.value
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = s.widgetX
            y = s.widgetY
        }
        params = lp

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientPillDrawable("#F5070D1B", "#F0101B33", "#99D4AF37", 24)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = dp(14).toFloat()
            }
        }

        // ---- COMPACT PILL ROW ----
        compactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val grip = ImageView(this).apply {
            setImageResource(R.drawable.ic_drag_dots)
            setColorFilter(Color.parseColor("#D4AF37"))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(22)).apply {
                marginEnd = dp(5)
            }
        }

        quickPowerBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_power)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = pillDrawable("#162036", "#475569", 1, 20)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener { HotspotService.toggleHotspot(this@FloatingWidgetService) }
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
        }

        val statusLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        statusDot = View(this).apply {
            background = pillDrawable("#64748B", null, 0, 5)
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(6)
            }
        }

        statusText = TextView(this).apply {
            text = "ปิดอยู่"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        statusLine.addView(statusDot)
        statusLine.addView(statusText)

        metaText = TextView(this).apply {
            text = "Wi-Fi Direct • 5G"
            textSize = 10f
            setTextColor(Color.parseColor("#67E8F9"))
        }
        infoCol.addView(statusLine)
        infoCol.addView(metaText)

        expandToggleBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_down)
            setColorFilter(Color.parseColor("#070D1B"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = gradientPillDrawable("#E2B857", "#00E5FF", null, 14)
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { toggleExpanded() }
        }

        compactRow.addView(grip)
        compactRow.addView(quickPowerBtn)
        compactRow.addView(infoCol)
        compactRow.addView(expandToggleBtn)
        attachDragListener(compactRow) { toggleExpanded() }

        // ---- EXPANDED CONTROL CENTER ----
        expandedCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(10), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(292), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#33D4AF37"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply { bottomMargin = dp(10) }
        }
        expandedCol.addView(divider)

        val modeLabel = TextView(this).apply {
            text = "โหมดการเชื่อมต่อ"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E2B857"))
            setPadding(dp(2), 0, 0, dp(6))
        }
        attachDragListener(modeLabel)
        expandedCol.addView(modeLabel)

        val radioRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        btModeBtn = makeChipButton("บลูทูธ", "#131F36", "#334155", "#CBD5E1", 11f) {
            HotspotService.toggleBluetooth(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }

        wifiModeBtn = makeChipButton("Wi-Fi", "#131F36", "#334155", "#CBD5E1", 11f) {
            HotspotService.toggleSystemWifi(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }

        directModeBtn = makeChipButton("Wi-Fi Direct", "#131F36", "#334155", "#CBD5E1", 11f) {
            HotspotStore.update { it.copy(hotspotMode = HotspotMode.WIFI_DIRECT) }
            HotspotStore.savePrefs(this@FloatingWidgetService)
            HotspotService.toggleHotspot(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f)
        }

        radioRow.addView(btModeBtn)
        radioRow.addView(wifiModeBtn)
        radioRow.addView(directModeBtn)
        expandedCol.addView(radioRow)

        val telemetryCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#CC0B1426", "#4D00E5FF", 1, 16)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val telHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val telTitle = TextView(this).apply {
            text = "ฮอตสปอต Wi-Fi Direct"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E2B857"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val resetBtn = TextView(this).apply {
            text = "รีเซ็ตเริ่มนับใหม่"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FDA4AF"))
            background = pillDrawable("#331824", "#F43F5E", 1, 10)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            isClickable = true
            setOnClickListener { HotspotService.resetUsage(this@FloatingWidgetService) }
        }
        telHeader.addView(telTitle)
        telHeader.addView(resetBtn)
        telemetryCard.addView(telHeader)

        val speedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        speedDownText = TextView(this).apply {
            text = "ดาวน์โหลด: 0 B/s"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#34D399"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        speedUpText = TextView(this).apply {
            text = "อัปโหลด: 0 B/s"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        speedRow.addView(speedDownText)
        speedRow.addView(speedUpText)
        telemetryCard.addView(speedRow)

        val usageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(4))
        }
        usageTodayText = TextView(this).apply {
            text = "วันนี้: 0 B"
            textSize = 10.5f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        usageTotalText = TextView(this).apply {
            text = "รวมทั้งหมด: 0 B"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FDE68A"))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        usageRow.addView(usageTodayText)
        usageRow.addView(usageTotalText)
        telemetryCard.addView(usageRow)

        usageDateRangeText = TextView(this).apply {
            text = "ตั้งแต่ ${t.usageStartDate} ถึง ${todayDisplayDate()}"
            textSize = 9.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        telemetryCard.addView(usageDateRangeText)
        expandedCol.addView(telemetryCard)

        val rowChips1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        bandChip = makeChipButton("คลื่น: 5 GHz", "#13223B", "#2A446B", "#67E8F9") {
            HotspotStore.update {
                it.copy(band = if (it.band == WifiBand.BAND_5) WifiBand.BAND_2_4 else WifiBand.BAND_5)
            }
            HotspotStore.savePrefs(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        modeChip = makeChipButton("ต่อเนื่อง", "#102A28", "#10B981", "#6EE7B7") {
            HotspotStore.update {
                val next = if (it.shareMode == ShareMode.PERSISTENT) ShareMode.ONE_TIME else ShareMode.PERSISTENT
                it.copy(
                    shareMode = next,
                    oneTimePassword = if (next == ShareMode.ONE_TIME) generateOneTimePassword() else it.oneTimePassword
                )
            }
            HotspotStore.savePrefs(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        rowChips1.addView(bandChip)
        rowChips1.addView(modeChip)
        expandedCol.addView(rowChips1)

        val rowChips2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val qrBtn = makeChipButton("QR ด่วน", "#0D2B3E", "#00E5FF", "#E0F2FE") {
            showQuickQrOverlay(layoutType)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val openFullBtn = makeChipButton("เปิดแอปเต็มจอ", "#1A2336", "#D4AF37", "#FDE68A") {
            val intent = Intent(this@FloatingWidgetService, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        rowChips2.addView(qrBtn)
        rowChips2.addView(openFullBtn)
        expandedCol.addView(rowChips2)

        root.addView(compactRow)
        root.addView(expandedCol)

        rootView = root
        runCatching { windowManager?.addView(root, lp) }
    }

    private fun toggleExpanded() {
        expanded = !expanded
        expandedCol.visibility = if (expanded) View.VISIBLE else View.GONE
        expandToggleBtn.setImageResource(if (expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down)
        val root = rootView
        val lp = params
        if (root != null && lp != null) {
            runCatching { windowManager?.updateViewLayout(root, lp) }
        }
    }

    private fun showQuickQrOverlay(layoutType: Int) {
        if (qrOverlayView != null) {
            runCatching { windowManager?.removeView(qrOverlayView) }
            qrOverlayView = null
        }
        val s = HotspotStore.state.value
        val qrBitmap = QrCodeHelper.generateBitmap(s.qrPayload, 440)

        val qrParams = WindowManager.LayoutParams(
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
            setPadding(dp(22), dp(18), dp(22), dp(16))
            background = gradientPillDrawable("#F8070D1B", "#F5101B33", "#B3D4AF37", 28)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = dp(18).toFloat()
            }
        }

        val title = TextView(this).apply {
            text = if (s.isLiveBroadcasting) {
                "พร้อมสแกน • ${s.hotspotMode.label}"
            } else {
                "ยังไม่ได้เปิดปล่อยสัญญาณ • กดเปิดก่อนสแกน"
            }
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (s.isLiveBroadcasting) "#34D399" else "#FCD34D"))
            setPadding(0, 0, 0, dp(10))
        }
        val qrFrame = LinearLayout(this).apply {
            background = pillDrawable("#FFFFFF", null, 0, 18)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            alpha = if (s.isLiveBroadcasting) 1f else 0.45f
        }
        val img = ImageView(this).apply {
            setImageBitmap(qrBitmap)
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(200))
        }
        qrFrame.addView(img)

        val ssidTv = TextView(this).apply {
            text = "ชื่อ: ${s.displaySsid}"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, dp(10), 0, dp(2))
        }
        val passTv = TextView(this).apply {
            text = "รหัสผ่าน: ${s.displayPassword}"
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(0, 0, 0, dp(12))
        }
        val closeBtn = makeChipButton("ปิดหน้าต่าง", "#1E293B", "#D4AF37", "#FFFFFF", 12f) {
            runCatching { windowManager?.removeView(card) }
            qrOverlayView = null
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(160), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        card.addView(title)
        card.addView(qrFrame)
        card.addView(ssidTv)
        card.addView(passTv)
        card.addView(closeBtn)

        qrOverlayView = card
        runCatching { windowManager?.addView(card, qrParams) }
    }

    /**
     * Updates button drawables & mode styling ONLY when low-frequency state changes.
     */
    private fun updateStateUi() {
        val s = HotspotStore.state.value

        when {
            s.isTogglingHotspot -> {
                statusDot.background = pillDrawable("#F59E0B", null, 0, 5)
                quickPowerBtn.background = pillDrawable("#33250B", "#F59E0B", 1, 20)
                quickPowerBtn.setColorFilter(Color.parseColor("#FDE68A"))
            }
            s.isHotspotOn -> {
                statusDot.background = pillDrawable("#10B981", null, 0, 5)
                quickPowerBtn.background = gradientPillDrawable("#00E5FF", "#10B981", null, 20)
                quickPowerBtn.setColorFilter(Color.parseColor("#070D1B"))
            }
            else -> {
                statusDot.background = pillDrawable("#64748B", null, 0, 5)
                quickPowerBtn.background = pillDrawable("#162036", "#475569", 1, 20)
                quickPowerBtn.setColorFilter(Color.WHITE)
            }
        }

        if (s.isBluetoothOn) {
            btModeBtn.background = pillDrawable("#172554", "#3B82F6", 1, 12)
            btModeBtn.setTextColor(Color.parseColor("#93C5FD"))
        } else {
            btModeBtn.background = pillDrawable("#131F36", "#334155", 1, 12)
            btModeBtn.setTextColor(Color.parseColor("#94A3B8"))
        }

        if (s.isSystemWifiOn) {
            wifiModeBtn.background = pillDrawable("#083344", "#06B6D4", 1, 12)
            wifiModeBtn.setTextColor(Color.parseColor("#67E8F9"))
        } else {
            wifiModeBtn.background = pillDrawable("#131F36", "#334155", 1, 12)
            wifiModeBtn.setTextColor(Color.parseColor("#94A3B8"))
        }

        if (s.isHotspotOn && s.hotspotMode == HotspotMode.WIFI_DIRECT) {
            directModeBtn.background = gradientPillDrawable("#0F3D34", "#1C364A", "#E2B857", 12)
            directModeBtn.setTextColor(Color.parseColor("#FDE68A"))
        } else {
            directModeBtn.background = pillDrawable("#131F36", "#334155", 1, 12)
            directModeBtn.setTextColor(Color.parseColor("#CBD5E1"))
        }

        bandChip.text = "คลื่น: ${s.band.label}"
        if (s.shareMode == ShareMode.ONE_TIME) {
            modeChip.text = "ครั้งเดียว"
            modeChip.background = pillDrawable("#33250B", "#F59E0B", 1, 12)
            modeChip.setTextColor(Color.parseColor("#FCD34D"))
        } else {
            modeChip.text = "ต่อเนื่อง"
            modeChip.background = pillDrawable("#102A28", "#10B981", 1, 12)
            modeChip.setTextColor(Color.parseColor("#6EE7B7"))
        }

        updateTelemetryUi()
    }

    /**
     * Lightweight text-only update for 1-second timer & speed ticks (zero drawable allocation).
     */
    private fun updateTelemetryUi() {
        val s = HotspotStore.state.value
        val t = HotspotStore.telemetry.value
        val mm = t.remainingSeconds / 60
        val ss = t.remainingSeconds % 60
        val timerStr = String.format("%02d:%02d", mm, ss)

        when {
            s.isTogglingHotspot -> {
                statusText.text = "กำลังสลับ..."
                metaText.text = s.lastStatusMessage
            }
            s.isHotspotOn -> {
                statusText.text = "เปิด • $timerStr"
                metaText.text = "↓${formatSpeed(t.downloadBytesPerSec)} • ↑${formatSpeed(t.uploadBytesPerSec)}"
            }
            else -> {
                statusText.text = "ปิดอยู่"
                metaText.text = "${s.hotspotMode.label} • ${s.band.shortLabel}"
            }
        }

        speedDownText.text = "ดาวน์โหลด: ${formatSpeed(t.downloadBytesPerSec)}"
        speedUpText.text = "อัปโหลด: ${formatSpeed(t.uploadBytesPerSec)}"
        usageTodayText.text = "วันนี้: ${formatBytes(t.usageTodayBytes)}"
        usageTotalText.text = "รวมทั้งหมด: ${formatBytes(t.usageTotalBytes)}"
        usageDateRangeText.text = "ตั้งแต่ ${t.usageStartDate} ถึง ${todayDisplayDate()}"
    }

    override fun onDestroy() {
        stateCollectJob?.cancel()
        telemetryCollectJob?.cancel()
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        qrOverlayView?.let { runCatching { windowManager?.removeView(it) } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
