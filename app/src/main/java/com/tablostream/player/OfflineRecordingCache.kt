package com.tablostream.player

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class OfflineRecordingSnapshot(val recordings: List<TabloRecording>, val savedAtMs: Long)

/** Durable, account/profile/server-scoped cache of recording-library metadata. */
class OfflineRecordingCache(context: Context) {
    private val file = File(context.filesDir, "offline-recordings-v1.json")
    private val atomicFile = AtomicFile(file)

    @Synchronized
    fun read(identity: GuideCacheIdentity): OfflineRecordingSnapshot? {
        return try {
        val cachedBytes = atomicFile.openRead().use { it.readBytes() }
        if (cachedBytes.size.toLong() !in 1L..MAX_CACHE_BYTES) return null
        val root = JSONObject(String(cachedBytes, Charsets.UTF_8))
        if (root.optInt("schema") != SCHEMA_VERSION ||
            !root.optBoolean("complete", false) ||
            root.optString("identity") != identity.fingerprint()) return null
        val savedAt = root.optLong("savedAtMs", 0L)
        val array = root.optJSONArray("recordings") ?: return null
        if (savedAt <= 0L || array.length() != root.optInt("recordingCount", -1)) return null
        val recordings = ArrayList<TabloRecording>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: return null
            val path = item.optString("path")
            val title = normalizeGuideText(item.optString("title"))
            if (path.isBlank() || title.isBlank()) return null
            recordings += TabloRecording(
                path, title, normalizeGuideText(item.optString("subtitle")),
                normalizeGuideText(item.optString("description")),
                item.optLong("recordedAtMs", 0L), item.optLong("durationMs", 0L),
                normalizeGuideText(item.optString("channelName")),
                normalizeGuideText(item.optString("episodeInfo")), item.optBoolean("ready", false)
            )
        }
        OfflineRecordingSnapshot(recordings, savedAt)
    } catch (e: Exception) {
        DiagnosticLogger.warn("OFFLINE_CACHE", "RECORDING_CACHE_READ_FAILED", "cache=offline-recordings-v1", e)
        null
        }
    }

    @Synchronized
    fun write(identity: GuideCacheIdentity, recordings: List<TabloRecording>, savedAtMs: Long) {
        require(savedAtMs > 0L)
        require(recordings.map(TabloRecording::path).distinct().size == recordings.size)
        val normalizedRecordings = recordings.map { recording ->
            recording.copy(
                title = normalizeGuideText(recording.title),
                subtitle = normalizeGuideText(recording.subtitle),
                description = normalizeGuideText(recording.description),
                channelName = normalizeGuideText(recording.channelName),
                episodeInfo = normalizeGuideText(recording.episodeInfo)
            )
        }
        val array = JSONArray()
        normalizedRecordings.forEach { recording ->
            array.put(JSONObject()
                .put("path", recording.path).put("title", recording.title).put("subtitle", recording.subtitle)
                .put("description", recording.description).put("recordedAtMs", recording.recordedAtMs)
                .put("durationMs", recording.durationMs).put("channelName", recording.channelName)
                .put("episodeInfo", recording.episodeInfo).put("ready", recording.ready))
        }
        val bytes = JSONObject()
            .put("schema", SCHEMA_VERSION).put("complete", true).put("identity", identity.fingerprint())
            .put("savedAtMs", savedAtMs).put("recordingCount", normalizedRecordings.size).put("recordings", array)
            .toString().toByteArray(Charsets.UTF_8)
        require(bytes.size.toLong() <= MAX_CACHE_BYTES) { "Recording metadata cache is too large." }
        val output = atomicFile.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            atomicFile.finishWrite(output)
            DiagnosticLogger.log("OFFLINE_CACHE", "RECORDING_CACHE_COMMITTED",
                "recordings=${recordings.size} bytes=${bytes.size}")
        } catch (e: Exception) {
            atomicFile.failWrite(output)
            DiagnosticLogger.error("OFFLINE_CACHE", "RECORDING_CACHE_COMMIT_FAILED", e)
            throw e
        }
    }

    companion object {
        private const val SCHEMA_VERSION = 1
        private const val MAX_CACHE_BYTES = 8L * 1024L * 1024L
    }
}
