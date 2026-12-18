package com.example.tef6686fmtuner

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    TunerScreen()
                }
            }
        }
    }
}

@Composable
fun TunerScreen() {
    val context = LocalContext.current
    val bleManager = remember { BleManager(context) }

    var log by remember { mutableStateOf("Готов.\n") }
    var devices by remember { mutableStateOf(listOf<BluetoothDevice>()) }
    var connected by remember { mutableStateOf(false) }

    fun append(msg: String) {
        log = (log + msg + "\n").takeLast(4000)
    }

    bleManager.onLog = { append(it) }
    bleManager.onDeviceFound = { dev ->
        if (devices.none { it.address == dev.address }) devices = devices + dev
    }
    bleManager.onConnected = { connected = it }

    fun btPermissions(): Array<String> = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT
    )

    fun hasAllPermissions(): Boolean =
        btPermissions().all {
            ContextCompat.checkSelfPermission(context, it) ==
                    PackageManager.PERMISSION_GRANTED
        }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result: Map<String, Boolean> ->
        if (result.values.all { it }) {
            append("Права получены, запускаю поиск")
            bleManager.startScan()
        } else {
            append("Разрешения не получены — сканирование недоступно")
        }
    }

    fun startScanWithPermissions() {
        if (hasAllPermissions()) {
            append("DEBUG: BluetoothAdapter.isEnabled = ${BluetoothAdapter.getDefaultAdapter()?.isEnabled}")
            append("DEBUG: hasAllPermissions() = ${hasAllPermissions()}")

            bleManager.startScan()
        } else {
            append("Запрашиваю разрешения Bluetooth...")
            permissionLauncher.launch(btPermissions())
        }
    }

    Column(
        Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            if (connected) "Приёмник подключён" else "Ожидание подключения",
            style = MaterialTheme.typography.titleMedium
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { startScanWithPermissions() }) { Text("Сканировать") }
            OutlinedButton(onClick = { bleManager.stopScan() }) { Text("Стоп") }
        }

        if (devices.isNotEmpty()) {
            LazyColumn(Modifier.height(180.dp)) {
                items(devices) { dev ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(dev.name ?: "(без имени)", fontSize = 15.sp)
                            Text(dev.address, fontSize = 11.sp, color = Color.Gray)
                        }
                        Button(
                            enabled = !connected,
                            onClick = { bleManager.connect(dev) }
                        ) { Text("Связь") }
                    }
                }
            }
        }

        if (connected) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = { bleManager.send("STATUS") }) { Text("Статус") }
                Button(onClick = { bleManager.send("VOL+") }) { Text("Гром+") }
                Button(onClick = { bleManager.send("VOL-") }) { Text("Гром-") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = { bleManager.send("FREQ+") }) { Text("Част+") }
                Button(onClick = { bleManager.send("FREQ-") }) { Text("Част-") }
                Button(onClick = { bleManager.send("SCAN") }) { Text("Скан") }
            }
        }

        Text("Лог:", style = MaterialTheme.typography.titleSmall)
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF101010), RoundedCornerShape(8.dp))
                .padding(8.dp)
        ) {
            Text(
                log,
                color = Color(0xFF9FE89F),
                fontSize = 12.sp,
                modifier = Modifier.verticalScroll(rememberScrollState())
            )
        }
    }
}
