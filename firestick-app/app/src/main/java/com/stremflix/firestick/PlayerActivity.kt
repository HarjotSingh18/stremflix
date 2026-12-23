package com.stremflix.firestick

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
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
import android.view.animation.AccelerateDecelerateInterpolator
import java.text.SimpleDateFormat
import java.util.Date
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
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import android.util.Log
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
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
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

        /** e.g. "English · Signs & Songs" or "English · SDH" */
        fun subtitleLabel(f: Format, number: Int): String {
            val lang = f.language?.takeIf { it != "und" }?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH) }?.takeIf { it.isNotBlank() }
            val name = f.label?.trim()?.takeIf { it.isNotEmpty() && !it.equals(lang, ignoreCase = true) }
            val role = if ((f.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0) "SDH"
                else if ((f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) "Forced"
                else null
            return listOfNotNull(lang ?: "Subtitle $number", name, role?.takeIf { name?.contains(it, true) != true }).joinToString(" · ")
        }

        @Volatile
        var prefetchedNextPayload: String? = null

        /** The page's loading screen, shown until the video is ready. Taken once by the player that opens. */
        var launchPicture: Bitmap? = null

        @Volatile
        var activeInstance: WeakReference<PlayerActivity>? = null

        fun deliverAsyncSubtitles(targetItemId: String, subtitlesJson: String) {
            activeInstance?.get()?.onAsyncSubtitles(targetItemId, subtitlesJson)
        }

        fun deliverSwitchedEpisode(payloadJson: String) {
            activeInstance?.get()?.onSwitchedEpisodeDelivered(payloadJson)
        }

        fun deliverAsyncOutroCandidates(targetItemId: String, targetSeason: Int, targetEpisode: Int, candidatesJson: String) {
            activeInstance?.get()?.onAsyncOutroCandidates(targetItemId, targetSeason, targetEpisode, candidatesJson)
        }
    }

    private var player: ExoPlayer? = null
    private lateinit var trackSelector: DefaultTrackSelector
    private lateinit var playerView: PlayerView
    private lateinit var hudOverlay: View
    private lateinit var spinner: ProgressBar
    private lateinit var launchOverlay: View
    private lateinit var launchArt: ImageView
    private lateinit var imgLaunchLogo: ImageView
    private lateinit var txtLaunchTitle: TextView
    private lateinit var txtLaunchSub: TextView
    private lateinit var txtLaunchStatus: TextView
    private lateinit var launchBarSweep: View
    private var launchBarAnim: ObjectAnimator? = null
    private lateinit var hudControls: View
    private lateinit var timeline: ProgressBar
    private lateinit var txtPosition: TextView
    private lateinit var txtRemaining: TextView
    private lateinit var txtError: TextView
    private lateinit var txtTitle: TextView
    private lateinit var txtEpisode: TextView
    private lateinit var txtLogo: TextView
    private lateinit var imgLogo: ImageView
    private lateinit var txtToast: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnEpisodes: ImageButton
    private lateinit var btnNextEp: ImageButton
    private lateinit var btnSkipIntro: LinearLayout
    private lateinit var btnNextEpPrompt: LinearLayout
    private lateinit var txtNextEpSub: TextView
    private lateinit var btnTracks: Button
    private lateinit var btnOtherTracks: Button
    private lateinit var btnSettings: ImageButton
    private lateinit var rateButtons: Map<String, Button>
    private lateinit var sideDrawer: LinearLayout
    private lateinit var sideDrawerList: LinearLayout
    private lateinit var txtDrawerTitle: TextView

    data class StreamCandidate(val url: String, val label: String, val preferAudioLang: String, val forceSubs: Boolean)
    data class SubTrackInfo(val url: String, val lang: String)
    data class SeasonEpInfo(val s: Int, val ep: Int, val name: String)
    data class OutroCandidate(val startSec: Double, val endSec: Double, val refDurSec: Double, val source: String)
    data class Quad(val fg: Int, val bg: Int, val sp: Float, val label: String)

    private val backupStreams = mutableListOf<StreamCandidate>()
    private val rawSubTracks = mutableListOf<SubTrackInfo>()
    private val seasonEpisodes = mutableListOf<SeasonEpInfo>()
    private val subtitleConfigs = mutableListOf<MediaItem.SubtitleConfiguration>()

    private var currentStreamIdx = 0
    private var autoNextEnabled = true
    private var matchFrameRateEnabled = false
    private var nightModeEnabled = false
    private var subStyleIdx = 0
    private var zoomModeIdx = 0 // 0=Fit, 1=Zoom (No Black Bars), 2=Stretch Fill
    private val speedOptions = floatArrayOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 0.75f)
    private var speedIdx = 0
    private var subDelayMs = 0L
    private var cachedSubRawText: String? = null
    private var cachedSubIsVtt = false
    private var localAddonSubConfig: MediaItem.SubtitleConfiguration? = null
    private var addonSubFetching = false
    private var bufferingStartedAt = 0L
    private var lastBufferedPosMs = -1L
    private var lastBufAdvanceAt = 0L
    @Volatile
    private var lastBytesAt = 0L
    private var hasPlayedCurrentStream = false
    private var loadCandidateStartedAt = 0L
    private var loadSeq = 0 // goes up with every load, so a late answer for an earlier one is ignored
    private var warmedNextPayload: String? = null
    @Volatile
    private var perfRangeCount = 0
    @Volatile
    private var perfFirstByteLogged = false
    private var reconnectTriedForCurrent = false
    private var addonSubsPending = false
    private var bandwidthKbps = 0L
    private var bufLogAt = 0L
    private var drawerOpener: View? = null // gets the focus back when the drawer closes
    private val deadStreams = mutableSetOf<Int>() // indices that failed or only had a placeholder clip
    private var streamStartMs = 0L
    private var onPlaceholder = false
    private var logoUrl = ""
    private var backdropUrlLoaded = ""
    private var rating = "" // "", "no", "like", "love"

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val okClient: OkHttpClient by lazy { AppHttp.media() }

    private val handler = Handler(Looper.getMainLooper())
    private var hudVisible = true
    private var subsEnabled = true
    private var userToggledSubsOff = false
    private var manualSubTrackChosen = false
    @Volatile // also read while loading, on another thread
    private var streamUrl = ""
    private var itemId = ""
    private var itemType = "movie"
    private var season = 0
    private var episode = 0
    private var hasNextEpisode = false
    private var nextEpSeason = 0
    private var nextEpNumber = 0
    private var nextEpSubLabel = ""
    private val outroCandidates = mutableListOf<OutroCandidate>()
    private val introCandidates = mutableListOf<OutroCandidate>()
    private var mkvChapters = emptyList<MkvChapters.Chapter>()
    private var mkvChaptersScheduledForUrl = ""
    private var outroLoggedSource = ""
    private var nextEpPromptVisible = false
    private var nextEpPromptDismissed = false
    private var skipIntroVisible = false
    private var skipIntroDismissed = false
    private var activeIntroEndMs = -1L
    private var sleepMode = 0 // 0=Off, 1=15m, 2=30m, 3=45m, 4=60m, 5=End of Episode
    private var sleepTriggerAtMs = 0L
    private var sleepWarned = false
    private val endTimeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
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


    private val hideToastRunnable = Runnable {
        txtToast.visibility = View.GONE
    }

    /** If the primary stream hasn't started after 1s, silently pre-warm the #1 backup stream so failover is near-instant! */
    private val backupPrewarmRunnable = Runnable {
        if (!hasPlayedCurrentStream && !isFinishing && !isDestroyed) {
            prewarmNextBackupStream()
        }
    }

    private fun prewarmNextBackupStream() {
        val nextIdx = (1 until backupStreams.size)
            .map { (currentStreamIdx + it) % backupStreams.size }
            .firstOrNull { it !in deadStreams } ?: return
        val nextUrl = backupStreams[nextIdx].url
        if (nextUrl.isNotBlank()) {
            StreamLinks.prepare(nextUrl, okClient)
        }
    }

    /** Fetches the start of the next episode. Only once this one's buffer is full, so the two never compete. */
    private fun warmNextEpisode() {
        val payload = prefetchedNextPayload ?: return
        if (payload == warmedNextPayload) return
        warmedNextPayload = payload
        val next = try { JSONObject(payload) } catch (_: Exception) { return }
        if (next.optBoolean("linkReady")) StreamLinks.preparePassive(next.optString("url"), okClient)
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val p = player ?: return
            val dur = p.duration.coerceAtLeast(0L)
            val pos = p.currentPosition.coerceAtLeast(0L)
            if (dur > 0) {
                if (!isScrubbing) showPosition(pos, dur)
                updateSkipIntroPrompt(pos, dur, p.playbackState)
                updateNextEpPrompt(pos, dur, p.playbackState)
            }
            checkSleepTimer()
            if (p.isPlaying && !p.isLoading) warmNextEpisode()

            // Byte-flow-aware stall watchdog: never kills a stream while paused, scrubbing, or actively downloading bytes
            val now = System.currentTimeMillis()
            val bufPos = p.bufferedPosition.coerceAtLeast(0L)
            if ((p.playbackState == Player.STATE_BUFFERING && bufferingStartedAt == 0L) || now - bufLogAt > 15_000L) {
                bufLogAt = now
                Log.i("StremFlixBuf", "state=${p.playbackState} pos=${pos / 1000}s ahead=${(bufPos - pos) / 1000}s net=${bandwidthKbps}kbps bytesAge=${(now - lastBytesAt) / 1000}s subs=$subsEnabled heapMB=${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) shr 20}")
            }
            if (p.playbackState == Player.STATE_BUFFERING && p.playWhenReady && !isScrubbing) {
                if (bufferingStartedAt == 0L) {
                    bufferingStartedAt = now
                    lastBufferedPosMs = bufPos
                    lastBufAdvanceAt = now
                } else {
                    if (bufPos > lastBufferedPosMs + 500L) {
                        lastBufferedPosMs = bufPos
                        lastBufAdvanceAt = now
                    }
                    val silentNetMs = now - maxOf(lastBytesAt, bufferingStartedAt)
                    val totalBufMs = now - bufferingStartedAt
                    val noProgressMs = now - lastBufAdvanceAt
                    // Two-speed smart watchdog:
                    // - Startup (before first frame): fast 4.5s silent-socket or 7.0s zero-progress failover (75-80% faster!)
                    // - Mid-playback: forgiving 7.0s silent-socket or 12.0s zero-progress before reconnect/failover
                    val isStartup = !hasPlayedCurrentStream
                    val silentLimit = if (isStartup) 4_500L else 7_000L
                    val totalLimit = if (isStartup) 7_000L else 12_000L
                    val progressLimit = if (isStartup) 5_500L else 10_000L
                    if (silentNetMs > silentLimit || (totalBufMs > totalLimit && noProgressMs > progressLimit)) {
                        bufferingStartedAt = 0L
                        handleStreamStallOrError(pos, if (isStartup) "Source too slow." else "Stream stalled.", allowReconnect = !isStartup)
                    }
                }
            } else {
                bufferingStartedAt = 0L
                lastBufferedPosMs = bufPos
                lastBufAdvanceAt = now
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
        launchOverlay = findViewById(R.id.launch_overlay)
        launchArt = findViewById(R.id.launch_art)
        imgLaunchLogo = findViewById(R.id.img_launch_logo)
        txtLaunchTitle = findViewById(R.id.txt_launch_title)
        txtLaunchSub = findViewById(R.id.txt_launch_sub)
        txtLaunchStatus = findViewById(R.id.txt_launch_status)
        launchBarSweep = findViewById(R.id.launch_bar_sweep)
        hudControls = findViewById(R.id.hud_controls)
        timeline = findViewById(R.id.timeline)
        txtPosition = findViewById(R.id.txt_position)
        txtRemaining = findViewById(R.id.txt_remaining)
        txtError = findViewById(R.id.txt_error)
        txtTitle = findViewById(R.id.txt_title)
        txtEpisode = findViewById(R.id.txt_episode)
        txtLogo = findViewById(R.id.txt_logo)
        imgLogo = findViewById(R.id.img_logo)
        txtToast = findViewById(R.id.txt_toast)
        btnPlayPause = findViewById(R.id.btn_play_pause)
        btnEpisodes = findViewById(R.id.btn_episodes)
        btnNextEp = findViewById(R.id.btn_next_ep)
        btnSkipIntro = findViewById(R.id.btn_skip_intro)
        btnNextEpPrompt = findViewById(R.id.btn_next_ep_prompt)
        txtNextEpSub = findViewById(R.id.txt_next_ep_sub)
        btnTracks = findViewById(R.id.btn_tracks)
        btnOtherTracks = findViewById(R.id.btn_other_tracks)
        btnSettings = findViewById(R.id.btn_settings)
        rateButtons = mapOf("no" to findViewById(R.id.btn_rate_no), "like" to findViewById(R.id.btn_rate_like), "love" to findViewById(R.id.btn_rate_love))
        sideDrawer = findViewById(R.id.side_drawer)
        sideDrawerList = findViewById(R.id.side_drawer_list)
        txtDrawerTitle = findViewById(R.id.txt_drawer_title)

        launchPicture = null
        hudVisible = false
        hudOverlay.visibility = View.GONE
        launchOverlay.alpha = 1f
        launchOverlay.visibility = View.VISIBLE
        startLaunchShimmer()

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

        matchFrameRateEnabled = payload.optBoolean("matchFrameRate", false)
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
        btnPlayPause.requestFocus()
    }

    private fun startLaunchShimmer() {
        launchBarAnim?.cancel()
        val density = resources.displayMetrics.density
        val startX = -90f * density
        val endX = 224f * density
        launchBarSweep.translationX = startX
        launchBarAnim = ObjectAnimator.ofFloat(launchBarSweep, View.TRANSLATION_X, startX, endX).apply {
            duration = 1150L
            interpolator = AccelerateDecelerateInterpolator()
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            start()
        }
    }

    private fun stopLaunchShimmer() {
        launchBarAnim?.cancel()
        launchBarAnim = null
    }

    private val showSpinner = Runnable {
        if (launchOverlay.visibility != View.VISIBLE) spinner.visibility = View.VISIBLE
    }

    private fun setLoading(loading: Boolean) {
        handler.removeCallbacks(showSpinner)
        if (!loading || launchOverlay.visibility == View.VISIBLE) {
            spinner.visibility = View.GONE
        } else {
            // Only show the center spinner for mid-playback buffering (startup uses the sleek launch shimmer bar)
            handler.postDelayed(showSpinner, 450L)
        }
    }

    private fun showLaunchBackdrop(url: String) {
        if (url.isBlank() || url == backdropUrlLoaded) return
        backdropUrlLoaded = url
        val apiClient = AppHttp.api(this)
        ioExecutor.execute {
            try {
                val bytes = apiClient.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body?.bytes() else null } ?: return@execute
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                opts.inJustDecodeBounds = false
                opts.inSampleSize = (opts.outWidth / 960).coerceAtLeast(1)
                opts.inPreferredConfig = Bitmap.Config.RGB_565
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@execute
                runOnUiThread {
                    if (url != backdropUrlLoaded || launchOverlay.visibility != View.VISIBLE) return@runOnUiThread
                    launchArt.alpha = 0f
                    launchArt.scaleX = 1.04f
                    launchArt.scaleY = 1.04f
                    launchArt.setImageBitmap(bmp)
                    launchArt.animate().alpha(0.52f).scaleX(1f).scaleY(1f).setDuration(420L).start()
                }
            } catch (_: Exception) {}
        }
    }

    private fun fadeOutLaunchArt() {
        if (launchOverlay.visibility != View.VISIBLE) return
        stopLaunchShimmer()
        txtLaunchStatus.visibility = View.GONE
        launchOverlay.animate().alpha(0f).setDuration(140L).withEndAction {
            launchOverlay.visibility = View.GONE
            launchArt.setImageDrawable(null)
            imgLaunchLogo.setImageDrawable(null)
            backdropUrlLoaded = ""
        }.start()
    }

    private fun initExoPlayer(payload: JSONObject) {
        val byteMonitor = object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                if (isNetwork) {
                    val now = System.currentTimeMillis()
                    lastBytesAt = now
                    if (!hasPlayedCurrentStream) {
                        perfRangeCount++
                        Log.i("StremFlixPerf", "range#$perfRangeCount t=${now - loadCandidateStartedAt}ms pos=${dataSpec.position} len=${dataSpec.length} host=${dataSpec.uri.host}")
                    }
                }
            }
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                if (isNetwork && bytesTransferred > 0) {
                    val now = System.currentTimeMillis()
                    lastBytesAt = now
                    if (!perfFirstByteLogged) {
                        perfFirstByteLogged = true
                        Log.i("StremFlixPerf", "firstBytes t=${now - loadCandidateStartedAt}ms bytes=$bytesTransferred")
                    }
                }
            }
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
        }

        val dsFactory = OkHttpDataSource.Factory(okClient).apply {
            setTransferListener(byteMonitor)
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

        // With android:largeHeap="true", 96MB holds ~45-60s of high-quality 4K/1080p video without GC thrashing.
        // Fast 500ms initial start while keeping a deep 25s-60s forward buffer and 4.5s rebuffer cushion.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(25_000, 60_000, 500, 4_500)
            .setTargetBufferBytes(96 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .forceEnableMediaCodecAsynchronousQueueing()

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(DefaultMediaSourceFactory(FastStartDataSource.Factory(dsFactory))
                .setSubtitleParserFactory(AssDrawings.parserFactory())
                .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
                override fun getMinimumLoadableRetryCount(dataType: Int): Int =
                    if (hasPlayedCurrentStream) 3 else 1

                override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                    val err = info.exception
                    // Fatal container/codec parse error (e.g. ContentCompAlgo unsupported) or HTTP 4xx/5xx -> ZERO retries, fail over IMMEDIATELY!
                    if (err is ParserException) return C.TIME_UNSET
                    if (err is HttpDataSource.InvalidResponseCodeException && err.responseCode >= 400) {
                        val isText = info.mediaLoadData.trackType == C.TRACK_TYPE_TEXT
                        // Retry ONCE immediately ONLY if a stale pre-resolved CDN redirect was dropped
                        if (!isText && info.errorCount == 1 && StreamLinks.forget(streamUrl)) return 0L
                        return C.TIME_UNSET
                    }
                    val isText = info.mediaLoadData.trackType == C.TRACK_TYPE_TEXT
                    if (!isText && info.errorCount == 1 && StreamLinks.forget(streamUrl)) return 0L
                    if (!hasPlayedCurrentStream) {
                        return if (info.errorCount <= 1) 250L else C.TIME_UNSET
                    }
                    return (info.errorCount * 400L).coerceAtMost(1_200L)
                }
            }))
            .build()

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onBandwidthEstimate(t: AnalyticsListener.EventTime, loadMs: Int, bytes: Long, bitrate: Long) { bandwidthKbps = bitrate / 1000 }
        })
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
                    handler.removeCallbacks(backupPrewarmRunnable)
                    if (!hasPlayedCurrentStream && loadCandidateStartedAt > 0L) {
                        Log.i("StremFlixBuf", "TTFF=${System.currentTimeMillis() - loadCandidateStartedAt}ms idx=$currentStreamIdx net=${bandwidthKbps}kbps")
                    }
                    hasPlayedCurrentStream = true
                    applyNightModeAudioFx()
                    scheduleMkvChaptersFetch()
                    // Safety fallback in case a stream has no video frames; normal video reveals on onRenderedFirstFrame()
                    handler.postDelayed({ fadeOutLaunchArt() }, 350L)
                }
                if (state == Player.STATE_ENDED && !onPlaceholder) {
                    if (sleepMode == 5) {
                        showToast("Sleep Timer: End of episode reached")
                        finishWithResult()
                    } else if (hasNextEpisode && autoNextEnabled) {
                        handleNextEpisodeAdvance()
                    }
                }
            }

            override fun onRenderedFirstFrame() {
                // Reveal the video on the EXACT millisecond frame #1 is drawn — zero black flash between artwork and video!
                fadeOutLaunchArt()
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (subsEnabled && !manualSubTrackChosen && !tracks.isEmpty) {
                    autoSelectBestEnglishSubtitle(tracks)
                }
                updateTracksLabel()
                if (addonSubsPending && !tracks.isEmpty) maybeLoadAddonSubs()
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
                val isFatalFormat = error.errorCode in 3000..4999 || error.cause is ParserException
                if (!handleStreamStallOrError(exo.currentPosition.coerceAtLeast(0L), "Switching source…", allowReconnect = !isFatalFormat)) {
                    fadeOutLaunchArt()
                    showError("Playback error (${error.errorCodeName}). Open ⚙ Settings → External Player.")
                }
            }
        })

        player = exo
        playerView.player = exo
        handler.post(tickRunnable)
    }

    private fun loadEpisodePayload(payload: JSONObject, startSec: Long) {
        if (saveProgress()) MainActivity.syncSavedProgress() // the episode being left
        itemId = payload.optString("id", "")
        itemType = payload.optString("type", "movie")
        season = payload.optInt("season", 0)
        episode = payload.optInt("episode", 0)
        streamUrl = payload.optString("url", "")
        autoNextEnabled = payload.optBoolean("autoNext", true)
        val nextObj = payload.optJSONObject("nextEpisode")
        hasNextEpisode = nextObj != null
        nextEpSeason = nextObj?.optInt("s", 0) ?: 0
        nextEpNumber = nextObj?.optInt("ep", 0) ?: 0
        nextEpSubLabel = if (nextObj != null) {
            val epCode = "S${nextEpSeason}:E${nextEpNumber}"
            val epName = nextObj.optString("name", "").trim()
            if (epName.isNotEmpty() && !epName.equals("Episode $nextEpNumber", ignoreCase = true)) "$epCode · $epName" else epCode
        } else ""
        nextEpPromptDismissed = false
        skipIntroDismissed = false
        activeIntroEndMs = -1L
        outroCandidates.clear()
        introCandidates.clear()
        mkvChapters = emptyList()
        mkvChaptersScheduledForUrl = ""
        outroLoggedSource = ""
        parseOutroCandidatesInto(payload.optJSONArray("outroCandidates"))
        hideSkipIntroPrompt(animate = false)
        hideNextEpPrompt(animate = false)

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

        rawSubTracks.clear()
        subtitleConfigs.clear()
        localAddonSubConfig = null
        addonSubFetching = false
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
        val epLabel = payload.optString("episodeLabel")
        txtTitle.text = name
        txtEpisode.text = epLabel
        txtLaunchTitle.text = name
        if (epLabel.isNotBlank()) {
            txtLaunchSub.text = epLabel
            txtLaunchSub.visibility = View.VISIBLE
        } else {
            txtLaunchSub.visibility = View.GONE
        }
        txtLaunchStatus.visibility = View.GONE
        showLaunchBackdrop(payload.optString("backdrop"))
        rating = payload.optString("rating")
        showRating()
        showLogo(payload.optString("logo"), name)
        btnNextEp.visibility = if (hasNextEpisode) View.VISIBLE else View.GONE
        btnEpisodes.visibility = if (seasonEpisodes.size > 1) View.VISIBLE else View.GONE
        closeDrawer()
        loadStreamCandidate(0, if (startSec > 3L) startSec * 1000L else 0L)
    }

    private fun loadStreamCandidate(index: Int, seekMs: Long, overrideSubs: List<MediaItem.SubtitleConfiguration>? = null, isReconnect: Boolean = false) {
        val exo = player ?: return
        val cand = backupStreams.getOrNull(index) ?: return
        currentStreamIdx = index
        streamUrl = cand.url
        streamStartMs = seekMs
        onPlaceholder = false
        bufferingStartedAt = 0L
        lastBufferedPosMs = -1L
        lastBufAdvanceAt = System.currentTimeMillis()
        lastBytesAt = System.currentTimeMillis()
        if (!isReconnect) {
            hasPlayedCurrentStream = false
            loadCandidateStartedAt = System.currentTimeMillis()
            perfRangeCount = 0
            perfFirstByteLogged = false
            reconnectTriedForCurrent = false
        }
        txtError.visibility = View.GONE
        setLoading(true)

        if (overrideSubs == null && !isReconnect) {
            subsEnabled = !userToggledSubsOff
            manualSubTrackChosen = false
        }
        updateTracksLabel()
        val paramsBuilder = trackSelector.buildUponParameters()
            .setPreferredAudioLanguage(cand.preferAudioLang)
            .setPreferredTextLanguage("en")
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subsEnabled)
        if (!isReconnect) {
            paramsBuilder.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            paramsBuilder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
        }
        trackSelector.setParameters(paramsBuilder)

        // Always ensure FastStart (512KB head + 2.5MB Cues on 1 warm socket) runs for EVERY candidate, including fast failovers!
        if (!isReconnect) StreamLinks.prepare(cand.url, okClient)

        // Never attach raw remote HTTP subtitle URLs directly to MergingMediaSource (slow/failing subtitle hosts stall the whole video).
        // Only attach verified local file:// subtitles when explicitly passed (embedded MKV/MP4 subs always work natively with zero network overhead).
        val mediaBuilder = MediaItem.Builder().setUri(Uri.parse(cand.url))
        if (!overrideSubs.isNullOrEmpty()) mediaBuilder.setSubtitleConfigurations(overrideSubs)
        val load = ++loadSeq
        val begin = { startMs: Long ->
            exo.setMediaItem(mediaBuilder.build())
            if (startMs > 0L) exo.seekTo(startMs)
            exo.setPlaybackSpeed(speedOptions[speedIdx])
            exo.prepare()
            exo.playWhenReady = true
        }
        // Resume from the keyframe just before. From the exact second, everything since that keyframe (up to ~10s of
        // video) has to be downloaded and decoded before the first picture
        val startMs = if (isReconnect || seekMs <= 0L) seekMs else StreamLinks.keyframeBefore(cand.url, seekMs, waitMs = 0L)
        if (startMs != null) begin(startMs)
        else {
            // The seek index is still on its way. The player could not start without it either
            exo.stop()
            exo.setMediaItem(mediaBuilder.build())
            exo.seekTo(seekMs) // so leaving now still knows the position
            setLoading(true)
            thread {
                val found = StreamLinks.keyframeBefore(cand.url, seekMs, waitMs = 4_500L) // as long as the startup watchdog
                runOnUiThread {
                    if (load != loadSeq || isFinishing || isDestroyed) return@runOnUiThread
                    if (found != null || !tryNextStream(seekMs, "Source too slow.")) begin(found ?: seekMs)
                }
            }
        }
        if (!isReconnect) {
            mkvChapters = emptyList()
            mkvChaptersScheduledForUrl = ""
            handler.removeCallbacks(backupPrewarmRunnable)
            if (backupStreams.size > 1) {
                // If this stream doesn't start within 1.0s, silently pre-warm the next backup so failover is near-instant!
                handler.postDelayed(backupPrewarmRunnable, 1_000L)
            }
        }
    }

    /** Defer MKV chapter Range fetch until 10s after playback starts so it never competes with first-frame startup. */
    private fun scheduleMkvChaptersFetch() {
        val targetUrl = streamUrl
        if (targetUrl.isBlank() || mkvChaptersScheduledForUrl == targetUrl) return
        mkvChaptersScheduledForUrl = targetUrl
        val targetItem = itemId
        val targetS = season
        val targetE = episode
        handler.postDelayed({
            if (isFinishing || isDestroyed || itemId != targetItem || season != targetS || episode != targetE || streamUrl != targetUrl) return@postDelayed
            ioExecutor.execute {
                val resolved = StreamLinks.resolve(targetUrl)
                val chapters = MkvChapters.fetchFromUrl(resolved, okClient)
                if (chapters.isNotEmpty()) {
                    runOnUiThread {
                        if (itemId == targetItem && season == targetS && episode == targetE && streamUrl == targetUrl) {
                            mkvChapters = chapters
                            outroLoggedSource = ""
                        }
                    }
                }
            }
        }, 10_000L)
    }

    /** If a stream that was already playing drops mid-movie, reconnect once in place before switching streams. */
    private fun handleStreamStallOrError(posMs: Long, why: String, allowReconnect: Boolean = true): Boolean {
        if (allowReconnect && hasPlayedCurrentStream && !reconnectTriedForCurrent && currentStreamIdx in backupStreams.indices) {
            reconnectTriedForCurrent = true
            StreamLinks.forget(streamUrl)
            showToast("Reconnecting stream…")
            loadStreamCandidate(currentStreamIdx, posMs, localAddonSubConfig?.let { listOf(it) }, isReconnect = true)
            return true
        }
        return tryNextStream(posMs, why)
    }

    /** Moves on to the next stream that has not failed yet. False when there is none left. */
    private fun tryNextStream(startMs: Long, why: String): Boolean {
        handler.removeCallbacks(backupPrewarmRunnable)
        deadStreams += currentStreamIdx
        val next = (1 until backupStreams.size).map { (currentStreamIdx + it) % backupStreams.size }.firstOrNull { it !in deadStreams } ?: return false
        val msg = "Trying backup source ${next + 1} of ${backupStreams.size}…"
        Log.i("StremFlixPerf", "failover from=$currentStreamIdx to=$next why=$why")
        if (launchOverlay.visibility == View.VISIBLE) {
            txtLaunchStatus.text = msg
            txtLaunchStatus.visibility = View.VISIBLE
        } else {
            showToast(msg)
        }
        loadStreamCandidate(next, startMs)
        // Immediately pre-warm the stream AFTER next in parallel so even double-failover stays sub-second!
        prewarmNextBackupStream()
        return true
    }

    private fun showError(message: String) {
        setLoading(false)
        txtToast.visibility = View.GONE // "Trying 2 of 2…" is no longer true
        txtError.text = message
        txtError.visibility = View.VISIBLE
        showHud(autoHide = false)
    }

    private fun showLogo(url: String, name: String) {
        txtLogo.text = name
        txtLaunchTitle.text = name
        if (url == logoUrl) return // next episode of the same show
        logoUrl = url
        imgLogo.setImageDrawable(null)
        txtLogo.visibility = View.VISIBLE
        imgLaunchLogo.setImageDrawable(null)
        imgLaunchLogo.visibility = View.GONE
        txtLaunchTitle.visibility = View.VISIBLE
        if (url.isBlank()) return
        val apiClient = AppHttp.api(this)
        ioExecutor.execute {
            try {
                val bytes = apiClient.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body?.bytes() else null } ?: return@execute
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                opts.inJustDecodeBounds = false
                opts.inSampleSize = (opts.outWidth / 440).coerceAtLeast(1)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@execute
                runOnUiThread {
                    if (url != logoUrl) return@runOnUiThread
                    imgLogo.setImageBitmap(bmp)
                    txtLogo.visibility = View.GONE
                    if (launchOverlay.visibility == View.VISIBLE) {
                        imgLaunchLogo.setImageBitmap(bmp)
                        imgLaunchLogo.visibility = View.VISIBLE
                        txtLaunchTitle.visibility = View.GONE
                    }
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
        hideNextEpPrompt(animate = false)
        drawerOpener = opener
        txtDrawerTitle.text = title
        sideDrawerList.removeAllViews()
        sideDrawer.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
    }

    private fun isForcedOrSignsOnly(f: Format): Boolean {
        val lbl = f.label?.trim().orEmpty()
        if (lbl.contains("full", ignoreCase = true) || lbl.contains("dialogue", ignoreCase = true)) return false
        if ((f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) return true
        return Regex("""\b(signs?|songs?|forced|typeset)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lbl)
    }

    private fun isEnglishLang(lang: String?): Boolean {
        val l = lang?.trim()?.lowercase(Locale.ENGLISH).orEmpty()
        return l == "en" || l == "eng" || l.startsWith("en-") || l.startsWith("en_")
    }

    /**
     * Anime dual-audio MKVs almost always put "English [Signs & Songs]" (FORCED/DEFAULT) as track #1
     * and "English [Full Subtitles]" as track #2. DefaultTrackSelector picks track #1, leaving spoken
     * dialogue unsubtitled. This always prefers a full English dialogue track over Signs/Forced tracks.
     */
    private fun autoSelectBestEnglishSubtitle(tracks: Tracks) {
        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
        if (textGroups.isEmpty()) return

        val summary = textGroups.mapIndexed { idx, g ->
            val f = g.getTrackFormat(0)
            "#$idx[lang=${f.language} lbl=${f.label} forced=${isForcedOrSignsOnly(f)} sel=${g.isSelected}]"
        }.joinToString(" ")
        Log.i("StremFlixSub", "textTracks: $summary")

        fun scoreGroup(g: Tracks.Group): Int {
            val f = g.getTrackFormat(0)
            val eng = isEnglishLang(f.language)
            val und = f.language.isNullOrBlank() || f.language.equals("und", ignoreCase = true)
            val lbl = f.label?.trim().orEmpty()
            val forcedSigns = isForcedOrSignsOnly(f)
            return when {
                eng && !forcedSigns -> {
                    var s = 100
                    if (Regex("""\b(full|dialogue|sdh|cc|closed|addon)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lbl)) s += 25
                    if (Regex("""\b(generated|auto|dubtitle)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lbl)) s -= 20
                    if (lbl.contains("addon", ignoreCase = true)) s += 10
                    s
                }
                und && !forcedSigns -> 45
                eng && forcedSigns -> 15
                else -> 5
            }
        }

        val best = textGroups.maxByOrNull { scoreGroup(it) } ?: return
        val bestScore = scoreGroup(best)
        if (bestScore < 15) return
        if (!best.isSelected) {
            Log.i("StremFlixSub", "autoSelect -> ${subtitleLabel(best.getTrackFormat(0), 1)} (score=$bestScore)")
            trackSelector.setParameters(
                trackSelector.buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(best.mediaTrackGroup, (0 until best.length).toList()))
            )
        }
    }

    private fun setSubtitles(on: Boolean) {
        subsEnabled = on
        userToggledSubsOff = !on
        trackSelector.setParameters(trackSelector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !on))
        if (on && !manualSubTrackChosen) {
            player?.currentTracks?.let { if (!it.isEmpty) autoSelectBestEnglishSubtitle(it) }
        }
        updateTracksLabel()
        if (on) maybeLoadAddonSubs()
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

    private fun textTracks(): List<Tracks.Group> =
        player?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }.orEmpty()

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
        val subOffRow = addDrawerRow(if (!subsEnabled) "✓  Off" else "Off", highlighted = !subsEnabled) {
            setSubtitles(false)
            closeDrawer()
            showToast("Subtitles OFF")
            scheduleHideHud()
        }
        val embeddedSubs = textTracks()
        if (embeddedSubs.isNotEmpty()) {
            embeddedSubs.forEachIndexed { i, group ->
                val label = subtitleLabel(group.getTrackFormat(0), i + 1)
                val isSel = subsEnabled && group.isSelected
                addDrawerRow(if (isSel) "✓  $label" else label, highlighted = isSel) {
                    subsEnabled = true
                    userToggledSubsOff = false
                    manualSubTrackChosen = true
                    trackSelector.setParameters(
                        trackSelector.buildUponParameters()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, (0 until group.length).toList()))
                    )
                    updateTracksLabel()
                    closeDrawer()
                    showToast("Subtitles: $label")
                    scheduleHideHud()
                }
            }
        } else {
            val isOn = subsEnabled
            addDrawerRow(if (isOn) "✓  English (Addon)" else "English (Addon)", highlighted = isOn) {
                setSubtitles(true)
                closeDrawer()
                showToast("Subtitles ON")
                scheduleHideHud()
            }
        }
        (current ?: subOffRow).requestFocus()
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
        rows += addDrawerRow("Sleep Timer: ${sleepTimerLabel()}") {
            cycleSleepTimer()
            openSettingsDrawer(9)
        }
        if (mkvChapters.size >= 2) {
            rows += addDrawerRow("Chapters (${mkvChapters.size})") {
                openChaptersDrawer()
            }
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

    private fun sleepTimerLabel(): String = when (sleepMode) {
        1, 2, 3, 4 -> {
            val leftMin = ((sleepTriggerAtMs - System.currentTimeMillis()).coerceAtLeast(0L) / 60_000L) + 1L
            "${leftMin}m left"
        }
        5 -> "End of Episode"
        else -> "Off"
    }

    private fun cycleSleepTimer() {
        sleepMode = (sleepMode + 1) % 6
        sleepWarned = false
        val mins = when (sleepMode) { 1 -> 15; 2 -> 30; 3 -> 45; 4 -> 60; else -> 0 }
        sleepTriggerAtMs = if (mins > 0) System.currentTimeMillis() + mins * 60_000L else 0L
        val msg = when (sleepMode) {
            0 -> "Sleep Timer OFF"
            5 -> "Sleep Timer: Stop at end of episode"
            else -> "Sleep Timer: Pause in ${mins} min"
        }
        showToast(msg)
    }

    private fun checkSleepTimer() {
        if (sleepMode !in 1..4 || sleepTriggerAtMs <= 0L) return
        val remMs = sleepTriggerAtMs - System.currentTimeMillis()
        if (remMs <= 30_000L && remMs > 0L && !sleepWarned) {
            sleepWarned = true
            showToast("Sleep Timer: Pausing in 30s")
        } else if (remMs <= 0L) {
            sleepMode = 0
            sleepTriggerAtMs = 0L
            player?.pause()
            showToast("Sleep Timer ended — Goodnight")
            handler.postDelayed({ if (!isFinishing && !isDestroyed) finishWithResult() }, 1800L)
        }
    }

    private fun openChaptersDrawer() {
        if (mkvChapters.isEmpty()) return
        openDrawer("Chapters", btnSettings)
        val curPos = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
        val sorted = mkvChapters.sortedBy { it.timeMs }
        val activeIdx = sorted.indexOfLast { it.timeMs <= curPos + 2_000L }.coerceAtLeast(0)
        var focusBtn: Button? = null
        sorted.forEachIndexed { idx, ch ->
            val isCur = idx == activeIdx
            val label = "${fmtSec(ch.timeMs / 1000L)}  ·  ${ch.title.ifBlank { "Chapter ${idx + 1}" }}"
            val b = addDrawerRow(if (isCur) "✓  $label" else label, highlighted = isCur) {
                player?.seekTo(ch.timeMs)
                closeDrawer()
                showToast("Jumped to ${ch.title.ifBlank { "Chapter ${idx + 1}" }}")
                scheduleHideHud()
            }
            if (isCur) focusBtn = b
        }
        (focusBtn ?: sideDrawerList.getChildAt(0))?.requestFocus()
    }

    private fun parseOutroCandidatesInto(arr: JSONArray?) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val start = o.optDouble("startSec", -1.0)
            val end = o.optDouble("endSec", -1.0)
            val kind = o.optString("kind", "outro")
            if (kind == "intro") {
                if (start >= 0.0 && end > start + 12.0) {
                    introCandidates.add(
                        OutroCandidate(
                            startSec = start,
                            endSec = end,
                            refDurSec = o.optDouble("refDurSec", -1.0),
                            source = o.optString("source", "db")
                        )
                    )
                }
            } else if (start > 60.0) {
                outroCandidates.add(
                    OutroCandidate(
                        startSec = start,
                        endSec = end,
                        refDurSec = o.optDouble("refDurSec", -1.0),
                        source = o.optString("source", "db")
                    )
                )
            }
        }
    }

    private fun resolveIntroRangeMs(durMs: Long): Pair<Long, Long>? {
        if (durMs < 180_000L) return null
        // Tier 1: Embedded MKV Chapter ("Opening" / "OP" / "Intro") — frame-exact for this file
        MkvChapters.findIntroRangeMs(mkvChapters, durMs)?.let { return it }
        // Tier 2: IntroDB / AniSkip opening interval
        val cand = introCandidates.firstOrNull() ?: return null
        val sMs = (cand.startSec * 1000.0).toLong()
        val eMs = (cand.endSec * 1000.0).toLong()
        if (sMs in 0L..(durMs * 45L / 100L) && (eMs - sMs) in 12_000L..210_000L) return sMs to eMs
        return null
    }

    private fun updateSkipIntroPrompt(posMs: Long, durMs: Long, state: Int) {
        val range = resolveIntroRangeMs(durMs)
        if (range == null || posMs <= 0L) {
            if (skipIntroVisible) hideSkipIntroPrompt(animate = false)
            return
        }
        val (startMs, endMs) = range
        activeIntroEndMs = endMs
        if (posMs < startMs - 4_000L || posMs >= endMs - 1_500L) {
            if (posMs < startMs - 4_000L) skipIntroDismissed = false
            if (skipIntroVisible) hideSkipIntroPrompt(animate = true)
            return
        }
        val shouldShow = posMs >= startMs &&
            posMs < endMs - 2_000L &&
            !skipIntroDismissed &&
            !nextEpPromptVisible &&
            !hudVisible &&
            sideDrawer.visibility != View.VISIBLE &&
            !isScrubbing &&
            state == Player.STATE_READY
        if (shouldShow && !skipIntroVisible) showSkipIntroPrompt()
        else if (!shouldShow && skipIntroVisible) hideSkipIntroPrompt(animate = false)
    }

    private fun showSkipIntroPrompt() {
        skipIntroVisible = true
        btnSkipIntro.animate().cancel()
        btnSkipIntro.alpha = 0f
        btnSkipIntro.translationX = 48f
        btnSkipIntro.visibility = View.VISIBLE
        btnSkipIntro.requestFocus()
        btnSkipIntro.animate().alpha(1f).translationX(0f).setDuration(220L).start()
    }

    private fun hideSkipIntroPrompt(animate: Boolean) {
        skipIntroVisible = false
        btnSkipIntro.animate().cancel()
        if (btnSkipIntro.visibility != View.VISIBLE) return
        if (!animate) {
            btnSkipIntro.visibility = View.GONE
            return
        }
        btnSkipIntro.animate().alpha(0f).translationX(32f).setDuration(150L).withEndAction {
            if (!skipIntroVisible) btnSkipIntro.visibility = View.GONE
        }.start()
    }

    /**
     * Resolves the most accurate outro start position for this exact video file:
     * 1) Embedded MKV Chapter ("Ending" / "ED" / "Outro" / "Credits") — frame-exact for this specific file.
     * 2) AniSkip / IntroDB timestamp — picks the candidate closest to actual duration and end-aligns if release cuts differ by 2-45s.
     * 3) Smart fallback (last 125s for anime/short episodes <=35m, last 100s for standard TV).
     */
    private fun resolveOutroTriggerMs(durMs: Long): Pair<Long, String> {
        val minMs = durMs * 60L / 100L
        val maxMs = durMs - 8_000L

        // Tier 1: Embedded MKV Chapter (exact for THIS exact file, zero bumper offset!) — appear 5s before outro starts
        val mkvMs = MkvChapters.findOutroStartMs(mkvChapters, durMs)
        if (mkvMs in minMs..maxMs) return Pair((mkvMs - 5_000L).coerceAtLeast(minMs), "mkv_chapter")

        // Tier 2: AniSkip / IntroDB with release-length alignment — appear 5s before outro starts
        if (outroCandidates.isNotEmpty()) {
            val durSec = durMs / 1000.0
            val best = outroCandidates.minByOrNull { c ->
                val ref = when {
                    c.refDurSec > 120.0 -> c.refDurSec
                    c.endSec > c.startSec -> c.endSec
                    else -> durSec
                }
                kotlin.math.abs(ref - durSec)
            }
            if (best != null) {
                var startSec = best.startSec
                // If AniSkip/IntroDB knows the reference episode length and our file differs by 2-45s (e.g. missing/extra Crunchyroll or TV bumper),
                // anchor from the end so the button appears right when the outro starts instead of 10-15s late!
                if (best.refDurSec > 120.0) {
                    val diff = durSec - best.refDurSec
                    if (kotlin.math.abs(diff) in 2.0..45.0) {
                        val endAligned = durSec - (best.refDurSec - best.startSec)
                        if (endAligned in (durSec * 0.60)..(durSec - 8.0)) startSec = endAligned
                    }
                }
                val ms = (startSec * 1000.0).toLong()
                if (ms in minMs..maxMs) return Pair((ms - 5_000L).coerceAtLeast(minMs), best.source)
            }
        }

        // Tier 3: Smart duration fallback
        val fallbackRemainingMs = if (durMs <= 35L * 60_000L) 125_000L else 100_000L
        return Pair((durMs - fallbackRemainingMs).coerceAtLeast(durMs * 70L / 100L), "fallback")
    }

    private fun updateNextEpPrompt(posMs: Long, durMs: Long, state: Int) {
        if (!hasNextEpisode || durMs < 180_000L || posMs <= 0L) {
            if (nextEpPromptVisible) hideNextEpPrompt(animate = false)
            return
        }
        val (triggerPosMs, source) = resolveOutroTriggerMs(durMs)
        if (source != outroLoggedSource) {
            outroLoggedSource = source
            Log.i("StremFlixOutro", "trigger=${triggerPosMs / 1000}s/${durMs / 1000}s (rem=${(durMs - triggerPosMs) / 1000}s) src=$source chapters=${mkvChapters.size} db=${outroCandidates.size}")
        }
        if (posMs < triggerPosMs - 15_000L) {
            nextEpPromptDismissed = false
            if (nextEpPromptVisible) hideNextEpPrompt(animate = true)
            return
        }
        val shouldShow = posMs >= triggerPosMs &&
            !nextEpPromptDismissed &&
            !hudVisible &&
            sideDrawer.visibility != View.VISIBLE &&
            !isScrubbing &&
            state == Player.STATE_READY
        if (shouldShow && !nextEpPromptVisible) showNextEpPrompt()
        else if (!shouldShow && nextEpPromptVisible) hideNextEpPrompt(animate = false)
    }

    fun onAsyncOutroCandidates(targetItemId: String, targetSeason: Int, targetEpisode: Int, candidatesJson: String) {
        runOnUiThread {
            if (targetItemId == itemId && targetSeason == season && targetEpisode == episode) {
                try {
                    outroCandidates.clear()
                    introCandidates.clear()
                    parseOutroCandidatesInto(JSONArray(candidatesJson))
                    outroLoggedSource = ""
                } catch (_: Exception) {}
            }
        }
    }

    private fun showNextEpPrompt() {
        nextEpPromptVisible = true
        if (nextEpSubLabel.isNotBlank()) {
            txtNextEpSub.text = nextEpSubLabel
            txtNextEpSub.visibility = View.VISIBLE
        } else {
            txtNextEpSub.visibility = View.GONE
        }
        btnNextEpPrompt.animate().cancel()
        btnNextEpPrompt.alpha = 0f
        btnNextEpPrompt.translationX = 48f
        btnNextEpPrompt.visibility = View.VISIBLE
        btnNextEpPrompt.requestFocus()
        btnNextEpPrompt.animate().alpha(1f).translationX(0f).setDuration(220L).start()
    }

    private fun hideNextEpPrompt(animate: Boolean) {
        nextEpPromptVisible = false
        btnNextEpPrompt.animate().cancel()
        if (btnNextEpPrompt.visibility != View.VISIBLE) return
        if (!animate) {
            btnNextEpPrompt.visibility = View.GONE
            return
        }
        btnNextEpPrompt.animate().alpha(0f).translationX(32f).setDuration(150L).withEndAction {
            if (!nextEpPromptVisible) btnNextEpPrompt.visibility = View.GONE
        }.start()
    }

    private fun handleNextEpisodeAdvance() {
        hideNextEpPrompt(animate = false)
        val pre = prefetchedNextPayload
        if (!pre.isNullOrBlank()) {
            prefetchedNextPayload = null
            try {
                val nextObj = JSONObject(pre)
                showToast("Playing ${nextObj.optString("title", "")}")
                loadEpisodePayload(nextObj, 0L)
                if (nextEpSeason > 0 && nextEpNumber > 0) {
                    handler.postDelayed({ MainActivity.requestNextEpisodePrefetch(itemId, nextEpSeason, nextEpNumber) }, 3500L)
                }
                return
            } catch (_: Exception) {}
        }
        if (nextEpSeason > 0 && nextEpNumber > 0) {
            setLoading(true)
            showToast("Loading S$nextEpSeason:E$nextEpNumber…")
            MainActivity.requestEpisodeResolveFromPlayer(itemId, nextEpSeason, nextEpNumber)
            return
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
        btnTracks.setOnClickListener {
            setSubtitles(!subsEnabled)
            showToast(if (subsEnabled) "Subtitles ON" else "Subtitles OFF")
            showHud()
        }
        btnOtherTracks.setOnClickListener { openAudioDrawer(btnOtherTracks) }
        btnSettings.setOnClickListener { openSettingsDrawer(0) }
        btnEpisodes.setOnClickListener { openEpisodesDrawer() }
        btnNextEp.setOnClickListener { handleNextEpisodeAdvance() }
        btnNextEpPrompt.setOnClickListener { handleNextEpisodeAdvance() }
        btnSkipIntro.setOnClickListener {
            val target = activeIntroEndMs
            hideSkipIntroPrompt(animate = false)
            skipIntroDismissed = true
            if (target > 0L) {
                player?.seekTo(target)
                showToast("Skipped Intro")
            }
        }
    }

    private fun showPosition(posMs: Long, durMs: Long) {
        timeline.max = (durMs / 1000L).toInt()
        timeline.progress = (posMs / 1000L).toInt()
        txtPosition.text = fmtSec(posMs / 1000L)
        val remMs = (durMs - posMs).coerceAtLeast(0L)
        val speed = speedOptions[speedIdx].coerceAtLeast(0.5f)
        val realRemMs = (remMs / speed).toLong()
        val endStr = endTimeFormat.format(Date(System.currentTimeMillis() + realRemMs))
        txtRemaining.text = "-${fmtSec(remMs / 1000L)}  ·  Ends $endStr"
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
                    if (skipIntroVisible) {
                        skipIntroDismissed = true
                        hideSkipIntroPrompt(animate = true)
                        return true
                    }
                    if (nextEpPromptVisible) {
                        nextEpPromptDismissed = true
                        hideNextEpPrompt(animate = true)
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
                    if (skipIntroVisible && !hudVisible && sideDrawer.visibility != View.VISIBLE) {
                        btnSkipIntro.performClick()
                        return true
                    }
                    if (nextEpPromptVisible && !hudVisible && sideDrawer.visibility != View.VISIBLE) {
                        btnNextEpPrompt.performClick()
                        return true
                    }
                    if (!hudVisible && sideDrawer.visibility != View.VISIBLE) {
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
                }
                maybeLoadAddonSubs()
            } catch (_: Exception) {}
        }
    }

    /** Fetch a local English addon subtitle if the video has NO full English dialogue subtitle track (e.g. none, foreign-only, or Signs & Songs forced-only). */
    private fun maybeLoadAddonSubs() {
        val p = player ?: return
        if (p.currentTracks.isEmpty) { addonSubsPending = true; return } // the video's own tracks aren't read yet
        addonSubsPending = false
        val hasFullEngEmbedded = p.currentTracks.groups.any { g ->
            g.type == C.TRACK_TYPE_TEXT && g.isSupported && (0 until g.length).any { idx ->
                val f = g.getTrackFormat(idx)
                (isEnglishLang(f.language) || f.language.isNullOrBlank() || f.language.equals("und", ignoreCase = true)) && !isForcedOrSignsOnly(f)
            }
        }
        if (!subsEnabled || hasFullEngEmbedded || rawSubTracks.isEmpty() || addonSubFetching) return

        // If already downloaded locally for this episode, attach immediately with zero network I/O
        localAddonSubConfig?.let { cfg ->
            loadStreamCandidate(currentStreamIdx, p.currentPosition.coerceAtLeast(0L), listOf(cfg), isReconnect = true)
            return
        }

        // Download the first working English subtitle to cacheDir with a strict short timeout so MergingMediaSource NEVER blocks on remote HTTP
        val targetItem = itemId
        val candidates = rawSubTracks.sortedByDescending { it.lang.startsWith("en", ignoreCase = true) }.take(4)
        addonSubFetching = true
        val subClient = AppHttp.api(this).newBuilder().callTimeout(7, TimeUnit.SECONDS).build()
        ioExecutor.execute {
            var downloaded: MediaItem.SubtitleConfiguration? = null
            for (cand in candidates) {
                try {
                    val req = Request.Builder().url(cand.url).header("User-Agent", "StremFlix-Firestick/1.0").build()
                    subClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val body = resp.body?.string()?.trim() ?: return@use
                        // Reject HTML error pages / empty payloads that would crash or stall subtitle parsing
                        if (body.length < 24 || body.startsWith("<!DOCTYPE", true) || body.startsWith("<html", true)) return@use
                        val isVtt = cand.url.contains(".vtt", ignoreCase = true) || body.startsWith("WEBVTT")
                        val ext = if (isVtt) "vtt" else "srt"
                        val outFile = File(cacheDir, "addon_sub_active.$ext")
                        outFile.writeText(body)
                        cachedSubRawText = body
                        cachedSubIsVtt = isVtt
                        downloaded = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(outFile))
                            .setMimeType(if (isVtt) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
                            .setLanguage("en")
                            .setLabel("English (Full · Addon)")
                            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                            .build()
                    }
                    if (downloaded != null) break
                } catch (_: Exception) {}
            }
            runOnUiThread {
                addonSubFetching = false
                if (targetItem != itemId || downloaded == null) return@runOnUiThread
                localAddonSubConfig = downloaded
                val cur = player ?: return@runOnUiThread
                val stillNeedsFullEng = cur.currentTracks.groups.none { g ->
                    g.type == C.TRACK_TYPE_TEXT && g.isSupported && (0 until g.length).any { idx ->
                        val f = g.getTrackFormat(idx)
                        (isEnglishLang(f.language) || f.language.isNullOrBlank() || f.language.equals("und", ignoreCase = true)) && !isForcedOrSignsOnly(f)
                    }
                }
                if (subsEnabled && stillNeedsFullEng) {
                    manualSubTrackChosen = false
                    loadStreamCandidate(currentStreamIdx, cur.currentPosition.coerceAtLeast(0L), listOf(downloaded!!), isReconnect = true)
                }
            }
        }
    }

    private fun showToast(msg: String) {
        txtToast.text = msg
        txtToast.visibility = View.VISIBLE
        handler.removeCallbacks(hideToastRunnable)
        handler.postDelayed(hideToastRunnable, 3000L)
    }

    private fun hideHud() {
        hudVisible = false
        hudOverlay.animate().alpha(0f).setDuration(160L).withEndAction {
            if (!hudVisible) hudOverlay.visibility = View.GONE
        }.start()
    }

    private fun showHud(autoHide: Boolean = true) {
        hideNextEpPrompt(animate = false)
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

    /** False if there was nothing worth saving. */
    private fun saveProgress(): Boolean {
        val info = resumeInfo ?: return false
        val p = player ?: return false
        val posSec = p.currentPosition / 1000L
        val durSec = p.duration.coerceAtLeast(0L) / 1000L
        // After finish() the page owns the position and has cleared this one
        if (progressHandedOver || onPlaceholder || durSec <= 30L || posSec <= 10L) return false
        progressSavedAt = System.currentTimeMillis()
        val pending = JSONObject()
            .put("profileId", info.optString("profileId")).put("item", info.optJSONObject("item"))
            .put("id", itemId).put("season", season).put("episode", episode)
            .put("posSec", posSec).put("durSec", durSec).put("at", progressSavedAt)
        progressPrefs(this).edit().putString("pending", pending.toString()).apply()
        return true
    }

    override fun onPause() {
        // Leaving with Home or turning the TV off may never come back here, so other devices hear about it now
        if (saveProgress() && !isFinishing) MainActivity.syncSavedProgress()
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
        try { cacheDir.listFiles { f -> f.name.startsWith("shifted_sub_") || f.name.startsWith("addon_sub_") }?.forEach { it.delete() } } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        stopLaunchShimmer()
        ioExecutor.shutdownNow()
        try { dynamicsProcessing?.release() } catch (_: Exception) {}
        try { loudnessEnhancer?.release() } catch (_: Exception) {}
        player?.release()
        player = null
        super.onDestroy()
    }
}
