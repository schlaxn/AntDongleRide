package app.antlogger

import android.bluetooth.BluetoothGattService
import android.content.Context
import android.os.Handler
import java.util.UUID

/**
 * What the phone poses as over Bluetooth (rower and simulation only). Rower profile: an FTMS rower and next to it a
 * Cycling Power sensor, both with the measured values. Bike profile: only the Cycling Power sensor, with the values
 * of [BikePose].
 */
class Broadcaster(private val ctx: Context, val bike: Boolean, private val main: Handler) {
    private val rower: SensorPeripheral? = if (bike) null else rowerPeripheral()
    private val power: SensorPeripheral = powerPeripheral()
    private val pose = BikePose()
    private var tick = 0

    /** What went out last, for the screen. */
    var sent = ""
        private set

    val status: String get() = listOfNotNull(rower, power).joinToString("  |  ") { it.summary }

    fun start() {
        rower?.start()
        power.start()
    }

    fun stop() {
        rower?.stop()
        power.stop()
    }

    /** Called every tick (4 Hz) with the measured values: Cycling Power every time, Rower Data once a second. */
    fun send(real: RowSnapshot, speedFactor: Double, cadenceFactor: Double, fillLitres: Double, dtMs: Double) {
        if (bike) {
            val v = pose.advance(real, speedFactor, cadenceFactor, fillLitres, dtMs)
            power.send(Ble.cpsMeasurement(v.powerW, v.crankRevs, v.crankTicks))
            sent = "as a bike: ${v.powerW} W, %.0f rpm".format(v.cadence)
        } else {
            if (tick % 4 == 0) rower?.send(Ble.rowerData(real))
            power.send(Ble.cpsMeasurement(real.powerW, real.strokeCount, real.crankTicks))
            sent = "as a rower: ${real.powerW} W, %.1f spm".format(real.strokeRateSpm)
        }
        tick++
    }

    private fun rowerPeripheral(): SensorPeripheral {
        val dis = deviceInfo("Rower")
        return SensorPeripheral(
            ctx, "Rower", listOf(ftmsService(), dis.first), Uuids.ROWER_DATA,
            mapOf(Uuids.FTMS_FEATURE to Ble.ftmsFeature()) + dis.second, main,
            // FTMS service data: flags (machine available) + machine type, little endian (rower = bit 4 = 0x0010)
            advertisedData = byteArrayOf(0x01, 0x10, 0x00),
        ) {}
    }

    private fun powerPeripheral(): SensorPeripheral {
        val dis = deviceInfo(if (bike) "Bike sensor" else "Power sensor")
        return SensorPeripheral(
            ctx, "Power", listOf(powerService(), dis.first), Uuids.CPS_MEASUREMENT,
            mapOf(Uuids.CPS_FEATURE to Ble.cpsFeature(), Uuids.SENSOR_LOCATION to Ble.sensorLocation()) + dis.second, main,
        ) {}
    }

    /** Device Information (0x180A): manufacturer, model and firmware text that apps show or check. */
    private fun deviceInfo(model: String): Pair<BluetoothGattService, Map<UUID, ByteArray>> {
        val s = BluetoothGattService(Uuids.DEVICE_INFO, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        s.addCharacteristic(readChar(Uuids.MANUFACTURER))
        s.addCharacteristic(readChar(Uuids.MODEL))
        s.addCharacteristic(readChar(Uuids.FIRMWARE))
        return s to mapOf(
            Uuids.MANUFACTURER to Ble.text("MyTraining"),
            Uuids.MODEL to Ble.text(model),
            Uuids.FIRMWARE to Ble.text("0.6"),
        )
    }

    private fun ftmsService(): BluetoothGattService {
        val s = BluetoothGattService(Uuids.FTMS, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        s.addCharacteristic(notifyChar(Uuids.ROWER_DATA, false))
        s.addCharacteristic(readChar(Uuids.FTMS_FEATURE))
        s.addCharacteristic(controlPointChar(false))
        s.addCharacteristic(notifyChar(Uuids.FTMS_STATUS, false))   // spec: mandatory when the control point exists
        return s
    }

    private fun powerService(): BluetoothGattService {
        val s = BluetoothGattService(Uuids.CYCLING_POWER, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        s.addCharacteristic(notifyChar(Uuids.CPS_MEASUREMENT, false))
        s.addCharacteristic(readChar(Uuids.CPS_FEATURE))
        s.addCharacteristic(readChar(Uuids.SENSOR_LOCATION))
        return s
    }
}
