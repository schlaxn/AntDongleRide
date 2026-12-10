package app.antlogger

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The Train page: the interval plan's settings. On the left the warm-up ramp and a row per kind of phase with its
 * duration and target (a percentage of the FTP, shown with its watts), on the right the FTP, blocks, reps, the switches and the presets, below the plan drawn out. Everything is set with - and +
 * (hold to repeat), nothing is typed, and the plan is locked while recording. [h] is the display's long side.
 */
class TrainPage(context: Context, private val h: Float, session: () -> Training?) : LinearLayout(context) {
    private val text = h * 0.0185f
    private val side = (h * 0.008f).toInt()
    private val locked = ArrayList<View>()            // disabled while recording
    private val refreshers = ArrayList<() -> Unit>() // bring every shown value up to date
    private val preview = PlanView(context, session)

    init {
        orientation = VERTICAL
        setPadding(side, 0, side, 0)

        val phases = column()
        phases.addView(row().apply {
            addView(label("Phase", dim = true), across(LABEL))
            addView(label("Duration", dim = true, centered = true), across(DURATION))
            addView(label("Target: % of FTP = watts", dim = true, centered = true), across(TARGET).apply { leftMargin = side })
        }, down(0.7f))
        fun line(name: String, color: Int, duration: View, target: View) {
            phases.addView(row().apply {
                addView(label(name).apply { setTextColor(color) }, across(LABEL))
                addView(duration, across(DURATION))
                addView(target, across(TARGET).apply { leftMargin = side })
            }, down(1f))
        }
        fun duration(p: Phase, suffix: String = "") =
            stepper({ clockText(Controls.plan.secondsOf(p).toLong()) + suffix }) { up ->
                val plan = Controls.plan
                change(plan.withSeconds(p, WorkoutPlan.stepped(plan.secondsOf(p), p.secondsStep, up, p.seconds)))
            }
        fun target(range: IntRange, value: (WorkoutPlan) -> Int, set: (WorkoutPlan, Int) -> WorkoutPlan) =
            stepper({ Controls.plan.let { "${value(it)} % = ${it.watts(value(it))} W" } }) { up ->
                val plan = Controls.plan
                change(set(plan, WorkoutPlan.stepped(value(plan), WorkoutPlan.PERCENT_STEP, up, range)))
            }
        // the warm-up ramp takes two lines: the length of a step and the first target, the rise per step and the last one
        val warm = Phase.WARMUP
        val rise = stepper({ "+${Controls.plan.rampStepPercent} % a step" }) { up ->
            change(Controls.plan.withRampStep(Controls.plan.rampStepPercent + if (up) 1 else -1))
        }
        line("Ramp from", phaseColor(warm), duration(warm, " a step"),
            target(warm.percent, { it.percentOf(warm) }, { plan, v -> plan.withPercent(warm, v) }))
        line("Ramp to", phaseColor(warm), rise,
            target(warm.percent, { it.rampToPercent }, { plan, v -> plan.withRampTo(v) }))
        for (p in Phase.entries - warm) {
            line(p.label, phaseColor(p), duration(p),
                target(p.percent, { it.percentOf(p) }, { plan, v -> plan.withPercent(p, v) }))
        }

        val onCheck = check("Use the plan", { Controls.planOn }) {
            Controls.planOn = it
            save()
        }
        val skipCheck = check("Skip last recovery", { Controls.plan.skipLastRecover }) {
            change(Controls.plan.copy(skipLastRecover = it))
        }
        val structure = column()
        structure.addView(onCheck, down(1f))
        structure.addView(counted("FTP", { "${Controls.plan.ftpW} W" }) { up ->
            change(Controls.plan.withFtp(Controls.plan.ftpW + if (up) 1 else -1))
        }, down(1f))
        structure.addView(counted("Blocks", { "${Controls.plan.blocks}" }) { up ->
            change(Controls.plan.withBlocks(Controls.plan.blocks + if (up) 1 else -1))
        }, down(1f))
        structure.addView(counted("Reps", { "${Controls.plan.reps}" }) { up ->
            change(Controls.plan.withReps(Controls.plan.reps + if (up) 1 else -1))
        }, down(1f))
        structure.addView(skipCheck, down(1f))
        fun presetButton(name: String, plan: WorkoutPlan, what: String = plan.shorthand) =
            button("$name\n$what") { preset(plan) }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, this@TrainPage.text * 0.75f)
        }
        structure.addView(row().apply {
            addView(presetButton("Standard", WorkoutPlan.STANDARD), across(1f))
            addView(presetButton("Sweet spot", WorkoutPlan.SWEET_SPOT), across(1f).apply { leftMargin = side })
            addView(presetButton("Ramp test", WorkoutPlan.RAMP_TEST, "40 to 160 %"), across(1f).apply { leftMargin = side })
        }, down(1.2f))

        addView(row().apply {
            addView(phases, across(1.8f))
            addView(structure, across(1f).apply { leftMargin = side * 3 })
        }, down(6f))
        addView(preview, down(2f).apply { topMargin = side })
        refresh()
    }

    /** Called with every screen tick. */
    fun update(recording: Boolean) {
        for (v in locked) if (v.isEnabled == recording) {
            v.isEnabled = !recording
            v.alpha = if (recording) 0.4f else 1f
        }
        preview.invalidate()
    }

    /** A preset sets the structure, the durations and the percentages; your FTP stays. */
    private fun preset(plan: WorkoutPlan) = change(plan.copy(ftpW = Controls.plan.ftpW))

    private fun change(plan: WorkoutPlan) {
        Controls.plan = plan
        save()
    }

    private fun save() {
        Controls.save(context)
        refresh()
    }

    private fun refresh() {
        for (r in refreshers) r()
        preview.invalidate()
    }

    private fun down(weight: Float) = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, weight)
    private fun across(weight: Float) = LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
    private fun column() = LinearLayout(context).apply { orientation = VERTICAL }
    private fun row() = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun label(s: String, dim: Boolean = false, centered: Boolean = false) = TextView(context).apply {
        this.text = s
        setTextSize(TypedValue.COMPLEX_UNIT_PX, this@TrainPage.text)
        setTextColor(if (dim) Color.rgb(150, 150, 150) else Color.WHITE)
        gravity = Gravity.CENTER_VERTICAL or if (centered) Gravity.CENTER_HORIZONTAL else Gravity.START
    }

    private fun button(s: String, onClick: () -> Unit) = Button(context).apply {
        this.text = s
        setTextSize(TypedValue.COMPLEX_UNIT_PX, this@TrainPage.text * 0.9f)
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.rgb(40, 40, 40))
        isAllCaps = false
        setPadding(0, 0, 0, 0)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setOnClickListener { onClick() }
        locked += this
    }

    /** [-] value [+]; holding a button repeats it. */
    private fun stepper(value: () -> String, step: (up: Boolean) -> Unit): LinearLayout {
        val shown = label("", centered = true).apply {
            // one line, shrunk until it fits between the buttons
            maxLines = 1
            val largest = this@TrainPage.text.toInt()
            setAutoSizeTextTypeUniformWithConfiguration(largest / 2, largest, 1, TypedValue.COMPLEX_UNIT_PX)
        }
        refreshers += { shown.text = value() }
        fun key(s: String, up: Boolean) = button(s) { step(up) }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, this@TrainPage.text * 1.4f)
            val repeat = object : Runnable {
                override fun run() {
                    if (!isPressed || !isEnabled) return
                    step(up)
                    postDelayed(this, REPEAT_MS)
                }
            }
            setOnLongClickListener { repeat.run(); true }
        }
        return row().apply {
            val gap = (h * 0.003f).toInt()
            setPadding(0, gap, 0, gap)
            addView(key("−", false), across(1f))
            addView(shown, across(1.7f))
            addView(key("+", true), across(1f))
        }
    }

    private fun counted(name: String, value: () -> String, step: (up: Boolean) -> Unit) = row().apply {
        addView(label(name), across(1f))
        addView(stepper(value, step), across(1.6f))
    }

    private fun check(name: String, value: () -> Boolean, onChange: (Boolean) -> Unit) = CheckBox(context).apply {
        this.text = name
        setTextSize(TypedValue.COMPLEX_UNIT_PX, this@TrainPage.text)
        setTextColor(Color.WHITE)
        isChecked = value()
        setOnCheckedChangeListener { _, on -> if (on != value()) onChange(on) }
        refreshers += { isChecked = value() }
        locked += this
    }

    private companion object {
        const val REPEAT_MS = 120L
        const val LABEL = 1.1f    // the phase table's column widths
        const val DURATION = 1.8f
        const val TARGET = 2.1f
    }
}
