package app.antlogger

import java.io.File
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The recording on disk, the same for every mode: one CSV line per sample (`ts_ms,devtype,devnum,metric,value`),
 * flushed once a second. While recording the file ends in `.csv.part`; stopping renames it to `.csv`. A `.part` left
 * behind (app killed, phone died) is an unfinished recording, exported at the next start.
 */
class RideLog private constructor(private val part: File) {
    private var writer: Writer? = part.bufferedWriter().also { it.write(HEADER + "\n") }

    @Synchronized
    fun add(samples: List<Sample>) {
        val w = writer ?: return
        for (s in samples) w.write("${s.tsMs},${s.devType},${s.devNum},${s.metric},${s.value}\n")
    }

    @Synchronized
    fun flush() {
        writer?.flush()
    }

    /** Ends the recording and returns the finished file. */
    @Synchronized
    fun close(): File {
        writer?.close()
        writer = null
        return finish(part)
    }

    companion object {
        const val HEADER = "ts_ms,devtype,devnum,metric,value"
        private const val SUFFIX = ".part"

        fun start(dir: File, mode: Mode, nowMs: Long): RideLog {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
            return RideLog(File(dir, "samples_${stamp}_${mode.kind}.csv$SUFFIX"))
        }

        /** Gives an unfinished file its final name. */
        fun finish(part: File): File {
            val done = File(part.parentFile, part.name.removeSuffix(SUFFIX))
            return if (part.renameTo(done)) done else part
        }

        fun unfinished(dir: File): List<File> =
            dir.listFiles { f -> f.name.startsWith("samples_") && f.name.endsWith(".csv$SUFFIX") }
                ?.sortedBy { it.name } ?: emptyList()

        /** The mode a recording file was made in, from its name. */
        fun modeOf(file: File): Mode? = Mode.ofKind(file.name.substringBefore(".csv").substringAfterLast('_'))

        /** Reads the samples back; a cut-off last line is skipped. */
        fun read(file: File): List<Sample> = file.useLines { lines ->
            lines.mapNotNull { line ->
                val p = line.split(',')
                if (p.size != 5) return@mapNotNull null
                Sample(
                    p[0].toLongOrNull() ?: return@mapNotNull null, p[1].toIntOrNull() ?: return@mapNotNull null,
                    p[2].toIntOrNull() ?: return@mapNotNull null, p[3], p[4].toDoubleOrNull() ?: return@mapNotNull null,
                )
            }.toList()
        }
    }
}
