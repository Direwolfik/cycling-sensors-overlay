package cz.novotny.cyclingsensorsoverlay.data.ble.handler

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.BleGattUtils.isGenericService
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.BleGattUtils.isNotifyOrIndicate
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.BleGattUtils.isOtherSensorService
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.BleGattUtils.isSystemOrDfuService
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.BleGattUtils.isWritable
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.BleGattUtils.uuidMatches
import cz.novotny.cyclingsensorsoverlay.data.ble.parser.RadarParser
import cz.novotny.cyclingsensorsoverlay.domain.model.RadarData
import cz.novotny.cyclingsensorsoverlay.domain.model.RadarThreat
import cz.novotny.cyclingsensorsoverlay.domain.model.SensorType
import cz.novotny.cyclingsensorsoverlay.domain.model.ThreatLevel
import cz.novotny.cyclingsensorsoverlay.util.AppLogger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal data class GattCharSpec(
    val uuid: UUID,
    val isNotifyOrIndicate: Boolean,
    val isWritable: Boolean
)

internal data class GattServiceSpec(
    val uuid: UUID,
    val characteristics: List<GattCharSpec>
)

/**
 * Sensor handler for Cycling Rear Radars (GATT Service 0x183C, Garmin Varia 0x6A4E3200, and vendor custom protocols).
 * Manages characteristic resolution, multi-service notify/write activation sequences,
 * raw payload parsing, synthetic radar threat simulation, and stale threat watchdog timeouts.
 */
class RadarSensorHandler(
    private val scope: CoroutineScope,
    private val parser: RadarParser = RadarParser()
) : SensorHandler<RadarData> {

    override val sensorType: SensorType = SensorType.RADAR

    private val _dataStream = MutableStateFlow<RadarData?>(null)
    override val dataStream: StateFlow<RadarData?> = _dataStream.asStateFlow()

    private val _isRadarSimulated = MutableStateFlow(false)
    val isRadarSimulated: StateFlow<Boolean> = _isRadarSimulated.asStateFlow()

    private var simulationJob: Job? = null
    private var radarWatchdogJob: Job? = null
    private var fallbackWakeupJob: Job? = null
    private var radarWatchdogTimeoutCount = 0
    private var hasLoggedFirstRadarPacket = false

    fun setRadarSimulationEnabled(enabled: Boolean) {
        _isRadarSimulated.value = enabled
        AppLogger.i(TAG, "Radar simulation enabled set to: $enabled")
        AppLogger.setCustomKey("radar_simulation_enabled", enabled)

        simulationJob?.cancel()
        if (enabled) {
            simulationJob = scope.launch {
                var v1Dist = 145f
                var v2Dist = 95f
                val v1Speed = 72f
                val v2Speed = 42f

                while (isActive) {
                    delay(150L)

                    v1Dist -= (v1Speed / 3.6f) * 0.15f
                    if (v1Dist <= 0f) v1Dist = 150f

                    v2Dist -= (v2Speed / 3.6f) * 0.15f
                    if (v2Dist <= 0f) v2Dist = 150f

                    val threats = mutableListOf<RadarThreat>()
                    if (v1Dist in 0f..150f) {
                        threats.add(
                            RadarThreat(
                                id = 1,
                                threatLevel = ThreatLevel.HIGH_SPEED,
                                distanceMeters = v1Dist,
                                speedKmH = v1Speed
                            )
                        )
                    }
                    if (v2Dist in 0f..150f) {
                        threats.add(
                            RadarThreat(
                                id = 2,
                                threatLevel = ThreatLevel.APPROACHING,
                                distanceMeters = v2Dist,
                                speedKmH = v2Speed
                            )
                        )
                    }

                    _dataStream.value = RadarData(
                        threats = threats.sortedBy { it.distanceMeters }
                    )
                }
            }
        } else {
            simulationJob = null
            _dataStream.value = null
        }
    }

    override fun findCharacteristic(services: List<BluetoothGattService>): BluetoothGattCharacteristic? {
        // 1. Genuine Garmin Varia Radar Service (0x6A4E3200)
        val variaService = services.firstOrNull { uuidMatches(it.uuid, "6a4e3200") }
        if (variaService != null) {
            val char = variaService.characteristics.firstOrNull {
                (uuidMatches(it.uuid, "6a4e3203") || uuidMatches(it.uuid, "6a4e3204")) &&
                        isNotifyOrIndicate(it)
            }
            if (char != null) {
                AppLogger.i(TAG, "Found Garmin Varia radar characteristic ${char.uuid} in service ${variaService.uuid}")
                return char
            }
            val fallbackChar = variaService.characteristics.firstOrNull { isNotifyOrIndicate(it) }
            if (fallbackChar != null) return fallbackChar
        }

        // 2. Standard Cycling Radar Service (0x183C)
        val standardService = services.firstOrNull { uuidMatches(it.uuid, "183c") }
        if (standardService != null) {
            val char = standardService.characteristics.firstOrNull { uuidMatches(it.uuid, "2b18") && isNotifyOrIndicate(it) }
            if (char != null) return char
            val fallbackChar = standardService.characteristics.firstOrNull { isNotifyOrIndicate(it) }
            if (fallbackChar != null) return fallbackChar
        }

        // 3. Coospo TR70 Proprietary Radar Service (0xFDB0 -> 0xFDB1)
        val coospoService = services.firstOrNull { uuidMatches(it.uuid, "fdb0") }
        if (coospoService != null) {
            val char = coospoService.characteristics.firstOrNull {
                uuidMatches(it.uuid, "fdb1") && isNotifyOrIndicate(it)
            }
            if (char != null) {
                AppLogger.i(TAG, "Found Coospo TR70 radar characteristic ${char.uuid} in service ${coospoService.uuid}")
                return char
            }
            val fallbackChar = coospoService.characteristics.firstOrNull { isNotifyOrIndicate(it) }
            if (fallbackChar != null) return fallbackChar
        }

        // 4. Nordic UART Service (0x6E400001 - Magene L508, Bryton Gardia, etc.)
        val nusService = services.firstOrNull { uuidMatches(it.uuid, "6e400001") }
        if (nusService != null) {
            val char = nusService.characteristics.firstOrNull {
                (uuidMatches(it.uuid, "6e400003") || uuidMatches(it.uuid, "6e400002") || uuidMatches(it.uuid, "2b18")) &&
                        isNotifyOrIndicate(it)
            }
            if (char != null) return char
            val fallbackChar = nusService.characteristics.firstOrNull { isNotifyOrIndicate(it) }
            if (fallbackChar != null) return fallbackChar
        }

        // 5. Any characteristic matching known radar UUIDs across any discovered service
        for (service in services) {
            val char = service.characteristics.firstOrNull {
                (uuidMatches(it.uuid, "6a4e3203") || uuidMatches(it.uuid, "6a4e3204") ||
                        uuidMatches(it.uuid, "2b18") || uuidMatches(it.uuid, "fdb1") ||
                        uuidMatches(it.uuid, "6e400003") || uuidMatches(it.uuid, "6e400002")) &&
                        isNotifyOrIndicate(it)
            }
            if (char != null) return char
        }

        // 6. Fallback non-system/non-DFU/non-other-sensor notify characteristic
        for (service in services) {
            if (isSystemOrDfuService(service.uuid) || isOtherSensorService(service.uuid)) continue
            val char = service.characteristics.firstOrNull { isNotifyOrIndicate(it) }
            if (char != null) return char
        }

        // 7. Fallback non-generic notify characteristic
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
        val charsByUuid = mutableMapOf<UUID, BluetoothGattCharacteristic>()
        charsByUuid[primaryChar.uuid] = primaryChar
        val serviceSpecs = gatt.services.map { service ->
            val charSpecs = service.characteristics.map { c ->
                charsByUuid[c.uuid] = c
                GattCharSpec(
                    uuid = c.uuid,
                    isNotifyOrIndicate = isNotifyOrIndicate(c),
                    isWritable = isWritable(c)
                )
            }
            GattServiceSpec(uuid = service.uuid, characteristics = charSpecs)
        }

        setupGattSpecs(
            services = serviceSpecs,
            primaryCharUuid = primaryChar.uuid,
            onSubscribe = { uuid ->
                val char = charsByUuid[uuid] ?: return@setupGattSpecs
                val setOk = gattHelper.setNotification(gatt, char, true)
                if (uuid == primaryChar.uuid) {
                    AppLogger.i(TAG, "Radar setNotification on primary char $uuid -> $setOk")
                } else {
                    AppLogger.d(TAG, "Radar secondary setNotification on $uuid -> $setOk")
                }
                gattHelper.queueCccdWrite(gatt, char)
            },
            onWrite = { uuid, value ->
                val char = charsByUuid[uuid] ?: return@setupGattSpecs
                gattHelper.queueCharacteristicWrite(gatt, char, value)
            }
        )
    }

    internal fun setupGattSpecs(
        services: List<GattServiceSpec>,
        primaryCharUuid: UUID,
        onSubscribe: (UUID) -> Unit,
        onWrite: (UUID, ByteArray) -> Unit
    ) {
        val notifyChars = mutableListOf<String>()
        val writeChars = mutableListOf<String>()
        val coospoControlChars = mutableListOf<UUID>()

        // 1. Subscribe to primary radar characteristic first
        notifyChars.add(primaryCharUuid.toString())
        onSubscribe(primaryCharUuid)

        // 2. Subscribe to secondary notify/indicate characteristics in non-system/non-DFU/non-other-sensor services
        for (service in services) {
            if (isSystemOrDfuService(service.uuid) || isOtherSensorService(service.uuid)) continue
            for (c in service.characteristics) {
                if (c.uuid != primaryCharUuid && c.isNotifyOrIndicate) {
                    notifyChars.add(c.uuid.toString())
                    onSubscribe(c.uuid)
                }
            }
        }

        // 3. Handle vendor control characteristics selectively without corrupting Coospo/DFU/Power state
        for (service in services) {
            if (isSystemOrDfuService(service.uuid) || isOtherSensorService(service.uuid)) continue
            for (c in service.characteristics) {
                if (!c.isWritable) continue
                writeChars.add(c.uuid.toString())
                when {
                    // Explicit Garmin Varia Control characteristic: send [0x01, 0x01] enable only (never [0x00])
                    uuidMatches(c.uuid, "6a4e3202") || uuidMatches(c.uuid, "6a4e3201") -> {
                        AppLogger.i(TAG, "Sending Garmin Varia activation [0x01, 0x01] to ${c.uuid}")
                        onWrite(c.uuid, byteArrayOf(0x01, 0x01))
                    }
                    // Coospo TR70 write control characteristic (0xFDB2): only send valid 0xC8 frames if silent
                    uuidMatches(c.uuid, "fdb2") -> {
                        coospoControlChars.add(c.uuid)
                    }
                }
            }
        }

        // If Coospo control characteristics are present and no radar packet arrives within 1.5s,
        // send valid 0xC8-framed Coospo status/wake-up query frames with sum-mod-256 checksums.
        fallbackWakeupJob?.cancel()
        if (coospoControlChars.isNotEmpty()) {
            fallbackWakeupJob = scope.launch {
                delay(1500L)
                if (!hasLoggedFirstRadarPacket) {
                    for (uuid in coospoControlChars) {
                        AppLogger.i(TAG, "No Coospo packet after 1.5s; sending 0xC8 query frame to $uuid")
                        // [0xC8, len=0x04, cmd=0x03 (status query), checksum=0xCF]
                        onWrite(
                            uuid,
                            byteArrayOf(0xC8.toByte(), 0x04, 0x03, 0xCF.toByte())
                        )
                        // [0xC8, len=0x05, cmd=0x02 (radar stream enable), 0x01, checksum=0xD0]
                        onWrite(
                            uuid,
                            byteArrayOf(0xC8.toByte(), 0x05, 0x02, 0x01, 0xD0.toByte())
                        )
                    }
                }
            }
        }

        AppLogger.logEvent("radar_characteristics_found") {
            putString("notify_chars", notifyChars.joinToString(","))
            putString("write_chars", writeChars.joinToString(","))
        }
        AppLogger.setCustomKey("radar_notify_chars", notifyChars.joinToString(","))
        AppLogger.setCustomKey("radar_write_chars", writeChars.joinToString(","))
    }

    override fun onDataReceived(characteristic: BluetoothGattCharacteristic, data: ByteArray) {
        // Ignore standard Battery Level (0x2A19) notifications so a 1-byte battery reading is never parsed as radar clear
        val charUuid = runCatching { characteristic.uuid }.getOrNull()
        if (charUuid != null && uuidMatches(charUuid, "2a19")) return

        if (!hasLoggedFirstRadarPacket) {
            hasLoggedFirstRadarPacket = true
            fallbackWakeupJob?.cancel()
            fallbackWakeupJob = null
            val hexString = data.joinToString(" ") { "%02X".format(it) }
            AppLogger.i(TAG, "First Radar packet received! Hex: [$hexString]")
            AppLogger.logEvent("radar_first_packet_received") {
                putString("hex_payload", hexString)
                putInt("length", data.size)
            }
        }
        parser.parse(data)?.let { parsed ->
            resetRadarWatchdog()
            _dataStream.value = parsed
        }
    }

    private fun resetRadarWatchdog() {
        radarWatchdogJob?.cancel()
        radarWatchdogJob = scope.launch {
            delay(3500L)
            if (_dataStream.value?.threats?.isNotEmpty() == true) {
                radarWatchdogTimeoutCount++
                AppLogger.w(TAG, "Radar watchdog timeout (3.5s). Clearing stale radar threats.")
                AppLogger.setCustomKey("radar_watchdog_timeout_count", radarWatchdogTimeoutCount)
                AppLogger.logEvent("radar_watchdog_timeout") {
                    putInt("timeout_count", radarWatchdogTimeoutCount)
                }
                _dataStream.value = RadarData(
                    threats = emptyList(),
                    timestamp = System.currentTimeMillis()
                )
            }
        }
    }

    override fun onDisconnected() {
        radarWatchdogJob?.cancel()
        fallbackWakeupJob?.cancel()
        fallbackWakeupJob = null
        simulationJob?.cancel()
        _dataStream.value = null
        hasLoggedFirstRadarPacket = false
        AppLogger.d(TAG, "RadarSensorHandler reset on disconnect")
    }

    companion object {
        private const val TAG = "RadarSensorHandler"
    }
}
