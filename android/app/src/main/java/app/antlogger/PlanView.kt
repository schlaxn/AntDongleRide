package app.antlogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color

/** The desktop app's phase colours. */
fun phaseColor(p: Phase): Int = when (p) {
    Phase.WARMUP -> Color.rgb(224, 179, 64)
    Phase.WORK -> Color.rgb(240, 101, 75)
    Phase.RECOVER -> Color.rgb(62, 166, 224)
    Phase.REST -> Color.rgb(140, 150, 165)
    Phase.COOLDOWN -> Color.rgb(124, 207, 122)
}

/**
 * The whole plan on one strip (Train page): a bar per segment, as wide as it lasts and as high as its target, with the
 * shorthand, the ramp and the total time above and, while recording, a line where the plan stands.
 */
class PlanView(context: Context, session: () -> Training?) : DashView(context, session) {
    override fun unit() = minOf(width / 50f, height / 5f)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val plan = Controls.plan
        val s = session()
        val recording = s?.recording == true
        val state = when {
            !Controls.planOn -> "off: Live shows the values only"
            recording -> "running (locked while recording)"
            else -> "starts with the recording"
        }
        val top = sSmall() * 1.3f
        val ramp = plan.rampPercents
        val warmUp = if (plan.rampSeconds == 0) "no ramp"
        else "ramp ${ramp.first()}-${ramp.last()} % in ${clockText(plan.rampSeconds.toLong())}"
        label(c, "${plan.shorthand} · $warmUp · total ${clockText(plan.totalS.toLong())} · $state", 0f, sSmall(), sSmall())
        if (plan.totalS <= 0) return
        val scale = w / plan.totalS
        val highest = maxOf(1, plan.segments.maxOf { it.percent })
        for (seg in plan.segments) {
            val bar = (h - top) * (0.15f + 0.85f * seg.percent / highest)
            fill.color = phaseColor(seg.phase)
            fill.alpha = if (Controls.planOn) 255 else 90
            c.drawRect(seg.startS * scale, h - bar, maxOf(seg.endS * scale - 1f, seg.startS * scale + 1f), h, fill)
        }
        fill.alpha = 255
        if (s != null && recording && Controls.planOn) {
            val x = minOf(w, s.recordedMs() / 1000f * scale)
            fill.color = fg
            c.drawRect(x - 2f, top, x + 2f, h, fill)
        }
    }
}
