package dev.ragnarok.fenrir.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.ragnarok.fenrir.BuildConfig
import dev.ragnarok.fenrir.model.Audio
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Bounded, daily-rotated, local-only flight recorder. No URLs, tokens, titles or file paths in records. */
object PlaybackTrace {
    private const val TAG = "FenrirPlayback"
    private const val MAX_BYTES = 4L * 1024 * 1024
    private const val MAX_SEGMENTS_PER_DAY = 4
    internal const val RETENTION_DAYS = 14L
    private const val DAY_MS = 86_400_000L
    private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    private val DATED_FILE_REGEX = Regex("""^playback-(\d{4}-\d{2}-\d{2})(?:\.(\d+))?\.jsonl$""")
    private val LEGACY_FILE_REGEX = Regex("""^playback-([0-9]+)\.jsonl$""")

    private val process = UUID.randomUUID().toString()
    private val sequence = AtomicLong()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var started = false // IO thread only
    private var lastPrunedDay: LocalDate? = null // IO thread only

    fun token(value: String?): String {
        if (value == null) return "none"
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return buildString(24) {
            for (i in 0 until 12) {
                val b = bytes[i].toInt() and 255
                append(hex[b ushr 4]); append(hex[b and 15])
            }
        }
    }

    fun audio(audio: Audio?): String = audio?.let { token(PersistentShuffle.keyOf(it)) } ?: "none"

    // Different VK IDs / online+local entries for the same named recording remain
    // distinguishable by track token, but can now be correlated without exposing titles.
    fun recording(audio: Audio?): String = audio?.let {
        token((it.artist.orEmpty().trim() + "|" + it.title.orEmpty().trim()).lowercase(java.util.Locale.ROOT))
    } ?: "none"

    internal fun directory(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "playback-debug").apply { mkdirs() }

    private fun localDateFor(wallMs: Long): LocalDate =
        Instant.ofEpochMilli(wallMs).atZone(ZoneId.systemDefault()).toLocalDate()

    fun event(context: Context, event: String, vararg fields: kotlin.Pair<String, Any?>) {
        // Freeze values on caller thread; writer never reads mutable player/Audio objects.
        val app = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val record = JSONObject().put("schema", 1).put("process", process)
            .put("seq", sequence.incrementAndGet()).put("wallMs", nowMs)
            .put("elapsedMs", SystemClock.elapsedRealtime()).put("event", event)
        fields.forEach { (key, value) -> record.put(key, value ?: JSONObject.NULL) }
        val line = record.toString() + "\n"
        io.execute {
            try {
                val dir = directory(app)
                val today = localDateFor(nowMs)
                if (lastPrunedDay != today) {
                    lastPrunedDay = today
                    pruneExpired(dir, today, nowMs)
                }
                if (!started) {
                    started = true
                    write(
                        dir,
                        JSONObject().put("schema", 1).put("event", "process_start")
                            .put("process", process).put("version", BuildConfig.VERSION_NAME)
                            .put("versionCode", BuildConfig.VERSION_CODE).put("debug", BuildConfig.DEBUG)
                            .put("wallMs", nowMs).toString() + "\n",
                        today
                    )
                }
                write(dir, line, today)
            } catch (e: Exception) {
                // Never interrupt playback for diagnostics, and never log exception messages/URLs.
                Log.w(TAG, "trace write failed: ${e.javaClass.simpleName}")
            }
        }
    }

    internal fun write(dir: File, line: String, day: LocalDate) {
        val prefix = "playback-${day.format(DATE_FORMAT)}"
        val current = File(dir, "$prefix.jsonl")
        if (current.length() + line.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            File(dir, "$prefix.${MAX_SEGMENTS_PER_DAY - 1}.jsonl").delete()
            for (i in MAX_SEGMENTS_PER_DAY - 2 downTo 1) {
                val from = File(dir, "$prefix.$i.jsonl")
                if (from.exists()) from.renameTo(File(dir, "$prefix.${i + 1}.jsonl"))
            }
            if (current.exists()) current.renameTo(File(dir, "$prefix.1.jsonl"))
        }
        current.appendText(line, Charsets.UTF_8)
    }

    internal fun pruneExpired(dir: File, today: LocalDate, nowMs: Long) {
        val children = dir.listFiles() ?: return
        for (file in children) {
            if (!file.isFile) continue
            val name = file.name
            val dated = DATED_FILE_REGEX.matchEntire(name)
            if (dated != null) {
                val parsed = try {
                    LocalDate.parse(dated.groupValues[1], DATE_FORMAT)
                } catch (_: Exception) {
                    null
                }
                if (parsed != null && ChronoUnit.DAYS.between(parsed, today) >= RETENTION_DAYS) {
                    file.delete()
                }
                continue
            }
            if (LEGACY_FILE_REGEX.matches(name)) {
                val ageMs = nowMs - file.lastModified()
                if (ageMs >= RETENTION_DAYS * DAY_MS) {
                    file.delete()
                }
            }
        }
    }

    internal fun listOrderedFiles(dir: File): List<File> {
        val children = dir.listFiles()?.filter { it.isFile } ?: return emptyList()
        val legacy = ArrayList<kotlin.Pair<Int, File>>()
        val dated = ArrayList<Triple<LocalDate, Int, File>>()
        for (f in children) {
            val mDated = DATED_FILE_REGEX.matchEntire(f.name)
            if (mDated != null) {
                val d = try {
                    LocalDate.parse(mDated.groupValues[1], DATE_FORMAT)
                } catch (_: Exception) {
                    null
                } ?: continue
                val seg = mDated.groupValues[2].toIntOrNull() ?: 0
                dated.add(Triple(d, seg, f))
                continue
            }
            val mLegacy = LEGACY_FILE_REGEX.matchEntire(f.name)
            if (mLegacy != null) {
                val idx = mLegacy.groupValues[1].toIntOrNull() ?: continue
                legacy.add(idx to f)
            }
        }
        // Chronological order: oldest legacy (3->0), then oldest date -> newest date,
        // and within a day: oldest rolled segment (N->1) -> active file (0).
        legacy.sortByDescending { it.first }
        dated.sortWith(compareBy<Triple<LocalDate, Int, File>> { it.first }.thenByDescending { it.second })
        return buildList(legacy.size + dated.size) {
            legacy.forEach { add(it.second) }
            dated.forEach { add(it.third) }
        }
    }

    /** Manually clears all stored playback diagnostic files and cached ZIP exports. */
    fun clear(context: Context, callback: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext
        io.execute {
            val ok = try {
                directory(app).listFiles()?.forEach { it.deleteRecursively() }
                File(app.cacheDir, "playback-debug").deleteRecursively()
                started = false
                lastPrunedDay = null
                true
            } catch (e: Exception) {
                Log.w(TAG, "trace clear failed: ${e.javaClass.simpleName}")
                false
            }
            if (callback != null) {
                main.post { callback(ok) }
            }
        }
    }

    /** Same executor: ZIP includes every record queued before the export request. */
    fun export(context: Context, callback: (File?) -> Unit) {
        val app = context.applicationContext
        event(app, "export")
        io.execute {
            val result = try {
                val dir = directory(app)
                val nowMs = System.currentTimeMillis()
                pruneExpired(dir, localDateFor(nowMs), nowMs)
                val exportDir = File(app.cacheDir, "playback-debug").apply { mkdirs() }
                val zip = File(exportDir, "fenrir-playback-debug.zip")
                ZipOutputStream(zip.outputStream()).use { out ->
                    for (file in listOrderedFiles(dir)) {
                        out.putNextEntry(ZipEntry(file.name))
                        file.inputStream().use { it.copyTo(out) }
                        out.closeEntry()
                    }
                }
                zip
            } catch (e: Exception) {
                Log.w(TAG, "trace export failed: ${e.javaClass.simpleName}")
                null
            }
            main.post { callback(result) }
        }
    }
}
