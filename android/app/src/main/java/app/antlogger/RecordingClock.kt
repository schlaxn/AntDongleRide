package app.antlogger

/** The time a recording has actually run, which is what the screens and the plan count: pauses are left out. */
class RecordingClock(private val startMs: Long) {
    @Volatile private var pausedSinceMs: Long? = null
    private var pausedMs = 0L

    val paused: Boolean get() = pausedSinceMs != null

    fun pause(nowMs: Long) {
        if (pausedSinceMs == null) pausedSinceMs = nowMs
    }

    fun resume(nowMs: Long) {
        val since = pausedSinceMs ?: return
        pausedMs += nowMs - since
        pausedSinceMs = null
    }

    /** Milliseconds recorded up to [nowMs]; it stands still during a pause. */
    fun activeMs(nowMs: Long): Long = (pausedSinceMs ?: nowMs) - startMs - pausedMs
}
