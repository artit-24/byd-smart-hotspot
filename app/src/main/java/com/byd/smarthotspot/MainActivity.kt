package com.byd.smarthotspot

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.byd.smarthotspot.model.ConnectedClient
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.HotspotUiState
import com.byd.smarthotspot.model.ShareMode
import com.byd.smarthotspot.model.WifiBand
import com.byd.smarthotspot.model.formatBytes
import com.byd.smarthotspot.model.formatSpeed
import com.byd.smarthotspot.model.generateOneTimePassword
import com.byd.smarthotspot.model.todayDisplayDate
import com.byd.smarthotspot.service.FloatingWidgetService
import com.byd.smarthotspot.service.HotspotService
import com.byd.smarthotspot.util.AdbHotspotBridge
import com.byd.smarthotspot.util.QrCodeHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BgObsidian = Color(0xFF050914)
private val BgSapphire = Color(0xFF0A1224)
private val CardGlass = Color(0xFF0E172B)
private val CardGlassElevated = Color(0xFF13203B)
private val GoldLuxury = Color(0xFFE2B857)
private val GoldSoft = Color(0xFFFDE68A)
private val CyanElectric = Color(0xFF00E5FF)
private val EmeraldGlow = Color(0xFF10B981)
private val AmberWarm = Color(0xFFF59E0B)
private val RoseDanger = Color(0xFFF43F5E)
private val BorderSubtle = Color(0xFF223252)

private val BgGradient = Brush.verticalGradient(listOf(BgObsidian, BgSapphire))
private val CardGradient = Brush.verticalGradient(listOf(CardGlassElevated, CardGlass))
private val CardRimBrush = Brush.linearGradient(
    listOf(GoldLuxury.copy(alpha = 0.45f), CyanElectric.copy(alpha = 0.25f), BorderSubtle)
)
private val GoldCyanBrush = Brush.linearGradient(listOf(GoldLuxury, CyanElectric))
private val TabActiveBrush = Brush.horizontalGradient(listOf(GoldLuxury, CyanElectric))
private val TabInactiveBrush = Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
private val PowerOnBrush = Brush.linearGradient(listOf(CyanElectric, EmeraldGlow))
private val PowerBusyBrush = Brush.linearGradient(listOf(AmberWarm, GoldLuxury))
private val PowerOffBrush = Brush.linearGradient(listOf(Color(0xFF17223B), Color(0xFF0E1629)))

class MainActivity : ComponentActivity() {

    private var hasAttemptedAutoAdbThisResume = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* handled smoothly */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HotspotStore.load(this)

        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permLauncher.launch(needed.toTypedArray())
        }

        if (HotspotStore.state.value.backgroundServiceEnabled) {
            HotspotService.start(this)
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = CyanElectric,
                    secondary = GoldLuxury,
                    background = BgObsidian,
                    surface = CardGlass
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = BgObsidian) {
                    BydHotspotApp()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!hasAttemptedAutoAdbThisResume) {
            hasAttemptedAutoAdbThisResume = true
            autoConnectAdbIfNeeded()
        }
    }

    override fun onPause() {
        super.onPause()
        hasAttemptedAutoAdbThisResume = false
    }

    private fun autoConnectAdbIfNeeded() {
        if (AdbHotspotBridge.isConnected()) {
            HotspotStore.update { it.copy(isAdbConnected = true, isAdbConnecting = false) }
            if (HotspotStore.state.value.floatingWidgetEnabled && Settings.canDrawOverlays(this)) {
                FloatingWidgetService.start(this)
            }
            return
        }
        if (HotspotStore.state.value.isAdbConnecting) return

        val port = HotspotStore.state.value.adbPort
        lifecycleScope.launch {
            delay(350L)
            HotspotStore.update {
                it.copy(
                    isAdbConnecting = true,
                    adbLog = "กำลังเชื่อมต่อ Local ADB อัตโนมัติ..."
                )
            }
            val (ok, msg) = withContext(Dispatchers.IO) {
                AdbHotspotBridge.connectLocalAdb(this@MainActivity, port) { step ->
                    HotspotStore.update { it.copy(adbLog = step) }
                }
            }
            HotspotStore.update {
                it.copy(
                    isAdbConnected = ok,
                    isAdbConnecting = false,
                    adbLog = msg,
                    lastStatusMessage = if (ok) "พร้อมใช้งาน (ADB เชื่อมต่อแล้ว)" else "พร้อมใช้งาน"
                )
            }
            if (HotspotStore.state.value.floatingWidgetEnabled && Settings.canDrawOverlays(this@MainActivity)) {
                FloatingWidgetService.start(this@MainActivity)
            }
        }
    }
}

private fun exportAndShareLog(context: Context, logText: String): String {
    runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("BYD Smart Hotspot Log", logText))
    }

    return runCatching {
        val dir = File(context.cacheDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val file = File(dir, "byd_hotspot_log_$stamp.txt")
        file.writeText(logText, Charsets.UTF_8)

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "BYD Smart Hotspot Log ($stamp)")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "แชร์ไฟล์ Log (.txt)").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        "สร้างไฟล์ ${file.name} และคัดลอกลง Clipboard แล้ว"
    }.getOrElse { e ->
        "คัดลอกลง Clipboard แล้ว แต่เปิดหน้าแชร์ไม่ได้: ${e.message}"
    }
}

@Composable
fun BydHotspotApp() {
    val state by HotspotStore.state.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = remember { listOf("หน้าหลัก", "อุปกรณ์", "ตั้งค่า") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgGradient)
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(GoldCyanBrush)
                        .border(1.dp, GoldSoft.copy(alpha = 0.6f), RoundedCornerShape(13.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Wifi, contentDescription = null, tint = BgObsidian, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "BYD Smart Hotspot",
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 16.sp,
                            color = Color.White,
                            letterSpacing = 0.4.sp
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(GoldLuxury.copy(alpha = 0.16f))
                                .border(0.8.dp, GoldLuxury.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        ) {
                            Text("P.ARTIT", fontSize = 9.sp, color = GoldSoft, fontWeight = FontWeight.Bold)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        state.isAdbConnecting -> CyanElectric
                                        state.isAdbConnected -> EmeraldGlow
                                        else -> AmberWarm
                                    }
                                )
                        )
                        Text(
                            when {
                                state.isAdbConnecting -> "กำลังเชื่อมต่อ ADB อัตโนมัติ..."
                                state.isAdbConnected -> "ADB Connected • Wi-Fi Direct"
                                else -> "Wi-Fi Direct"
                            },
                            fontSize = 11.sp,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(CardGlass)
                    .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                tabs.forEachIndexed { idx, title ->
                    val active = selectedTab == idx
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (active) TabActiveBrush else TabInactiveBrush)
                            .clickable { selectedTab = idx }
                            .padding(horizontal = 22.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            title,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (active) BgObsidian else Color(0xFFCBD5E1)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        when (selectedTab) {
            0 -> DashboardTab(state)
            1 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { ClientsTab(state) }
            2 -> SettingsTab(state)
        }
    }
}

@Composable
private fun CountdownStatChip(modifier: Modifier = Modifier) {
    val telemetry by HotspotStore.telemetry.collectAsState()
    val mm = telemetry.remainingSeconds / 60
    val ss = telemetry.remainingSeconds % 60
    MiniStatChip("ตัดใน", String.format("%02d:%02d", mm, ss), GoldSoft, modifier)
}

@Composable
private fun DataTelemetryCard() {
    val context = LocalContext.current
    val telemetry by HotspotStore.telemetry.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(BgObsidian.copy(alpha = 0.65f))
            .border(1.dp, GoldLuxury.copy(alpha = 0.3f), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "สถิติการใช้ข้อมูล (${telemetry.usageStartDate} - ${todayDisplayDate()})",
                color = GoldSoft,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(RoseDanger.copy(alpha = 0.16f))
                    .border(0.8.dp, RoseDanger.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                    .clickable { HotspotService.resetUsage(context) }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Reset", tint = Color(0xFFFDA4AF), modifier = Modifier.size(12.dp))
                Text("รีเซ็ต", color = Color(0xFFFDA4AF), fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(Icons.Default.ArrowDownward, contentDescription = null, tint = EmeraldGlow, modifier = Modifier.size(14.dp))
                Text(formatSpeed(telemetry.downloadBytesPerSec), color = EmeraldGlow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(Icons.Default.ArrowUpward, contentDescription = null, tint = CyanElectric, modifier = Modifier.size(14.dp))
                Text(formatSpeed(telemetry.uploadBytesPerSec), color = CyanElectric, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                "วันนี้: ${formatBytes(telemetry.usageTodayBytes)}",
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "รวม: ${formatBytes(telemetry.usageTotalBytes)}",
                color = GoldSoft,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun DashboardTab(state: HotspotUiState) {
    val context = LocalContext.current
    val qrBitmap = remember(state.qrPayload) { QrCodeHelper.generateBitmap(state.qrPayload, 300) }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Column(
            modifier = Modifier
                .weight(1.12f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(24.dp))
                .background(CardGradient)
                .border(1.dp, CardRimBrush, RoundedCornerShape(24.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(96.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                state.isTogglingHotspot -> PowerBusyBrush
                                state.isHotspotOn -> PowerOnBrush
                                else -> PowerOffBrush
                            }
                        )
                        .border(
                            2.dp,
                            if (state.isHotspotOn || state.isTogglingHotspot) GoldSoft else GoldLuxury.copy(alpha = 0.5f),
                            CircleShape
                        )
                        .clickable(enabled = !state.isTogglingHotspot) {
                            HotspotService.toggleHotspot(context)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (state.isTogglingHotspot) {
                            CircularProgressIndicator(
                                color = BgObsidian,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(28.dp)
                            )
                            Spacer(Modifier.height(4.dp))
                            Text("กำลังทำงาน", color = BgObsidian, fontWeight = FontWeight.ExtraBold, fontSize = 10.sp)
                        } else {
                            Icon(
                                Icons.Default.PowerSettingsNew,
                                contentDescription = "Power",
                                tint = if (state.isHotspotOn) BgObsidian else GoldSoft,
                                modifier = Modifier.size(32.dp)
                            )
                            Text(
                                if (state.isHotspotOn) "ปิดใช้งาน" else "เปิดใช้งาน",
                                color = if (state.isHotspotOn) BgObsidian else Color.White,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            when {
                                state.isTogglingHotspot -> "กำลังดำเนินการ..."
                                state.isHotspotOn -> "กำลังปล่อยสัญญาณ"
                                else -> "พร้อมปล่อยสัญญาณ"
                            },
                            color = when {
                                state.isTogglingHotspot -> GoldSoft
                                state.isHotspotOn -> EmeraldGlow
                                else -> Color.White
                            },
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 17.sp
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(CyanElectric.copy(alpha = 0.14f))
                                .border(0.8.dp, CyanElectric.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text("Wi-Fi Direct", color = CyanElectric, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Text(
                        state.lastStatusMessage,
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MiniStatChip("คลื่น", state.band.label, CyanElectric, Modifier.weight(1f))
                        MiniStatChip("เชื่อมต่อ", "${state.clients.size} เครื่อง", Color.White, Modifier.weight(1f))
                        CountdownStatChip(Modifier.weight(1f))
                    }
                }
            }

            DataTelemetryCard()

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WifiBand.entries.forEach { band ->
                    val selected = state.band == band
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(13.dp))
                            .background(if (selected) CyanElectric.copy(alpha = 0.18f) else BgObsidian.copy(alpha = 0.6f))
                            .border(
                                1.2.dp,
                                if (selected) CyanElectric else BorderSubtle,
                                RoundedCornerShape(13.dp)
                            )
                            .clickable {
                                HotspotStore.update { it.copy(band = band) }
                                HotspotStore.savePrefs(context)
                            }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            band.label,
                            color = if (selected) CyanElectric else Color(0xFFCBD5E1),
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ModeButton(
                    title = "ใช้งานต่อเนื่อง",
                    selected = state.shareMode == ShareMode.PERSISTENT,
                    accent = EmeraldGlow,
                    modifier = Modifier.weight(1f)
                ) {
                    HotspotStore.update { it.copy(shareMode = ShareMode.PERSISTENT) }
                    HotspotStore.savePrefs(context)
                }
                ModeButton(
                    title = "ครั้งเดียว (สุ่มรหัส)",
                    selected = state.shareMode == ShareMode.ONE_TIME,
                    accent = GoldLuxury,
                    modifier = Modifier.weight(1f)
                ) {
                    HotspotStore.update {
                        it.copy(shareMode = ShareMode.ONE_TIME, oneTimePassword = generateOneTimePassword())
                    }
                    HotspotStore.savePrefs(context)
                }
            }
        }

        // RIGHT COLUMN: Simple 1-tap Scan QR Code Showcase (no password clutter)
        Column(
            modifier = Modifier
                .weight(0.88f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(24.dp))
                .background(CardGradient)
                .border(1.dp, CardRimBrush, RoundedCornerShape(24.dp))
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "สแกน QR Code เพื่อเชื่อมต่อ",
                    color = GoldSoft,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 14.sp
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (state.isLiveBroadcasting) EmeraldGlow.copy(alpha = 0.18f)
                            else AmberWarm.copy(alpha = 0.16f)
                        )
                        .border(
                            0.8.dp,
                            if (state.isLiveBroadcasting) EmeraldGlow else AmberWarm,
                            RoundedCornerShape(8.dp)
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        if (state.isLiveBroadcasting) "สแกนเพื่อต่อ Wi-Fi ไม่ต้องพิมพ์รหัส" else "กรุณากดปุ่มเปิดด้านซ้ายก่อนสแกน",
                        color = if (state.isLiveBroadcasting) EmeraldGlow else GoldSoft,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            qrBitmap?.let { bmp ->
                Box(
                    modifier = Modifier
                        .size(204.dp)
                        .alpha(if (state.isLiveBroadcasting) 1f else 0.42f)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color.White)
                        .border(
                            2.dp,
                            if (state.isLiveBroadcasting) EmeraldGlow else GoldLuxury.copy(alpha = 0.6f),
                            RoundedCornerShape(20.dp)
                        )
                        .padding(10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Wi-Fi QR Code",
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            Text(
                state.displaySsid,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ClientsTab(state: HotspotUiState) {
    val context = LocalContext.current
    var renamingClient by remember { mutableStateOf<ConnectedClient?>(null) }
    var renameInput by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(CardGradient)
            .border(1.dp, CardRimBrush, RoundedCornerShape(24.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("อุปกรณ์ที่เชื่อมต่ออยู่ (${state.clients.size})", color = GoldSoft, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            if (state.clients.isNotEmpty()) {
                OutlinedButton(onClick = { HotspotService.disconnectClients(context) }) {
                    Text("ตัดการเชื่อมต่อทั้งหมด", color = RoseDanger, fontSize = 11.5.sp)
                }
            }
        }
        Text(
            "หากไม่มีอุปกรณ์เชื่อมต่อครบ ${state.autoOffMinutes} นาที ระบบจะตัดการทำงานอัตโนมัติ",
            color = Color(0xFF94A3B8),
            fontSize = 12.sp
        )
        if (state.clients.isEmpty()) {
            Text("ยังไม่มีอุปกรณ์เชื่อมต่อ", color = Color(0xFF64748B), modifier = Modifier.padding(vertical = 14.dp))
        } else {
            state.clients.forEach { c ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(BgObsidian.copy(alpha = 0.65f))
                        .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(c.deviceName, color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text("${c.ip} • ${c.macOrId}", color = CyanElectric, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = {
                                renamingClient = c
                                renameInput = c.deviceName
                            }
                        ) {
                            Text("เปลี่ยนชื่อ", color = GoldSoft, fontSize = 11.sp)
                        }
                        OutlinedButton(
                            onClick = { HotspotStore.removeDevice(context, c.macOrId) }
                        ) {
                            Text("ลบ", color = RoseDanger, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }

    renamingClient?.let { target ->
        AlertDialog(
            onDismissRequest = { renamingClient = null },
            title = { Text("เปลี่ยนชื่ออุปกรณ์", color = GoldSoft) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text("ชื่ออุปกรณ์") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (renameInput.isNotBlank()) {
                        HotspotStore.renameDevice(context, target.macOrId, renameInput)
                    }
                    renamingClient = null
                }) {
                    Text("บันทึก", color = CyanElectric)
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingClient = null }) {
                    Text("ยกเลิก", color = Color(0xFF94A3B8))
                }
            }
        )
    }
}

@Composable
private fun SettingsTab(state: HotspotUiState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var ssidInput by remember(state.ssid) { mutableStateOf(state.ssid) }
    var autoOffInput by remember(state.autoOffMinutes) { mutableFloatStateOf(state.autoOffMinutes.toFloat()) }
    var configNotice by remember { mutableStateOf("") }
    var exportNotice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // LEFT: Wi-Fi Direct Name + Auto-Off (no unnecessary password editing)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(24.dp))
                .background(CardGradient)
                .border(1.dp, CardRimBrush, RoundedCornerShape(24.dp))
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("ตั้งค่าเครือข่าย Wi-Fi Direct", color = GoldSoft, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)

            OutlinedTextField(
                value = ssidInput,
                onValueChange = { ssidInput = it },
                label = { Text("ชื่อ Wi-Fi (SSID)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            if (configNotice.isNotEmpty()) {
                Text(configNotice, color = CyanElectric, fontSize = 11.sp, lineHeight = 15.sp)
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = GoldLuxury,
                        contentColor = BgObsidian
                    ),
                    onClick = {
                        val cleanSsid = ssidInput.trim()
                        if (cleanSsid.isEmpty()) {
                            configNotice = "กรุณาระบุชื่อ Wi-Fi"
                            return@Button
                        }
                        val mins = autoOffInput.toInt()
                        HotspotStore.update {
                            it.copy(
                                ssid = cleanSsid,
                                autoOffMinutes = mins
                            )
                        }
                        HotspotStore.updateTelemetry { it.copy(remainingSeconds = mins * 60) }
                        HotspotStore.savePrefs(context)
                        configNotice = "บันทึกชื่อ '$cleanSsid' แล้ว ✅ (กดเปิด Wi-Fi Direct เพื่อเริ่มใช้ชื่อใหม่)"
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("บันทึกชื่อ Wi-Fi", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = { AdbHotspotBridge.openSystemHotspotSettings(context) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("ตั้งค่ารถ", fontSize = 12.sp, color = Color.White)
                }
            }

            Text(
                "ปิดอัตโนมัติเมื่อไม่มีการเชื่อมต่อ: ${autoOffInput.toInt()} นาที",
                color = Color(0xFFCBD5E1),
                fontSize = 12.sp
            )
            Slider(
                value = autoOffInput,
                onValueChange = { autoOffInput = it },
                onValueChangeFinished = {
                    val mins = autoOffInput.toInt()
                    HotspotStore.update { it.copy(autoOffMinutes = mins) }
                    HotspotStore.updateTelemetry { it.copy(remainingSeconds = mins * 60) }
                    HotspotStore.savePrefs(context)
                },
                valueRange = 1f..30f
            )

            Spacer(Modifier.weight(1f))
            Text(
                "BYD Smart Hotspot v3.1.7 • Created by P.ARTIT",
                color = GoldLuxury.copy(alpha = 0.75f),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        // RIGHT: Clean ADB & Background Controls
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(24.dp))
                .background(CardGradient)
                .border(1.dp, CardRimBrush, RoundedCornerShape(24.dp))
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("การเชื่อมต่อ ADB & บริการพื้นหลัง", color = GoldSoft, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)

            Button(
                enabled = !busy && !state.isAdbConnecting,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CyanElectric,
                    contentColor = BgObsidian
                ),
                onClick = {
                    val port = state.adbPort
                    HotspotStore.update { it.copy(isAdbConnecting = true, adbLog = "กำลังเชื่อมต่อ Local ADB...") }
                    busy = true
                    scope.launch {
                        val (ok, msg) = withContext(Dispatchers.IO) {
                            AdbHotspotBridge.connectLocalAdb(context, port) { step ->
                                HotspotStore.update { it.copy(adbLog = step) }
                            }
                        }
                        HotspotStore.update {
                            it.copy(isAdbConnected = ok, isAdbConnecting = false, adbLog = msg)
                        }
                        busy = false
                    }
                },
                modifier = Modifier.fillMaxWidth().height(44.dp)
            ) {
                Text(
                    if (busy || state.isAdbConnecting) "กำลังเชื่อมต่อ Local ADB..." else "เชื่อมต่อ Local ADB ใหม่",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        exportNotice = ""
                        HotspotStore.update { it.copy(adbLog = "กำลังตรวจสอบ DiLink ...") }
                        scope.launch {
                            val diag = withContext(Dispatchers.IO) { AdbHotspotBridge.runDiagnostics(context) }
                            HotspotStore.update { it.copy(isAdbConnected = AdbHotspotBridge.isConnected(), adbLog = diag) }
                            busy = false
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("ตรวจ Log", fontSize = 11.5.sp, color = Color.White)
                }
                OutlinedButton(
                    enabled = state.adbLog.isNotBlank(),
                    onClick = { exportNotice = exportAndShareLog(context, state.adbLog) },
                    modifier = Modifier.weight(1.2f)
                ) {
                    Text("ส่งออก Log (.txt)", fontSize = 11.5.sp, color = CyanElectric)
                }
            }

            if (exportNotice.isNotEmpty()) {
                Text(exportNotice, color = EmeraldGlow, fontSize = 10.5.sp)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("ป๊อบอัพหน้าต่างลอย (ลากย้ายได้)", color = Color.White, fontSize = 12.sp)
                Switch(
                    checked = state.floatingWidgetEnabled,
                    onCheckedChange = { enabled ->
                        HotspotStore.update { it.copy(floatingWidgetEnabled = enabled) }
                        HotspotStore.savePrefs(context)
                        if (enabled) {
                            if (Settings.canDrawOverlays(context)) {
                                FloatingWidgetService.start(context)
                            } else {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                                context.startActivity(intent)
                            }
                        } else {
                            FloatingWidgetService.stop(context)
                        }
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("ทำงานในพื้นหลัง (ปิดแอปไม่ดับ)", color = Color.White, fontSize = 12.sp)
                Switch(
                    checked = state.backgroundServiceEnabled,
                    onCheckedChange = { enabled ->
                        HotspotStore.update { it.copy(backgroundServiceEnabled = enabled) }
                        HotspotStore.savePrefs(context)
                        if (enabled) HotspotService.start(context) else HotspotService.stop(context)
                    }
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(BgObsidian.copy(alpha = 0.75f))
                    .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(10.dp)
            ) {
                SelectionContainer {
                    Text(
                        state.adbLog,
                        color = Color(0xFFCBD5E1),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 14.sp,
                        softWrap = true
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniStatChip(label: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(BgObsidian.copy(alpha = 0.6f))
            .border(0.8.dp, BorderSubtle, RoundedCornerShape(10.dp))
            .padding(vertical = 5.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(label, color = Color(0xFF94A3B8), fontSize = 9.sp)
        Text(value, color = valueColor, fontWeight = FontWeight.Bold, fontSize = 11.5.sp, maxLines = 1)
    }
}

@Composable
private fun ModeButton(
    title: String,
    selected: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(13.dp))
            .background(if (selected) accent.copy(alpha = 0.2f) else BgObsidian.copy(alpha = 0.6f))
            .border(1.2.dp, if (selected) accent else BorderSubtle, RoundedCornerShape(13.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(title, color = if (selected) accent else Color(0xFFCBD5E1), fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
}
