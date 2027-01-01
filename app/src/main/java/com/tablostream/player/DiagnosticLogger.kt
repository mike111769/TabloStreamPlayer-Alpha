package com.tablostream.player

import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Structured JSONL diagnostic logger.
 *
 * Logcat writes are immediate; persistent writes are queued to a dedicated daemon thread so
 * playback callbacks never wait for disk I/O. A barrier allows exports/crash handling to flush
 * everything already queued. Files stay private to the app and rotate within a bounded footprint.
 */
object DiagnosticLogger {
    private const val LOG_DIRECTORY = "diagnostics"
    private const val LOG_FILENAME = "diagnostics.jsonl"
    private const val MAX_LOG_BYTES = 4L * 1024L * 1024L
    private const val ROTATED_LOG_COUNT = 5
    private const val QUEUE_CAPACITY = 8192

    private sealed interface QueueItem
    private data class Entry(val line: String) : QueueItem
    private data class Barrier(val latch: CountDownLatch) : QueueItem

    private val lock = Any()
    private val queue = ArrayBlockingQueue<QueueItem>(QUEUE_CAPACITY)
    private val sequence = AtomicLong(0L)
    private val droppedEntries = AtomicLong(0L)
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private val timestampLock = Any()

    @Volatile private var logFile: File? = null
    @Volatile private var initialized = false
    @Volatile private var crashHandlerInstalled = false
    @Volatile private var writerStarted = false
    @Volatile private var sessionId: String = "uninitialized"

    fun initialize(context: android.content.Context) {
        synchronized(lock) {
            if (initialized) return
            try {
                val directory = File(context.applicationContext.filesDir, LOG_DIRECTORY)
                if (!directory.exists() && !directory.mkdirs()) {
                    throw IllegalStateException("Could not create diagnostics directory")
                }
                logFile = File(directory, LOG_FILENAME)
                initialized = true
                startWriter()
            } catch (e: Exception) {
                Log.e("TabloStreamPlayer", "Could not initialize persistent diagnostics", e)
                return
            }
        }
        log("LOGGER", "INITIALIZED", "format=jsonl rotationMiB=4 backups=5 async=true")
    }

    private fun startWriter() {
        if (writerStarted) return
        writerStarted = true
        Thread({
            while (true) {
                try {
                    when (val item = queue.take()) {
                        is Entry -> appendToFile(item.line)
                        is Barrier -> item.latch.countDown()
                    }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                } catch (e: Exception) {
                    Log.e("TabloStreamPlayer", "Persistent diagnostic writer failed", e)
                }
            }
        }, "TabloDiagnosticWriter").apply {
            isDaemon = true
            start()
        }
    }

    fun installCrashHandler() {
        synchronized(lock) {
            if (crashHandlerInstalled) return
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                DiagnosticLogger.error("CRASH", "UNCAUGHT_EXCEPTION thread=${thread.name}", error)
                flush(1200L)
                previous?.uncaughtException(thread, error)
            }
            crashHandlerInstalled = true
        }
        log("CRASH", "HANDLER_INSTALLED", "uncaught exception logging enabled")
    }

    fun beginSession(): String {
        sessionId = UUID.randomUUID().toString()
        log("APP", "SESSION_STARTED", "sessionId=$sessionId")
        return sessionId
    }

    fun logFiles(): List<File> {
        val current = logFile ?: return emptyList()
        return (0..ROTATED_LOG_COUNT).map { index ->
            if (index == 0) current else File(current.parentFile, "$LOG_FILENAME.$index")
        }.filter(File::isFile)
    }

    fun persistentLogPath(): String = logFile?.absolutePath ?: "files/$LOG_DIRECTORY/$LOG_FILENAME"

    fun log(component: String, event: String, detail: String = "") {
        write("I", component, event, detail, null)
    }

    fun warn(component: String, event: String, detail: String = "", throwable: Throwable? = null) {
        write("W", component, event, detail, throwable)
    }

    fun error(component: String, event: String, throwable: Throwable? = null) {
        write("E", component, event, "", throwable)
    }

    /** Waits for all earlier entries to reach the log file; safe to call from export/background work. */
    fun flush(timeoutMs: Long = 2000L): Boolean {
        if (!initialized || !writerStarted) return true
        val latch = CountDownLatch(1)
        return try {
            if (!queue.offer(Barrier(latch), timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)) return false
            latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun write(
        level: String,
        component: String,
        event: String,
        detail: String,
        throwable: Throwable?
    ) {
        val wallTimestamp = synchronized(timestampLock) { timestampFormat.format(Date()) }
        val safeEvent = redact(event)
        val safeDetail = redact(detail)
        val stack = throwable?.stackTraceToString()?.let(::redact).orEmpty()
        val throwableMessage = throwable?.message.orEmpty().let(::redact)
        val eventSequence = sequence.incrementAndGet()
        val droppedBefore = droppedEntries.getAndSet(0L)

        val line = JSONObject().apply {
            put("sequence", eventSequence)
            put("wallTimeUtc", wallTimestamp)
            put("elapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
            put("processId", Process.myPid())
            put("appSessionId", sessionId)
            put("thread", Thread.currentThread().name)
            put("level", level)
            put("component", component)
            put("event", safeEvent)
            put("detail", safeDetail)
            if (droppedBefore > 0L) put("priorPersistentQueueDrops", droppedBefore)
            if (throwable != null) {
                put("exceptionType", throwable.javaClass.name)
                put("exceptionMessage", throwableMessage)
                put("stackTrace", stack)
            }
        }.toString() + "\n"

        val tag = "TSP_${component.uppercase(Locale.US).take(18)}"
        val consoleMessage = "$wallTimestamp session=$sessionId $safeEvent" +
            if (safeDetail.isBlank()) "" else " | $safeDetail"
        when (level) {
            "E" -> Log.e(tag, consoleMessage, throwable)
            "W" -> Log.w(tag, consoleMessage, throwable)
            else -> Log.i(tag, consoleMessage)
        }

        if (initialized && writerStarted && !queue.offer(Entry(line))) {
            droppedEntries.incrementAndGet()
            Log.w("TabloStreamPlayer", "Persistent diagnostic queue full; one event omitted")
        }
    }

    private fun appendToFile(line: String) {
        val target = logFile ?: return
        try {
            synchronized(lock) {
                rotateIfNecessary(target)
                FileOutputStream(target, true).use { output ->
                    output.write(line.toByteArray(Charsets.UTF_8))
                    output.flush()
                    output.fd.sync()
                }
            }
        } catch (e: Exception) {
            Log.e("TabloStreamPlayer", "Failed to persist diagnostic event", e)
        }
    }

    private fun rotateIfNecessary(file: File) {
        if (!file.exists() || file.length() < MAX_LOG_BYTES) return
        File(file.parentFile, "$LOG_FILENAME.$ROTATED_LOG_COUNT").delete()
        for (index in ROTATED_LOG_COUNT - 1 downTo 1) {
            val source = File(file.parentFile, "$LOG_FILENAME.$index")
            val destination = File(file.parentFile, "$LOG_FILENAME.${index + 1}")
            if (source.exists() && !source.renameTo(destination)) {
                Log.w("TabloStreamPlayer", "Could not rotate ${source.name}")
            }
        }
        val firstBackup = File(file.parentFile, "$LOG_FILENAME.1")
        if (!file.renameTo(firstBackup)) Log.w("TabloStreamPlayer", "Could not rotate current diagnostic log")
    }

    fun safeEndpoint(address: String): String {
        return try {
            val url = URL(address)
            var path = url.path
            path = Regex("(?i)(/player/sessions/)[^/]+")
                .replace(path) { "${it.groupValues[1]}[REDACTED]" }
            path = Regex("(?i)(/api/v2/account/)[^/]+(/guide/)")
                .replace(path) { "${it.groupValues[1]}[REDACTED]${it.groupValues[2]}" }
            val port = if (url.port >= 0) ":${url.port}" else ""
            val host = url.host
            val octets = host.split('.').mapNotNull(String::toIntOrNull)
            val privateIpv4 = octets.size == 4 && (
                octets[0] == 10 ||
                    (octets[0] == 192 && octets[1] == 168) ||
                    (octets[0] == 172 && octets[1] in 16..31) ||
                    octets[0] == 127 ||
                    (octets[0] == 169 && octets[1] == 254)
                )
            val safeHost = if (privateIpv4 || host.contains(':') || host.endsWith(".local", true))
                "[LOCAL_HOST]" else host
            val query = if (url.query.isNullOrEmpty()) "" else "?[REDACTED]"
            "host=$safeHost$port path=$path$query"
        } catch (_: Exception) {
            "[ENDPOINT REDACTED]"
        }
    }

    private fun redact(input: String): String {
        var result = input
        result = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
            .replace(result, "[URL REDACTED]")
        result = Regex(
            """(?i)(["']?\b(?:authorization|lighthouse|access[_-]?token|refresh[_-]?token|password|passwd|client[_-]?secret|session[_-]?(?:token|id)|watch[_-]?token|account[_-]?token|token)\b["']?\s*[:=]\s*)("[^"]*"|'[^']*'|[^\s,;}\]]+)"""
        ).replace(result) { "${it.groupValues[1]}[REDACTED]" }
        result = Regex("""(?i)\bBearer\s+[^\s,;]+""").replace(result, "Bearer [REDACTED]")
        result = Regex(
            """(?<![0-9.])(?:10(?:\.\d{1,3}){3}|127(?:\.\d{1,3}){3}|192\.168(?:\.\d{1,3}){2}|172\.(?:1[6-9]|2[0-9]|3[01])(?:\.\d{1,3}){2}|169\.254(?:\.\d{1,3}){2})(?![0-9.])"""
        ).replace(result, "[LOCAL_IP REDACTED]")
        result = Regex("""(?i)(?<![A-Za-z0-9.-])(?:[A-Za-z0-9-]+\.)+[A-Za-z0-9-]+\.(?:local|lan)\b""")
            .replace(result, "[LOCAL_HOST REDACTED]")
        result = Regex("""(?i)(?<![0-9a-f])(?:fe80|fc[0-9a-f]{2}|fd[0-9a-f]{2}):[0-9a-f:%]+""")
            .replace(result, "[LOCAL_IPV6 REDACTED]")
        result = Regex(
            """(?i)(["']details["']\s*:\s*["'])([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(["'])"""
        ).replace(result) { "${it.groupValues[1]}[SESSION ID REDACTED]${it.groupValues[3]}" }
        return result
    }
}
