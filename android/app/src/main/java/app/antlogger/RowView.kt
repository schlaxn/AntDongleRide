package app.antlogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint

/**
 * Live page for the rower and the simulation: the measured values (what is recorded) large, below them what is being
 * broadcast and how the connections are doing. The sliders sit beside this view.
 */
class RowView(context: Context, session: () -> Training?) : DashView(context, session) {

    /** Three values side by side, two rows, above five status lines. */
    override fun unit() = minOf(width / 38f, height / 17f)

    private fun clock(seconds: Long) = "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = w * 0.02f
        val col = (w - pad) / 3
        val room = col - pad
        val s = session()

        val speed = v(Metrics.SPEED_KMH)
        val pace = speed?.takeIf { it >= 0.36 }?.let { Math.round(1800.0 / it) }
        val hr = v(Metrics.HEART_RATE)
        bigValue(c, fmt(v(Metrics.POWER)), "W", pad, h * 0.23f, maxWidth = room)
        bigValue(c, fmt(hr), "bpm", pad + col, h * 0.23f, if (hr == null) warn else fg, room)
        bigValue(c, pace?.let { "%d:%02d".format(it / 60, it % 60) } ?: "-", "/500 m", pad + 2 * col, h * 0.23f, maxWidth = room)
        bigValue(c, fmt(v(Metrics.CADENCE), 1), "spm", pad, h * 0.48f, maxWidth = room)
        bigValue(c, fmt(v(Metrics.DISTANCE_M)), "m", pad + col, h * 0.48f, maxWidth = room)
        val time = if (s?.recording == true) clock((System.currentTimeMillis() - s.recordStartMs) / 1000) else "-"
        bigValue(c, time, "rec", pad + 2 * col, h * 0.48f, maxWidth = room)

        val lines = listOf(
            "Measured ${fmt(speed, 1, " km/h")}" to fg,
            (s?.broadcaster?.let { "Sent ${it.sent}" } ?: "Not broadcasting") to fg,
            (s?.broadcaster?.status ?: "Press Start on the Setup page") to dim,
            (s?.sourceStatus ?: "") to dim,
            Watch.status to dim,
        )
        var y = h * 0.61f
        for ((line, color) in lines) {
            // shrink a long status line until it fits the width
            var size = sSmall()
            text.textSize = size
            while (text.measureText(line) > w - 2 * pad && size > unit() * 0.7f) {
                size *= 0.93f
                text.textSize = size
            }
            label(c, line, pad, y, size, color, Paint.Align.LEFT)
            y += h * 0.087f
        }
    }
}
