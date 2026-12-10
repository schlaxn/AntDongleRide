package app.antlogger

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Landscape (either way round: the USB port is on a short side). Three pages, swipe or tap the tabs, no scrolling,
 * everything sized from the display:
 *  - Setup: start the session, heart rate watch, settings of the mode, messages.
 *  - Train: the interval plan.
 *  - Live: the values with the running plan; along the lower edge Start/Stop recording and, at its right, Pause
 *    recording. Only while a simulation is running, its sliders sit beside the values in the same two rows: stroke rate
 *    on top, speed below. The bike profile's factors are on Setup, in the right column under the fill setting.
 * The mode follows what is plugged into the USB port: WaterRower, ANT+ stick, or nothing (simulation). A status strip
 * on top of all pages shows the mode, recording time, heart rate, power and speed; the page tabs sit next to it.
 */
class MainActivity : Activity() {
    private lateinit var usbManager: UsbManager
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var strip: TextView
    private lateinit var setupPage: LinearLayout
    private lateinit var trainPage: TrainPage
    private lateinit var livePage: LinearLayout
    private lateinit var tabs: List<Button> // in the order of the pages
    private lateinit var connectButton: Button
    private lateinit var watchButton: Button
    private lateinit var recordButton: Button
    private lateinit var statusText: TextView
    private lateinit var infoText: TextView
    private lateinit var pagesView: TextView
    private lateinit var logView: TextView
    private lateinit var fillSetting: LinearLayout  // rower and simulation: the monitor's fill level
    private lateinit var wheelSetting: LinearLayout // ANT+: wheel size
    private lateinit var profileButton: Button
    private lateinit var hrPreferButton: Button
    private lateinit var antLive: LiveView
    private lateinit var rowPage: LinearLayout
    private lateinit var sliderColumn: LinearLayout // beside the values; only while a simulation is running
    private lateinit var rowView: RowView
    private lateinit var factorBox: LinearLayout   // Setup: the bike profile's two factor sliders
    private lateinit var pauseButton: Button
    private lateinit var gestures: GestureDetector
    private val sliders = ArrayList<SeekBar>()      // a swipe that starts on one of them must not change the page
    private var refreshPaceLabel: () -> Unit = {}

    private var page = 0
    private var wasRecording = false
    private var dimEnabled = false
    private var dimmed = false
    private var swallowTouch = false
    private var lastTouchMs = System.currentTimeMillis()
    private var note: String? = null
    private var noteUntil = 0L
    private var afterPermissions: (() -> Unit)? = null

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted) startSession() else say("USB permission denied")
        }
    }

    private fun say(msg: String, seconds: Int = 12) {
        note = msg
        noteUntil = System.currentTimeMillis() + seconds * 1000L
    }

    private fun detectMode() = Mode.of(UsbS4.find(usbManager) != null, UsbAnt.find(usbManager) != null)

    private val tick = object : Runnable {
        override fun run() {
            val s = TrainingService.current
            val recording = s?.recording == true
            if (recording && !wasRecording) show(PAGE_LIVE) // starting a recording jumps to the live page
            wasRecording = recording
            val mode = s?.mode ?: detectMode() // fixed while a session runs

            updateStrip(s, mode)
            updateSetup(s, mode)
            trainPage.update(recording)
            updateLive(s, mode)
            if (dimEnabled && !dimmed && System.currentTimeMillis() - lastTouchMs > DIM_AFTER_MS) {
                setBrightness(0.02f) // the lowest useful level; the app keeps the screen on
                dimmed = true
            }
            ui.postDelayed(this, 500)
        }
    }

    private fun updateStrip(s: Training?, mode: Mode) {
        val hr = LiveValues.shared.get(Metrics.HEART_RATE)?.let { "HR ${it.toInt()}" } ?: "HR -"
        val pw = s?.live?.get(Metrics.POWER)?.let { "${it.toInt()} W" } ?: "- W"
        val sp = s?.live?.get(Metrics.SPEED_KMH)?.let { "%.1f km/h".format(it) }
        val extra = listOfNotNull(hr, pw, sp).joinToString(" · ")
        val name = if (mode == Mode.SIM) "SIMULATION" else mode.title
        when {
            s == null -> {
                strip.text = "$name · not started · $hr"
                strip.setBackgroundColor(Color.rgb(40, 40, 40))
                strip.setTextColor(Color.rgb(170, 170, 170))
            }
            s.recording -> {
                val sec = s.recordedMs() / 1000
                val state = if (s.paused) "❚❚ PAUSED" else "● REC"
                strip.text = "%s %d:%02d:%02d · %s · %s".format(state, sec / 3600, sec % 3600 / 60, sec % 60, name, extra)
                strip.setBackgroundColor(if (s.paused) PAUSED_COLOR else Color.rgb(120, 20, 20))
                strip.setTextColor(Color.WHITE)
            }
            else -> {
                strip.text = "$name · not recording · $extra"
                // amber for the simulation, so it is not taken for a real source
                strip.setBackgroundColor(if (mode == Mode.SIM) Color.rgb(110, 80, 0) else Color.rgb(20, 70, 40))
                strip.setTextColor(Color.WHITE)
            }
        }
    }

    private fun updateSetup(s: Training?, mode: Mode) {
        val recording = s?.recording == true
        connectButton.isEnabled = !recording
        connectButton.text = when {
            s == null && mode == Mode.SIM -> "Start simulation (nothing on USB)"
            s == null -> "Start: ${mode.title}"
            recording -> "Stop session (stop recording first)"
            else -> "Stop ${s.mode.title} session"
        }
        watchButton.text = if (Controls.hrAddress.isEmpty()) "Heart rate watch: none (tap to choose)"
        else "Heart rate watch: ${Controls.hrName.ifEmpty { Controls.hrAddress }}"
        val antMode = mode == Mode.ANT
        profileButton.visibility = if (antMode) View.GONE else View.VISIBLE
        fillSetting.visibility = if (antMode) View.GONE else View.VISIBLE
        pagesView.visibility = if (antMode) View.VISIBLE else View.GONE   // the pages and the raw messages are ANT+ only
        logView.visibility = if (antMode) View.VISIBLE else View.GONE
        hrPreferButton.visibility = if (antMode) View.VISIBLE else View.GONE
        // the factors are in plain sight whenever the rower or the simulation poses as a bike
        factorBox.visibility = if (!antMode && Controls.bike) View.VISIBLE else View.GONE
        wheelSetting.visibility = if (antMode) View.VISIBLE else View.GONE
        profileButton.isEnabled = s == null // the Bluetooth sensors are set up at the session start
        profileButton.text = if (Controls.bike) "Broadcast as: BIKE (power + cadence)" else "Broadcast as: ROWER (FTMS + power)"
        hrPreferButton.text = "If both: use ${if (Controls.preferBleHr) "Bluetooth" else "ANT+"} heart rate"
        hrPreferButton.isEnabled = !recording

        val failed = TrainingService.error
        statusText.text = when {
            System.currentTimeMillis() < noteUntil -> note
            s == null -> listOf(failed ?: "idle", Watch.status).joinToString("\n")
            else -> listOf(s.sourceStatus, Watch.status).joinToString("\n")
        }
        val ant = s?.ant
        infoText.text = when {
            mode != Mode.ANT -> s?.broadcaster?.status ?: "Rower and simulation are broadcast over Bluetooth"
            else -> pedalInfo(s)
        }
        pagesView.text = ant?.pageCounts?.entries?.sortedBy { it.key }
            ?.joinToString("   ") { "${it.key} x${it.value}" }?.ifEmpty { "no broadcast pages yet" } ?: ""
        // show as many of the newest raw messages as fit the log area
        val lines = (logView.height / logView.lineHeight.coerceAtLeast(1)).coerceAtLeast(3)
        logView.text = s?.antLines?.toList()?.takeLast(lines)?.joinToString("\n") ?: ""
    }

    private fun updateLive(s: Training?, mode: Mode) {
        val recording = s?.recording == true
        val heart = LiveValues.shared.hasHeartRate()
        recordButton.isEnabled = recording || (s != null && heart) // stopping always works
        recordButton.text = when {
            recording -> "STOP RECORDING"
            s != null && !heart -> "Start recording (waiting for heart rate...)"
            s != null -> "Start recording"
            else -> "Start recording (start the session first)"
        }
        recordButton.setBackgroundColor(if (recording) Color.rgb(170, 30, 30) else Color.rgb(40, 40, 40))
        antLive.visibility = if (mode == Mode.ANT) View.VISIBLE else View.GONE
        rowPage.visibility = if (mode == Mode.ANT) View.GONE else View.VISIBLE
        sliderColumn.visibility = if (s?.mode == Mode.SIM) View.VISIBLE else View.GONE // a running simulation only
        pauseButton.isEnabled = recording
        pauseButton.alpha = if (recording) 1f else 0.4f
        pauseButton.text = if (s?.paused == true) "RESUME" else "Pause recording"
        pauseButton.setBackgroundColor(if (s?.paused == true) PAUSED_COLOR else Color.rgb(40, 40, 40))
        refreshPaceLabel() // its watts depend on the fill setting
        if (mode == Mode.ANT) antLive.invalidate() else rowView.invalidate()
    }

    /** Battery and the dynamics settings the pedals report. Both arrive rarely, so they stay for 2 minutes. */
    private fun pedalInfo(s: Training?): String {
        if (s == null) return "Pedals: not connected"
        fun long(metric: String): Double? = s.live.get(metric, System.currentTimeMillis(), 120_000)
        val batt = long(Metrics.BATTERY_V)?.let { v ->
            val st = when (long(Metrics.BATTERY_STATUS)?.toInt()) {
                1 -> "new"; 2 -> "good"; 3 -> "ok"; 4 -> "low"; 5 -> "critical"; else -> "?"
            }
            "%.2f V (%s)".format(v, st)
        } ?: "-"
        val flags = listOf(
            Metrics.DYN_8HZ to "8 Hz", Metrics.DYN_POWER_PHASE to "power phase", Metrics.DYN_PCO to "PCO",
            Metrics.DYN_RIDER_POSITION to "rider position", Metrics.DYN_BARYCENTER to "barycenter",
        ).mapNotNull { (m, n) -> long(m)?.let { "$n ${if (it > 0.5) "on" else "off"}" } }
        return "Pedal battery: $batt\nPedals report: " +
            (if (flags.isEmpty()) "no settings broadcast yet" else flags.joinToString(", "))
    }

    private fun show(i: Int) {
        page = i.coerceIn(0, PAGE_LIVE)
        for ((n, view) in listOf(setupPage, trainPage, livePage).withIndex()) {
            view.visibility = if (n == page) View.VISIBLE else View.GONE
            tabs[n].setBackgroundColor(if (n == page) Color.rgb(70, 70, 70) else Color.rgb(25, 25, 25))
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        lastTouchMs = System.currentTimeMillis()
        if (dimmed) {
            // wake the screen; this first touch is swallowed so it cannot press a button on a dark screen
            setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
            dimmed = false
            swallowTouch = true
            return true
        }
        if (swallowTouch) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) swallowTouch = false
            return true
        }
        gestures.onTouchEvent(ev) // swipe detection; the children still get the touch
        return super.dispatchTouchEvent(ev)
    }

    private fun onSlider(e: MotionEvent): Boolean {
        val r = Rect()
        return sliders.any { it.isShown && it.getGlobalVisibleRect(r) && r.contains(e.rawX.toInt(), e.rawY.toInt()) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        Controls.load(this)
        LiveValues.shared.preferBleHr = Controls.preferBleHr
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // true black everywhere: window, status bar and navigation bar (screen stays on while recording)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        val dm = resources.displayMetrics
        val h = maxOf(dm.widthPixels, dm.heightPixels).toFloat() // the long side: sizes do not depend on the rotation
        val tStrip = h * 0.019f
        val tBtn = h * 0.021f
        val tSmall = h * 0.0165f
        fun Button.dark(size: Float = tBtn): Button {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(40, 40, 40))
            isAllCaps = false
            // the weights set the height: the default padding would cut the text off in a low button
            setPadding(paddingLeft, 0, paddingRight, 0)
            minHeight = 0
            minimumHeight = 0
            return this
        }
        fun weight(w: Float, height: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height, w)
        fun gap(v: View) { (v.layoutParams as LinearLayout.LayoutParams).setMargins(0, (h * 0.003f).toInt(), 0, (h * 0.003f).toInt()) }
        fun column(w: Float) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, w)
        val side = (h * 0.008f).toInt() // space between and beside the columns
        // the top row's columns (banner, then the three tabs); Live uses them too, so its parts line up with the banner
        val tabGap = side / 2
        fun bannerColumn() = column(STRIP_WEIGHT)
        fun tabsColumn() = column(3 * TAB_WEIGHT).apply { leftMargin = 3 * tabGap }
        fun small(color: Int = Color.rgb(200, 200, 200), size: Float = tSmall) = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
            setTextColor(color)
            gravity = Gravity.CENTER_VERTICAL
        }

        /** A slider with its value above it; [text] turns the position into the shown line, [onChange] stores it. */
        fun slider(parent: LinearLayout, max: Int, start: Int, text: (Int) -> String, onChange: (Int) -> Unit): () -> Unit {
            val label = small(Color.WHITE)
            val bar = SeekBar(this).apply {
                this.max = max
                progress = start.coerceIn(0, max)
            }
            label.text = text(bar.progress)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    onChange(p)
                    label.text = text(p)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) { Controls.save(this@MainActivity) }
            })
            sliders += bar
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(label, weight(1f))
                addView(bar, weight(1.3f))
            }
            parent.addView(box, weight(1f))
            return { label.text = text(bar.progress) }
        }

        strip = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, tStrip)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }

        // ---------- setup page ----------
        connectButton = Button(this).dark().apply { setOnClickListener { onConnect() } }
        watchButton = Button(this).dark(tBtn * 0.85f).apply { setOnClickListener { chooseWatch() } }
        val garminButton = Button(this).dark(tBtn * 0.85f).apply {
            text = "Open Garmin import page (Chrome)"
            setOnClickListener { openGarminImportPage() }
        }
        // "Dim screen when idle": a checkbox, off by default; a touch brings the brightness back
        val dimCheck = CheckBox(this).apply {
            text = "Dim screen when idle"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, tBtn * 0.8f)
            setTextColor(Color.WHITE)
            isChecked = Controls.prefs(context).getBoolean("dim", false)
            setOnCheckedChangeListener { _, on ->
                Controls.prefs(context).edit().putBoolean("dim", on).apply()
                applyDim(on)
            }
        }
        applyDim(dimCheck.isChecked)

        profileButton = Button(this).dark(tBtn * 0.85f).apply {
            setOnClickListener { Controls.bike = !Controls.bike; Controls.save(context) }
        }
        // the fill level is the only rower setting; it is set before rowing
        fillSetting = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        slider(fillSetting, 14, ((Controls.fillLitres - 13.0) * 2).roundToInt(),
            { "Monitor fill setting: %.1f L".format(13.0 + it / 2.0) }) {
            Controls.fillLitres = 13.0 + it / 2.0
        }

        // the bike profile's factors, logarithmic for the speed: 1/2 at the left, 1 in the middle, 2 at the right
        factorBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        slider(factorBox, 200, ((ln(Controls.speedFactor) / ln(2.0) + 1.0) * 100).roundToInt(), {
            val f = 2.0.pow(it / 100.0 - 1.0)
            "Speed factor x%.3f: power sent = shown x %.2f".format(f, f * f * f)
        }) { Controls.speedFactor = 2.0.pow(it / 100.0 - 1.0) }
        slider(factorBox, 200, ((Controls.cadenceFactor - 2.0) * 100).roundToInt(),
            { "Cadence factor x%.2f: cadence sent = stroke rate x this".format(2.0 + it / 100.0) }) {
            Controls.cadenceFactor = 2.0 + it / 100.0
        }

        val wheelEdit = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setTextSize(TypedValue.COMPLEX_UNIT_PX, tBtn * 0.8f)
            setTextColor(Color.WHITE)
            setText(Controls.wheelMm.toString())
            gravity = Gravity.CENTER
            // keep the page visible while typing: no full-screen keyboard editor in landscape
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) {
                    val mm = s?.toString()?.toIntOrNull() ?: return
                    if (mm in 1000..3000) {
                        Controls.wheelMm = mm
                        Controls.save(this@MainActivity)
                        TrainingService.current?.ant?.wheelM = mm / 1000.0
                    }
                }
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            })
        }
        wheelSetting = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(small(Color.rgb(170, 170, 170)).apply { text = "Wheel circumference (mm), for speed sensors" },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f))
            addView(wheelEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        hrPreferButton = Button(this).dark(tBtn * 0.85f).apply {
            setOnClickListener {
                Controls.preferBleHr = !Controls.preferBleHr
                Controls.save(context)
                LiveValues.shared.preferBleHr = Controls.preferBleHr
            }
        }
        statusText = small()
        infoText = small()
        val readOnly = small(Color.rgb(130, 130, 130), tSmall * 0.9f).apply {
            text = "Read-only: nothing is sent to your sensors (Bluetooth HR: only 'send me updates')."
        }
        pagesView = small(Color.rgb(150, 150, 150), tSmall * 0.85f).apply { typeface = Typeface.MONOSPACE }
        logView = small(Color.rgb(190, 190, 190), tSmall * 0.8f).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.BOTTOM
        }
        // controls on the left, "Dim screen" under the broadcast button; on the right the setting of the mode, then the messages
        val setupControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(connectButton, weight(1.0f)); gap(connectButton)
            addView(watchButton, weight(1.0f)); gap(watchButton)
            addView(garminButton, weight(1.0f)); gap(garminButton)
            addView(profileButton, weight(1.0f))
            addView(dimCheck, weight(0.7f)) // below the broadcast button (user's wish)
            addView(hrPreferButton, weight(1.0f))
        }
        val setupMessages = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val above = (h * 0.015f).toInt() // keeps the setting clear of the top row
            addView(fillSetting, weight(1.5f).apply { topMargin = above }) // only one of these two shows
            addView(wheelSetting, weight(1.5f).apply { topMargin = above })
            addView(factorBox, weight(2.0f)) // the bike profile's factors, only with the bike profile
            addView(statusText, weight(2.2f)) // room for the export / recovery message (4 lines)
            addView(infoText, weight(1.4f))
            addView(readOnly, weight(0.8f))
            addView(pagesView, weight(1.2f))
            addView(logView, weight(1.6f))
        }
        setupPage = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(side, 0, side, 0)
            addView(setupControls, column(1f))
            addView(setupMessages, column(1f).apply { leftMargin = side * 2 })
        }

        // ---------- train page ----------
        trainPage = TrainPage(this, h) { TrainingService.current }

        // ---------- live page ----------
        recordButton = Button(this).dark(tBtn * 1.1f).apply { setOnClickListener { onRecord() } }
        antLive = LiveView(this) { TrainingService.current }
        rowView = RowView(this) { TrainingService.current }
        // the sliders sit in the same two rows as the values: what belongs to the stroke rate on top, to the speed below
        fun box() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val strokeRow = box()
        val speedRow = box()
        slider(strokeRow, 120, (Controls.strokeRate * 2).roundToInt(),
            { "Simulated stroke rate %.1f spm".format(it / 2.0) }) { Controls.strokeRate = it / 2.0 }
        // pace from 3:00 (slow, left) to 1:30 (fast, right) in one-second steps; speed and power follow from it
        refreshPaceLabel = slider(speedRow, 90, 180 - Controls.paceS, {
            val pace = 180 - it
            "Simulated pace %d:%02d /500 m = %d W".format(pace / 60, pace % 60, rowingPowerW(500.0 / pace, Controls.fillLitres))
        }) { Controls.paceS = 180 - it }
        pauseButton = Button(this).dark(tBtn * 1.1f).apply { setOnClickListener { TrainingService.current?.togglePause() } }
        sliderColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val firstTop = RowView.FIRST_ROW - RowView.ROW_ABOVE
            val secondTop = RowView.SECOND_ROW - RowView.ROW_ABOVE
            fun space(share: Float) = addView(View(context), weight(share))
            space(firstTop)
            addView(strokeRow, weight(RowView.ROW_HEIGHT))
            space(secondTop - firstTop - RowView.ROW_HEIGHT)
            addView(speedRow, weight(RowView.ROW_HEIGHT))
            space(1f - secondTop - RowView.ROW_HEIGHT)
        }
        rowPage = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(rowView, bannerColumn())
            addView(sliderColumn, tabsColumn())
        }
        // along the lower edge: recording as wide as the banner, under the values; Pause under the tabs
        val liveButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(recordButton, bannerColumn())
            addView(pauseButton, tabsColumn())
        }
        livePage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(antLive, weight(6.5f)) // the dashboard of the mode fills the page above the buttons
            addView(rowPage, weight(6.5f))
            addView(liveButtons, weight(1.0f)); gap(liveButtons)
        }

        // ---------- navigation ----------
        tabs = listOf("Setup", "Train", "Live").mapIndexed { n, name ->
            Button(this).dark().apply { text = name; setOnClickListener { show(n) } }
        }
        // the banner and the tabs share the top row: height is scarce in landscape
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(strip, bannerColumn())
            for (tab in tabs) addView(tab, column(TAB_WEIGHT).apply { leftMargin = tabGap })
        }
        val pages = FrameLayout(this).apply {
            for (view in listOf(setupPage, trainPage, livePage)) {
                addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(top, weight(0f, (h * 0.05f).toInt()))
            addView(pages, weight(1f))
            // keep clear of the system bars (the app draws edge to edge on newer Android)
            setOnApplyWindowInsetsListener { v, ins ->
                if (Build.VERSION.SDK_INT >= 30) {
                    // the camera cut-out sits on a side in landscape
                    val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(b.left, b.top, b.right, b.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
                }
                ins
            }
        }
        setContentView(root)
        show(0)

        // swipe left/right to change page
        gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null || onSlider(e1)) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > dm.widthPixels * 0.25f && abs(dx) > abs(dy) * 1.5f) {
                    show(page + if (dx < 0) 1 else -1)
                    return true
                }
                return false
            }
        })

        val filter = IntentFilter(ACTION_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(permissionReceiver, filter)
        ui.post(tick)
        recoverUnfinished()
    }

    override fun onStart() {
        super.onStart()
        Watch.screen(this, true)
    }

    override fun onStop() {
        Watch.screen(this, false) // a running session keeps the watch connected
        super.onStop()
    }

    override fun onDestroy() {
        // the session service keeps running on purpose; only the UI goes away
        ui.removeCallbacks(tick)
        unregisterReceiver(permissionReceiver)
        super.onDestroy()
    }

    // ---------- session ----------
    private fun onConnect() {
        if (TrainingService.current != null) {
            stopService(Intent(this, TrainingService::class.java))
            say("session stopped")
            return
        }
        val mode = detectMode()
        val wanted = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (mode.broadcasts) wanted += Manifest.permission.BLUETOOTH_ADVERTISE
            wanted += Manifest.permission.BLUETOOTH_CONNECT
            wanted += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        withPermissions(wanted) {
            if (mode.broadcasts && Build.VERSION.SDK_INT >= 31 &&
                !granted(Manifest.permission.BLUETOOTH_ADVERTISE)) say("Bluetooth permission denied: cannot broadcast")
            else openUsb()
        }
    }

    /** Asks for the USB permission of whatever is plugged in, then starts the session. */
    private fun openUsb() {
        val device: UsbDevice? = UsbS4.find(usbManager) ?: UsbAnt.find(usbManager)
        if (device == null || usbManager.hasPermission(device)) {
            startSession()
        } else {
            val intent = Intent(ACTION_PERMISSION).setPackage(packageName)
            val pi = PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_MUTABLE)
            usbManager.requestPermission(device, pi)
            say("requesting USB permission...")
        }
    }

    private fun startSession() {
        Controls.save(this)
        TrainingService.error = null
        val mode = detectMode()
        startForegroundService(Intent(this, TrainingService::class.java).putExtra(TrainingService.EXTRA_MODE, mode.kind))
        say("starting ${mode.title}...", 3)
    }

    private fun onRecord() {
        val s = TrainingService.current ?: return
        if (!s.recording) {
            s.startRecording()
            return
        }
        val file = s.stopRecording() ?: return
        show(0)
        say("exporting ...", 60)
        val app = applicationContext
        val preferBle = Controls.preferBleHr
        Thread {
            val msg = RideExport.export(app, file, preferBle, recovered = false)
            ui.post { say(msg, 60) }
        }.start()
    }

    /**
     * At app start, before any session: a recording that was never stopped (app killed, phone died) is exported from
     * its file. Nothing happens while a session is running, because it owns its file.
     */
    private fun recoverUnfinished() {
        if (TrainingService.current != null) return
        val dir = getExternalFilesDir(null) ?: return
        val parts = RideLog.unfinished(dir)
        if (parts.isEmpty()) return
        val app = applicationContext
        val preferBle = Controls.preferBleHr
        val files = parts.map { RideLog.finish(it) } // renamed first, so each one is looked at once
        Thread {
            val results = files.map { RideExport.export(app, it, preferBle, recovered = true) }
            ui.post { say(results.joinToString("\n"), 90) }
        }.start()
    }

    // ---------- permissions ----------
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun withPermissions(wanted: List<String>, then: () -> Unit) {
        val missing = wanted.filter { !granted(it) }
        if (missing.isEmpty()) {
            then()
            return
        }
        afterPermissions = then
        requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        val then = afterPermissions
        afterPermissions = null
        then?.invoke()
    }

    // ---------- heart rate watch ----------
    /** Searches for Bluetooth heart rate sensors and lets the user tap one; it is remembered. */
    private fun chooseWatch() {
        val wanted = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        withPermissions(wanted) {
            if (wanted.all { granted(it) }) showWatchList() else say("Bluetooth permission denied: cannot search")
        }
    }

    private fun showWatchList() {
        val found = LinkedHashMap<String, String>() // address -> name
        val rows = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        val scan = HeartRateScan(this) { address, name ->
            ui.post {
                if (found[address] == null || (found[address]!!.isEmpty() && name.isNotEmpty())) {
                    found[address] = name
                    rows.clear()
                    rows.addAll(found.map { (a, n) -> n.ifEmpty { a } })
                }
            }
        }
        if (!scan.start()) {
            say("Cannot search: is Bluetooth on?")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Switch on heart rate broadcast on the watch, then tap it")
            .setAdapter(rows) { _, i ->
                val address = found.keys.elementAt(i)
                useWatch(address, found[address] ?: "")
            }
            .setNeutralButton("Use none") { _, _ -> useWatch("", "") }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { scan.stop() }
            .show()
    }

    private fun useWatch(address: String, name: String) {
        Controls.hrAddress = address
        Controls.hrName = name
        Controls.save(this)
        Watch.restart(this)
    }

    // ---------- screen ----------
    private fun setBrightness(level: Float) {
        val lp = window.attributes
        lp.screenBrightness = level
        window.attributes = lp
    }

    /**
     * Setting "Dim screen when idle": off by default. When on, the screen drops to a very low brightness after
     * [DIM_AFTER_MS] without a touch; any touch brings the normal brightness back at once. The screen itself
     * never turns off (the app holds it on).
     */
    private fun applyDim(on: Boolean) {
        dimEnabled = on
        lastTouchMs = System.currentTimeMillis()
        if (!on && dimmed) {
            setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
            dimmed = false
        }
    }

    /**
     * Opens Garmin Connect's import page in Chrome (the Garmin Connect app itself cannot import activity files: it
     * treats a .fit as a course). The user then picks the exported file from Downloads. A plain link: no password,
     * no internet access in this app. Chrome is named explicitly so Garmin's app does not claim the link; without
     * Chrome the default browser is used.
     */
    private fun openGarminImportPage() {
        val uri = android.net.Uri.parse(GARMIN_IMPORT_URL)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage("com.android.chrome"))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (e2: Exception) {
                say("No browser could open the Garmin import page: ${e2.message}", 30)
            }
        }
    }

    companion object {
        const val PAGE_LIVE = 2
        val PAUSED_COLOR = Color.rgb(110, 80, 0)
        const val STRIP_WEIGHT = 5f   // widths in the top row: the banner and each tab
        const val TAB_WEIGHT = 0.8f
        const val ACTION_PERMISSION = "app.antlogger.USB_PERMISSION"
        const val DIM_AFTER_MS = 15_000L
        const val GARMIN_IMPORT_URL = "https://connect.garmin.com/app/import-data"
    }
}
