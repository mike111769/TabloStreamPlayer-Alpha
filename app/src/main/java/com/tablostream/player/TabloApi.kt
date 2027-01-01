package com.tablostream.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val CLOUD_HOST = "https://lighthousetv.ewscloud.com"
private const val CLOUD_AGENT = "Tablo-FAST/2.0.0 (Mobile; iPhone; iOS 16.6)"
private const val LOCAL_AGENT = "Tablo-FAST/1.7.0 (Mobile; iPhone; iOS 18.4)"

// These fixed signing values are the same public-app values used by TabloView/tablo-api.
private const val TABLO_HASH_KEY = "6l8jU5N43cEilqItmT3U2M2PFM3qPziilXqau9ys"
private const val TABLO_DEVICE_KEY = "ljpg6ZkwShVv8aI12E2LP55Ep8vq1uYDPvX0DdTB"

private val HTTP_DATE: DateTimeFormatter = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)

data class TabloSession(
    val email: String,
    val accountToken: String,
    val tokenType: String,
    val lighthouseToken: String,
    val localUrl: String,
    val serverId: String,
    val deviceName: String,
    val profileId: String,
    val clientId: String
)

data class OtaChannel(
    val identifier: String,
    val major: Int,
    val minor: Int,
    val callSign: String,
    val network: String,
    val logoUrl: String = "",
    val cloudIdentifier: String = ""
) {
    val displayName: String
        get() = if (major > 0) "$major.$minor  $callSign" else callSign
}

data class TunerSlot(
    val index: Int,
    val inUse: Boolean,
    val recording: Boolean,
    val channelIdentifier: String,
    val channelPath: String,
    val recordingPath: String = ""
)

data class TunerSnapshot(
    val total: Int,
    val busy: Int,
    val recording: Int,
    val slots: List<TunerSlot>
) {
    val free: Int get() = (total - busy).coerceAtLeast(0)
}

data class TabloWatchStream(val playlistUrl: String, val token: String)

class TabloApi(private val context: Context) {
    var session: TabloSession? = CredentialStore.load(context)
        private set

    private val patchHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    fun login(
        email: String,
        password: String,
        onProgress: (String) -> Unit = {}
    ): TabloSession {
        DiagnosticLogger.log(
            "AUTH",
            "LOGIN_START",
            "emailProvided=${email.isNotBlank()} passwordProvided=${password.isNotEmpty()}"
        )
        onProgress("Checking your Tablo email and password…")

        val login = try {
            cloudRequest(
                method = "POST",
                path = "/api/v2/login/",
                body = JSONObject().put("email", email).put("password", password).toString()
            )
        } catch (e: ApiException) {
            if (e.statusCode == 401 || e.statusCode == 403) {
                throw InvalidCredentialsException()
            }
            throw e
        }

        val accessToken = login.getString("access_token")
        val tokenType = login.optString("token_type", "Bearer")
        val authHeader = "$tokenType $accessToken"

        DiagnosticLogger.log("AUTH", "CREDENTIALS_ACCEPTED")
        onProgress("Loading your Tablo account…")
        val account = cloudRequest(
            "GET",
            "/api/v2/account/",
            null,
            mapOf("Authorization" to authHeader)
        )

        val profiles = account.optJSONArray("profiles") ?: JSONArray()
        val devices = account.optJSONArray("devices") ?: JSONArray()

        if (profiles.length() == 0) {
            throw ApiException(0, "No profiles were found on this Tablo account.")
        }
        if (devices.length() == 0) {
            throw ApiException(0, "No Tablo devices were found on this account.")
        }

        DiagnosticLogger.log(
            "AUTH",
            "ACCOUNT_LOADED",
            "profiles=${profiles.length()} devices=${devices.length()}"
        )
        val profile = profiles.getJSONObject(0)
        val device = devices.getJSONObject(0)
        val profileId = profile.getString("identifier")
        val serverId = device.getString("serverId")

        onProgress("Selecting your Tablo device…")
        val select = cloudRequest(
            "POST",
            "/api/v2/account/select/",
            JSONObject().put("pid", profileId).put("sid", serverId).toString(),
            mapOf("Authorization" to authHeader)
        )

        val created = TabloSession(
            email = email,
            accountToken = accessToken,
            tokenType = tokenType,
            lighthouseToken = select.getString("token"),
            localUrl = device.getString("url").trimEnd('/'),
            serverId = serverId,
            deviceName = device.optString("name", "Tablo"),
            profileId = profileId,
            clientId = UUID.randomUUID().toString()
        )

        session = created
        CredentialStore.save(context, created)
        DiagnosticLogger.log(
            "AUTH",
            "LOGIN_COMPLETE",
            "deviceName=${created.deviceName} sessionStored=true"
        )
        return created
    }

    fun signOut() {
        DiagnosticLogger.log("AUTH", "SIGN_OUT")
        session = null
        CredentialStore.clear(context)
    }

    fun fetchOtaChannels(): List<OtaChannel> {
        DiagnosticLogger.log("GUIDE", "CHANNELS_FETCH_START")
        val paths = localRequest("GET", "/guide/channels?lh") as? JSONArray
            ?: throw ApiException(0, "The Tablo did not return its local guide channels.")
        val pathList = jsonPaths(paths).distinct()
        if (pathList.isEmpty()) throw ApiException(0, "The Tablo returned an empty channel path list.")

        val channels = ArrayList<OtaChannel>()
        var failedBatches = 0
        var missingRecords = 0
        var invalidOtaRecords = 0
        var ignoredNonOta = 0
        var httpLogoUrls = 0
        var httpsLogoUrls = 0
        var cloudIdentifierCount = 0
        val batches = pathList.chunked(BATCH_SIZE)
        batches.forEachIndexed { index, batch ->
            try {
                // Match TabloView's local channel-enrichment request so logo metadata is included.
                val response = localRequest("POST", "/batch?lh", JSONArray(batch).toString()) as? JSONObject
                    ?: throw ApiException(0, "The Tablo returned an invalid channel batch.")
                batch.forEach { path ->
                    val item = response.optJSONObject(path)
                    if (item == null) {
                        missingRecords++
                        return@forEach
                    }
                    val info = item.optJSONObject("channel") ?: item
                    val kind = info.optString("source", "ota").lowercase()
                    if (kind != "ota") {
                        ignoredNonOta++
                        return@forEach
                    }
                    val call = info.optString("call_sign").ifBlank {
                        info.optString("callSign").ifBlank { info.optString("name") }
                    }
                    val identifier = path.substringAfterLast('/')
                    if (identifier.isBlank() || call.isBlank()) {
                        invalidOtaRecords++
                        return@forEach
                    }
                    val logoUrl = preferredChannelLogo(info)
                    val cloudIdentifier = info.optString("channel_identifier").trim()
                        .takeUnless { it.isBlank() || it.equals("null", true) }
                        ?: info.optString("channelIdentifier").trim()
                            .takeUnless { it.isBlank() || it.equals("null", true) }.orEmpty()
                    if (cloudIdentifier.isNotBlank()) cloudIdentifierCount++
                    if (logoUrl.startsWith("http://", true)) httpLogoUrls++
                    if (logoUrl.startsWith("https://", true)) httpsLogoUrls++
                    channels += OtaChannel(
                        identifier = identifier,
                        major = info.optInt("major", 0),
                        minor = info.optInt("minor", 0),
                        callSign = call,
                        network = info.optString("network"),
                        logoUrl = logoUrl,
                        cloudIdentifier = cloudIdentifier
                    )
                }
            } catch (e: Exception) {
                failedBatches++
                DiagnosticLogger.error("GUIDE", "CHANNEL_BATCH_FAILED batch=${index + 1} of ${batches.size}", e)
            }
            DiagnosticLogger.log("GUIDE", "CHANNEL_BATCH_PROGRESS",
                "completed=${index + 1} total=${batches.size} resolved=${channels.size}")
        }

        val sorted = channels.sortedWith(compareBy<OtaChannel> { it.major }.thenBy { it.minor }.thenBy { it.callSign })
        DiagnosticLogger.log("GUIDE", "CHANNELS_FETCH_AUDIT",
            "paths=${pathList.size} ota=${sorted.size} ignoredNonOta=$ignoredNonOta " +
                "missing=$missingRecords invalidOta=$invalidOtaRecords failedBatches=$failedBatches " +
                "cloudIdentifiers=$cloudIdentifierCount")
        if (failedBatches > 0 || missingRecords > 0 || invalidOtaRecords > 0 || sorted.isEmpty()) {
            throw ApiException(0,
                "The Tablo channel list was incomplete (failed batches=$failedBatches, missing records=$missingRecords, invalid OTA records=$invalidOtaRecords). The previous complete guide was retained.")
        }
        DiagnosticLogger.log("GUIDE", "CHANNEL_LOGO_URL_AUDIT",
            "channels=${sorted.size} httpUrls=$httpLogoUrls httpsUrls=$httpsLogoUrls " +
                "missingUrls=${(sorted.size - httpLogoUrls - httpsLogoUrls).coerceAtLeast(0)}")
        DiagnosticLogger.log("GUIDE", "CHANNELS_FETCH_COMPLETE", "otaChannels=${sorted.size}")
        return sorted
    }

    private fun preferredChannelLogo(info: JSONObject): String {
        fun secureUrl(value: String): String {
            val candidate = value.trim().takeIf { it.isNotBlank() && !it.equals("null", true) } ?: return ""
            val resolved = when {
                candidate.startsWith("//") -> "https:$candidate"
                candidate.startsWith("http://", true) || candidate.startsWith("https://", true) -> candidate
                else -> ""
            }
            return resolved.takeIf {
                runCatching {
                    val parsed = java.net.URL(it)
                    parsed.host.isNotBlank() && parsed.protocol.lowercase() in setOf("http", "https")
                }.getOrDefault(false)
            }.orEmpty()
        }
        val byKind = HashMap<String, String>()
        val logos = info.optJSONArray("logos")
        if (logos != null) {
            for (index in 0 until logos.length()) {
                val item = logos.optJSONObject(index) ?: continue
                val kind = item.optString("kind")
                val url = secureUrl(item.optString("url"))
                if (kind.isNotBlank() && url.isNotBlank()) byKind[kind] = url
            }
        } else {
            val logoObject = info.optJSONObject("logos")
            if (logoObject != null) {
                for (kind in listOf("originalLarge", "lightLarge", "darkLarge")) {
                    val url = secureUrl(logoObject.optString(kind))
                    if (url.isNotBlank()) byKind[kind] = url
                }
            }
        }
        return byKind["originalLarge"]
            ?: byKind["lightLarge"]
            ?: byKind["darkLarge"]
            ?: secureUrl(info.optString("logo_url")).takeIf(String::isNotBlank)
            ?: secureUrl(info.optString("logoUrl")).takeIf(String::isNotBlank)
            ?: secureUrl(info.optString("logo")).takeIf(String::isNotBlank)
            ?: ""
    }

    /**
     * TabloView also reads each channel's logo metadata from Tablo's authenticated cloud guide grid.
     * Use that as a fallback only for OTA channels whose local /batch metadata had no usable logo.
     * The URLs are persisted in the offline guide snapshot and downloaded by GuideImageCache.
     */
    fun fetchCloudChannelLogos(cloudIdentifiers: Set<String>): Map<String, String> {
        val requestedIdentifiers = cloudIdentifiers.map { it.trim() }
            .filter { it.isNotBlank() && !it.equals("null", ignoreCase = true) }.toSet()
        if (requestedIdentifiers.isEmpty()) return emptyMap()
        val s = requireSession()
        val result = LinkedHashMap<String, String>()
        val matchedIdentifiers = LinkedHashSet<String>()
        val headers = mapOf(
            "Authorization" to "Bearer ${s.accountToken}",
            "Lighthouse" to s.lighthouseToken,
            "User-Agent" to CLOUD_AGENT,
            "Accept" to "application/json"
        )
        val today = java.time.LocalDate.now()
        val days = listOf(today.minusDays(1), today)
        for (day in days) {
            try {
                // Same Tablo cloud guide-grid endpoint and metadata source used by TabloView.
                val response = cloudRequest(
                    method = "GET",
                    path = "/api/v2/account/${s.lighthouseToken}/guide/grid/?day=$day&limit=200",
                    body = null,
                    headers = headers
                )
                val grid = response.optJSONArray("grid") ?: JSONArray()
                for (index in 0 until grid.length()) {
                    val channel = grid.optJSONObject(index)?.optJSONObject("channel") ?: continue
                    val identifier = channel.optString("identifier").trim()
                    if (identifier !in requestedIdentifiers || matchedIdentifiers.contains(identifier)) continue
                    val kind = channel.optString("kind")
                    if (kind.isNotBlank() && !kind.equals("ota", ignoreCase = true)) continue
                    matchedIdentifiers += identifier
                    val logo = preferredChannelLogo(channel)
                    if (logo.isNotBlank()) result[identifier] = logo
                }
                DiagnosticLogger.log(
                    "GUIDE",
                    "CLOUD_CHANNEL_LOGO_METADATA_BATCH",
                    "day=$day gridEntries=${grid.length()} matchedChannels=${matchedIdentifiers.size} " +
                        "logoUrls=${result.size} requested=${requestedIdentifiers.size}"
                )
                if (matchedIdentifiers.containsAll(requestedIdentifiers)) break
            } catch (e: Exception) {
                // Cloud artwork is optional. A failure must never make the local guide unavailable.
                DiagnosticLogger.warn("GUIDE", "CLOUD_CHANNEL_LOGO_METADATA_FAILED", "day=$day", e)
            }
        }
        val httpUrls = result.values.count { it.startsWith("http://", true) }
        val httpsUrls = result.values.count { it.startsWith("https://", true) }
        DiagnosticLogger.log(
            "GUIDE",
            "CLOUD_CHANNEL_LOGO_METADATA_COMPLETE",
            "requested=${requestedIdentifiers.size} matchedChannels=${matchedIdentifiers.size} " +
                "resolved=${result.size} httpUrls=$httpUrls httpsUrls=$httpsUrls"
        )
        return result
    }

    fun fetchGuideAirings(onProgress: (Int, Int) -> Unit = { _, _ -> }): List<ProgramAiring> {
        DiagnosticLogger.log("GUIDE", "LOCAL_AIRINGS_FETCH_START")
        val paths = localRequest("GET", "/guide/airings") as? JSONArray
            ?: throw ApiException(0, "The Tablo did not return its local program schedule.")
        val pathList = jsonPaths(paths).distinct()
        if (pathList.isEmpty()) throw ApiException(0, "The Tablo returned no program paths.")
        val batches = pathList.chunked(BATCH_SIZE)
        val result = ArrayList<ProgramAiring>(pathList.size)
        var failedBatchCount = 0
        var missingRecords = 0
        var unparseableRecords = 0

        batches.forEachIndexed { index, batch ->
            try {
                val response = localRequest("POST", "/batch", JSONArray(batch).toString()) as? JSONObject
                    ?: throw ApiException(0, "The Tablo returned an invalid program batch.")
                if (index == 0) {
                    val firstRecord = response.optJSONObject(batch.firstOrNull().orEmpty())
                    val shape = firstRecord?.keys()?.asSequence()?.sorted()?.joinToString(",").orEmpty()
                    val datetime = firstRecord?.optJSONObject("airing_details")?.opt("datetime")
                    val dateShape = when (datetime) {
                        is Number -> "numeric"
                        is String -> when {
                            datetime.matches(Regex("\\d{10,13}")) -> "epoch_digits_${datetime.length}"
                            datetime.contains('T') -> "iso_datetime"
                            else -> "string"
                        }
                        else -> datetime?.javaClass?.simpleName ?: "missing"
                    }
                    DiagnosticLogger.log("GUIDE", "AIRING_RESPONSE_SHAPE",
                        "firstRecordKeys=$shape datetimeShape=$dateShape")
                }
                batch.forEach { path ->
                    val record = response.optJSONObject(path)
                    if (record == null) {
                        missingRecords++
                        return@forEach
                    }
                    val parsed = TabloGuideDataParser.airing(path, record)
                    if (parsed == null) unparseableRecords++ else result += parsed
                }
            } catch (e: Exception) {
                failedBatchCount++
                DiagnosticLogger.error("GUIDE",
                    "LOCAL_AIRINGS_BATCH_FAILED batch=${index + 1} of ${batches.size}", e)
            }
            onProgress(index + 1, batches.size)
        }

        val sorted = result.sortedBy(ProgramAiring::startMs)
        DiagnosticLogger.log("GUIDE", "LOCAL_AIRINGS_FETCH_AUDIT",
            "paths=${pathList.size} parsed=${sorted.size} missing=$missingRecords " +
                "unparseable=$unparseableRecords failedBatches=$failedBatchCount")
        if (failedBatchCount > 0 || missingRecords > 0 || unparseableRecords > 0 ||
            sorted.size != pathList.size) {
            throw ApiException(0,
                "The Tablo program guide was incomplete (expected=${pathList.size}, parsed=${sorted.size}, missing=$missingRecords, unparseable=$unparseableRecords, failed batches=$failedBatchCount). The previous complete guide was retained.")
        }
        DiagnosticLogger.log("GUIDE", "LOCAL_AIRINGS_FETCH_COMPLETE",
            "paths=${pathList.size} resolved=${sorted.size} complete=true")
        return sorted
    }

    fun fetchRecordings(): List<TabloRecording> {
        DiagnosticLogger.log("RECORDINGS", "LOCAL_LIBRARY_FETCH_START")
        val paths = localRequest("GET", "/recordings/airings") as? JSONArray
            ?: throw ApiException(0, "The Tablo did not return its recording library.")
        val pathList = jsonPaths(paths).distinct()
        if (pathList.isEmpty()) {
            DiagnosticLogger.log("RECORDINGS", "LOCAL_LIBRARY_FETCH_COMPLETE", "paths=0 resolved=0 complete=true")
            return emptyList()
        }
        val recordings = ArrayList<TabloRecording>(pathList.size)
        var failedBatches = 0
        var missingRecords = 0
        var unparseableRecords = 0
        val batches = pathList.chunked(BATCH_SIZE)
        batches.forEachIndexed { index, batch ->
            try {
                val response = localRequest("POST", "/batch", JSONArray(batch).toString()) as? JSONObject
                    ?: throw ApiException(0, "The Tablo returned an invalid recording batch.")
                batch.forEach { path ->
                    val record = response.optJSONObject(path)
                    if (record == null) {
                        missingRecords++
                        return@forEach
                    }
                    val parsed = TabloGuideDataParser.recording(path, record)
                    if (parsed == null) unparseableRecords++ else recordings += parsed
                }
            } catch (e: Exception) {
                failedBatches++
                DiagnosticLogger.error("RECORDINGS",
                    "LIBRARY_BATCH_FAILED batch=${index + 1} of ${batches.size}", e)
            }
        }
        val sorted = recordings.sortedByDescending(TabloRecording::recordedAtMs)
        DiagnosticLogger.log("RECORDINGS", "LOCAL_LIBRARY_FETCH_AUDIT",
            "paths=${pathList.size} parsed=${sorted.size} missing=$missingRecords " +
                "unparseable=$unparseableRecords failedBatches=$failedBatches")
        if (failedBatches > 0 || missingRecords > 0 || unparseableRecords > 0 ||
            sorted.size != pathList.size) {
            throw ApiException(0,
                "The Tablo recording library was incomplete. The previous cached list was retained.")
        }
        DiagnosticLogger.log("RECORDINGS", "LOCAL_LIBRARY_FETCH_COMPLETE",
            "paths=${pathList.size} resolved=${sorted.size} complete=true")
        return sorted
    }

    fun fetchScheduledAirings(): List<TabloScheduledAiring> {
        DiagnosticLogger.log("RECORDINGS", "SCHEDULED_AIRINGS_FETCH_START")
        val paths = localRequest("GET", "/guide/airings?state=scheduled") as? JSONArray
            ?: throw ApiException(0, "The Tablo did not return its scheduled recording list.")
        val pathList = jsonPaths(paths).distinct()
        if (pathList.isEmpty()) {
            DiagnosticLogger.log("RECORDINGS", "SCHEDULED_AIRINGS_FETCH_COMPLETE", "scheduled=0")
            return emptyList()
        }
        val result = ArrayList<TabloScheduledAiring>(pathList.size)
        var failedBatches = 0
        var missingRecords = 0
        var unparseableRecords = 0
        pathList.chunked(BATCH_SIZE).forEachIndexed { index, batch ->
            try {
                val response = localRequest("POST", "/batch", JSONArray(batch).toString()) as? JSONObject
                    ?: throw ApiException(0, "The Tablo returned an invalid scheduled-airing batch.")
                batch.forEach { path ->
                    val record = response.optJSONObject(path)
                    if (record == null) {
                        missingRecords++
                        return@forEach
                    }
                    val parsed = TabloGuideDataParser.scheduledAiring(path, record)
                    if (parsed == null) unparseableRecords++ else result += parsed
                }
            } catch (e: Exception) {
                failedBatches++
                DiagnosticLogger.error("RECORDINGS",
                    "SCHEDULED_AIRINGS_BATCH_FAILED batch=${index + 1}", e)
            }
        }
        if (failedBatches > 0 || missingRecords > 0 || unparseableRecords > 0 ||
            result.size != pathList.size) {
            throw ApiException(0, "The Tablo's scheduled-airing list was incomplete. No partial schedule was displayed.")
        }
        val sorted = result.sortedBy { it.airing.startMs }
        DiagnosticLogger.log("RECORDINGS", "SCHEDULED_AIRINGS_FETCH_COMPLETE",
            "scheduled=${sorted.size} batches=${pathList.chunked(BATCH_SIZE).size}")
        return sorted
    }

    fun fetchScheduledSeries(): List<TabloScheduledSeries> {
        DiagnosticLogger.log("RECORDINGS", "SCHEDULED_SERIES_FETCH_START")
        val paths = localRequest("GET", "/guide/series?state=scheduled") as? JSONArray
            ?: throw ApiException(0, "The Tablo did not return its scheduled series rules.")
        val pathList = jsonPaths(paths).distinct()
        if (pathList.isEmpty()) {
            DiagnosticLogger.log("RECORDINGS", "SCHEDULED_SERIES_FETCH_COMPLETE", "seriesRules=0")
            return emptyList()
        }
        val result = ArrayList<TabloScheduledSeries>(pathList.size)
        var failedBatches = 0
        var missingRecords = 0
        var unparseableRecords = 0
        pathList.chunked(BATCH_SIZE).forEachIndexed { index, batch ->
            try {
                val response = localRequest("POST", "/batch", JSONArray(batch).toString()) as? JSONObject
                    ?: throw ApiException(0, "The Tablo returned an invalid scheduled-series batch.")
                batch.forEach { path ->
                    val record = response.optJSONObject(path)
                    if (record == null) {
                        missingRecords++
                        return@forEach
                    }
                    val parsed = TabloGuideDataParser.scheduledSeries(path, record)
                    if (parsed == null) unparseableRecords++ else result += parsed
                }
            } catch (e: Exception) {
                failedBatches++
                DiagnosticLogger.error("RECORDINGS",
                    "SCHEDULED_SERIES_BATCH_FAILED batch=${index + 1}", e)
            }
        }
        if (failedBatches > 0 || missingRecords > 0 || unparseableRecords > 0 ||
            result.size != pathList.size) {
            throw ApiException(0, "The Tablo's scheduled-series list was incomplete. No partial rules were displayed.")
        }
        val sorted = result.sortedBy { it.title.lowercase(java.util.Locale.ROOT) }
        DiagnosticLogger.log("RECORDINGS", "SCHEDULED_SERIES_FETCH_COMPLETE",
            "seriesRules=${sorted.size}")
        return sorted
    }

    fun scheduleAiring(airingPath: String) {
        require(airingPath.matches(Regex("^/guide/(series/episodes|movies/airings|sports/events|programs/airings)/[0-9]+$"))) {
            "The selected Tablo airing path is not valid for recording."
        }
        val response = localRequest(
            "PATCH", airingPath, JSONObject().put("scheduled", true).toString()
        ) as? JSONObject ?: throw ApiException(0, "The Tablo did not confirm the recording request.")
        val state = response.optJSONObject("schedule")?.optString("state").orEmpty()
        if (state != "scheduled") {
            throw ApiException(0, "The Tablo did not mark this program as scheduled.")
        }
        DiagnosticLogger.log("RECORDINGS", "AIRING_SCHEDULED", "pathType=${airingPath.substringBeforeLast('/')}")
    }

    fun unscheduleAiring(airingPath: String) {
        require(airingPath.matches(Regex("^/guide/(series/episodes|movies/airings|sports/events|programs/airings)/[0-9]+$"))) {
            "The selected Tablo airing path is not valid for stopping a recording."
        }
        val response = localRequest(
            "PATCH", airingPath, JSONObject().put("scheduled", false).toString()
        ) as? JSONObject ?: throw ApiException(0, "The Tablo did not confirm the stop-recording request.")
        val state = response.optJSONObject("schedule")?.optString("state").orEmpty()
        if (state != "none") {
            throw ApiException(0, "The Tablo did not confirm that this airing was unscheduled.")
        }
        DiagnosticLogger.log("RECORDINGS", "AIRING_UNSCHEDULED",
            "pathType=${airingPath.substringBeforeLast('/')}")
    }

    fun scheduleSeriesForAiring(airingPath: String, knownSeriesPath: String = "") {
        require(airingPath.startsWith("/guide/")) { "The selected program path is not a Tablo guide path." }
        var seriesPath = knownSeriesPath
        if (seriesPath.isBlank()) {
            val details = localRequest("GET", airingPath) as? JSONObject
                ?: throw ApiException(0, "The Tablo did not return the selected program details.")
            seriesPath = details.optString("series_path").takeIf {
                it.startsWith("/guide/series/")
            }.orEmpty()
        }
        require(seriesPath.matches(Regex("^/guide/series/[0-9]+$"))) {
            "The selected program does not belong to a recordable series."
        }
        val response = localRequest(
            "PATCH", seriesPath, JSONObject().put("schedule", "all").toString()
        ) as? JSONObject ?: throw ApiException(0, "The Tablo did not confirm the series recording request.")
        val rule = response.optJSONObject("schedule")?.optString("rule").orEmpty()
            .ifBlank { response.optString("schedule_rule") }
        if (rule != "all") {
            throw ApiException(0, "The Tablo did not activate the all-episodes series rule.")
        }
        DiagnosticLogger.log("RECORDINGS", "SERIES_SCHEDULED_ALL_EPISODES", "seriesPathPresent=true")
    }

    fun serverInfo(): JSONObject = localRequest("GET", "/server/info") as? JSONObject
        ?: throw ApiException(0, "The Tablo did not return device information.")

    fun guideStatus(): JSONObject = localRequest("GET", "/server/guide/status?lh") as? JSONObject
        ?: throw ApiException(0, "The Tablo did not return guide status.")

    fun startRecordingWatch(path: String): TabloWatchStream {
        require(path.startsWith("/recordings/")) { "Invalid Tablo recording path." }
        DiagnosticLogger.log("RECORDINGS", "PLAY_REQUEST", "recordingPathPresent=true")
        val response = localRequest("POST", "$path/watch") as? JSONObject
            ?: throw ApiException(0, "The Tablo did not return a recording stream.")
        val playlist = response.optString("playlist_url")
        val token = response.optString("token")
        if (playlist.isBlank()) throw ApiException(0, "The Tablo did not return a recording playlist.")
        DiagnosticLogger.log(
            "RECORDINGS",
            "PLAY_SESSION_CREATED",
            "tokenPresent=${token.isNotBlank()} playlistPresent=true"
        )
        return TabloWatchStream(playlist, token)
    }

    private fun jsonPaths(array: JSONArray): List<String> = buildList {
        for (i in 0 until array.length()) {
            array.optString(i).takeIf(String::isNotBlank)?.let(::add)
        }
    }

    fun getTunerSnapshot(): TunerSnapshot {
        DiagnosticLogger.log("TUNER", "SNAPSHOT_REQUEST")
        val info = localRequest("GET", "/server/info") as? JSONObject
            ?: throw ApiException(0, "The Tablo did not return its device information.")
        val tunerCount = info.optJSONObject("model")?.optInt("tuners", 0)?.takeIf { it > 0 } ?: 0
        val raw = localRequest("GET", "/server/tuners")
        val all = when (raw) {
            is JSONArray -> raw
            is JSONObject -> raw.optJSONArray("tuners") ?: raw.optJSONArray("slots") ?: JSONArray()
            else -> JSONArray()
        }
        if (tunerCount <= 0 || all.length() < tunerCount) {
            throw ApiException(0, "I couldn't verify the Tablo's physical OTA tuner list. No test was started.")
        }
        val physicalCount = tunerCount
        val slots = ArrayList<TunerSlot>()
        for (i in 0 until physicalCount) {
            val item = all.optJSONObject(i) ?: continue
            val channelPath = item.optString("channel")
            val recordingValue = item.opt("recording")
            val recordingPath = when (recordingValue) {
                is String -> recordingValue
                is JSONObject -> recordingValue.optString("path")
                else -> ""
            }
            val recording = recordingPath.startsWith("/recordings/") ||
                item.optBoolean("recording", false)
            val channelIdentifier = item.optString("channel_identifier").ifBlank {
                channelPath.substringAfterLast('/').takeIf(String::isNotBlank).orEmpty()
            }
            slots += TunerSlot(
                index = i + 1,
                inUse = item.optBoolean("in_use", false) || recording,
                recording = recording,
                channelIdentifier = channelIdentifier,
                channelPath = channelPath,
                recordingPath = recordingPath
            )
        }
        if (slots.size != tunerCount) {
            throw ApiException(0, "The Tablo returned an incomplete physical tuner list. No test was started.")
        }
        val snapshot = TunerSnapshot(
            total = tunerCount,
            busy = slots.count { it.inUse || it.recording },
            recording = slots.count { it.recording },
            slots = slots
        )
        DiagnosticLogger.log(
            "TUNER",
            "SNAPSHOT_COMPLETE",
            "total=${snapshot.total} busy=${snapshot.busy} free=${snapshot.free} recording=${snapshot.recording}"
        )
        return snapshot
    }

    fun startWatch(channel: OtaChannel): TabloWatchStream {
        DiagnosticLogger.log(
            "WATCH",
            "API_START_REQUEST",
            "channel=${channel.displayName} identifier=${channel.identifier}"
        )
        val path = "/guide/channels/${channel.identifier}/watch"
        val body = JSONObject().apply {
            put("bandwidth", JSONObject.NULL)
            put("platform", "ios")
            put("device_id", requireSession().clientId)
            put("extra", JSONObject().apply {
                put("limitedAdTracking", 1)
                put("deviceOSVersion", "16.6")
                put("lang", "en_US")
                put("height", 1080)
                put("width", 1920)
                put("deviceId", "00000000-0000-0000-0000-000000000000")
                put("deviceModel", "iPhone10,1")
                put("deviceMake", "Apple")
                put("deviceOS", "iOS")
            })
        }.toString()

        val response = try {
            localRequest("POST", "$path?lh", body) as JSONObject
        } catch (e: ApiException) {
            if (e.statusCode != 400 && e.statusCode != 404) throw e
            DiagnosticLogger.warn(
                "WATCH",
                "PRIMARY_ENDPOINT_FALLBACK",
                "status=${e.statusCode} channel=${channel.displayName}"
            )
            localRequest(
                "POST",
                "/watch",
                JSONObject().put("path", "/guide/channels/${channel.identifier}").toString()
            ) as JSONObject
        }
        val playlist = response.optString("playlist_url")
        val token = response.optString("token")
        if (playlist.isBlank()) {
            DiagnosticLogger.warn(
                "WATCH",
                "EMPTY_PLAYLIST",
                "channel=${channel.displayName} tokenPresent=${token.isNotBlank()}"
            )
            endWatch(token)
            throw ApiException(0, "The Tablo did not return a live stream playlist.")
        }
        DiagnosticLogger.log(
            "WATCH",
            "API_START_COMPLETE",
            "channel=${channel.displayName} playlist=${DiagnosticLogger.safeEndpoint(playlist)} " +
                "tokenPresent=${token.isNotBlank()}"
        )
        return TabloWatchStream(playlist, token)
    }

    fun endWatch(token: String) {
        if (token.isBlank()) {
            DiagnosticLogger.warn("WATCH", "RELEASE_SKIPPED", "Empty session token")
            return
        }
        DiagnosticLogger.log("WATCH", "RELEASE_REQUESTED", "sessionTokenPresent=true")
        try {
            localRequest("DELETE", "/player/sessions/$token")
            DiagnosticLogger.log("WATCH", "RELEASE_COMPLETE")
        } catch (e: Exception) {
            DiagnosticLogger.error("WATCH", "RELEASE_FAILED", e)
            // Stopping remains best-effort if the Tablo is temporarily unreachable.
        }
    }

    fun probeLocalTablo() {
        val startedAt = System.nanoTime()
        val s = requireSession()
        try {
            requestText("GET", "${s.localUrl.trimEnd('/')}/ping", null, emptyMap())
            val pingElapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            DiagnosticLogger.log("NETWORK", "TABLO_LOCAL_PING_OK", "durationMs=$pingElapsedMs")
        } catch (e: Exception) {
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            DiagnosticLogger.warn("NETWORK", "TABLO_LOCAL_PING_FAILED", "durationMs=$elapsedMs", e)
            throw e
        }

        val authStartedAt = System.nanoTime()
        try {
            localRequest("GET", "/server/info")
            val elapsedMs = (System.nanoTime() - authStartedAt) / 1_000_000L
            DiagnosticLogger.log("NETWORK", "TABLO_LOCAL_AUTH_OK", "durationMs=$elapsedMs")
        } catch (e: Exception) {
            val elapsedMs = (System.nanoTime() - authStartedAt) / 1_000_000L
            DiagnosticLogger.warn("NETWORK", "TABLO_LOCAL_AUTH_FAILED",
                "durationMs=$elapsedMs localPingSucceeded=true", e)
            throw e
        }
    }

    fun validateConnection() {
        DiagnosticLogger.log("API", "VALIDATE_CONNECTION_START")
        // /ping is the only unsigned local endpoint. It confirms that the cloud-provided address
        // still points to a Tablo; the signed info call confirms that the stored access is accepted.
        requestText("GET", "${requireSession().localUrl}/ping", null, emptyMap())
        localRequest("GET", "/server/info")
        DiagnosticLogger.log("API", "VALIDATE_CONNECTION_COMPLETE")
    }

    private fun requireSession(): TabloSession = session ?: throw ApiException(401, "Sign in to your Tablo account first.")

    private fun localRequest(method: String, pathWithQuery: String, body: String? = null): Any? {
        val s = requireSession()
        val barePath = pathWithQuery.substringBefore('?')
        val date = HTTP_DATE.format(Instant.now())
        val bodyMd5 = if (body.isNullOrEmpty()) "" else md5Hex(body.toByteArray(Charsets.UTF_8))
        val payload = "$method\n$barePath\n$bodyMd5\n$date"
        val signature = hmacMd5Hex(TABLO_HASH_KEY, payload)
        val auth = "tablo:$TABLO_DEVICE_KEY:$signature"
        val headers = mutableMapOf(
            "Authorization" to auth,
            "Date" to date,
            "User-Agent" to LOCAL_AGENT,
            "Accept" to "*/*",
            "Lighthouse" to s.lighthouseToken
        )
        if (!body.isNullOrEmpty()) headers["Content-Type"] = "application/json"
        val url = s.localUrl.trimEnd('/') + pathWithQuery
        val text = requestText(method, url, body, headers)
        if (text.isBlank()) return null
        return try {
            when (text.trim().first()) {
                '{' -> JSONObject(text)
                '[' -> JSONArray(text)
                else -> text
            }
        } catch (_: Exception) {
            text
        }
    }

    private fun cloudRequest(
        method: String,
        path: String,
        body: String?,
        headers: Map<String, String> = emptyMap(),
        host: String = CLOUD_HOST
    ): JSONObject {
        val text = requestText(method, "$host$path", body, headers)
        return JSONObject(text)
    }

    private fun requestText(
        method: String,
        address: String,
        body: String?,
        headers: Map<String, String>
    ): String {
        val startedAt = System.nanoTime()
        val parsedUrl = URL(address)
        val cloudHost = URL(CLOUD_HOST).host
        val plane = if (parsedUrl.host.equals(cloudHost, ignoreCase = true)) "CLOUD_WAN" else "LOCAL_TABLO_OR_OTHER"
        val endpoint = DiagnosticLogger.safeEndpoint(address)
        val bodyBytes = body?.toByteArray(Charsets.UTF_8)?.size ?: 0

        DiagnosticLogger.log(
            "HTTP",
            "REQUEST",
            "plane=$plane method=$method $endpoint bodyBytes=$bodyBytes " +
                "headerNames=${headers.keys.sorted().joinToString(",")} elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}"
        )

        if (method.equals("PATCH", ignoreCase = true)) {
            return try {
                requestPatchText(address, body, headers, plane, endpoint, bodyBytes, startedAt)
            } catch (e: Exception) {
                DiagnosticLogger.error("HTTP", "REQUEST_FAILED", e)
                throw e
            }
        }

        val connection = try {
            (URL(address).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 12000
                readTimeout = 20000
                instanceFollowRedirects = true
                headers.forEach { (name, value) -> setRequestProperty(name, value) }
                if (body != null) {
                    doOutput = true
                    if (getRequestProperty("Content-Type") == null) {
                        setRequestProperty("Content-Type", "application/json")
                    }
                }
            }
        } catch (e: Exception) {
            DiagnosticLogger.error("HTTP", "CONNECTION_CREATE_FAILED", e)
            throw e
        }

        try {
            if (body != null) {
                connection.outputStream.use {
                    it.write(body.toByteArray(Charsets.UTF_8))
                }
            }

            val status = connection.responseCode
            val stream = if (status in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }

            val result = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

            DiagnosticLogger.log(
                "HTTP",
                "RESPONSE",
                "plane=$plane method=$method $endpoint status=$status responseChars=${result.length} " +
                    "durationMs=$elapsedMs elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}"
            )

            if (status !in 200..299) {
                DiagnosticLogger.warn(
                    "HTTP",
                    "HTTP_ERROR",
                    "plane=$plane method=$method $endpoint status=$status responseChars=${result.length}"
                )
                throw ApiException(status, result.take(500).ifBlank { "HTTP $status" })
            }

            return result
        } catch (e: Exception) {
            DiagnosticLogger.error(
                "HTTP",
                "REQUEST_FAILED",
                e
            )
            throw e
        } finally {
            connection.disconnect()
        }
    }

    private fun requestPatchText(
        address: String,
        body: String?,
        headers: Map<String, String>,
        plane: String,
        endpoint: String,
        bodyBytes: Int,
        startedAt: Long
    ): String {
        val requestBody = (body ?: "").toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url(address)
            .headers(Headers.Builder().apply {
                headers.forEach { (name, value) -> add(name, value) }
            }.build())
            .patch(requestBody)
            .build()

        patchHttpClient.newCall(request).execute().use { response ->
            val result = response.body?.string().orEmpty()
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            DiagnosticLogger.log(
                "HTTP",
                "RESPONSE",
                "plane=$plane method=PATCH $endpoint status=${response.code} " +
                    "responseChars=${result.length} durationMs=$elapsedMs " +
                    "elapsedRealtimeMs=${android.os.SystemClock.elapsedRealtime()}"
            )
            if (!response.isSuccessful) {
                DiagnosticLogger.warn(
                    "HTTP", "HTTP_ERROR",
                    "plane=$plane method=PATCH $endpoint status=${response.code} " +
                        "responseChars=${result.length}"
                )
                throw ApiException(response.code, result.take(500).ifBlank { "HTTP ${response.code}" })
            }
            return result
        }
    }

    private fun md5Hex(data: ByteArray): String = MessageDigest.getInstance("MD5").digest(data).toHex()

    private fun hmacMd5Hex(key: String, data: String): String {
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacMD5"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    companion object {
        private const val BATCH_SIZE = 50
    }
}

class InvalidCredentialsException :
    Exception("Tablo rejected the email or password.")

class ApiException(val statusCode: Int, message: String) : Exception(message)
