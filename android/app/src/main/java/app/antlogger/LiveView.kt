package app.antlogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF

/**
 * ANT+ live page in three columns: power, heart rate, cadence and rider position; left/right balance, per-pedal
 * watts, torque effectiveness and pedal smoothness; power phase (one crank diagram per pedal) and platform center offset.
 * Only what matters while riding; battery and the pedals' own settings are on the Setup page.
 * Laid out in fractions of the view size with large text.
 */
class LiveView(context: Context, session: () -> Training?) : DashView(context, session) {

    /** Crank diagram: 0 deg at the top, clockwise. Positive-torque window (faded) and peak window (solid). */
    private fun crank(c: Canvas, title: String, side: String, color: Int, cx: Float, cy: Float, r: Float) {
        val ring = r * 0.2f
        stroke.strokeWidth = ring * 0.12f
        stroke.color = outline
        c.drawCircle(cx, cy, r, stroke)
        val s = v(Metrics.fa(side, "start_deg"))
        val e = v(Metrics.fa(side, "end_deg"))
        val ps = v(Metrics.fa(side, "peak_start_deg"))
        val pe = v(Metrics.fa(side, "peak_end_deg"))
        val oval = RectF(cx - r, cy - r, cx + r, cy + r)
        stroke.strokeWidth = ring
        if (s != null && e != null) {
            var sweep = (e - s) % 360.0
            if (sweep <= 0) sweep += 360.0
            stroke.color = color
            stroke.alpha = 110
            c.drawArc(oval, (s - 90).toFloat(), sweep.toFloat(), false, stroke)
            stroke.alpha = 255
        }
        if (ps != null && pe != null) {
            var sweep = (pe - ps) % 360.0
            if (sweep <= 0) sweep += 360.0
            stroke.color = color
            c.drawArc(oval, (ps - 90).toFloat(), sweep.toFloat(), false, stroke)
        }
        label(c, title, cx, cy - sSmall() * 0.1f, sMed(), color, Paint.Align.CENTER)
        label(c, fmt(v(Metrics.fa(side, "torque_nm")), 1, " Nm"), cx, cy + sSmall() * 1.3f, sSmall(), fg, Paint.Align.CENTER)
        val range = if (s != null && e != null) "${fmt(s)}-${fmt(e)}°" else "-"
        val peak = if (ps != null && pe != null) "peak ${fmt(ps)}-${fmt(pe)}°" else "peak -"
        label(c, range, cx, cy + r + sSmall() * 1.4f, sSmall(), fg, Paint.Align.CENTER)
        label(c, peak, cx, cy + r + sSmall() * 2.6f, sSmall(), dim, Paint.Align.CENTER)
    }

    /** Platform center offset scale, +-[range] mm, + = outward from the bike. */
    private fun pco(c: Canvas, name: String, value: Double?, color: Int, x: Float, y: Float, w: Float, range: Double = 20.0) {
        label(c, name, x, y, sSmall(), dim)
        label(c, fmt(value, 0, " mm"), x + w, y, sSmall(), fg, Paint.Align.RIGHT)
        val mid = x + w / 2
        val ly = y + sSmall() * 1.2f
        stroke.color = outline
        stroke.strokeWidth = sSmall() * 0.15f
        c.drawLine(x, ly, x + w, ly, stroke)
        c.drawLine(mid, ly - sSmall() * 0.5f, mid, ly + sSmall() * 0.5f, stroke)
        if (value != null) {
            val px = mid + (value / range).coerceIn(-1.0, 1.0).toFloat() * (w / 2)
            fill.color = color
            c.drawCircle(px, ly, sSmall() * 0.6f, fill)
        }
    }

    override fun unit() = minOf(width / 60f, height / 18f)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = w * 0.018f
        val cw = (w - 4 * pad) / 3          // column width
        val x2 = 2 * pad + cw
        val x3 = 3 * pad + 2 * cw
        val half = (cw - pad) / 2

        // column 1: power, heart rate, cadence, rider position
        bigValue(c, fmt(v(Metrics.POWER)), "W", pad, h * 0.24f, maxWidth = cw)
        val hr = v(Metrics.HEART_RATE)
        bigValue(c, fmt(hr), "bpm", pad, h * 0.50f, if (hr == null) warn else fg, cw)
        bigValue(c, fmt(v(Metrics.CADENCE)), "rpm", pad, h * 0.76f, maxWidth = cw)
        val posText = when (v(Metrics.RIDER_POSITION)?.toInt()) {
            0 -> "seated"; 1 -> "to seated"; 2 -> "standing"; 3 -> "to standing"; else -> "-"
        }
        label(c, "Rider position", pad, h * 0.86f, sSmall(), dim)
        label(c, posText, pad, h * 0.96f, sMed())

        // column 2: balance and per-pedal watts, torque effectiveness, pedal smoothness
        val r = v(Metrics.BALANCE_RIGHT)
        label(c, "Balance L / R", x2, h * 0.08f, sSmall(), dim)
        val bt = h * 0.11f
        val bh = h * 0.12f
        fill.color = track
        c.drawRoundRect(RectF(x2, bt, x2 + cw, bt + bh), bh / 4, bh / 4, fill)
        if (r != null) {
            val lw = cw * ((100 - r) / 100).toFloat()
            fill.color = colL
            c.drawRoundRect(RectF(x2, bt, x2 + lw, bt + bh), bh / 4, bh / 4, fill)
            fill.color = colR
            c.drawRoundRect(RectF(x2 + lw, bt, x2 + cw, bt + bh), bh / 4, bh / 4, fill)
            label(c, "L ${fmt(100 - r, 0, " %")}", x2 + bh * 0.2f, bt + bh * 0.70f, sMed(), Color.BLACK)
            label(c, "R ${fmt(r, 0, " %")}", x2 + cw - bh * 0.2f, bt + bh * 0.70f, sMed(), Color.BLACK, Paint.Align.RIGHT)
        } else {
            label(c, "-", x2 + cw / 2, bt + bh * 0.70f, sMed(), dim, Paint.Align.CENTER)
        }
        val pw = v(Metrics.POWER)
        val lWatts = if (pw != null && r != null) pw * (100 - r) / 100 else null
        val rWatts = if (pw != null && r != null) pw * r / 100 else null
        label(c, "L ${fmt(lWatts, 0, " W")}", x2, h * 0.37f, sMed(), colL)
        label(c, "R ${fmt(rWatts, 0, " W")}", x2 + cw, h * 0.37f, sMed(), colR, Paint.Align.RIGHT)

        val x2r = x2 + half + pad
        bar(c, "Torque eff. L", v(Metrics.TE_LEFT), colL, x2, h * 0.56f, half)
        bar(c, "Torque eff. R", v(Metrics.TE_RIGHT), colR, x2r, h * 0.56f, half)
        val comb = v(Metrics.PS_COMBINED)
        if (comb != null && v(Metrics.PS_LEFT) == null && v(Metrics.PS_RIGHT) == null) {
            bar(c, "Pedal smoothness (combined)", comb, fg, x2, h * 0.78f, cw)
        } else {
            bar(c, "Pedal smooth. L", v(Metrics.PS_LEFT), colL, x2, h * 0.78f, half)
            bar(c, "Pedal smooth. R", v(Metrics.PS_RIGHT), colR, x2r, h * 0.78f, half)
        }

        // column 3: power phase and platform center offset
        label(c, "Power phase (solid = peak torque)", x3, h * 0.08f, sSmall(), dim)
        val cr = minOf(cw * 0.21f, h * 0.22f)
        val cy = h * 0.11f + cr + sSmall() * 0.5f
        crank(c, "L", "left", colL, x3 + cw * 0.25f, cy, cr)
        crank(c, "R", "right", colR, x3 + cw * 0.75f, cy, cr)
        pco(c, "PCO left", v(Metrics.PCO_LEFT), colL, x3, h * 0.84f, half)
        pco(c, "PCO right", v(Metrics.PCO_RIGHT), colR, x3 + half + pad, h * 0.84f, half)
    }
}
