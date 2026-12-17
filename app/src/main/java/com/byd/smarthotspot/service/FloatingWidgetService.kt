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
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.byd.smarthotspot.MainActivity
import com.byd.smarthotspot.R
import com.byd.smarthotspot.model.ConnectedClient
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.ShareMode
import com.byd.smarthotspot.model.WifiBand
import com.byd.smarthotspot.model.daysSince
import com.byd.smarthotspot.model.formatBytes
import com.byd.smarthotspot.model.formatSpeed
import com.byd.smarthotspot.model.generateOneTimePassword
import com.byd.smarthotspot.util.AdbHotspotBridge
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
    private var renameOverlayView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    // 0 = Bluetooth, 1 = Wi-Fi, 2 = Hotspot (Wi-Fi Direct)
    private var activeTab = 2
    // Hotspot sub-pages: 0 = QR Code, 1 = Data Usage Stats, 2 = Connected Devices
    private var hotspotPage = 0
    private var lastQrPayload = ""

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateCollectJob: Job? = null
    private var telemetryCollectJob: Job? = null

    // Original compact capsule bar (preserved)
    private lateinit var compactRow: LinearLayout
    private lateinit var expandedCol: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var metaText: TextView
    private lateinit var quickPowerBtn: ImageView
    private lateinit var expandToggleBtn: ImageView

    // Top 3-mode selector inside expanded card
    private lateinit var btTabBtn: TextView
    private lateinit var wifiTabBtn: TextView
    private lateinit var hotspotTabBtn: TextView

    // 3 Sub-cards
    private lateinit var btCard: LinearLayout
    private lateinit var wifiCard: LinearLayout
    private lateinit var hotspotCard: LinearLayout

    // Bluetooth card views
    private lateinit var btStatusSub: TextView
    private lateinit var btSwitchBtn: TextView
    private lateinit var btDevicesText: TextView

    // Wi-Fi card views
    private lateinit var wifiStatusSub: TextView
    private lateinit var wifiSwitchBtn: TextView
    private lateinit var wifiNetworkName: TextView

    // Hotspot card views
    private lateinit var hsStatusSub: TextView
    private lateinit var hsSwitchBtn: TextView
    private lateinit var hsPageQr: LinearLayout
    private lateinit var hsPageStats: LinearLayout
    private lateinit var hsPageClients: LinearLayout
    private lateinit var dot0: View
    private lateinit var dot1: View
    private lateinit var dot2: View
    private lateinit var hsFooterText: TextView

    // Hotspot Page 0: Simple 1-tap QR (no password clutter)
    private lateinit var qrImageView: ImageView
    private lateinit var qrHintText: TextView
    private lateinit var qrSsidText: TextView

    // Hotspot Page 1: Stats
    private lateinit var totalBigText: TextView
    private lateinit var startDateText: TextView
    private lateinit var downBoxValue: TextView
    private lateinit var downBoxSpeed: TextView
    private lateinit var upBoxValue: TextView
    private lateinit var upBoxSpeed: TextView
    private lateinit var todayUsageText: TextView

    // Hotspot Page 2: Interactive Connected Devices (Rename / Delete / Disconnect)
    private lateinit var clientsContainer: LinearLayout
    private lateinit var disconnectAllBtn: TextView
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

    private fun overlayLayoutType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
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
        setPadding(dp(8), dp(7), dp(8), dp(7))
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
        val s = HotspotStore.state.value
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(),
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

        // ---- 1) ORIGINAL COMPACT CAPSULE BAR (PRESERVED) ----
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

        // ---- 2) CLEAN MINIMALIST DROP-DOWN SUB-CARD ----
        expandedCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(10), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(304), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = pillDrawable("#111B2E", "#24344F", 1, 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        btTabBtn = makeChipButton("บลูทูธ", "#00000000", "#00000000", "#94A3B8", 11f) {
            selectActiveTab(0)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        wifiTabBtn = makeChipButton("Wi-Fi", "#00000000", "#00000000", "#94A3B8", 11f) {
            selectActiveTab(1)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        hotspotTabBtn = makeChipButton("ฮอตสปอต", "#143832", "#10B981", "#6EE7B7", 11f) {
            selectActiveTab(2)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f)
        }

        tabRow.addView(btTabBtn)
        tabRow.addView(wifiTabBtn)
        tabRow.addView(hotspotTabBtn)
        expandedCol.addView(tabRow)

        btCard = buildBluetoothSubCard()
        wifiCard = buildWifiSubCard()
        hotspotCard = buildHotspotSubCard()

        expandedCol.addView(btCard)
        expandedCol.addView(wifiCard)
        expandedCol.addView(hotspotCard)

        root.addView(compactRow)
        root.addView(expandedCol)

        rootView = root
        selectActiveTab(2)
        selectHotspotPage(0)
        runCatching { windowManager?.addView(root, lp) }
    }

    private fun buildBluetoothSubCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#DD162436", "#3364748B", 1, 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "บลูทูธ"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        btStatusSub = TextView(this).apply {
            text = "ปิดอยู่"
            textSize = 11.5f
            setTextColor(Color.parseColor("#34D399"))
        }
        titleCol.addView(btStatusSub)

        btSwitchBtn = makeChipButton("เปิด", "#10B981", "#34D399", "#052E16", 11.5f) {
            HotspotService.toggleBluetooth(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        header.addView(titleCol)
        header.addView(btSwitchBtn)
        card.addView(header)

        card.addView(TextView(this).apply {
            text = "อุปกรณ์ที่จับคู่ไว้"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(6))
        })
        btDevicesText = TextView(this).apply {
            text = "ไม่พบอุปกรณ์"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = pillDrawable("#1E3148", "#2B4463", 1, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        card.addView(btDevicesText)
        return card
    }

    private fun buildWifiSubCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#DD162436", "#3364748B", 1, 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "ไวไฟ (Wi-Fi)"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        wifiStatusSub = TextView(this).apply {
            text = "ปิดอยู่"
            textSize = 11.5f
            setTextColor(Color.parseColor("#34D399"))
        }
        titleCol.addView(wifiStatusSub)

        wifiSwitchBtn = makeChipButton("เปิด", "#10B981", "#34D399", "#052E16", 11.5f) {
            HotspotService.toggleSystemWifi(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        header.addView(titleCol)
        header.addView(wifiSwitchBtn)
        card.addView(header)

        card.addView(TextView(this).apply {
            text = "เครือข่ายที่เชื่อมต่ออยู่"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(6))
        })
        wifiNetworkName = TextView(this).apply {
            text = "ยังไม่ได้เชื่อมต่อ Wi-Fi"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = pillDrawable("#173B39", "#10B981", 1, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        card.addView(wifiNetworkName)
        return card
    }

    private fun buildHotspotSubCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#DD132032", "#4D22C55E", 1, 18)
            setPadding(dp(14), dp(12), dp(14), dp(10))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "ฮอตสปอต"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        hsStatusSub = TextView(this).apply {
            text = "ปิดอยู่ • 0 เครื่อง"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        titleCol.addView(hsStatusSub)

        hsSwitchBtn = makeChipButton("เปิด", "#1E293B", "#475569", "#FFFFFF", 11.5f) {
            HotspotService.toggleHotspot(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(68), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        header.addView(titleCol)
        header.addView(hsSwitchBtn)
        card.addView(header)

        // ---- PAGE 0: CLEAN 1-TAP QR CODE (no password clutter) ----
        hsPageQr = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = pillDrawable("#801D2D42", "#2664748B", 1, 14)
            setPadding(dp(12), dp(12), dp(12), dp(10))
        }
        val qrFrame = LinearLayout(this).apply {
            background = pillDrawable("#FFFFFF", null, 0, 14)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        qrImageView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(156), dp(156))
        }
        qrFrame.addView(qrImageView)
        hsPageQr.addView(qrFrame)

        qrHintText = TextView(this).apply {
            text = "สแกนเพื่อต่อ Wi-Fi ไม่ต้องพิมพ์รหัส"
            textSize = 10.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(8), 0, dp(6))
        }
        hsPageQr.addView(qrHintText)

        qrSsidText = TextView(this).apply {
            text = "DIRECT-BY-BYD"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = pillDrawable("#24364E", "#334155", 1, 10)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        hsPageQr.addView(qrSsidText)

        // ---- PAGE 1: DATA USAGE STATS ----
        hsPageStats = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#801D2D42", "#2664748B", 1, 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
        }
        hsPageStats.addView(TextView(this).apply {
            text = "ใช้ข้อมูลไปแล้ว"
            textSize = 11.5f
            setTextColor(Color.parseColor("#CBD5E1"))
        })
        totalBigText = TextView(this).apply {
            text = "0 B"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, dp(2), 0, dp(2))
        }
        hsPageStats.addView(totalBigText)

        startDateText = TextView(this).apply {
            text = "ตั้งแต่วันนี้ (1 วัน)"
            textSize = 10.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(10))
        }
        hsPageStats.addView(startDateText)

        val twoBoxes = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val downBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#25364C", "#384E6B", 1, 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        downBox.addView(TextView(this).apply {
            text = "↓ ดาวน์โหลด"
            textSize = 10.5f
            setTextColor(Color.parseColor("#34D399"))
        })
        downBoxValue = TextView(this).apply {
            text = "0 B"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        downBoxSpeed = TextView(this).apply {
            text = "0 B/s"
            textSize = 9.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        downBox.addView(downBoxValue)
        downBox.addView(downBoxSpeed)

        val upBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#25364C", "#384E6B", 1, 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        upBox.addView(TextView(this).apply {
            text = "↑ อัปโหลด"
            textSize = 10.5f
            setTextColor(Color.parseColor("#38BDF8"))
        })
        upBoxValue = TextView(this).apply {
            text = "0 B"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        upBoxSpeed = TextView(this).apply {
            text = "0 B/s"
            textSize = 9.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        upBox.addView(upBoxValue)
        upBox.addView(upBoxSpeed)

        twoBoxes.addView(downBox)
        twoBoxes.addView(upBox)
        hsPageStats.addView(twoBoxes)

        todayUsageText = TextView(this).apply {
            text = "วันนี้ 0 B"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 0, 0, dp(10))
        }
        hsPageStats.addView(todayUsageText)

        val resetBtn = makeChipButton("↻ รีเซ็ต เริ่มนับใหม่", "#2C3E54", "#64748B", "#FFFFFF", 11.5f) {
            HotspotService.resetUsage(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        hsPageStats.addView(resetBtn)

        // ---- PAGE 2: COMPACT CONNECTED DEVICES (RENAME / DELETE / DISCONNECT) ----
        hsPageClients = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#801D2D42", "#2664748B", 1, 14)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            visibility = View.GONE
        }

        hsPageClients.addView(TextView(this).apply {
            text = "อุปกรณ์ที่เชื่อมต่ออยู่"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FDE68A"))
            setPadding(0, 0, 0, dp(6))
        })

        clientsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        hsPageClients.addView(clientsContainer)

        disconnectAllBtn = makeChipButton("ตัดการเชื่อมต่อทั้งหมด", "#3B1522", "#F43F5E", "#FDA4AF", 10.5f) {
            HotspotService.disconnectClients(this@FloatingWidgetService)
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        hsPageClients.addView(disconnectAllBtn)

        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        bandChip = makeChipButton("คลื่น: 5 GHz", "#13223B", "#2A446B", "#67E8F9", 10.5f) {
            HotspotStore.update {
                it.copy(band = if (it.band == WifiBand.BAND_5) WifiBand.BAND_2_4 else WifiBand.BAND_5)
            }
            HotspotStore.savePrefs(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        modeChip = makeChipButton("ต่อเนื่อง", "#102A28", "#10B981", "#6EE7B7", 10.5f) {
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
        quickRow.addView(bandChip)
        quickRow.addView(modeChip)
        hsPageClients.addView(quickRow)

        val openFullBtn = makeChipButton("ตั้งค่า / ตรวจ Log", "#1A2336", "#D4AF37", "#FDE68A", 11f) {
            val intent = Intent(this@FloatingWidgetService, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        hsPageClients.addView(openFullBtn)

        card.addView(hsPageQr)
        card.addView(hsPageStats)
        card.addView(hsPageClients)

        // Page switcher row
        val pageNavRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(9), 0, dp(4))
        }
        val p0Chip = makeChipButton("QR", "#1E293B", "#475569", "#FFFFFF", 10f) { selectHotspotPage(0) }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
        }
        val p1Chip = makeChipButton("สถิติข้อมูล", "#1E293B", "#475569", "#FFFFFF", 10f) { selectHotspotPage(1) }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
        }
        val p2Chip = makeChipButton("อุปกรณ์", "#1E293B", "#475569", "#FFFFFF", 10f) { selectHotspotPage(2) }

        dot0 = p0Chip
        dot1 = p1Chip
        dot2 = p2Chip
        pageNavRow.addView(p0Chip)
        pageNavRow.addView(p1Chip)
        pageNavRow.addView(p2Chip)
        card.addView(pageNavRow)

        hsFooterText = TextView(this).apply {
            text = "ไม่มีอุปกรณ์เชื่อมต่อ"
            textSize = 10.5f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(2), 0, 0)
        }
        card.addView(hsFooterText)

        return card
    }

    private fun renderFloatingClients(clients: List<ConnectedClient>) {
        clientsContainer.removeAllViews()
        disconnectAllBtn.visibility = if (clients.isNotEmpty()) View.VISIBLE else View.GONE

        if (clients.isEmpty()) {
            clientsContainer.addView(TextView(this).apply {
                text = "ยังไม่มีอุปกรณ์เชื่อมต่อ"
                textSize = 11.5f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(dp(4), dp(6), dp(4), dp(6))
            })
            return
        }

        clients.forEach { client ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillDrawable("#162338", "#2B3F5E", 1, 12)
                setPadding(dp(8), dp(7), dp(8), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            }
            infoCol.addView(TextView(this).apply {
                text = client.deviceName
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                maxLines = 1
            })
            infoCol.addView(TextView(this).apply {
                text = client.ip
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#67E8F9"))
            })

            val renameBtn = makeChipButton("ชื่อ", "#1E293B", "#E2B857", "#FDE68A", 10f) {
                showRenameDeviceOverlay(client)
            }.apply {
                setPadding(dp(7), dp(5), dp(7), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(4) }
            }

            val delBtn = makeChipButton("ลบ", "#3B1522", "#F43F5E", "#FDA4AF", 10f) {
                HotspotStore.removeDevice(this@FloatingWidgetService, client.macOrId)
            }.apply {
                setPadding(dp(7), dp(5), dp(7), dp(5))
            }

            row.addView(infoCol)
            row.addView(renameBtn)
            row.addView(delBtn)
            clientsContainer.addView(row)
        }
    }

    /**
     * Compact focusable overlay dialog so user can rename a connected device right from the floating widget.
     */
    private fun showRenameDeviceOverlay(client: ConnectedClient) {
        dismissRenameOverlay()
        val lp = WindowManager.LayoutParams(
            dp(290),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(),
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.5f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientPillDrawable("#FA091224", "#FA121F38", "#E2B857", 20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        card.addView(TextView(this).apply {
            text = "เปลี่ยนชื่ออุปกรณ์"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FDE68A"))
            setPadding(0, 0, 0, dp(4))
        })
        card.addView(TextView(this).apply {
            text = "${client.ip} • ${client.macOrId}"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(10))
        })

        val input = EditText(this).apply {
            setText(client.deviceName)
            setSelection(text.length)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            hint = "ตั้งชื่อเครื่อง เช่น มือถือของฉัน"
            textSize = 13f
            isSingleLine = true
            background = pillDrawable("#162338", "#00E5FF", 1, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        card.addView(input)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cancelBtn = makeChipButton("ยกเลิก", "#1E293B", "#475569", "#CBD5E1", 11.5f) {
            dismissRenameOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val saveBtn = makeChipButton("บันทึกชื่อ", "#E2B857", "#FDE68A", "#050914", 11.5f) {
            val newName = input.text.toString().trim()
            if (newName.isNotEmpty()) {
                HotspotStore.renameDevice(this@FloatingWidgetService, client.macOrId, newName)
            }
            dismissRenameOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(saveBtn)
        card.addView(btnRow)

        renameOverlayView = card
        runCatching { windowManager?.addView(card, lp) }
    }

    private fun dismissRenameOverlay() {
        renameOverlayView?.let { runCatching { windowManager?.removeView(it) } }
        renameOverlayView = null
    }

    private fun selectActiveTab(tab: Int) {
        activeTab = tab
        btCard.visibility = if (tab == 0) View.VISIBLE else View.GONE
        wifiCard.visibility = if (tab == 1) View.VISIBLE else View.GONE
        hotspotCard.visibility = if (tab == 2) View.VISIBLE else View.GONE

        btTabBtn.background = if (tab == 0) pillDrawable("#172554", "#3B82F6", 1, 10) else pillDrawable("#00000000", null, 0, 10)
        btTabBtn.setTextColor(Color.parseColor(if (tab == 0) "#93C5FD" else "#94A3B8"))

        wifiTabBtn.background = if (tab == 1) pillDrawable("#083344", "#06B6D4", 1, 10) else pillDrawable("#00000000", null, 0, 10)
        wifiTabBtn.setTextColor(Color.parseColor(if (tab == 1) "#67E8F9" else "#94A3B8"))

        hotspotTabBtn.background = if (tab == 2) pillDrawable("#0F3D34", "#10B981", 1, 10) else pillDrawable("#00000000", null, 0, 10)
        hotspotTabBtn.setTextColor(Color.parseColor(if (tab == 2) "#6EE7B7" else "#94A3B8"))

        refreshLayout()
    }

    private fun selectHotspotPage(page: Int) {
        hotspotPage = page
        hsPageQr.visibility = if (page == 0) View.VISIBLE else View.GONE
        hsPageStats.visibility = if (page == 1) View.VISIBLE else View.GONE
        hsPageClients.visibility = if (page == 2) View.VISIBLE else View.GONE

        listOf(dot0 to 0, dot1 to 1, dot2 to 2).forEach { (view, idx) ->
            val tv = view as TextView
            if (idx == page) {
                tv.background = pillDrawable("#E2B857", "#FDE68A", 1, 10)
                tv.setTextColor(Color.parseColor("#050914"))
            } else {
                tv.background = pillDrawable("#1E293B", "#334155", 1, 10)
                tv.setTextColor(Color.parseColor("#CBD5E1"))
            }
        }
        refreshLayout()
    }

    private fun refreshLayout() {
        val root = rootView
        val lp = params
        if (root != null && lp != null) {
            runCatching { windowManager?.updateViewLayout(root, lp) }
        }
    }

    private fun toggleExpanded() {
        expanded = !expanded
        expandedCol.visibility = if (expanded) View.VISIBLE else View.GONE
        expandToggleBtn.setImageResource(if (expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down)
        refreshLayout()
    }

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

        // Bluetooth sub-card
        btStatusSub.text = if (s.isBluetoothOn) "เปิดอยู่" else "ปิดอยู่"
        btStatusSub.setTextColor(Color.parseColor(if (s.isBluetoothOn) "#34D399" else "#94A3B8"))
        btSwitchBtn.text = if (s.isBluetoothOn) "เปิดอยู่" else "ปิดอยู่"
        btSwitchBtn.background = if (s.isBluetoothOn) pillDrawable("#10B981", "#34D399", 1, 14) else pillDrawable("#334155", "#475569", 1, 14)
        btSwitchBtn.setTextColor(Color.parseColor(if (s.isBluetoothOn) "#052E16" else "#E2E8F0"))
        val paired = AdbHotspotBridge.getPairedBluetoothNames()
        btDevicesText.text = if (paired.isNotEmpty()) paired.joinToString("\n") else "ยังไม่มีอุปกรณ์ที่เชื่อมต่อ"

        // Wi-Fi sub-card
        val wifiSsid = AdbHotspotBridge.getLocalWifiSsid(this)
        wifiStatusSub.text = when {
            !s.isSystemWifiOn -> "ปิดอยู่"
            wifiSsid.isNotBlank() -> "เชื่อมต่อ $wifiSsid"
            else -> "เปิดอยู่"
        }
        wifiStatusSub.setTextColor(Color.parseColor(if (s.isSystemWifiOn) "#34D399" else "#94A3B8"))
        wifiSwitchBtn.text = if (s.isSystemWifiOn) "เปิดอยู่" else "ปิดอยู่"
        wifiSwitchBtn.background = if (s.isSystemWifiOn) pillDrawable("#10B981", "#34D399", 1, 14) else pillDrawable("#334155", "#475569", 1, 14)
        wifiSwitchBtn.setTextColor(Color.parseColor(if (s.isSystemWifiOn) "#052E16" else "#E2E8F0"))
        wifiNetworkName.text = if (wifiSsid.isNotBlank()) "✓  $wifiSsid" else if (s.isSystemWifiOn) "เปิด Wi-Fi แล้ว (พร้อมใช้ Wi-Fi Direct)" else "ปิด Wi-Fi อยู่"

        // Hotspot sub-card
        hsStatusSub.text = when {
            s.isTogglingHotspot -> "กำลังดำเนินการ..."
            s.isHotspotOn -> "เปิดอยู่ • ${s.clients.size} เครื่อง"
            else -> "ปิดอยู่ • 0 เครื่อง"
        }
        hsStatusSub.setTextColor(Color.parseColor(if (s.isHotspotOn) "#34D399" else "#94A3B8"))
        hsSwitchBtn.text = when {
            s.isTogglingHotspot -> "..."
            s.isHotspotOn -> "เปิดอยู่"
            else -> "ปิดอยู่"
        }
        hsSwitchBtn.background = if (s.isHotspotOn) pillDrawable("#10B981", "#34D399", 1, 14) else pillDrawable("#334155", "#475569", 1, 14)
        hsSwitchBtn.setTextColor(Color.parseColor(if (s.isHotspotOn) "#052E16" else "#E2E8F0"))

        val payload = s.qrPayload
        if (payload != lastQrPayload) {
            lastQrPayload = payload
            QrCodeHelper.generateBitmap(payload, 260)?.let { qrImageView.setImageBitmap(it) }
        }
        qrImageView.alpha = if (s.isLiveBroadcasting) 1f else 0.42f
        qrHintText.text = if (s.isLiveBroadcasting) "สแกนเพื่อต่อ Wi-Fi ไม่ต้องพิมพ์รหัส" else "กดเปิดสวิตช์ด้านบนก่อนสแกน"
        qrSsidText.text = s.displaySsid

        hsFooterText.text = if (s.clients.isEmpty()) "ไม่มีอุปกรณ์เชื่อมต่อ" else "เชื่อมต่ออยู่ ${s.clients.size} เครื่อง"
        renderFloatingClients(s.clients)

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
                metaText.text = "Wi-Fi Direct • ${s.band.shortLabel}"
            }
        }

        totalBigText.text = formatBytes(t.usageTotalBytes)
        startDateText.text = "ตั้งแต่ ${t.usageStartDate} (${daysSince(t.usageStartDate)} วัน)"
        downBoxValue.text = formatBytes(t.usageDownloadTotalBytes)
        downBoxSpeed.text = formatSpeed(t.downloadBytesPerSec)
        upBoxValue.text = formatBytes(t.usageUploadTotalBytes)
        upBoxSpeed.text = formatSpeed(t.uploadBytesPerSec)
        todayUsageText.text = "วันนี้ ${formatBytes(t.usageTodayBytes)}"
    }

    override fun onDestroy() {
        stateCollectJob?.cancel()
        telemetryCollectJob?.cancel()
        dismissRenameOverlay()
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
