package com.byd.smarthotspot.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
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
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.byd.smarthotspot.R
import com.byd.smarthotspot.model.AppLanguage
import com.byd.smarthotspot.model.ConnectedClient
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.WifiBand
import com.byd.smarthotspot.model.daysSince
import com.byd.smarthotspot.model.formatBytes
import com.byd.smarthotspot.model.formatSpeed
import com.byd.smarthotspot.util.AdbHotspotBridge
import com.byd.smarthotspot.util.AppUpdateInfo
import com.byd.smarthotspot.util.AppUpdateManager
import com.byd.smarthotspot.util.DonateReminderManager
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
    private var dialogOverlayView: LinearLayout? = null
    private var donateOverlayView: LinearLayout? = null
    private var updateOverlayView: LinearLayout? = null
    private var hasAutoShownDonateThisSession = false
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    // 0 = Bluetooth, 1 = Wi-Fi, 2 = Hotspot
    private var activeTab = 2
    // Hotspot sub-pages: 0 = QR Code, 1 = Data Usage Stats, 2 = Connected Devices
    private var hotspotPage = 0
    private var lastQrPayload = ""

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateCollectJob: Job? = null
    private var telemetryCollectJob: Job? = null

    // Original compact capsule bar (preserved, slightly larger readable text)
    private lateinit var compactRow: LinearLayout
    private lateinit var expandedCol: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var metaText: TextView
    private lateinit var quickPowerBtn: ImageView
    private lateinit var hideWidgetBtn: ImageView
    private lateinit var expandToggleBtn: ImageView

    // Top 3-mode selector + TH/EN toggle inside expanded card
    private lateinit var btTabBtn: TextView
    private lateinit var wifiTabBtn: TextView
    private lateinit var hotspotTabBtn: TextView
    private lateinit var langToggleBtn: TextView

    // 3 Sub-cards
    private lateinit var btCard: LinearLayout
    private lateinit var wifiCard: LinearLayout
    private lateinit var hotspotCard: LinearLayout

    // Bluetooth card views
    private lateinit var btTitleText: TextView
    private lateinit var btStatusSub: TextView
    private lateinit var btSwitchBtn: TextView
    private lateinit var btDevicesTitle: TextView
    private lateinit var btDevicesText: TextView

    // Wi-Fi card views
    private lateinit var wifiTitleText: TextView
    private lateinit var wifiStatusSub: TextView
    private lateinit var wifiSwitchBtn: TextView
    private lateinit var wifiSavedTitle: TextView
    private lateinit var wifiNetworkName: TextView
    private lateinit var wifiDisconnectBtn: TextView

    // Hotspot card views
    private lateinit var hsTitleText: TextView
    private lateinit var hsStatusSub: TextView
    private lateinit var hsSwitchBtn: TextView
    private lateinit var hsPageQr: LinearLayout
    private lateinit var hsPageStats: LinearLayout
    private lateinit var hsPageClients: LinearLayout
    private lateinit var dot0: TextView
    private lateinit var dot1: TextView
    private lateinit var dot2: TextView
    private lateinit var hsFooterText: TextView
    private lateinit var donateBtn: TextView
    private lateinit var checkUpdateBtn: TextView
    private lateinit var creditFooterText: TextView

    // Hotspot Page 0: Centered Balanced QR + Clean SSID (hides DIRECT-xx-) + Pencil Edit
    private lateinit var qrImageView: ImageView
    private lateinit var qrHintText: TextView
    private lateinit var qrSsidText: TextView

    // Hotspot Page 1: Stats
    private lateinit var statsHeaderLabel: TextView
    private lateinit var totalBigText: TextView
    private lateinit var startDateText: TextView
    private lateinit var downBoxLabel: TextView
    private lateinit var downBoxValue: TextView
    private lateinit var downBoxSpeed: TextView
    private lateinit var upBoxLabel: TextView
    private lateinit var upBoxValue: TextView
    private lateinit var upBoxSpeed: TextView
    private lateinit var todayUsageText: TextView
    private lateinit var resetStatsBtn: TextView

    // Hotspot Page 2: Interactive Connected Devices (Rename / Delete / Disconnect)
    private lateinit var clientsHeaderLabel: TextView
    private lateinit var clientsContainer: LinearLayout
    private lateinit var disconnectAllBtn: TextView
    private lateinit var atvIpTitleText: TextView
    private lateinit var atvIpValueText: TextView
    private lateinit var bandChip: TextView

    companion object {
        private const val EXTRA_EXPAND = "extra_expand"

        fun start(context: Context, expand: Boolean = false) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                return
            }
            val intent = Intent(context, FloatingWidgetService::class.java).apply {
                putExtra(EXTRA_EXPAND, expand)
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingWidgetService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        HotspotStore.load(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        createWidgetView()
        DonateReminderManager.ensureInitialized(this)
        if (DonateReminderManager.shouldShowPopup(this)) {
            hasAutoShownDonateThisSession = true
            rootView?.postDelayed({
                if (donateOverlayView == null && rootView != null) {
                    showDonateOverlay()
                }
            }, 1200L)
        }
        rootView?.postDelayed({
            if (rootView != null && updateOverlayView == null && donateOverlayView == null) {
                AppUpdateManager.checkForUpdate(this, force = false) { info, _ ->
                    if (info != null && rootView != null && updateOverlayView == null && donateOverlayView == null) {
                        showUpdateOverlay(info)
                    }
                }
            }
        }, 4500L)
        stateCollectJob = scope.launch {
            HotspotStore.state.collectLatest { updateStateUi() }
        }
        telemetryCollectJob = scope.launch {
            HotspotStore.telemetry.collectLatest { updateTelemetryUi() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_EXPAND, false) == true && !expanded && rootView != null) {
            toggleExpanded()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (HotspotStore.state.value.floatingWidgetEnabled) {
            start(applicationContext, expand = false)
        }
    }

    private fun isTh(): Boolean = HotspotStore.state.value.language == AppLanguage.TH

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun overlayLayoutType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun pillDrawable(fillHex: String, strokeHex: String?, strokeDp: Int, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null && strokeDp > 0) {
                setStroke(dp(strokeDp), Color.parseColor(strokeHex))
            }
        }
    }

    private fun gradientPillDrawable(startHex: String, endHex: String, strokeHex: String?, radiusDp: Int): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor(startHex), Color.parseColor(endHex))
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) {
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }
    }

    private fun makeChipButton(
        text: String,
        bgHex: String,
        strokeHex: String,
        textHex: String,
        textSp: Float = 12.5f,
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = textSp
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(textHex))
            gravity = Gravity.CENTER
            background = pillDrawable(bgHex, strokeHex, 1, 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { onClick() }
        }
    }

    private fun attachDragListener(targetView: View, onClick: (() -> Unit)? = null) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        targetView.setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) moved = true
                    lp.x = initialX + dx
                    lp.y = initialY + dy
                    clampPositionToScreen(lp, rootView)
                    runCatching { windowManager?.updateViewLayout(rootView, lp) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        clampPositionToScreen(lp, rootView)
                        runCatching { windowManager?.updateViewLayout(rootView, lp) }
                        HotspotStore.saveWidgetPosition(this@FloatingWidgetService, lp.x, lp.y)
                    } else {
                        onClick?.invoke()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun createWidgetView() {
        val s = HotspotStore.state.value
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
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

        // ---- 1) ORIGINAL COMPACT CAPSULE BAR (PRESERVED, LARGER READABLE TEXT) ----
        compactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val grip = ImageView(this).apply {
            setImageResource(R.drawable.ic_drag_dots)
            setColorFilter(Color.parseColor("#D4AF37"))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(24)).apply {
                marginEnd = dp(6)
            }
        }

        quickPowerBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_power)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = pillDrawable("#162036", "#475569", 1, 20)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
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
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                marginEnd = dp(6)
            }
        }

        statusText = TextView(this).apply {
            text = "ปิดอยู่"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        statusLine.addView(statusDot)
        statusLine.addView(statusText)

        metaText = TextView(this).apply {
            text = "EV Hotspot • 5G"
            textSize = 11.5f
            setTextColor(Color.parseColor("#67E8F9"))
        }
        infoCol.addView(statusLine)
        infoCol.addView(metaText)

        expandToggleBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_down)
            setColorFilter(Color.parseColor("#070D1B"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = gradientPillDrawable("#E2B857", "#00E5FF", null, 15)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener { toggleExpanded() }
        }

        hideWidgetBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_hide_eye)
            setColorFilter(Color.parseColor("#CBD5E1"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = pillDrawable("#162036", "#475569", 1, 15)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                marginEnd = dp(6)
            }
            contentDescription = "Hide floating widget"
            setOnClickListener { hideOverlayKeepBackground() }
        }

        compactRow.addView(grip)
        compactRow.addView(quickPowerBtn)
        compactRow.addView(infoCol)
        compactRow.addView(hideWidgetBtn)
        compactRow.addView(expandToggleBtn)
        attachDragListener(compactRow) { toggleExpanded() }

        // ---- 2) CLEAN MINIMALIST DROP-DOWN SUB-CARD ----
        expandedCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(10), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(324), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = pillDrawable("#111B2E", "#24344F", 1, 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }

        btTabBtn = makeChipButton("บลูทูธ", "#00000000", "#00000000", "#CBD5E1", 12.5f) {
            selectActiveTab(0)
        }.apply {
            setPadding(dp(6), dp(7), dp(6), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        wifiTabBtn = makeChipButton("Wi-Fi", "#00000000", "#00000000", "#CBD5E1", 12.5f) {
            selectActiveTab(1)
        }.apply {
            setPadding(dp(6), dp(7), dp(6), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f)
        }
        hotspotTabBtn = makeChipButton("ฮอตสปอต", "#143832", "#10B981", "#6EE7B7", 12.5f) {
            selectActiveTab(2)
        }.apply {
            setPadding(dp(6), dp(7), dp(6), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f)
        }

        tabRow.addView(btTabBtn)
        tabRow.addView(wifiTabBtn)
        tabRow.addView(hotspotTabBtn)

        // Compact TH / EN toggle button
        langToggleBtn = makeChipButton("TH", "#16243B", "#D4AF37", "#FDE68A", 12f) {
            HotspotStore.toggleLanguage(this@FloatingWidgetService)
        }.apply {
            setPadding(dp(9), dp(9), dp(9), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        topBar.addView(tabRow)
        topBar.addView(langToggleBtn)
        expandedCol.addView(topBar)

        btCard = buildBluetoothSubCard()
        wifiCard = buildWifiSubCard()
        hotspotCard = buildHotspotSubCard()

        expandedCol.addView(btCard)
        expandedCol.addView(wifiCard)
        expandedCol.addView(hotspotCard)

        // Quick action row: Donate & Check Update
        val bottomActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        donateBtn = makeChipButton("☕ โดเนท", "#2A1F0A", "#D4AF37", "#FDE68A", 11.5f) {
            showDonateOverlay()
        }.apply {
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        checkUpdateBtn = makeChipButton("🔄 เช็กอัปเดต", "#0B243A", "#00E5FF", "#67E8F9", 11.5f) {
            triggerManualUpdateCheck()
        }.apply {
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        bottomActionRow.addView(donateBtn)
        bottomActionRow.addView(checkUpdateBtn)
        expandedCol.addView(bottomActionRow)

        // Subtle creator credit footer
        creditFooterText = TextView(this).apply {
            text = "BYD Smart Hotspot v3.3.2 • Created by P.ARTIT"
            textSize = 10.5f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(2))
        }
        expandedCol.addView(creditFooterText)

        root.addView(compactRow)
        root.addView(expandedCol)

        rootView = root
        selectActiveTab(2)
        selectHotspotPage(0)
        clampPositionToScreen(lp, root)
        runCatching { windowManager?.addView(root, lp) }
        root.post {
            val curLp = params ?: return@post
            val oldX = curLp.x
            val oldY = curLp.y
            clampPositionToScreen(curLp, root)
            if (curLp.x != oldX || curLp.y != oldY) {
                runCatching { windowManager?.updateViewLayout(root, curLp) }
                HotspotStore.saveWidgetPosition(this@FloatingWidgetService, curLp.x, curLp.y)
            }
        }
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
        btTitleText = TextView(this).apply {
            text = "บลูทูธ"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        titleCol.addView(btTitleText)
        btStatusSub = TextView(this).apply {
            text = "ปิดอยู่"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        titleCol.addView(btStatusSub)

        btSwitchBtn = makeChipButton("เปิด", "#1E293B", "#475569", "#FFFFFF", 13f) {
            HotspotService.toggleBluetooth(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(78), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        header.addView(titleCol)
        header.addView(btSwitchBtn)
        card.addView(header)

        btDevicesTitle = TextView(this).apply {
            text = "อุปกรณ์ที่เชื่อมต่ออยู่"
            textSize = 12.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, dp(6))
        }
        card.addView(btDevicesTitle)

        btDevicesText = TextView(this).apply {
            text = "ยังไม่มีอุปกรณ์ที่เชื่อมต่อ"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = pillDrawable("#1E3048", "#334155", 1, 12)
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
        wifiTitleText = TextView(this).apply {
            text = "ไวไฟ (Wi-Fi)"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        titleCol.addView(wifiTitleText)
        wifiStatusSub = TextView(this).apply {
            text = "ปิดอยู่"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        titleCol.addView(wifiStatusSub)

        wifiSwitchBtn = makeChipButton("เปิด", "#1E293B", "#475569", "#FFFFFF", 13f) {
            HotspotService.toggleSystemWifi(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(78), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        header.addView(titleCol)
        header.addView(wifiSwitchBtn)
        card.addView(header)

        wifiSavedTitle = TextView(this).apply {
            text = "เครือข่ายที่เชื่อมต่ออยู่"
            textSize = 12.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, dp(6))
        }
        card.addView(wifiSavedTitle)

        wifiNetworkName = TextView(this).apply {
            text = "ยังไม่ได้เชื่อมต่อ Wi-Fi"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E2F8F0"))
            background = pillDrawable("#11423B", "#10B981", 1, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                if (HotspotStore.state.value.isSystemWifiOn) {
                    HotspotService.reconnectSystemWifi(this@FloatingWidgetService)
                }
            }
        }
        card.addView(wifiNetworkName)

        wifiDisconnectBtn = makeChipButton("ตัดการเชื่อมต่อชั่วคราว", "#3B1522", "#F43F5E", "#FDA4AF", 12.5f) {
            HotspotService.disconnectSystemWifi(this@FloatingWidgetService)
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        card.addView(wifiDisconnectBtn)
        return card
    }

    private fun buildHotspotSubCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#DD162436", "#3364748B", 1, 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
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
        hsTitleText = TextView(this).apply {
            text = "ฮอตสปอต"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        titleCol.addView(hsTitleText)
        hsStatusSub = TextView(this).apply {
            text = "ปิดอยู่ • 0 เครื่อง"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        titleCol.addView(hsStatusSub)

        hsSwitchBtn = makeChipButton("เปิด", "#1E293B", "#475569", "#FFFFFF", 13f) {
            HotspotService.toggleHotspot(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(78), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        header.addView(titleCol)
        header.addView(hsSwitchBtn)
        card.addView(header)

        // ---- PAGE 0: CENTERED BALANCED QR CODE + CLEAN SSID (NO DIRECT-) + PENCIL EDIT ----
        hsPageQr = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = pillDrawable("#801D2D42", "#2664748B", 1, 14)
            setPadding(dp(14), dp(14), dp(14), dp(12))
        }

        val qrFrame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = pillDrawable("#FFFFFF", null, 0, 14)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        qrImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(dp(164), dp(164))
        }
        qrFrame.addView(qrImageView)
        hsPageQr.addView(qrFrame)

        qrHintText = TextView(this).apply {
            text = "สแกนเพื่อต่อ Wi-Fi ไม่ต้องพิมพ์รหัส"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(10), 0, dp(8))
        }
        hsPageQr.addView(qrHintText)

        // Clean Wi-Fi name row with pencil icon (hides DIRECT-xx-)
        val ssidRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable("#24364E", "#3B5270", 1, 12)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        qrSsidText = TextView(this).apply {
            text = "EV-Hotspot"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val editSsidBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_edit)
            setColorFilter(Color.parseColor("#FDE68A"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = pillDrawable("#162338", "#D4AF37", 1, 10)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener { showRenameSsidOverlay() }
        }
        ssidRow.addView(qrSsidText)
        ssidRow.addView(editSsidBtn)
        hsPageQr.addView(ssidRow)

        bandChip = makeChipButton("คลื่นสัญญาณ: 5 GHz", "#13223B", "#2A446B", "#67E8F9", 12.5f) {
            HotspotStore.update {
                it.copy(band = if (it.band == WifiBand.BAND_5) WifiBand.BAND_2_4 else WifiBand.BAND_5)
            }
            HotspotStore.savePrefs(this@FloatingWidgetService)
            if (HotspotStore.state.value.isHotspotOn) {
                HotspotService.restartHotspot(this@FloatingWidgetService)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        hsPageQr.addView(bandChip)

        // ---- PAGE 1: DATA USAGE STATS ----
        hsPageStats = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#801D2D42", "#2664748B", 1, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }
        statsHeaderLabel = TextView(this).apply {
            text = "ใช้ข้อมูลไปแล้ว"
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
        }
        hsPageStats.addView(statsHeaderLabel)

        totalBigText = TextView(this).apply {
            text = "0 B"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, dp(2), 0, dp(2))
        }
        hsPageStats.addView(totalBigText)

        startDateText = TextView(this).apply {
            text = "ตั้งแต่วันนี้ (1 วัน)"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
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
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        downBoxLabel = TextView(this).apply {
            text = "↓ ดาวน์โหลด"
            textSize = 12f
            setTextColor(Color.parseColor("#34D399"))
        }
        downBox.addView(downBoxLabel)
        downBoxValue = TextView(this).apply {
            text = "0 B"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        downBoxSpeed = TextView(this).apply {
            text = "0 B/s"
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        downBox.addView(downBoxValue)
        downBox.addView(downBoxSpeed)

        val upBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#25364C", "#384E6B", 1, 12)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        upBoxLabel = TextView(this).apply {
            text = "↑ อัปโหลด"
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
        }
        upBox.addView(upBoxLabel)
        upBoxValue = TextView(this).apply {
            text = "0 B"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        upBoxSpeed = TextView(this).apply {
            text = "0 B/s"
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        upBox.addView(upBoxValue)
        upBox.addView(upBoxSpeed)

        twoBoxes.addView(downBox)
        twoBoxes.addView(upBox)
        hsPageStats.addView(twoBoxes)

        todayUsageText = TextView(this).apply {
            text = "วันนี้ 0 B"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(10))
        }
        hsPageStats.addView(todayUsageText)

        resetStatsBtn = makeChipButton("↻ รีเซ็ต เริ่มนับใหม่", "#2C3E54", "#64748B", "#FFFFFF", 13f) {
            HotspotService.resetUsage(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        hsPageStats.addView(resetStatsBtn)

        // ---- PAGE 2: COMPACT CONNECTED DEVICES (RENAME / DELETE / DISCONNECT) ----
        hsPageClients = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#801D2D42", "#2664748B", 1, 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
        }

        clientsHeaderLabel = TextView(this).apply {
            text = "อุปกรณ์ที่เชื่อมต่ออยู่"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FDE68A"))
            setPadding(0, 0, 0, dp(8))
        }
        hsPageClients.addView(clientsHeaderLabel)

        clientsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        hsPageClients.addView(clientsContainer)

        disconnectAllBtn = makeChipButton("ตัดการเชื่อมต่อทั้งหมด", "#3B1522", "#F43F5E", "#FDA4AF", 12.5f) {
            HotspotService.disconnectClients(this@FloatingWidgetService)
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        hsPageClients.addView(disconnectAllBtn)

        val atvIpBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable("#111D30", "#2A446B", 1, 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        atvIpTitleText = TextView(this).apply {
            text = "IP สำหรับเชื่อมต่อ ATV Tools"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#93C5FD"))
        }
        atvIpValueText = TextView(this).apply {
            text = "192.168.49.1:5555"
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(0, dp(3), 0, 0)
        }
        atvIpBox.addView(atvIpTitleText)
        atvIpBox.addView(atvIpValueText)
        hsPageClients.addView(atvIpBox)

        card.addView(hsPageQr)
        card.addView(hsPageStats)
        card.addView(hsPageClients)

        // Page switcher row
        val pageNavRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
        }
        dot0 = makeChipButton("QR", "#1E293B", "#475569", "#FFFFFF", 12f) { selectHotspotPage(0) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f).apply {
                marginEnd = dp(6)
            }
        }
        dot1 = makeChipButton("สถิติข้อมูล", "#1E293B", "#475569", "#FFFFFF", 12f) { selectHotspotPage(1) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                marginEnd = dp(6)
            }
        }
        dot2 = makeChipButton("อุปกรณ์", "#1E293B", "#475569", "#FFFFFF", 12f) { selectHotspotPage(2) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        pageNavRow.addView(dot0)
        pageNavRow.addView(dot1)
        pageNavRow.addView(dot2)
        card.addView(pageNavRow)

        hsFooterText = TextView(this).apply {
            text = "ไม่มีอุปกรณ์เชื่อมต่อ"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        card.addView(hsFooterText)

        return card
    }

    private fun renderFloatingClients(clients: List<ConnectedClient>) {
        val th = isTh()
        clientsContainer.removeAllViews()
        disconnectAllBtn.visibility = if (clients.isNotEmpty()) View.VISIBLE else View.GONE

        if (clients.isEmpty()) {
            clientsContainer.addView(TextView(this).apply {
                text = if (th) "ยังไม่มีอุปกรณ์เชื่อมต่อ" else "No connected devices"
                textSize = 13f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(dp(4), dp(6), dp(4), dp(6))
            })
            return
        }

        clients.forEach { client ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillDrawable("#162338", "#2B3F5E", 1, 12)
                setPadding(dp(10), dp(8), dp(10), dp(8))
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
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                maxLines = 1
            })
            infoCol.addView(TextView(this).apply {
                text = client.ip
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#67E8F9"))
            })

            val renameBtn = makeChipButton(if (th) "ชื่อ" else "Edit", "#1E293B", "#E2B857", "#FDE68A", 11.5f) {
                showRenameDeviceOverlay(client)
            }.apply {
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(5) }
            }

            val delBtn = makeChipButton(if (th) "ลบ" else "Del", "#3B1522", "#F43F5E", "#FDA4AF", 11.5f) {
                HotspotStore.removeDevice(this@FloatingWidgetService, client.macOrId)
            }.apply {
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }

            row.addView(infoCol)
            row.addView(renameBtn)
            row.addView(delBtn)
            clientsContainer.addView(row)
        }
    }

    private fun showRenameSsidOverlay() {
        val th = isTh()
        val currentClean = HotspotStore.state.value.cleanDisplaySsid
        showTextInputOverlay(
            title = if (th) "เปลี่ยนชื่อ Wi-Fi ฮอตสปอต" else "Rename Hotspot Wi-Fi",
            subtitle = if (th) "ใช้ตัวอักษรอังกฤษ ตัวเลข เว้นวรรค - หรือ _ (สูงสุด 22 ตัว)" else "English letters, numbers, space, - or _ (max 22 chars)",
            initialText = currentClean,
            hintText = if (th) "เช่น Artit-EV" else "e.g. Artit-EV",
            saveLabel = if (th) "บันทึกชื่อ" else "Save",
            cancelLabel = if (th) "ยกเลิก" else "Cancel"
        ) { entered ->
            val updated = HotspotStore.updateSsid(this@FloatingWidgetService, entered)
            if (updated.isNotEmpty() && HotspotStore.state.value.isHotspotOn) {
                HotspotService.restartHotspot(this@FloatingWidgetService)
            }
        }
    }

    private fun showRenameDeviceOverlay(client: ConnectedClient) {
        val th = isTh()
        showTextInputOverlay(
            title = if (th) "เปลี่ยนชื่ออุปกรณ์" else "Rename Device",
            subtitle = "${client.ip} • ${client.macOrId}",
            initialText = client.deviceName,
            hintText = if (th) "เช่น มือถือของฉัน" else "e.g. My Phone",
            saveLabel = if (th) "บันทึกชื่อ" else "Save",
            cancelLabel = if (th) "ยกเลิก" else "Cancel"
        ) { entered ->
            HotspotStore.renameDevice(this@FloatingWidgetService, client.macOrId, entered)
        }
    }

    private fun showTextInputOverlay(
        title: String,
        subtitle: String,
        initialText: String,
        hintText: String,
        saveLabel: String,
        cancelLabel: String,
        onSave: (String) -> Unit
    ) {
        dismissDialogOverlay()
        val lp = WindowManager.LayoutParams(
            dp(310),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(),
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.55f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientPillDrawable("#FA091224", "#FA121F38", "#E2B857", 20)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }

        card.addView(TextView(this).apply {
            text = title
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FDE68A"))
            setPadding(0, 0, 0, dp(4))
        })
        card.addView(TextView(this).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, dp(10))
        })

        val input = EditText(this).apply {
            setText(initialText)
            setSelection(text.length)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            hint = hintText
            textSize = 15f
            isSingleLine = true
            background = pillDrawable("#162338", "#00E5FF", 1, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        card.addView(input)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cancelBtn = makeChipButton(cancelLabel, "#1E293B", "#475569", "#E2E8F0", 13f) {
            dismissDialogOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val saveBtn = makeChipButton(saveLabel, "#E2B857", "#FDE68A", "#050914", 13f) {
            val newVal = input.text.toString().trim()
            if (newVal.isNotEmpty()) {
                onSave(newVal)
            }
            dismissDialogOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(saveBtn)
        card.addView(btnRow)

        dialogOverlayView = card
        runCatching { windowManager?.addView(card, lp) }
    }

    private fun dismissDialogOverlay() {
        dialogOverlayView?.let { runCatching { windowManager?.removeView(it) } }
        dialogOverlayView = null
    }

    private fun showDonateOverlay() {
        dismissDonateOverlay()
        val th = isTh()
        val deviceId = DonateReminderManager.getDeviceId(this)
        val statusTextStr = DonateReminderManager.getStatusBadge(this, th)

        val lp = WindowManager.LayoutParams(
            dp(316),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(),
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.65f
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = gradientPillDrawable("#FA081020", "#FA111C33", "#E2B857", 22)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }

        card.addView(TextView(this).apply {
            text = if (th) "☕ สนับสนุนผู้พัฒนา P.ARTIT" else "☕ Support P.ARTIT"
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FDE68A"))
            gravity = Gravity.CENTER
        })

        card.addView(TextView(this).apply {
            text = if (th) {
                "ใช้งานได้ฟรีต่อเนื่อง • หากชอบแอปนี้\nสนับสนุนผู้พัฒนาตามศรัทธาเพื่อซ่อนแจ้งเตือน 1 เดือน"
            } else {
                "Free to use • Enjoying the app?\nVoluntary support hides reminders for 1 month"
            }
            textSize = 11.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(10))
        })

        val qrFrame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = pillDrawable("#FFFFFF", "#E2B857", 2, 14)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val qrImg = ImageView(this).apply {
            setImageResource(R.drawable.qr_donate_promptpay)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(dp(172), dp(172))
        }
        qrFrame.addView(qrImg)
        card.addView(qrFrame)

        card.addView(TextView(this).apply {
            text = if (th) "สนับสนุนผู้พัฒนาตามศรัทธา • PromptPay xxx-xxx-7754" else "Voluntary Support • PromptPay xxx-xxx-7754"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FDE68A"))
            background = pillDrawable("#2A1F0A", "#D4AF37", 1, 10)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })

        card.addView(TextView(this).apply {
            text = "ID: $deviceId\n$statusTextStr"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#67E8F9"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(10))
        })

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val skipBtn = makeChipButton(
            if (th) "ไว้คราวหน้า (อีก 7 วัน)" else "Later (7 days)",
            "#1E293B",
            "#475569",
            "#E2E8F0",
            12f
        ) {
            DonateReminderManager.defer7Days(this@FloatingWidgetService)
            dismissDonateOverlay()
            Toast.makeText(
                this@FloatingWidgetService,
                if (th) "ซ่อนแจ้งเตือนอีก 7 วัน" else "Reminder deferred for 7 days",
                Toast.LENGTH_SHORT
            ).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }

        val unlockBtn = makeChipButton(
            if (th) "โดเนทแล้ว • ใส่รหัส" else "Paid • Enter Code",
            "#E2B857",
            "#FDE68A",
            "#050914",
            12f
        ) {
            dismissDonateOverlay()
            showUnlockCodeOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        actionRow.addView(skipBtn)
        actionRow.addView(unlockBtn)
        card.addView(actionRow)

        val lineBtn = makeChipButton(
            if (th) "💬 LINE OpenChat (แจ้งสลิป / สอบถาม)" else "💬 LINE OpenChat (Support)",
            "#064E3B",
            "#06C755",
            "#A7F3D0",
            11.5f
        ) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(DonateReminderManager.LINE_OPENCHAT_URL)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val opened = runCatching { startActivity(intent); true }.getOrDefault(false)
            if (!opened) {
                Toast.makeText(
                    this@FloatingWidgetService,
                    if (th) "เปิด LINE ไม่ได้ • ค้นหากลุ่ม BYD Smart Hotspot ใน LINE" else "Could not open LINE • Search 'BYD Smart Hotspot'",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        card.addView(lineBtn)

        donateOverlayView = card
        runCatching { windowManager?.addView(card, lp) }
    }

    private fun showUnlockCodeOverlay() {
        val th = isTh()
        val deviceId = DonateReminderManager.getDeviceId(this)
        showTextInputOverlay(
            title = if (th) "ใส่รหัสปลดล็อก (1 เดือน)" else "Enter 1-Month Unlock Code",
            subtitle = if (th) {
                "ID เครื่อง: $deviceId\nส่งสลิปพร้อม ID ใน LINE OpenChat เพื่อรับรหัส 8 ตัว"
            } else {
                "Device ID: $deviceId\nSend receipt + ID in LINE OpenChat for your 8-char code"
            },
            initialText = "",
            hintText = if (th) "เช่น A1B2C3D4" else "e.g. A1B2C3D4",
            saveLabel = if (th) "ยืนยันรหัส" else "Verify",
            cancelLabel = if (th) "ยกเลิก" else "Cancel"
        ) { entered ->
            val ok = DonateReminderManager.verifyAndUnlock30Days(this@FloatingWidgetService, entered)
            if (ok) {
                Toast.makeText(
                    this@FloatingWidgetService,
                    if (th) "ขอบคุณที่สนับสนุน! ซ่อนแจ้งเตือน 30 วัน" else "Thank you! Reminders hidden for 30 days",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this@FloatingWidgetService,
                    if (th) "รหัสไม่ถูกต้องหรือถูกใช้งานแล้ว" else "Invalid or already used unlock code",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun dismissDonateOverlay() {
        donateOverlayView?.let { runCatching { windowManager?.removeView(it) } }
        donateOverlayView = null
    }
    private fun triggerManualUpdateCheck() {
        val th = isTh()
        Toast.makeText(
            this,
            if (th) "กำลังตรวจสอบเวอร์ชันล่าสุด..." else "Checking for updates...",
            Toast.LENGTH_SHORT
        ).show()
        AppUpdateManager.checkForUpdate(this, force = true) { info, error ->
            when {
                error != null -> Toast.makeText(
                    this,
                    if (th) "ตรวจสอบอัปเดตไม่สำเร็จ ($error)" else "Update check failed ($error)",
                    Toast.LENGTH_SHORT
                ).show()
                info != null -> showUpdateOverlay(info)
                else -> Toast.makeText(
                    this,
                    if (th) "ใช้งานเวอร์ชันล่าสุดอยู่แล้ว (v${AppUpdateManager.getCurrentVersionName(this)})" else "You're on the latest version (v${AppUpdateManager.getCurrentVersionName(this)})",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showUpdateOverlay(info: AppUpdateInfo) {
        dismissUpdateOverlay()
        val th = isTh()

        val lp = WindowManager.LayoutParams(
            dp(320),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(),
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.65f
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientPillDrawable("#FA081020", "#FA111C33", "#E2B857", 22)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }

        card.addView(TextView(this).apply {
            text = if (th) "พบเวอร์ชันใหม่ ${info.tagName}" else "Update Available: ${info.tagName}"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FDE68A"))
        })

        val sizeMb = if (info.apkSizeBytes > 0L) String.format("%.2f MB", info.apkSizeBytes / 1048576.0) else ""
        card.addView(TextView(this).apply {
            text = if (th) {
                "เวอร์ชันปัจจุบัน v${AppUpdateManager.getCurrentVersionName(this@FloatingWidgetService)}${if (sizeMb.isNotEmpty()) " • ขนาดไฟล์ $sizeMb" else ""}"
            } else {
                "Current v${AppUpdateManager.getCurrentVersionName(this@FloatingWidgetService)}${if (sizeMb.isNotEmpty()) " • $sizeMb" else ""}"
            }
            textSize = 11.5f
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(0, dp(2), 0, dp(10))
        })

        val notesScroll = ScrollView(this).apply {
            background = pillDrawable("#111D30", "#2A446B", 1, 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(120)
            ).apply { bottomMargin = dp(12) }
        }
        notesScroll.addView(TextView(this).apply {
            text = info.releaseNotes.ifBlank {
                if (th) "ปรับปรุงประสิทธิภาพและความเสถียร" else "Performance and stability improvements"
            }
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        })
        card.addView(notesScroll)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val laterBtn = makeChipButton(
            if (th) "ไว้ทีหลัง" else "Later",
            "#1E293B",
            "#475569",
            "#E2E8F0",
            12.5f
        ) {
            AppUpdateManager.skipVersion(this@FloatingWidgetService, info.versionName)
            dismissUpdateOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val updateBtn = makeChipButton(
            if (th) "อัปเดตเลย" else "Update Now",
            "#E2B857",
            "#FDE68A",
            "#050914",
            12.5f
        ) {
            if (!AppUpdateManager.canInstallPackages(this@FloatingWidgetService)) {
                Toast.makeText(
                    this@FloatingWidgetService,
                    if (th) "กรุณากดอนุญาตติดตั้งแอปจากแหล่งนี้ แล้วกดอัปเดตอีกครั้ง" else "Allow installing from this source, then tap Update again",
                    Toast.LENGTH_LONG
                ).show()
                AppUpdateManager.openInstallPermissionSettings(this@FloatingWidgetService)
            } else {
                startDownloadOverlay(info)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        btnRow.addView(laterBtn)
        btnRow.addView(updateBtn)
        card.addView(btnRow)

        updateOverlayView = card
        runCatching { windowManager?.addView(card, lp) }
    }

    private fun startDownloadOverlay(info: AppUpdateInfo) {
        dismissUpdateOverlay()
        val th = isTh()

        val lp = WindowManager.LayoutParams(
            dp(316),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(),
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.65f
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientPillDrawable("#FA081020", "#FA111C33", "#00E5FF", 22)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }

        card.addView(TextView(this).apply {
            text = if (th) "กำลังดาวน์โหลดอัปเดต..." else "Downloading Update..."
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })

        val subText = TextView(this).apply {
            text = info.apkName
            textSize = 11.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(2), 0, dp(12))
        }
        card.addView(subText)

        val pctText = TextView(this).apply {
            text = "0%"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00E5FF"))
            gravity = Gravity.END
            setPadding(0, 0, 0, dp(6))
        }
        card.addView(pctText)

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(10)
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(progressBar)

        val statusLine = TextView(this).apply {
            text = if (th) "กรุณารอสักครู่ เมื่อเสร็จจะเปิดหน้าติดตั้งอัตโนมัติ" else "Please wait, installer will open automatically"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        card.addView(statusLine)

        updateOverlayView = card
        runCatching { windowManager?.addView(card, lp) }

        AppUpdateManager.downloadAndInstall(
            context = this,
            info = info,
            onProgress = { pct, readBytes, totalBytes ->
                progressBar.progress = pct
                pctText.text = "$pct%"
                if (totalBytes > 0L) {
                    subText.text = "${info.apkName} • ${String.format("%.1f / %.1f MB", readBytes / 1048576.0, totalBytes / 1048576.0)}"
                }
            },
            onComplete = {
                dismissUpdateOverlay()
            },
            onError = { err ->
                dismissUpdateOverlay()
                Toast.makeText(
                    this,
                    if (th) "ดาวน์โหลดไม่สำเร็จ ($err)" else "Download failed ($err)",
                    Toast.LENGTH_LONG
                ).show()
            }
        )
    }

    private fun dismissUpdateOverlay() {
        updateOverlayView?.let { runCatching { windowManager?.removeView(it) } }
        updateOverlayView = null
    }

    private fun selectActiveTab(tab: Int) {
        activeTab = tab
        btCard.visibility = if (tab == 0) View.VISIBLE else View.GONE
        wifiCard.visibility = if (tab == 1) View.VISIBLE else View.GONE
        hotspotCard.visibility = if (tab == 2) View.VISIBLE else View.GONE

        btTabBtn.background = if (tab == 0) pillDrawable("#172554", "#3B82F6", 1, 10) else pillDrawable("#00000000", null, 0, 10)
        btTabBtn.setTextColor(Color.parseColor(if (tab == 0) "#93C5FD" else "#CBD5E1"))

        wifiTabBtn.background = if (tab == 1) pillDrawable("#083344", "#06B6D4", 1, 10) else pillDrawable("#00000000", null, 0, 10)
        wifiTabBtn.setTextColor(Color.parseColor(if (tab == 1) "#67E8F9" else "#CBD5E1"))

        hotspotTabBtn.background = if (tab == 2) pillDrawable("#0F3D34", "#10B981", 1, 10) else pillDrawable("#00000000", null, 0, 10)
        hotspotTabBtn.setTextColor(Color.parseColor(if (tab == 2) "#6EE7B7" else "#CBD5E1"))

        refreshLayout()
    }

    private fun selectHotspotPage(page: Int) {
        hotspotPage = page
        hsPageQr.visibility = if (page == 0) View.VISIBLE else View.GONE
        hsPageStats.visibility = if (page == 1) View.VISIBLE else View.GONE
        hsPageClients.visibility = if (page == 2) View.VISIBLE else View.GONE

        listOf(dot0 to 0, dot1 to 1, dot2 to 2).forEach { (tv, idx) ->
            if (idx == page) {
                tv.background = pillDrawable("#E2B857", "#FDE68A", 1, 10)
                tv.setTextColor(Color.parseColor("#050914"))
            } else {
                tv.background = pillDrawable("#1E293B", "#334155", 1, 10)
                tv.setTextColor(Color.parseColor("#E2E8F0"))
            }
        }
        refreshLayout()
    }

    private fun clampPositionToScreen(lp: WindowManager.LayoutParams, view: View?) {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)

        var viewW = view?.width ?: 0
        var viewH = view?.height ?: 0
        if (view != null && (viewW <= 0 || viewH <= 0)) {
            runCatching {
                val wSpec = View.MeasureSpec.makeMeasureSpec(screenW, View.MeasureSpec.AT_MOST)
                val hSpec = View.MeasureSpec.makeMeasureSpec(screenH, View.MeasureSpec.AT_MOST)
                view.measure(wSpec, hSpec)
                viewW = view.measuredWidth
                viewH = view.measuredHeight
            }
        }
        if (viewW <= 0) viewW = if (expanded) dp(348) else dp(220)
        if (viewH <= 0) viewH = if (expanded) dp(420) else dp(64)

        val marginX = dp(8)
        val marginTop = dp(8)
        val marginBottom = dp(12)

        val maxX = (screenW - viewW - marginX).coerceAtLeast(marginX)
        val maxY = (screenH - viewH - marginBottom).coerceAtLeast(marginTop)

        lp.x = lp.x.coerceIn(marginX, maxX)
        lp.y = lp.y.coerceIn(marginTop, maxY)
    }

    private fun refreshLayout() {
        val root = rootView
        val lp = params
        if (root != null && lp != null) {
            clampPositionToScreen(lp, root)
            runCatching { windowManager?.updateViewLayout(root, lp) }
            root.post {
                val curLp = params ?: return@post
                val oldX = curLp.x
                val oldY = curLp.y
                clampPositionToScreen(curLp, root)
                if (curLp.x != oldX || curLp.y != oldY) {
                    runCatching { windowManager?.updateViewLayout(root, curLp) }
                    HotspotStore.saveWidgetPosition(this@FloatingWidgetService, curLp.x, curLp.y)
                }
            }
        }
    }

    private fun hideOverlayKeepBackground() {
        val th = isTh()
        HotspotStore.update { it.copy(floatingWidgetEnabled = false) }
        HotspotStore.savePrefs(this)
        Toast.makeText(
            this,
            if (th) "ซ่อนปุ่มลอยแล้ว • แตะไอคอนแอปหรือแจ้งเตือนเพื่อเรียกคืน" else "Overlay hidden • Tap app icon or notification to restore",
            Toast.LENGTH_LONG
        ).show()
        stopSelf()
    }

    private fun toggleExpanded() {
        expanded = !expanded
        expandedCol.visibility = if (expanded) View.VISIBLE else View.GONE
        expandToggleBtn.setImageResource(if (expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down)
        refreshLayout()
        if (expanded && !hasAutoShownDonateThisSession && DonateReminderManager.shouldShowPopup(this)) {
            hasAutoShownDonateThisSession = true
            showDonateOverlay()
        }
    }

    private fun updateStateUi() {
        val s = HotspotStore.state.value
        val th = s.language == AppLanguage.TH

        // Apply language labels
        langToggleBtn.text = if (th) "TH" else "EN"
        btTabBtn.text = if (th) "บลูทูธ" else "BT"
        wifiTabBtn.text = "Wi-Fi"
        hotspotTabBtn.text = if (th) "ฮอตสปอต" else "Hotspot"

        btTitleText.text = if (th) "บลูทูธ" else "Bluetooth"
        btDevicesTitle.text = if (th) "อุปกรณ์ที่เชื่อมต่ออยู่" else "Paired Devices"
        wifiTitleText.text = if (th) "ไวไฟ (Wi-Fi)" else "Wi-Fi"
        wifiSavedTitle.text = if (th) "เครือข่ายที่เชื่อมต่ออยู่" else "Connected Network"
        hsTitleText.text = if (th) "ฮอตสปอต" else "Hotspot"

        statsHeaderLabel.text = if (th) "ใช้ข้อมูลไปแล้ว" else "Data Used"
        downBoxLabel.text = if (th) "↓ ดาวน์โหลด" else "↓ Download"
        upBoxLabel.text = if (th) "↑ อัปโหลด" else "↑ Upload"
        resetStatsBtn.text = if (th) "↻ รีเซ็ต เริ่มนับใหม่" else "↻ Reset Counter"

        clientsHeaderLabel.text = if (th) "อุปกรณ์ที่เชื่อมต่ออยู่" else "Connected Devices"
        disconnectAllBtn.text = if (th) "ตัดการเชื่อมต่อทั้งหมด" else "Disconnect All"
        dot0.text = "QR"
        dot1.text = if (th) "สถิติข้อมูล" else "Usage"
        dot2.text = if (th) "อุปกรณ์" else "Devices"
        donateBtn.text = if (th) "☕ โดเนท" else "☕ Donate"
        checkUpdateBtn.text = if (th) "🔄 เช็กอัปเดต" else "🔄 Update"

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

        val onText = if (th) "เปิดอยู่" else "ON"
        val offText = if (th) "ปิดอยู่" else "OFF"

        // Bluetooth sub-card
        btStatusSub.text = if (s.isBluetoothOn) onText else offText
        btStatusSub.setTextColor(Color.parseColor(if (s.isBluetoothOn) "#34D399" else "#CBD5E1"))
        btSwitchBtn.text = if (s.isBluetoothOn) onText else offText
        btSwitchBtn.background = if (s.isBluetoothOn) pillDrawable("#10B981", "#34D399", 1, 14) else pillDrawable("#334155", "#475569", 1, 14)
        btSwitchBtn.setTextColor(Color.parseColor(if (s.isBluetoothOn) "#052E16" else "#F1F5F9"))
        val paired = AdbHotspotBridge.getPairedBluetoothNames()
        btDevicesText.text = if (paired.isNotEmpty()) paired.joinToString("\n") else if (th) "ยังไม่มีอุปกรณ์ที่เชื่อมต่อ" else "No paired devices"

        // Wi-Fi sub-card
        val wifiSsid = s.connectedWifiSsid.ifBlank { AdbHotspotBridge.getLocalWifiSsid(this) }
        if (wifiSsid.isNotBlank()) {
            HotspotStore.saveLastWifiSsid(this, wifiSsid)
        }
        val knownSsid = wifiSsid.ifBlank { s.lastWifiSsid }
        val isTempDisc = s.isSystemWifiOn && s.isWifiTempDisconnected
        val isConnectedToWifi = s.isSystemWifiOn && !isTempDisc && wifiSsid.isNotBlank()

        wifiStatusSub.text = when {
            !s.isSystemWifiOn -> offText
            isTempDisc -> if (th) "ตัดการเชื่อมต่อชั่วคราว" else "Temporarily Disconnected"
            wifiSsid.isNotBlank() -> if (th) "เชื่อมต่อ $wifiSsid" else "Connected: $wifiSsid"
            else -> onText
        }
        wifiStatusSub.setTextColor(Color.parseColor(if (isConnectedToWifi) "#34D399" else if (isTempDisc) "#38BDF8" else "#CBD5E1"))
        wifiSwitchBtn.text = if (s.isSystemWifiOn) onText else offText
        wifiSwitchBtn.background = if (s.isSystemWifiOn) pillDrawable("#10B981", "#34D399", 1, 14) else pillDrawable("#334155", "#475569", 1, 14)
        wifiSwitchBtn.setTextColor(Color.parseColor(if (s.isSystemWifiOn) "#052E16" else "#F1F5F9"))

        // Row 1: Saved/Connected Wi-Fi network (tap to reconnect)
        wifiNetworkName.text = when {
            !s.isSystemWifiOn -> if (th) "ปิด Wi-Fi อยู่" else "Wi-Fi is OFF"
            isConnectedToWifi -> "✓  $wifiSsid"
            knownSsid.isNotBlank() -> if (th) "$knownSsid  (แตะเพื่อเชื่อมต่อ)" else "$knownSsid  (Tap to connect)"
            else -> if (th) "เปิด Wi-Fi แล้ว (แตะเพื่อเชื่อมต่อ)" else "Wi-Fi ON (Tap to connect)"
        }
        wifiNetworkName.background = if (isConnectedToWifi) {
            pillDrawable("#11423B", "#10B981", 1, 12)
        } else {
            pillDrawable("#1E3048", "#334155", 1, 12)
        }
        wifiNetworkName.setTextColor(Color.parseColor(if (isConnectedToWifi) "#E2F8F0" else "#CBD5E1"))

        // Row 2: Temporary Disconnect toggle (shows ✓ when selected & stays disconnected until Row 1 is tapped)
        wifiDisconnectBtn.visibility = if (s.isSystemWifiOn) View.VISIBLE else View.GONE
        if (isTempDisc) {
            wifiDisconnectBtn.text = if (th) "✓  ตัดการเชื่อมต่อชั่วคราว" else "✓  Temporarily Disconnected"
            wifiDisconnectBtn.background = pillDrawable("#11423B", "#10B981", 1, 12)
            wifiDisconnectBtn.setTextColor(Color.parseColor("#6EE7B7"))
        } else {
            wifiDisconnectBtn.text = if (th) "ตัดการเชื่อมต่อชั่วคราว" else "Disconnect Temporarily"
            wifiDisconnectBtn.background = pillDrawable("#3B1522", "#F43F5E", 1, 12)
            wifiDisconnectBtn.setTextColor(Color.parseColor("#FDA4AF"))
        }

        // Hotspot sub-card
        hsStatusSub.text = when {
            s.isTogglingHotspot -> if (th) "กำลังดำเนินการ..." else "Starting..."
            s.isHotspotOn -> if (th) "เปิดอยู่ • ${s.clients.size} เครื่อง" else "ON • ${s.clients.size} devices"
            else -> if (th) "ปิดอยู่ • 0 เครื่อง" else "OFF • 0 devices"
        }
        hsStatusSub.setTextColor(Color.parseColor(if (s.isHotspotOn) "#34D399" else "#CBD5E1"))
        hsSwitchBtn.text = when {
            s.isTogglingHotspot -> "..."
            s.isHotspotOn -> onText
            else -> offText
        }
        hsSwitchBtn.background = if (s.isHotspotOn) pillDrawable("#10B981", "#34D399", 1, 14) else pillDrawable("#334155", "#475569", 1, 14)
        hsSwitchBtn.setTextColor(Color.parseColor(if (s.isHotspotOn) "#052E16" else "#F1F5F9"))

        val payload = s.qrPayload
        if (payload != lastQrPayload) {
            lastQrPayload = payload
            QrCodeHelper.generateBitmap(payload, 320)?.let { qrImageView.setImageBitmap(it) }
        }
        qrImageView.alpha = if (s.isLiveBroadcasting) 1f else 0.42f
        qrHintText.text = if (s.isLiveBroadcasting) {
            if (th) "สแกนเพื่อต่อ Wi-Fi ไม่ต้องพิมพ์รหัส" else "Scan QR to connect instantly"
        } else {
            if (th) "กดเปิดสวิตช์ด้านบนก่อนสแกน" else "Turn ON switch above to scan"
        }
        qrSsidText.text = s.cleanDisplaySsid

        hsFooterText.text = if (s.clients.isEmpty()) {
            if (th) "ไม่มีอุปกรณ์เชื่อมต่อ" else "No connected devices"
        } else {
            if (th) "เชื่อมต่ออยู่ ${s.clients.size} เครื่อง" else "${s.clients.size} device(s) connected"
        }
        renderFloatingClients(s.clients)

        atvIpTitleText.text = if (th) "IP สำหรับเชื่อมต่อ ATV Tools" else "IP Address (ATV Tools)"
        val (p2pIp, wlanIp) = AdbHotspotBridge.getLocalIpAddresses()
        val adbPort = s.adbPort
        val hsIpDisplay = if (p2pIp.isNotBlank()) "$p2pIp:$adbPort" else if (s.isHotspotOn) "192.168.49.1:$adbPort" else (if (th) "ยังไม่เปิดฮอตสปอต" else "Hotspot OFF")
        atvIpValueText.text = buildString {
            append(if (th) "ฮอตสปอต: $hsIpDisplay" else "Hotspot: $hsIpDisplay")
            if (wlanIp.isNotBlank()) {
                append("\nWi-Fi: $wlanIp:$adbPort")
            }
        }

        bandChip.text = if (th) "คลื่นสัญญาณ: ${s.band.label}" else "Band: ${s.band.label}"

        updateTelemetryUi()
    }

    private fun updateTelemetryUi() {
        val s = HotspotStore.state.value
        val t = HotspotStore.telemetry.value
        val th = s.language == AppLanguage.TH
        val mm = t.remainingSeconds / 60
        val ss = t.remainingSeconds % 60
        val timerStr = String.format("%02d:%02d", mm, ss)

        when {
            s.isTogglingHotspot -> {
                statusText.text = if (th) "กำลังสลับ..." else "Switching..."
                metaText.text = s.cleanDisplaySsid
            }
            s.isHotspotOn -> {
                statusText.text = if (th) "เปิด • $timerStr" else "ON • $timerStr"
                metaText.text = "↓${formatSpeed(t.downloadBytesPerSec)} • ↑${formatSpeed(t.uploadBytesPerSec)}"
            }
            else -> {
                statusText.text = if (th) "ปิดอยู่" else "OFF"
                metaText.text = "${s.cleanDisplaySsid} • ${s.band.shortLabel}"
            }
        }

        totalBigText.text = formatBytes(t.usageTotalBytes)
        val days = daysSince(t.usageStartDate)
        startDateText.text = if (th) {
            "ตั้งแต่ ${t.usageStartDate} ($days วัน)"
        } else {
            "Since ${t.usageStartDate} ($days d)"
        }
        downBoxValue.text = formatBytes(t.usageDownloadTotalBytes)
        downBoxSpeed.text = formatSpeed(t.downloadBytesPerSec)
        upBoxValue.text = formatBytes(t.usageUploadTotalBytes)
        upBoxSpeed.text = formatSpeed(t.uploadBytesPerSec)
        todayUsageText.text = if (th) "วันนี้ ${formatBytes(t.usageTodayBytes)}" else "Today ${formatBytes(t.usageTodayBytes)}"
    }

    override fun onDestroy() {
        stateCollectJob?.cancel()
        telemetryCollectJob?.cancel()
        dismissDialogOverlay()
        dismissDonateOverlay()
        dismissUpdateOverlay()
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
