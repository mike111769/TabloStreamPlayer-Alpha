package com.tablostream.player

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class OfflineGuideSnapshot(
    val channels: List<OtaChannel>,
    val airings: List<ProgramAiring>,
    val savedAtMs: Long,
    val serverGuideLastUpdate: String
)

/**
 * One identity-scoped, atomic snapshot of the complete local Tablo guide.
 * Stale data is retained indefinitely; refreshes may replace it only with a complete snapshot.
 */
class OfflineGuideStore(context: Context) {
    private val file = File(context.filesDir, "offline-guide-v2.json")
    private val atomicFile = AtomicFile(file)

    @Synchronized
    fun read(identity: GuideCacheIdentity): OfflineGuideSnapshot? {
        return try {
        val cachedBytes = atomicFile.openRead().use { it.readBytes() }
        if (cachedBytes.size.toLong() !in 1L..MAX_CACHE_BYTES) return null
        val root = JSONObject(String(cachedBytes, Charsets.UTF_8))
        val schema = root.optInt("schema")
        if (schema !in LEGACY_SCHEMA_VERSION..SCHEMA_VERSION ||
            !root.optBoolean("complete", false) ||
            root.optString("identity") != identity.fingerprint()) return null
        val savedAt = root.optLong("savedAtMs", 0L)
        if (savedAt <= 0L || savedAt > System.currentTimeMillis() + CLOCK_SKEW_TOLERANCE_MS) return null
        val channelsJson = root.optJSONArray("channels") ?: return null
        val airingsJson = root.optJSONArray("airings") ?: return null
        if (channelsJson.length() == 0 || airingsJson.length() == 0 ||
            channelsJson.length() != root.optInt("channelCount", -1) ||
            airingsJson.length() != root.optInt("airingCount", -1)) return null

        val channels = ArrayList<OtaChannel>(channelsJson.length())
        for (i in 0 until channelsJson.length()) {
            val item = channelsJson.optJSONObject(i) ?: return null
            val id = item.optString("identifier")
            val callSign = item.optString("callSign")
            if (id.isBlank() || callSign.isBlank()) return null
            val cloudIdentifier = if (schema >= CLOUD_IDENTIFIER_SCHEMA_VERSION) item.optString("cloudIdentifier") else ""
            channels += OtaChannel(id, item.optInt("major"), item.optInt("minor"), callSign,
                item.optString("network"), item.optString("logoUrl"), cloudIdentifier)
        }
        if (channels.map(OtaChannel::identifier).distinct().size != channels.size) return null

        val airings = ArrayList<ProgramAiring>(airingsJson.length())
        for (i in 0 until airingsJson.length()) {
            val item = airingsJson.optJSONObject(i) ?: return null
            val path = item.optString("path")
            val channelId = item.optString("channelId")
            val start = item.optLong("startMs", 0L)
            val duration = item.optLong("durationMs", 0L)
            val title = item.optString("title")
            if (path.isBlank() || channelId.isBlank() || start <= 0L || duration <= 0L || title.isBlank()) return null
            airings += ProgramAiring(path, channelId, start, duration, title,
                item.optString("subtitle"), item.optString("description"),
                item.optString("seriesPath"))
        }
        if (airings.map(ProgramAiring::path).distinct().size != airings.size) return null
        DiagnosticLogger.log("OFFLINE_CACHE", "GUIDE_CACHE_STRUCTURE_VALIDATED",
            "schema=$schema channels=${channels.size} airings=${airings.size}")
        var normalizedCount = 0
        val displayAirings = airings.map { airing ->
            val title = normalizeGuideText(airing.title).ifBlank { "Program information unavailable" }
            val subtitle = normalizeGuideSubtitle(airing.subtitle)
            val description = normalizeGuideText(airing.description)
            if (title != airing.title || subtitle != airing.subtitle || description != airing.description) normalizedCount++
            airing.copy(title = title, subtitle = subtitle, description = description)
        }
        if (normalizedCount > 0) DiagnosticLogger.log("OFFLINE_CACHE", "CACHED_GUIDE_TEXT_NORMALIZED",
            "airingsChanged=$normalizedCount fields=title,subtitle,description")
        OfflineGuideSnapshot(channels, displayAirings, savedAt,
            root.optString("serverGuideLastUpdate"))
    } catch (e: Exception) {
        DiagnosticLogger.warn("OFFLINE_CACHE", "GUIDE_CACHE_READ_FAILED", "cache=offline-guide-v2", e)
        null
        }
    }

    @Synchronized
    fun write(
        identity: GuideCacheIdentity,
        channels: List<OtaChannel>,
        airings: List<ProgramAiring>,
        savedAtMs: Long,
        serverGuideLastUpdate: String = ""
    ) {
        require(savedAtMs > 0L)
        val normalizedAirings = airings.map { airing ->
            airing.copy(
                title = normalizeGuideText(airing.title).ifBlank { "Program information unavailable" },
                subtitle = normalizeGuideSubtitle(airing.subtitle),
                description = normalizeGuideText(airing.description)
            )
        }
        require(channels.isNotEmpty() && normalizedAirings.isNotEmpty()) {
            "Refusing to replace the offline guide with an empty snapshot."
        }
        require(channels.map(OtaChannel::identifier).distinct().size == channels.size) {
            "Guide snapshot contains duplicate channel identifiers."
        }
        require(normalizedAirings.map(ProgramAiring::path).distinct().size == normalizedAirings.size) {
            "Guide snapshot contains duplicate program paths."
        }
        require(channels.all { it.identifier.isNotBlank() && it.callSign.isNotBlank() })
        require(normalizedAirings.all {
            it.path.isNotBlank() && it.channelId.isNotBlank() && it.startMs > 0L &&
                it.durationMs > 0L && it.title.isNotBlank()
        })

        val channelArray = JSONArray()
        channels.forEach { channel ->
            channelArray.put(JSONObject()
                .put("identifier", channel.identifier).put("major", channel.major).put("minor", channel.minor)
                .put("callSign", channel.callSign).put("network", channel.network)
                .put("logoUrl", channel.logoUrl).put("cloudIdentifier", channel.cloudIdentifier))
        }
        val airingArray = JSONArray()
        normalizedAirings.forEach { airing ->
            airingArray.put(JSONObject()
                .put("path", airing.path).put("channelId", airing.channelId).put("startMs", airing.startMs)
                .put("durationMs", airing.durationMs).put("title", airing.title)
                .put("subtitle", airing.subtitle).put("description", airing.description)
                .put("seriesPath", airing.seriesPath))
        }
        val bytes = JSONObject()
            .put("schema", SCHEMA_VERSION).put("complete", true).put("identity", identity.fingerprint())
            .put("savedAtMs", savedAtMs).put("serverGuideLastUpdate", serverGuideLastUpdate)
            .put("channelCount", channels.size).put("airingCount", normalizedAirings.size)
            .put("channels", channelArray).put("airings", airingArray)
            .toString().toByteArray(Charsets.UTF_8)
        require(bytes.size.toLong() <= MAX_CACHE_BYTES) {
            "Complete guide snapshot exceeds the cache size limit."
        }

        val output = atomicFile.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            atomicFile.finishWrite(output)
            DiagnosticLogger.log("OFFLINE_CACHE", "GUIDE_CACHE_COMMITTED",
                "channels=${channels.size} airings=${normalizedAirings.size} bytes=${bytes.size} complete=true")
        } catch (e: Exception) {
            atomicFile.failWrite(output)
            DiagnosticLogger.error("OFFLINE_CACHE", "GUIDE_CACHE_COMMIT_FAILED", e)
            throw e
        }
    }

    companion object {
        private const val LEGACY_SCHEMA_VERSION = 3
        private const val CLOUD_IDENTIFIER_SCHEMA_VERSION = 4
        private const val SCHEMA_VERSION = 6
        private const val MAX_CACHE_BYTES = 32L * 1024L * 1024L
        private const val CLOCK_SKEW_TOLERANCE_MS = 5L * 60L * 1000L
    }
}
