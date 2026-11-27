package app.antlogger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * Foreground service that owns the [Training] session, so recording and broadcasting continue with the screen off or
 * the app in the background. The activity starts and stops it and polls [current].
 */
class TrainingService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (current != null) return START_NOT_STICKY
        val mode = Mode.ofKind(intent?.getStringExtra(EXTRA_MODE) ?: "") ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        Controls.load(this)
        var training: Training? = null
        try {
            foreground(mode)
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mytraining:session")
                .also { it.acquire() }
            training = Training(this, mode, main)
            training.start()
            current = training
            error = null
        } catch (e: Exception) {
            training?.stop()
            error = "Could not start: ${e.message}"
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun foreground(mode: Mode) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Training session", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("MyTraining")
            .setContentText("${mode.title} session running")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        current?.let { t ->
            // a session ended while recording (the system stopping the service): still write the .fit
            t.stopRecording()?.let { file ->
                val app = applicationContext
                val preferBle = Controls.preferBleHr
                Thread { RideExport.export(app, file, preferBle, recovered = false) }.start()
            }
            t.stop()
        }
        current = null
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MODE = "mode"
        private const val CHANNEL = "session"

        @Volatile var current: Training? = null

        /** Why the last start failed, for the screen. */
        @Volatile var error: String? = null
    }
}
