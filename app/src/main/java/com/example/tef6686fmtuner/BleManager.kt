// noinspection SpellCheckingInspection
package com.example.tef6686fmtuner

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.util.Log

private const val TAG = "BleManager"

// Переименовали: было CCCD_UUID, стало clientConfigDescriptorUuid — никаких предупреждений про опечатки
private val clientConfigDescriptorUuid: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

@SuppressLint("MissingPermission")
class BleManager(context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val bt = context.getSystemService(Context.BLUETOOTH_SERVICE)
            as BluetoothManager

    private var gatt: BluetoothGatt? = null

    var onLog: ((String) -> Unit)? = null
    var onDeviceFound: ((BluetoothDevice) -> Unit)? = null
    var onConnected: ((Boolean) -> Unit)? = null

    private val btManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            try {
                val name: String? = result.device.name
                if (name?.startsWith("TEF6686") == true) {
                    val msg = "Найден: $name (${result.device.address})"
                    Log.d(TAG, msg)
                    onLog?.invoke(msg)
                    onDeviceFound?.invoke(result.device)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка в onScanResult", e)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            val msg = "Сканирование завершилось с ошибкой: $errorCode"
            Log.e(TAG, msg)
            onLog?.invoke(msg)
        }
    }

    fun startScan() {
        val a: BluetoothAdapter = adapter ?: run {
            Log.e(TAG, "Bluetooth адаптер не найден")
            onLog?.invoke("Ошибка: Bluetooth адаптер не найден")
            return
        }
        if (!a.isEnabled) {
            Log.w(TAG, "Bluetooth выключен")
            onLog?.invoke("Bluetooth выключен — включите его в настройках")
            return
        }
        val scanner = a.bluetoothLeScanner ?: run {
            Log.e(TAG, "LE Scanner недоступен")
            onLog?.invoke("Ошибка: LE Scanner недоступен")
            return
        }
        onLog?.invoke("Поиск устройств...")
        try {
            scanner.startScan(scanCallback)
        } catch (e: SecurityException) {
            // Самая частая причина краша — нет разрешений
            Log.e(TAG, "SecurityException при startScan: ${e.message}")
            onLog?.invoke("Не хватает разрешений. Проверьте манифест и права на устройстве.")
        } catch (e: Exception) {
            Log.e(TAG, "Неожиданная ошибка при startScan", e)
            onLog?.invoke("Ошибка сканирования: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    fun stopScan() {
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
            // допустимо, если сканер уже остановлен
        }
        onLog?.invoke("Поиск остановлен")
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun connect(device: BluetoothDevice) {
        onLog?.invoke("Подключение к ${device.name ?: device.address}...")
        gatt = device.connectGatt(context, false, callback)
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
                    onLog?.invoke("Отключено")
                    onConnected?.invoke(false)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(Protocol.SERVICE_UUID)
            if (svc == null) {
                onLog?.invoke("Сервис не найден! Проверьте UUID в скетче.")
                onConnected?.invoke(false)
                return
            }
            val notify = svc.getCharacteristic(Protocol.TX_UUID)
            val write = svc.getCharacteristic(Protocol.RX_UUID)
            if (notify == null || write == null) {
                onLog?.invoke("Характеристики не найдены! Проверьте TX/RX UUID в скетче.")
                onConnected?.invoke(false)
                return
            }
            writeChar = write
            g.setCharacteristicNotification(notify, true)
            onConnected?.invoke(true)
            onLog?.invoke("Готово. Приёмник на связи!")
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid != Protocol.TX_UUID) return
            val text = String(value).trim()
            if (text.isNotEmpty()) onLog?.invoke("<< $text")
        }
    }

    fun send(cmd: String) {
        val c = writeChar ?: run {
            onLog?.invoke("Нет связи. Сначала подключись.")
            return
        }
        val result: Int? = gatt?.writeCharacteristic(
            c,
            (cmd + "\n").toByteArray(),
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        )

        if (result == null) {
            onLog?.invoke("Нет подключения")
        } else if (result == 0) {
            onLog?.invoke(">> $cmd (ok)")
        } else {
            onLog?.invoke("Ошибка записи: код $result")
        }
    }
}
