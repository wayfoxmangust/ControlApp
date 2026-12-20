package com.example.tef6686fmtuner

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin
import kotlin.time.Duration.Companion.seconds

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true
        setContent { TunerScreen() }
    }
}

// ------------------------------------------------------------------ Парсер ответов ESP32

private fun parseLine(line: String, ui: TunerUi) {
    when {
        line.startsWith("FREQ=") -> {
            val p = line.removePrefix("FREQ=").trim().split('.')
            val m = p.getOrNull(0)?.toIntOrNull() ?: return
            val k = p.getOrNull(1)?.padEnd(2, '0')?.take(2)?.toIntOrNull() ?: 0
            ui.onFreq(m, k)
        }
        line.startsWith("VOL=") -> line.removePrefix("VOL=").toIntOrNull()?.let { ui.onVol(it) }
        line.startsWith("RDS=") -> ui.onRds(line.removePrefix("RDS="))
        line.startsWith("MODE=") -> line.removePrefix("MODE=").toIntOrNull()?.let { ui.onMode(it) }
        line.startsWith("LIST=") -> line.removePrefix("LIST=").toIntOrNull()?.let { ui.onList(it) }
    }
}

// Прокидка состояний наружу, чтобы parseLine не зависел от Compose
private class TunerUi(
    val onFreq: (Int, Int) -> Unit,
    val onVol: (Int) -> Unit,
    val onRds: (String) -> Unit,
    val onMode: (Int) -> Unit,
    val onList: (Int) -> Unit
)

@SuppressLint("LocalContextGetResourceValueCall")
@Composable
fun TunerScreen() {
    val context = LocalContext.current
    val ble = remember { BleManager(context) }
    val haptic = LocalHapticFeedback.current

    var fm by remember { mutableIntStateOf(87) }
    var fk by remember { mutableIntStateOf(50) }
    var vol by remember { mutableIntStateOf(0) }
    var rds by remember { mutableStateOf("") }
    var mode by remember { mutableIntStateOf(0) }
    var listCount by remember { mutableIntStateOf(0) }
    var link by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(context.getString(R.string.scan_hint)) }

    // устройство и флаги для переподключения
    var device by remember { mutableStateOf<BluetoothDevice?>(null) }
    var wantConnected by remember { mutableStateOf(false) }
    var userClosed by remember { mutableStateOf(false) }

    val uiState = remember {
        TunerUi(
            onFreq = { m, k -> fm = m; fk = k },
            onVol = { vol = it },
            onRds = { rds = it },
            onMode = { mode = it },
            onList = { listCount = it }
        )
    }

    val permsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            ble.startScan()
            scanning = true
        } else info = context.getString(R.string.perms_denied)
    }

    fun requirePermsOr(action: () -> Unit) {
        val perms = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        if (perms.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED })
            action()
        else permsLauncher.launch(perms.toTypedArray())
    }

    DisposableEffect(Unit) {
        ble.onLog = { info = it }
        ble.onMessage = { line -> parseLine(line, uiState) }
        ble.onConnected = { up ->
            link = up
            if (up) ble.send("GET")
        }
        ble.onDeviceFound = { d ->
            val name = try { d.name } catch (_: SecurityException) { null }
            if (name != null && name.uppercase().contains("TEF")) {
                ble.stopScan()
                scanning = false
                device = d
                wantConnected = true
                userClosed = false
                ble.connect(d)
            }
        }
        onDispose { ble.disconnect() }
    }

    // Автопереподключение через 3 секунды после разрыва (если не отключались вручную)
    LaunchedEffect(link, wantConnected, userClosed) {
        if (!link && wantConnected && !userClosed) {
            info = context.getString(R.string.reconnecting)
            delay(3.seconds)
            if (!link && wantConnected && !userClosed) {
                device?.let { ble.connect(it) }
            }
        }
    }

    // Автоостанов сканирования через 10 секунд, если ничего не найдено
    LaunchedEffect(scanning) {
        if (scanning) {
            delay(10.seconds)
            ble.stopScan()
            scanning = false
            info = context.getString(R.string.scan_hint)
        }
    }

    val pink = Color(0xFFE91E63)
    val green = Color(0xFF4CAF50)
    val gray = Color(0xFF9E9E9E)
    val blue = Color(0xFF2196F3)

    val modeColorAnim by animateColorAsState(
        when {
            !link -> gray
            mode == 2 -> pink
            else -> green
        },
        label = "modeColor"
    )
    val connColorAnim by animateColorAsState(if (link) gray else blue, label = "connColor")
    val volAnim by animateFloatAsState(targetValue = vol / 100f, label = "volume")

    // Пульсация кнопки «Сканировать» во время поиска
    val scanTransition = rememberInfiniteTransition(label = "scan")
    val scanPulse by scanTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "pulse"
    )
    val scanAlpha = if (scanning) scanPulse else 1f

    val modeLabel = when (mode) {
        1 -> R.string.btn_mode_list
        2 -> R.string.btn_mode_scan
        else -> R.string.btn_mode_free
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        SinWavesBackground()

        Column(
            Modifier
                .fillMaxSize()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Связь и сканирование — наверху
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (link) {
                            userClosed = true
                            wantConnected = false
                            ble.disconnect()
                        } else {
                            val d = device
                            if (d != null) {
                                userClosed = false
                                wantConnected = true
                                ble.connect(d)
                            } else requirePermsOr {
                                ble.startScan()
                                scanning = true
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = connColorAnim),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(stringResource(if (link) R.string.disconnect_btn else R.string.connect_btn))
                }
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        requirePermsOr {
                            ble.startScan()
                            scanning = true
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .alpha(scanAlpha)
                ) { Text(stringResource(R.string.btn_scan)) }
            }

            Text(
                text = rds.ifBlank { stringResource(R.string.dash) },
                fontSize = 14.sp,
                color = Color(0xFF616161),
                maxLines = 1
            )

            // Частота с автоподгоном размера под ширину экрана
            FreqDisplay(stringResource(R.string.freq_fmt, fm, fk))

            // Управление частотой — крупные кнопки
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (link) ble.send("DOWN") else info = context.getString(R.string.err_mode)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(96.dp)
                ) { Text(stringResource(R.string.btn_down)) }
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (link) ble.send("UP") else info = context.getString(R.string.err_mode)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(96.dp)
                ) { Text(stringResource(R.string.btn_up)) }
            }

            // Громкость — тоже крупные
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (!link) info = context.getString(R.string.err_mode)
                        else { vol = (vol - 5).coerceAtLeast(0); ble.send("VOL $vol") }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(96.dp)
                ) { Text(stringResource(R.string.btn_vol_dn)) }
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (!link) info = context.getString(R.string.err_mode)
                        else { vol = (vol + 5).coerceAtMost(100); ble.send("VOL $vol") }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(96.dp)
                ) { Text(stringResource(R.string.btn_vol_up)) }
            }

            LinearProgressIndicator(
                progress = { volAnim },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
            )

            Button(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (!link) info = context.getString(R.string.err_mode)
                    else { mode = (mode + 1) % 3; ble.send("MODE $mode") }
                },
                colors = ButtonDefaults.buttonColors(containerColor = modeColorAnim),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) { Text(stringResource(modeLabel)) }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (!link || mode == 0) info = context.getString(R.string.err_mode)
                        else ble.send("ADD")
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.btn_add)) }
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (!link || mode == 0) info = context.getString(R.string.err_mode)
                        else if (listCount <= 0) info = context.getString(R.string.list_empty)
                        else ble.send("DEL")
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(stringResource(R.string.btn_del)) }
            }

            Text(
                text = stringResource(R.string.list_count, listCount),
                fontSize = 13.sp,
                color = Color(0xFF616161)
            )

            Text(
                text = info,
                fontSize = 12.sp,
                color = Color(0xFF616161),
                maxLines = 2
            )
        }
    }
}

// ------------------------------------------------------------------ Частота с автоподгоном

@Composable
fun FreqDisplay(freqText: String) {
    var fontSize by remember { mutableFloatStateOf(96f) }
    Text(
        text = freqText,
        fontSize = fontSize.sp,
        fontWeight = FontWeight.Bold,
        color = Color(0xFF212121),
        maxLines = 1,
        onTextLayout = { result ->
            // Если текст не влезает — уменьшаем шагами по 4sp, пока не поместится
            if (result.hasVisualOverflow && fontSize > 48f) fontSize -= 4f
        }
    )
}

// ------------------------------------------------------------------ Волны

@Composable
fun SinWavesBackground() {
    val t = rememberInfiniteTransition(label = "waves")
    val phases = List(3) { i ->
        t.animateFloat(
            0f, (2f * PI).toFloat(),
            infiniteRepeatable(tween(9000 + i * 3500, easing = LinearEasing)),
            label = "p$i"
        )
    }
    val colors = listOf(Color(0x4D4FC3F9), Color(0x3D2196F3), Color(0x3379DAF7))
    val amps = listOf(112f, 176f, 72f)
    val lens = listOf(220f, 360f, 140f)
    val yBase = listOf(0.30f, 0.55f, 0.75f)

    Canvas(Modifier.fillMaxSize()) {
        repeat(3) { i ->
            val p = phases[i].value
            val path = Path()
            var x = 0f
            while (x <= size.width) {
                val y = size.height * yBase[i] + amps[i] * sin(x / lens[i] * (2f * PI).toFloat() + p)
                if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                x += 6f
            }
            drawPath(path, colors[i], style = Stroke(width = 3f))
        }
    }
}
