package com.tablostream.player

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.Typeface
import android.view.View
import android.view.WindowManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.widget.*
import android.graphics.Color
import android.view.Gravity
import android.widget.FrameLayout
import android.media.MediaCodecList
import android.media.MediaCodecInfo
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import java.io.File
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MainActivity : Activity() {
    private data class PlayerAudioTrackChoice(
        val group: Tracks.Group,
        val trackIndex: Int,
        val label: String
    )

    private val worker = Executors.newSingleThreadExecutor()
    private val diagnosticsExecutor = Executors.newSingleThreadScheduledExecutor()
    private val guideRefreshGuard = GuideRefreshGuard()
    private val offlineGuideStore by lazy { OfflineGuideStore(this) }
    private val offlineRecordingCache by lazy { OfflineRecordingCache(this) }
    private val legacyScheduleCache by lazy { GuideScheduleCache(this) }
    private val legacyGuideCache by lazy {
        val prefs = getSharedPreferences(LEGACY_GUIDE_PREFS, MODE_PRIVATE)
        GuideCacheStore(object : GuideCacheStorage {
            override fun read(): String? = prefs.getString(LEGACY_GUIDE_ENVELOPE, null)
            override fun write(payload: String): Boolean =
                prefs.edit().putString(LEGACY_GUIDE_ENVELOPE, payload).commit()
            override fun clear(): Boolean = prefs.edit().remove(LEGACY_GUIDE_ENVELOPE).commit()
        })
    }
    private lateinit var api: TabloApi
    private lateinit var status: TextView
    private lateinit var email: EditText
    private lateinit var password: EditText
    private lateinit var login: Button
    private lateinit var guide: Button
    private lateinit var channels: LinearLayout

    private var player: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private val media3Handler = Handler(Looper.getMainLooper())
    private var media3Monitor: Runnable? = null
    private var activeWatchToken: String = ""
    private var playingChannel: OtaChannel? = null
    private var nativeSurfaceView: SurfaceView? = null
    private var nativePlaybackThread: Thread? = null
    private val channelRows = mutableMapOf<String, TextView>()
    private val playbackPrefs by lazy {
        getSharedPreferences("playback_settings", MODE_PRIVATE)
    }
    private val resolutionPrefs by lazy {
        getSharedPreferences("channel_resolutions", MODE_PRIVATE)
    }
    private var guideView: EpgGuideView? = null
    private var guideUiReady = false
    private var preparedGuideData: PreparedGuideData = EpgGuideView.emptyPrepared()
    private val guidePresentationGeneration = AtomicLong(0L)
    private var guideUpdateIndicator: TextView? = null
    private val guideUpdateIndicatorGeneration = AtomicLong(0L)
    private var guideUpdateIndicatorShowRunnable: Runnable? = null
    private var guideUpdateIndicatorHideRunnable: Runnable? = null
    private var guideChannels: List<OtaChannel> = emptyList()
    private var guideAirings: List<ProgramAiring> = emptyList()
    private var guideStatusText: TextView? = null
    private var guideInfoText: TextView? = null
    private var guideCacheSavedAtMs: Long = 0L
    private var legacyGuideCacheRestored = false
    private var recordingCacheSavedAtMs: Long = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastValidatedInternetAvailable = false
    private val cloudLogoRefreshInProgress = AtomicBoolean(false)
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var localProbe: Runnable? = null
    private var activeWatchStartedElapsedMs: Long = 0L
    private var currentScreen = Screen.GUIDE
    private var playerReturnScreen = Screen.GUIDE
    private var sidebarPanel: View? = null
    private var guidePositionBeforeMenu: GuideViewPosition? = null
    private var playbackClock: TextView? = null
    private var playbackClockTicker: Runnable? = null
    private var activeSessionId = ""
    private var activePlaybackSession = ""
    private var recordingItems: List<TabloRecording> = emptyList()
    private var settingsLastRefreshText: TextView? = null
    private var signInGuideStepText: TextView? = null
    private var guideServerLastUpdate: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        DiagnosticLogger.initialize(applicationContext)
        activeSessionId = DiagnosticLogger.beginSession()
        DiagnosticLogger.installCrashHandler()
        api = TabloApi(this)
        registerNetworkDiagnostics()

        if (api.session == null) {
            DiagnosticLogger.log("AUTH", "FIRST_RUN_SIGN_IN_REQUIRED")
            showSignInScreen()
            DiagnosticLogger.log("APP", "OFFLINE_FIRST_STARTUP", "sessionPresent=false guideCached=false")
            return
        }

        // Never show an empty guide grid. Keep a lightweight loading screen visible until
        // a complete cached guide is prepared, or a first guide arrives from Tablo.
        showGuideLoadingScreen("Loading saved guide…")
        val cacheLoadStarted = SystemClock.elapsedRealtime()
        worker.execute {
            try {
                restoreOfflineCaches()
            } catch (e: Exception) {
                DiagnosticLogger.warn("OFFLINE_CACHE", "STARTUP_CACHE_RESTORE_FAILED", "", e)
                guideChannels = emptyList()
                guideAirings = emptyList()
            }

            val restoredChannels = guideChannels
            val restoredAirings = guideAirings
            val guideAvailable = restoredChannels.isNotEmpty() && restoredAirings.isNotEmpty()
            val prepared = EpgGuideView.prepare(
                if (guideAvailable) restoredChannels else emptyList(),
                if (guideAvailable) restoredAirings else emptyList()
            )
            val cachedAge = if (guideCacheSavedAtMs > 0L)
                System.currentTimeMillis() - guideCacheSavedAtMs else Long.MAX_VALUE
            DiagnosticLogger.log(
                "APP",
                "OFFLINE_FIRST_STARTUP",
                "sessionPresent=true guideCached=$guideAvailable recordingsCached=${recordingItems.isNotEmpty()} " +
                    "guideAgeMs=${if (cachedAge == Long.MAX_VALUE) -1 else cachedAge} " +
                    "cacheRestoreAndPrepareMs=${SystemClock.elapsedRealtime() - cacheLoadStarted}"
            )
            runOnUiThread {
                if (!isFinishing) {
                    preparedGuideData = prepared
                    if (guideAvailable) {
                        buildUi()
                    } else {
                        showGuideLoadingScreen("No saved guide · Loading from your Tablo…")
                    }
                }
            }
            media3Handler.post {
                if (!isFinishing && api.session != null) refreshGuideInBackground("startup")
            }
        }
    }

    private fun restoreOfflineCaches() {
        val identity = currentGuideIdentity() ?: return
        val guideSnapshot = offlineGuideStore.read(identity)
        if (guideSnapshot != null) {
            guideChannels = guideSnapshot.channels
            guideAirings = guideSnapshot.airings
            guideCacheSavedAtMs = guideSnapshot.savedAtMs
            guideServerLastUpdate = guideSnapshot.serverGuideLastUpdate
            DiagnosticLogger.log("OFFLINE_CACHE", "COMPLETE_GUIDE_RESTORED",
                "channels=${guideChannels.size} airings=${guideAirings.size} " +
                    "ageMs=${(System.currentTimeMillis() - guideCacheSavedAtMs).coerceAtLeast(0L)}")
        } else {
            // Keep the previous release's guide visible while the new strict/atomic format is
            // populated. The old schedule format did not record batch completeness, so never
            // promote this imported copy to the verified v2 cache.
            val legacyChannels = legacyGuideCache.read(identity, System.currentTimeMillis())
            val legacySchedule = legacyScheduleCache.read(identity)
            if (legacyChannels.channels.isNotEmpty() && !legacySchedule?.second.isNullOrEmpty()) {
                guideChannels = legacyChannels.channels.map {
                    OtaChannel(it.identifier, it.major, it.minor, it.callSign, it.network)
                }
                guideAirings = legacySchedule!!.second
                guideCacheSavedAtMs = listOf(legacyChannels.savedAtMs, legacySchedule.first)
                    .filter { it > 0L }.minOrNull() ?: 0L
                guideServerLastUpdate = ""
                legacyGuideCacheRestored = true
                DiagnosticLogger.log("OFFLINE_CACHE", "LEGACY_GUIDE_RESTORED_UNVERIFIED",
                    "channels=${guideChannels.size} airings=${guideAirings.size} " +
                        "ageMs=${(System.currentTimeMillis() - guideCacheSavedAtMs).coerceAtLeast(0L)}")
            } else {
                DiagnosticLogger.log("OFFLINE_CACHE", "COMPLETE_GUIDE_NOT_FOUND")
            }
        }
        val recordings = offlineRecordingCache.read(identity)
        if (recordings != null) {
            recordingItems = recordings.recordings
            recordingCacheSavedAtMs = recordings.savedAtMs
            DiagnosticLogger.log("OFFLINE_CACHE", "RECORDING_METADATA_RESTORED",
                "recordings=${recordingItems.size} ageMs=${(System.currentTimeMillis() - recordingCacheSavedAtMs).coerceAtLeast(0L)}")
        }
    }

    private fun isValidatedInternetAvailable(): Boolean {
        return try {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val active = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(active) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun updateValidatedInternetState(validated: Boolean, source: String) {
        val previous = lastValidatedInternetAvailable
        lastValidatedInternetAvailable = validated
        if (previous == validated) return

        DiagnosticLogger.log(
            "NETWORK",
            if (validated) "VALIDATED_INTERNET_AVAILABLE" else "VALIDATED_INTERNET_UNAVAILABLE",
            "source=$source previous=$previous"
        )
        if (validated && !previous) {
            DiagnosticLogger.log("OFFLINE_CACHE", "INTERNET_RESTORED_RETRYING_CHANNEL_ARTWORK",
                "source=$source channels=${guideChannels.size}")
            runOnUiThread { guideView?.refreshChannelArtwork() }
            refreshCachedGuideLogosAfterInternetReturns(source)
        }
    }

    private fun refreshCachedGuideLogosAfterInternetReturns(source: String) {
        if (api.session == null) {
            DiagnosticLogger.log("OFFLINE_CACHE", "CLOUD_CHANNEL_LOGO_RETRY_SKIPPED",
                "reason=no_session source=$source")
            return
        }
        if (!cloudLogoRefreshInProgress.compareAndSet(false, true)) {
            DiagnosticLogger.log("OFFLINE_CACHE", "CLOUD_CHANNEL_LOGO_RETRY_SKIPPED",
                "reason=already_running source=$source")
            return
        }

        val indicatorToken = beginGuideUpdateIndicator("Updating logos…")
        var logosUpdated = false
        var guideApplyQueued = false
        worker.execute {
            try {
                if (!isValidatedInternetAvailable()) {
                    DiagnosticLogger.log("OFFLINE_CACHE", "CLOUD_CHANNEL_LOGO_RETRY_SKIPPED",
                        "reason=internet_no_longer_validated source=$source")
                    return@execute
                }
                val identity = currentGuideIdentity() ?: return@execute
                val cached = offlineGuideStore.read(identity)
                if (cached == null) {
                    DiagnosticLogger.log("OFFLINE_CACHE", "CLOUD_CHANNEL_LOGO_RETRY_SKIPPED",
                        "reason=no_verified_guide_cache source=$source")
                    return@execute
                }

                val enrichedChannels = enrichChannelLogosFromTabloMetadata(cached.channels)
                if (enrichedChannels != cached.channels) {
                    offlineGuideStore.write(identity, enrichedChannels, cached.airings,
                        cached.savedAtMs, cached.serverGuideLastUpdate)
                    logosUpdated = true
                    guideApplyQueued = true
                    updateGuide(enrichedChannels, cached.airings) {
                        guideCacheSavedAtMs = cached.savedAtMs
                        guideServerLastUpdate = cached.serverGuideLastUpdate
                        legacyGuideCacheRestored = false
                        finishGuideUpdateIndicator(indicatorToken, "Logos updated")
                    }
                    DiagnosticLogger.log("OFFLINE_CACHE", "CLOUD_CHANNEL_LOGO_RETRY_SAVED",
                        "source=$source channels=${enrichedChannels.size} " +
                            "withLogoUrls=${enrichedChannels.count { it.logoUrl.isNotBlank() }}")
                } else {
                    DiagnosticLogger.log("OFFLINE_CACHE", "CLOUD_CHANNEL_LOGO_RETRY_NO_CHANGES",
                        "source=$source channels=${cached.channels.size}")
                    runOnUiThread { guideView?.refreshChannelArtwork() }
                }
            } catch (e: Exception) {
                DiagnosticLogger.warn("OFFLINE_CACHE", "CLOUD_CHANNEL_LOGO_RETRY_FAILED",
                    "source=$source", e)
            } finally {
                cloudLogoRefreshInProgress.set(false)
                if (!guideApplyQueued) {
                    finishGuideUpdateIndicator(indicatorToken, if (logosUpdated) "Logos updated" else null)
                }
            }
        }
    }

    private fun registerNetworkDiagnostics() {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val initialNetwork = manager.activeNetwork
        val initialCapabilities = initialNetwork?.let(manager::getNetworkCapabilities)
        lastValidatedInternetAvailable =
            initialCapabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                initialCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                DiagnosticLogger.log("NETWORK", "DEFAULT_NETWORK_AVAILABLE", "networkHandle=${network.networkHandle}")
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val transports = buildList {
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("WIFI")
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ETHERNET")
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("CELLULAR")
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("BLUETOOTH")
                }.joinToString(",").ifBlank { "UNKNOWN" }
                val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                DiagnosticLogger.log("NETWORK", "DEFAULT_NETWORK_CAPABILITIES",
                    "networkHandle=${network.networkHandle} transports=$transports " +
                        "internet=${capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} " +
                        "validated=$validated " +
                        "notMetered=${capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}")
                updateValidatedInternetState(validated, "default_network_capabilities")
            }

            override fun onLost(network: Network) {
                DiagnosticLogger.warn("NETWORK", "DEFAULT_NETWORK_LOST", "networkHandle=${network.networkHandle}")
                media3Handler.postDelayed({
                    val active = manager.activeNetwork
                    val capabilities = active?.let(manager::getNetworkCapabilities)
                    val validated = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    updateValidatedInternetState(validated, "default_network_lost_recheck")
                }, INTERNET_STATE_RECHECK_DELAY_MS)
            }

            override fun onUnavailable() {
                DiagnosticLogger.warn("NETWORK", "NETWORK_REQUEST_UNAVAILABLE")
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
            val current = manager.activeNetwork
            val caps = current?.let(manager::getNetworkCapabilities)
            DiagnosticLogger.log("NETWORK", "NETWORK_MONITOR_REGISTERED",
                "activeNetworkPresent=${current != null} validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true}")
        } catch (e: Exception) {
            DiagnosticLogger.warn("NETWORK", "NETWORK_MONITOR_REGISTER_FAILED", "", e)
        }
        try {
            val wifiRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val wifiCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    DiagnosticLogger.log("NETWORK", "WIFI_LINK_AVAILABLE",
                        "networkHandle=${network.networkHandle}")
                    // Wi-Fi can provide Tablo LAN access even when Android reports no validated WAN.
                    media3Handler.postDelayed({
                        if (::api.isInitialized && api.session != null) {
                            refreshGuideInBackground("wifi_link_available")
                        }
                    }, WIFI_GUIDE_REFRESH_DEBOUNCE_MS)
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    DiagnosticLogger.log("NETWORK", "WIFI_LINK_CAPABILITIES",
                        "networkHandle=${network.networkHandle} internetCapability=${capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} " +
                            "validated=${capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} " +
                            "notMetered=${capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}")
                }

                override fun onLost(network: Network) {
                    DiagnosticLogger.warn("NETWORK", "WIFI_LINK_LOST",
                        "networkHandle=${network.networkHandle}")
                }
            }
            manager.registerNetworkCallback(wifiRequest, wifiCallback)
            wifiNetworkCallback = wifiCallback
            DiagnosticLogger.log("NETWORK", "WIFI_LINK_MONITOR_REGISTERED")
        } catch (e: Exception) {
            DiagnosticLogger.warn("NETWORK", "WIFI_LINK_MONITOR_REGISTER_FAILED", "", e)
        }
    }

    override fun onStart() {
        super.onStart()
        DiagnosticLogger.log("APP", "ACTIVITY_ON_START", "screen=$currentScreen")
    }

    override fun onResume() {
        super.onResume()
        DiagnosticLogger.log("APP", "ACTIVITY_ON_RESUME", "screen=$currentScreen")
    }

    override fun onPause() {
        DiagnosticLogger.log("APP", "ACTIVITY_ON_PAUSE", "screen=$currentScreen")
        super.onPause()
    }

    override fun onStop() {
        DiagnosticLogger.log("APP", "ACTIVITY_ON_STOP", "screen=$currentScreen")
        super.onStop()
    }

    private fun beginGuideUpdateIndicator(message: String): Long {
        val token = guideUpdateIndicatorGeneration.incrementAndGet()
        media3Handler.post {
            guideUpdateIndicatorShowRunnable?.let(media3Handler::removeCallbacks)
            guideUpdateIndicatorHideRunnable?.let(media3Handler::removeCallbacks)
            guideUpdateIndicator?.visibility = View.GONE
            val show = Runnable {
                if (guideUpdateIndicatorGeneration.get() == token && currentScreen == Screen.GUIDE) {
                    guideUpdateIndicator?.apply {
                        text = message
                        visibility = View.VISIBLE
                    }
                }
            }
            guideUpdateIndicatorShowRunnable = show
            media3Handler.postDelayed(show, UPDATE_INDICATOR_DELAY_MS)
        }
        return token
    }

    private fun finishGuideUpdateIndicator(token: Long, completedMessage: String? = null) {
        media3Handler.post {
            if (guideUpdateIndicatorGeneration.get() != token) return@post
            guideUpdateIndicatorShowRunnable?.let(media3Handler::removeCallbacks)
            guideUpdateIndicatorShowRunnable = null
            val indicator = guideUpdateIndicator
            if (completedMessage != null && indicator?.visibility == View.VISIBLE &&
                currentScreen == Screen.GUIDE) {
                indicator.text = completedMessage
                val hide = Runnable {
                    if (guideUpdateIndicatorGeneration.get() == token) indicator.visibility = View.GONE
                }
                guideUpdateIndicatorHideRunnable = hide
                media3Handler.postDelayed(hide, UPDATE_INDICATOR_COMPLETE_MS)
            } else {
                indicator?.visibility = View.GONE
            }
        }
    }

    private fun updateGuideInfo(channel: OtaChannel, airing: ProgramAiring?) {
        guideInfoText?.text = if (airing == null) {
            "${channel.displayName}  ·  No listing at this time"
        } else {
            val secondary = normalizeGuideText(airing.subtitle).ifBlank {
                normalizeGuideText(airing.description)
            }
            "${channel.displayName}  ·  ${normalizeGuideText(airing.title)}" +
                (secondary.takeIf(String::isNotBlank)?.let { "  ·  $it" } ?: "")
        }
    }

    private fun showFutureProgramOptions(channel: OtaChannel, airing: ProgramAiring) {
        if (airing.startMs <= System.currentTimeMillis()) {
            tuneChannel(channel)
            return
        }
        val start = java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT
        ).format(Date(airing.startMs))
        val builder = android.app.AlertDialog.Builder(this)
            .setTitle("Record program?")
            .setMessage("${channel.displayName} · ${airing.title}\n$start")
            .setPositiveButton("Record") { _, _ -> scheduleFutureProgram(airing, series = false) }
            .setNegativeButton("Cancel", null)
        val canRecordSeries = airing.seriesPath.isNotBlank() ||
            airing.path.startsWith("/guide/series/episodes/")
        if (canRecordSeries) {
            builder.setNeutralButton("Record series") { _, _ ->
                scheduleFutureProgram(airing, series = true)
            }
        }
        builder.show()
    }

    private fun scheduleFutureProgram(airing: ProgramAiring, series: Boolean) {
        val action = if (series) "series" else "program"
        Toast.makeText(this, "Sending $action recording request to Tablo…", Toast.LENGTH_SHORT).show()
        worker.execute {
            try {
                if (series) api.scheduleSeriesForAiring(airing.path, airing.seriesPath)
                else api.scheduleAiring(airing.path)
                runOnUiThread {
                    Toast.makeText(
                        this,
                        if (series) "${airing.title}: all episodes scheduled on Tablo."
                        else "${airing.title} scheduled on Tablo.",
                        Toast.LENGTH_LONG
                    ).show()
                    if (currentScreen == Screen.SCHEDULED) showScheduledRecordingsScreen()
                }
            } catch (e: Exception) {
                DiagnosticLogger.warn("RECORDINGS", "SCHEDULE_REQUEST_FAILED action=$action", "", e)
                runOnUiThread {
                    Toast.makeText(
                        this, "Tablo could not schedule this $action: ${e.message ?: e.javaClass.simpleName}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun currentAiringFor(channel: OtaChannel): ProgramAiring? {
        val now = System.currentTimeMillis()
        return guideAirings.asSequence()
            .filter {
                it.channelId == channel.identifier &&
                    it.startMs <= now && it.endMs > now && it.path.isNotBlank()
            }
            .maxByOrNull { it.startMs }
    }

    private fun showPlayerOptionsPanel(
        exo: ExoPlayer,
        playbackSession: String,
        playbackChannel: OtaChannel
    ) {
        val liveChannel = playingChannel?.takeIf {
            it.identifier == playbackChannel.identifier
        }

        if (liveChannel == null) {
            showPlayerOptionsItems(exo, playbackSession, null, null, null)
            return
        }

        // The Tablo reports the recording path on the tuner, not a Boolean.
        // Read it fresh each time the ExoPlayer settings control is opened.
        worker.execute {
            val recordingState = try {
                val snapshot = api.getTunerSnapshot()
                snapshot.slots.any { slot ->
                    val sameChannel = slot.channelIdentifier == liveChannel.identifier ||
                        slot.channelPath.endsWith("/${liveChannel.identifier}")
                    sameChannel && (slot.recording || slot.recordingPath.isNotBlank())
                }
            } catch (e: Exception) {
                DiagnosticLogger.warn(
                    "RECORDINGS", "PLAYER_RECORDING_STATUS_FAILED",
                    "channelId=${liveChannel.identifier}", e
                )
                null
            }

            runOnUiThread {
                if (isFinishing || player !== exo || activePlaybackSession != playbackSession) return@runOnUiThread
                showPlayerOptionsItems(
                    exo,
                    playbackSession,
                    liveChannel,
                    currentAiringFor(liveChannel),
                    recordingState
                )
            }
        }
    }

    private fun showPlayerOptionsItems(
        exo: ExoPlayer,
        playbackSession: String,
        liveChannel: OtaChannel?,
        airing: ProgramAiring?,
        recordingState: Boolean?
    ) {
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        if (liveChannel != null) {
            when {
                airing == null -> {
                    labels += "Record unavailable — current program not in guide"
                    actions += {
                        Toast.makeText(
                            this,
                            "Tablo needs the current program's guide listing to record this one airing.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                recordingState == null -> {
                    labels += "Check recording status"
                    actions += { showPlayerOptionsPanel(exo, playbackSession, liveChannel) }
                }
                recordingState -> {
                    labels += "Stop Recording · ${airing.title}"
                    actions += { setCurrentProgramRecording(airing, liveChannel, start = false) }
                }
                else -> {
                    labels += "Record · ${airing.title}"
                    actions += { setCurrentProgramRecording(airing, liveChannel, start = true) }
                }
            }
        }

        labels += "Playback Speed"
        actions += { showPlayerPlaybackSpeedOptions(exo) }
        labels += "Audio Track"
        actions += { showPlayerAudioTrackOptions(exo) }

        val title = liveChannel?.displayName?.let { "Player Options · $it" } ?: "Player Options"
        android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                actions.getOrNull(which)?.invoke()
            }
            .setNegativeButton("Close", null)
            .show()
        DiagnosticLogger.log(
            "UI", "PLAYER_OPTIONS_OPENED",
            "liveChannel=${liveChannel != null} currentAiring=${airing != null} " +
                "recordingState=${recordingState?.toString() ?: "unknown"}"
        )
    }

    private fun showPlayerPlaybackSpeedOptions(exo: ExoPlayer) {
        val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = arrayOf("0.25×", "0.5×", "0.75×", "1.0×", "1.25×", "1.5×", "2.0×")
        val current = exo.playbackParameters.speed
        val selected = speeds.indices.minByOrNull { kotlin.math.abs(speeds[it] - current) } ?: 3
        android.app.AlertDialog.Builder(this)
            .setTitle("Playback Speed")
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                if (which in speeds.indices && player === exo) {
                    exo.setPlaybackParameters(PlaybackParameters(speeds[which]))
                    DiagnosticLogger.log("PLAYBACK", "PLAYER_SPEED_CHANGED",
                        "speed=${speeds[which]}")
                }
                dialog.dismiss()
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun showPlayerAudioTrackOptions(exo: ExoPlayer) {
        val choices = exo.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { group ->
                (0 until group.length)
                    .filter { group.isTrackSupported(it) }
                    .map { index ->
                        val format = group.getTrackFormat(index)
                        val parts = listOfNotNull(
                            format.label?.takeIf(String::isNotBlank),
                            format.language?.takeIf { it.isNotBlank() && !it.equals("und", true) },
                            format.channelCount.takeIf { it > 0 }?.let { "${it}ch" }
                        ).distinct()
                        PlayerAudioTrackChoice(
                            group,
                            index,
                            parts.joinToString(" · ").ifBlank { "Audio track ${index + 1}" }
                        )
                    }
            }

        val labels = arrayOf("Auto") + choices.map { it.label }.toTypedArray()
        val selectedChoice = choices.indexOfFirst { it.group.isTrackSelected(it.trackIndex) }
        val selected = if (selectedChoice >= 0) selectedChoice + 1 else 0

        android.app.AlertDialog.Builder(this)
            .setTitle("Audio Track")
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                if (player === exo) {
                    val builder = exo.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                    if (which > 0) {
                        val choice = choices.getOrNull(which - 1)
                        if (choice != null) {
                            builder.setOverrideForType(
                                TrackSelectionOverride(choice.group.mediaTrackGroup, choice.trackIndex)
                            )
                        }
                    }
                    exo.trackSelectionParameters = builder.build()
                    DiagnosticLogger.log("PLAYBACK", "PLAYER_AUDIO_TRACK_CHANGED",
                        "selection=${labels.getOrElse(which) { "Auto" }}")
                }
                dialog.dismiss()
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun setCurrentProgramRecording(
        airing: ProgramAiring,
        channel: OtaChannel,
        start: Boolean
    ) {
        val action = if (start) "start" else "stop"
        Toast.makeText(
            this,
            if (start) "Starting recording on Tablo…" else "Stopping recording on Tablo…",
            Toast.LENGTH_SHORT
        ).show()
        DiagnosticLogger.log(
            "RECORDINGS",
            if (start) "CURRENT_PROGRAM_RECORD_REQUESTED" else "CURRENT_PROGRAM_STOP_REQUESTED",
            "channelId=${channel.identifier} airingPathPresent=${airing.path.isNotBlank()}"
        )
        worker.execute {
            try {
                if (start) api.scheduleAiring(airing.path) else api.unscheduleAiring(airing.path)
                runOnUiThread {
                    if (start) {
                        Toast.makeText(
                            this,
                            "Tablo accepted recording for ${airing.title}.",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            this,
                            "Stopped recording ${airing.title}. Live playback continues.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                DiagnosticLogger.log(
                    "RECORDINGS",
                    if (start) "CURRENT_PROGRAM_RECORD_CONFIRMED" else "CURRENT_PROGRAM_STOP_CONFIRMED",
                    "channelId=${channel.identifier} title=${airing.title}"
                )
            } catch (e: Exception) {
                DiagnosticLogger.warn(
                    "RECORDINGS",
                    if (start) "CURRENT_PROGRAM_RECORD_FAILED" else "CURRENT_PROGRAM_STOP_FAILED",
                    "channelId=${channel.identifier}", e
                )
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Tablo could not ${action} recording ${airing.title}: ${e.message ?: e.javaClass.simpleName}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showGuideLoadingScreen(message: String, allowRetry: Boolean = false) {
        currentScreen = Screen.GUIDE
        guideUiReady = false
        guideUpdateIndicator = null

        val root = FrameLayout(this).apply { setBackgroundColor(0xff0b0d12.toInt()) }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(24), dp(32), dp(24))
        }
        content.addView(ProgressBar(this).apply {
            isIndeterminate = true
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
            bottomMargin = dp(22)
            gravity = Gravity.CENTER_HORIZONTAL
        })
        content.addView(TextView(this).apply {
            text = message
            textSize = 19f
            gravity = Gravity.CENTER
            setTextColor(0xffdce3ef.toInt())
            maxWidth = dp(620)
        })
        if (allowRetry) {
            content.addView(Button(this).apply {
                text = "Retry Tablo connection"
                setOnClickListener {
                    showGuideLoadingScreen("Retrying your Tablo connection…")
                    refreshGuideInBackground("startup_retry")
                }
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(20)
                gravity = Gravity.CENTER_HORIZONTAL
            })
        }
        root.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        setContentView(root)
    }

    private fun buildUi() {
        currentScreen = Screen.GUIDE
        val view = guideView ?: EpgGuideView(this).also { created ->
            guideView = created
            created.onSelectedChannel = ::tuneChannel
            created.onSelectedProgramChanged = ::updateGuideInfo
            created.onSelectFutureProgram = ::showFutureProgramOptions
            created.onOpenSidebar = ::openSidebar
        }
        view.submitPrepared(preparedGuideData)
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        val root = FrameLayout(this)
        root.addView(view, FrameLayout.LayoutParams(-1, -1).apply { bottomMargin = dp(78) })
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(5), dp(14), dp(5))
            setBackgroundColor(0xff0b0d12.toInt())
        }
        guideInfoText = TextView(this).apply {
            textSize = 15f
            setTextColor(0xfff0f3f5.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val help = TextView(this).apply {
            text = "◀ MENU    ▲/▼ CHANNEL    ▶ 30 MIN    PAGE ◀/▶ 6 HOURS    FF/REW 1 DAY    SELECT WATCH / FUTURE RECORD"
            textSize = 12f
            setTextColor(0xffaebdc7.toInt())
            gravity = Gravity.END
        }
        footer.addView(guideInfoText)
        footer.addView(help)
        root.addView(footer, FrameLayout.LayoutParams(-1, dp(78), Gravity.BOTTOM))
        guideUpdateIndicator = TextView(this).apply {
            textSize = 11f
            setTextColor(0xfff2f4f8.toInt())
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable().apply {
                setColor(0xe61b2433.toInt())
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), 0xff3a4b65.toInt())
            }
            visibility = View.GONE
            elevation = dp(4).toFloat()
        }
        root.addView(
            guideUpdateIndicator,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(10)
                marginEnd = dp(14)
            }
        )
        setContentView(root)
        guideUiReady = true
        guideStatusText = help
        view.selectedChannel()?.let { selected -> updateGuideInfo(selected, view.selectedProgram()) }
        if (guideChannels.isEmpty() || guideAirings.isEmpty()) {
            guideStatusText?.text = if (api.session == null) "Sign in to load your Tablo guide" else "Loading saved guide…"
        } else {
            guideStatusText?.text = "Offline guide ready · ${guideChannels.size} channels · ${guideAirings.size} listings"
        }
        view.requestFocus()
    }

    private fun showSignInScreen() {
        currentScreen = Screen.SIGN_IN
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isFocusable = false
            setBackgroundColor(0xff0b0d12.toInt())
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), dp(30), dp(32), dp(30))
            background = GradientDrawable().apply {
                setColor(0xff161a23.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xff2a3140.toInt())
            }
        }
        card.addView(TextView(this).apply {
            text = "TabloStream Player"
            textSize = 17f
            setTextColor(0xff5b8cff.toInt())
            setTypeface(null, Typeface.BOLD)
        })
        card.addView(TextView(this).apply {
            text = "Let's get your guide ready"
            textSize = 30f
            setTextColor(0xfff2f4f8.toInt())
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(8))
        })
        card.addView(TextView(this).apply {
            text = "Sign in once. The app will then verify your saved guide and automatically download it when it is missing or out of date."
            textSize = 16f
            setTextColor(0xff9aa3b5.toInt())
            setPadding(0, 0, 0, dp(22))
        })
        fun step(text: String): TextView = TextView(this).apply {
            this.text = "✓   $text"
            textSize = 17f
            setTextColor(0xfff2f4f8.toInt())
            setPadding(dp(15), dp(13), dp(15), dp(13))
            background = GradientDrawable().apply {
                setColor(0xff1f2430.toInt())
                cornerRadius = dp(9).toFloat()
            }
        }
        card.addView(step("1. Sign in to Tablo"))
        card.addView(TextView(this).apply {
            text = "Your Tablo account is used to find and authorize your device."
            textSize = 13f
            setTextColor(0xff9aa3b5.toInt())
            setPadding(dp(15), dp(5), dp(10), dp(13))
        })
        signInGuideStepText = step("2. Verify and restore the complete guide")
        card.addView(signInGuideStepText)
        card.addView(TextView(this).apply {
            text = "The saved copy is checked automatically. If it is missing or the Tablo reports a newer guide, the complete guide is downloaded and cached locally."
            textSize = 13f
            setTextColor(0xff9aa3b5.toInt())
            setPadding(dp(15), dp(5), dp(10), dp(20))
        })
        email = EditText(this).apply {
            hint = "Tablo email address"
            setSingleLine(true)
            textSize = 17f
            inputType = 33
            setTextColor(0xfff2f4f8.toInt())
            setHintTextColor(0xff9aa3b5.toInt())
            setPadding(dp(15), dp(13), dp(15), dp(13))
            background = GradientDrawable().apply {
                setColor(0xff0b0d12.toInt())
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), 0xff343c4d.toInt())
            }
        }
        password = EditText(this).apply {
            hint = "Tablo password"
            setSingleLine(true)
            textSize = 17f
            inputType = 129
            setTextColor(0xfff2f4f8.toInt())
            setHintTextColor(0xff9aa3b5.toInt())
            setPadding(dp(15), dp(13), dp(15), dp(13))
            background = GradientDrawable().apply {
                setColor(0xff0b0d12.toInt())
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), 0xff343c4d.toInt())
            }
        }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(email, LinearLayout.LayoutParams(-1, dp(56)))
            addView(password, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(12) })
        }
        card.addView(fields)
        status = TextView(this).apply {
            text = "Sign in is the first step. Guide verification and download happen automatically afterward."
            textSize = 14f
            setTextColor(0xff9aa3b5.toInt())
            setPadding(0, dp(14), 0, dp(12))
        }
        card.addView(status)
        login = Button(this).apply {
            text = "Sign in and load guide"
            textSize = 17f
            isAllCaps = false
            setTextColor(0xfff2f4f8.toInt())
            background = GradientDrawable().apply {
                setColor(0xff5b8cff.toInt())
                cornerRadius = dp(9).toFloat()
            }
            setOnClickListener { signIn() }
        }
        card.addView(login, LinearLayout.LayoutParams(-1, dp(58)))
        val cardWidth = minOf(dp(680), (resources.displayMetrics.widthPixels - dp(40)).coerceAtLeast(dp(280)))
        card.layoutParams = FrameLayout.LayoutParams(cardWidth, -2, Gravity.CENTER_HORIZONTAL)
        scroll.addView(card)
        setContentView(scroll)
        email.requestFocus()
        DiagnosticLogger.log("UI", "FIRST_RUN_SIGN_IN_SCREEN_SHOWN",
            "signInStepPreselected=true guideVerificationAutomatic=true")
    }

    private enum class Screen { SIGN_IN, GUIDE, SIDEBAR, SETTINGS, RECORDINGS, SCHEDULED, PLAYER }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && currentScreen == Screen.GUIDE) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_CHANNEL_UP -> {
                    guideView?.moveChannelPage(-1)
                    DiagnosticLogger.log("GUIDE", "CHANNEL_PAGE_MOVE", "direction=up")
                    return true
                }
                android.view.KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    guideView?.moveChannelPage(1)
                    DiagnosticLogger.log("GUIDE", "CHANNEL_PAGE_MOVE", "direction=down")
                    return true
                }
                android.view.KeyEvent.KEYCODE_MENU,
                android.view.KeyEvent.KEYCODE_SETTINGS -> {
                    openSidebar()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun openSidebar() {
        if (currentScreen != Screen.GUIDE) return
        guidePositionBeforeMenu = guideView?.capturePosition()
        val root = guideView?.parent as? FrameLayout ?: return
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(16), dp(12), dp(12))
            setBackgroundColor(0xf018252f.toInt())
            elevation = dp(16).toFloat()
        }
        panel.addView(TextView(this).apply {
            text = "TabloStream Player"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(4), dp(8), dp(20))
        })
        val settingsOption = sidebarButton("Settings") { showSettingsScreen() }
        val recordingsOption = sidebarButton("Tablo Recordings") { showRecordingsScreen() }
        val scheduledOption = sidebarButton("Future Recordings") { showScheduledRecordingsScreen() }
        panel.addView(settingsOption)
        panel.addView(recordingsOption)
        panel.addView(scheduledOption)
        val params = FrameLayout.LayoutParams(dp(240), -1, Gravity.START)
        root.addView(panel, params)
        sidebarPanel = panel
        currentScreen = Screen.SIDEBAR
        settingsOption.requestFocus()
        DiagnosticLogger.log("UI", "SIDEBAR_OPENED")
    }

    private fun sidebarButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 16f
        minHeight = dp(52)
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun closeSidebar() {
        if (currentScreen != Screen.SIDEBAR) return
        val panel = sidebarPanel
        (panel?.parent as? android.view.ViewGroup)?.removeView(panel)
        sidebarPanel = null
        currentScreen = Screen.GUIDE
        guidePositionBeforeMenu?.let { guideView?.restorePosition(it) }
        guidePositionBeforeMenu = null
        guideView?.requestFocus()
        DiagnosticLogger.log("UI", "SIDEBAR_CLOSED")
    }

    private fun showSettingsScreen() {
        currentScreen = Screen.SETTINGS
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(30), dp(20), dp(30), dp(18))
            setBackgroundColor(0xff101820.toInt())
        }
        root.addView(TextView(this).apply {
            text = "Settings"
            textSize = 30f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        status = TextView(this).apply {
            textSize = 18f
            setTextColor(0xffc2d0d9.toInt())
            setPadding(0, dp(10), 0, dp(12))
            text = if (api.session == null) "Not signed in to Tablo." else "Tablo session saved."
        }
        root.addView(status)
        val session = api.session
        root.addView(TextView(this).apply {
            text = if (session == null) "Tablo connection: Sign-in required" else
                "Device: ${session.deviceName}\nServer: ${session.serverId}\nProfile: ${session.profileId}"
            textSize = 17f
            setTextColor(0xffe4ebef.toInt())
            setPadding(0, 0, 0, dp(12))
        })
        email = EditText(this).apply {
            hint = "Tablo email"
            setSingleLine(true)
            textSize = 18f
            inputType = 33
            visibility = if (session == null) View.VISIBLE else View.GONE
        }
        password = EditText(this).apply {
            hint = "Tablo password"
            setSingleLine(true)
            textSize = 18f
            inputType = 129
            visibility = if (session == null) View.VISIBLE else View.GONE
        }
        login = Button(this).apply {
            text = if (session == null) "Sign in to Tablo" else "Reconnect Tablo"
            setOnClickListener { if (api.session == null) signIn() else loadGuide() }
        }
        guide = Button(this).apply {
            text = if (guideChannels.isEmpty()) "Load channel guide" else "Refresh channel guide"
            setOnClickListener { loadGuide() }
        }
        root.addView(email)
        root.addView(password)
        root.addView(login)
        root.addView(guide)
        settingsLastRefreshText = TextView(this).apply {
            text = guideCacheSummary()
            textSize = 16f
            setTextColor(0xffc2d0d9.toInt())
            setPadding(0, dp(12), 0, dp(8))
        }
        root.addView(settingsLastRefreshText)
        root.addView(sidebarButton("Check Tablo connection and device information") {
            checkTabloConnection()
        })
        root.addView(sidebarButton("Export Diagnostics") { exportDiagnostics() })
        root.addView(TextView(this).apply {
            text = "Persistent structured diagnostics · bounded rotating files · wall + monotonic timestamps\nExport Diagnostics creates a ZIP of the available app logs and incident timeline."
            textSize = 13f
            setTextColor(0xffa9bac5.toInt())
            setPadding(0, dp(8), 0, dp(8))
        })
        root.addView(sidebarButton("Inspect Android video codecs") { showAndroidCodecInventory() })
        root.addView(sidebarButton("Playback settings") { showPlaybackSettings() })
        val back = sidebarButton("Back to Guide") { returnToGuide() }
        root.addView(back)
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)
        back.requestFocus()
        DiagnosticLogger.log("UI", "SETTINGS_OPENED")
    }

    private fun checkTabloConnection() {
        if (api.session == null) {
            status.text = "Sign in to Tablo to check the connection."
            return
        }
        status.text = "Checking Tablo on the local network…"
        worker.execute {
            try {
                api.validateConnection()
                val info = api.serverInfo()
                val guideStatus = api.guideStatus()
                runOnUiThread {
                    status.text = "Connected: ${info.optString("name", api.session?.deviceName)} · ${info.optString("version", "firmware version unavailable")}\nLocal guide seeded: ${guideStatus.optBoolean("guide_seeded", false)} · last update: ${guideStatus.optString("last_update", "unknown")}"
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Tablo connection failed: ${e.message ?: e.javaClass.simpleName}" }
            }
        }
    }

    private fun showRecordingsScreen() {
        currentScreen = Screen.RECORDINGS
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(16))
            setBackgroundColor(0xff101820.toInt())
        }
        root.addView(TextView(this).apply {
            text = "Watch Recorded Video"
            textSize = 29f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        val message = TextView(this).apply {
            text = if (recordingItems.isEmpty()) "Loading recordings from the Tablo…" else "${recordingItems.size} recordings available"
            textSize = 17f
            setTextColor(0xffc2d0d9.toInt())
            setPadding(0, dp(8), 0, dp(10))
        }
        root.addView(message)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val back = sidebarButton("Back to Guide") { returnToGuide() }
        root.addView(back)
        setContentView(root)
        back.requestFocus()
        fun renderRecordings(recordings: List<TabloRecording>, resultMessage: String) {
            message.text = resultMessage
            list.removeAllViews()
            recordings.forEach { recording ->
                val item = sidebarButton(recordingLabel(recording)) { playRecording(recording) }
                item.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                item.textSize = 18f
                item.minHeight = dp(82)
                list.addView(item)
            }
            if (recordings.isNotEmpty()) list.getChildAt(0).requestFocus()
        }
        if (recordingItems.isNotEmpty()) {
            val ageMinutes = if (recordingCacheSavedAtMs > 0L)
                (System.currentTimeMillis() - recordingCacheSavedAtMs).coerceAtLeast(0L) / 60_000L else -1L
            renderRecordings(recordingItems, "Saved local copy · ${recordingItems.size} recordings · age ${ageMinutes} min")
            DiagnosticLogger.log("RECORDINGS", "CACHED_LIST_RESTORED", "recordings=${recordingItems.size} ageMinutes=$ageMinutes")
        }
        DiagnosticLogger.log("RECORDINGS", "LIBRARY_SCREEN_OPENED", "cached=${recordingItems.size}")
        worker.execute {
            try {
                val recordings = api.fetchRecordings()
                val identity = currentGuideIdentity() ?: throw ApiException(401, "Tablo session is unavailable.")
                offlineRecordingCache.write(identity, recordings, System.currentTimeMillis())
                runOnUiThread {
                    recordingItems = recordings
                    recordingCacheSavedAtMs = System.currentTimeMillis()
                    renderRecordings(recordings,
                        if (recordings.isEmpty()) "Tablo reports no recordings." else "Updated local copy · ${recordings.size} recordings")
                }
            } catch (e: Exception) {
                DiagnosticLogger.warn("RECORDINGS", "LIBRARY_REFRESH_FAILED_CACHE_RETAINED", "", e)
                runOnUiThread {
                    message.text = if (recordingItems.isNotEmpty())
                        "Tablo unavailable · showing saved local copy (${recordingItems.size} recordings)"
                    else "No local recording list is cached. Tablo could not be reached: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    private fun showScheduledRecordingsScreen() {
        currentScreen = Screen.SCHEDULED
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(16))
            setBackgroundColor(0xff101820.toInt())
        }
        root.addView(TextView(this).apply {
            text = "Scheduled Recordings"
            textSize = 29f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        val message = TextView(this).apply {
            text = "Checking your Tablo schedule…"
            textSize = 17f
            setTextColor(0xffc2d0d9.toInt())
            setPadding(0, dp(8), 0, dp(10))
        }
        root.addView(message)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = false
        }
        root.addView(ScrollView(this).apply { addView(list) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        var loadSchedule: (() -> Unit)? = null
        val refresh = sidebarButton("Refresh from Tablo") { loadSchedule?.invoke() }
        root.addView(refresh)
        val back = sidebarButton("Back to Guide") { returnToGuide() }
        root.addView(back)
        setContentView(root)
        refresh.requestFocus()

        fun addHeading(text: String) {
            list.addView(TextView(this).apply {
                this.text = text
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(0xff69b9ff.toInt())
                setPadding(0, dp(14), 0, dp(5))
            })
        }
        fun addEntry(text: String) {
            list.addView(TextView(this).apply {
                this.text = text
                textSize = 18f
                setTextColor(0xfff0f3f5.toInt())
                setPadding(dp(10), dp(9), dp(10), dp(9))
                setBackgroundColor(0xff182331.toInt())
            }, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(5)
            })
        }
        loadSchedule = {
            message.text = "Checking your Tablo schedule over the local network…"
            refresh.isEnabled = false
            worker.execute {
                try {
                    val airings = api.fetchScheduledAirings()
                    var seriesQueryWarning = ""
                    val series = try {
                        api.fetchScheduledSeries()
                    } catch (e: Exception) {
                        seriesQueryWarning = e.message ?: e.javaClass.simpleName
                        DiagnosticLogger.warn("RECORDINGS", "SCHEDULED_SERIES_QUERY_UNAVAILABLE", "", e)
                        emptyList()
                    }
                    runOnUiThread {
                        refresh.isEnabled = true
                        if (currentScreen != Screen.SCHEDULED) return@runOnUiThread
                        list.removeAllViews()
                        if (airings.isNotEmpty()) {
                            addHeading("UPCOMING / ACTIVE AIRINGS")
                            airings.forEach { item ->
                                val airing = item.airing
                                val channel = guideChannels.firstOrNull { it.identifier == airing.channelId }
                                val startText = java.text.DateFormat.getDateTimeInstance(
                                    java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT
                                ).format(Date(airing.startMs))
                                val state = if (airing.startMs <= System.currentTimeMillis() &&
                                    airing.endMs > System.currentTimeMillis()) "Recording now" else "Scheduled"
                                val qualifier = item.scheduleQualifier.takeIf(String::isNotBlank)
                                    ?.let { " · $it" }.orEmpty()
                                addEntry("${airing.title}\n$startText · ${channel?.displayName ?: "Channel ${airing.channelId}"} · $state$qualifier")
                            }
                        }
                        if (series.isNotEmpty()) {
                            addHeading("SERIES RULES")
                            series.forEach { rule ->
                                val ruleText = if (rule.scheduleRule == "new") "New episodes" else "All episodes"
                                addEntry("${rule.title}\n$ruleText · ${rule.scheduledCount} upcoming airing(s)")
                            }
                        }
                        if (airings.isEmpty() && series.isEmpty()) {
                            addEntry("The Tablo reports no scheduled recordings.")
                        }
                        val suffix = if (seriesQueryWarning.isBlank()) "" else
                            " · series rules unavailable: $seriesQueryWarning"
                        message.text = "Updated from Tablo · ${airings.size} scheduled airing(s) · ${series.size} series rule(s)$suffix"
                        DiagnosticLogger.log("RECORDINGS", "SCHEDULED_SCREEN_UPDATED",
                            "airings=${airings.size} seriesRules=${series.size} seriesQueryWarning=${seriesQueryWarning.isNotBlank()}")
                    }
                } catch (e: Exception) {
                    DiagnosticLogger.warn("RECORDINGS", "SCHEDULED_SCREEN_REFRESH_FAILED", "", e)
                    runOnUiThread {
                        refresh.isEnabled = true
                        if (currentScreen == Screen.SCHEDULED) {
                            message.text = "Could not read the schedule from your Tablo: ${e.message ?: e.javaClass.simpleName}"
                        }
                    }
                }
            }
        }
        loadSchedule?.invoke()
    }

    private fun recordingLabel(recording: TabloRecording): String {
        val date = if (recording.recordedAtMs > 0L) java.text.DateFormat.getDateTimeInstance().format(Date(recording.recordedAtMs)) else "Date unavailable"
        val duration = if (recording.durationMs > 0L) "${recording.durationMs / 60_000L} min" else "Duration unavailable"
        return buildString {
            append(recording.title)
            if (recording.subtitle.isNotBlank()) append("\n${recording.subtitle}")
            append("\n$date · $duration")
            if (recording.channelName.isNotBlank()) append(" · ${recording.channelName}")
            if (recording.description.isNotBlank()) append("\n${recording.description.take(180)}")
            if (!recording.ready) append(" · not ready")
        }
    }

    private fun playRecording(recording: TabloRecording) {
        if (!recording.ready) {
            Toast.makeText(this, "This recording is not ready to play.", Toast.LENGTH_LONG).show()
            return
        }
        playerReturnScreen = Screen.RECORDINGS
        worker.execute {
            try {
                val stream = api.startRecordingWatch(recording.path)
                activeWatchToken = stream.token
                activeWatchStartedElapsedMs = SystemClock.elapsedRealtime()
                runOnUiThread {
                    DiagnosticLogger.log("PLAYBACK", "RECORDING_SELECTED", "recordingPathPresent=true")
                    showPlayer(recordingAsChannel(recording), stream.playlistUrl)
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Could not start recording: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show() }
                DiagnosticLogger.error("PLAYBACK", "RECORDING_START_FAILED", e)
            }
        }
    }

    private fun recordingAsChannel(recording: TabloRecording) = OtaChannel(
        identifier = recording.path.substringAfterLast('/'),
        major = 0,
        minor = 0,
        callSign = recording.title,
        network = "Recorded"
    )

    private fun returnToGuide() {
        sidebarPanel = null
        val savedPosition = guidePositionBeforeMenu
        buildUi()
        savedPosition?.let { guideView?.restorePosition(it) }
        guidePositionBeforeMenu = null
        DiagnosticLogger.log("UI", "RETURNED_TO_GUIDE",
            "restoredChannel=${savedPosition?.channelId.orEmpty()} restoredTimeMs=${savedPosition?.selectedTimeMs ?: -1L}")
    }

    private fun exportDiagnostics() {
        val intent = android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(android.content.Intent.EXTRA_TITLE, "tablo-media3-diagnostics.zip")
        }
        startActivityForResult(intent, REQUEST_EXPORT_DIAGNOSTICS)
    }

    @Deprecated("Activity result API retained for API 24 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_EXPORT_DIAGNOSTICS || resultCode != RESULT_OK || data?.data == null) return
        try {
            DiagnosticLogger.log("DIAGNOSTICS", "EXPORT_REQUESTED")
            DiagnosticLogger.flush(2500L)
            val logs = DiagnosticLogger.logFiles()
            contentResolver.openOutputStream(data.data!!)?.use { output ->
                java.util.zip.ZipOutputStream(output).use { zip ->
                    logs.forEach { file ->
                        if (!file.isFile) return@forEach
                        zip.putNextEntry(java.util.zip.ZipEntry(file.name))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
            status.text = "Diagnostic logs exported."
        } catch (e: Exception) {
            status.text = "Could not export diagnostics: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun showAndroidCodecInventory() {
        val codecs = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        val videoDecoders = codecs.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.startsWith("video/") }
        }
        val mpeg2Decoders = videoDecoders.filter { info ->
            info.supportedTypes.any { it.equals("video/mpeg2", ignoreCase = true) }
        }

        val report = StringBuilder()
        report.append("ANDROID MEDIA CODEC INVENTORY\n")
        report.append("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n")
        report.append("Android API: ${android.os.Build.VERSION.SDK_INT}\n\n")
        report.append("MPEG-2 DECODERS: ${mpeg2Decoders.size}\n")

        if (mpeg2Decoders.isEmpty()) {
            report.append("No Android MediaCodec decoder advertises video/mpeg2.\n")
        } else {
            mpeg2Decoders.forEach { info ->
                report.append("\n${info.name}\n")
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    report.append("Hardware accelerated: ${info.isHardwareAccelerated}\n")
                    report.append("Software only: ${info.isSoftwareOnly}\n")
                    report.append("Vendor: ${info.isVendor}\n")
                }
                val mime = info.supportedTypes.first {
                    it.equals("video/mpeg2", ignoreCase = true)
                }
                val caps = info.getCapabilitiesForType(mime)
                report.append("Color formats: ${caps.colorFormats.joinToString { "0x%08X".format(it) }}\n")
                caps.videoCapabilities?.let { video ->
                    report.append("Width range: ${video.supportedWidths}\n")
                    report.append("Height range: ${video.supportedHeights}\n")
                    report.append("1080x1920 size supported: ${video.isSizeSupported(1920, 1080)}\n")
                }
                report.append("Profiles: ${caps.profileLevels.joinToString { "profile=${it.profile},level=${it.level}" }}\n")
            }
        }

        report.append("\nOTHER VIDEO DECODERS (${videoDecoders.size}):\n")
        videoDecoders.forEach { info ->
            val types = info.supportedTypes.filter { it.startsWith("video/") }
            val hardware = if (android.os.Build.VERSION.SDK_INT >= 29) {
                if (info.isHardwareAccelerated) "hardware"
                else if (info.isSoftwareOnly) "software"
                else "unspecified"
            } else {
                "classification unavailable"
            }
            report.append("${info.name} [$hardware]: ${types.joinToString()}\n")
        }

        // Automatically save the latest inventory so it can be retrieved over ADB.
        // App-specific external Documents storage requires no storage permission.
        val reportFile = File(
            getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS) ?: filesDir,
            "android-codec-inventory.txt"
        )
        val saveMessage = try {
            reportFile.parentFile?.mkdirs()
            reportFile.writeText(report.toString())
            "Codec report saved: ${reportFile.absolutePath}"
        } catch (e: Exception) {
            "Could not save codec report: ${e.message ?: e.javaClass.simpleName}"
        }

        android.app.AlertDialog.Builder(this)
            .setTitle("Android codec inventory")
            .setMessage(report.toString())
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy report") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("Android codec inventory", report.toString())
                )
                Toast.makeText(this, "Codec report copied.", Toast.LENGTH_SHORT).show()
            }
            .show()
        Toast.makeText(this, saveMessage, Toast.LENGTH_LONG).show()
    }

    private fun showPlaybackSettings() {
        val choices = arrayOf("Automatic", "Off", "YADIF (FFmpeg)", "Decoder", "BWDIF (60 fps)")
        val selected = playbackPrefs.getInt("deinterlace_mode_v2", 0).coerceIn(0, 4)
        val decoderModes = arrayOf(
            "FFmpeg software",
            "Hardware preferred (software fallback)",
            "HARDWARE ONLY (stop on failure)"
        )
        val currentDecoder = playbackPrefs.getInt("video_decoder_mode", 2).coerceIn(0, 2)
        android.app.AlertDialog.Builder(this)
            .setTitle("Playback Settings")
            .setSingleChoiceItems(choices, selected) { dialog, which ->
                playbackPrefs.edit().putInt("deinterlace_mode_v2", which).apply()
                dialog.dismiss()
                Toast.makeText(
                    this,
                    "Deinterlacing: ${choices[which]} (applies to the next channel tune)",
                    Toast.LENGTH_LONG
                ).show()
                showPlaybackSettings()
            }
            .setPositiveButton("Decoder: ${decoderModes[currentDecoder]}") { dialog, _ ->
                val next = (currentDecoder + 1) % decoderModes.size
                playbackPrefs.edit().putInt("video_decoder_mode", next).apply()
                dialog.dismiss()
                Toast.makeText(this, "Video decoder: ${decoderModes[next]}", Toast.LENGTH_LONG).show()
                showPlaybackSettings()
            }
            .setNeutralButton("Inspect Android video codecs") { dialog, _ ->
                dialog.dismiss()
                showAndroidCodecInventory()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun signIn() {
        val user = email.text.toString().trim()
        val pass = password.text.toString()
        if (user.isBlank() || pass.isEmpty()) {
            Toast.makeText(this, "Enter your Tablo email and password.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!guideRefreshGuard.tryStart()) {
            status.text = "A guide refresh is already in progress."
            return
        }
        // Replace the credential form with a clear progress state so a slow cloud
        // device-selection request never looks like a frozen sign-in screen.
        email.visibility = View.GONE
        password.visibility = View.GONE
        login.visibility = View.GONE
        status.text = "Signing in to Tablo…"
        status.textSize = 20f
        status.setTextColor(0xfff2f4f8.toInt())
        status.setPadding(0, dp(24), 0, dp(24))
        busy(true, "Signing in to Tablo…")
        worker.execute {
            try {
                api.login(user, pass) { message ->
                    runOnUiThread {
                        status.text = message
                        signInGuideStepText?.text = "✓   2. Verifying your saved guide…"
                    }
                }
                runOnUiThread {
                    status.text = "Tablo device selected · connecting to it locally…"
                    signInGuideStepText?.text = "…   2. Connecting to your Tablo locally…"
                }
                restoreOfflineCaches()
                var syncResult: GuideSyncResult? = null
                var guideError: Exception? = null
                try {
                    syncResult = checkGuideCacheAgainstServerOnWorker("after_sign_in") { message ->
                        runOnUiThread {
                            status.text = message
                            signInGuideStepText?.text = "…   2. $message"
                        }
                    }
                } catch (e: Exception) {
                    guideError = e
                    DiagnosticLogger.warn("GUIDE", "POST_LOGIN_GUIDE_CHECK_FAILED_CACHE_RETAINED", "", e)
                }
                runOnUiThread {
                    val message = syncResult?.message
                        ?: "Signed in. The guide could not be checked yet: ${guideError?.message ?: "local Tablo unavailable"}"
                    val displayChannels = syncResult?.snapshot?.channels ?: guideChannels
                    val displayAirings = syncResult?.snapshot?.airings ?: guideAirings
                    if (syncResult != null) {
                        guideCacheSavedAtMs = syncResult.snapshot.savedAtMs
                        guideServerLastUpdate = syncResult.snapshot.serverGuideLastUpdate
                        legacyGuideCacheRestored = false
                    }
                    if (currentScreen == Screen.SIGN_IN) {
                        if (displayChannels.isNotEmpty() && displayAirings.isNotEmpty()) {
                            showGuideLoadingScreen("Preparing your guide…")
                            updateGuide(displayChannels, displayAirings, message) {
                                if (!isFinishing) {
                                    buildUi()
                                    guideStatusText?.text = message
                                }
                            }
                        } else {
                            showGuideLoadingScreen(message, allowRetry = api.session != null)
                        }
                    } else {
                        updateGuide(displayChannels, displayAirings, message)
                        status.text = message
                        email.visibility = View.GONE
                        password.visibility = View.GONE
                    }
                    settingsLastRefreshText?.text = guideCacheSummary()
                }
            } catch (e: Exception) {
                runOnUiThread { busy(false, "Sign-in failed: ${e.message ?: e.javaClass.simpleName}") }
            } finally {
                guideRefreshGuard.finish()
                runOnUiThread {
                    if (::login.isInitialized) login.isEnabled = true
                    if (::guide.isInitialized) guide.isEnabled = true
                }
            }
        }
    }

    private fun loadGuide() {
        refreshGuideInBackground("settings", force = true)
    }

    private data class GuideSnapshot(
        val channels: List<OtaChannel>,
        val airings: List<ProgramAiring>,
        val savedAtMs: Long,
        val serverGuideLastUpdate: String
    )

    private data class GuideSyncResult(
        val snapshot: GuideSnapshot,
        val downloaded: Boolean,
        val message: String
    )

    private fun refreshGuideInBackground(reason: String, force: Boolean = false) {
        if (api.session == null) {
            DiagnosticLogger.log("GUIDE", "REFRESH_SKIPPED", "reason=no_session")
            return
        }
        if (!guideRefreshGuard.tryStart()) {
            DiagnosticLogger.log("GUIDE", "REFRESH_SKIPPED", "reason=already_running")
            return
        }
        val indicatorToken = beginGuideUpdateIndicator("Updating guide…")
        DiagnosticLogger.log("GUIDE", "REFRESH_REQUESTED",
            "reason=$reason cachedChannels=${guideChannels.size} cachedAirings=${guideAirings.size}")
        worker.execute {
            try {
                val result = if (force) {
                    api.validateConnection()
                    val serverStatus = api.guideStatus()
                    if (serverStatus.has("guide_seeded") && !serverStatus.optBoolean("guide_seeded")) {
                        throw ApiException(0, "The Tablo has not finished preparing its guide yet.")
                    }
                    val revision = serverStatus.optString("last_update").takeIf {
                        it.isNotBlank() && it != "null"
                    }.orEmpty()
                    GuideSyncResult(refreshGuideOnWorker(revision), true,
                        "Complete guide downloaded and saved locally.")
                } else {
                    checkGuideCacheAgainstServerOnWorker(reason)
                }

                runOnUiThread {
                    guideCacheSavedAtMs = result.snapshot.savedAtMs
                    guideServerLastUpdate = result.snapshot.serverGuideLastUpdate
                    legacyGuideCacheRestored = false
                    val guideChanged = result.downloaded ||
                        result.snapshot.channels != guideChannels ||
                        result.snapshot.airings != guideAirings
                    if (guideChanged) {
                        updateGuide(result.snapshot.channels, result.snapshot.airings, result.message) {
                            if (!guideUiReady && !isFinishing) {
                                buildUi()
                                guideStatusText?.text = result.message
                            }
                            finishGuideUpdateIndicator(
                                indicatorToken,
                                if (result.downloaded) "Guide updated" else "Guide ready"
                            )
                        }
                    } else {
                        guideStatusText?.text = result.message
                        finishGuideUpdateIndicator(indicatorToken)
                    }
                    if (::status.isInitialized) status.text = result.message
                    settingsLastRefreshText?.text = guideCacheSummary()
                    DiagnosticLogger.log("GUIDE", "STARTUP_GUIDE_CHECK_COMPLETE",
                        "downloaded=${result.downloaded} changed=$guideChanged " +
                            "channels=${result.snapshot.channels.size} airings=${result.snapshot.airings.size} " +
                            "serverRevisionPresent=${result.snapshot.serverGuideLastUpdate.isNotBlank()}")
                }
            } catch (e: Exception) {
                DiagnosticLogger.warn("GUIDE", "REFRESH_FAILED_COMPLETE_CACHE_RETAINED reason=$reason", "", e)
                runOnUiThread {
                    finishGuideUpdateIndicator(indicatorToken)
                    if (!guideUiReady) {
                        showGuideLoadingScreen(
                            "Couldn't load the guide from Tablo. Check that your ONN can reach Tablo on the local network.\n\n${e.message ?: e.javaClass.simpleName}",
                            allowRetry = true
                        )
                    } else {
                        guideStatusText?.text = if (guideChannels.isNotEmpty() && guideAirings.isNotEmpty()) {
                            "Tablo unavailable · saved guide remains available offline (${guideAirings.size} listings)"
                        } else {
                            "No complete cached guide yet · connect to your Tablo on the local network"
                        }
                    }
                    if (::status.isInitialized) status.text =
                        "Guide check failed; existing saved data was retained: ${e.message ?: e.javaClass.simpleName}"
                    settingsLastRefreshText?.text = guideCacheSummary()
                }
            } finally {
                guideRefreshGuard.finish()
                runOnUiThread { if (::guide.isInitialized) guide.isEnabled = true }
            }
        }
    }

    /**
     * Tablo's local last_update revision is the freshness signal for the cached guide.
     * No content hash is needed: the saved snapshot's structure and completeness are checked
     * when it is read, and revision equality determines whether Tablo has newer guide data.
     */
    private fun checkGuideCacheAgainstServerOnWorker(
        reason: String,
        onProgress: ((String) -> Unit)? = null
    ): GuideSyncResult {
        api.validateConnection()
        onProgress?.invoke("Connected to Tablo · checking your saved guide…")
        val serverStatus = api.guideStatus()
        if (serverStatus.has("guide_seeded") && !serverStatus.optBoolean("guide_seeded")) {
            throw ApiException(0, "The Tablo has not finished preparing its guide yet.")
        }
        val serverRevision = serverStatus.optString("last_update").takeIf {
            it.isNotBlank() && it != "null"
        }.orEmpty()
        val identity = currentGuideIdentity() ?: throw ApiException(401, "Tablo session is unavailable.")
        val cached = offlineGuideStore.read(identity)

        if (cached != null && serverRevision.isNotBlank() &&
            cached.serverGuideLastUpdate == serverRevision) {
            DiagnosticLogger.log("OFFLINE_CACHE", "CACHED_GUIDE_REVISION_MATCH",
                "reason=$reason channels=${cached.channels.size} airings=${cached.airings.size}")
            val enrichedChannels = enrichChannelLogosFromTabloMetadata(cached.channels)
            if (enrichedChannels != cached.channels) {
                offlineGuideStore.write(identity, enrichedChannels, cached.airings,
                    cached.savedAtMs, cached.serverGuideLastUpdate)
            }
            return GuideSyncResult(
                GuideSnapshot(enrichedChannels, cached.airings, cached.savedAtMs, serverRevision),
                false,
                "Saved guide is current · ${enrichedChannels.size} channels"
            )
        }

        if (cached != null && serverRevision.isBlank()) {
            DiagnosticLogger.log("OFFLINE_CACHE", "TABLO_GUIDE_REVISION_UNAVAILABLE_USING_CACHE",
                "reason=$reason channels=${cached.channels.size} airings=${cached.airings.size}")
            val enrichedChannels = enrichChannelLogosFromTabloMetadata(cached.channels)
            if (enrichedChannels != cached.channels) {
                offlineGuideStore.write(identity, enrichedChannels, cached.airings,
                    cached.savedAtMs, cached.serverGuideLastUpdate)
            }
            return GuideSyncResult(
                GuideSnapshot(enrichedChannels, cached.airings, cached.savedAtMs, cached.serverGuideLastUpdate),
                false,
                "Saved guide loaded · Tablo revision unavailable"
            )
        }

        DiagnosticLogger.log("OFFLINE_CACHE", "GUIDE_DOWNLOAD_REQUIRED",
            "reason=$reason cachePresent=${cached != null} cachedRevisionPresent=${cached?.serverGuideLastUpdate?.isNotBlank() == true} " +
                "serverRevisionPresent=${serverRevision.isNotBlank()} " +
                "revisionMatches=${cached != null && serverRevision.isNotBlank() && cached.serverGuideLastUpdate == serverRevision}")
        onProgress?.invoke("Downloading the Guide…")
        val downloaded = refreshGuideOnWorker(serverRevision)
        return GuideSyncResult(downloaded, true,
            "Guide updated from Tablo and saved locally · ${downloaded.channels.size} channels · ${downloaded.airings.size} listings")
    }

    private fun enrichChannelLogosFromTabloMetadata(
        channels: List<OtaChannel>,
        backfillCloudIdentifiers: Boolean = true
    ): List<OtaChannel> {
        if (channels.isEmpty()) return channels
        var resolvedChannels = channels
        val missingCloudIdentifiers = channels.count { it.cloudIdentifier.isBlank() }

        // Older offline snapshots stored only the local /guide/channels object ID.
        // Fetch local channel metadata once to recover Tablo's stable cloud channel_identifier,
        // while preserving the local ID used by guide-airing channel_path values.
        if (backfillCloudIdentifiers && missingCloudIdentifiers > 0) {
            val freshLocalChannels = try {
                api.fetchOtaChannels()
            } catch (e: Exception) {
                DiagnosticLogger.warn(
                    "OFFLINE_CACHE",
                    "CLOUD_CHANNEL_IDENTIFIER_BACKFILL_FAILED",
                    "missing=$missingCloudIdentifiers",
                    e
                )
                emptyList()
            }
            if (freshLocalChannels.isNotEmpty()) {
                val freshByLocalIdentifier = freshLocalChannels.associateBy(OtaChannel::identifier)
                var localMatches = 0
                var identifiersAdded = 0
                resolvedChannels = channels.map { cached ->
                    val fresh = freshByLocalIdentifier[cached.identifier] ?: return@map cached
                    localMatches++
                    val cloudIdentifier = fresh.cloudIdentifier.trim()
                    if (cached.cloudIdentifier.isBlank() && cloudIdentifier.isNotBlank()) identifiersAdded++
                    cached.copy(
                        cloudIdentifier = cloudIdentifier.ifBlank { cached.cloudIdentifier },
                        logoUrl = cached.logoUrl.ifBlank { fresh.logoUrl }
                    )
                }
                DiagnosticLogger.log(
                    "OFFLINE_CACHE",
                    "CLOUD_CHANNEL_IDENTIFIER_BACKFILL",
                    "cachedChannels=${channels.size} localChannels=${freshLocalChannels.size} " +
                        "localMatches=$localMatches identifiersAdded=$identifiersAdded " +
                        "stillMissing=${resolvedChannels.count { it.cloudIdentifier.isBlank() }}"
                )
            }
        }

        val cloudIdentifiers = resolvedChannels.mapNotNull { channel ->
            channel.cloudIdentifier.trim().takeIf {
                it.isNotBlank() && !it.equals("null", ignoreCase = true)
            }
        }.toSet()
        val localUrls = resolvedChannels.count { it.logoUrl.isNotBlank() }
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = connectivity.activeNetwork
        val capabilities = active?.let(connectivity::getNetworkCapabilities)
        val internetAdvertised = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val validatedInternet = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        DiagnosticLogger.log(
            "OFFLINE_CACHE",
            "CHANNEL_LOGO_METADATA_AUDIT",
            "channels=${resolvedChannels.size} localUrls=$localUrls " +
                "localMissing=${resolvedChannels.size - localUrls} " +
                "cloudIdentifiers=${cloudIdentifiers.size} " +
                "cloudIdentifiersMissing=${resolvedChannels.size - cloudIdentifiers.size} " +
                "internetAdvertised=$internetAdvertised validatedInternet=$validatedInternet"
        )
        val cloudLogos = try {
            when {
                cloudIdentifiers.isEmpty() -> emptyMap()
                isValidatedInternetAvailable() -> {
                    DiagnosticLogger.log(
                        "OFFLINE_CACHE",
                        "CLOUD_CHANNEL_LOGO_LOOKUP_ATTEMPTED",
                        "channels=${resolvedChannels.size} cloudIdentifiers=${cloudIdentifiers.size} gate=validated_internet"
                    )
                    api.fetchCloudChannelLogos(cloudIdentifiers)
                }
                else -> {
                    DiagnosticLogger.log(
                        "OFFLINE_CACHE",
                        "CLOUD_CHANNEL_LOGO_LOOKUP_SKIPPED",
                        "channels=${resolvedChannels.size} cloudIdentifiers=${cloudIdentifiers.size} reason=no_validated_internet"
                    )
                    emptyMap()
                }
            }
        } catch (e: Exception) {
            DiagnosticLogger.warn("OFFLINE_CACHE", "CLOUD_CHANNEL_LOGOS_FALLBACK_FAILED", "", e)
            emptyMap()
        }
        val enriched = resolvedChannels.map { channel ->
            val cloudLogo = cloudLogos[channel.cloudIdentifier.trim()]
            if (!cloudLogo.isNullOrBlank()) channel.copy(logoUrl = cloudLogo) else channel
        }
        val added = enriched.count { it.logoUrl.isNotBlank() } - localUrls
        val replaced = resolvedChannels.count { original ->
            val cloudLogo = cloudLogos[original.cloudIdentifier.trim()]
            !cloudLogo.isNullOrBlank() && original.logoUrl.isNotBlank() && cloudLogo != original.logoUrl
        }
        val unresolved = enriched.count { it.logoUrl.isBlank() }
        DiagnosticLogger.log(
            "OFFLINE_CACHE",
            "CLOUD_CHANNEL_LOGOS_MERGED",
            "cloudResolved=${cloudLogos.size} added=$added replaced=$replaced " +
                "unresolved=$unresolved totalChannels=${resolvedChannels.size}"
        )
        return enriched
    }

    private fun refreshGuideOnWorker(serverGuideLastUpdate: String = ""): GuideSnapshot {
        val localChannels = api.fetchOtaChannels()
        if (localChannels.isEmpty()) throw ApiException(0, "Tablo returned an empty local channel list.")
        val loadedChannels = enrichChannelLogosFromTabloMetadata(
            localChannels,
            backfillCloudIdentifiers = false
        )
        val loadedAirings = api.fetchGuideAirings { completed, total ->
            if (completed % 20 == 0 || completed == total) {
                DiagnosticLogger.log("GUIDE", "AIRINGS_PROGRESS", "batches=$completed totalBatches=$total")
            }
        }
        if (loadedAirings.isEmpty()) throw ApiException(0, "Tablo returned no local program schedule.")
        val identity = currentGuideIdentity() ?: throw ApiException(401, "Tablo session expired.")
        val savedAt = System.currentTimeMillis()
        // Single atomic commit: the previous complete guide remains untouched on any failure.
        offlineGuideStore.write(identity, loadedChannels, loadedAirings, savedAt, serverGuideLastUpdate)
        return GuideSnapshot(loadedChannels, loadedAirings, savedAt, serverGuideLastUpdate)
    }

    private fun updateGuide(
        channels: List<OtaChannel>,
        airings: List<ProgramAiring>,
        statusMessage: String? = null,
        onApplied: (() -> Unit)? = null
    ) {
        if (isFinishing || isDestroyed) {
            onApplied?.invoke()
            return
        }
        val generation = guidePresentationGeneration.incrementAndGet()
        worker.execute {
            val prepared = EpgGuideView.prepare(channels, airings)
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != guidePresentationGeneration.get()) {
                    onApplied?.invoke()
                    return@runOnUiThread
                }
                guideChannels = channels
                guideAirings = airings
                preparedGuideData = prepared
                guideView?.submitPrepared(prepared)
                val defaultMessage = if (channels.isEmpty() || airings.isEmpty()) {
                    if (api.session == null) "Open the sidebar and sign in to load the Tablo guide."
                    else "No complete local program schedule is available."
                } else {
                    "Offline guide ready · ${channels.size} channels · ${airings.size} listings"
                }
                guideStatusText?.text = statusMessage ?: defaultMessage
                onApplied?.invoke()
            }
        }
    }

    private fun guideCacheSummary(): String {
        val savedAt = guideCacheSavedAtMs
        if (savedAt <= 0L) return "Complete offline guide: not cached"
        val ageMs = (System.currentTimeMillis() - savedAt).coerceAtLeast(0L)
        val last = java.text.DateFormat.getDateTimeInstance().format(Date(savedAt))
        val cacheLabel = if (legacyGuideCacheRestored)
            "Legacy offline guide (completeness not verified)"
        else "Complete offline guide"
        val detail = if (legacyGuideCacheRestored)
            "\nReconnect to your Tablo locally to replace this legacy copy with a verified full snapshot."
        else "\nTablo last-update checked when connected."
        return "$cacheLabel: ${guideChannels.size} channels, ${guideAirings.size} listings" +
            "\nLast saved: $last\nAge: ${ageMs / 60_000L} minutes$detail"
    }

    private fun refreshGuideInBackgroundIfNeeded() = refreshGuideInBackground("manual")

    private fun tuneChannel(channel: OtaChannel) {
        playerReturnScreen = Screen.GUIDE
        DiagnosticLogger.log("PLAYBACK", "CHANNEL_SELECTED", "channel=${channel.displayName} channelId=${channel.identifier}")
        worker.execute {
            try {
                val oldToken = activeWatchToken
                activeWatchToken = ""
                if (oldToken.isNotBlank()) api.endWatch(oldToken)

                val tunerMessage = try {
                    val snapshot = api.getTunerSnapshot()
                    if (snapshot.free <= 0) {
                        "Tuners busy — trying ${channel.displayName} anyway…"
                    } else {
                        "Tuner available — tuning ${channel.displayName}…"
                    }
                } catch (e: Exception) {
                    "Tuner status unavailable — trying ${channel.displayName} anyway…"
                }

                runOnUiThread { guideStatusText?.text = tunerMessage }
                DiagnosticLogger.log("WATCH", "SESSION_CREATE_REQUEST", "channel=${channel.displayName}")
                val stream = api.startWatch(channel)
                activeWatchToken = stream.token
                activeWatchStartedElapsedMs = SystemClock.elapsedRealtime()
                playingChannel = channel
                DiagnosticLogger.log(
                    "WATCH",
                    "SESSION_CREATED",
                    "channel=${channel.displayName} tokenPresent=${stream.token.isNotBlank()} " +
                        "playlistUrlPresent=${stream.playlistUrl.isNotBlank()}"
                )
                runOnUiThread {
                    DiagnosticLogger.log("PLAYBACK", "CHANNEL_STREAM_READY", "channel=${channel.displayName}")
                    showPlayer(channel, stream.playlistUrl)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    guideStatusText?.text = "Could not tune ${channel.displayName}: ${e.message ?: e.javaClass.simpleName}"
                    Toast.makeText(this, "Could not tune ${channel.displayName}: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                }
                DiagnosticLogger.error("PLAYBACK", "CHANNEL_START_FAILED channel=${channel.displayName}", e)
            }
        }
    }

    private fun channelRowBackground(): StateListDrawable {
        fun shape(fill: Int, stroke: Int): GradientDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 8f
                setColor(fill)
                setStroke(2, stroke)
            }

        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                shape(0x663A9DFF, 0xFF69B9FF.toInt())
            )
            addState(
                intArrayOf(android.R.attr.state_selected),
                shape(0x443A9DFF, 0xFF398DDF.toInt())
            )
            addState(
                intArrayOf(),
                shape(Color.TRANSPARENT, 0x00101820)
            )
        }
    }

    private fun showNativePlayer(channel: OtaChannel, playlistUrl: String) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        val video = SurfaceView(this)
        nativeSurfaceView = video
        root.addView(video, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        video.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                DiagnosticLogger.log("NATIVE_FFMPEG", "SURFACE_CREATED",
                    "channelId=${channel.identifier} width=${video.width} height=${video.height}")
                nativePlaybackThread = Thread {
                    try {
                        val result = NativeFfmpeg.play(playlistUrl, channel.displayName, holder.surface, playbackPrefs.getInt("deinterlace_mode_v2", 0), playbackPrefs.getInt("video_decoder_mode", 2))
                        DiagnosticLogger.log("NATIVE_FFMPEG", "PLAYBACK_RESULT",
                            "channelId=${channel.identifier} result=${result.take(300)}")
                    } catch (e: Throwable) {
                        DiagnosticLogger.error("NATIVE_FFMPEG",
                            "PLAYBACK_FAILED channelId=${channel.identifier}", e)
                        runOnUiThread {
                            Toast.makeText(this@MainActivity,
                                "Native playback failed: ${e.message ?: e.javaClass.simpleName}",
                                Toast.LENGTH_LONG).show()
                        }
                    }
                }.apply {
                    name = "NativeFFmpegPlayback"
                    start()
                }
            }

            override fun surfaceChanged(
                holder: SurfaceHolder, format: Int, width: Int, height: Int
            ) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                DiagnosticLogger.log("NATIVE_FFMPEG", "SURFACE_DESTROYED",
                    "channelId=${channel.identifier}")
                NativeFfmpeg.stopPlayback()
            }
        })
    }

    private fun stopNativePlayback(reloadGuide: Boolean) {
        stopLocalTabloProbeMonitor()
        activeWatchStartedElapsedMs = 0L
        NativeFfmpeg.stopPlayback()
        nativeSurfaceView = null
        nativePlaybackThread = null

        val token = activeWatchToken
        activeWatchToken = ""
        playingChannel = null

        if (token.isNotBlank()) {
            worker.execute { api.endWatch(token) }
        }

        if (reloadGuide && !isFinishing) {
            buildUi()
            loadGuide()
        }
    }

    private fun showPlayer(channel: OtaChannel, playlistUrl: String) {
        currentScreen = Screen.PLAYER
        val playbackSession = java.util.UUID.randomUUID().toString()
        activePlaybackSession = playbackSession
        startLocalTabloProbeMonitor(playbackSession)
        DiagnosticLogger.log("PLAYBACK", "PLAYBACK_SESSION_STARTED",
            "playbackSession=$playbackSession channelId=${channel.identifier} " +
                "watchSessionAgeMs=${watchSessionAgeMs()}")
        media3Monitor?.let(media3Handler::removeCallbacks)
        media3Monitor = null
        playerView?.player = null
        player?.release()
        player = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val view = PlayerView(this).apply {
            useController = true
            controllerAutoShow = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        }
        playerView = view
        val videoFrame = FrameLayout(this)
        videoFrame.addView(view, FrameLayout.LayoutParams(-1, -1))
        val clock = TextView(this).apply {
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setBackgroundColor(0xb9000000.toInt())
            visibility = View.GONE
        }
        playbackClock = clock
        videoFrame.addView(clock, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            setMargins(0, dp(22), dp(24), 0)
        })
        root.addView(videoFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            clock.visibility = visibility
            if (visibility == View.VISIBLE) startPlaybackClock(playbackSession) else stopPlaybackClock()
        })
        (view.videoSurfaceView as? SurfaceView)?.holder?.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                DiagnosticLogger.log("MEDIA3", "SURFACE_CREATED", "playbackSession=$playbackSession attached=${view.isAttachedToWindow}")
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                DiagnosticLogger.log("MEDIA3", "SURFACE_CHANGED", "playbackSession=$playbackSession width=$width height=$height format=$format")
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                DiagnosticLogger.log("MEDIA3", "SURFACE_DESTROYED", "playbackSession=$playbackSession")
            }
        })
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = DiagnosticLogger.log("MEDIA3", "PLAYER_VIEW_ATTACHED", "playbackSession=$playbackSession")
            override fun onViewDetachedFromWindow(v: View) = DiagnosticLogger.log("MEDIA3", "PLAYER_VIEW_DETACHED", "playbackSession=$playbackSession")
        })

        DiagnosticLogger.log(
            "MEDIA3",
            "PLAYER_INITIALIZE_REQUEST",
            "playbackSession=$playbackSession channel=${channel.displayName} channelId=${channel.identifier} " +
                "mime=${MimeTypes.APPLICATION_M3U8} playlistUrlPresent=${playlistUrl.isNotBlank()}"
        )
        val exo = ExoPlayer.Builder(this, Mpeg2FrameRateRenderersFactory(this)).build()
        player = exo
        view.player = exo
        val settingsButton = view.findViewById<View>(androidx.media3.ui.R.id.exo_settings)
        if (settingsButton != null) {
            // Keep ExoPlayer's existing settings button in the controller, but replace
            // Media3's small built-in popup with the app's combined live-recording panel.
            settingsButton.setOnClickListener {
                showPlayerOptionsPanel(exo, playbackSession, channel)
            }
        } else {
            DiagnosticLogger.warn("UI", "PLAYER_SETTINGS_BUTTON_NOT_FOUND",
                "customPlayerOptionsUnavailable=true")
        }
        DiagnosticLogger.log("MEDIA3", "PLAYER_INITIALIZED", "playbackSession=$playbackSession channel=${channel.displayName}")

        var firstFrameLogged = false
        var droppedVideoFrames = 0L
        val loadAttempts = mutableMapOf<Long, Int>()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val stateName = when (playbackState) {
                    Player.STATE_IDLE -> "IDLE"
                    Player.STATE_BUFFERING -> "BUFFERING"
                    Player.STATE_READY -> "READY"
                    Player.STATE_ENDED -> "ENDED"
                    else -> "UNKNOWN"
                }
                DiagnosticLogger.log("MEDIA3", "PLAYBACK_STATE",
                    "playbackSession=$playbackSession channelId=${channel.identifier} state=$stateName " +
                        "isPlaying=${exo.isPlaying} playWhenReady=${exo.playWhenReady} " +
                        "suppressionReason=${exo.playbackSuppressionReason} positionMs=${exo.currentPosition} " +
                        "bufferedPositionMs=${exo.bufferedPosition}")
            }

            override fun onIsLoadingChanged(isLoading: Boolean) {
                DiagnosticLogger.log("MEDIA3", "LOADING_STATE",
                    "playbackSession=$playbackSession channelId=${channel.identifier} isLoading=$isLoading " +
                        "positionMs=${exo.currentPosition} bufferedPositionMs=${exo.bufferedPosition}")
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                DiagnosticLogger.warn("MEDIA3", "PLAYBACK_SUPPRESSION_CHANGED",
                    "playbackSession=$playbackSession reason=$playbackSuppressionReason isPlaying=${exo.isPlaying}")
            }

            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                DiagnosticLogger.log("MEDIA3", "TIMELINE_CHANGED",
                    "playbackSession=$playbackSession reason=$reason windows=${timeline.windowCount} periods=${timeline.periodCount}")
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                DiagnosticLogger.log("MEDIA3", "MEDIA_ITEM_TRANSITION",
                    "playbackSession=$playbackSession reason=$reason itemPresent=${mediaItem != null}")
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                DiagnosticLogger.log("MEDIA3", "POSITION_DISCONTINUITY",
                    "playbackSession=$playbackSession reason=$reason oldPositionMs=${oldPosition.positionMs} " +
                        "newPositionMs=${newPosition.positionMs}")
            }

            override fun onEvents(player: Player, events: Player.Events) {
                DiagnosticLogger.log("MEDIA3", "PLAYER_EVENT_BATCH",
                    "playbackSession=$playbackSession eventCount=${events.size()} " +
                        "state=${player.playbackState} isPlaying=${player.isPlaying} positionMs=${player.currentPosition}")
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                DiagnosticLogger.log("MEDIA3", "IS_PLAYING_CHANGED", "playbackSession=$playbackSession channel=${channel.displayName} isPlaying=$isPlaying positionMs=${exo.currentPosition}")
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                DiagnosticLogger.log(
                    "MEDIA3",
                    if (playWhenReady) "PLAY_REQUESTED" else "PAUSE_REQUESTED",
                    "playbackSession=$playbackSession channel=${channel.displayName} reason=$reason state=${exo.playbackState} positionMs=${exo.currentPosition}"
                )
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                tracks.groups.forEach { group ->
                    for (index in 0 until group.length) {
                        val format = group.mediaTrackGroup.getFormat(index)
                        if (format.sampleMimeType?.startsWith("video/") == true) {
                            DiagnosticLogger.log(
                                "MEDIA3",
                                "VIDEO_FORMAT",
                                "playbackSession=$playbackSession mime=${format.sampleMimeType} " +
                                    "width=${format.width} height=${format.height} frameRate=${format.frameRate} " +
                                    "bitrate=${format.bitrate} codecs=${format.codecs.orEmpty()} " +
                                    "selected=${group.isSelected}"
                            )
                        } else if (format.sampleMimeType?.startsWith("audio/") == true) {
                            DiagnosticLogger.log(
                                "MEDIA3",
                                "AUDIO_FORMAT",
                                "playbackSession=$playbackSession mime=${format.sampleMimeType} " +
                                    "sampleRate=${format.sampleRate} channelCount=${format.channelCount} " +
                                    "bitrate=${format.bitrate} codecs=${format.codecs.orEmpty()} selected=${group.isSelected}"
                            )
                        }
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                DiagnosticLogger.log(
                    "MEDIA3",
                    "VIDEO_SIZE",
                    "playbackSession=$playbackSession channel=${channel.displayName} width=${videoSize.width} height=${videoSize.height} " +
                        "pixelAspectRatio=${videoSize.pixelWidthHeightRatio} " +
                        "unappliedRotationDegrees=${videoSize.unappliedRotationDegrees}"
                )
            }

            override fun onPlayerError(error: PlaybackException) {
                DiagnosticLogger.log(
                    "MEDIA3",
                    "PLAYBACK_RECOVERY_REQUIRED",
                    "playbackSession=$playbackSession channel=${channel.displayName} state=${exo.playbackState} isPlaying=${exo.isPlaying} positionMs=${exo.currentPosition}"
                )
                DiagnosticLogger.error(
                    "MEDIA3",
                    "PLAYBACK_ERROR playbackSession=$playbackSession channel=${channel.displayName} code=${error.errorCode} name=${error.errorCodeName}",
                    error
                )
                Toast.makeText(
                    this@MainActivity,
                    "Stream playback failed: ${error.errorCodeName}",
                    Toast.LENGTH_LONG
                ).show()
            }
        })

        var audioUnderrunCount = 0L
        var videoFrameOffsetTotalUs = 0L
        var videoFrameOffsetSamples = 0L
        var videoDecoderCounters: androidx.media3.exoplayer.DecoderCounters? = null
        var audioDecoderCounters: androidx.media3.exoplayer.DecoderCounters? = null
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioEnabled(
                eventTime: AnalyticsListener.EventTime,
                decoderCounters: androidx.media3.exoplayer.DecoderCounters
            ) {
                audioDecoderCounters = decoderCounters
                DiagnosticLogger.log("MEDIA3_AUDIO", "AUDIO_RENDERER_ENABLED",
                    "playbackSession=$playbackSession rendered=${decoderCounters.renderedOutputBufferCount}")
            }

            override fun onAudioDisabled(
                eventTime: AnalyticsListener.EventTime,
                decoderCounters: androidx.media3.exoplayer.DecoderCounters
            ) {
                audioDecoderCounters = null
                DiagnosticLogger.log("MEDIA3_AUDIO", "AUDIO_RENDERER_DISABLED",
                    "playbackSession=$playbackSession rendered=${decoderCounters.renderedOutputBufferCount} " +
                        "skipped=${decoderCounters.skippedOutputBufferCount}")
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                DiagnosticLogger.log("MEDIA3_AUDIO", "AUDIO_DECODER_INITIALIZED",
                    "playbackSession=$playbackSession decoder=$decoderName initializedElapsedMs=$initializedTimestampMs " +
                        "initializationDurationMs=$initializationDurationMs")
            }

            override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                DiagnosticLogger.log("MEDIA3_AUDIO", "AUDIO_DECODER_RELEASED",
                    "playbackSession=$playbackSession decoder=$decoderName")
            }

            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long
            ) {
                audioUnderrunCount++
                DiagnosticLogger.warn("MEDIA3_AUDIO", "AUDIO_UNDERRUN",
                    "playbackSession=$playbackSession count=$audioUnderrunCount bufferBytes=$bufferSize " +
                        "bufferMs=$bufferSizeMs elapsedSinceLastFeedMs=$elapsedSinceLastFeedMs " +
                        "positionMs=${exo.currentPosition}")
            }

            override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
                DiagnosticLogger.error("MEDIA3_AUDIO", "AUDIO_CODEC_ERROR playbackSession=$playbackSession", audioCodecError)
            }

            override fun onVideoEnabled(
                eventTime: AnalyticsListener.EventTime,
                decoderCounters: androidx.media3.exoplayer.DecoderCounters
            ) {
                videoDecoderCounters = decoderCounters
                DiagnosticLogger.log("MEDIA3", "VIDEO_RENDERER_ENABLED",
                    "playbackSession=$playbackSession rendered=${decoderCounters.renderedOutputBufferCount}")
            }

            override fun onVideoDisabled(
                eventTime: AnalyticsListener.EventTime,
                decoderCounters: androidx.media3.exoplayer.DecoderCounters
            ) {
                videoDecoderCounters = null
                DiagnosticLogger.log("MEDIA3", "VIDEO_RENDERER_DISABLED",
                    "playbackSession=$playbackSession rendered=${decoderCounters.renderedOutputBufferCount} " +
                        "dropped=${decoderCounters.droppedBufferCount} skipped=${decoderCounters.skippedOutputBufferCount}")
            }

            override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
                DiagnosticLogger.error("MEDIA3", "VIDEO_CODEC_ERROR playbackSession=$playbackSession", videoCodecError)
            }

            override fun onVideoFrameProcessingOffset(
                eventTime: AnalyticsListener.EventTime,
                totalProcessingOffsetUs: Long,
                frameCount: Int
            ) {
                videoFrameOffsetTotalUs += totalProcessingOffsetUs
                videoFrameOffsetSamples += frameCount.toLong()
                if (frameCount > 0) {
                    DiagnosticLogger.log("MEDIA3", "VIDEO_FRAME_PROCESSING",
                        "playbackSession=$playbackSession frameCount=$frameCount " +
                            "averageOffsetUs=${totalProcessingOffsetUs / frameCount} " +
                            "cumulativeAverageOffsetUs=${videoFrameOffsetTotalUs / videoFrameOffsetSamples.coerceAtLeast(1L)}")
                }
            }

            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
            ) {
                val reuse = decoderReuseEvaluation
                DiagnosticLogger.log(
                    "MEDIA3",
                    "VIDEO_INPUT_FORMAT_CHANGED",
                    "playbackSession=$playbackSession decoder=${reuse?.decoderName ?: "unknown"} " +
                        "width=${format.width} height=${format.height} frameRate=${format.frameRate} " +
                        "reuseResult=${reuse?.result ?: "unknown"} discardReasons=${reuse?.discardReasons ?: "unknown"}"
                )
            }

            override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                DiagnosticLogger.log("MEDIA3", "VIDEO_DECODER_RELEASED", "playbackSession=$playbackSession decoder=$decoderName")
            }

            override fun onLoadStarted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData
            ) {
                DiagnosticLogger.log(
                    "MEDIA3_IO",
                    "LOAD_STARTED",
                    "playbackSession=$playbackSession task=${loadEventInfo.loadTaskId} " +
                        "attempt=${loadAttempts[loadEventInfo.loadTaskId] ?: 0} type=${mediaLoadData.dataType} " +
                        "trackType=${mediaLoadData.trackType} mediaStartMs=${mediaLoadData.mediaStartTimeMs} mediaEndMs=${mediaLoadData.mediaEndTimeMs}"
                )
            }

            override fun onLoadCompleted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData
            ) {
                DiagnosticLogger.log("MEDIA3_IO", "LOAD_COMPLETED",
                    "playbackSession=$playbackSession task=${loadEventInfo.loadTaskId} type=${mediaLoadData.dataType} " +
                        "bytesLoaded=${loadEventInfo.bytesLoaded} durationMs=${loadEventInfo.loadDurationMs} " +
                        "mediaStartMs=${mediaLoadData.mediaStartTimeMs} mediaEndMs=${mediaLoadData.mediaEndTimeMs}")
            }

            override fun onLoadCanceled(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData
            ) {
                DiagnosticLogger.warn("MEDIA3_IO", "LOAD_CANCELED",
                    "playbackSession=$playbackSession task=${loadEventInfo.loadTaskId} " +
                        "type=${mediaLoadData.dataType} bytesLoaded=${loadEventInfo.bytesLoaded} " +
                        "durationMs=${loadEventInfo.loadDurationMs}")
            }

            override fun onLoadError(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
                error: java.io.IOException,
                wasCanceled: Boolean
            ) {
                val attempts = (loadAttempts[loadEventInfo.loadTaskId] ?: 0) + 1
                loadAttempts[loadEventInfo.loadTaskId] = attempts
                DiagnosticLogger.error(
                    "MEDIA3_IO",
                    "LOAD_FAILED playbackSession=$playbackSession task=${loadEventInfo.loadTaskId} attempt=$attempts " +
                        "type=${mediaLoadData.dataType} trackType=${mediaLoadData.trackType} bytesLoaded=${loadEventInfo.bytesLoaded} canceled=$wasCanceled",
                    error
                )
                DiagnosticLogger.log("MEDIA3_IO", "LOAD_RETRY_OBSERVED", "playbackSession=$playbackSession task=${loadEventInfo.loadTaskId} attempt=$attempts")
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                DiagnosticLogger.log(
                    "MEDIA3",
                    "VIDEO_DECODER_INITIALIZED",
                    "playbackSession=$playbackSession channel=${channel.displayName} decoder=${decoderName} " +
                        "initializationDurationMs=${initializationDurationMs}"
                )
            }

            override fun onRenderedFirstFrame(
                eventTime: AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long
            ) {
                if (firstFrameLogged) return
                firstFrameLogged = true
                DiagnosticLogger.log(
                    "MEDIA3",
                    "FIRST_VIDEO_FRAME_RENDERED",
                    "playbackSession=$playbackSession channel=${channel.displayName} renderTimeMs=${renderTimeMs}"
                )
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                droppedVideoFrames += droppedFrames.toLong()
                DiagnosticLogger.warn(
                    "MEDIA3",
                    "VIDEO_FRAMES_DROPPED",
                    "playbackSession=$playbackSession channel=${channel.displayName} droppedFrames=${droppedFrames} elapsedMs=${elapsedMs} " +
                        "totalDroppedFrames=${droppedVideoFrames}"
                )
            }
        })

        val monitor = object : Runnable {
            private var lastPositionMs = -1L
            private var lastPositionProgressElapsed = SystemClock.elapsedRealtime()
            private var lastRenderedFrames = -1
            private var lastFrameProgressElapsed = SystemClock.elapsedRealtime()
            private var lastState = exo.playbackState
            private var stateSinceElapsed = SystemClock.elapsedRealtime()
            private var lastStallLogElapsed = 0L
            private var activeIncidentKind: String? = null
            private var incidentStartedElapsed = 0L
            private var lastSnapshotElapsed = 0L
            private var lastDroppedFrames = 0L

            override fun run() {
                if (player !== exo || activePlaybackSession != playbackSession) return
                val nowElapsed = SystemClock.elapsedRealtime()
                val position = exo.currentPosition
                val state = exo.playbackState
                val stateName = when (state) {
                    Player.STATE_IDLE -> "IDLE"
                    Player.STATE_BUFFERING -> "BUFFERING"
                    Player.STATE_READY -> "READY"
                    Player.STATE_ENDED -> "ENDED"
                    else -> "UNKNOWN"
                }
                if (state != lastState) {
                    DiagnosticLogger.log("MEDIA3", "MONITOR_STATE_TRANSITION",
                        "playbackSession=$playbackSession from=$lastState to=$state stateName=$stateName " +
                            "stateDurationMs=${nowElapsed - stateSinceElapsed}")
                    lastState = state
                    stateSinceElapsed = nowElapsed
                    if (state == Player.STATE_READY) {
                        lastPositionMs = position
                        lastPositionProgressElapsed = nowElapsed
                    }
                }
                if (lastPositionMs < 0L || position > lastPositionMs + 80L) {
                    lastPositionMs = position
                    lastPositionProgressElapsed = nowElapsed
                }

                val videoCounters = videoDecoderCounters
                val renderedFrames = if (videoCounters != null) {
                    videoCounters.ensureUpdated()
                    videoCounters.renderedOutputBufferCount
                } else -1
                if (renderedFrames >= 0 &&
                    (lastRenderedFrames < 0 || renderedFrames > lastRenderedFrames)) {
                    lastRenderedFrames = renderedFrames
                    lastFrameProgressElapsed = nowElapsed
                } else if (renderedFrames >= 0 && renderedFrames < lastRenderedFrames) {
                    // Renderer/decoder was re-created; start a fresh frame-progress baseline.
                    lastRenderedFrames = renderedFrames
                    lastFrameProgressElapsed = nowElapsed
                }
                val droppedDelta = (droppedVideoFrames - lastDroppedFrames).coerceAtLeast(0L)
                lastDroppedFrames = droppedVideoFrames

                val readyWithoutPosition = state == Player.STATE_READY && exo.playWhenReady &&
                    nowElapsed - lastPositionProgressElapsed >= READY_STALL_THRESHOLD_MS
                val bufferingTooLong = state == Player.STATE_BUFFERING && exo.playWhenReady &&
                    nowElapsed - stateSinceElapsed >= BUFFERING_STALL_THRESHOLD_MS
                val framesStopped = state == Player.STATE_READY && exo.playWhenReady &&
                    renderedFrames >= 0 && nowElapsed - lastFrameProgressElapsed >= FRAME_STALL_THRESHOLD_MS
                val incidentKind = when {
                    bufferingTooLong -> "BUFFERING_STALL"
                    readyWithoutPosition -> "PLAYBACK_POSITION_STALL"
                    framesStopped -> "VIDEO_RENDER_STALL"
                    else -> null
                }
                if (incidentKind != activeIncidentKind) {
                    val previous = activeIncidentKind
                    if (previous != null) {
                        DiagnosticLogger.log("INCIDENT", "INCIDENT_RECOVERED",
                            "incidentId=$playbackSession:$incidentStartedElapsed kind=$previous " +
                                "durationMs=${nowElapsed - incidentStartedElapsed} " +
                                "positionMs=$position state=$stateName isPlaying=${exo.isPlaying} " +
                                "watchSessionAgeMs=${watchSessionAgeMs()}")
                    }
                    activeIncidentKind = incidentKind
                    if (incidentKind != null) {
                        incidentStartedElapsed = nowElapsed
                        DiagnosticLogger.warn("INCIDENT", "INCIDENT_OPENED",
                            "incidentId=$playbackSession:$incidentStartedElapsed kind=$incidentKind " +
                                "channelId=${channel.identifier} state=$stateName positionMs=$position " +
                                "bufferedPositionMs=${exo.bufferedPosition} " +
                                "positionNoProgressMs=${nowElapsed - lastPositionProgressElapsed} " +
                                "videoNoRenderMs=${if (renderedFrames >= 0) nowElapsed - lastFrameProgressElapsed else -1} " +
                                "audioUnderruns=$audioUnderrunCount watchSessionAgeMs=${watchSessionAgeMs()}")
                    }
                }
                if (incidentKind != null && nowElapsed - lastStallLogElapsed >= STALL_LOG_COOLDOWN_MS) {
                    lastStallLogElapsed = nowElapsed
                    DiagnosticLogger.warn("MEDIA3_STALL", "${incidentKind}_PERSISTING",
                        "playbackSession=$playbackSession channelId=${channel.identifier} state=$stateName " +
                            "isPlaying=${exo.isPlaying} playWhenReady=${exo.playWhenReady} " +
                            "suppressionReason=${exo.playbackSuppressionReason} positionMs=$position " +
                            "bufferedPositionMs=${exo.bufferedPosition} isLoading=${exo.isLoading} " +
                            "positionNoProgressMs=${nowElapsed - lastPositionProgressElapsed} " +
                            "videoNoRenderMs=${if (renderedFrames >= 0) nowElapsed - lastFrameProgressElapsed else -1} " +
                            "renderedFrames=$renderedFrames droppedFramesDelta=$droppedDelta " +
                            "totalDroppedFrames=$droppedVideoFrames audioUnderruns=$audioUnderrunCount " +
                            "watchSessionAgeMs=${watchSessionAgeMs()}")
                }

                if (nowElapsed - lastSnapshotElapsed >= SNAPSHOT_INTERVAL_MS) {
                    lastSnapshotElapsed = nowElapsed
                    val audioCounters = audioDecoderCounters
                    if (audioCounters != null) audioCounters.ensureUpdated()
                    DiagnosticLogger.log("MEDIA3", "SUSTAINED_PLAYBACK_SNAPSHOT",
                        "playbackSession=$playbackSession channelId=${channel.identifier} state=$stateName " +
                            "isPlaying=${exo.isPlaying} playWhenReady=${exo.playWhenReady} " +
                            "suppressionReason=${exo.playbackSuppressionReason} isLoading=${exo.isLoading} " +
                            "positionMs=$position bufferedPositionMs=${exo.bufferedPosition} " +
                            "positionNoProgressMs=${nowElapsed - lastPositionProgressElapsed} " +
                            "videoRenderedFrames=$renderedFrames videoNoRenderMs=${if (renderedFrames >= 0) nowElapsed - lastFrameProgressElapsed else -1} " +
                            "droppedFramesTotal=$droppedVideoFrames droppedFramesDelta=$droppedDelta " +
                            "audioUnderruns=$audioUnderrunCount audioRenderedBuffers=${audioCounters?.renderedOutputBufferCount ?: -1} " +
                            "watchSessionAgeMs=${watchSessionAgeMs()}")
                }
                media3Handler.postDelayed(this, MONITOR_INTERVAL_MS)
            }
        }
        media3Monitor = monitor
        media3Handler.postDelayed(monitor, MONITOR_INTERVAL_MS)

        val item = MediaItem.Builder()
            .setUri(playlistUrl)
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .build()
        exo.setMediaItem(item)
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun watchSessionAgeMs(): Long =
        if (activeWatchStartedElapsedMs > 0L)
            (SystemClock.elapsedRealtime() - activeWatchStartedElapsedMs).coerceAtLeast(0L)
        else -1L

    private fun startLocalTabloProbeMonitor(playbackSession: String) {
        stopLocalTabloProbeMonitor()
        val probe = object : Runnable {
            override fun run() {
                if (activePlaybackSession != playbackSession || player == null) return
                diagnosticsExecutor.execute {
                    try {
                        api.probeLocalTablo()
                    } catch (_: Exception) {
                        // probeLocalTablo records the failure; never disturb the playback thread.
                    } finally {
                        media3Handler.post {
                            if (activePlaybackSession == playbackSession && player != null) {
                                media3Handler.postDelayed(this, LOCAL_TABLO_PROBE_INTERVAL_MS)
                            }
                        }
                    }
                }
            }
        }
        localProbe = probe
        media3Handler.postDelayed(probe, LOCAL_TABLO_PROBE_INTERVAL_MS)
        DiagnosticLogger.log("NETWORK", "LOCAL_TABLO_PROBE_MONITOR_STARTED",
            "playbackSession=$playbackSession intervalMs=$LOCAL_TABLO_PROBE_INTERVAL_MS")
    }

    private fun stopLocalTabloProbeMonitor() {
        localProbe?.let(media3Handler::removeCallbacks)
        localProbe = null
    }

    private fun startPlaybackClock(playbackSession: String) {
        playbackClockTicker?.let(media3Handler::removeCallbacks)
        val ticker = object : Runnable {
            override fun run() {
                if (activePlaybackSession != playbackSession || playbackClock?.visibility != View.VISIBLE) return
                playbackClock?.text = java.text.SimpleDateFormat("h:mm:ss a", Locale.getDefault()).format(Date())
                media3Handler.postDelayed(this, 1000L)
            }
        }
        playbackClockTicker = ticker
        ticker.run()
    }

    private fun stopPlaybackClock() {
        playbackClockTicker?.let(media3Handler::removeCallbacks)
        playbackClockTicker = null
    }

    private fun stopPlayback(reloadGuide: Boolean) {
        media3Monitor?.let(media3Handler::removeCallbacks)
        media3Monitor = null
        stopLocalTabloProbeMonitor()
        stopPlaybackClock()
        val oldPlayer = player
        player = null
        playerView?.player = null
        playerView = null
        if (oldPlayer != null) {
            DiagnosticLogger.log("MEDIA3", "PLAYER_RELEASE_REQUESTED", "reason=stop_or_back playbackSession=$activePlaybackSession")
            oldPlayer.release()
            DiagnosticLogger.log("MEDIA3", "PLAYER_RELEASED", "reason=stop_or_back playbackSession=$activePlaybackSession")
        }
        DiagnosticLogger.log("PLAYBACK", "STREAM_SESSION_TERMINATED", "playbackSession=$activePlaybackSession tokenPresent=${activeWatchToken.isNotBlank()}")
        activePlaybackSession = ""
        activeWatchStartedElapsedMs = 0L
        playbackClock = null
        val token = activeWatchToken
        activeWatchToken = ""
        playingChannel = null

        if (token.isNotBlank()) {
            DiagnosticLogger.log("WATCH", "SESSION_RELEASE_QUEUED", "tokenPresent=true")
            worker.execute { api.endWatch(token) }
        }
        if (reloadGuide && !isFinishing) {
            if (playerReturnScreen == Screen.RECORDINGS) showRecordingsScreen() else buildUi()
        }
    }

    private fun busy(value: Boolean, message: String) {
        if (::status.isInitialized) status.text = message
        if (::login.isInitialized) login.isEnabled = !value
        if (::guide.isInitialized) guide.isEnabled = !value
    }

    @Deprecated("Use system back navigation")
    override fun onBackPressed() {
        when {
            currentScreen == Screen.SIDEBAR -> closeSidebar()
            currentScreen == Screen.SETTINGS || currentScreen == Screen.RECORDINGS ||
                currentScreen == Screen.SCHEDULED -> returnToGuide()
            nativeSurfaceView != null -> stopNativePlayback(true)
            player != null -> stopPlayback(true)
            currentScreen == Screen.GUIDE -> {
                DiagnosticLogger.log("APP", "BACK_FROM_GUIDE")
                super.onBackPressed()
            }
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        guideUpdateIndicatorShowRunnable?.let(media3Handler::removeCallbacks)
        guideUpdateIndicatorHideRunnable?.let(media3Handler::removeCallbacks)
        guideUpdateIndicatorShowRunnable = null
        guideUpdateIndicatorHideRunnable = null
        NativeFfmpeg.stopPlayback()
        media3Monitor?.let(media3Handler::removeCallbacks)
        media3Monitor = null
        stopLocalTabloProbeMonitor()
        val oldPlayer = player
        player = null
        stopPlaybackClock()
        oldPlayer?.release()
        val token = activeWatchToken
        activeWatchToken = ""
        if (token.isNotBlank()) {
            try {
                api.endWatch(token)
            } catch (_: Exception) {
            }
        }
        try {
            networkCallback?.let { callback ->
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(callback)
            }
        } catch (e: Exception) {
            DiagnosticLogger.warn("NETWORK", "NETWORK_MONITOR_UNREGISTER_FAILED", "", e)
        }
        networkCallback = null
        try {
            wifiNetworkCallback?.let { callback ->
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(callback)
            }
        } catch (e: Exception) {
            DiagnosticLogger.warn("NETWORK", "WIFI_LINK_MONITOR_UNREGISTER_FAILED", "", e)
        }
        wifiNetworkCallback = null
        diagnosticsExecutor.shutdownNow()
        activeWatchStartedElapsedMs = 0L
        DiagnosticLogger.log("APP", "ACTIVITY_DESTROYED", "screen=$currentScreen")
        DiagnosticLogger.flush(1500L)
        worker.shutdown()
        super.onDestroy()
    }

    private fun currentGuideIdentity(): GuideCacheIdentity? {
        val session = api.session ?: return null
        return GuideCacheIdentity(session.email, session.profileId, session.serverId)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val LEGACY_GUIDE_PREFS = "tablostream_player_guide_prefs"
        private const val LEGACY_GUIDE_ENVELOPE = "ota_guide_envelope"
        private const val REQUEST_EXPORT_DIAGNOSTICS = 7001
        private const val GUIDE_REFRESH_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val MONITOR_INTERVAL_MS = 5_000L
        private const val SNAPSHOT_INTERVAL_MS = 15_000L
        private const val READY_STALL_THRESHOLD_MS = 10_000L
        private const val FRAME_STALL_THRESHOLD_MS = 10_000L
        private const val BUFFERING_STALL_THRESHOLD_MS = 20_000L
        private const val STALL_LOG_COOLDOWN_MS = 15_000L
        private const val LOCAL_TABLO_PROBE_INTERVAL_MS = 60_000L
        private const val WIFI_GUIDE_REFRESH_DEBOUNCE_MS = 2_500L
        private const val UPDATE_INDICATOR_DELAY_MS = 1_200L
        private const val UPDATE_INDICATOR_COMPLETE_MS = 1_500L
        private const val INTERNET_STATE_RECHECK_DELAY_MS = 500L
    }
}
