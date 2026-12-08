package com.stremflix.firestick

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object {
        /** Watch position on disk: Fire OS may kill the WebView, or the whole app, while a video plays. */
        fun progressPrefs(context: Context): SharedPreferences = context.getSharedPreferences("playback", Context.MODE_PRIVATE)

        /** Debrid "being downloaded" clips run well under this; real movies and episodes do not. */
        private const val PLACEHOLDER_MAX_MS = 120_000L
        private const val SKIP_STEP_MS = 10_000L

        fun isPlaceholderClip(durationMs: Long) = durationMs in 1..PLACEHOLDER_MAX_MS

        /** e.g. "Japanese · 5.1 · Dolby Digital+" */
        fun audioLabel(f: Format, number: Int): String {
            val lang = f.language?.takeIf { it != "und" }?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH) }?.takeIf { it.isNotBlank() }
            val channels = when (f.channelCount) { 1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> null }
            val codec = when (f.sampleMimeType) {
                MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Atmos"
                MimeTypes.AUDIO_E_AC3 -> "Dolby Digital+"
                MimeTypes.AUDIO_AC3 -> "Dolby Digital"
                MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
                MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS"
                MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
                MimeTypes.AUDIO_AAC -> "AAC"
                MimeTypes.AUDIO_FLAC -> "FLAC"
                MimeTypes.AUDIO_OPUS -> "Opus"
                else -> null
            }
            // The file's own name tells apart tracks in the same language ("Commentary")
            val name = f.label?.trim()?.takeIf { it.isNotEmpty() && !it.equals(lang, ignoreCase = true) }
            return listOfNotNull(lang ?: "Track $number", channels, codec, name).joinToString(" · ")
        }

        @Volatile
        var prefetchedNextPayload: String? = null

        /** The page's loading screen, shown until the video is ready. Taken once by the player that opens. */
        var launchPicture: Bitmap? = null

        @Volatile
        var activeInstance: WeakReference<PlayerActivity>? = null

        fun deliverAsyncSkipSegments(targetItemId: String, segmentsJson: String) {
            activeInstance?.get()?.onAsyncSkipSegments(targetItemId, segmentsJson)
        }

        fun deliverAsyncSubtitles(targetItemId: String, subtitlesJson: String) {
            activeInstance?.get()?.onAsyncSubtitles(targetItemId, subtitlesJson)
        }

        fun deliverSwitchedEpisode(payloadJson: String) {
            activeInstance?.get()?.onSwitchedEpisodeDelivered(payloadJson)
        }
    }

    private var player: ExoPlayer? = null
    private lateinit var trackSelector: DefaultTrackSelector
    private lateinit var playerView: PlayerView
    private lateinit var hudOverlay: View
    private lateinit var spinner: ProgressBar
    private lateinit var launchArt: ImageView
    private lateinit var hudControls: View
    private lateinit var timeline: ProgressBar
    private lateinit var txtPosition: TextView
    private lateinit var txtRemaining: TextView
    private lateinit var txtError: TextView
    private lateinit var txtTitle: TextView
    private lateinit var txtEpisode: TextView
    private lateinit var txtLogo: TextView
    private lateinit var imgLogo: ImageView
    private lateinit var txtSkipToast: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnEpisodes: ImageButton
    private lateinit var btnNextEp: ImageButton
    private lateinit var btnTracks: Button
    private lateinit var btnOtherTracks: Button
    private lateinit var btnSettings: ImageButton
    private lateinit var rateButtons: Map<String, Button>
    private lateinit var btnSkipSegment: Button
    private lateinit var sideDrawer: LinearLayout
    private lateinit var sideDrawerList: LinearLayout
    private lateinit var txtDrawerTitle: TextView

    data class SkipSegment(val type: String, val label: String, val startSec: Double, val endSec: Double, val source: String)
    data class StreamCandidate(val url: String, val label: String, val preferAudioLang: String, val forceSubs: Boolean)
    data class SubTrackInfo(val url: String, val lang: String)
    data class SeasonEpInfo(val s: Int, val ep: Int, val name: String)
    data class Quad(val fg: Int, val bg: Int, val sp: Float, val label: String)

    private val skipSegments = mutableListOf<SkipSegment>()
    private val autoSkippedTypes = mutableSetOf<String>()
    private val backupStreams = mutableListOf<StreamCandidate>()
    private val rawSubTracks = mutableListOf<SubTrackInfo>()
    private val seasonEpisodes = mutableListOf<SeasonEpInfo>()
    private val subtitleConfigs = mutableListOf<MediaItem.SubtitleConfiguration>()

    private var currentStreamIdx = 0
    private var activeSkipSegment: SkipSegment? = null
    private var autoSkipEnabled = false
    private var autoNextEnabled = true
    private var matchFrameRateEnabled = true
    private var nightModeEnabled = false
    private var subStyleIdx = 0
    private var zoomModeIdx = 0 // 0=Fit, 1=Zoom (No Black Bars), 2=Stretch Fill
    private val speedOptions = floatArrayOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 0.75f)
    private var speedIdx = 0
    private var subDelayMs = 0L
    private var cachedSubRawText: String? = null
    private var cachedSubIsVtt = false
    private var bufferingStartedAt = 0L
    private var drawerOpener: View? = null // gets the focus back when the drawer closes
    private val deadStreams = mutableSetOf<Int>() // indices that failed or only had a placeholder clip
    private var streamStartMs = 0L
    private var onPlaceholder = false
    private var logoUrl = ""
    private var rating = "" // "", "no", "like", "love"

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val okClient: OkHttpClient by lazy { AppHttp.media() }

    private val handler = Handler(Looper.getMainLooper())
    private var hudVisible = true
    private var subsEnabled = false
    @Volatile // also read while loading, on another thread
    private var streamUrl = ""
    private var itemId = ""
    private var itemType = "movie"
    private var season = 0
    private var episode = 0
    private var hasNextEpisode = false
    private var requestNextOnFinish = false
    private var resumeInfo: JSONObject? = null // { profileId, item } from the page, saved with the position
    private var progressSavedAt = 0L
    private var progressHandedOver = false
    private var isScrubbing = false
    private var scrubTargetMs = -1L
    private var resumeAfterScrub = false

    private val commitScrubRunnable = Runnable { commitScrub() }

    private val hideHudRunnable = Runnable {
        if (player?.isPlaying == true && sideDrawer.visibility != View.VISIBLE && !isScrubbing) hideHud()
    }


    private val hideSkipToastRunnable = Runnable {
        txtSkipToast.visibility = View.GONE
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val p = player ?: return
            val dur = p.duration.coerceAtLeast(0L)
            val pos = p.currentPosition.coerceAtLeast(0L)
            if (dur > 0) {
                if (!isScrubbing) showPosition(pos, dur)
            }

            // 12-second Buffering Stall Auto-Failover Watchdog
            if (p.playbackState == Player.STATE_BUFFERING) {
                if (bufferingStartedAt == 0L) bufferingStartedAt = System.currentTimeMillis()
                else if (System.currentTimeMillis() - bufferingStartedAt > 12_000L) {
                    bufferingStartedAt = 0L
                    tryNextStream(pos, "Stream stalled.")
                }
            } else {
                bufferingStartedAt = 0L
            }

            // IntroDB / AniSkip skip segment evaluation (validated against real loaded video duration!)
            val posSec = pos / 1000.0
            val durSec = dur / 1000.0
            val match = skipSegments.firstOrNull { seg ->
                val boundsOk = durSec <= 60.0 || (
                    seg.endSec <= durSec + 2.0 &&
                    (seg.type != "intro" || seg.endSec <= durSec * 0.65) &&
                    (seg.type != "outro" || seg.startSec >= durSec * 0.55)
                )
                boundsOk && posSec >= seg.startSec && posSec < (seg.endSec - 1.0)
            }
            if (match != null) {
                if (autoSkipEnabled && (match.type == "intro" || match.type == "recap") && !autoSkippedTypes.contains(match.type)) {
                    autoSkippedTypes.add(match.type)
                    p.seekTo((match.endSec * 1000.0).toLong())
                    btnSkipSegment.visibility = View.GONE
                    activeSkipSegment = null
                    showToast("Auto-skipped ${match.type} • ${match.source}")
                } else {
                    val becameVisible = btnSkipSegment.visibility != View.VISIBLE || activeSkipSegment?.type != match.type
                    activeSkipSegment = match
                    btnSkipSegment.text = "${match.label} ⏭"
                    btnSkipSegment.visibility = View.VISIBLE
                    if (becameVisible && !hudVisible) btnSkipSegment.requestFocus()
                }
            } else if (activeSkipSegment != null) {
                activeSkipSegment = null
                btnSkipSegment.visibility = View.GONE
            }

            if (System.currentTimeMillis() - progressSavedAt > 15_000L) saveProgress()

            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeInstance = WeakReference(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(R.layout.activity_player)

        playerView = findViewById(R.id.player_view)
        hudOverlay = findViewById(R.id.hud_overlay)
        spinner = findViewById(R.id.buffering_spinner)
        launchArt = findViewById(R.id.launch_art)
        hudControls = findViewById(R.id.hud_controls)
        timeline = findViewById(R.id.timeline)
        txtPosition = findViewById(R.id.txt_position)
        txtRemaining = findViewById(R.id.txt_remaining)
        txtError = findViewById(R.id.txt_error)
        txtTitle = findViewById(R.id.txt_title)
        txtEpisode = findViewById(R.id.txt_episode)
        txtLogo = findViewById(R.id.txt_logo)
        imgLogo = findViewById(R.id.img_logo)
        txtSkipToast = findViewById(R.id.txt_skip_toast)
        btnPlayPause = findViewById(R.id.btn_play_pause)
        btnEpisodes = findViewById(R.id.btn_episodes)
        btnNextEp = findViewById(R.id.btn_next_ep)
        btnTracks = findViewById(R.id.btn_tracks)
        btnOtherTracks = findViewById(R.id.btn_other_tracks)
        btnSettings = findViewById(R.id.btn_settings)
        rateButtons = mapOf("no" to findViewById(R.id.btn_rate_no), "like" to findViewById(R.id.btn_rate_like), "love" to findViewById(R.id.btn_rate_love))
        btnSkipSegment = findViewById(R.id.btn_skip_segment)
        sideDrawer = findViewById(R.id.side_drawer)
        sideDrawerList = findViewById(R.id.side_drawer_list)
        txtDrawerTitle = findViewById(R.id.txt_drawer_title)

        // Ensure Skip Intro pill switches text color cleanly on TV focus
        btnSkipSegment.setOnFocusChangeListener { _, hasFocus ->
            btnSkipSegment.setTextColor(if (hasFocus) Color.parseColor("#141414") else Color.WHITE)
        }

        launchPicture?.let {
            launchArt.setImageBitmap(it)
            launchArt.visibility = View.VISIBLE
            hudVisible = false
            hudOverlay.visibility = View.GONE
        }
        launchPicture = null

        val payloadRaw = intent.getStringExtra("payload") ?: "{}"
        val payload = JSONObject(payloadRaw)
        resumeInfo = payload.optJSONObject("resume")

        // Restored by Android: the intent still holds the original start position, so continue from the saved one
        var startSec = payload.optLong("startSec", 0L)
        if (savedInstanceState != null) {
            val saved = JSONObject(progressPrefs(this).getString("pending", null) ?: "{}")
            if (saved.optString("id") == payload.optString("id")) {
                if (saved.optInt("season") != payload.optInt("season") || saved.optInt("episode") != payload.optInt("episode")) {
                    finish() // had moved on to another episode: the page resumes that one
                    return
                }
                startSec = saved.optLong("posSec", startSec)
            }
        }

        matchFrameRateEnabled = payload.optBoolean("matchFrameRate", true)
        nightModeEnabled = payload.optBoolean("nightMode", false)
        subStyleIdx = when ("${payload.optString("subColor", "white")}_${payload.optString("subSize", "medium")}") {
            "white_large" -> 1
            "yellow_medium" -> 2
            "yellow_large" -> 3
            else -> 0
        }

        initExoPlayer(payload)
        loadEpisodePayload(payload, startSec)
        setupControls()
        applySubtitleStyle()
        if (launchArt.visibility != View.VISIBLE) showHud()
        btnPlayPause.requestFocus()
    }

    private val showSpinner = Runnable { spinner.visibility = View.VISIBLE }

    private fun setLoading(loading: Boolean) {
        handler.removeCallbacks(showSpinner)
        if (!loading) spinner.visibility = View.GONE
        else if (launchArt.visibility == View.VISIBLE) handler.postDelayed(showSpinner, 1000L) // a quick start never shows it
        else spinner.visibility = View.VISIBLE
    }

    private fun fadeOutLaunchArt() {
        if (launchArt.visibility != View.VISIBLE) return
        launchArt.animate().alpha(0f).setDuration(350L).withEndAction {
            launchArt.visibility = View.GONE
            launchArt.setImageDrawable(null) // 8 MB
        }.start()
    }

    private fun initExoPlayer(payload: JSONObject) {
        val dsFactory = OkHttpDataSource.Factory(okClient).apply {
            val reqHeaders = mutableMapOf<String, String>()
            val hdrObj = payload.optJSONObject("headers")
            if (hdrObj != null) {
                val keys = hdrObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    reqHeaders[k] = hdrObj.optString(k, "")
                }
            }
            if (reqHeaders.isNotEmpty()) setDefaultRequestProperties(reqHeaders)
        }

        trackSelector = DefaultTrackSelector(this).apply {
            setParameters(
                buildUponParameters()
                    .setPreferredAudioLanguage("en")
                    .setPreferredTextLanguage("en")
                    .setAllowVideoMixedMimeTypeAdaptiveness(true)
            )
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 45_000, 1_200, 2_500)
            // Fire TV caps the app heap at 192MB; the ~140MB default kept it 85% full and GCing every few seconds
            .setTargetBufferBytes(96 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val renderersFactory = DefaultRenderersFactory(this).setEnableDecoderFallback(true)

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ResolvingDataSource.Factory(dsFactory) { spec ->
                spec.withUri(Uri.parse(StreamLinks.resolve(spec.uri.toString())))
            }).setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
                // An early link may have expired: drop it and ask the addon again at once
                override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo) =
                    if (StreamLinks.forget(streamUrl)) 0L else super.getRetryDelayMsFor(info)
            }))
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                setLoading(state == Player.STATE_BUFFERING)
                if ((state == Player.STATE_READY || state == Player.STATE_ENDED) && !onPlaceholder && isPlaceholderClip(exo.duration)) {
                    onPlaceholder = true
                    StreamLinks.forget(streamUrl) // the real video gets another address
                    if (!tryNextStream(streamStartMs, "That stream isn't ready yet.")) {
                        exo.pause()
                        showError("No working stream yet. Your debrid service may still be downloading this, so try again in a few minutes.")
                    }
                    return
                }
                if (state == Player.STATE_READY) {
                    fadeOutLaunchArt()
                    applyNightModeAudioFx()
                }
                if (state == Player.STATE_ENDED && hasNextEpisode && autoNextEnabled && !onPlaceholder) handleNextEpisodeAdvance()
            }

            override fun onTracksChanged(tracks: Tracks) {
                updateTracksLabel()
                if (!matchFrameRateEnabled) return
                for (group in tracks.groups) {
                    if (group.type == C.TRACK_TYPE_VIDEO && group.isSelected) {
                        val fps = group.getTrackFormat(0).frameRate
                        if (fps > 1f) applyDisplayFrameRate(fps)
                        break
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                btnPlayPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                if (exo.isPlaying) { // not the argument: that can be out of date if a listener has just paused
                    txtError.visibility = View.GONE
                    scheduleHideHud()
                } else if (!exo.playWhenReady) {
                    showHud(autoHide = false) // paused, not just buffering
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!tryNextStream(exo.currentPosition.coerceAtLeast(0L), "That stream failed.")) {
                    showError("Playback error (${error.errorCodeName}). Open ⚙ Settings → External Player.")
                }
            }
        })

        player = exo
        playerView.player = exo
        handler.post(tickRunnable)
    }

    private fun loadEpisodePayload(payload: JSONObject, startSec: Long) {
        itemId = payload.optString("id", "")
        itemType = payload.optString("type", "movie")
        season = payload.optInt("season", 0)
        episode = payload.optInt("episode", 0)
        streamUrl = payload.optString("url", "")
        autoSkipEnabled = payload.optBoolean("autoSkip", false)
        autoNextEnabled = payload.optBoolean("autoNext", true)
        hasNextEpisode = payload.optJSONObject("nextEpisode") != null

        deadStreams.clear()
        backupStreams.clear()
        val bArr = payload.optJSONArray("backupStreams")
        if (bArr != null && bArr.length() > 0) {
            for (i in 0 until bArr.length()) {
                val b = bArr.optJSONObject(i) ?: continue
                val u = b.optString("url", "")
                if (u.isNotBlank()) {
                    backupStreams.add(
                        StreamCandidate(u, b.optString("label", "1080p+"), b.optString("preferAudioLang", "en"), b.optBoolean("forceSubs", false))
                    )
                }
            }
        }
        if (backupStreams.isEmpty() && streamUrl.isNotBlank()) {
            backupStreams.add(StreamCandidate(streamUrl, payload.optString("streamLabel", ""), payload.optString("preferAudioLang", "en"), payload.optBoolean("forceSubs", false)))
        }

        skipSegments.clear()
        autoSkippedTypes.clear()
        activeSkipSegment = null
        btnSkipSegment.visibility = View.GONE
        val segArr = payload.optJSONArray("skipSegments")
        if (segArr != null) {
            for (i in 0 until segArr.length()) {
                val s = segArr.optJSONObject(i) ?: continue
                skipSegments.add(SkipSegment(s.optString("type", "intro"), s.optString("label", "Skip Intro"), s.optDouble("startSec", 0.0), s.optDouble("endSec", 0.0), s.optString("source", "IntroDB")))
            }
        }

        rawSubTracks.clear()
        subtitleConfigs.clear()
        subDelayMs = 0L
        cachedSubRawText = null
        val subArr = payload.optJSONArray("subtitles")
        if (subArr != null) {
            for (i in 0 until subArr.length()) {
                val sObj = subArr.optJSONObject(i) ?: continue
                val sUrl = sObj.optString("url", "")
                if (sUrl.isBlank()) continue
                val lang = sObj.optString("lang", "en")
                rawSubTracks.add(SubTrackInfo(sUrl, lang))
                val mime = if (sUrl.contains(".vtt", ignoreCase = true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP
                subtitleConfigs.add(MediaItem.SubtitleConfiguration.Builder(Uri.parse(sUrl)).setMimeType(mime).setLanguage(lang).setSelectionFlags(if (i == 0) C.SELECTION_FLAG_DEFAULT else 0).build())
            }
        }

        seasonEpisodes.clear()
        val seArr = payload.optJSONArray("seasonEpisodes")
        if (seArr != null) {
            for (i in 0 until seArr.length()) {
                val e = seArr.optJSONObject(i) ?: continue
                seasonEpisodes.add(SeasonEpInfo(e.optInt("s", season), e.optInt("ep", i + 1), e.optString("name", "Episode ${i + 1}")))
            }
        }

        val name = payload.optString("name").ifBlank { payload.optString("title", "Now Playing") }
        txtTitle.text = name
        txtEpisode.text = payload.optString("episodeLabel")
        rating = payload.optString("rating")
        showRating()
        showLogo(payload.optString("logo"), name)
        btnNextEp.visibility = if (hasNextEpisode) View.VISIBLE else View.GONE
        btnEpisodes.visibility = if (seasonEpisodes.size > 1) View.VISIBLE else View.GONE
        closeDrawer()
        loadStreamCandidate(0, if (startSec > 3L) startSec * 1000L else 0L)
    }

    private fun loadStreamCandidate(index: Int, seekMs: Long, overrideSubs: List<MediaItem.SubtitleConfiguration>? = null) {
        val exo = player ?: return
        val cand = backupStreams.getOrNull(index) ?: return
        currentStreamIdx = index
        streamUrl = cand.url
        streamStartMs = seekMs
        onPlaceholder = false
        bufferingStartedAt = 0L
        txtError.visibility = View.GONE
        setLoading(true)

        if (overrideSubs == null) subsEnabled = cand.forceSubs
        updateTracksLabel()
        trackSelector.setParameters(
            trackSelector.buildUponParameters()
                .setPreferredAudioLanguage(cand.preferAudioLang)
                .setPreferredTextLanguage("en")
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subsEnabled)
        )

        val subsToUse = overrideSubs ?: subtitleConfigs
        val mediaBuilder = MediaItem.Builder().setUri(Uri.parse(cand.url))
        if (subsToUse.isNotEmpty()) mediaBuilder.setSubtitleConfigurations(subsToUse)
        exo.setMediaItem(mediaBuilder.build())
        if (seekMs > 0L) exo.seekTo(seekMs)
        exo.setPlaybackSpeed(speedOptions[speedIdx])
        exo.prepare()
        exo.playWhenReady = true
    }

    /** Moves on to the next stream that has not failed yet. False when there is none left. */
    private fun tryNextStream(startMs: Long, why: String): Boolean {
        deadStreams += currentStreamIdx
        val next = (1 until backupStreams.size).map { (currentStreamIdx + it) % backupStreams.size }.firstOrNull { it !in deadStreams } ?: return false
        showToast("$why Trying ${next + 1} of ${backupStreams.size}…")
        loadStreamCandidate(next, startMs)
        return true
    }

    private fun showError(message: String) {
        setLoading(false)
        txtSkipToast.visibility = View.GONE // "Trying 2 of 2…" is no longer true
        txtError.text = message
        txtError.visibility = View.VISIBLE
        showHud(autoHide = false)
    }

    private fun showLogo(url: String, name: String) {
        txtLogo.text = name
        if (url == logoUrl) return // next episode of the same show
        logoUrl = url
        imgLogo.setImageDrawable(null)
        txtLogo.visibility = View.VISIBLE
        if (url.isBlank()) return
        ioExecutor.execute {
            try {
                val bytes = okClient.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body?.bytes() else null } ?: return@execute
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                opts.inJustDecodeBounds = false
                opts.inSampleSize = (opts.outWidth / 440).coerceAtLeast(1)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@execute
                runOnUiThread {
                    if (url != logoUrl) return@runOnUiThread
                    imgLogo.setImageBitmap(bmp)
                    txtLogo.visibility = View.GONE
                }
            } catch (_: Exception) {} // the name stays
        }
    }

    private fun showRating() = rateButtons.forEach { (value, btn) -> btn.isActivated = value == rating }

    /* ==================== SLIDE-OUT SETTINGS & EPISODES DRAWER ==================== */
    private fun closeDrawer() {
        sideDrawer.visibility = View.GONE
        drawerOpener?.requestFocus()
        drawerOpener = null
    }

    private fun openDrawer(title: String, opener: View) {
        drawerOpener = opener
        txtDrawerTitle.text = title
        sideDrawerList.removeAllViews()
        sideDrawer.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
    }

    private fun setSubtitles(on: Boolean) {
        subsEnabled = on
        trackSelector.setParameters(trackSelector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !on))
        updateTracksLabel()
    }

    private fun audioTracks(): List<Tracks.Group> =
        player?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_AUDIO && it.isSupported }.orEmpty()

    private fun currentAudioLabel(): String {
        val tracks = audioTracks()
        val i = tracks.indexOfFirst { it.isSelected }
        return if (i < 0) "Default" else audioLabel(tracks[i].getTrackFormat(0), i + 1)
    }

    private fun updateTracksLabel() {
        val lang = currentAudioLabel().substringBefore(" · ")
        btnTracks.text = if (subsEnabled) "$lang with Subtitles" else lang
    }

    private fun openAudioDrawer(opener: View) {
        openDrawer("Audio & Subtitles", opener)
        addDrawerSectionLabel("Audio")
        var current: View? = null
        audioTracks().forEachIndexed { i, group ->
            val label = audioLabel(group.getTrackFormat(0), i + 1)
            val row = addDrawerRow(if (group.isSelected) "✓  $label" else label, highlighted = group.isSelected) {
                trackSelector.setParameters(
                    trackSelector.buildUponParameters().setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, (0 until group.length).toList()))
                )
                closeDrawer()
                showToast("Audio: $label")
                scheduleHideHud()
            }
            if (group.isSelected) current = row
        }
        addDrawerSectionLabel("Subtitles")
        val subsRow = addDrawerRow("Subtitles: ${if (subsEnabled) "ON (English)" else "OFF"}") {
            setSubtitles(!subsEnabled)
            openAudioDrawer(opener)
        }
        (current ?: subsRow).requestFocus()
    }

    private fun addDrawerSectionLabel(text: String) {
        val tv = TextView(this).apply {
            this.text = text.uppercase()
            setTextColor(Color.parseColor("#8C8C8C"))
            textSize = 11f
            setPadding(4, 18, 4, 8)
            letterSpacing = 0.08f
        }
        sideDrawerList.addView(tv)
    }

    private fun addDrawerRow(label: String, highlighted: Boolean = false, onClick: () -> Unit): Button {
        val b = Button(this).apply {
            text = label
            isAllCaps = false
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(24, 18, 24, 18)
            setBackgroundResource(if (highlighted) R.drawable.focus_pill_red else R.drawable.focus_panel_row)
            isFocusable = true
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = 8
            layoutParams = lp
            setOnClickListener { onClick() }
        }
        sideDrawerList.addView(b)
        return b
    }

    private fun openSettingsDrawer(focusIdx: Int = 0) {
        openDrawer("Player Settings", btnSettings)
        val rows = mutableListOf<Button>()

        val zoomLabels = arrayOf("Fit (Original)", "Zoom (Remove Black Bars)", "Fill Screen")
        val subStyleNames = arrayOf("Netflix Cinema", "Cinema Large", "Soft Glass Pill", "Warm Yellow · Cinema", "Bold High-Contrast")
        val delaySign = if (subDelayMs >= 0) "+" else ""

        addDrawerSectionLabel("Subtitles")
        rows += addDrawerRow("Subtitles: ${if (subsEnabled) "ON (English)" else "OFF"}") {
            setSubtitles(!subsEnabled)
            openSettingsDrawer(0)
        }
        rows += addDrawerRow(String.format("Subtitle Sync Earlier  (-0.5s)  [%s%.1fs]", delaySign, subDelayMs / 1000.0)) {
            adjustSubtitleDelay(-500L)
            openSettingsDrawer(1)
        }
        rows += addDrawerRow(String.format("Subtitle Sync Later    (+0.5s)  [%s%.1fs]", delaySign, subDelayMs / 1000.0)) {
            adjustSubtitleDelay(500L)
            openSettingsDrawer(2)
        }
        rows += addDrawerRow("Subtitle Style: ${subStyleNames[subStyleIdx % 5]}") {
            subStyleIdx = (subStyleIdx + 1) % 5
            applySubtitleStyle()
            openSettingsDrawer(3)
        }

        addDrawerSectionLabel("Audio & Picture")
        rows += addDrawerRow("Audio: ${currentAudioLabel()}") { openAudioDrawer(btnSettings) }
        rows += addDrawerRow("Night Mode (Dialogue Boost): ${if (nightModeEnabled) "ON" else "OFF"}") {
            nightModeEnabled = !nightModeEnabled
            applyNightModeAudioFx()
            showToast(if (nightModeEnabled) "Night Mode ON" else "Night Mode OFF")
            openSettingsDrawer(5)
        }
        rows += addDrawerRow("Picture Zoom: ${zoomLabels[zoomModeIdx]}") {
            zoomModeIdx = (zoomModeIdx + 1) % 3
            playerView.resizeMode = when (zoomModeIdx) {
                1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            showToast("Picture: ${zoomLabels[zoomModeIdx]}")
            openSettingsDrawer(6)
        }
        rows += addDrawerRow("24p Cinema Match: ${if (matchFrameRateEnabled) "ON" else "OFF"}") {
            matchFrameRateEnabled = !matchFrameRateEnabled
            if (!matchFrameRateEnabled) {
                val lp = window.attributes; lp.preferredDisplayModeId = 0; window.attributes = lp
            }
            showToast("24p Cinema Match ${if (matchFrameRateEnabled) "ON" else "OFF"}")
            openSettingsDrawer(7)
        }

        addDrawerSectionLabel("Playback & Stream")
        rows += addDrawerRow("Playback Speed: ${speedOptions[speedIdx]}×") {
            speedIdx = (speedIdx + 1) % speedOptions.size
            player?.setPlaybackSpeed(speedOptions[speedIdx])
            showToast("Speed: ${speedOptions[speedIdx]}×")
            openSettingsDrawer(8)
        }
        rows += addDrawerRow("Skip Opening (+85s)") {
            player?.let { it.seekTo(it.currentPosition + 85_000L) }
            closeDrawer()
            showToast("Skipped +85s")
        }
        if (backupStreams.size > 1) {
            rows += addDrawerRow("Stream ${currentStreamIdx + 1} of ${backupStreams.size}: ${backupStreams[currentStreamIdx].label}") {
                val nextIdx = (currentStreamIdx + 1) % backupStreams.size
                val pos = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
                closeDrawer()
                showToast("Switched to ${backupStreams[nextIdx].label}")
                loadStreamCandidate(nextIdx, pos)
            }
        }
        rows += addDrawerRow("Open in External Player (VLC / Nova)") {
            player?.pause()
            closeDrawer()
            val ext = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(streamUrl), "video/*")
                putExtra("title", txtTitle.text.toString())
            }
            startActivity(Intent.createChooser(ext, "Open Stream In"))
        }

        rows.getOrNull(focusIdx)?.requestFocus()
    }

    private fun openEpisodesDrawer() {
        if (seasonEpisodes.isEmpty()) return
        openDrawer("Season $season Episodes", btnEpisodes)
        var currentFocusBtn: Button? = null
        for (epInfo in seasonEpisodes) {
            val isCur = epInfo.s == season && epInfo.ep == episode
            val b = addDrawerRow("${epInfo.ep}. ${epInfo.name}" + if (isCur) "  ·  Playing" else "", highlighted = isCur) {
                closeDrawer()
                if (!isCur) {
                    setLoading(true)
                    showToast("Loading S${epInfo.s}:E${epInfo.ep}…")
                    MainActivity.requestEpisodeResolveFromPlayer(itemId, epInfo.s, epInfo.ep)
                }
            }
            if (isCur) currentFocusBtn = b
        }
        (currentFocusBtn ?: sideDrawerList.getChildAt(0))?.requestFocus()
    }

    private fun handleNextEpisodeAdvance() {
        val pre = prefetchedNextPayload
        if (!pre.isNullOrBlank()) {
            prefetchedNextPayload = null
            try {
                val nextObj = JSONObject(pre)
                showToast("Playing ${nextObj.optString("title", "")}")
                loadEpisodePayload(nextObj, 0L)
                return
            } catch (_: Exception) {}
        }
        requestNextOnFinish = true
        finishWithResult()
    }

    private fun applyNightModeAudioFx() {
        val sessionId = player?.audioSessionId ?: return
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
        try {
            if (!nightModeEnabled) {
                dynamicsProcessing?.enabled = false
                loudnessEnhancer?.enabled = false
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (dynamicsProcessing == null) {
                    val cfg = DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        2, false, 0, true, 1, false, 0, true
                    ).build()
                    dynamicsProcessing = DynamicsProcessing(0, sessionId, cfg).apply {
                        val mbc = DynamicsProcessing.Mbc(true, true, 1)
                        val band = mbc.getBand(0)
                        band.isEnabled = true; band.attackTime = 8f; band.releaseTime = 120f
                        band.ratio = 4.5f; band.threshold = -22f; band.kneeWidth = 6f; band.postGain = 7.5f
                        setMbcAllChannelsTo(mbc)
                        setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 2f, 60f, 10f, -2f, 0f))
                    }
                }
                dynamicsProcessing?.enabled = true
            } else {
                if (loudnessEnhancer == null) loudnessEnhancer = LoudnessEnhancer(sessionId).apply { setTargetGain(650) }
                loudnessEnhancer?.enabled = true
            }
        } catch (_: Exception) {}
    }

    private fun applyDisplayFrameRate(videoFps: Float) {
        try {
            val disp: Display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display ?: return else @Suppress("DEPRECATION") windowManager.defaultDisplay
            val curMode = disp.mode
            val best = disp.supportedModes
                .filter { it.physicalWidth == curMode.physicalWidth && it.physicalHeight == curMode.physicalHeight }
                .minByOrNull { m ->
                    val nearestInt = kotlin.math.round(m.refreshRate / videoFps).coerceAtLeast(1f)
                    abs(m.refreshRate - videoFps * nearestInt)
                }
            if (best != null && best.modeId != curMode.modeId) {
                val lp = window.attributes; lp.preferredDisplayModeId = best.modeId; window.attributes = lp
                showToast(String.format("24p Cinema: %.2fHz", best.refreshRate))
            }
        } catch (_: Exception) {}
    }

    private fun applySubtitleStyle() {
        val sv = playerView.subtitleView ?: return
        val cleanTypeface = try {
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        } catch (_: Exception) {
            Typeface.SANS_SERIF
        }
        val boldTypeface = try {
            Typeface.create("sans-serif-medium", Typeface.BOLD)
        } catch (_: Exception) {
            Typeface.DEFAULT_BOLD
        }
        val shadowBlack = Color.argb(242, 0, 0, 0)
        val (style, sp) = when (subStyleIdx % 5) {
            // 1: Netflix Cinema Large (transparent BG, crisp drop shadow)
            1 -> Pair(
                CaptionStyleCompat(Color.parseColor("#F7F7F7"), Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, shadowBlack, cleanTypeface),
                29f
            )
            // 2: Modern Soft Glass Pill
            2 -> Pair(
                CaptionStyleCompat(Color.WHITE, Color.argb(122, 10, 10, 14), Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, shadowBlack, cleanTypeface),
                24f
            )
            // 3: Warm Cinema Yellow (transparent BG, drop shadow)
            3 -> Pair(
                CaptionStyleCompat(Color.parseColor("#FFE566"), Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, shadowBlack, cleanTypeface),
                25f
            )
            // 4: Bold High-Contrast Outline
            4 -> Pair(
                CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, boldTypeface),
                28f
            )
            // 0 (Default): Netflix Cinema Medium — clean off-white, zero black box, crisp cinema drop shadow
            else -> Pair(
                CaptionStyleCompat(Color.parseColor("#F7F7F7"), Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, shadowBlack, cleanTypeface),
                24f
            )
        }
        sv.setApplyEmbeddedStyles(false)
        sv.setApplyEmbeddedFontSizes(false)
        sv.setBottomPaddingFraction(0.085f)
        sv.setStyle(style)
        sv.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    }

    private fun adjustSubtitleDelay(deltaMs: Long) {
        subDelayMs += deltaMs
        val sign = if (subDelayMs >= 0) "+" else ""
        showToast(String.format("Subtitle Sync: %s%.1fs", sign, subDelayMs / 1000.0))
        val firstSub = rawSubTracks.firstOrNull() ?: return
        val curPos = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
        val delayCopy = subDelayMs
        ioExecutor.execute {
            try {
                if (cachedSubRawText == null) {
                    val req = Request.Builder().url(firstSub.url).header("User-Agent", "StremFlix-Firestick/1.0").build()
                    okClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@execute
                        cachedSubRawText = resp.body?.string() ?: return@execute
                        cachedSubIsVtt = firstSub.url.contains(".vtt", ignoreCase = true) || cachedSubRawText!!.trimStart().startsWith("WEBVTT")
                    }
                }
                val shifted = shiftSubtitleTimestamps(cachedSubRawText!!, delayCopy, cachedSubIsVtt)
                val ext = if (cachedSubIsVtt) "vtt" else "srt"
                val outFile = File(cacheDir, "shifted_sub_active.$ext")
                outFile.writeText(shifted)
                val cfg = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(outFile))
                    .setMimeType(if (cachedSubIsVtt) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
                    .setLanguage(firstSub.lang).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
                runOnUiThread {
                    subsEnabled = true
                    loadStreamCandidate(currentStreamIdx, curPos, listOf(cfg))
                }
            } catch (_: Exception) {}
        }
    }

    private fun shiftSubtitleTimestamps(raw: String, deltaMs: Long, isVtt: Boolean): String {
        val sep = if (isVtt) '.' else ','
        return Regex("""(\d{2}):(\d{2}):(\d{2})[,.](\d{3})""").replace(raw) { m ->
            val total = ((m.groupValues[1].toLong() * 3600 + m.groupValues[2].toLong() * 60 + m.groupValues[3].toLong()) * 1000L + m.groupValues[4].toLong() + deltaMs).coerceAtLeast(0L)
            String.format("%02d:%02d:%02d%c%03d", total / 3_600_000L, (total % 3_600_000L) / 60_000L, (total % 60_000L) / 1000L, sep, total % 1000L)
        }
    }

    private fun setupControls() {
        val btnBack = findViewById<ImageButton>(R.id.btn_back)
        val btnRestart = findViewById<ImageButton>(R.id.btn_restart)
        val optionLabel = findViewById<TextView>(R.id.txt_option_label)
        for (btn in listOf(btnBack, btnRestart, btnEpisodes, btnNextEp)) {
            btn.setOnFocusChangeListener { _, hasFocus ->
                optionLabel.text = if (hasFocus) btn.contentDescription else ""
                optionLabel.translationX = btn.left.toFloat()
            }
        }
        btnBack.setOnClickListener { finishWithResult() }
        btnRestart.setOnClickListener {
            player?.seekTo(0L)
            player?.play()
            showHud()
        }
        for ((value, btn) in rateButtons) {
            btn.setOnClickListener {
                rating = if (rating == value) "" else value
                showRating()
                MainActivity.rateFromPlayer(itemId, rating)
            }
        }
        btnPlayPause.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (p.isPlaying) p.pause() else p.play()
            showHud()
        }
        btnSkipSegment.setOnClickListener {
            val seg = activeSkipSegment ?: return@setOnClickListener
            autoSkippedTypes.add(seg.type)
            if (seg.type == "outro" && hasNextEpisode) handleNextEpisodeAdvance()
            else {
                player?.seekTo((seg.endSec * 1000.0).toLong())
                btnSkipSegment.visibility = View.GONE
                activeSkipSegment = null
                showToast("Skipped ${seg.type} • ${seg.source}")
            }
        }
        btnTracks.setOnClickListener {
            setSubtitles(!subsEnabled)
            showToast(if (subsEnabled) "Subtitles ON" else "Subtitles OFF")
            showHud()
        }
        btnOtherTracks.setOnClickListener { openAudioDrawer(btnOtherTracks) }
        btnSettings.setOnClickListener { openSettingsDrawer(0) }
        btnEpisodes.setOnClickListener { openEpisodesDrawer() }
        btnNextEp.setOnClickListener { handleNextEpisodeAdvance() }
    }

    private fun showPosition(posMs: Long, durMs: Long) {
        timeline.max = (durMs / 1000L).toInt()
        timeline.progress = (posMs / 1000L).toInt()
        txtPosition.text = fmtSec(posMs / 1000L)
        txtRemaining.text = fmtSec((durMs - posMs).coerceAtLeast(0L) / 1000L)
    }

    private fun nudgeScrub(direction: Int, repeatCount: Int) {
        val p = player ?: return
        val dur = p.duration.coerceAtLeast(0L)
        if (dur <= 0L) return

        // 10s per tap, speeding up to 20s / 30s while held
        val stepMs = when {
            repeatCount <= 4 -> 10_000L
            repeatCount <= 11 -> 20_000L
            else -> 30_000L
        }

        if (!isScrubbing) {
            isScrubbing = true
            resumeAfterScrub = p.playWhenReady
            scrubTargetMs = p.currentPosition.coerceIn(0L, dur)
            p.pause()
        }
        val target = scrubTargetMs + direction * stepMs
        scrubTargetMs = ((target + SKIP_STEP_MS / 2) / SKIP_STEP_MS * SKIP_STEP_MS).coerceIn(0L, dur)

        showHud(autoHide = false)
        showPosition(scrubTargetMs, dur)

        handler.removeCallbacks(commitScrubRunnable)
        handler.postDelayed(commitScrubRunnable, 1500L)
    }

    private fun commitScrub() = endScrub(seek = true)

    private fun endScrub(seek: Boolean) {
        handler.removeCallbacks(commitScrubRunnable)
        if (!isScrubbing) return
        isScrubbing = false
        if (seek) player?.seekTo(scrubTargetMs)
        if (resumeAfterScrub) {
            player?.play()
            hideHud()
        } else {
            showHud(autoHide = false)
            btnPlayPause.requestFocus()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            if (isScrubbing && (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND || event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)) {
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (isScrubbing) {
                        endScrub(seek = false)
                        return true
                    }
                    if (sideDrawer.visibility == View.VISIBLE) {
                        closeDrawer()
                        scheduleHideHud()
                        return true
                    }
                    if (hudVisible && player?.isPlaying == true) {
                        hideHud()
                        return true
                    }
                    finishWithResult()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> { openSettingsDrawer(0); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (isScrubbing) commitScrub() else btnPlayPause.performClick(); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { nudgeScrub(-1, event.repeatCount); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { nudgeScrub(1, event.repeatCount); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (sideDrawer.visibility != View.VISIBLE && (!hudVisible || isScrubbing || btnPlayPause.hasFocus())) {
                        nudgeScrub(-1, event.repeatCount)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (sideDrawer.visibility != View.VISIBLE && (!hudVisible || isScrubbing || btnPlayPause.hasFocus())) {
                        nudgeScrub(1, event.repeatCount)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (isScrubbing) {
                        commitScrub()
                        return true
                    }
                    if (!hudVisible && sideDrawer.visibility != View.VISIBLE) {
                        if (btnSkipSegment.visibility == View.VISIBLE && activeSkipSegment != null) {
                            btnSkipSegment.performClick()
                            return true
                        }
                        showHud()
                        btnPlayPause.requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (isScrubbing) {
                        commitScrub()
                        return true
                    }
                    if (!hudVisible && sideDrawer.visibility != View.VISIBLE) {
                        showHud()
                        btnPlayPause.requestFocus()
                        return true
                    }
                }
            }
            if (hudVisible && sideDrawer.visibility != View.VISIBLE && !isScrubbing) scheduleHideHud()
        }
        return super.dispatchKeyEvent(event)
    }

    fun onSwitchedEpisodeDelivered(payloadJson: String) {
        runOnUiThread {
            try {
                val obj = JSONObject(payloadJson)
                showToast("Playing ${obj.optString("title", "")}")
                loadEpisodePayload(obj, 0L)
            } catch (_: Exception) {}
        }
    }

    fun onAsyncSkipSegments(targetItemId: String, segmentsJson: String) {
        runOnUiThread {
            if (targetItemId != itemId) return@runOnUiThread
            try {
                val arr = JSONArray(segmentsJson)
                skipSegments.clear()
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    skipSegments.add(SkipSegment(s.optString("type", "intro"), s.optString("label", "Skip Intro"), s.optDouble("startSec", 0.0), s.optDouble("endSec", 0.0), s.optString("source", "IntroDB")))
                }
            } catch (_: Exception) {}
        }
    }

    fun onAsyncSubtitles(targetItemId: String, subtitlesJson: String) {
        runOnUiThread {
            if (targetItemId != itemId) return@runOnUiThread
            try {
                val arr = JSONArray(subtitlesJson)
                if (arr.length() == 0) return@runOnUiThread
                rawSubTracks.clear()
                subtitleConfigs.clear()
                for (i in 0 until arr.length()) {
                    val sObj = arr.optJSONObject(i) ?: continue
                    val sUrl = sObj.optString("url", "")
                    if (sUrl.isBlank()) continue
                    val lang = sObj.optString("lang", "en")
                    rawSubTracks.add(SubTrackInfo(sUrl, lang))
                    val mime = if (sUrl.contains(".vtt", ignoreCase = true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP
                    subtitleConfigs.add(MediaItem.SubtitleConfiguration.Builder(Uri.parse(sUrl)).setMimeType(mime).setLanguage(lang).setSelectionFlags(if (i == 0) C.SELECTION_FLAG_DEFAULT else 0).build())
                }
                val p = player
                val hasEmbeddedText = p?.currentTracks?.groups?.any { it.type == C.TRACK_TYPE_TEXT } == true
                if (subsEnabled && !hasEmbeddedText && p != null && subtitleConfigs.isNotEmpty()) {
                    loadStreamCandidate(currentStreamIdx, p.currentPosition.coerceAtLeast(0L), subtitleConfigs)
                }
            } catch (_: Exception) {}
        }
    }

    private fun showToast(msg: String) {
        txtSkipToast.text = msg
        txtSkipToast.visibility = View.VISIBLE
        handler.removeCallbacks(hideSkipToastRunnable)
        handler.postDelayed(hideSkipToastRunnable, 3000L)
    }

    private fun hideHud() {
        hudVisible = false
        hudOverlay.animate().alpha(0f).setDuration(160L).withEndAction {
            if (!hudVisible) hudOverlay.visibility = View.GONE
        }.start()
    }

    private fun showHud(autoHide: Boolean = true) {
        hudOverlay.animate().cancel()
        // While skipping only the timeline and pictures show. Alpha, not visibility, so the focus stays put
        val controlsAlpha = if (isScrubbing) 0f else 1f
        hudControls.alpha = controlsAlpha
        btnPlayPause.alpha = controlsAlpha
        if (hudOverlay.visibility != View.VISIBLE) {
            hudOverlay.alpha = 0f
            hudOverlay.visibility = View.VISIBLE
            hudOverlay.animate().alpha(1f).setDuration(160L).start()
        } else {
            hudOverlay.alpha = 1f
        }
        hudVisible = true
        if (autoHide) scheduleHideHud() else handler.removeCallbacks(hideHudRunnable)
    }

    private fun scheduleHideHud() {
        handler.removeCallbacks(hideHudRunnable)
        handler.postDelayed(hideHudRunnable, 5000L)
    }

    private fun saveProgress() {
        val info = resumeInfo ?: return
        val p = player ?: return
        val posSec = p.currentPosition / 1000L
        val durSec = p.duration.coerceAtLeast(0L) / 1000L
        // After finish() the page owns the position and has cleared this one
        if (progressHandedOver || onPlaceholder || durSec <= 30L || posSec <= 10L) return
        progressSavedAt = System.currentTimeMillis()
        val pending = JSONObject()
            .put("profileId", info.optString("profileId")).put("item", info.optJSONObject("item"))
            .put("id", itemId).put("season", season).put("episode", episode)
            .put("posSec", posSec).put("durSec", durSec).put("at", progressSavedAt)
        progressPrefs(this).edit().putString("pending", pending.toString()).apply()
    }

    override fun onPause() {
        saveProgress()
        progressHandedOver = isFinishing
        super.onPause()
    }

    private fun finishWithResult() {
        val posSec = (player?.currentPosition ?: 0L) / 1000L
        val durSec = if (onPlaceholder) 0L else (player?.duration ?: 0L).coerceAtLeast(0L) / 1000L // 0 = don't record
        val data = Intent().apply {
            putExtra("id", itemId); putExtra("type", itemType)
            putExtra("season", season); putExtra("episode", episode)
            putExtra("posSec", posSec); putExtra("durSec", durSec)
            putExtra("requestNext", requestNextOnFinish)
        }
        setResult(Activity.RESULT_OK, data)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private fun fmtSec(total: Long): String {
        val h = total / 3600; val m = (total % 3600) / 60; val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    override fun onDestroy() {
        if (activeInstance?.get() === this) activeInstance = null
        try {
            val lp = window.attributes
            if (lp.preferredDisplayModeId != 0) { lp.preferredDisplayModeId = 0; window.attributes = lp }
        } catch (_: Exception) {}
        try { cacheDir.listFiles { f -> f.name.startsWith("shifted_sub_") }?.forEach { it.delete() } } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        ioExecutor.shutdownNow()
        try { dynamicsProcessing?.release() } catch (_: Exception) {}
        try { loudnessEnhancer?.release() } catch (_: Exception) {}
        player?.release()
        player = null
        super.onDestroy()
    }
}
