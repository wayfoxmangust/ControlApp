// noinspection SpellCheckingInspection
package com.example.tef6686fmtuner

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log

import java.util.UUID

private const val TAG = "BleManager"

// Переименовали: было CCCD_UUID, стало clientConfigDescriptorUuid — никаких предупреждений про опечатки
private val clientConfigDescriptorUuid: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

@SuppressLint("MissingPermission")
class BleManager(private val context: Context) {

    var onLog: ((String) -> Unit)? = null
    var onDeviceFound: ((BluetoothDevice) -> Unit)? = null
    var onConnected: ((Boolean) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private val btManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            try {
                val name: String? = result.scanRecord?.deviceName ?: result.device.name
                if (name == null) {
                    val msg = "Найдено (без имени): ${result.device.address}"
                    Log.d(TAG, msg)
                    ui {
                        onLog?.invoke(msg)
                        onDeviceFound?.invoke(result.device)
                    }
                    return
                }
                if (name.startsWith("TEF6686")) {
                    val msg = "Найден: $name (${result.device.address})"
                    Log.d(TAG, msg)
                    ui {
                        onLog?.invoke(msg)
                        onDeviceFound?.invoke(result.device)
                    }
                }
            } catch (e: SecurityException) {
                val msg = "Нет прав на чтение имени: ${e.message}"
                Log.e(TAG, msg, e)
                ui { onLog?.invoke(msg) }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка в onScanResult", e)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            val msg = "Сканирование завершилось с ошибкой: $errorCode"
            Log.e(TAG, msg)
            ui { onLog?.invoke(msg) }
        }
    }

    fun startScan() {
        val a = adapter ?: run {
            ui { onLog?.invoke("Ошибка: Bluetooth адаптер не найден") }
            return
        }
        if (!a.isEnabled) {
            ui { onLog?.invoke("Bluetooth выключен — включите его в настройках") }
            return
        }
        val scanner = a.bluetoothLeScanner ?: run {
            ui { onLog?.invoke("Ошибка: LE Scanner недоступен") }
            return
        }
        ui { onLog?.invoke("Поиск устройств...") }
        try {
            scanner.startScan(scanCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException при startScan: ${e.message}")
            ui { onLog?.invoke("Не хватает разрешений: ${e.message}") }
        } catch (e: Exception) {
            Log.e(TAG, "Неожиданная ошибка при startScan", e)
            ui { onLog?.invoke("Ошибка сканирования: ${e.message ?: "неизвестная ошибка"}") }
        }
    }

    fun stopScan() {
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        ui { onLog?.invoke("Поиск остановлен") }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION") // Подавляем предупреждение про connectGatt — это осознанно, API работает
    fun connect(device: BluetoothDevice) {
        val name = try {
            device.name
        } catch (_: SecurityException) {
            null
        }
        ui { onLog?.invoke("Подключение к ${name ?: device.address}...") }
        gatt?.close()
        // Правильный порядок аргументов: context, autoConnect, callback, transport, phy, handler
        gatt = device.connectGatt(
            context,
            false,
            callback,
            BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK,
            mainHandler
        )
    }

    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    ui { onLog?.invoke("Соединено, поиск сервисов...") }
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    ui { onLog?.invoke("Отключено (status=$status)") }
                    try {
                        g.close()
                    } catch (_: Exception) {
                    }
                    gatt = null
                    writeChar = null
                    ui { onConnected?.invoke(false) }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ui { onLog?.invoke("Ошибка discovery: код $status") }
                ui { onConnected?.invoke(false) }
                return
            }
            val svc = g.getService(Protocol.SERVICE_UUID)
            if (svc == null) {
                ui { onLog?.invoke("Сервис не найден! Проверьте UUID в скетче.") }
                ui { onConnected?.invoke(false) }
                return
            }
            val notify = svc.getCharacteristic(Protocol.TX_UUID)
            val write = svc.getCharacteristic(Protocol.RX_UUID)
            if (notify == null || write == null) {
                ui { onLog?.invoke("Характеристики не найдены! Проверьте TX/RX UUID в скетче.") }
                ui { onConnected?.invoke(false) }
                return
            }
            writeChar = write
            g.setCharacteristicNotification(notify, true)

            // Используем новое имя clientConfigDescriptorUuid вместо CCCD_UUID
            val cccd = notify.getDescriptor(clientConfigDescriptorUuid)
            if (cccd != null) {
                val res = g.writeDescriptor(
                    cccd,
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                )
                // Используем BluetoothStatusCodes.SUCCESS вместо GATT_SUCCESS
                if (res != BluetoothStatusCodes.SUCCESS) {
                    ui { onLog?.invoke("Не удалось подписаться на уведомления (код $res)") }
                }
            } else {
                ui { onLog?.invoke("CCCD-дескриптор не найден — уведомления могут не приходить") }
            }
            ui {
                onConnected?.invoke(true)
                onLog?.invoke("Готово. Приёмник на связи!")
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val text = String(value).trim()
            if (text.isNotEmpty()) ui { onLog?.invoke("<< $text") }
        }
    }

    fun send(cmd: String) {
        val c = writeChar ?: run {
            ui { onLog?.invoke("Нет связи. Сначала подключись.") }
            return
        }

        val result = gatt?.writeCharacteristic(
            c,
            (cmd + "\n").toByteArray(),
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        )

        if (result == null) {
            ui { onLog?.invoke("Нет подключения") }
            return
        }

        when (result) {
            BluetoothStatusCodes.SUCCESS -> ui { onLog?.invoke(">> $cmd (отправлено)") }
            else -> ui { onLog?.invoke("Ошибка записи: код $result") }
        }
    }
}
