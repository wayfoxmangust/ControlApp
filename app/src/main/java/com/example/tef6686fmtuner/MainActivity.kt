package com.example.tef6686fmtuner

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit

class MainActivity : AppCompatActivity() {

    private lateinit var ble: BleManager
    private lateinit var prefs: SharedPreferences

    private lateinit var tvFreq: TextView
    private lateinit var tvRdsName: TextView
    private lateinit var tvRdsText: TextView
    private lateinit var tvInfo: TextView
    private lateinit var pbVol: ProgressBar
    private lateinit var btnConn: Button      // Сканировать / Связь / Отключить — одна кнопка
    private lateinit var btnUp: Button
    private lateinit var btnDown: Button
    private lateinit var btnVolUp: Button
    private lateinit var btnVolDn: Button
    private lateinit var btnMode: Button      // Ручной / Список / Поиск — одна кнопка
    private lateinit var btnAdd: Button
    private lateinit var btnDel: Button

    private var foundDevice: BluetoothDevice? = null
    private var currentMac: String? = null
    private var connected = false
    private var manualDisconnect = false
    private var lastAutoTry = 0L

    // 0 = Ручной (free), 1 = Список (list), 2 = Поиск (scanned); -1 = статус ещё неизвестен
    private var modeIndex = -1

    // Диапазон громкости приёмника в десятых дБ (как в скетче: -600..+240)
    private val volMin = -600
    private val volMax = 240

    private val ui = Handler(Looper.getMainLooper())

    // Секундный опрос состояния; RDS опрашиваем с паузой 300 мс
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!connected) return
            ble.send("GET")
            ui.postDelayed({ if (connected) ble.send("RDS?") }, 300)
            ui.postDelayed(this, 1000)
        }
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r.values.all { it }) afterPermissions()
            else tvInfo.text = getString(R.string.perms_denied)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ble = BleManager(this)
        prefs = getSharedPreferences("tuner", Context.MODE_PRIVATE)

        tvFreq = findViewById(R.id.tvFreq)
        tvRdsName = findViewById(R.id.tvRdsName)
        tvRdsText = findViewById(R.id.tvRdsText)
        tvInfo = findViewById(R.id.tvInfo)
        pbVol = findViewById(R.id.pbVol)
        btnConn = findViewById(R.id.btnConn)
        btnUp = findViewById(R.id.btnUp)
        btnDown = findViewById(R.id.btnDown)
        btnVolUp = findViewById(R.id.btnVolUp)
        btnVolDn = findViewById(R.id.btnVolDn)
        btnMode = findViewById(R.id.btnMode)
        btnAdd = findViewById(R.id.btnAdd)
        btnDel = findViewById(R.id.btnDel)

        setConnState(0)                 // стартуем в состоянии «Сканировать»
        resetIndicators()

        // --- колбэки из BleManager ---
        ble.onLog = { s -> ui.post { tvInfo.text = s } }
        ble.onMessage = { m -> ui.post { handleMessage(m) } }

        ble.onDeviceFound = { d ->
            val name = try { d.name } catch (_: SecurityException) { null }
            if (name?.startsWith("TEF6686") == true) {
                foundDevice = d
                ble.stopScan()
                setConnState(1)         // нашлось — кнопка становится «Связь»
                tvInfo.text = getString(R.string.found, name)
            }
        }

        ble.onConnected = { ok ->
            if (ok) {
                connected = true
                currentMac?.let { prefs.edit { putString("mac", it) } }
                setConnState(2)         // подключено — «Отключить»
                ui.post(pollRunnable)   // GET придёт через секунду и выставит режим по статусу
            } else {
                connected = false
                modeIndex = -1
                ui.removeCallbacks(pollRunnable)
                setConnState(if (foundDevice != null) 1 else 0)
                resetIndicators()
                pbVol.progress = 0
                if (manualDisconnect) {
                    manualDisconnect = false
                    tvInfo.text = getString(R.string.disconnected)
                } else {
                    tvInfo.text = getString(R.string.reconnecting)
                    ui.postDelayed({ tryAutoConnect() }, 3000)
                }
            }
        }

        // --- кнопки ---
        btnConn.setOnClickListener {
            when {
                connected -> { manualDisconnect = true; ble.disconnect() }
                foundDevice != null -> connectTo(foundDevice)
                else -> {
                    foundDevice = null
                    tvInfo.text = getString(R.string.searching)
                    ble.startScan()
                }
            }
        }

        // Листаем режимы по кругу: Ручной → Список → Поиск → Ручной…
        btnMode.setOnClickListener {
            if (!connected) return@setOnClickListener
            val next = (modeIndex.coerceAtLeast(0) + 1) % 3
            ble.send("MODE " + modeCmd[next])
        }

        btnAdd.setOnClickListener { if (connected) ble.send("SAVE") }
        btnDel.setOnClickListener { if (connected) ble.send("DEL") }

        btnUp.setOnClickListener { ble.send("UP") }
        btnDown.setOnClickListener { ble.send("DOWN") }
        btnVolUp.setOnClickListener { ble.send("VOL +20") }
        btnVolDn.setOnClickListener { ble.send("VOL -20") }

        if (!hasPerms()) permLauncher.launch(neededPerms())
        else afterPermissions()
    }

    private fun afterPermissions() {
        val mac = prefs.getString("mac", null)
        if (mac != null) tryAutoConnect()
        else tvInfo.text = getString(R.string.scan_hint)
    }

    private fun tryAutoConnect() {
        if (connected) return
        if (System.currentTimeMillis() - lastAutoTry < 5000) return
        lastAutoTry = System.currentTimeMillis()
        val mac = prefs.getString("mac", null) ?: return
        tvInfo.text = getString(R.string.auto_connect, mac)
        connectTo(try { ble.remoteDevice(mac) } catch (_: Exception) { null })
    }

    private fun connectTo(d: BluetoothDevice?) {
        if (d == null) { tvInfo.text = getString(R.string.no_device); return }
        setConnState(1)
        currentMac = d.address
        ble.connect(d)
        ui.postDelayed({
            if (!connected) tvInfo.text = getString(R.string.no_answer)
        }, 8000)
    }

    // Состояния единой кнопки соединения: 0 = Сканировать, 1 = Связь, 2 = Отключить
    private fun setConnState(state: Int) {
        when (state) {
            0 -> {
                btnConn.text = getString(R.string.btn_scan)
                btnConn.setBackgroundColor(blueConn)
                btnConn.isEnabled = true
            }
            1 -> {
                btnConn.text = getString(R.string.connect_btn)
                btnConn.setBackgroundColor(yellowConn)
                btnConn.isEnabled = foundDevice != null
            }
            2 -> {
                btnConn.text = getString(R.string.disconnect_btn)
                btnConn.setBackgroundColor(pink)
                btnConn.isEnabled = true
            }
        }
    }

    private fun handleMessage(m: String) {
        Regex("FREQ[= ](\\d+)").find(m)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { showFreq(it) }

        Regex("VOL[= ](-?\\d+)").find(m)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { showVol(it) }

        // режим из ответа на GET
        Regex("MODE=(\\w+)").find(m)?.let { sm ->
            applyMode(sm.groupValues[1])
        }

        // подтверждение смены режима: "OK free", "OK list", "OK scanned"
        Regex("^OK (free|list|scanned)\\b").find(m)?.let { om ->
            applyMode(om.groupValues[1])
        }

        Regex("^LIST (\\d+)$").find(m)?.let { lm ->
            tvInfo.text = getString(R.string.list_count, lm.groupValues[1].toInt())
        }

        if (m == "ERR MODE") tvInfo.text = getString(R.string.err_mode)
        if (m == "LIST EMPTY") tvInfo.text = getString(R.string.list_empty)

        if (m.startsWith("RDS=")) {
            val name = Regex("NAME=([^|]*)").find(m)?.groupValues?.get(1)?.trim().orEmpty()
            val text = Regex("TEXT=(.*)").find(m)?.groupValues?.get(1)?.trim().orEmpty()
            if (name.isNotEmpty() || text.isNotEmpty()) {
                tvRdsName.text = name.ifEmpty { getString(R.string.dash) }
                tvRdsText.text = text
            }
        }
    }

    private fun showVol(vol: Int) {
        pbVol.progress = ((vol.coerceIn(volMin, volMax) - volMin) * 100) / (volMax - volMin)
    }

    // Выставляет надпись/цвет кнопки режима и доступность «В список»/«Из списка»
    private fun applyMode(modeName: String) {
        val idx = when (modeName) {
            "free" -> 0
            "list" -> 1
            "scanned" -> 2
            else -> return
        }
        modeIndex = idx
        btnMode.text = getString(when (idx) {
            0 -> R.string.btn_mode_free
            1 -> R.string.btn_mode_list
            else -> R.string.btn_mode_scan
        })
        btnMode.setBackgroundColor(if (idx == 2) pink else green)
        btnAdd.visibility = if (idx == 0) View.VISIBLE else View.GONE
        btnDel.visibility = if (idx == 0) View.GONE else View.VISIBLE
        btnAdd.isEnabled = connected
        btnDel.isEnabled = connected
    }

    private fun resetIndicators() {
        modeIndex = -1
        btnMode.text = getString(R.string.btn_mode_free)
        btnMode.setBackgroundColor(gray)
        btnAdd.visibility = View.GONE
        btnDel.visibility = View.GONE
    }

    private fun showFreq(f: Int) {
        tvFreq.text = getString(R.string.freq_fmt, f / 100, f % 100)
    }

    // Палитра
    private val blueConn = Color.rgb(21, 101, 192)    // Сканировать
    private val yellowConn = Color.rgb(222, 170, 0)   // Связь
    private val pink = Color.rgb(219, 88, 130)        // Отключить / Поиск
    private val green = Color.rgb(56, 142, 60)        // Ручной / Список
    private val gray = Color.DKGRAY

    private val modeCmd = arrayOf("FREE", "LIST", "SCAN")

    private fun neededPerms(): Array<String> = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT
    )

    private fun hasPerms(): Boolean =
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
}
