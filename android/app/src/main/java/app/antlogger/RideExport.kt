package app.antlogger

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** From a recording file to a .fit in the app folder and in the phone's Downloads. Call from a background thread. */
object RideExport {
    /** A .fit is named after its mode and start time: row_..., ride_... (ANT+) or sim_... (not a real workout). */
    fun fitName(mode: Mode, startMs: Long) =
        "${mode.kind}_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startMs))}.fit"

    /** Exports [log] and returns a short text for the screen. */
    fun export(context: Context, log: File, preferBleHr: Boolean, recovered: Boolean): String = try {
        val samples = RideLog.read(log)
        val mode = RideLog.modeOf(log) ?: Mode.ANT
        val startMs = samples.minOfOrNull { it.tsMs }
        if (startMs == null) "nothing to export in ${log.name}"
        else {
            val fit = File(log.parentFile, fitName(mode, startMs))
            val r = FitExporter.export(samples, fit, mode, preferBleHr)!!
            val where = copyToDownloads(context, fit)
            val facts = listOfNotNull(
                "%d:%02d".format(r.seconds / 60, r.seconds % 60),
                r.distanceM?.let { "${it.toInt()} m" },
                r.avgPower?.let { "avg $it W" },
                r.avgHr?.let { "HR avg $it max ${r.maxHr}" } ?: "no heart rate",
            ).joinToString(", ")
            (if (recovered) "RECOVERED unfinished recording: " else "Exported ") +
                "${fit.name} ($facts). $where. To upload: tap the Garmin button and choose it."
        }
    } catch (e: Exception) {
        "EXPORT ERROR: ${e.message}"
    }

    /** Makes the .fit visible in the phone's Downloads folder (Android 10+), ready for upload. */
    private fun copyToDownloads(context: Context, src: File): String {
        if (Build.VERSION.SDK_INT < 29) return "Saved in the app folder only"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, src.name)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return "Could not write to Downloads"
        resolver.openOutputStream(uri)?.use { o -> src.inputStream().use { it.copyTo(o) } }
        return "Copied to Downloads/${src.name}"
    }
}
