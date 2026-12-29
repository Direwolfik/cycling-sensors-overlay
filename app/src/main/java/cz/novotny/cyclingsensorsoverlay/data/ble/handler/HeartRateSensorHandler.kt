package cz.novotny.cyclingsensorsoverlay.data.ble.handler

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.BleGattUtils.isGenericService
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.BleGattUtils.isNotifyOrIndicate
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.BleGattUtils.uuidMatches
import cz.novotny.cyclingsensorsoverlay.data.ble.parser.HeartRateParser
import cz.novotny.cyclingsensorsoverlay.domain.model.HeartRateData
import cz.novotny.cyclingsensorsoverlay.domain.model.SensorType
import cz.novotny.cyclingsensorsoverlay.util.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Sensor handler for Heart Rate Monitors (GATT Service 0x180D).
 * Manages characteristic resolution, CCCD notifications, and parsing heart rate BPM.
 */
class HeartRateSensorHandler(
    private val parser: HeartRateParser = HeartRateParser()
) : SensorHandler<HeartRateData> {

    override val sensorType: SensorType = SensorType.HEART_RATE

    private val _dataStream = MutableStateFlow<HeartRateData?>(null)
    override val dataStream: StateFlow<HeartRateData?> = _dataStream.asStateFlow()

    private var hasLoggedFirstPacket = false

    override fun findCharacteristic(services: List<BluetoothGattService>): BluetoothGattCharacteristic? {
        val standardService = services.firstOrNull { uuidMatches(it.uuid, "180d") }
        if (standardService != null) {
            val char = standardService.characteristics.firstOrNull { uuidMatches(it.uuid, "2a37") }
            if (char != null && isNotifyOrIndicate(char)) return char
            val fallbackChar = standardService.characteristics.firstOrNull { isNotifyOrIndicate(it) }
            if (fallbackChar != null) return fallbackChar
        }

        for (service in services) {
            val char = service.characteristics.firstOrNull { uuidMatches(it.uuid, "2a37") && isNotifyOrIndicate(it) }
            if (char != null) return char
        }

        for (service in services) {
            if (isGenericService(service.uuid)) continue
            val char = service.characteristics.firstOrNull { isNotifyOrIndicate(it) }
            if (char != null) return char
        }

        for (service in services) {
            val char = service.characteristics.firstOrNull { isNotifyOrIndicate(it) }
            if (char != null) return char
        }

        return null
    }

    override fun setupGatt(
        gatt: BluetoothGatt,
        primaryChar: BluetoothGattCharacteristic,
        gattHelper: GattOperationHelper
    ) {
        gattHelper.setNotification(gatt, primaryChar, true)
        gattHelper.queueCccdWrite(gatt, primaryChar)
    }

    override fun onDataReceived(characteristic: BluetoothGattCharacteristic, data: ByteArray) {
        parser.parse(data)?.let { parsed ->
            if (!hasLoggedFirstPacket) {
                hasLoggedFirstPacket = true
                AppLogger.i(TAG, "First HeartRate packet received! BPM=${parsed.bpm}")
                AppLogger.logEvent("hr_first_packet_received") {
                    putInt("bpm", parsed.bpm)
                }
            }
            _dataStream.value = parsed
        }
    }

    override fun onDisconnected() {
        hasLoggedFirstPacket = false
        _dataStream.value = null
        AppLogger.d(TAG, "HeartRateSensorHandler reset on disconnect")
    }

    companion object {
        private const val TAG = "HeartRateSensorHandler"
    }
}
