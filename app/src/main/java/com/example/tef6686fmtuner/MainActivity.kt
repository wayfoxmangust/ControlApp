package com.example.tef6686fmtuner

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Calendar
import java.util.Locale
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

// ------------------------------------------------------------------ Хранилище выученных названий

private const val PREFS_NAME = "station_names"

// окно тишины RDS, после которого имя считается устоявшимся
// и фиксируется в списке выученных названий
private val RDS_COLLECT_TIMEOUT = 10.seconds

private fun stationPrefs(context: Context) =
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

private fun loadStationNames(context: Context): Map<Int, String> {
    val map = mutableMapOf<Int, String>()
    stationPrefs(context).all.forEach { (k, v) ->
        k.toIntOrNull()?.let { map[it] = v.toString() }
    }
    return map
}

// ------------------------------------------------------------------ Парсер ответов ESP32

private fun parseFreq(s: String): Int? {            // "100.10", "100,10" или "10010" -> десятки кГц
    val t = s.trim().replace(',', '.').substringBefore(' ')
    if (t.contains('.')) {
        val p = t.split('.')
        val m = p.getOrNull(0)?.toIntOrNull() ?: return null
        val k = p.getOrNull(1)?.padEnd(2, '0')?.take(2)?.toIntOrNull() ?: 0
        return m * 100 + k
    }
    return t.toIntOrNull()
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
private fun modeIndexOf(v: String): Int = when (v.lowercase()) {
    "list", "1" -> 1
    "scan", "scanned", "2" -> 2
    "vol", "volume", "3" -> 3
    else -> 0
}

// Разбор строк-статусов с токенами — общий для обычных пушей и ответов OK,
// чтобы частота/режим внутри "OK UP FREQ=..." не терялись
private fun parseTokens(s: String, ui: TunerUi) {
    for (tok in s.split(' ', '\n')) {
        when {
            tok.startsWith("MODE=") -> ui.onMode(modeIndexOf(tok.removePrefix("MODE=")))
            tok.startsWith("FREQ=") -> parseFreq(tok.removePrefix("FREQ="))?.let { ui.onFreq10(it) }
            tok.startsWith("VOL=")  -> tok.removePrefix("VOL=").toIntOrNull()?.let { ui.onVol(volFwToApp(it)) }
            tok.startsWith("LIST=") -> tok.removePrefix("LIST=").toIntOrNull()?.let { ui.onListCount(it) }
            tok.startsWith("SCAN=") -> tok.removePrefix("SCAN=").toIntOrNull()?.let { ui.onScanCount(it) }
        }
    }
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
        l == "SCAN IDLE" -> { ui.onScanDone(); return }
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
        ui.onRds(name, text)
        return
    }

    if (l.startsWith("VOL ")) {                     // ответ на команду VOL, десятые дБ
        l.substringAfter(' ').trim().toIntOrNull()?.let { ui.onVol(volFwToApp(it)) }
        return
    }

    if (l.startsWith("OK ")) {                      // OK list 3/50 FREQ=10010 | OK FREQ 10010 | OK GOTO 10010
        val rest = l.removePrefix("OK ")
        val first = rest.substringBefore(' ').lowercase()
        when (first) {
            "free", "list", "scan", "scanned", "vol", "volume" -> ui.onMode(modeIndexOf(first))
            "FREQ", "GOTO", "UP", "DOWN" ->
                parseFreq(rest.substringAfter(' ', ""))?.let { ui.onFreq10(it) }
        }
        // счётчик списка: токен вида "3/50" — после v109 ответ содержит ещё и FREQ=,
        // поэтому ищем токен со слэшем по всему остатку, а не "всё после первого слова"
        val cnt = rest.split(' ').firstOrNull { it.contains('/') } ?: ""
        if (cnt.isNotEmpty()) {
            val total = cnt.substringAfter('/').toIntOrNull()
            if (total != null) {
                if (first == "scan" || first == "scanned") ui.onScanCount(total)
                else if (first == "list") ui.onListCount(total)
            }
        }
        parseTokens(rest, ui)                       // статус внутри OK-ответа не теряем
        return
    }

    if (l.startsWith("ERR ") || l == "SCAN STARTED" || l.startsWith("BUSY")) {
        ui.onInfo(l)
        return
    }

    // --- строки-статусы из токенов: "MODE=free FREQ=10010", "VOL=-450 LIST=3 SCAN=2" ---
    parseTokens(l, ui)
}

// Прокидка состояний наружу, чтобы parseLine не зависел от Compose
private class TunerUi(
    val onFreq10: (Int) -> Unit,
    val onVol: (Int) -> Unit,
    val onRds: (String, String) -> Unit,        // имя станции и текст отдельно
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

    // пуш SCAN STARTED: скан запущен на приёмнике — перезапуск опроса
    var scanPollEpoch by remember { mutableIntStateOf(0) }

    // содержимое списков, принятое с приёмника
    val listStations = remember { mutableStateListOf<Int>() }
    val scanStations = remember { mutableStateListOf<Int>() }

    // имена станций, выученные из RDS-пушей: ключ — частота в десятках кГц.
    // Наполняется в процессе прослушивания и восстанавливается из
    // SharedPreferences при старте приложения; в списках показывается
    // у тех станций, названия которых уже устоялись.
    val stationNames = remember {
        mutableStateMapOf<Int, String>().apply { putAll(loadStationNames(context)) }
    }

    // накопительный буфер RDS для выучивания: последние NAME/TEXT по текущей частоте
    var rdsBufFreq by remember { mutableIntStateOf(0) }
    var rdsBufName by remember { mutableStateOf("") }
    var rdsBufText by remember { mutableStateOf("") }

    // метка поступления RDS: каждое поступление перезапускает таймер стабилизации
    var rdsCollectEpoch by remember { mutableIntStateOf(0) }

    // последняя частота, о которой говорил приёмник — чтобы FREQ-пуш по той же
    // частоте (троттлинг валкодера) не трогал строку RDS
    var lastFreq10 by remember { mutableIntStateOf(fm * 100 + fk) }

    // устройство и флаги для переподключения
    var device by remember { mutableStateOf<BluetoothDevice?>(null) }
    var wantConnected by remember { mutableStateOf(false) }
    var userClosed by remember { mutableStateOf(false) }

    // фиксация выученного имени: карта + SharedPreferences.
    // Выученное непустое имя не перезаписывается — первый устоявшийся
    // вариант закрепляется.
    fun saveLearnedName(freq: Int, name: String) {
        if (freq <= 0 || name.isBlank()) return
        if (!stationNames[freq].isNullOrBlank()) return
        stationNames[freq] = name
        stationPrefs(context).edit { putString(freq.toString(), name) }
    }

    // сброс выученных названий: память, диск и накопительный буфер
    fun clearStationNames() {
        stationNames.clear()
        stationPrefs(context).edit { clear() }
        rdsBufFreq = 0
        rdsBufName = ""
        rdsBufText = ""
    }

    val uiState = remember {
        TunerUi(
            onFreq10 = { f ->
                fm = f / 100
                fk = f % 100
                // при реальной смене частоты строка RDS чистится сразу
                if (f != lastFreq10) {
                    lastFreq10 = f
                    rds = ""
                }
            },
            onVol = { vol = it },
            onRds = { name, text ->
                val f = fm * 100 + fk
                // строка RDS обновляется сразу по поступлении — как было до правок
                rds = if (text.isBlank()) name
                else if (name.isBlank()) text
                else "$name  $text"
                // выучивание: пуш копится в буфер, таймер стабилизации перезапускается
                if (f != rdsBufFreq) {
                    // сменилась частота — зафиксировать накопленное по прежней станции
                    saveLearnedName(rdsBufFreq, rdsBufName)
                    rdsBufFreq = f
                    rdsBufName = name
                    rdsBufText = text
                } else {
                    if (name.isNotBlank()) rdsBufName = name
                    if (text.isNotBlank()) rdsBufText = text
                }
                rdsCollectEpoch++
            },
            onMode = { mode = it },
            onListCount = { listCount = it },
            onScanCount = { scanCount = it },
            onListReset = { tag, n ->
                // заголовок порции несёт счётчик — обновляем его здесь тоже,
                // чтобы счётчик не оставался нулевым до первого OK
                if (tag == "LIST") { listStations.clear(); listCount = n }
                else               { scanStations.clear(); scanCount = n }
            },
            onListChunk = { tag, chunk ->
                (if (tag == "LIST") listStations else scanStations).addAll(chunk)
            },
            onListDone = { /* список собран — UI уже обновлён порциями */ },
            onInfo = {
                info = it
                if (it == "SCAN STARTED") {        // скан запущен кнопкой на приёмнике
                    fwScanDone = false
                    scanPollEpoch++
                }
            },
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
                val c = Calendar.getInstance()
                ble.send(String.format(
                    Locale.US,
                    "TIME=%04d-%02d-%02d %02d:%02d:%02d",
                    c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
                    c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND)))
                ble.send("GET")
                ble.send("LISTS?")
                ble.send("RDS?")          // подтянуть текущие RDS сразу после коннекта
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

    // Повторный GET через 1 с после коннекта: первый ответ нередко теряется
    // в момент установления связи, и режим приложения остаётся free,
    // хотя приёмник уже в другом режиме
    LaunchedEffect(link) {
        if (link) {
            delay(1.seconds)
            if (link) ble.send("GET")
        }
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
    // до пуша "SCAN DONE". scanPollEpoch перезапускает опрос, когда скан
    // запущен прямо на приёмнике (пуш SCAN STARTED).
    LaunchedEffect(link, mode, scanPollEpoch) {
        if (!link) return@LaunchedEffect
        when (mode) {
            1 -> ble.send("LIST?")
            2 -> {
                fwScanDone = false               // новый вход в scanned — сброс флага
                while (isActive && link && !fwScanDone) {
                    ble.send("SCAN?")
                    delay(3.seconds)
                }
            }
        }
    }

    // Фиксация выученного имени: 10 секунд тишины RDS — данные устоялись
    LaunchedEffect(rdsCollectEpoch) {
        if (rdsCollectEpoch > 0) {
            delay(RDS_COLLECT_TIMEOUT)
            saveLearnedName(rdsBufFreq, rdsBufName)
        }
    }

    // двойной тап по строке списка (<= 400 мс) сбрасывает выученное имя станции
    var lastTapFreq by remember { mutableIntStateOf(0) }
    var lastTapTime by remember { mutableLongStateOf(0L) }

    fun tapStation(freq: Int) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        if (!link) { info = context.getString(R.string.err_mode); return }

        val now = System.currentTimeMillis()
        if (freq == lastTapFreq && now - lastTapTime <= 400) {
            // второй тап по той же строке: сброс выученного имени станции.
            // Настраивать приёмник второй раз не нужно.
            if (!stationNames[freq].isNullOrBlank()) {
                stationNames.remove(freq)
                stationPrefs(context).edit { remove(freq.toString()) }
                if (rdsBufFreq == freq) {
                    rdsBufName = ""
                    rdsBufText = ""
                    rdsCollectEpoch++      // таймер перезапустится и не вернёт имя
                }
                info = "Название сброшено — станция выучится заново"
            }
            lastTapFreq = 0
            lastTapTime = 0
            return
        }
        lastTapFreq = freq
        lastTapTime = now

        ble.send("GOTO $freq")
        fm = freq / 100
        fk = freq % 100
        rds = ""                          // смена станции — строка RDS чистится сразу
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

    // Подпись кнопки режимов: листаем free / list / scanned, режим 3 (volume)
    // кнопкой не выбирается, но приёмник может в нём находиться — подпись честная
    val modeLabel = when (mode) {
        1 -> R.string.btn_mode_list
        2 -> R.string.btn_mode_scan
        3 -> R.string.btn_mode_vol
        else -> R.string.btn_mode_free
    }

    // пять быстрых тапов по строке счётчика (окно 2,5 с) — сброс выученных названий
    val tapTimes = remember { mutableStateListOf<Long>() }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        // Адаптивный масштаб: база 360 dp (телефон). На планшете элементы растут,
        // на телефоне остаются компактными.
        val scale = (maxWidth / 360.dp).coerceIn(0.9f, 1.8f)
        val btnHeight = (72 * scale).dp          // крупные кнопки: на 25% ниже прежних 96.dp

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
                ) { AutoSizeText(stringResource(R.string.btn_scan), 14f) }
            }

            // Строка RDS: показывает данные по мере поступления. Тап по строке
            // заносит текущее имя станции в список выученных — не дожидаясь
            // 10-секундной стабилизации. Ручное сохранение перекрывает защиту
            // от перезаписи: пользователь сам решил, что сохранить.
            Text(
                text = rds.ifBlank { stringResource(R.string.dash) },
                fontSize = 14.sp,
                color = Color(0xFF616161),
                maxLines = 1,
                modifier = Modifier.clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (!link) {
                        info = context.getString(R.string.err_mode)
                    } else {
                        val f = fm * 100 + fk
                        val name = rdsBufName
                        if (name.isBlank()) {
                            info = "Имени пока нет — подождите RDS или качните частоту"
                        } else {
                            stationNames[f] = name
                            stationPrefs(context).edit { putString(f.toString(), name) }
                            info = "Имя $name занесено в список станций"
                        }
                    }
                }
            )

            // Частота с автоподгоном размера под ширину экрана
            FreqDisplay(stringResource(R.string.freq_fmt, fm, fk))

            // Управление частотой — крупные кнопки. После команды запрашиваем
            // состояние: ответ OK на UP/DOWN в list/scanned содержит FREQ=,
            // подсветка списка догоняет приёмник без повторного GET
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (link) { ble.send("DOWN"); ble.send("GET") }
                        else info = context.getString(R.string.err_mode)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(btnHeight)
                ) { Text(stringResource(R.string.btn_down)) }
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (link) { ble.send("UP"); ble.send("GET") }
                        else info = context.getString(R.string.err_mode)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(btnHeight)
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
                        .height(btnHeight)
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
                        .height(btnHeight)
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
            ) { AutoSizeText(stringResource(modeLabel), 16f) }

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

            // Счётчик списка: обычный показ + пять быстрых тапов сбрасывают
            // выученные названия, выучивание начинается заново
            Text(
                text = stringResource(R.string.list_count, if (mode == 2) scanCount else listCount),
                fontSize = 13.sp,
                color = Color(0xFF616161),
                modifier = Modifier.clickable {
                    val now = System.currentTimeMillis()
                    tapTimes.add(now)
                    while (tapTimes.size > 5) tapTimes.removeAt(0)
                    if (tapTimes.size == 5 && now - tapTimes.first() <= 2500) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        clearStationNames()
                        info = "Названия станций сброшены — выучивание начнётся заново"
                        tapTimes.clear()
                    }
                }
            )

            // ---- Список станций: тап настраивает приёмник.
            //      После частоты — имя станции из RDS, если оно известно ----
            if (mode == 1 || mode == 2) {
                val stations = if (mode == 1) listStations else scanStations
                val listState = rememberLazyListState()

                // при смене станции кнопками UP/DOWN катаем список так,
                // чтобы активная строка была видна
                LaunchedEffect(mode, fm, fk) {
                    val active = if (mode == 1) listStations else scanStations
                    val i = active.indexOf(fm * 100 + fk)
                    if (i >= 0) listState.animateScrollToItem(i)
                }

                if (stations.isEmpty()) {
                    Text(
                        text = when (mode) {
                            2 -> if (fwScanDone) "Скан завершён: станций не найдено"
                            else "Сканирование... список появится по завершении"
                            else -> "Список пуст"
                        },
                        fontSize = 13.sp,
                        color = Color(0xFF9E9E9E)
                    )
                } else {
                    LazyColumn(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        state = listState
                    ) {
                        itemsIndexed(stations) { i, f ->
                            val active = f == fm * 100 + fk
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { tapStation(f) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                                    text = stationNames[f] ?: "",
                                    fontSize = 14.sp,
                                    color = gray,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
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

// Текст с автоподгоном: уменьшает шрифт, пока не поместится в одну строку.
// Применяется на кнопках с длинными подписями («Сканировать», названия режимов),
// чтобы на узких экранах текст не переносился на вторую строку.
@Composable
fun AutoSizeText(text: String, base: Float) {
    var size by remember { mutableFloatStateOf(base) }
    Text(
        text = text,
        fontSize = size.sp,
        maxLines = 1,
        softWrap = false,
        onTextLayout = { r -> if (r.hasVisualOverflow && size > 9f) size -= 1f }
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