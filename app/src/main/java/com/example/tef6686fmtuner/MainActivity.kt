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
    private lateinit var btnScan: Button
    private lateinit var btnConnect: Button
    private lateinit var btnStatus: Button
    private lateinit var btnUp: Button
    private lateinit var btnDown: Button
    private lateinit var btnVolUp: Button
    private lateinit var btnVolDn: Button
    private lateinit var btnModeFree: Button
    private lateinit var btnModeList: Button
    private lateinit var btnModeScan: Button

    private var foundDevice: BluetoothDevice? = null
    private var currentMac: String? = null
    private var connected = false
    private var manualDisconnect = false
    private var lastAutoTry = 0L

    // Диапазон громкости приёмника в десятых дБ — поправь, если у тебя другой
    private val volMin = -600   // -60.0 дБ
    private val volMax = 30     // +3.0 дБ

    private val ui = Handler(Looper.getMainLooper())

    // Секундный опрос состояния: частота, режим, громкость, RDS
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!connected) return
            ble.send("GET")
            ble.send("RDS?")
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
        btnScan = findViewById(R.id.btnScan)
        btnConnect = findViewById(R.id.btnConnect)
        btnStatus = findViewById(R.id.btnStatus)
        btnUp = findViewById(R.id.btnUp)
        btnDown = findViewById(R.id.btnDown)
        btnVolUp = findViewById(R.id.btnVolUp)
        btnVolDn = findViewById(R.id.btnVolDn)
        btnModeFree = findViewById(R.id.btnModeFree)
        btnModeList = findViewById(R.id.btnModeList)
        btnModeScan = findViewById(R.id.btnModeScan)

        btnConnect.isEnabled = false
        resetIndicators()

        // --- колбэки из BleManager ---
        ble.onLog = { s -> tvInfo.text = s }
        ble.onMessage = { m -> ui.post { handleMessage(m) } }

        ble.onDeviceFound = { d ->
            val name = try { d.name } catch (_: SecurityException) { null }
            if (name?.startsWith("TEF6686") == true) {
                foundDevice = d
                ble.stopScan()
                btnConnect.isEnabled = true
                tvInfo.text = getString(R.string.found, name)
            }
        }

        ble.onConnected = { ok ->
            if (ok) {
                connected = true
                currentMac?.let { prefs.edit { putString("mac", it) } }
                btnConnect.text = getString(R.string.disconnect_btn)
                btnConnect.isEnabled = true
                ui.post(pollRunnable)         // стартуем опрос состояния
            } else {
                connected = false
                ui.removeCallbacks(pollRunnable)
                btnConnect.text = getString(R.string.connect_btn)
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
        btnScan.setOnClickListener {
            foundDevice = null
            btnConnect.isEnabled = false
            tvInfo.text = getString(R.string.searching)
            ble.startScan()
        }

        btnConnect.setOnClickListener {
            if (connected) {
                manualDisconnect = true
                ble.disconnect()
            } else {
                connectTo(foundDevice)
            }
        }

        // Статус: розовый, пока ждём ответ очередного GET
        btnStatus.setOnClickListener {
            btnStatus.setBackgroundColor(pink)
            ble.send("GET")
        }

        // Режимы: нажатие шлёт команду, зелёный придёт с ответом "OK ..."
        btnModeFree.setOnClickListener { if (connected) ble.send("MODE FREE") }
        btnModeList.setOnClickListener { if (connected) ble.send("MODE LIST") }
        btnModeScan.setOnClickListener { if (connected) ble.send("MODE SCAN") }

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
        btnConnect.isEnabled = true
        currentMac = d.address
        ble.connect(d)
        ui.postDelayed({
            if (!connected) tvInfo.text = getString(R.string.no_answer)
        }, 8000)
    }

    private fun handleMessage(m: String) {
        // частота: "FREQ=10010" из пуша или из ответа на GET
        Regex("FREQ[= ](\\d+)").find(m)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { showFreq(it) }

        // громкость из ответа на GET — сразу в полосу
        Regex("VOL[= ](-?\\d+)").find(m)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { showVol(it) }

        // режим из ответа на GET
        Regex("MODE=(\\w+)").find(m)?.let { sm ->
            btnStatus.setBackgroundColor(gray)
            highlightMode(sm.groupValues[1])
        }

        // подтверждение смены режима: "OK free", "OK list", "OK scanned", "OK volume"
        Regex("^OK (free|list|scanned|volume)\\b").find(m)?.let { om ->
            highlightMode(om.groupValues[1])
        }

        // RDS: "RDS=NAME=XXXXXXXX|TEXT=..."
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

    private fun highlightMode(modeName: String) {
        btnModeFree.setBackgroundColor(if (modeName == "free") green else gray)
        btnModeList.setBackgroundColor(if (modeName == "list") green else gray)
        btnModeScan.setBackgroundColor(if (modeName == "scanned") green else gray)
    }

    private fun resetIndicators() {
        btnStatus.setBackgroundColor(gray)
        highlightMode("")            // ни один не зелёный
    }

    private fun showFreq(f: Int) {
        tvFreq.text = getString(R.string.freq_fmt, f / 100, f % 100)
    }

    private val pink = Color.rgb(233, 30, 99)
    private val green = Color.rgb(56, 142, 60)
    private val gray = Color.DKGRAY

    private fun neededPerms(): Array<String> = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT
    )

    private fun hasPerms(): Boolean =
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
}
