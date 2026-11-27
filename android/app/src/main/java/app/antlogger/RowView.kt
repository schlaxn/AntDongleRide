package app.antlogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint

/**
 * Live page for the rower and the simulation: the measured values (what is recorded) large, below them what is being
 * broadcast and how the connections are doing. The sliders sit under this view.
 */
class RowView(context: Context, session: () -> Training?) : DashView(context, session) {

    /** The view shares the page with sliders, so its text is sized from the width and the (smaller) height. */
    override fun unit() = minOf(width / 26f, height / 25f)

    private fun clock(seconds: Long) = "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = w * 0.04f
        val x2 = w * 0.52f
        val s = session()

        val speed = v(Metrics.SPEED_KMH)
        val pace = speed?.takeIf { it >= 0.36 }?.let { Math.round(1800.0 / it) }
        bigValue(c, fmt(v(Metrics.POWER)), "W", pad, h * 0.20f, maxWidth = w * 0.46f)
        val hr = v(Metrics.HEART_RATE)
        bigValue(c, fmt(hr), "bpm", x2, h * 0.20f, if (hr == null) warn else fg, w * 0.44f)
        bigValue(c, pace?.let { "%d:%02d".format(it / 60, it % 60) } ?: "-", "/500 m", pad, h * 0.40f, maxWidth = w * 0.46f)
        bigValue(c, fmt(v(Metrics.CADENCE), 1), "spm", x2, h * 0.40f, maxWidth = w * 0.44f)
        bigValue(c, fmt(v(Metrics.DISTANCE_M)), "m", pad, h * 0.60f, maxWidth = w * 0.46f)
        val time = if (s?.recording == true) clock((System.currentTimeMillis() - s.recordStartMs) / 1000) else "-"
        bigValue(c, time, "rec", x2, h * 0.60f, maxWidth = w * 0.44f)

        val lines = listOf(
            "Measured ${fmt(speed, 1, " km/h")}" to fg,
            (s?.broadcaster?.let { "Sent ${it.sent}" } ?: "Not broadcasting") to fg,
            (s?.broadcaster?.status ?: "Press Start on the Setup page") to dim,
            (s?.sourceStatus ?: "") to dim,
            Watch.status to dim,
        )
        var y = h * 0.69f
        for ((line, color) in lines) {
            // shrink a long status line until it fits the width
            var size = sSmall()
            text.textSize = size
            while (text.measureText(line) > w - 2 * pad && size > unit() * 0.7f) {
                size *= 0.93f
                text.textSize = size
            }
            label(c, line, pad, y, size, color, Paint.Align.LEFT)
            y += h * 0.07f
        }
    }
}
