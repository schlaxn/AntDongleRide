package app.sensorsim

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.Handler
import android.util.Log
import android.os.ParcelUuid
import java.util.UUID

private const val TAG = "SensorSim"

/** A characteristic the phone notifies, with its client configuration descriptor (CCCD). */
fun notifyChar(uuid: UUID, secure: Boolean) = BluetoothGattCharacteristic(uuid, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
    // secure: turning notifications on needs an encrypted (paired) link; Android starts pairing when the client tries it.
    addDescriptor(BluetoothGattDescriptor(Uuids.CCCD,
        if (secure) BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
        else BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
}

/** FTMS control point: written by the client, answered by an indication. */
fun controlPointChar(secure: Boolean) = BluetoothGattCharacteristic(
    Uuids.FTMS_CONTROL_POINT,
    BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE,
    if (secure) BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED else BluetoothGattCharacteristic.PERMISSION_WRITE,
).apply {
    addDescriptor(BluetoothGattDescriptor(Uuids.CCCD,
        if (secure) BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
        else BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
}

/** A read-only characteristic; [secure] = reading needs an encrypted (paired) link. */
fun readChar(uuid: UUID, secure: Boolean = false) =
    BluetoothGattCharacteristic(uuid, BluetoothGattCharacteristic.PROPERTY_READ,
        if (secure) BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED else BluetoothGattCharacteristic.PERMISSION_READ)

/**
 * One Bluetooth LE peripheral: a GATT server with the given services and a connectable advertisement. Here it is
 * the rower (FTMS + Device Information). Everything runs on the main thread (callbacks are posted there).
 */
class SensorPeripheral(
    private val ctx: Context,
    val label: String,
    private val services: List<BluetoothGattService>,  // the measurement service first, then Device Information
    private val notifyUuid: UUID,
    private val values: Map<UUID, ByteArray>,
    private val main: Handler,
    private val advertisedData: ByteArray? = null,  // service data put into the advertisement (FTMS needs it)
    private val onChange: () -> Unit,
) {
    private val service: BluetoothGattService get() = services.first()
    private val pending = ArrayDeque<BluetoothGattService>()

    var state = "Off"
        private set
    val failed: Boolean get() = state.startsWith("Failed")

    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advCallback: AdvertisingSetCallback? = null  // of the current advertising set
    private var advertising = false
    private var starting = false
    private val connected = LinkedHashSet<BluetoothDevice>()
    private var setUsed = false  // a device has connected through the current advertising set
    private val subscribed = LinkedHashSet<BluetoothDevice>()
    private val cpSubscribed = LinkedHashSet<BluetoothDevice>()  // control point indications (FTMS)
    private val statusSubscribed = LinkedHashSet<BluetoothDevice>()  // Fitness Machine Status notifications (FTMS)

    /** The subscriber set of a characteristic: the data, the control point or the status. */
    private fun subscribersOf(uuid: UUID): LinkedHashSet<BluetoothDevice> = when (uuid) {
        notifyUuid -> subscribed
        Uuids.FTMS_STATUS -> statusSubscribed
        else -> cpSubscribed
    }

    val summary: String
        get() = buildString {
            append("$label: $state")
            if (connected.isNotEmpty()) append(", ${connected.size} connected")
            if (subscribed.isNotEmpty()) append(", ${subscribed.size} subscribed")
        }

    fun start() {
        val mgr = ctx.getSystemService(BluetoothManager::class.java)
        val adapter = mgr?.adapter
        if (mgr == null || adapter == null || !adapter.isEnabled) { fail("Bluetooth is off"); return }
        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) { fail("no BLE advertising on this phone"); return }
        server = mgr.openGattServer(ctx, callback)
        if (server == null) { fail("cannot open GATT server"); return }
        state = "Adding services"
        pending.clear()
        pending.addAll(services)
        addNext()
    }

    /** Services are added one at a time; each onServiceAdded adds the next, and the last one starts advertising. */
    private fun addNext() {
        val s = pending.removeFirstOrNull()
        if (s == null) { startAdvertising(); return }
        if (server?.addService(s) != true) fail("addService failed")
    }

    fun stop() {
        try {
            stopAdvertising()
            server?.close()
        } catch (e: SecurityException) { /* permission gone: nothing more to do */ }
        server = null
        advertiser = null
        connected.clear()
        subscribed.clear()
        cpSubscribed.clear()
        statusSubscribed.clear()
        if (!failed) state = "Off"
    }

    private fun fail(msg: String) {
        state = "Failed: $msg"
        stop()
        onChange()
    }

    /** Notify every subscribed device with a new value. */
    fun send(value: ByteArray) {
        val s = server ?: return
        val c = service.getCharacteristic(notifyUuid) ?: return
        Log.i(TAG, "$label NOTIFY ${value.joinToString("") { "%02x".format(it) }} to ${subscribed.size} subscribers")
        for (d in subscribed.toList()) {
            try {
                if (Build.VERSION.SDK_INT >= 33) s.notifyCharacteristicChanged(d, c, false, value)
                else {
                    @Suppress("DEPRECATION")
                    c.value = value
                    @Suppress("DEPRECATION")
                    s.notifyCharacteristicChanged(d, c, false)
                }
            } catch (e: SecurityException) {
                fail("Bluetooth permission missing")
                return
            }
        }
    }

    /** FTMS control point: answers every write with an indication (0x80, op, result); start/stop also send a status. */
    private fun indicateControlPoint(device: BluetoothDevice, c: BluetoothGattCharacteristic, op: Byte) {
        val s = server ?: return
        val code = op.toInt() and 0xFF
        if (cpSubscribed.contains(device)) {
            val reply = Ble.controlPointReply(code)
            try {
                if (Build.VERSION.SDK_INT >= 33) s.notifyCharacteristicChanged(device, c, true, reply)
                else {
                    @Suppress("DEPRECATION")
                    c.value = reply
                    @Suppress("DEPRECATION")
                    s.notifyCharacteristicChanged(device, c, true)
                }
            } catch (e: SecurityException) {
                fail("Bluetooth permission missing")
                return
            }
        }
        // a start or stop the app accepted: tell the status subscribers (spec: Fitness Machine Status)
        val status = Ble.statusFor(code)
        if (status != null && Ble.controlPointReply(code)[2].toInt() == 0x01) notifyStatus(status)
    }

    /** Notify the Fitness Machine Status subscribers (0x2ADA). */
    private fun notifyStatus(value: ByteArray) {
        val s = server ?: return
        val c = service.getCharacteristic(Uuids.FTMS_STATUS) ?: return
        Log.i(TAG, "$label STATUS ${value.joinToString("") { "%02x".format(it) }} to ${statusSubscribed.size} subscribers")
        for (d in statusSubscribed.toList()) {
            try {
                if (Build.VERSION.SDK_INT >= 33) s.notifyCharacteristicChanged(d, c, false, value)
                else {
                    @Suppress("DEPRECATION")
                    c.value = value
                    @Suppress("DEPRECATION")
                    s.notifyCharacteristicChanged(d, c, false)
                }
            } catch (e: SecurityException) {
                fail("Bluetooth permission missing")
                return
            }
        }
    }

    private fun startAdvertising() {
        val adv = advertiser ?: return
        // An advertising set (legacy packets, so every scanner sees them) can be re-enabled after a connection and
        // keeps its random address; stopping and starting an advertisement gives a new address every time.
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
            .build()
        val dataBuilder = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(service.uuid))
        advertisedData?.let { dataBuilder.addServiceData(ParcelUuid(service.uuid), it) }
        val data = dataBuilder.build()
        val scan = AdvertiseData.Builder().setIncludeDeviceName(true).build()
        starting = true
        val cb = newAdvertisingCallback()
        advCallback = cb
        try {
            adv.startAdvertisingSet(params, data, scan, null, null, cb)
        } catch (e: SecurityException) {
            starting = false
            fail("Bluetooth permission missing")
        }
    }

    private fun stopAdvertising() {
        val cb = advCallback
        advCallback = null
        advertising = false
        starting = false
        setUsed = false
        if (cb != null) advertiser?.stopAdvertisingSet(cb)
    }

    /**
     * Advertise afresh, with a new address. Only after a device has connected through this set: seen on the A33, the
     * stack then keeps sending the set's packets, but a further connection to that address does not arrive. Never call
     * this for other links of the phone (an app connecting to a TV, say): each new address makes the sensor a scanner
     * has just found disappear.
     */
    private fun renewAdvertising() {
        try {
            stopAdvertising()
        } catch (e: SecurityException) { /* startAdvertising reports it */ }
        main.postDelayed({ if (server != null && !advertising && !starting) startAdvertising() }, 300)
    }

    /** One callback per advertising set; answers for a set that has been stopped since are ignored. */
    private fun newAdvertisingCallback() = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            Log.i(TAG, "$label advertising started status=$status")
            val cb: AdvertisingSetCallback = this
            main.post {
                if (server == null || advCallback !== cb) return@post
                starting = false
                if (status == ADVERTISE_SUCCESS) {
                    advertising = true
                    state = "Advertising"
                    onChange()
                } else fail("advertising error $status")
            }
        }

        // We never enable a set ourselves: the stack does it right after a device has connected through the set (the
        // connection ends the set). That tells such a connection apart from the phone's other links.
        override fun onAdvertisingEnabled(set: AdvertisingSet?, enable: Boolean, status: Int) {
            Log.i(TAG, "$label advertising enabled=$enable status=$status")
            val cb: AdvertisingSetCallback = this
            main.post { if (advCallback === cb && enable) setUsed = true }
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, s: BluetoothGattService) {
            Log.i(TAG, "$label serviceAdded ${s.uuid} status=$status")
            main.post {
                if (server == null) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) addNext() else fail("service add error $status")
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            Log.i(TAG, "$label connection ${device.address} status=$status newState=$newState")
            main.post {
                // Android reports links that already exist (e.g. the watch's Garmin Connect link) when a server starts,
                // before we advertise. They are not clients of this sensor, so only count connections once advertising.
                if (server == null || state != "Advertising") return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) connected.add(device)
                else {
                    connected.remove(device)
                    subscribed.remove(device)
                    cpSubscribed.remove(device)
                    statusSubscribed.remove(device)
                    if (setUsed) renewAdvertising()
                }
                onChange()
            }
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, c: BluetoothGattCharacteristic) {
            Log.i(TAG, "$label READ ${c.uuid} from ${device.address} offset=$offset known=${values.containsKey(c.uuid)}")
            main.post {
                val v = values[c.uuid]
                if (v == null) server?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, 0, null)
                else server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, v.copyOfRange(minOf(offset, v.size), v.size))
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, d: BluetoothGattDescriptor, preparedWrite: Boolean,
            responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            Log.i(TAG, "$label WRITE descriptor ${d.uuid} of ${d.characteristic.uuid} from ${device.address} value=${value.joinToString("") { "%02x".format(it) }}")
            main.post {
                val on = value.isNotEmpty() && value[0].toInt() != 0
                val set = subscribersOf(d.characteristic.uuid)
                if (on) set.add(device) else set.remove(device)
                if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                onChange()
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, d: BluetoothGattDescriptor) {
            Log.i(TAG, "$label READ descriptor ${d.uuid} of ${d.characteristic.uuid} from ${device.address}")
            main.post {
                val on = subscribersOf(d.characteristic.uuid).contains(device)
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(if (on) 1 else 0, 0))
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic, preparedWrite: Boolean,
            responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            Log.i(TAG, "$label WRITE ${c.uuid} from ${device.address} value=${value.joinToString("") { "%02x".format(it) }}")
            main.post {
                val isControlPoint = c.uuid == Uuids.FTMS_CONTROL_POINT
                if (responseNeeded) server?.sendResponse(device, requestId,
                    if (isControlPoint) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                if (isControlPoint && value.isNotEmpty()) indicateControlPoint(device, c, value[0])
            }
        }
    }
}
