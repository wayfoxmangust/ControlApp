package com.example.tef6686fmtuner

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@SuppressLint("MissingPermission")
class BleManager(context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val bt = context.getSystemService(Context.BLUETOOTH_SERVICE)
            as BluetoothManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var gatt: BluetoothGatt? = null
    private var servicesDone = false
    private var subscribed = false

    var onLog: ((String) -> Unit)? = null
    var onMessage: ((String) -> Unit)? = null
    var onDeviceFound: ((BluetoothDevice) -> Unit)? = null
    var onConnected: ((Boolean) -> Unit)? = null

    private fun ui(block: () -> Unit) = scope.launch { block() }

    fun startScan() {
        try {
            val bleScanner = bt.adapter?.bluetoothLeScanner
            if (bleScanner == null) { onLog?.invoke("Bluetooth недоступен"); return }
            onLog?.invoke("Поиск устройств...")
            bleScanner.startScan(scanCallback)
        } catch (_: SecurityException) {
            onLog?.invoke("Нет разрешения на сканирование")
        }
    }

    fun stopScan() {
        try {
            bt.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {}
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            onDeviceFound?.invoke(result.device)
        }
    }

    // Старые перегрузки connectGatt deprecated в API 37, но для API 33..36 это
    // единственный доступный вариант (замена — BluetoothGattConnectionSettings —
    // появилась только в 37). mainHandler обязателен: без него колбэки приходят
    // с binder-потока, а не с главного.
    @Suppress("DEPRECATION")
    fun connect(device: BluetoothDevice) {
        try {
            onLog?.invoke("Подключаюсь к ${device.address}...")
            gatt = when {
                Build.VERSION.SDK_INT >= 37 -> {
                    val settings = android.bluetooth.BluetoothGattConnectionSettings.Builder()
                        .setTransport(BluetoothDevice.TRANSPORT_LE)
                        .setAutoConnectEnabled(false)
                        .build()
                    device.connectGatt(settings, { it.run() }, gattCallback)
                }
                else -> device.connectGatt(
                    null, false, gattCallback,
                    BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_1M,
                    mainHandler
                )
            }
        } catch (_: SecurityException) {
            onLog?.invoke("Нет разрешения на подключение")
        }
    }

    fun send(text: String) {
        val g = gatt ?: return
        val svc = g.getService(Protocol.SERVICE_UUID) ?: return
        val rx = svc.getCharacteristic(Protocol.RX_UUID) ?: return
        val payload = (text + "\n").toByteArray()
        try {
            g.writeCharacteristic(
                rx, payload,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            )
        } catch (_: SecurityException) {
            onLog?.invoke("Нет разрешения на запись")
        }
    }

    fun disconnect() {
        try { gatt?.disconnect() } catch (_: Exception) {}
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    ui { onLog?.invoke("Подключено, согласование MTU...") }
                    servicesDone = false
                    subscribed = false
                    try { g.requestMtu(185) } catch (_: Exception) {
                        servicesDone = true
                        g.discoverServices()
                    }
                    // страховка: если onMtuChanged не пришёл — ищем сервисы всё равно
                    mainHandler.postDelayed({
                        if (!servicesDone) g.discoverServices()
                    }, 1500)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    subscribed = false
                    try { g.close() } catch (_: Exception) {}
                    gatt = null
                    ui {
                        onConnected?.invoke(false)
                        onLog?.invoke("Разъединение")
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.d("BLE", "MTU=$mtu")
            if (!servicesDone) {
                servicesDone = true
                g.discoverServices()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            servicesDone = true
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ui { onLog?.invoke("Ошибка поиска сервисов: $status") }
                return
            }
            val svc: BluetoothGattService? = g.getService(Protocol.SERVICE_UUID)
            val tx = svc?.getCharacteristic(Protocol.TX_UUID)
            if (tx == null) {
                ui { onLog?.invoke("Сервис или TX-характеристика не найдены") }
                return
            }
            if (subscribed) return
            try {
                g.setCharacteristicNotification(tx, true)
                val cccd: BluetoothGattDescriptor? = tx.getDescriptor(
                    UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
                )
                if (cccd == null) {
                    ui { onLog?.invoke("Нет дескриптора CCCD — notify не включится") }
                    return
                }
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } catch (_: SecurityException) {
                onLog?.invoke("Нет разрешения на подписку")
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (d.characteristic.uuid != Protocol.TX_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                subscribed = true
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) {}
                ui {
                    onLog?.invoke("Подписка активна")
                    onConnected?.invoke(true)
                }
            } else {
                ui { onLog?.invoke("Ошибка записи CCCD: код $status") }
            }
        }

        // API 33+: значение приходит аргументом
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid != Protocol.TX_UUID) return
            val text = String(value).trim()
            Log.d("BLE", "rx: $text")          // временно: для проверки доставки
            if (text.isNotEmpty()) ui { onMessage?.invoke(text) }
        }
    }
}
