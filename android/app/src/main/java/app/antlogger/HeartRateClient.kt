package app.antlogger

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.util.Log

private const val TAG = "MyTraining"
private const val RETRY_MS = 6000L        // pause before searching again (Android limits how often a scan may start)
private const val CONNECT_TIMEOUT_MS = 15_000L

/** A scan for Bluetooth devices that offer the Heart Rate service. [onFound] may report a device repeatedly. */
class HeartRateScan(private val ctx: Context, private val onFound: (address: String, name: String) -> Unit) {
    private var running = false

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName
                ?: try { result.device.name } catch (_: SecurityException) { null }
            onFound(result.device.address, name ?: "")
        }

        override fun onScanFailed(errorCode: Int) {
            Log.i(TAG, "heart rate scan failed: $errorCode")
            running = false
        }
    }

    /** False when Bluetooth is off or the permission is missing. */
    fun start(): Boolean {
        val scanner = ctx.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner ?: return false
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(HeartRate.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        return try {
            scanner.startScan(listOf(filter), settings, callback)
            running = true
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun stop() {
        if (!running) return
        running = false
        try {
            ctx.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: Exception) {
        }
    }
}

/**
 * Receives heart rate from the chosen Bluetooth sensor (a watch broadcasting its heart rate, or a strap): searches
 * for it, connects, switches its notifications on and listens; after a dropout it searches again. The sensor is
 * recognised by its address or its name, because a watch may come back with a new address. Everything runs on the
 * main thread. The only thing written to the sensor is the notification switch ([HeartRate.requireNotifyOnly]).
 */
class HeartRateClient(
    private val ctx: Context,
    private val address: String,
    private val name: String,
    private val main: Handler,
    private val onReading: (HeartRateReading) -> Unit,
) {
    @Volatile var status = "HR watch: starting"
        private set
    private var running = false
    private var scan: HeartRateScan? = null
    private var gatt: BluetoothGatt? = null
    private var received = false  // data has arrived on the current connection (logged once)

    fun start() {
        running = true
        search()
    }

    fun stop() {
        running = false
        main.removeCallbacks(retry)
        main.removeCallbacks(timeout)
        scan?.stop()
        scan = null
        closeGatt()
        status = "HR watch: off"
    }

    private val retry = Runnable { search() }
    private val timeout = Runnable { restart("no answer") }

    private fun search() {
        if (!running || gatt != null) return
        scan?.stop()
        val s = HeartRateScan(ctx) { a, n ->
            if (a == address || (name.isNotEmpty() && n == name)) main.post { connect(a) }
        }
        scan = s
        if (s.start()) status = "HR watch: searching for ${name.ifEmpty { address }}"
        else {
            status = "HR watch: Bluetooth off or not allowed"
            main.postDelayed(retry, RETRY_MS)
        }
    }

    private fun connect(found: String) {
        if (!running || gatt != null) return
        scan?.stop()
        scan = null
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        status = "HR watch: connecting"
        Log.i(TAG, "heart rate sensor found, connecting")
        try {
            gatt = adapter.getRemoteDevice(found).connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (_: SecurityException) {
            status = "HR watch: not allowed"
        }
        main.postDelayed(timeout, CONNECT_TIMEOUT_MS)
    }

    private fun closeGatt() {
        val g = gatt ?: return
        gatt = null
        received = false
        try {
            g.disconnect()
            g.close()
        } catch (_: SecurityException) {
        }
    }

    private fun restart(why: String) {
        if (!running) return
        Log.i(TAG, "heart rate sensor: $why, searching again")
        main.removeCallbacks(timeout)
        closeGatt()
        status = "HR watch: lost ($why), searching again"
        main.removeCallbacks(retry)
        main.postDelayed(retry, RETRY_MS)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            main.post {
                if (g !== gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    try { g.discoverServices() } catch (_: SecurityException) { restart("not allowed") }
                } else restart("disconnected")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            main.post {
                if (g !== gatt) return@post
                Log.i(TAG, "heart rate sensor services (status $st): " + g.services.joinToString { s ->
                    "${s.uuid.toString().substring(4, 8)}@${s.instanceId}" +
                        if (s.uuid == HeartRate.SERVICE) s.characteristics.joinToString("", "[", "]") {
                            "${it.uuid.toString().substring(4, 8)}@${it.instanceId} "
                        } else ""
                })
                val c = g.getService(HeartRate.SERVICE)?.getCharacteristic(HeartRate.MEASUREMENT)
                val d = c?.getDescriptor(HeartRate.CCCD)
                if (c == null || d == null) { restart("no heart rate service"); return@post }
                try {
                    g.setCharacteristicNotification(c, true)
                    subscribe(g, c, d)
                } catch (_: SecurityException) {
                    restart("not allowed")
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            Log.i(TAG, "heart rate notifications answered: status=$st")
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return // the other overload delivers it
            @Suppress("DEPRECATION")
            received(g, c.value)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            received(g, value)
        }
    }

    /** The single write to the sensor: the standard switch that starts its notifications. */
    private fun subscribe(g: BluetoothGatt, c: BluetoothGattCharacteristic, d: BluetoothGattDescriptor) {
        val value = HeartRate.ENABLE_NOTIFY
        HeartRate.requireNotifyOnly(c.uuid, d.uuid, value)
        val result: Any = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, value) // 0 = accepted
        else {
            @Suppress("DEPRECATION")
            d.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }
        Log.i(TAG, "heart rate notifications requested: result=$result, properties=${c.properties}")
    }

    private fun received(g: BluetoothGatt, value: ByteArray) {
        val v = value.copyOf()
        main.post {
            if (g !== gatt) return@post
            // watchdog: a link that stays up but stops delivering is set up again too
            main.removeCallbacks(timeout)
            main.postDelayed(timeout, CONNECT_TIMEOUT_MS)
            if (!received) Log.i(TAG, "heart rate sensor sends data: ${v.joinToString("") { "%02x".format(it) }.take(4)}..")
            received = true
            val r = HeartRate.parse(v)
            status = if (r == null) "HR watch: connected, no reading" else "HR watch: ${r.bpm} bpm"
            if (r != null) onReading(r)
        }
    }
}
