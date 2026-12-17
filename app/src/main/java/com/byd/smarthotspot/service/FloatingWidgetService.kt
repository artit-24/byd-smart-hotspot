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
import kotlin.math.abs

class FloatingWidgetService : Service() {

    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var qrOverlayView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var collectJob: Job? = null

    private lateinit var compactRow: LinearLayout
    private lateinit var expandedCol: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var metaText: TextView
    private lateinit var quickPowerBtn: ImageView
    private lateinit var expandToggleBtn: ImageView

    private lateinit var expTitleText: TextView
    private lateinit var expSubText: TextView
    private lateinit var expPowerBtn: TextView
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
        collectJob = scope.launch {
            HotspotStore.state.collectLatest { updateUi() }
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
        radiusDp: Int = 18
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
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor(textHex))
        background = pillDrawable(fillHex, strokeHex, 1, 14)
        setPadding(dp(12), dp(10), dp(12), dp(10))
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
                    true // MUST return true so Android delivers ACTION_MOVE on BYD screen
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

        // Outer luxury obsidian glass card with metallic cyan-teal rim
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientPillDrawable("#F00A1324", "#EB111C33", "#8022D3EE", 24)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = dp(12).toFloat()
            }
        }

        // ---- COMPACT PILL ROW (also acts as the drag handle!) ----
        compactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val grip = ImageView(this).apply {
            setImageResource(R.drawable.ic_drag_dots)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(24)).apply {
                marginEnd = dp(4)
            }
        }

        quickPowerBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_power)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = pillDrawable("#1E293B", "#475569", 1, 20)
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
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        statusLine.addView(statusDot)
        statusLine.addView(statusText)

        metaText = TextView(this).apply {
            text = "BYD • 5G • 0"
            textSize = 10.5f
            setTextColor(Color.parseColor("#67E8F9"))
        }
        infoCol.addView(statusLine)
        infoCol.addView(metaText)

        expandToggleBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_down)
            setColorFilter(Color.parseColor("#0B111E"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = gradientPillDrawable("#22D3EE", "#10B981", null, 14)
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { toggleExpanded() }
        }

        compactRow.addView(grip)
        compactRow.addView(quickPowerBtn)
        compactRow.addView(infoCol)
        compactRow.addView(expandToggleBtn)

        // Make the entire compact pill smoothly draggable!
        attachDragListener(compactRow) { toggleExpanded() }

        // ---- EXPANDED LUXURY MINI-DASHBOARD ----
        expandedCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(10), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(250), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#2A3A56"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply { bottomMargin = dp(10) }
        }
        expandedCol.addView(divider)

        val expHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val expTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        expTitleText = TextView(this).apply {
            text = "Hotspot ปิดอยู่"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        expSubText = TextView(this).apply {
            text = "ตัดอัตโนมัติ 10:00"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        expTextCol.addView(expTitleText)
        expTextCol.addView(expSubText)

        expPowerBtn = TextView(this).apply {
            text = "เปิด"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0B111E"))
            background = gradientPillDrawable("#22D3EE", "#10B981", null, 14)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { HotspotService.toggleHotspot(this@FloatingWidgetService) }
        }
        expHeaderRow.addView(expTextCol)
        expHeaderRow.addView(expPowerBtn)
        // Also draggable from expanded header
        attachDragListener(expHeaderRow)
        expandedCol.addView(expHeaderRow)

        val rowChips1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        bandChip = makeChipButton("คลื่น: 5 GHz", "#16243D", "#334E73", "#67E8F9") {
            HotspotStore.update {
                it.copy(band = if (it.band == WifiBand.BAND_5) WifiBand.BAND_2_4 else WifiBand.BAND_5)
            }
            HotspotStore.savePrefs(this@FloatingWidgetService)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        modeChip = makeChipButton("ต่อเนื่อง", "#142A2E", "#2C6B5E", "#6EE7B7") {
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
        val qrBtn = makeChipButton("QR ด่วน", "#103247", "#22D3EE", "#E0F2FE") {
            showQuickQrOverlay(layoutType)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val openFullBtn = makeChipButton("เต็มจอ", "#1E293B", "#475569", "#F1F5F9") {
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
            background = gradientPillDrawable("#F50A1324", "#F5111C33", "#9922D3EE", 28)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = dp(18).toFloat()
            }
        }

        val title = TextView(this).apply {
            text = "สแกนเชื่อมต่อ Wi-Fi"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(10))
        }
        val qrFrame = LinearLayout(this).apply {
            background = pillDrawable("#FFFFFF", null, 0, 18)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val img = ImageView(this).apply {
            setImageBitmap(qrBitmap)
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(200))
        }
        qrFrame.addView(img)

        val ssidTv = TextView(this).apply {
            text = "ชื่อ: ${s.ssid}"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, dp(10), 0, dp(2))
        }
        val passTv = TextView(this).apply {
            text = "รหัสผ่าน: ${s.activePassword}"
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#67E8F9"))
            setPadding(0, 0, 0, dp(12))
        }
        val closeBtn = makeChipButton("ปิดหน้าต่าง", "#1E293B", "#475569", "#FFFFFF") {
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

    private fun updateUi() {
        val s = HotspotStore.state.value
        val mm = s.remainingSeconds / 60
        val ss = s.remainingSeconds % 60
        val timerStr = String.format("%02d:%02d", mm, ss)

        if (s.isHotspotOn) {
            statusDot.background = pillDrawable("#10B981", null, 0, 5)
            statusText.text = "เปิด • $timerStr"
            quickPowerBtn.background = gradientPillDrawable("#22D3EE", "#10B981", null, 20)
            quickPowerBtn.setColorFilter(Color.parseColor("#0B111E"))
            expTitleText.text = "กำลังปล่อย ${s.band.label}"
            expSubText.text = "${s.clients.size} เครื่อง • ตัดใน $timerStr"
            expPowerBtn.text = "ปิด"
            expPowerBtn.background = pillDrawable("#3B1C26", "#F43F5E", 1, 14)
            expPowerBtn.setTextColor(Color.parseColor("#FDA4AF"))
        } else {
            statusDot.background = pillDrawable("#64748B", null, 0, 5)
            statusText.text = "ปิดอยู่"
            quickPowerBtn.background = pillDrawable("#1E293B", "#475569", 1, 20)
            quickPowerBtn.setColorFilter(Color.WHITE)
            expTitleText.text = "Hotspot ปิดอยู่"
            expSubText.text = "ตัดอัตโนมัติ ${s.autoOffMinutes}:00"
            expPowerBtn.text = "เปิด"
            expPowerBtn.background = gradientPillDrawable("#22D3EE", "#10B981", null, 14)
            expPowerBtn.setTextColor(Color.parseColor("#0B111E"))
        }

        metaText.text = "${s.ssid} • ${s.band.shortLabel} • ${s.clients.size}"
        bandChip.text = "คลื่น: ${s.band.label}"
        if (s.shareMode == ShareMode.ONE_TIME) {
            modeChip.text = "ครั้งเดียว"
            modeChip.background = pillDrawable("#33250B", "#F59E0B", 1, 14)
            modeChip.setTextColor(Color.parseColor("#FCD34D"))
        } else {
            modeChip.text = "ต่อเนื่อง"
            modeChip.background = pillDrawable("#142A2E", "#10B981", 1, 14)
            modeChip.setTextColor(Color.parseColor("#6EE7B7"))
        }
    }

    override fun onDestroy() {
        collectJob?.cancel()
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        qrOverlayView?.let { runCatching { windowManager?.removeView(it) } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
