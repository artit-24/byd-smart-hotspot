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
import android.os.PowerManager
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
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.HotspotUiState
import com.byd.smarthotspot.model.ShareMode
import com.byd.smarthotspot.model.WifiBand
import com.byd.smarthotspot.model.generateOneTimePassword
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

private val BgDark = Color(0xFF0A101D)
private val CardDark = Color(0xFF121C2E)
private val CyanAccent = Color(0xFF06B6D4)
private val EmeraldAccent = Color(0xFF10B981)
private val AmberAccent = Color(0xFFF59E0B)

class MainActivity : ComponentActivity() {

    private var hasAttemptedAutoAdbThisResume = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HotspotStore.load(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (HotspotStore.state.value.backgroundServiceEnabled) {
            HotspotService.start(this)
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = CyanAccent,
                    secondary = EmeraldAccent,
                    background = BgDark,
                    surface = CardDark
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = BgDark) {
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
            // Brief delay so the Activity window is visible before the Allow ADB debugging popup appears
            delay(500L)
            HotspotStore.update {
                it.copy(
                    isAdbConnecting = true,
                    adbLog = "กำลังขอสิทธิ์ Local ADB อัตโนมัติ (127.0.0.1:$port)..."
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
                    lastStatusMessage = if (ok) "เชื่อมต่อ ADB สำเร็จ" else "โหมดปกติ (ไม่พบ ADB)"
                )
            }
            if (HotspotStore.state.value.floatingWidgetEnabled && Settings.canDrawOverlays(this@MainActivity)) {
                FloatingWidgetService.start(this@MainActivity)
            }
        }
    }
}

private fun exportAndShareLog(context: Context, logText: String): String {
    // 1) Copy to clipboard immediately as fallback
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
    val tabs = listOf("หน้าหลัก", "อุปกรณ์", "ตั้งค่า")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        // Compact single-row header + 3 tabs
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(Brush.linearGradient(listOf(CyanAccent, EmeraldAccent))),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Wifi, contentDescription = null, tint = BgDark, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("BYD Smart Hotspot", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
                        Text("by P.ARTIT", fontSize = 10.sp, color = Color(0xFF64748B), fontWeight = FontWeight.Medium)
                    }
                    Text(
                        when {
                            state.isAdbConnecting -> "กำลังขอสิทธิ์ ADB อัตโนมัติ..."
                            state.isAdbConnected -> "ADB Connected (เต็มระบบ)"
                            else -> "โหมดปกติ (ไม่ปลดล็อค ADB)"
                        },
                        fontSize = 11.sp,
                        color = when {
                            state.isAdbConnecting -> CyanAccent
                            state.isAdbConnected -> EmeraldAccent
                            else -> AmberAccent
                        }
                    )
                }
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(CardDark)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                tabs.forEachIndexed { idx, title ->
                    val active = selectedTab == idx
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (active) CyanAccent else Color.Transparent)
                            .clickable { selectedTab = idx }
                            .padding(horizontal = 20.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            title,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (active) BgDark else Color(0xFFCBD5E1)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        when (selectedTab) {
            0 -> DashboardTab(state) { selectedTab = 2 }
            1 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { ClientsTab(state) }
            2 -> SettingsTab(state)
        }
    }
}

@Composable
private fun DashboardTab(state: HotspotUiState, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val qrBitmap = remember(state.qrPayload) { QrCodeHelper.generateBitmap(state.qrPayload, 440) }
    val mm = state.remainingSeconds / 60
    val ss = state.remainingSeconds % 60
    var showPass by remember { mutableStateOf(true) }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // LEFT COLUMN
        Column(
            modifier = Modifier
                .weight(1.05f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(20.dp))
                .background(CardDark)
                .border(1.dp, Color(0xFF1E2D45), RoundedCornerShape(20.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(104.dp)
                        .clip(CircleShape)
                        .background(
                            if (state.isHotspotOn) Brush.linearGradient(listOf(CyanAccent, EmeraldAccent))
                            else Brush.linearGradient(listOf(Color(0xFF1E293B), Color(0xFF334155)))
                        )
                        .border(
                            2.dp,
                            if (state.isHotspotOn) Color(0xFF67E8F9) else Color(0xFF475569),
                            CircleShape
                        )
                        .clickable { HotspotService.toggleHotspot(context) },
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Default.PowerSettingsNew,
                            contentDescription = "Power",
                            tint = if (state.isHotspotOn) BgDark else Color.White,
                            modifier = Modifier.size(34.dp)
                        )
                        Text(
                            if (state.isHotspotOn) "ปิดใช้งาน" else "เปิดใช้งาน",
                            color = if (state.isHotspotOn) BgDark else Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        if (state.isHotspotOn) "กำลังปล่อยสัญญาณ" else "Hotspot ปิดอยู่",
                        color = if (state.isHotspotOn) EmeraldAccent else Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                    Text(
                        state.lastStatusMessage,
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoPill("คลื่นความถี่", state.band.label, CyanAccent, Modifier.weight(1f))
                InfoPill("เชื่อมต่อ", "${state.clients.size} เครื่อง", Color.White, Modifier.weight(1f))
                InfoPill("ตัดอัตโนมัติ", String.format("%02d:%02d", mm, ss), EmeraldAccent, Modifier.weight(1f))
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WifiBand.entries.forEach { band ->
                    val selected = state.band == band
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(13.dp))
                            .background(if (selected) CyanAccent.copy(alpha = 0.2f) else BgDark)
                            .border(
                                1.5.dp,
                                if (selected) CyanAccent else Color(0xFF1E293B),
                                RoundedCornerShape(13.dp)
                            )
                            .clickable {
                                HotspotStore.update { it.copy(band = band) }
                                HotspotStore.savePrefs(context)
                            }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            band.label,
                            color = if (selected) CyanAccent else Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ModeButton(
                    title = "ใช้งานต่อเนื่อง",
                    selected = state.shareMode == ShareMode.PERSISTENT || !state.canWriteApConfig,
                    accent = EmeraldAccent,
                    modifier = Modifier.weight(1f)
                ) {
                    HotspotStore.update { it.copy(shareMode = ShareMode.PERSISTENT) }
                    HotspotStore.savePrefs(context)
                }
                ModeButton(
                    title = if (state.canWriteApConfig) "ครั้งเดียว (สุ่มรหัส)" else "ครั้งเดียว (รถล็อก)",
                    selected = state.shareMode == ShareMode.ONE_TIME && state.canWriteApConfig,
                    accent = if (state.canWriteApConfig) AmberAccent else Color(0xFF475569),
                    modifier = Modifier.weight(1f)
                ) {
                    if (state.canWriteApConfig) {
                        HotspotStore.update {
                            it.copy(shareMode = ShareMode.ONE_TIME, oneTimePassword = generateOneTimePassword())
                        }
                        HotspotStore.savePrefs(context)
                    } else {
                        HotspotStore.update {
                            it.copy(lastStatusMessage = "รถรุ่นนี้ล็อกการเปลี่ยนรหัสผ่าน ADB — ใช้โหมดใช้งานต่อเนื่องเพื่อกัน QR สแกนไม่ติด")
                        }
                    }
                }
            }
        }

        // RIGHT COLUMN
        Column(
            modifier = Modifier
                .weight(0.95f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(20.dp))
                .background(CardDark)
                .border(1.dp, Color(0xFF1E2D45), RoundedCornerShape(20.dp))
                .padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "สแกน QR Code เพื่อเชื่อมต่อ Wi-Fi",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )

            if (state.isUsingUnverifiedDefault) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(AmberAccent.copy(alpha = 0.16f))
                        .border(1.dp, AmberAccent.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                        .clickable { onOpenSettings() }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        "⚠ ยังไม่ได้ยืนยันรหัสจริงจากรถ — แตะที่นี่เพื่อไปตั้งค่าให้ตรงกับรถ",
                        color = Color(0xFFFDE68A),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 13.sp
                    )
                }
            }

            qrBitmap?.let { bmp ->
                Box(
                    modifier = Modifier
                        .size(if (state.isUsingUnverifiedDefault) 172.dp else 196.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .padding(8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Wi-Fi QR Code",
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "SSID: ${state.ssid}",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        "รหัส: ${if (showPass) state.activePassword else "••••••••"}",
                        color = CyanAccent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    TextButton(
                        onClick = { showPass = !showPass },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) {
                        Text(if (showPass) "ซ่อน" else "แสดง", fontSize = 11.sp)
                    }
                    if (state.shareMode == ShareMode.ONE_TIME && state.canWriteApConfig) {
                        TextButton(
                            onClick = {
                                HotspotStore.update { it.copy(oneTimePassword = generateOneTimePassword()) }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            Text("สุ่มใหม่", color = AmberAccent, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ClientsTab(state: HotspotUiState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(CardDark)
            .border(1.dp, Color(0xFF1E2D45), RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("อุปกรณ์ที่เชื่อมต่ออยู่ (${state.clients.size})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        Text(
            "หากไม่มีอุปกรณ์เชื่อมต่อครบ ${state.autoOffMinutes} นาที ระบบจะตัดการทำงานอัตโนมัติ (ในโหมด ADB)",
            color = Color(0xFF94A3B8),
            fontSize = 12.sp
        )
        if (state.clients.isEmpty()) {
            Text("ยังไม่มีอุปกรณ์เชื่อมต่อ", color = Color(0xFF64748B), modifier = Modifier.padding(vertical = 12.dp))
        } else {
            state.clients.forEach { c ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(BgDark)
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(c.deviceName, color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text("${c.ip} • ${c.macOrId}", color = Color(0xFF94A3B8), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(state: HotspotUiState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var ssidInput by remember(state.ssid) { mutableStateOf(state.ssid) }
    var passInput by remember(state.persistentPassword) { mutableStateOf(state.persistentPassword) }
    var autoOffInput by remember(state.autoOffMinutes) { mutableFloatStateOf(state.autoOffMinutes.toFloat()) }
    var portInput by remember(state.adbPort) { mutableStateOf(state.adbPort.toString()) }
    var configNotice by remember { mutableStateOf("") }
    var exportNotice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    // Compact 2-Column Landscape Settings (Hotspot left | ADB & System right)
    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // LEFT: Wi-Fi Hotspot & Auto-Off
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(20.dp))
                .background(CardDark)
                .border(1.dp, Color(0xFF1E2D45), RoundedCornerShape(20.dp))
                .padding(14.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("เครือข่าย Wi-Fi Hotspot", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)

            if (state.isUsingUnverifiedDefault || !state.canWriteApConfig) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(AmberAccent.copy(alpha = 0.14f))
                        .border(1.dp, AmberAccent.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    val warningText = buildString {
                        if (state.isUsingUnverifiedDefault) {
                            append("⚠ ชื่อ/รหัสผ่านยังเป็นค่าเริ่มต้นและยังไม่ยืนยันจากรถ")
                        }
                        if (!state.canWriteApConfig) {
                            if (isNotEmpty()) append("\n")
                            append("🔒 รถล็อกการเปลี่ยนรหัสผ่าน ADB — กด 'ตั้งค่ารถ' เพื่อตั้งชื่อ/รหัสให้ตรงกัน (โหมดสุ่มรหัสถูกปิดไว้)")
                        }
                    }
                    Text(
                        warningText,
                        color = Color(0xFFFDE68A),
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
                }
            }

            OutlinedTextField(
                value = ssidInput,
                onValueChange = { ssidInput = it },
                label = { Text("ชื่อ Wi-Fi (SSID)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            OutlinedTextField(
                value = passInput,
                onValueChange = { passInput = it },
                label = { Text("รหัสผ่าน (อย่างน้อย 8 ตัวอักษร)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            if (configNotice.isNotEmpty()) {
                Text(configNotice, color = CyanAccent, fontSize = 11.sp, lineHeight = 15.sp)
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !busy,
                    onClick = {
                        val cleanSsid = ssidInput.trim()
                        val cleanPass = passInput.trim()
                        if (cleanSsid.isEmpty()) {
                            configNotice = "กรุณาระบุชื่อ Wi-Fi"
                            return@Button
                        }
                        if (cleanPass.length < 8) {
                            configNotice = "รหัสผ่านต้องมีอย่างน้อย 8 ตัวอักษร"
                            return@Button
                        }
                        HotspotStore.update {
                            it.copy(
                                ssid = cleanSsid,
                                persistentPassword = cleanPass,
                                isConfigVerified = true,
                                autoOffMinutes = autoOffInput.toInt(),
                                remainingSeconds = autoOffInput.toInt() * 60
                            )
                        }
                        HotspotStore.savePrefs(context)
                        busy = true
                        configNotice = "กำลังบันทึกและตรวจสอบกับระบบรถ..."
                        scope.launch {
                            val (_, msg) = withContext(Dispatchers.IO) {
                                AdbHotspotBridge.applyHotspotConfig(context, cleanSsid, cleanPass, state.band)
                            }
                            configNotice = msg
                            busy = false
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("บันทึกชื่อ/รหัส", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { AdbHotspotBridge.openSystemHotspotSettings(context) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("ตั้งค่ารถ", fontSize = 12.sp)
                }
            }

            OutlinedButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    configNotice = "กำลังดึงชื่อและรหัสจริงจากรถ..."
                    scope.launch {
                        val (_, msg) = withContext(Dispatchers.IO) {
                            AdbHotspotBridge.syncRealHotspotConfigIfPossible(context)
                        }
                        configNotice = msg
                        busy = false
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("ดึงชื่อ/รหัสจริงจากรถ", fontSize = 12.sp, color = CyanAccent)
            }

            Text(
                "ปิดอัตโนมัติเมื่อไม่มีการเชื่อมต่อ: ${autoOffInput.toInt()} นาที",
                color = Color(0xFFCBD5E1),
                fontSize = 12.sp
            )
            Slider(
                value = autoOffInput,
                onValueChange = { autoOffInput = it },
                valueRange = 1f..30f
            )

            Spacer(Modifier.weight(1f))
            Text(
                "BYD Smart Hotspot v3.1.3 • Created by P.ARTIT",
                color = Color(0xFF64748B),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
        }

        // RIGHT: ADB + Floating Widget + Background Service
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(20.dp))
                .background(CardDark)
                .border(1.dp, Color(0xFF1E2D45), RoundedCornerShape(20.dp))
                .padding(14.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("การเชื่อมต่อ ADB & บริการพื้นหลัง", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = portInput,
                    onValueChange = { portInput = it.filter { ch -> ch.isDigit() } },
                    label = { Text("พอร์ต ADB") },
                    modifier = Modifier.weight(0.35f),
                    singleLine = true
                )
                Button(
                    enabled = !busy && !state.isAdbConnecting,
                    onClick = {
                        val port = portInput.toIntOrNull()?.coerceIn(1, 65535) ?: 5555
                        HotspotStore.update { it.copy(adbPort = port, isAdbConnecting = true, adbLog = "กำลังเชื่อมต่อ 127.0.0.1:$port ...") }
                        HotspotStore.savePrefs(context)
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
                    modifier = Modifier.weight(0.65f).height(48.dp)
                ) {
                    Text(if (busy || state.isAdbConnecting) "กำลังเชื่อม..." else "เชื่อมต่อ ADB ใหม่", fontSize = 12.sp)
                }
            }

            // Unlock / Restore BYD TrafficMonitor button
            Button(
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.isTrafficMonitorDisabled) Color(0xFF334155) else EmeraldAccent,
                    contentColor = if (state.isTrafficMonitorDisabled) Color.White else BgDark
                ),
                onClick = {
                    val targetUnlock = !state.isTrafficMonitorDisabled
                    busy = true
                    exportNotice = if (targetUnlock) {
                        "กำลังปิด BYD TrafficMonitor + private_dns_mode=off..."
                    } else {
                        "กำลังเปิดคืน BYD TrafficMonitor..."
                    }
                    scope.launch {
                        val (_, msg) = withContext(Dispatchers.IO) {
                            AdbHotspotBridge.setTrafficMonitorUnlocked(context, targetUnlock)
                        }
                        HotspotStore.update { it.copy(adbLog = msg) }
                        exportNotice = msg.lineSequence().firstOrNull().orEmpty()
                        busy = false
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (state.isTrafficMonitorDisabled) {
                        "เปิดคืน BYD TrafficMonitor (ค่าเดิม)"
                    } else {
                        "ปลดล็อกเน็ตซิม (ปิด BYD TrafficMonitor)"
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text("ตรวจ Log", fontSize = 11.sp)
                }
                OutlinedButton(
                    enabled = state.adbLog.isNotBlank(),
                    onClick = {
                        exportNotice = exportAndShareLog(context, state.adbLog)
                    },
                    modifier = Modifier.weight(1.25f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text("ส่งออก Log (.txt)", fontSize = 11.sp, color = CyanAccent)
                }
                OutlinedButton(
                    onClick = { AdbHotspotBridge.openDeveloperSettings(context) },
                    modifier = Modifier.weight(0.95f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text("Developer", fontSize = 11.sp)
                }
            }

            if (exportNotice.isNotEmpty()) {
                Text(exportNotice, color = EmeraldAccent, fontSize = 10.sp)
            }

            // Compact Switches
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

            OutlinedButton(
                onClick = {
                    val pm = context.getSystemService(PowerManager::class.java)
                    if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                        runCatching { context.startActivity(intent) }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("ยกเว้นการประหยัดแบตเตอรี่", fontSize = 11.sp)
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(BgDark)
                    .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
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
private fun InfoPill(label: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(BgDark)
            .padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(label, color = Color(0xFF94A3B8), fontSize = 10.sp)
        Text(value, color = valueColor, fontWeight = FontWeight.Bold, fontSize = 13.sp)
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
            .background(if (selected) accent.copy(alpha = 0.2f) else BgDark)
            .border(1.5.dp, if (selected) accent else Color(0xFF1E293B), RoundedCornerShape(13.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(title, color = if (selected) accent else Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
}
