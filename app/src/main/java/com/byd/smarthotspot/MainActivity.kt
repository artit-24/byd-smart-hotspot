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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val BgDark = Color(0xFF0A101D)
private val CardDark = Color(0xFF121C2E)
private val CyanAccent = Color(0xFF06B6D4)
private val EmeraldAccent = Color(0xFF10B981)
private val AmberAccent = Color(0xFFF59E0B)

class MainActivity : ComponentActivity() {

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification permission */ }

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
        if (initialState.backgroundServiceEnabled) {
            HotspotService.start(this)
        }

        // Automatically trigger Local ADB connection on launch so "Allow ADB debugging" pops up immediately!
        autoConnectAdbOnLaunch()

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

    private fun autoConnectAdbOnLaunch() {
        if (AdbHotspotBridge.isConnected()) {
            HotspotStore.update { it.copy(isAdbConnected = true, isAdbConnecting = false) }
            if (HotspotStore.state.value.floatingWidgetEnabled && Settings.canDrawOverlays(this)) {
                FloatingWidgetService.start(this)
            }
            return
        }
        val port = HotspotStore.state.value.adbPort
        HotspotStore.update {
            it.copy(
                isAdbConnecting = true,
                adbLog = "กำลังขอสิทธิ์ Local ADB อัตโนมัติ (127.0.0.1:$port)..."
            )
        }
        lifecycleScope.launch {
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

@Composable
fun BydHotspotApp() {
    val state by HotspotStore.state.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("หน้าหลัก", "อุปกรณ์", "ADB", "ตั้งค่า")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        // Compact Top Bar + Tabs on one single row for DiLink 3.0 landscape!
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
                    Text("BYD Smart Hotspot", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
                    Text(
                        when {
                            state.isAdbConnecting -> "กำลังเชื่อมต่อ ADB..."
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
                            .padding(horizontal = 16.dp, vertical = 7.dp),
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
            0 -> DashboardTab(state)
            1 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { ClientsTab(state) }
            2 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { AdbSetupTab(state) }
            3 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { SettingsTab(state) }
        }
    }
}

@Composable
private fun DashboardTab(state: HotspotUiState) {
    val context = LocalContext.current
    val qrBitmap = remember(state.qrPayload) { QrCodeHelper.generateBitmap(state.qrPayload, 440) }
    val mm = state.remainingSeconds / 60
    val ss = state.remainingSeconds % 60
    var showPass by remember { mutableStateOf(true) }

    // Single-screen 2-column Split Layout (zero scrolling on DiLink 3.0 landscape!)
    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // LEFT COLUMN: Power Button + Mini KPIs + Band & Mode Toggles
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

            // KPIs Row
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoPill("คลื่นความถี่", state.band.label, CyanAccent, Modifier.weight(1f))
                InfoPill("เชื่อมต่อ", "${state.clients.size} เครื่อง", Color.White, Modifier.weight(1f))
                InfoPill("ตัดอัตโนมัติ", String.format("%02d:%02d", mm, ss), EmeraldAccent, Modifier.weight(1f))
            }

            // Band Selector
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

            // Share Mode Selector
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
        }

        // RIGHT COLUMN: Big Crisp QR Code + Real SSID & Password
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

            qrBitmap?.let { bmp ->
                Box(
                    modifier = Modifier
                        .size(196.dp)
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
                    if (state.shareMode == ShareMode.ONE_TIME) {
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
private fun AdbSetupTab(state: HotspotUiState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var portInput by remember(state.adbPort) { mutableStateOf(state.adbPort.toString()) }
    var isBusy by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(CardDark)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("ตั้งค่า Local ADB (สำหรับ DiLink 3.0)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        Text(
            "แอปจะขอสิทธิ์ ADB อัตโนมัติทันทีที่เปิดใช้งาน หากต้องการเชื่อมต่อใหม่หรือดูข้อมูลระบบให้กดปุ่มด้านล่าง",
            color = Color(0xFFCBD5E1),
            fontSize = 12.sp
        )

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = portInput,
                onValueChange = { portInput = it.filter { ch -> ch.isDigit() } },
                label = { Text("พอร์ต ADB (127.0.0.1)") },
                modifier = Modifier.weight(0.4f),
                singleLine = true
            )
            Button(
                enabled = !isBusy && !state.isAdbConnecting,
                onClick = {
                    val port = portInput.toIntOrNull()?.coerceIn(1, 65535) ?: 5555
                    HotspotStore.update { it.copy(adbPort = port, isAdbConnecting = true, adbLog = "กำลังเชื่อมต่อไปที่ 127.0.0.1:$port ...") }
                    HotspotStore.savePrefs(context)
                    isBusy = true
                    scope.launch {
                        val (ok, msg) = withContext(Dispatchers.IO) {
                            AdbHotspotBridge.connectLocalAdb(context, port) { step ->
                                HotspotStore.update { it.copy(adbLog = step) }
                            }
                        }
                        HotspotStore.update {
                            it.copy(
                                isAdbConnected = ok,
                                isAdbConnecting = false,
                                adbLog = msg,
                                lastStatusMessage = if (ok) "เชื่อมต่อ ADB สำเร็จ" else "เชื่อมต่อ ADB ไม่สำเร็จ"
                            )
                        }
                        isBusy = false
                    }
                },
                modifier = Modifier.weight(0.6f).height(52.dp)
            ) {
                Text(if (isBusy || state.isAdbConnecting) "กำลังเชื่อมต่อ..." else "เชื่อมต่อ Local ADB ใหม่")
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = !isBusy,
                onClick = {
                    isBusy = true
                    HotspotStore.update { it.copy(adbLog = "กำลังอ่านข้อมูล DiLink 3.0 ...") }
                    scope.launch {
                        val diag = withContext(Dispatchers.IO) {
                            AdbHotspotBridge.runDiagnostics(context)
                        }
                        HotspotStore.update {
                            it.copy(isAdbConnected = AdbHotspotBridge.isConnected(), adbLog = diag)
                        }
                        isBusy = false
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("ตรวจข้อมูล SoftAP", fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = { AdbHotspotBridge.openSystemHotspotSettings(context) },
                modifier = Modifier.weight(1f)
            ) {
                Text("ตั้งค่า Hotspot รถ", fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = { AdbHotspotBridge.openDeveloperSettings(context) },
                modifier = Modifier.weight(1f)
            ) {
                Text("Developer Options", fontSize = 12.sp)
            }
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
private fun SettingsTab(state: HotspotUiState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ssidInput by remember(state.ssid) { mutableStateOf(state.ssid) }
    var passInput by remember(state.persistentPassword) { mutableStateOf(state.persistentPassword) }
    var autoOffInput by remember(state.autoOffMinutes) { mutableFloatStateOf(state.autoOffMinutes.toFloat()) }
    var configNotice by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(CardDark)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("ตั้งชื่อ Wi-Fi รหัสผ่าน และวิดเจ็ต", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = ssidInput,
                onValueChange = { ssidInput = it },
                label = { Text("ชื่อ Wi-Fi Hotspot (SSID)") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            OutlinedTextField(
                value = passInput,
                onValueChange = { passInput = it },
                label = { Text("รหัสผ่าน (อย่างน้อย 8 ตัว)") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
        }

        if (configNotice.isNotEmpty()) {
            Text(configNotice, color = CyanAccent, fontSize = 11.sp, lineHeight = 16.sp)
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                enabled = !saving,
                onClick = {
                    val cleanSsid = ssidInput.trim()
                    val cleanPass = passInput.trim()
                    if (cleanSsid.isEmpty()) {
                        configNotice = "กรุณาระบุชื่อ Wi-Fi"
                        return@Button
                    }
                    if (cleanPass.length < 8) {
                        configNotice = "รหัสผ่านต้องมีอย่างน้อย 8 ตัวอักษรตามมาตรฐาน WPA2"
                        return@Button
                    }
                    HotspotStore.update {
                        it.copy(
                            ssid = cleanSsid,
                            persistentPassword = cleanPass,
                            autoOffMinutes = autoOffInput.toInt(),
                            remainingSeconds = autoOffInput.toInt() * 60
                        )
                    }
                    HotspotStore.savePrefs(context)
                    saving = true
                    configNotice = "กำลังส่งค่าไปยังระบบรถ..."
                    scope.launch {
                        val (_, msg) = withContext(Dispatchers.IO) {
                            AdbHotspotBridge.applyHotspotConfig(context, cleanSsid, cleanPass, state.band)
                        }
                        configNotice = msg
                        HotspotStore.update { it.copy(lastStatusMessage = "บันทึกการตั้งค่าแล้ว") }
                        saving = false
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Text(if (saving) "กำลังบันทึก..." else "บันทึกและใช้ชื่อ/รหัสนี้")
            }

            OutlinedButton(
                onClick = { AdbHotspotBridge.openSystemHotspotSettings(context) },
                modifier = Modifier.weight(1f)
            ) {
                Text("เปิดหน้าตั้งค่า Hotspot รถ")
            }
        }

        Text("เวลาปิดอัตโนมัติเมื่อไม่มีการเชื่อมต่อ: ${autoOffInput.toInt()} นาที", color = Color.White, fontSize = 12.sp)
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
                Text("ป๊อบอัพหน้าต่างลอย (ลากย้ายได้)", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text("จำตำแหน่งล่าสุดอัตโนมัติแม้ปิดแอปแล้ว", color = Color(0xFF94A3B8), fontSize = 11.sp)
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
                Text("ทำงานในพื้นหลัง (Foreground)", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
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
