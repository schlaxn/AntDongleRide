package app.antlogger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Bytes are worked out by hand from the Bluetooth Heart Rate Measurement layout. */
class HeartRateTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun eightBitRate() = assertEquals(72, HeartRate.parse(b(0x00, 72))!!.bpm)

    @Test fun sixteenBitRate() = assertEquals(300, HeartRate.parse(b(0x01, 0x2C, 0x01))!!.bpm)

    @Test fun beatIntervalsAreIn1024thsOfASecond() {
        // flags 0x10: RR present; 0x0400 = 1024 ticks = 1000 ms, 0x0200 = 512 ticks = 500 ms
        val r = HeartRate.parse(b(0x10, 60, 0x00, 0x04, 0x00, 0x02))!!
        assertEquals(listOf(1000.0, 500.0), r.rrMs)
    }

    @Test fun energyFieldIsSkippedBeforeTheIntervals() {
        val r = HeartRate.parse(b(0x18, 60, 0x10, 0x00, 0x00, 0x04))!!
        assertEquals(listOf(1000.0), r.rrMs)
    }

    @Test fun noSkinContactOrZeroOrShortIsNoReading() {
        assertNull(HeartRate.parse(b(0x04, 72)))   // contact supported, not detected
        assertEquals(72, HeartRate.parse(b(0x06, 72))!!.bpm)
        assertNull(HeartRate.parse(b(0x00, 0)))
        assertNull(HeartRate.parse(b(0x00)))
        assertNull(HeartRate.parse(b(0x01, 72)))   // announced as 16-bit but cut off
    }

    @Test fun onlyTheNotificationSwitchMayBeWritten() {
        HeartRate.requireNotifyOnly(HeartRate.MEASUREMENT, HeartRate.CCCD, b(0x01, 0x00))
        // any other value, characteristic or descriptor is refused
        assertThrows(IllegalStateException::class.java) {
            HeartRate.requireNotifyOnly(HeartRate.MEASUREMENT, HeartRate.CCCD, b(0x02, 0x00))
        }
        val controlPoint = java.util.UUID.fromString("00002a39-0000-1000-8000-00805f9b34fb")
        assertThrows(IllegalStateException::class.java) {
            HeartRate.requireNotifyOnly(controlPoint, HeartRate.CCCD, b(0x01, 0x00))
        }
        assertThrows(IllegalStateException::class.java) {
            HeartRate.requireNotifyOnly(HeartRate.MEASUREMENT, HeartRate.SERVICE, b(0x01, 0x00))
        }
    }
}
