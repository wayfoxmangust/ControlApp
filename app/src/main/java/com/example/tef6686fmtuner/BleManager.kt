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

    private var gatt: BluetoothGatt? = null

    var onLog: ((String) -> Unit)? = null
    var onDeviceFound: ((BluetoothDevice) -> Unit)? = null
    var onConnected: ((Boolean) -> Unit)? = null

    private fun ui(block: () -> Unit) = scope.launch { block() }

    fun startScan() {
        try {
            val ble = bt.adapter?.bluetoothLeScanner
            if (ble == null) { onLog?.invoke("Bluetooth недоступен"); return }
            onLog?.invoke("Поиск устройств...")
            ble.startScan(scanCallback)
        } catch (_: SecurityException) {
            onLog?.invoke("Нет разрешения на сканирование")
        }
    }

    fun stopScan() {
        try {
            bt.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {}
        onLog?.invoke("Поиск остановлен")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            onDeviceFound?.invoke(result.device)
        }
    }

    fun connect(device: BluetoothDevice) {
        try {
            onLog?.invoke("Подключаюсь к ${device.address}...")
            gatt = device.connectGatt(null, false, gattCallback)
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
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            onLog?.invoke(">> $text")
        } catch (_: SecurityException) {
            onLog?.invoke("Нет разрешения на запись")
        }
    }

    fun disconnect() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        gatt = null
        onConnected?.invoke(false)
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    ui { onLog?.invoke("Подключено, ищу сервисы...") }
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    ui {
                        onConnected?.invoke(false)
                        onLog?.invoke("Разъединение")
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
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
                ui {
                    onLog?.invoke("Подписка на уведомления активна")
                    onConnected?.invoke(true)
                    onLog?.invoke("Готово. Приёмник на связи!")
                }
            } else {
                ui { onLog?.invoke("Ошибка записи CCCD: код $status") }
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid != Protocol.TX_UUID) return
            val text = String(value).trim()
            if (text.isNotEmpty()) ui { onLog?.invoke("<< $text") }
        }
    }
}
