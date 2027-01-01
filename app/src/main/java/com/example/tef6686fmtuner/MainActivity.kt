package com.example.tef6686fmtuner

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay
import java.util.Calendar
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// ------------------------------------------------------------------ Видео: настройки

// Время затухания последнего кадра скан-ролика
private val SCAN_VIDEO_FADE = 5.seconds

// Время затухания последнего кадра финального ролика
private val CONNECT_VIDEO_FADE = 5.seconds

// Прозрачность роликов: 1.0 — непрозрачно, 0.6 — фон просвечивает на 40%
private const val SCAN_VIDEO_ALPHA = 0.6f
private const val CONNECT_VIDEO_ALPHA = 0.6f

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true
        setContent { TunerScreen() }
    }
}

// ------------------------------------------------------------------ Парсер ответов ESP32

private fun parseFreq(s: String): Int? {            // "100.10" или "10010" -> десятки кГц
    if (s.contains('.')) {
        val p = s.split('.')
        val m = p.getOrNull(0)?.toIntOrNull() ?: return null
        val k = p.getOrNull(1)?.padEnd(2, '0')?.take(2)?.toIntOrNull() ?: 0
        return m * 100 + k
    }
    return s.toIntOrNull()
}

private fun parseFreqList(s: String): List<Int> =
    s.split(',').mapNotNull { it.trim().toIntOrNull() }

// Громкость приёмника — в 0.1 дБ (-600..+240), приложение — шкала 0..100.
// 0 приложения = -60 дБ (тишина), 100 = +24 дБ.
private const val FW_VOL_MIN = -600
private const val FW_VOL_MAX = 240

private fun volFwToApp(v: Int): Int =
    ((v - FW_VOL_MIN) * 100 / (FW_VOL_MAX - FW_VOL_MIN)).coerceIn(0, 100)

private fun volAppToFw(v: Int): Int =
    FW_VOL_MIN + v * (FW_VOL_MAX - FW_VOL_MIN) / 100

// Режим 3 (volume) парсеру известен — приёмник может о нём сообщить по BLE,
// но кнопкой в приложении он не выбирается
private fun modeIndexOf(v: String): Int = when (v) {
    "list", "1" -> 1
    "scan", "scanned", "2" -> 2
    "vol", "volume", "3" -> 3
    else -> 0
}

private fun parseLine(line: String, ui: TunerUi) {
    val l = line.trim()
    if (l.isEmpty()) return

    // --- порционный протокол списков и пуш завершения скана ---
    when {
        l == "LIST=EMPTY" -> { ui.onListReset("LIST", 0); ui.onListDone("LIST"); return }
        l == "SCAN=EMPTY" -> { ui.onListReset("SCAN", 0); ui.onListDone("SCAN"); return }
        l == "LIST=E"     -> { ui.onListDone("LIST"); return }
        l == "SCAN=E"     -> { ui.onListDone("SCAN"); return }
        l == "SCAN DONE"  -> { ui.onScanDone(); return }
        l.startsWith("LIST=N:") -> { ui.onListReset("LIST", l.removePrefix("LIST=N:").toIntOrNull() ?: 0); return }
        l.startsWith("SCAN=N:") -> { ui.onListReset("SCAN", l.removePrefix("SCAN=N:").toIntOrNull() ?: 0); return }
        l.startsWith("LIST=D:") -> { ui.onListChunk("LIST", parseFreqList(l.removePrefix("LIST=D:"))); return }
        l.startsWith("SCAN=D:") -> { ui.onListChunk("SCAN", parseFreqList(l.removePrefix("SCAN=D:"))); return }
    }

    if (l.startsWith("RDS=")) {
        val body = l.removePrefix("RDS=")
        val name = body.substringAfter("NAME=", "").substringBefore("|TEXT=").trim()
        val text = body.substringAfter("TEXT=", "").trim()
        ui.onRds(if (text.isEmpty()) name else "$name  $text")
        return
    }

    if (l.startsWith("VOL ")) {                     // ответ на команду VOL, десятые дБ
        l.substringAfter(' ').trim().toIntOrNull()?.let { ui.onVol(volFwToApp(it)) }
        return
    }

    if (l.startsWith("OK ")) {                      // OK list 3/50 | OK FREQ 10010 | OK GOTO ...
        val rest = l.removePrefix("OK ")
        val first = rest.substringBefore(' ')
        when (first) {
            "free", "list", "scan", "scanned", "vol", "volume" -> ui.onMode(modeIndexOf(first))
            "FREQ", "GOTO" -> parseFreq(rest.substringAfter(' ', ""))?.let { ui.onFreq10(it) }
        }
        val cnt = rest.substringAfter(' ', "")
        if (cnt.contains('/')) {                    // "3/50" после имени режима
            val total = cnt.substringAfter('/').toIntOrNull()
            if (total != null) {
                if (first == "scan" || first == "scanned") ui.onScanCount(total)
                else if (first == "list") ui.onListCount(total)
            }
        }
        return
    }

    if (l.startsWith("ERR ") || l == "SCAN STARTED" || l.startsWith("BUSY")) {
        ui.onInfo(l)
        return
    }

    // --- строки-статусы из токенов: "MODE=free FREQ=10010", "VOL=-450 LIST=3 SCAN=2" ---
    for (tok in l.split(' ', '\n')) {
        when {
            tok.startsWith("MODE=") -> ui.onMode(modeIndexOf(tok.removePrefix("MODE=")))
            tok.startsWith("FREQ=") -> parseFreq(tok.removePrefix("FREQ="))?.let { ui.onFreq10(it) }
            tok.startsWith("VOL=")  -> tok.removePrefix("VOL=").toIntOrNull()?.let { ui.onVol(volFwToApp(it)) }
            tok.startsWith("LIST=") -> tok.removePrefix("LIST=").toIntOrNull()?.let { ui.onListCount(it) }
            tok.startsWith("SCAN=") -> tok.removePrefix("SCAN=").toIntOrNull()?.let { ui.onScanCount(it) }
        }
    }
}

// Прокидка состояний наружу, чтобы parseLine не зависел от Compose
private class TunerUi(
    val onFreq10: (Int) -> Unit,
    val onVol: (Int) -> Unit,
    val onRds: (String) -> Unit,
    val onMode: (Int) -> Unit,
    val onListCount: (Int) -> Unit,
    val onScanCount: (Int) -> Unit,
    val onListReset: (String, Int) -> Unit,
    val onListChunk: (String, List<Int>) -> Unit,
    val onListDone: (String) -> Unit,
    val onInfo: (String) -> Unit,
    val onScanDone: () -> Unit          // пуш "SCAN DONE": скан на приёмнике завершён
)

@SuppressLint("LocalContextGetResourceValueCall")
@Composable
fun TunerScreen() {
    val context = LocalContext.current
    val ble = remember { BleManager(context) }
    val haptic = LocalHapticFeedback.current

    var fm by remember { mutableIntStateOf(87) }
    var fk by remember { mutableIntStateOf(50) }
    var vol by remember { mutableIntStateOf(0) }        // шкала 0..100
    var rds by remember { mutableStateOf("") }
    var mode by remember { mutableIntStateOf(0) }
    var listCount by remember { mutableIntStateOf(0) }
    var scanCount by remember { mutableIntStateOf(0) }
    var link by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(context.getString(R.string.scan_hint)) }

    // пуш SCAN DONE получен: список SCAN на приёмнике финален
    var fwScanDone by remember { mutableStateOf(false) }

    // Состояния видеомеханизма (как в AmpXY)
    var showScanVideo by remember { mutableStateOf(true) }      // играет с запуска, пока нет связи
    var showConnectVideo by remember { mutableStateOf(false) }
    var scanGen by remember { mutableIntStateOf(0) }            // новое сканирование — перезапуск скан-ролика

    // содержимое списков, принятое с приёмника
    val listStations = remember { mutableStateListOf<Int>() }
    val scanStations = remember { mutableStateListOf<Int>() }

    // устройство и флаги для переподключения
    var device by remember { mutableStateOf<BluetoothDevice?>(null) }
    var wantConnected by remember { mutableStateOf(false) }
    var userClosed by remember { mutableStateOf(false) }

    val uiState = remember {
        TunerUi(
            onFreq10 = { f -> fm = f / 100; fk = f % 100 },
            onVol = { vol = it },
            onRds = { rds = it },
            onMode = { mode = it },
            onListCount = { listCount = it },
            onScanCount = { scanCount = it },
            onListReset = { tag, _ ->
                (if (tag == "LIST") listStations else scanStations).clear()
            },
            onListChunk = { tag, chunk ->
                (if (tag == "LIST") listStations else scanStations).addAll(chunk)
            },
            onListDone = { /* список собран — UI уже обновлён порциями */ },
            onInfo = { info = it },
            onScanDone = {
                fwScanDone = true
                info = context.getString(R.string.scan_done)
            }
        )
    }

    val permsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            ble.startScan()
            scanning = true
            showScanVideo = true
            scanGen++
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
            if (up) {
                // Подключение готово: скан-ролик больше не нужен, играем финальный
                showScanVideo = false
                showConnectVideo = true
                val c = Calendar.getInstance()
                ble.send(String.format(
                    Locale.US,
                    "TIME=%04d-%02d-%02d %02d:%02d:%02d",
                    c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
                    c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND)))
                ble.send("GET")
                ble.send("LISTS?")
            } else {
                // При обрыве финальный ролик не нужен
                showConnectVideo = false
            }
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

    // Запрос списков: при входе в list — один раз, в scanned — опрос каждые 3 с
    // до пуша "SCAN DONE" (список догоняется, пока скан на приёмнике идёт)
    LaunchedEffect(link, mode) {
        if (!link) return@LaunchedEffect
        when (mode) {
            1 -> ble.send("LIST?")
            2 -> {
                fwScanDone = false               // новый вход в scanned — сброс флага
                while (!fwScanDone) {
                    ble.send("SCAN?")
                    delay(3.seconds)
                }
            }
        }
    }

    fun tapStation(freq: Int) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        if (!link) { info = context.getString(R.string.err_mode); return }
        ble.send("GOTO $freq")
        fm = freq / 100
        fk = freq % 100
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

    // Сводное состояние главной кнопки:
    //   link      — подключено (зелёная, статичная)
    //   scanning  — идёт поиск устройства (мерцает)
    //   connecting — устройство найдено, идёт подключение/переподключение (мерцает)
    val connecting = device != null && !link
    val busy = !link && (scanning || connecting)

    val connColorAnim by animateColorAsState(
        if (link) green else blue,
        label = "connColor"
    )

    val volAnim by animateFloatAsState(targetValue = vol / 100f, label = "volume")

    // Пульсация главной кнопки во время работы: скан или подключение
    val scanTransition = rememberInfiniteTransition(label = "scan")
    val scanPulse by scanTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "pulse"
    )
    val connAlpha = if (busy) scanPulse else 1f

    // Подпись кнопки режимов: листаем free / list / scanned, режим 3 (volume)
    // кнопкой не выбирается, но приёмник может в нём находиться — подпись честная
    val modeLabel = when (mode) {
        1 -> R.string.btn_mode_list
        2 -> R.string.btn_mode_scan
        3 -> R.string.btn_mode_vol
        else -> R.string.btn_mode_free
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        SinWavesBackground()

        // Скан-ролик внизу: от запуска и до подключения; новое сканирование
        // перезапускает его заново; после затухания последнего кадра поле уходит
        if (!link && showScanVideo) {
            key(scanGen) {
                ScanVideoBottom(
                    modifier = Modifier.align(Alignment.BottomCenter),
                    onFinished = { showScanVideo = false }
                )
            }
        }

        // Финальный ролик: по подключению; последний кадр тает 5 секунд,
        // затем поле гаснет. При обрыве связи убирается сразу
        if (showConnectVideo) {
            ConnectVideoBottom(
                modifier = Modifier.align(Alignment.BottomCenter),
                onFinished = { showConnectVideo = false }
            )
        }

        Column(
            Modifier
                .fillMaxSize()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Единая кнопка связи: поиск -> подключение -> подключено
            Button(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    when {
                        // Подключено — отключаемся вручную, автопереподключение отменяем
                        link -> {
                            userClosed = true
                            wantConnected = false
                            ble.disconnect()
                        }
                        // Идёт скан — тап отменяет его
                        scanning -> {
                            ble.stopScan()
                            scanning = false
                            showScanVideo = false
                            info = context.getString(R.string.scan_hint)
                        }
                        // Устройство уже найдено — переподключаемся к нему
                        connecting -> {
                            userClosed = false
                            wantConnected = true
                            device?.let { ble.connect(it) }
                        }
                        // Ничего не знаем — запускаем поиск (с запросом разрешений)
                        else -> requirePermsOr {
                            ble.startScan()
                            scanning = true
                            showScanVideo = true
                            scanGen++
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = connColorAnim),
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(connAlpha)
            ) {
                Text(
                    stringResource(
                        when {
                            link       -> R.string.disconnect_btn
                            scanning   -> R.string.btn_scanning
                            connecting -> R.string.btn_connecting
                            else       -> R.string.connect_btn
                        }
                    )
                )
            }

            Text(
                text = rds.ifBlank { stringResource(R.string.dash) },
                fontSize = 14.sp,
                color = Color(0xFF616161),
                maxLines = 1
            )

            // Частота с автоподгоном размера под ширину экрана
            FreqDisplay(stringResource(R.string.freq_fmt, fm, fk))

            // ---- Всё ниже частоты скрыто до подключения ----
            AnimatedVisibility(
                visible = link,
                enter = fadeIn(tween(400)) + expandVertically(tween(400)),
                exit = fadeOut(tween(400)) + shrinkVertically(tween(400))
            ) {
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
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

                    // Громкость: команда с относительным шагом ±20 (2 дБ), как у валкодера.
                    // Прошивка трактует аргумент с "+"/"-" как относительный — так и шлём.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                if (!link) info = context.getString(R.string.err_mode)
                                else {
                                    ble.send("VOL -20")
                                    vol = volFwToApp((volAppToFw(vol) - 20).coerceIn(FW_VOL_MIN, FW_VOL_MAX))
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(96.dp)
                        ) { Text(stringResource(R.string.btn_vol_dn)) }
                        Button(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                if (!link) info = context.getString(R.string.err_mode)
                                else {
                                    ble.send("VOL +20")
                                    vol = volFwToApp((volAppToFw(vol) + 20).coerceIn(FW_VOL_MIN, FW_VOL_MAX))
                                }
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

                    // Листание режимов: free -> list -> scanned -> free, режим volume (3)
                    // не выбирается кнопкой — им управляет валкодер на приёмнике
                    Button(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (!link) info = context.getString(R.string.err_mode)
                            else {
                                var next = (mode + 1) % 4
                                if (next == 3) next = 0
                                mode = next
                                ble.send("MODE $next")
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = modeColorAnim),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text(stringResource(modeLabel)) }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // SAVE работает из любого режима — прошивка v1.3 это умеет
                        Button(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                if (!link || mode == 3) info = context.getString(R.string.err_mode)
                                else { ble.send("SAVE"); ble.send("LIST?") }
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.btn_add)) }
                        Button(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                if (!link || mode == 0 || mode == 3) info = context.getString(R.string.err_mode)
                                else if ((if (mode == 2) scanCount else listCount) <= 0)
                                    info = context.getString(R.string.list_empty)
                                else {
                                    ble.send("DEL")
                                    ble.send(if (mode == 2) "SCAN?" else "LIST?")
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.btn_del)) }
                    }

                    Text(
                        text = stringResource(R.string.list_count, if (mode == 2) scanCount else listCount),
                        fontSize = 13.sp,
                        color = Color(0xFF616161)
                    )

                    // ---- Список станций: тап настраивает приёмник ----
                    if (mode == 1 || mode == 2) {
                        val stations = if (mode == 1) listStations else scanStations
                        if (stations.isEmpty()) {
                            Text(
                                text = when {
                                    mode == 2 && fwScanDone -> "Скан завершён: станций не найдено"
                                    mode == 2               -> "Сканирование... список появится по завершении"
                                    else                    -> "Список пуст"
                                },
                                fontSize = 13.sp,
                                color = Color(0xFF9E9E9E)
                            )
                        } else {
                            LazyColumn(
                                Modifier
                                    .fillMaxWidth()
                                    .weight(1f, fill = false)
                            ) {
                                itemsIndexed(stations) { i, f ->
                                    val active = f == fm * 100 + fk
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clickable { tapStation(f) }
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "${i + 1}",
                                            fontSize = 14.sp,
                                            color = gray
                                        )
                                        Text(
                                            text = String.format(Locale.US, "%.2f МГц", f / 100.0),
                                            fontSize = 20.sp,
                                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                            color = if (active) pink else Color(0xFF212121)
                                        )
                                        Text(
                                            text = if (active) "▶" else "",
                                            fontSize = 16.sp,
                                            color = pink
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Инфо-строка остаётся видимой и до подключения: она же показывает
            // «Нет разрешений», «Переподключение» и подсказку скана
            Text(
                text = info,
                fontSize = 12.sp,
                color = Color(0xFF616161),
                maxLines = 2
            )
        }
    }
}

// ------------------------------------------------------------------ Видео: общая база

// Ролик внизу экрана с сохранением пропорций.
// Плеер — MediaPlayer поверх TextureView: альфа и затухание
// применяются гарантированно, в отличие от VideoView/SurfaceView.
// Высота полосы считается из реального соотношения сторон кадра.
@Composable
private fun BottomVideo(
    resourceId: Int,
    modifier: Modifier,
    holdOnLastFrame: Duration,
    fadeOut: Duration,
    onLoopEnd: () -> Unit,
    restartAfterPause: Boolean,
    videoAlpha: Float = 1f
) {
    val context = LocalContext.current
    val windowInfo = LocalWindowInfo.current
    val density = LocalDensity.current
    // Пока метаданные не загружены — считаем ролик 16:9,
    // после onPrepared подставляем реальное соотношение сторон
    var aspect by remember { mutableFloatStateOf(16f / 9f) }
    val widthDp = with(density) { windowInfo.containerSize.width.toDp() }
    val videoHeight = widthDp / aspect

    // Свежая ссылка на колбэк, чтобы завершение не поймало устаревшую лямбду
    val onLoopEndCurrent by rememberUpdatedState(onLoopEnd)

    // Ролик доиграл: дальше фазой управляет LaunchedEffect
    var ended by remember { mutableStateOf(false) }

    // Первый кадр реально отрисован: до этого поле прозрачно,
    // чтобы не было видно чёрную полосу недекодированного буфера
    var frameReady by remember { mutableStateOf(false) }

    // Затухание: 1 — полноцветно, 0 — полностью прозрачно
    val fade = remember { Animatable(1f) }

    // Плеер живёт в состоянии, доступен и колбэкам, и LaunchedEffect
    val player = remember { MediaPlayer() }

    DisposableEffect(Unit) {
        onDispose {
            player.setSurface(null)
            player.release()
        }
    }

    // Финализация после конца ролика — управляется состоянием, а не потоком плеера
    LaunchedEffect(ended) {
        if (!ended) return@LaunchedEffect
        if (restartAfterPause) {
            // Скан-ролик: пауза на последнем кадре, потом рестарт с начала
            delay(holdOnLastFrame)
            player.seekTo(0)
            player.start()
            ended = false
        } else if (fadeOut > Duration.ZERO) {
            // Ролик: последний кадр тает fadeOut,
            // затем поле плеера уходит с экрана
            fade.animateTo(0f, tween(fadeOut.inWholeMilliseconds.toInt()))
            onLoopEndCurrent()
        } else {
            delay(holdOnLastFrame)
            onLoopEndCurrent()
        }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        st: SurfaceTexture, width: Int, height: Int
                    ) {
                        try {
                            player.setSurface(Surface(st))
                            // Современная замена устаревшему setAudioStreamType
                            player.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build()
                            )
                            player.setDataSource(
                                context,
                                "android.resource://${context.packageName}/$resourceId".toUri()
                            )
                            player.isLooping = false
                            player.setVolume(0f, 0f)   // без звука; убери, если нужен звук
                            player.setOnPreparedListener { mp ->
                                // Буфер поверхности — точно под размер кадра:
                                // без этого первые кадры рисуются с неверной геометрией
                                if (mp.videoWidth > 0 && mp.videoHeight > 0) {
                                    st.setDefaultBufferSize(mp.videoWidth, mp.videoHeight)
                                    aspect = mp.videoWidth.toFloat() / mp.videoHeight
                                }
                                mp.start()
                            }
                            player.setOnCompletionListener { ended = true }
                            player.prepareAsync()
                        } catch (_: Exception) {
                            // Источник недоступен — молча ничего не играем
                        }
                    }

                    override fun onSurfaceTextureSizeChanged(
                        st: SurfaceTexture, width: Int, height: Int
                    ) {}

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        // pause, а не stop: после stop() плеер нельзя
                        // перезапустить без prepareAsync()
                        player.pause()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                        // Первый настоящий кадр пришёл — можно показывать поле
                        if (!frameReady) frameReady = true
                    }
                }
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .height(videoHeight)
            .alpha(if (frameReady) videoAlpha * fade.value else 0f)
    )
}

// Скан-ролик t3.mp4: играет один раз без звука, после конца
// последний кадр плавно тает 5 секунд, затем onFinished гасит поле.
@Composable
fun ScanVideoBottom(modifier: Modifier, onFinished: () -> Unit) {
    BottomVideo(
        resourceId = R.raw.t3,
        modifier = modifier,
        holdOnLastFrame = Duration.ZERO,
        fadeOut = SCAN_VIDEO_FADE,
        onLoopEnd = onFinished,
        restartAfterPause = false,
        videoAlpha = SCAN_VIDEO_ALPHA
    )
}

// Финальный ролик tf.mp4: играет один раз, последний кадр плавно тает
// за 5 секунд, затем вызывается onFinished — поле плеера уходит с экрана.
// Запускается по подключению.
@Composable
fun ConnectVideoBottom(modifier: Modifier, onFinished: () -> Unit) {
    BottomVideo(
        resourceId = R.raw.tf,
        modifier = modifier,
        holdOnLastFrame = Duration.ZERO,
        fadeOut = CONNECT_VIDEO_FADE,
        onLoopEnd = onFinished,
        restartAfterPause = false,
        videoAlpha = CONNECT_VIDEO_ALPHA
    )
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
    val colors = listOf(Color(0x8C4FC3F9), Color(0x732196F3), Color(0x6679DAF7))
    val amps = listOf(200f, 176f, 200f)
    val lens = listOf(1500f, 1080f, 2000f)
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
