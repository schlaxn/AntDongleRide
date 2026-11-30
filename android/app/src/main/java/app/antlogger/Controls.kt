package app.antlogger

import android.content.Context
import android.content.SharedPreferences

/** The user's settings: set on the screen, read by the running session, kept between starts. */
object Controls {
    @Volatile var bike = false            // broadcast as a bike (Cycling Power only) instead of the rower
    @Volatile var speedFactor = 1.0       // bike only: broadcast speed = measured x this (1/2 to 2)
    @Volatile var cadenceFactor = 3.5     // bike only: broadcast cadence = stroke rate x this (2 to 4)
    @Volatile var fillLitres = 17.0       // the monitor's fill setting; it only scales the watts
    @Volatile var paceS = 131             // simulation: pace in seconds per 500 m (3:00 to 1:30)
    @Volatile var strokeRate = 20.0       // simulation
    @Volatile var wheelMm = 2105          // ANT+ speed sensors
    @Volatile var preferBleHr = true      // which heart rate wins when Bluetooth and ANT+ both deliver
    @Volatile var hrAddress = ""          // the chosen Bluetooth heart rate sensor; empty = none
    @Volatile var hrName = ""
    @Volatile var plan = WorkoutPlan.STANDARD // the Train page's interval plan
    @Volatile var planOn = true           // run it with the recording and show it on Live

    fun prefs(context: Context): SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load(context: Context) {
        val p = prefs(context)
        bike = p.getBoolean("bike", false)
        speedFactor = p.getFloat("speed_factor", 1f).toDouble()
        cadenceFactor = p.getFloat("cadence_factor", 3.5f).toDouble()
        fillLitres = p.getFloat("fill", 17f).toDouble()
        paceS = p.getInt("pace_s", 131)
        strokeRate = p.getFloat("stroke_rate", 20f).toDouble()
        wheelMm = p.getInt("wheel_mm", 2105)
        preferBleHr = p.getBoolean("prefer_ble_hr", true)
        hrAddress = p.getString("hr_address", "") ?: ""
        hrName = p.getString("hr_name", "") ?: ""
        plan = WorkoutPlan.decode(p.getString("plan", null))
        planOn = p.getBoolean("plan_on", true)
    }

    fun save(context: Context) {
        prefs(context).edit()
            .putBoolean("bike", bike)
            .putFloat("speed_factor", speedFactor.toFloat())
            .putFloat("cadence_factor", cadenceFactor.toFloat())
            .putFloat("fill", fillLitres.toFloat())
            .putInt("pace_s", paceS)
            .putFloat("stroke_rate", strokeRate.toFloat())
            .putInt("wheel_mm", wheelMm)
            .putBoolean("prefer_ble_hr", preferBleHr)
            .putString("hr_address", hrAddress)
            .putString("hr_name", hrName)
            .putString("plan", plan.encode())
            .putBoolean("plan_on", planOn)
            .apply()
    }
}
