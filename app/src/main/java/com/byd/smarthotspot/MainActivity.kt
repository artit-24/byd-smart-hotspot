package com.byd.smarthotspot

import android.Manifest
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.byd.smarthotspot.model.HotspotStore
import com.byd.smarthotspot.model.ShareMode
import com.byd.smarthotspot.model.WifiBand
import com.byd.smarthotspot.model.generateOneTimePassword
import com.byd.smarthotspot.service.FloatingWidgetService
import com.byd.smarthotspot.service.HotspotService
import com.byd.smarthotspot.util.AdbHotspotBridge
import com.byd.smarthotspot.util.QrCodeHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val BgDark = Color(0xFF0B111E)
private val CardDark = Color(0xFF131C2E)
private val CyanAccent = Color(0xFF06B6D4)
private val EmeraldAccent = Color(0xFF10B981)
private val AmberAccent = Color(0xFFF59E0B)

class MainActivity : ComponentActivity() {

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Optional notification permission */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HotspotStore.load(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val initialState = HotspotStore.state.value
        HotspotStore.update { it.copy(isAdbConnected = AdbHotspotBridge.isConnected()) }

        if (initialState.backgroundServiceEnabled) {
            HotspotService.start(this)
        }
        if (initialState.floatingWidgetEnabled && Settings.canDrawOverlays(this)) {
            FloatingWidgetService.start(this)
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
}

@Composable
fun BydHotspotApp() {
    val context = LocalContext.current
    val state by HotspotStore.state.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("หน้าหลัก", "อุปกรณ์", "ADB", "ตั้งค่า")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .padding(16.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Brush.linearGradient(listOf(CyanAccent, EmeraldAccent))),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Wifi, contentDescription = null, tint = BgDark)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("BYD Smart Hotspot", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Color.White)
                    Text(
                        if (state.isAdbConnected) "ADB Connected (เต็มระบบ)" else "โหมดปกติ (ไม่ปลดล็อค ADB)",
                        fontSize = 12.sp,
                        color = if (state.isAdbConnected) EmeraldAccent else AmberAccent
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Tab Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(CardDark)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            tabs.forEachIndexed { idx, title ->
                val active = selectedTab == idx
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (active) CyanAccent else Color.Transparent)
                        .clickable { selectedTab = idx }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        title,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (active) BgDark else Color(0xFFCBD5E1)
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            when (selectedTab) {
                0 -> DashboardTab(state, context)
                1 -> ClientsTab(state)
                2 -> AdbSetupTab(state, context)
                3 -> SettingsTab(state, context)
            }
        }
    }
}

@Composable
private fun DashboardTab(state: com.byd.smarthotspot.model.HotspotUiState, context: android.content.Context) {
    val qrBitmap = remember(state.qrPayload) { QrCodeHelper.generateBitmap(state.qrPayload, 460) }
    val mm = state.remainingSeconds / 60
    val ss = state.remainingSeconds % 60
    var showPass by remember { mutableStateOf(false) }

    // Power & Status Card
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(CardDark)
            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(22.dp))
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(116.dp)
                .clip(CircleShape)
                .background(
                    if (state.isHotspotOn) Brush.linearGradient(listOf(CyanAccent, EmeraldAccent))
                    else Brush.linearGradient(listOf(Color(0xFF1E293B), Color(0xFF334155)))
                )
                .clickable { HotspotService.toggleHotspot(context) },
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Default.PowerSettingsNew,
                    contentDescription = "Power",
                    tint = if (state.isHotspotOn) BgDark else Color.White,
                    modifier = Modifier.size(38.dp)
                )
                Text(
                    if (state.isHotspotOn) "ปิดใช้งาน" else "เปิดใช้งาน",
                    color = if (state.isHotspotOn) BgDark else Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Text(state.lastStatusMessage, color = Color(0xFF94A3B8), fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            InfoPill("คลื่นความถี่", state.band.label, CyanAccent, Modifier.weight(1f))
            InfoPill("เชื่อมต่อ", "${state.clients.size} เครื่อง", Color.White, Modifier.weight(1f))
            InfoPill("ตัดอัตโนมัติ", String.format("%02d:%02d", mm, ss), EmeraldAccent, Modifier.weight(1f))
        }
    }

    // Band Selector
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        WifiBand.entries.forEach { band ->
            val selected = state.band == band
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (selected) CyanAccent.copy(alpha = 0.2f) else CardDark)
                    .border(
                        1.5.dp,
                        if (selected) CyanAccent else Color(0xFF1E293B),
                        RoundedCornerShape(16.dp)
                    )
                    .clickable {
                        HotspotStore.update { it.copy(band = band) }
                        HotspotStore.savePrefs(context)
                    }
                    .padding(vertical = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(band.label, color = if (selected) CyanAccent else Color.White, fontWeight = FontWeight.Bold)
            }
        }
    }

    // Share Mode Selector
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ModeButton(
            title = "ใช้งานต่อเนื่อง",
            selected = state.shareMode == ShareMode.PERSISTENT,
            accent = EmeraldAccent,
            modifier = Modifier.weight(1f)
        ) {
            HotspotStore.update { it.copy(shareMode = ShareMode.PERSISTENT) }
            HotspotStore.savePrefs(context)
        }
        ModeButton(
            title = "ครั้งเดียว (สุ่มรหัส)",
            selected = state.shareMode == ShareMode.ONE_TIME,
            accent = AmberAccent,
            modifier = Modifier.weight(1f)
        ) {
            HotspotStore.update {
                it.copy(shareMode = ShareMode.ONE_TIME, oneTimePassword = generateOneTimePassword())
            }
            HotspotStore.savePrefs(context)
        }
    }

    // QR Code Card
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(CardDark)
            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(22.dp))
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("สแกน QR Code เพื่อเชื่อมต่อ Wi-Fi", color = Color.White, fontWeight = FontWeight.Bold)
        Text(
            "หมายเหตุ: ตั้งชื่อ Wi-Fi และรหัสผ่านในแท็บตั้งค่าให้ตรงกับ Hotspot ของรถเพื่อให้มือถือสแกนเชื่อมได้",
            color = Color(0xFF94A3B8),
            fontSize = 11.sp
        )
        Spacer(Modifier.height(12.dp))
        qrBitmap?.let { bmp ->
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White)
                    .padding(10.dp)
            ) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Wi-Fi QR Code",
                    modifier = Modifier.size(196.dp)
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Text("SSID: ${state.ssid}", color = Color.White, fontWeight = FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "รหัสผ่าน: ${if (showPass) state.activePassword else "••••••••"}",
                color = CyanAccent,
                fontFamily = FontFamily.Monospace
            )
            TextButton(onClick = { showPass = !showPass }) {
                Text(if (showPass) "ซ่อน" else "แสดง")
            }
            if (state.shareMode == ShareMode.ONE_TIME) {
                TextButton(onClick = {
                    HotspotStore.update { it.copy(oneTimePassword = generateOneTimePassword()) }
                }) {
                    Text("สุ่มใหม่", color = AmberAccent)
                }
            }
        }
    }
}

@Composable
private fun ClientsTab(state: com.byd.smarthotspot.model.HotspotUiState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(CardDark)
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
private fun AdbSetupTab(state: com.byd.smarthotspot.model.HotspotUiState, context: android.content.Context) {
    val scope = rememberCoroutineScope()
    var portInput by remember(state.adbPort) { mutableStateOf(state.adbPort.toString()) }
    var isBusy by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(CardDark)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("ตั้งค่า Local ADB (สำหรับ DiLink 3.0)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        Text(
            "1. เปิด Developer Options และเปิด ADB over TCP/IP (ปกติพอร์ต 5555)\n" +
                "2. กดปุ่ม 'เชื่อมต่อ Local ADB' ด้านล่างเพื่อให้หน้าต่าง Allow ADB debugging เด้งขึ้นบนจอ\n" +
                "3. ติ๊ก Always allow แล้วกด OK (หากไม่มี ADB ยังใช้โหมดปกติได้)",
            color = Color(0xFFCBD5E1),
            fontSize = 13.sp,
            lineHeight = 20.sp
        )

        OutlinedTextField(
            value = portInput,
            onValueChange = { portInput = it.filter { ch -> ch.isDigit() } },
            label = { Text("พอร์ต ADB ในเครื่อง (127.0.0.1)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        Button(
            enabled = !isBusy,
            onClick = {
                val port = portInput.toIntOrNull()?.coerceIn(1, 65535) ?: 5555
                HotspotStore.update { it.copy(adbPort = port, adbLog = "กำลังเชื่อมต่อไปที่ 127.0.0.1:$port ...\n(รอกด Allow บนหน้าจอรถ)") }
                HotspotStore.savePrefs(context)
                isBusy = true
                scope.launch {
                    val result = withTimeoutOrNull(12_000L) {
                        withContext(Dispatchers.IO) {
                            AdbHotspotBridge.connectLocalAdb(context, port)
                        }
                    }
                    if (result == null) {
                        withContext(Dispatchers.IO) { AdbHotspotBridge.disconnect() }
                        HotspotStore.update {
                            it.copy(
                                isAdbConnected = false,
                                adbLog = "หมดเวลารอเชื่อมต่อ (12 วินาที) — ปิดการเชื่อมต่อเดิมแล้ว\nกรุณากดเชื่อมต่อใหม่อีกครั้ง หรือเช็กป๊อบอัพ Allow",
                                lastStatusMessage = "เชื่อมต่อ ADB หมดเวลา"
                            )
                        }
                    } else {
                        val (ok, msg) = result
                        HotspotStore.update {
                            it.copy(
                                isAdbConnected = ok,
                                adbLog = msg,
                                lastStatusMessage = if (ok) "เชื่อมต่อ ADB สำเร็จ" else "เชื่อมต่อ ADB ไม่สำเร็จ"
                            )
                        }
                    }
                    isBusy = false
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isBusy) "กำลังเชื่อมต่อ..." else "เชื่อมต่อ Local ADB (เด้งป๊อบอัพ Allow)")
        }

        OutlinedButton(
            enabled = !isBusy,
            onClick = {
                isBusy = true
                HotspotStore.update { it.copy(adbLog = "กำลังอ่านข้อมูล DiLink 3.0 และ SoftAP ...") }
                scope.launch {
                    val diag = withContext(Dispatchers.IO) {
                        AdbHotspotBridge.runDiagnostics(context)
                    }
                    HotspotStore.update {
                        it.copy(
                            isAdbConnected = AdbHotspotBridge.isConnected(),
                            adbLog = diag
                        )
                    }
                    isBusy = false
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("ตรวจสอบข้อมูล DiLink 3.0 / SoftAP")
        }

        OutlinedButton(
            onClick = { AdbHotspotBridge.openDeveloperSettings(context) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("เปิดหน้า Developer Options")
        }

        OutlinedButton(
            onClick = { AdbHotspotBridge.openSystemHotspotSettings(context) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("เปิดหน้าตั้งค่า Hotspot ของระบบรถ (โหมดปกติ)")
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(BgDark)
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(12.dp))
                .padding(12.dp)
        ) {
            Text("สถานะ / ADB Log", color = CyanAccent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                state.adbLog,
                color = Color(0xFFE2E8F0),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 16.sp
            )
        }
    }
}

@Composable
private fun SettingsTab(state: com.byd.smarthotspot.model.HotspotUiState, context: android.content.Context) {
    var ssidInput by remember(state.ssid) { mutableStateOf(state.ssid) }
    var passInput by remember(state.persistentPassword) { mutableStateOf(state.persistentPassword) }
    var autoOffInput by remember(state.autoOffMinutes) { mutableFloatStateOf(state.autoOffMinutes.toFloat()) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(CardDark)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("ตั้งค่าเครือข่ายและวิดเจ็ต", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)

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
            label = { Text("รหัสผ่านหลัก (โหมดต่อเนื่อง)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        Text("เวลาปิดอัตโนมัติเมื่อไม่มีการเชื่อมต่อ: ${autoOffInput.toInt()} นาที", color = Color.White, fontSize = 13.sp)
        Slider(
            value = autoOffInput,
            onValueChange = { autoOffInput = it },
            valueRange = 1f..30f
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("ป๊อบอัพวิดเจ็ตลอย (Overlay)", color = Color.White, fontWeight = FontWeight.SemiBold)
                Text("ลากย้ายตำแหน่งได้บนหน้าจอหลักรถ", color = Color(0xFF94A3B8), fontSize = 11.sp)
            }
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
            Column(modifier = Modifier.weight(1f)) {
                Text("ทำงานในพื้นหลัง (Foreground)", color = Color.White, fontWeight = FontWeight.SemiBold)
                Text("คงการทำงานไว้แม้ปิดหรือเคลียร์แอปไปแล้ว", color = Color(0xFF94A3B8), fontSize = 11.sp)
            }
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
            Text("ยกเว้นการประหยัดแบตเตอรี่ (กันระบบปิดแอป)")
        }

        Button(
            onClick = {
                HotspotStore.update {
                    it.copy(
                        ssid = ssidInput.trim().ifEmpty { "BYD-ATTO3-WiFi" },
                        persistentPassword = passInput.trim().ifEmpty { "BYD@2026Go" },
                        autoOffMinutes = autoOffInput.toInt(),
                        remainingSeconds = autoOffInput.toInt() * 60,
                        lastStatusMessage = "บันทึกการตั้งค่าแล้ว"
                    )
                }
                HotspotStore.savePrefs(context)
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("บันทึกการตั้งค่า")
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
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) accent.copy(alpha = 0.2f) else CardDark)
            .border(1.5.dp, if (selected) accent else Color(0xFF1E293B), RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(title, color = if (selected) accent else Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
    }
}
