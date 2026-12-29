package cz.novotny.cyclingsensorsoverlay

import cz.novotny.cyclingsensorsoverlay.data.ble.handler.GattCharSpec
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.GattServiceSpec
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.HeartRateSensorHandler
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.PowerSensorHandler
import cz.novotny.cyclingsensorsoverlay.data.ble.handler.RadarSensorHandler
import cz.novotny.cyclingsensorsoverlay.domain.model.SensorType
import cz.novotny.cyclingsensorsoverlay.domain.model.ThreatLevel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class BleSensorHandlersTest {

    @Test
    fun powerSensorHandler_processesDataAndResetsOnDisconnect() {
        val handler = PowerSensorHandler()
        assertEquals(SensorType.POWER, handler.sensorType)
        assertNull(handler.dataStream.value)

        val packet = byteArrayOf(
            0x20.toByte(), 0x00.toByte(),
            0xFA.toByte(), 0x00.toByte(),
            100.toByte(), 0x00.toByte(),
            0x00.toByte(), 0x04.toByte()
        )

        handler.onDataReceived(mockChar(), packet)
        assertNotNull(handler.dataStream.value)
        assertEquals(250, handler.dataStream.value?.instantaneousPower)

        handler.onDisconnected()
        assertNull(handler.dataStream.value)
    }

    @Test
    fun heartRateSensorHandler_processesDataAndResetsOnDisconnect() {
        val handler = HeartRateSensorHandler()
        assertEquals(SensorType.HEART_RATE, handler.sensorType)
        assertNull(handler.dataStream.value)

        val packet = byteArrayOf(0x00, 150.toByte())
        handler.onDataReceived(mockChar(), packet)
        assertNotNull(handler.dataStream.value)
        assertEquals(150, handler.dataStream.value?.bpm)

        handler.onDisconnected()
        assertNull(handler.dataStream.value)
    }

    @Test
    fun radarSensorHandler_processesDataAndSimulation() = runTest {
        val handler = RadarSensorHandler(scope = this)
        assertEquals(SensorType.RADAR, handler.sensorType)
        assertFalse(handler.isRadarSimulated.value)

        val payload = byteArrayOf(
            0x01.toByte(),
            0x02.toByte(),
            30.toByte(),
            10.toByte()
        )

        handler.onDataReceived(mockChar(), payload)
        assertNotNull(handler.dataStream.value)
        assertEquals(1, handler.dataStream.value?.threats?.size)
        assertEquals(ThreatLevel.HIGH_SPEED, handler.dataStream.value?.threats?.first()?.threatLevel)

        handler.onDisconnected()
        assertNull(handler.dataStream.value)

        handler.setRadarSimulationEnabled(true)
        assertTrue(handler.isRadarSimulated.value)

        testScheduler.advanceTimeBy(200L)
        assertNotNull(handler.dataStream.value)
        assertTrue(handler.dataStream.value?.threats?.isNotEmpty() == true)

        handler.setRadarSimulationEnabled(false)
        assertFalse(handler.isRadarSimulated.value)
        assertNull(handler.dataStream.value)
    }

    @Test
    fun radarSensorHandler_ignoresCoospoStatusPacketAndPreservesActiveThreats() = runTest {
        val handler = RadarSensorHandler(scope = this)
        val char = mockChar()

        // 1. Receive active radar target packet (C8 12 24 ...)
        val targetPacket = "C8 12 24 01 00 00 00 00 00 07 00 00 00 01 00 00 00 07"
            .split(" ").map { it.toInt(16).toByte() }.toByteArray()
        handler.onDataReceived(char, targetPacket)
        assertEquals(1, handler.dataStream.value?.threats?.size)
        assertEquals(21.875f, handler.dataStream.value?.threats?.first()?.distanceMeters ?: 0f, 0.01f)

        // 2. Receive interleaved Coospo 0x03 status packet -> must NOT clear active threat
        val statusPacket = "C8 08 03 02 45 55 0B 7A"
            .split(" ").map { it.toInt(16).toByte() }.toByteArray()
        handler.onDataReceived(char, statusPacket)
        assertEquals(1, handler.dataStream.value?.threats?.size)
        assertEquals(21.875f, handler.dataStream.value?.threats?.first()?.distanceMeters ?: 0f, 0.01f)

        // 3. Receive Coospo 0x24 empty-road clear packet -> must clear threats
        val clearPacket = "C8 12 24 00 00 00 00 00 00 00 00 00 00 00 00 00 00 FE"
            .split(" ").map { it.toInt(16).toByte() }.toByteArray()
        handler.onDataReceived(char, clearPacket)
        assertTrue(handler.dataStream.value?.threats?.isEmpty() == true)

        handler.onDisconnected()
    }

    @Test
    fun radarSensorHandler_coospoTr70_skipsBatteryAndRawWrites_sendsC8WakeupAfterTimeout() = runTest {
        val handler = RadarSensorHandler(scope = this)
        val batteryChar = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        val fd09 = UUID.fromString("0000fd09-0000-1000-8000-00805f9b34fb")
        val fd0a = UUID.fromString("0000fd0a-0000-1000-8000-00805f9b34fb")
        val fd29 = UUID.fromString("0000fd29-0000-1000-8000-00805f9b34fb")
        val fd2a = UUID.fromString("0000fd2a-0000-1000-8000-00805f9b34fb")
        val fdb1 = UUID.fromString("0000fdb1-0000-1000-8000-00805f9b34fb")
        val fdb2 = UUID.fromString("0000fdb2-0000-1000-8000-00805f9b34fb")

        val services = listOf(
            GattServiceSpec(UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"), emptyList()),
            GattServiceSpec(UUID.fromString("00001801-0000-1000-8000-00805f9b34fb"), emptyList()),
            GattServiceSpec(
                UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"),
                listOf(GattCharSpec(batteryChar, isNotifyOrIndicate = true, isWritable = false))
            ),
            GattServiceSpec(UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb"), emptyList()),
            GattServiceSpec(
                UUID.fromString("0000fd00-0000-1000-8000-00805f9b34fb"),
                listOf(
                    GattCharSpec(fd09, isNotifyOrIndicate = true, isWritable = false),
                    GattCharSpec(fd0a, isNotifyOrIndicate = false, isWritable = true),
                    GattCharSpec(fd29, isNotifyOrIndicate = true, isWritable = false),
                    GattCharSpec(fd2a, isNotifyOrIndicate = false, isWritable = true)
                )
            ),
            GattServiceSpec(
                UUID.fromString("0000fdb0-0000-1000-8000-00805f9b34fb"),
                listOf(
                    GattCharSpec(fdb1, isNotifyOrIndicate = true, isWritable = false),
                    GattCharSpec(fdb2, isNotifyOrIndicate = false, isWritable = true)
                )
            )
        )

        val subscribed = mutableListOf<UUID>()
        val writes = mutableListOf<Pair<UUID, String>>()

        handler.setupGattSpecs(
            services = services,
            primaryCharUuid = fdb1,
            onSubscribe = { subscribed.add(it) },
            onWrite = { uuid, bytes ->
                writes.add(uuid to bytes.joinToString(" ") { "%02X".format(it) })
            }
        )

        assertEquals(listOf(fdb1, fd09, fd29), subscribed)
        assertFalse(batteryChar in subscribed)
        assertTrue("No raw writes should be sent immediately", writes.isEmpty())

        testScheduler.advanceTimeBy(1600L)
        assertEquals(2, writes.size)
        assertEquals(fdb2 to "C8 04 03 CF", writes[0])
        assertEquals(fdb2 to "C8 05 02 01 D0", writes[1])

        handler.onDisconnected()
    }

    @Test
    fun radarSensorHandler_coospoTr70_cancelsWakeupWhenPacketArrives() = runTest {
        val handler = RadarSensorHandler(scope = this)
        val fdb1 = UUID.fromString("0000fdb1-0000-1000-8000-00805f9b34fb")
        val fdb2 = UUID.fromString("0000fdb2-0000-1000-8000-00805f9b34fb")

        val services = listOf(
            GattServiceSpec(
                UUID.fromString("0000fdb0-0000-1000-8000-00805f9b34fb"),
                listOf(
                    GattCharSpec(fdb1, isNotifyOrIndicate = true, isWritable = false),
                    GattCharSpec(fdb2, isNotifyOrIndicate = false, isWritable = true)
                )
            )
        )

        val writes = mutableListOf<Pair<UUID, String>>()
        handler.setupGattSpecs(
            services = services,
            primaryCharUuid = fdb1,
            onSubscribe = {},
            onWrite = { uuid, bytes ->
                writes.add(uuid to bytes.joinToString(" ") { "%02X".format(it) })
            }
        )

        testScheduler.advanceTimeBy(500L)
        val clearPacket = "C8 12 24 00 00 00 00 00 00 00 00 00 00 00 00 00 00 FE"
            .split(" ").map { it.toInt(16).toByte() }.toByteArray()
        handler.onDataReceived(mockChar(), clearPacket)

        testScheduler.advanceTimeBy(2000L)
        assertTrue("Wakeup frames must not be sent after a packet arrives", writes.isEmpty())

        handler.onDisconnected()
    }

    @Test
    fun radarSensorHandler_ignoresPowerAndDfuServices() = runTest {
        val handler = RadarSensorHandler(scope = this)
        val powerMeas = UUID.fromString("00002a63-0000-1000-8000-00805f9b34fb")
        val powerCtrl = UUID.fromString("00002a66-0000-1000-8000-00805f9b34fb")
        val dfuChar = UUID.fromString("8ec90003-f315-4f60-9fb8-838830daea50")
        val nusTx = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val nusRx = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")

        val services = listOf(
            GattServiceSpec(
                UUID.fromString("00001818-0000-1000-8000-00805f9b34fb"),
                listOf(
                    GattCharSpec(powerMeas, isNotifyOrIndicate = true, isWritable = false),
                    GattCharSpec(powerCtrl, isNotifyOrIndicate = false, isWritable = true)
                )
            ),
            GattServiceSpec(
                UUID.fromString("0000fe59-0000-1000-8000-00805f9b34fb"),
                listOf(GattCharSpec(dfuChar, isNotifyOrIndicate = true, isWritable = true))
            ),
            GattServiceSpec(
                UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"),
                listOf(
                    GattCharSpec(nusTx, isNotifyOrIndicate = true, isWritable = false),
                    GattCharSpec(nusRx, isNotifyOrIndicate = false, isWritable = true)
                )
            )
        )

        val subscribed = mutableListOf<UUID>()
        val writes = mutableListOf<Pair<UUID, String>>()

        handler.setupGattSpecs(
            services = services,
            primaryCharUuid = nusTx,
            onSubscribe = { subscribed.add(it) },
            onWrite = { uuid, bytes ->
                writes.add(uuid to bytes.joinToString(" ") { "%02X".format(it) })
            }
        )

        assertEquals(listOf(nusTx), subscribed)
        assertFalse(powerMeas in subscribed)
        assertFalse(dfuChar in subscribed)
        assertTrue(writes.isEmpty())

        handler.onDisconnected()
    }

    @Test
    fun radarSensorHandler_garminVaria_sendsOnlyEnableCommand() = runTest {
        val handler = RadarSensorHandler(scope = this)
        val variaData = UUID.fromString("6a4e3203-667b-11e3-949a-0800200c9a66")
        val variaCtrl = UUID.fromString("6a4e3202-667b-11e3-949a-0800200c9a66")

        val services = listOf(
            GattServiceSpec(
                UUID.fromString("6a4e3200-667b-11e3-949a-0800200c9a66"),
                listOf(
                    GattCharSpec(variaData, isNotifyOrIndicate = true, isWritable = false),
                    GattCharSpec(variaCtrl, isNotifyOrIndicate = false, isWritable = true)
                )
            )
        )

        val subscribed = mutableListOf<UUID>()
        val writes = mutableListOf<Pair<UUID, String>>()

        handler.setupGattSpecs(
            services = services,
            primaryCharUuid = variaData,
            onSubscribe = { subscribed.add(it) },
            onWrite = { uuid, bytes ->
                writes.add(uuid to bytes.joinToString(" ") { "%02X".format(it) })
            }
        )

        assertEquals(listOf(variaData), subscribed)
        assertEquals(listOf(variaCtrl to "01 01"), writes)

        handler.onDisconnected()
    }

    private fun mockChar(): android.bluetooth.BluetoothGattCharacteristic {
        return android.bluetooth.BluetoothGattCharacteristic(
            java.util.UUID.randomUUID(),
            0,
            0
        )
    }
}
