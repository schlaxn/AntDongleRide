package app.antlogger

import java.util.UUID

/** One Heart Rate Measurement: beats per minute and the beat-to-beat intervals the sensor packed with it. */
class HeartRateReading(val bpm: Int, val rrMs: List<Double>)

/**
 * The Bluetooth Heart Rate service (0x180D): decoding, and the guard for what the app may send to a sensor.
 * READ-ONLY toward sensors: the single exception is the standard "send me notifications" switch (the client
 * configuration descriptor of the measurement), without which a Bluetooth sensor sends nothing.
 */
object HeartRate {
    private fun u(short: Int) = UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", short))

    val SERVICE: UUID = u(0x180D)
    val MEASUREMENT: UUID = u(0x2A37)
    val CCCD: UUID = u(0x2902)

    /** The only value ever written: notifications on (0x0001, little endian). */
    val ENABLE_NOTIFY: ByteArray = byteArrayOf(0x01, 0x00)

    /** Throws unless this is exactly "turn on the heart-rate notifications". */
    fun requireNotifyOnly(characteristic: UUID, descriptor: UUID, value: ByteArray) {
        check(characteristic == MEASUREMENT && descriptor == CCCD && value.contentEquals(ENABLE_NOTIFY)) {
            "read-only app: refusing to write to a Bluetooth sensor"
        }
    }

    /**
     * Heart Rate Measurement 0x2A37: flags (bit 0: 16-bit rate, bit 1: contact detected, bit 2: contact supported,
     * bit 3: energy present, bit 4: RR intervals present), rate u8 or u16, [energy u16], [RR u16 in 1/1024 s ...].
     * Null for a malformed value, a rate of 0, or when the sensor says it has no skin contact.
     */
    fun parse(v: ByteArray): HeartRateReading? {
        if (v.size < 2) return null
        fun u8(i: Int) = v[i].toInt() and 0xFF
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        val flags = u8(0)
        val wide = flags and 0x01 != 0
        if (flags and 0x04 != 0 && flags and 0x02 == 0) return null // contact supported, none detected
        var i = 1
        if (wide && v.size < 3) return null
        val bpm = if (wide) u16(i) else u8(i)
        i += if (wide) 2 else 1
        if (bpm == 0) return null
        if (flags and 0x08 != 0) i += 2
        val rr = ArrayList<Double>()
        if (flags and 0x10 != 0) {
            while (i + 1 < v.size) {
                rr += u16(i) * 1000.0 / 1024.0
                i += 2
            }
        }
        return HeartRateReading(bpm, rr)
    }
}
