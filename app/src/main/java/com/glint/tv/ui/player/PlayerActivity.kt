package com.glint.tv.ui.player

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.TrafficStats
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.catvod.net.OkHttp
import com.glint.tv.R
import com.glint.tv.GlintApp
import com.glint.tv.core.danmaku.DanmakuLine
import com.glint.tv.core.danmaku.DanmakuMatchService
import com.glint.tv.core.db.WatchHistoryEntity
import com.glint.tv.core.merge.EpisodeMatcher
import com.glint.tv.core.model.PlayEpisode
import com.glint.tv.core.model.ResolvedPlayUrl
import com.glint.tv.core.model.SourceVodRef
import com.glint.tv.core.model.VodDetail
import com.glint.tv.core.player.M3u8AdFilterProxy
import com.glint.tv.core.prefs.AspectMode
import com.glint.tv.core.prefs.DecoderMode
import com.glint.tv.core.prefs.WorkPlayPrefs
import com.glint.tv.core.server.NowPlayingSnapshot
import com.glint.tv.databinding.ActivityPlayerBinding
import com.glint.tv.ui.common.UiUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import master.flame.danmaku.controller.DrawHandler
import master.flame.danmaku.danmaku.model.BaseDanmaku
import master.flame.danmaku.danmaku.model.DanmakuTimer
import master.flame.danmaku.danmaku.model.IDisplayer
import master.flame.danmaku.danmaku.model.android.DanmakuContext
import master.flame.danmaku.danmaku.model.android.Danmakus
import master.flame.danmaku.danmaku.parser.BaseDanmakuParser
import java.io.Serializable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PlayerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PlayerActivity"
        private const val EXTRA_CANONICAL_KEY = "canonical_key"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PIC = "pic"
        private const val EXTRA_YEAR = "year"
        private const val EXTRA_AREA = "area"
        private const val EXTRA_DETAIL = "detail"
        private const val EXTRA_SITE_KEY = "site_key"
        private const val EXTRA_VOD_ID = "vod_id"
        private const val EXTRA_SEASON_LABEL = "season_label"
        private const val EXTRA_FLAG_INDEX = "flag_index"
        private const val EXTRA_FLAG_NAME = "flag_name"
        private const val EXTRA_EP_INDEX = "ep_index"
        private const val EXTRA_RESUME_MS = "resume_ms"
        private const val EXTRA_ALT_SOURCES = "alt_sources"
        private const val EXTRA_PRERESOLVED_URL = "preresolved_url"
        private const val EXTRA_PRERESOLVED_HEADERS = "preresolved_headers"
        private const val EXTRA_PRERESOLVED_DANMAKU = "preresolved_danmaku"
        private const val EXTRA_PRERESOLVED_SUBTITLE = "preresolved_subtitle"
        private const val EXTRA_EXPECTED_DURATION_MIN = "expected_duration_min"
        private const val EXTRA_DIRECT_CAST_URL = "direct_cast_url"

        private val SPEEDS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

        private const val EXTRA_PAYLOAD_TOKEN = "extra_payload_token"

        fun createPlayIntent(
            context: Context,
            canonicalKey: String,
            displayTitle: String,
            pic: String,
            year: String,
            area: String,
            detail: VodDetail,
            seasonLabel: String,
            flagIndex: Int,
            episodeIndex: Int,
            resumePositionMs: Long,
            alternativeSources: ArrayList<SourceVodRef>,
            preResolvedUrl: String = "",
            preResolvedHeaders: HashMap<String, String> = HashMap(),
            preResolvedDanmaku: String = "",
            preResolvedSubtitle: String = "",
            expectedDurationMin: Int = 0
        ): Intent = Intent(context, PlayerActivity::class.java).apply {
            val token = com.glint.tv.core.NavigationPayloadStore.putPlayPayload(detail, alternativeSources)
            putExtra(EXTRA_CANONICAL_KEY, canonicalKey)
            putExtra(EXTRA_TITLE, displayTitle)
            putExtra(EXTRA_PIC, pic)
            putExtra(EXTRA_YEAR, year)
            putExtra(EXTRA_AREA, area)
            putExtra(EXTRA_PAYLOAD_TOKEN, token)
            // Lightweight fallback IDs in case process is killed & restored
            putExtra(EXTRA_SITE_KEY, detail.siteKey)
            putExtra(EXTRA_VOD_ID, detail.vodId)
            putExtra(EXTRA_FLAG_NAME, detail.flagGroups.getOrNull(flagIndex)?.flagName.orEmpty())
            putExtra(EXTRA_SEASON_LABEL, seasonLabel)
            putExtra(EXTRA_FLAG_INDEX, flagIndex)
            putExtra(EXTRA_EP_INDEX, episodeIndex)
            putExtra(EXTRA_RESUME_MS, resumePositionMs)
            if (expectedDurationMin > 0) {
                putExtra(EXTRA_EXPECTED_DURATION_MIN, expectedDurationMin)
            }
            if (preResolvedUrl.isNotBlank()) {
                putExtra(EXTRA_PRERESOLVED_URL, preResolvedUrl)
                putExtra(EXTRA_PRERESOLVED_HEADERS, preResolvedHeaders)
                putExtra(EXTRA_PRERESOLVED_DANMAKU, preResolvedDanmaku)
                putExtra(EXTRA_PRERESOLVED_SUBTITLE, preResolvedSubtitle)
            }
        }

        fun createResumeIntent(
            context: Context,
            canonicalKey: String,
            displayTitle: String,
            pic: String,
            siteKey: String,
            vodId: String,
            seasonLabel: String,
            flagName: String,
            episodeIndex: Int,
            resumePositionMs: Long
        ): Intent = Intent(context, PlayerActivity::class.java).apply {
            putExtra(EXTRA_CANONICAL_KEY, canonicalKey)
            putExtra(EXTRA_TITLE, displayTitle)
            putExtra(EXTRA_PIC, pic)
            putExtra(EXTRA_SITE_KEY, siteKey)
            putExtra(EXTRA_VOD_ID, vodId)
            putExtra(EXTRA_SEASON_LABEL, seasonLabel)
            putExtra(EXTRA_FLAG_NAME, flagName)
            putExtra(EXTRA_EP_INDEX, episodeIndex)
            putExtra(EXTRA_RESUME_MS, resumePositionMs)
        }

        fun createDirectCastIntent(context: Context, title: String, streamUrl: String): Intent =
            Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DIRECT_CAST_URL, streamUrl)
            }
    }

    private lateinit var binding: ActivityPlayerBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var sniffer: WebSnifferHelper
    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var danmakuContext: DanmakuContext? = null

    private var canonicalKey = ""
    private var displayTitle = ""
    private var pic = ""
    private var year = ""
    private var area = ""
    private var seasonLabel = ""
    private var directCastUrl = ""
    private var expectedDurationMin = 0

    // Sleep timer state (OFF / AFTER_EPISODE / 30m / 60m)
    private enum class SleepTimerMode(val label: String, val minutes: Int) {
        OFF("关闭", 0),
        AFTER_EPISODE("播完本集后关闭", -1),
        MIN_30("30 分钟后关闭", 30),
        MIN_60("60 分钟后关闭", 60);

        fun next(): SleepTimerMode = values()[(ordinal + 1) % values().size]
    }

    private var sleepTimerMode = SleepTimerMode.OFF
    private var sleepTimerDeadlineMs = 0L
    private val sleepTimerRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            saveHistoryNow()
            player?.pause()
            showInlineNotice("睡眠定时已到，即将退出播放", durationMs = 2000L)
            mainHandler.postDelayed({ if (!isFinishing) finish() }, 1800L)
        }
    }

    private var currentDetail: VodDetail? = null
    private var altSources = ArrayList<SourceVodRef>()
    private var activeFlagIndex = 0
    private var activeEpisodeIndex = 0
    private var pendingResumeMs = 0L

    private var decoderMode = DecoderMode.AUTO
    private var playbackSpeed = 1.0f
    private var requestedPlaybackSpeed = 1.0f
    private var aspectMode = AspectMode.FIT
    private var danmakuEnabled = true
    private var adFilterEnabled = true
    private var skipIntroSec = 0
    private var skipOutroSec = 0
    private var preferredAudioLang = ""
    private var preferredTextLang = ""
    private var subtitlesDisabled = false
    private var danmakuOffsetMs = 0L
    private val failedSitesThisEp = HashSet<String>()

    // Wave 2 Smart Playback Brain (self-learning skip, adaptive speed, switch budget & duration alignment)
    private val chapterHistory by lazy { com.glint.tv.core.player.ChapterHistory.create(applicationContext) }
    private val openingSeekDetector = com.glint.tv.core.player.OpeningSeekDetector()
    private val switchBudgetTracker = com.glint.tv.core.player.SwitchBudgetTracker()
    private val bufferSlopeMonitor = com.glint.tv.core.player.BufferSlopeMonitor()
    private val sourceOffsetCache by lazy { com.glint.tv.core.player.SourceOffsetCache.create(this) }
    private var preSwitchSiteKey = ""
    private var bufferingSpeedWindow = com.glint.tv.core.player.PlaybackSpeedPolicy.BufferingWindow()
    private var speedWindowStartMs = 0L
    private var speedWindowDroppedFrames = 0
    private var speedCleanWindows = 0
    private var preSwitchDurationMs = 0L
    private var telemetryPlaySecAccum = 0.0
    private var mediaGeneration = 0L
    private var activeMediaId = ""
    private var nativeVideoAspectRatio = 16f / 9f
    private var lastVideoWidth = 0
    private var lastVideoHeight = 0
    private var preventiveSwitchJob: Job? = null
    private var shiftedSubtitleTempFile: java.io.File? = null
    private var shiftedSubtitleSourceUrl: String = ""
    private var shiftedSubtitleAppliedOffsetMs: Long = 0L
    private var lastPreResolveAttemptMs: Long = 0L
    private var loudnessEnhancer: android.media.audiofx.LoudnessEnhancer? = null
    private val nightModeController = com.glint.tv.core.player.NightModeAudioController()
    private val audioDelayProcessor = com.glint.tv.core.player.AudioDelayProcessor()
    private var mediaSessionHelper: com.glint.tv.core.player.PlayerMediaSessionHelper? = null
    private var audioBoostLevel = com.glint.tv.core.prefs.AudioBoostLevel.OFF
    private var nightModeEnabled = false
    private var tunnelingEnabled = false
    private var autoFrameRateEnabled = false
    private var statsOverlayVisible = false
    private var lastVideoFps: Float = 0f
    private var lastVideoCodec: String = ""
    private var lastAudioCodec: String = ""
    private var lastAudioChannels: Int = 0
    private var lastDecoderName: String = ""
    private var totalDroppedFrames: Int = 0
    private var activeAfrHz: Float? = null
    private var introSegments: List<com.glint.tv.core.player.IntroSkipService.IntroSegment> = emptyList()
    private var activeIntroSegment: com.glint.tv.core.player.IntroSkipService.IntroSegment? = null
    private var introSkipJob: Job? = null
    private val externalPlayerLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val returnedPos = com.glint.tv.core.player.ExternalPlayerHelper.extractReturnedPositionMs(result.data)
        if (returnedPos != null && returnedPos > 0L) {
            pendingResumeMs = returnedPos
            player?.seekTo(returnedPos)
            syncDanmakuTo(returnedPos)
            saveHistoryNow()
            showInlineNotice("已同步外部播放器进度：${UiUtils.formatDuration(returnedPos)}", durationMs = 2400L)
        }
    }

    private var streamLoadStartMs = 0L
    private var ttfbRecordedForCurrentEpisode = false
    private var failoverAttempts = 0
    private var lastStreamUrl = ""
    private var lastStreamHeaders: Map<String, String> = emptyMap()
    private var lastSubtitleUrl = ""
    private var lastDanmakuItems: List<DanmakuLine> = emptyList()

    // Safe manual source switch rollback snapshot
    private var rollbackDetail: VodDetail? = null
    private var rollbackFlagIndex = 0
    private var rollbackEpisodeIndex = 0
    private var rollbackStreamUrl = ""
    private var rollbackStreamHeaders: Map<String, String> = emptyMap()
    private var rollbackSubtitleUrl = ""
    private var rollbackResumeMs = 0L
    private var isManualSourceSwitch = false

    // Next-episode background pre-resolve cache
    private var preResolveNextJob: Job? = null
    private var preResolvedNextEpIndex = -1
    private var preResolvedNextResult: ResolvedPlayUrl? = null

    // Next-episode auto-countdown state
    private var nextEpCountdownActive = false
    private var nextEpCountdownCancelledForEp = -1
    private var nextEpCountdownSeconds = 5

    // Network speed & buffering stall watchdog (tracks actual bufferedPosition progress)
    private var lastRxBytes = -1L
    private var lastRxSampleMs = 0L
    private var currentSpeedBytesPerSec = 0L
    private var bufferingStallStartMs = 0L
    private var lastBufferedPosMs = -1L
    private var lastBufferAdvanceMs = 0L

    // Lifecycle & audio focus recovery + intro-skip once-per-episode guard
    private var pausedByLifecycle = false
    private var pausedByTransientAudioFocus = false
    private var introSkippedForCurrentEp = false

    // Smart remote ergonomics (accelerating seek + double-back exit guard + focus stability)
    private var lastSeekKeyTimeMs = 0L
    private var seekStreakCount = 0
    private var lastBackPressMs = 0L
    private val consumedDownKeys = HashSet<Int>()
    private var lastHudFocusedViewId: Int = View.NO_ID
    private var pendingSeekTargetMs: Long = -1L
    private var pendingSeekExpireMs: Long = 0L
    private var pendingSeekAccumDeltaMs: Long = 0L
    private val commitSeekRunnable = Runnable {
        val exo = player ?: return@Runnable
        val target = pendingSeekTargetMs
        if (target >= 0L) {
            val fromSec = exo.currentPosition.coerceAtLeast(0L) / 1000.0
            val toSec = target / 1000.0
            openingSeekDetector.onManualSeek(fromSec, toSec)
            exo.seekTo(target)
            syncDanmakuTo(target)
            // Keep target sticky briefly while ExoPlayer buffers to the new keyframe so progress bar won't jump back
            pendingSeekExpireMs = System.currentTimeMillis() + 1800L
            pendingSeekAccumDeltaMs = 0L
        }
    }

    private var isSeekingUser = false
    private var resolveJob: Job? = null
    private var danmakuJob: Job? = null
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausedByTransientAudioFocus = false
                player?.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (player?.playWhenReady == true) {
                    pausedByTransientAudioFocus = true
                    player?.pause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                player?.volume = 0.25f
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                player?.volume = 1.0f
                if (pausedByTransientAudioFocus) {
                    pausedByTransientAudioFocus = false
                    player?.play()
                }
            }
        }
    }

    private val hideHudRunnable = Runnable {
        if (binding.sideDrawer.visibility != View.VISIBLE && player?.playWhenReady == true && binding.hudContainer.visibility == View.VISIBLE) {
            binding.hudContainer.animate().cancel()
            binding.hudContainer.animate()
                .alpha(0f)
                .setDuration(200L)
                .withEndAction {
                    if (!isFinishing && !isDestroyed && binding.hudContainer.alpha <= 0.05f) {
                        binding.hudContainer.visibility = View.GONE
                        binding.hudContainer.alpha = 1f
                    }
                }
                .start()
        }
    }

    private val hideSeekIndicatorRunnable = Runnable {
        if (binding.tvSeekIndicator.visibility == View.VISIBLE) {
            binding.tvSeekIndicator.animate().cancel()
            binding.tvSeekIndicator.animate()
                .alpha(0f)
                .setDuration(150L)
                .withEndAction {
                    binding.tvSeekIndicator.visibility = View.GONE
                    binding.tvSeekIndicator.alpha = 1f
                }
                .start()
        }
    }

    private val nextEpCountdownRunnable = object : Runnable {
        override fun run() {
            if (!nextEpCountdownActive) return
            val nextEp = currentEpisodes().getOrNull(activeEpisodeIndex + 1)
            if (nextEp == null || sleepTimerMode == SleepTimerMode.AFTER_EPISODE) {
                dismissNextEpOverlay(permanent = false)
                return
            }
            if (player?.isPlaying != true) {
                mainHandler.postDelayed(this, 1000L)
                return
            }
            if (nextEpCountdownSeconds <= 0) {
                dismissNextEpOverlay(permanent = false)
                switchEpisode(activeEpisodeIndex + 1)
                return
            }
            binding.tvNextEpCountdown.text = "${nextEpCountdownSeconds} 秒后播放下一集：${nextEp.name}"
            nextEpCountdownSeconds--
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            sampleNetworkSpeed()
            updateProgressUi()
            updateNowPlayingToWeb()
            checkBufferingWatchdog()
            checkPreResolveAndOutro()
            mainHandler.postDelayed(this, 500L)
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        requestAudioFocus()
        sniffer = WebSnifferHelper(this)

        canonicalKey = intent.getStringExtra(EXTRA_CANONICAL_KEY).orEmpty()
        displayTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        pic = intent.getStringExtra(EXTRA_PIC).orEmpty()
        year = intent.getStringExtra(EXTRA_YEAR).orEmpty()
        area = intent.getStringExtra(EXTRA_AREA).orEmpty()
        seasonLabel = intent.getStringExtra(EXTRA_SEASON_LABEL).orEmpty()
        activeFlagIndex = intent.getIntExtra(EXTRA_FLAG_INDEX, 0)
        activeEpisodeIndex = intent.getIntExtra(EXTRA_EP_INDEX, 0)
        pendingResumeMs = intent.getLongExtra(EXTRA_RESUME_MS, 0L)
        directCastUrl = intent.getStringExtra(EXTRA_DIRECT_CAST_URL).orEmpty()
        expectedDurationMin = intent.getIntExtra(EXTRA_EXPECTED_DURATION_MIN, 0)

        val settings = GlintApp.instance.settings
        val workPrefs = settings.getWorkPlayPrefs(canonicalKey)
        decoderMode = settings.decoderMode
        playbackSpeed = workPrefs.speed
        requestedPlaybackSpeed = workPrefs.speed
        aspectMode = settings.aspectMode
        danmakuEnabled = settings.danmakuEnabled
        adFilterEnabled = settings.adFilterEnabled
        audioBoostLevel = settings.audioBoostLevel
        nightModeEnabled = settings.nightModeEnabled
        tunnelingEnabled = settings.tunnelingEnabled
        audioDelayProcessor.setDelayMs(settings.audioDelayMs)
        autoFrameRateEnabled = settings.autoFrameRateEnabled
        skipIntroSec = workPrefs.skipIntroSec
        skipOutroSec = workPrefs.skipOutroSec
        preferredAudioLang = workPrefs.preferredAudioLang
        preferredTextLang = workPrefs.preferredTextLang
        subtitlesDisabled = workPrefs.subtitlesDisabled
        danmakuOffsetMs = workPrefs.danmakuOffsetMs

        (intent.getSerializableExtra(EXTRA_ALT_SOURCES) as? ArrayList<*>)?.forEach {
            if (it is SourceVodRef) altSources.add(it)
        }

        setupHudControls()
        binding.tvIntroSkipPill.setOnClickListener { performIntroSkip() }
        mediaSessionHelper = com.glint.tv.core.player.PlayerMediaSessionHelper(
            context = this,
            onPlay = { mainHandler.post { requestAudioFocus(); player?.play() } },
            onPause = { mainHandler.post { player?.pause() } },
            onSeekTo = { pos -> mainHandler.post { player?.seekTo(pos); syncDanmakuTo(pos) } },
            onFastForward = { mainHandler.post { seekBy(15_000L, showCenterToast = true) } },
            onRewind = { mainHandler.post { seekBy(-15_000L, showCenterToast = true) } },
            onSkipNext = { mainHandler.post { switchEpisode(activeEpisodeIndex + 1) } },
            onSkipPrevious = { mainHandler.post { switchEpisode(activeEpisodeIndex - 1) } }
        )
        initExoPlayer()
        observeWebRemoteCommands()
        // Prevent Android from auto-focusing the top-left Back button on launch
        binding.btnPlayPause.post {
            if (!isFinishing && !isDestroyed && binding.hudContainer.visibility == View.VISIBLE && binding.sideDrawer.visibility != View.VISIBLE) {
                binding.btnPlayPause.requestFocus()
            }
        }

        handlePlayIntent(intent)
    }

    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        saveHistoryNow()
        resolveJob?.cancel()
        sniffer.cancel()
        dismissNextEpOverlay(permanent = false)
        handlePlayIntent(newIntent)
    }

    @Suppress("DEPRECATION")
    private fun handlePlayIntent(srcIntent: Intent) {
        canonicalKey = srcIntent.getStringExtra(EXTRA_CANONICAL_KEY).orEmpty()
        displayTitle = srcIntent.getStringExtra(EXTRA_TITLE).orEmpty()
        pic = srcIntent.getStringExtra(EXTRA_PIC).orEmpty()
        year = srcIntent.getStringExtra(EXTRA_YEAR).orEmpty()
        area = srcIntent.getStringExtra(EXTRA_AREA).orEmpty()
        seasonLabel = srcIntent.getStringExtra(EXTRA_SEASON_LABEL).orEmpty()
        activeFlagIndex = srcIntent.getIntExtra(EXTRA_FLAG_INDEX, 0)
        activeEpisodeIndex = srcIntent.getIntExtra(EXTRA_EP_INDEX, 0)
        pendingResumeMs = srcIntent.getLongExtra(EXTRA_RESUME_MS, 0L)
        directCastUrl = srcIntent.getStringExtra(EXTRA_DIRECT_CAST_URL).orEmpty()
        expectedDurationMin = srcIntent.getIntExtra(EXTRA_EXPECTED_DURATION_MIN, 0)
        introSkippedForCurrentEp = false
        failoverAttempts = 0
        isManualSourceSwitch = false
        failedSitesThisEp.clear()
        clearShiftedSubtitleTemp()
        applyPreferredTrackParams()

        val settings = GlintApp.instance.settings
        val workPrefs = settings.getWorkPlayPrefs(canonicalKey)
        decoderMode = settings.decoderMode
        playbackSpeed = workPrefs.speed
        requestedPlaybackSpeed = workPrefs.speed
        aspectMode = settings.aspectMode
        danmakuEnabled = settings.danmakuEnabled
        adFilterEnabled = settings.adFilterEnabled
        audioBoostLevel = settings.audioBoostLevel
        autoFrameRateEnabled = settings.autoFrameRateEnabled
        skipIntroSec = workPrefs.skipIntroSec
        skipOutroSec = workPrefs.skipOutroSec
        preferredAudioLang = workPrefs.preferredAudioLang
        preferredTextLang = workPrefs.preferredTextLang
        subtitlesDisabled = workPrefs.subtitlesDisabled
        danmakuOffsetMs = workPrefs.danmakuOffsetMs
        refreshSettingsPills()

        altSources.clear()
        val payload = com.glint.tv.core.NavigationPayloadStore.getPlayPayload(srcIntent.getStringExtra(EXTRA_PAYLOAD_TOKEN))
        if (payload != null) {
            altSources.addAll(payload.altSources)
        } else {
            (srcIntent.getSerializableExtra(EXTRA_ALT_SOURCES) as? ArrayList<*>)?.forEach {
                if (it is SourceVodRef) altSources.add(it)
            }
        }

        if (directCastUrl.isNotBlank()) {
            currentDetail = null
            binding.tvPlayerTitle.text = displayTitle.ifBlank { "手机投屏视频" }
            binding.tvPlayerSubtitle.text = "9978 手机直链投屏"
            binding.tvStreamBadge.text = "${decoderMode.label} · 投屏"
            showLoading("正在缓冲手机投屏流...")
            startMedia3Stream(directCastUrl, emptyMap(), "")
            return
        }

        val passedDetail = payload?.detail ?: (srcIntent.getSerializableExtra(EXTRA_DETAIL) as? VodDetail)
        val preUrl = srcIntent.getStringExtra(EXTRA_PRERESOLVED_URL).orEmpty()
        @Suppress("UNCHECKED_CAST")
        val preHeaders = (srcIntent.getSerializableExtra(EXTRA_PRERESOLVED_HEADERS) as? Map<String, String>).orEmpty()
        val preDanmaku = srcIntent.getStringExtra(EXTRA_PRERESOLVED_DANMAKU).orEmpty()
        val preSub = srcIntent.getStringExtra(EXTRA_PRERESOLVED_SUBTITLE).orEmpty()

        if (passedDetail != null) {
            currentDetail = passedDetail
            if (preUrl.isNotBlank()) {
                playCurrentEpisodeWithPreResolved(preUrl, preHeaders, preDanmaku, preSub)
            } else {
                playCurrentEpisode()
            }
        } else {
            val siteKey = srcIntent.getStringExtra(EXTRA_SITE_KEY).orEmpty()
            val vodId = srcIntent.getStringExtra(EXTRA_VOD_ID).orEmpty()
            val targetFlagName = srcIntent.getStringExtra(EXTRA_FLAG_NAME).orEmpty()
            loadDetailThenPlay(siteKey, vodId, targetFlagName)
        }
    }

    private fun observeWebRemoteCommands() {
        lifecycleScope.launch {
            GlintApp.instance.webServer.remoteCommands.collectLatest { action ->
                when {
                    action == "play_pause" -> { togglePlayPause(); showHud() }
                    action == "seek_back" -> { seekBy(-15_000L, showCenterToast = true) }
                    action == "seek_fwd" -> { seekBy(15_000L, showCenterToast = true) }
                    action == "prev_ep" -> switchEpisode(activeEpisodeIndex - 1)
                    action == "next_ep" -> switchEpisode(activeEpisodeIndex + 1)
                    action == "cycle_speed" -> cyclePlaybackSpeed()
                    action == "toggle_danmaku" -> {
                        danmakuEnabled = !danmakuEnabled
                        GlintApp.instance.settings.danmakuEnabled = danmakuEnabled
                        if (danmakuEnabled) binding.danmakuView.show() else binding.danmakuView.hide()
                        showInlineNotice(if (danmakuEnabled) "弹幕已开启" else "弹幕已关闭")
                    }
                    action == "cycle_boost" -> {
                        audioBoostLevel = audioBoostLevel.next()
                        GlintApp.instance.settings.audioBoostLevel = audioBoostLevel
                        applyAudioBoost(player)
                        showInlineNotice("声音增强：${audioBoostLevel.label}")
                    }
                    action == "next_source" -> {
                        val curKey = currentDetail?.siteKey
                        val next = altSources.firstOrNull { it.siteKey != curKey }
                        if (next != null) {
                            switchToAlternativeSource(next, effectivePlaybackPositionMs())
                        } else {
                            showInlineNotice("暂无其他可切换片源")
                        }
                    }
                    action == "sub_early" -> applyExternalSubtitleOffset(-500L)
                    action == "sub_late" -> applyExternalSubtitleOffset(500L)
                    action == "replay_5s" -> seekBy(-5_000L, showCenterToast = true)
                    action == "toggle_night_mode" -> {
                        nightModeEnabled = !nightModeEnabled
                        GlintApp.instance.settings.nightModeEnabled = nightModeEnabled
                        applyNightModeDrc(player)
                        showInlineNotice(if (nightModeEnabled) "夜间影院模式已开启（柔化爆炸声）" else "夜间影院模式已关闭")
                    }
                    action == "audio_early" -> stepAudioDelay(-com.glint.tv.core.player.AudioDelayProcessor.STEP_MS)
                    action == "audio_late" -> stepAudioDelay(com.glint.tv.core.player.AudioDelayProcessor.STEP_MS)
                    action.startsWith("seek_to:") -> {
                        val target = action.removePrefix("seek_to:").toLongOrNull()
                        if (target != null && target >= 0L) {
                            player?.seekTo(target)
                            syncDanmakuTo(target)
                            showInlineNotice("已跳转至 ${UiUtils.formatDuration(target)}")
                        }
                    }
                    action == "back" -> { saveHistoryNow(); finish() }
                }
            }
        }
        // Silently absorb spider-pushed danmaku URLs (/action?do=refresh&type=danmaku&path=...)
        lifecycleScope.launch {
            GlintApp.instance.webServer.pushedDanmakuEvents.collectLatest { dmUrl ->
                if (dmUrl.isNotBlank() && !isFinishing && !isDestroyed) {
                    val items = DanmakuMatchService.fetchFromXmlUrl(dmUrl)
                    if (items.isNotEmpty()) {
                        runCatching {
                            if (binding.danmakuView.isPrepared) binding.danmakuView.release()
                        }
                        setupDanmakuView(items)
                    }
                }
            }
        }
        // Attach external subtitle URL pushed from 9978 mobile console (.srt / .vtt / .ass)
        lifecycleScope.launch {
            GlintApp.instance.webServer.pushedSubtitleEvents.collectLatest { subUrl ->
                if (subUrl.isNotBlank() && lastStreamUrl.isNotBlank() && !isFinishing && !isDestroyed) {
                    val curPos = player?.currentPosition ?: 0L
                    lastSubtitleUrl = subUrl
                    pendingResumeMs = curPos
                    showInlineNotice("正在加载外挂字幕...")
                    startMedia3Stream(lastStreamUrl, lastStreamHeaders, subUrl)
                }
            }
        }
    }

    private fun requestAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(audioFocusListener)
                    .build()
                audioManager.requestAudioFocus(audioFocusRequest!!)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(audioFocusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        }
    }

    private fun abandonAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(audioFocusListener)
            }
        }
    }

    private fun setupHudControls() {
        binding.touchOverlay.setOnClickListener {
            if (binding.sideDrawer.visibility == View.VISIBLE) {
                binding.sideDrawer.visibility = View.GONE
            } else if (binding.hudContainer.visibility == View.VISIBLE) {
                binding.hudContainer.visibility = View.GONE
            } else {
                showHud()
            }
        }

        binding.btnPlayerBack.setOnClickListener {
            saveHistoryNow()
            finish()
        }

        binding.btnPlayPause.setOnClickListener {
            togglePlayPause()
            scheduleHideHud()
        }

        binding.btnRewind.setOnClickListener {
            seekBy(-10_000L, showCenterToast = true)
            scheduleHideHud()
        }

        binding.btnForward.setOnClickListener {
            seekBy(10_000L, showCenterToast = true)
            scheduleHideHud()
        }

        binding.btnPrevEp.setOnClickListener {
            switchEpisode(activeEpisodeIndex - 1)
        }

        binding.btnNextEp.setOnClickListener {
            switchEpisode(activeEpisodeIndex + 1)
        }

        binding.btnNextEpNow.setOnClickListener {
            dismissNextEpOverlay(permanent = false)
            switchEpisode(activeEpisodeIndex + 1)
        }

        binding.btnNextEpCancel.setOnClickListener {
            dismissNextEpOverlay(permanent = true)
        }

        binding.btnDrawerEpisodes.setOnClickListener {
            openEpisodesDrawer()
        }

        binding.btnDrawerSources.setOnClickListener {
            openSourcesDrawer()
        }

        binding.btnDrawerTracks.setOnClickListener {
            openTracksDrawer()
        }

        binding.btnDrawerSettings.setOnClickListener {
            openSettingsDrawer()
        }

        binding.btnCloseDrawer.setOnClickListener {
            closeSideDrawerToHud()
        }

        binding.btnSpeed.setOnClickListener {
            cyclePlaybackSpeed()
            scheduleHideHud()
        }

        // Guard clean minimalist control bar against foreign runtime view injection from third-party spider jars
        binding.llPlayerControls.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View?, child: View?) {
                if (child != null && child.id == View.NO_ID) {
                    binding.llPlayerControls.post {
                        runCatching { binding.llPlayerControls.removeView(child) }
                    }
                }
            }
            override fun onChildViewRemoved(parent: View?, child: View?) {}
        })

        binding.seekBar.keyProgressIncrement = 20
        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = player?.duration ?: 0L
                    if (dur > 0) {
                        val target = (dur * progress) / 1000L
                        binding.tvTimeCurrent.text = UiUtils.formatDuration(target)
                        // TV remote D-Pad Left/Right fires onProgressChanged(fromUser=true) without onStart/StopTrackingTouch
                        if (!isSeekingUser) {
                            pendingSeekTargetMs = target
                            pendingSeekExpireMs = System.currentTimeMillis() + 2600L
                            showInlineNotice("跳转至 ${UiUtils.formatDuration(target)} / ${UiUtils.formatDuration(dur)}", durationMs = 1300L)
                            mainHandler.removeCallbacks(commitSeekRunnable)
                            mainHandler.postDelayed(commitSeekRunnable, 260L)
                            scheduleHideHud()
                        }
                    }
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isSeekingUser = true
                mainHandler.removeCallbacks(hideHudRunnable)
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isSeekingUser = false
                val dur = player?.duration ?: 0L
                val pos = (dur * (sb?.progress ?: 0)) / 1000L
                if (dur > 0) {
                    val fromSec = (player?.currentPosition ?: 0L).coerceAtLeast(0L) / 1000.0
                    openingSeekDetector.onManualSeek(fromSec, pos / 1000.0)
                    pendingSeekTargetMs = pos
                    pendingSeekExpireMs = System.currentTimeMillis() + 1800L
                    mainHandler.removeCallbacks(commitSeekRunnable)
                    player?.seekTo(pos)
                    syncDanmakuTo(pos)
                }
                scheduleHideHud()
            }
        })

        refreshSettingsPills()
    }

    private fun saveCurrentWorkPrefs() {
        val settings = GlintApp.instance.settings
        if (canonicalKey.isNotBlank()) {
            settings.saveWorkPlayPrefs(
                canonicalKey,
                WorkPlayPrefs(
                    skipIntroSec = skipIntroSec,
                    skipOutroSec = skipOutroSec,
                    speed = playbackSpeed,
                    preferredAudioLang = preferredAudioLang,
                    preferredTextLang = preferredTextLang,
                    subtitlesDisabled = subtitlesDisabled,
                    danmakuOffsetMs = danmakuOffsetMs
                )
            )
        } else {
            settings.defaultSpeed = playbackSpeed
            settings.skipIntroSec = skipIntroSec
            settings.skipOutroSec = skipOutroSec
        }
    }

    private fun applyPreferredTrackParams() {
        val selector = trackSelector ?: return
        val builder = selector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitlesDisabled)
            .setTunnelingEnabled(tunnelingEnabled)
        if (preferredAudioLang.isNotBlank()) {
            builder.setPreferredAudioLanguages(preferredAudioLang)
        }
        if (preferredTextLang.isNotBlank()) {
            builder.setPreferredTextLanguages(preferredTextLang)
        }
        selector.setParameters(builder)
    }

    private fun cyclePlaybackSpeed() {
        val nextIdx = (SPEEDS.indexOfFirst { kotlin.math.abs(it - playbackSpeed) < 0.05f } + 1) % SPEEDS.size
        playbackSpeed = SPEEDS[nextIdx]
        requestedPlaybackSpeed = playbackSpeed
        speedCleanWindows = 0
        bufferingSpeedWindow = com.glint.tv.core.player.PlaybackSpeedPolicy.BufferingWindow()
        saveCurrentWorkPrefs()
        player?.playbackParameters = PlaybackParameters(playbackSpeed)
        danmakuContext?.setScrollSpeedFactor((1.25f / playbackSpeed).coerceIn(0.6f, 2.0f))
        refreshSettingsPills()
        updateStreamBadgeText()
        showInlineNotice("播放倍速：${playbackSpeed}x", durationMs = 1500L)
    }

    private fun updateStreamBadgeText() {
        val adTag = if (adFilterEnabled && M3u8AdFilterProxy.isProxyableM3u8(lastStreamUrl)) " · 去广告" else ""
        val spdTag = if (kotlin.math.abs(playbackSpeed - 1.0f) >= 0.05f) " · ${playbackSpeed}x" else ""
        binding.tvStreamBadge.text = if (lastVideoWidth > 0 && lastVideoHeight > 0) {
            "${lastVideoWidth}×${lastVideoHeight} · ${decoderMode.label}$spdTag$adTag"
        } else {
            "${decoderMode.label}$spdTag$adTag"
        }
    }

    private fun refreshSettingsPills() {
        binding.btnSpeed.text = "${playbackSpeed}x"
        binding.btnDrawerSettings.text = "播放设置"
    }

    private fun openSettingsDrawer(focusIndex: Int = 0) {
        val exo = player
        val curPosMs = effectivePlaybackPositionMs()
        val totalDurMs = (exo?.duration ?: 0L).coerceAtLeast(0L)
        val remSec = if (totalDurMs > curPosMs) ((totalDurMs - curPosMs) / 1000L).toInt() else 0

        val items = mutableListOf<Pair<String, () -> Unit>>()
        fun addRow(label: String, action: (rowIdx: Int) -> Unit) {
            val rowIdx = items.size
            items.add(label to { action(rowIdx) })
        }

        addRow("⚡ 播放倍速：${playbackSpeed}x（点按切换）") { idx ->
            cyclePlaybackSpeed()
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🎞 解码引擎：${decoderMode.label}（点按切换）") { idx ->
            decoderMode = decoderMode.next()
            GlintApp.instance.settings.decoderMode = decoderMode
            val pos = effectivePlaybackPositionMs()
            recreatePlayerWithCurrentStream(pos)
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🖼 画面比例：${aspectMode.label}（点按切换）") { idx ->
            aspectMode = aspectMode.next()
            GlintApp.instance.settings.aspectMode = aspectMode
            applyAspectMode()
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("💬 全网弹幕：${if (danmakuEnabled) "已开启" else "已关闭"}") { idx ->
            danmakuEnabled = !danmakuEnabled
            GlintApp.instance.settings.danmakuEnabled = danmakuEnabled
            if (danmakuEnabled) binding.danmakuView.show() else binding.danmakuView.hide()
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("📺 弹幕显示区域：${if (GlintApp.instance.settings.danmakuAreaHalf) "上半屏（防挡字幕）" else "全屏显示"}") { idx ->
            val s = GlintApp.instance.settings
            s.danmakuAreaHalf = !s.danmakuAreaHalf
            applyDanmakuAreaBounds()
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🧹 弹幕防刷屏过滤：${if (GlintApp.instance.settings.danmakuFilterSpam) "已开启" else "已关闭"}") { idx ->
            val s = GlintApp.instance.settings
            s.danmakuFilterSpam = !s.danmakuFilterSpam
            val epName = currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()
            loadDanmakuForCurrentEpisode("", epName)
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🎨 弹幕透明度：${GlintApp.instance.settings.danmakuAlphaPct}%（点按切换）") { idx ->
            val s = GlintApp.instance.settings
            val nextAlpha = when (s.danmakuAlphaPct) {
                40 -> 60
                60 -> 80
                80 -> 100
                else -> 40
            }
            s.danmakuAlphaPct = nextAlpha
            binding.danmakuView.alpha = nextAlpha / 100f
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("📐 弹幕字号与行数：${GlintApp.instance.settings.danmakuScale}x · ${GlintApp.instance.settings.danmakuMaxLines}行") { idx ->
            val s = GlintApp.instance.settings
            val (nextScale, nextLines) = when {
                s.danmakuMaxLines <= 3 -> 1.0f to 5
                s.danmakuMaxLines <= 5 -> 1.2f to 8
                else -> 0.85f to 3
            }
            s.danmakuScale = nextScale
            s.danmakuMaxLines = nextLines
            if (lastDanmakuItems.isNotEmpty()) {
                runCatching { binding.danmakuView.release() }
                setupDanmakuView(lastDanmakuItems)
            }
            openSettingsDrawer(focusIndex = idx)
        }
        val dmOffsetStr = if (danmakuOffsetMs == 0L) "默认 0s" else String.format(Locale.US, "%+.0fs", danmakuOffsetMs / 1000.0)
        addRow("⏱ 弹幕时间偏移：$dmOffsetStr（点按 +2s / 归零）") { idx ->
            danmakuOffsetMs = when {
                danmakuOffsetMs >= 10_000L -> -10_000L
                else -> danmakuOffsetMs + 2_000L
            }
            saveCurrentWorkPrefs()
            syncDanmakuTo(effectivePlaybackPositionMs())
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🔍 切换弹幕源（手动选择匹配剧集）") { _ ->
            openDanmakuCandidatesDrawer()
        }
        addRow("📍 设当前进度为片头（${UiUtils.formatDuration(curPosMs)}）") { idx ->
            val sec = (curPosMs / 1000L).toInt().coerceIn(5, 300)
            skipIntroSec = sec
            saveCurrentWorkPrefs()
            showInlineNotice("已将 ${UiUtils.formatDuration(curPosMs)} 设为本剧跳过片头")
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("⏩ 本剧跳过片头：${skipIntroSec} 秒（点按 +30s / 归零）") { idx ->
            skipIntroSec = if (skipIntroSec >= 180) 0 else ((skipIntroSec / 30) + 1) * 30
            saveCurrentWorkPrefs()
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🏁 设当前剩余为片尾（距尾 ${remSec.coerceAtMost(300)}s）") { idx ->
            if (remSec in 5..300) {
                skipOutroSec = remSec
                saveCurrentWorkPrefs()
                showInlineNotice("已将距结尾 ${remSec} 秒设为本剧跳过片尾")
            } else {
                showInlineNotice("请拖动至距片尾 5 分钟内再标记")
            }
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("⏭ 本剧跳过片尾：${skipOutroSec} 秒（点按 +30s / 归零）") { idx ->
            skipOutroSec = if (skipOutroSec >= 210) 0 else ((skipOutroSec / 30) + 1) * 30
            saveCurrentWorkPrefs()
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🌙 睡眠定时：${sleepTimerLabel()}") { idx ->
            cycleSleepTimer()
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🛡 M3U8 去插播广告：${if (adFilterEnabled) "已开启" else "已关闭"}") { idx ->
            adFilterEnabled = !adFilterEnabled
            GlintApp.instance.settings.adFilterEnabled = adFilterEnabled
            val pos = effectivePlaybackPositionMs()
            recreatePlayerWithCurrentStream(pos)
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🔊 人声与音量增强：${audioBoostLevel.label}") { idx ->
            audioBoostLevel = audioBoostLevel.next()
            GlintApp.instance.settings.audioBoostLevel = audioBoostLevel
            applyAudioBoost(player)
            showInlineNotice("声音增强：${audioBoostLevel.label}")
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🌃 夜间影院模式 (DRC 压爆炸声)：${if (nightModeEnabled) "已开启" else "已关闭"}") { idx ->
            nightModeEnabled = !nightModeEnabled
            GlintApp.instance.settings.nightModeEnabled = nightModeEnabled
            val ok = applyNightModeDrc(player)
            showInlineNotice(if (nightModeEnabled) (if (ok) "夜间影院模式已开启" else "当前设备不支持硬件 DRC") else "夜间影院模式已关闭")
            openSettingsDrawer(focusIndex = idx)
        }
        val audioDelayStr = if (audioDelayProcessor.delayMs == 0) "0ms（同步）" else String.format(Locale.US, "%+dms", audioDelayProcessor.delayMs)
        addRow("🎧 蓝牙/回音壁音画延迟：$audioDelayStr（点按 +50ms）") { idx ->
            val next = if (audioDelayProcessor.delayMs >= 300) -200 else audioDelayProcessor.delayMs + 50
            applyAudioDelayMs(next)
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🚀 4K 硬件通道直出 (Tunneling)：${if (tunnelingEnabled) "已开启" else "已关闭"}") { idx ->
            tunnelingEnabled = !tunnelingEnabled
            GlintApp.instance.settings.tunnelingEnabled = tunnelingEnabled
            val pos = effectivePlaybackPositionMs()
            recreatePlayerWithCurrentStream(pos)
            showInlineNotice(if (tunnelingEnabled) "已开启 4K 硬件通道直出" else "已关闭硬件通道直出")
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("🎬 自动帧率匹配 (AFR)：${if (autoFrameRateEnabled) "已开启" else "已关闭"}") { idx ->
            autoFrameRateEnabled = !autoFrameRateEnabled
            GlintApp.instance.settings.autoFrameRateEnabled = autoFrameRateEnabled
            if (autoFrameRateEnabled && lastVideoFps > 15f) {
                activeAfrHz = com.glint.tv.core.player.FrameRateMatcher.applyToWindow(this, lastVideoFps, true)
                showInlineNotice(if (activeAfrHz != null) "已匹配影院刷新率 ${String.format(Locale.US, "%.2f", activeAfrHz)}Hz" else "已开启自动帧率匹配（当前刷新率已最优）")
            } else {
                com.glint.tv.core.player.FrameRateMatcher.resetWindow(this)
                activeAfrHz = null
                showInlineNotice("已关闭自动帧率匹配")
            }
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("📊 播放诊断信息 (Stats)：${if (statsOverlayVisible) "已显示" else "已隐藏"}") { idx ->
            statsOverlayVisible = !statsOverlayVisible
            binding.tvStatsOverlay.visibility = if (statsOverlayVisible) View.VISIBLE else View.GONE
            if (statsOverlayVisible) updateStatsOverlay()
            openSettingsDrawer(focusIndex = idx)
        }
        addRow("📺 外部播放器接管 (VLC / Just / MX / Kodi)") { _ ->
            openExternalPlayerDrawer()
        }

        binding.tvDrawerTitle.text = "播放设置（本剧独立记忆）"
        if (binding.rvDrawerList.layoutManager == null) {
            binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        }
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(
            items = items.map { it.first },
            selectedIdx = -1
        ) { idx -> items.getOrNull(idx)?.second?.invoke() }
        openSideDrawerCleanly(focusIndex = focusIndex)
    }

    private fun cycleSleepTimer() {
        sleepTimerMode = sleepTimerMode.next()
        mainHandler.removeCallbacks(sleepTimerRunnable)
        sleepTimerDeadlineMs = 0L
        if (sleepTimerMode.minutes > 0) {
            val delayMs = sleepTimerMode.minutes * 60_000L
            sleepTimerDeadlineMs = System.currentTimeMillis() + delayMs
            mainHandler.postDelayed(sleepTimerRunnable, delayMs)
        }
        showInlineNotice("睡眠定时：${sleepTimerMode.label}")
    }

    private fun sleepTimerLabel(): String = when {
        sleepTimerMode == SleepTimerMode.OFF -> "关闭（点按开启）"
        sleepTimerMode == SleepTimerMode.AFTER_EPISODE -> "播完本集后关闭"
        sleepTimerDeadlineMs > System.currentTimeMillis() -> {
            val minsLeft = (((sleepTimerDeadlineMs - System.currentTimeMillis()) + 59_999L) / 60_000L).coerceAtLeast(1L)
            "剩余 ${minsLeft} 分钟后关闭"
        }
        else -> sleepTimerMode.label
    }

    private fun openSideDrawerCleanly(focusIndex: Int = 0) {
        val focused = currentFocus
        if (focused != null && isDescendantOf(focused, binding.hudContainer) && focused.id != R.id.btnPlayerBack) {
            lastHudFocusedViewId = focused.id
        }
        binding.rvDrawerList.itemAnimator = null
        binding.hudContainer.animate().cancel()
        binding.hudContainer.visibility = View.GONE
        binding.hudContainer.alpha = 1f
        binding.sideDrawer.visibility = View.VISIBLE
        binding.sideDrawer.animate().cancel()
        binding.sideDrawer.alpha = 0f
        binding.sideDrawer.translationX = 48f
        binding.sideDrawer.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(200L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2.2f))
            .start()
        mainHandler.removeCallbacks(hideHudRunnable)
        val targetIdx = focusIndex.coerceAtLeast(0)
        (binding.rvDrawerList.layoutManager as? LinearLayoutManager)
            ?.scrollToPositionWithOffset((targetIdx - 2).coerceAtLeast(0), 0)
        focusDrawerItemAfterLayout(targetIdx)
    }

    private fun focusDrawerItemAfterLayout(targetIdx: Int) {
        val rv = binding.rvDrawerList
        fun attemptFocus(): Boolean {
            val vh = rv.findViewHolderForAdapterPosition(targetIdx)
                ?: rv.findViewHolderForAdapterPosition(0)
            if (vh != null) {
                vh.itemView.requestFocus()
                return true
            }
            if (rv.childCount > 0) {
                rv.getChildAt(0).requestFocus()
                return true
            }
            return false
        }
        rv.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                rv.viewTreeObserver.removeOnGlobalLayoutListener(this)
                if (!isFinishing && !isDestroyed && binding.sideDrawer.visibility == View.VISIBLE) {
                    if (!attemptFocus()) binding.btnCloseDrawer.requestFocus()
                }
            }
        })
        rv.post {
            if (!isFinishing && !isDestroyed && binding.sideDrawer.visibility == View.VISIBLE) {
                attemptFocus()
            }
        }
    }

    private fun closeSideDrawerToHud() {
        binding.sideDrawer.visibility = View.GONE
        val restoreView = if (lastHudFocusedViewId != View.NO_ID) findViewById<View>(lastHudFocusedViewId) else null
        showHud(preferredFocus = restoreView ?: binding.btnPlayPause)
    }

    private fun isDescendantOf(view: View?, ancestor: View): Boolean {
        var cur: android.view.ViewParent? = view?.parent
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    private fun applyAspectMode() {
        val contentFrame = binding.playerView.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
        when (aspectMode) {
            AspectMode.FIT -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                contentFrame?.setAspectRatio(nativeVideoAspectRatio)
            }
            AspectMode.FILL -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                contentFrame?.setAspectRatio(nativeVideoAspectRatio)
            }
            AspectMode.RATIO_16_9 -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                contentFrame?.setAspectRatio(16f / 9f)
            }
            AspectMode.RATIO_4_3 -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                contentFrame?.setAspectRatio(4f / 3f)
            }
        }
    }

    private fun applyDanmakuAreaBounds() {
        val rootH = binding.playerRoot.height
        val lp = binding.danmakuView.layoutParams
        if (GlintApp.instance.settings.danmakuAreaHalf && rootH > 0) {
            lp.height = (rootH * 0.52f).toInt().coerceAtLeast(200)
        } else {
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
        }
        binding.danmakuView.layoutParams = lp
    }

    private fun isCurrentMedia(exo: ExoPlayer): Boolean {
        val id = activeMediaId
        if (id.isEmpty()) return true
        val cur = exo.currentMediaItem?.mediaId
        return cur.isNullOrEmpty() || cur == id
    }

    private fun initExoPlayer() {
        releasePlayerOnly()

        val codecSelector = object : MediaCodecSelector {
            override fun getDecoderInfos(
                mimeType: String,
                requiresSecureDecoder: Boolean,
                requiresTunnelingDecoder: Boolean
            ): MutableList<MediaCodecInfo> {
                val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                    .toMutableList()
                if (decoderMode == DecoderMode.SOFTWARE) {
                    val sw = all.filter { isSoftwareCodec(it.name) }
                    if (sw.isNotEmpty()) return sw.toMutableList()
                } else if (decoderMode == DecoderMode.HARDWARE) {
                    val hw = all.filterNot { isSoftwareCodec(it.name) }
                    if (hw.isNotEmpty()) return hw.toMutableList()
                }
                return all
            }
        }

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
                enableOffload: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink {
                return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(audioDelayProcessor))
                    .build()
            }
        }
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)

        val selector = DefaultTrackSelector(this)
        trackSelector = selector
        applyPreferredTrackParams()

        val is32BitOrLowRam = android.os.Build.SUPPORTED_64_BIT_ABIS.isEmpty() ||
            (getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.isLowRamDevice == true
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(12_000, if (is32BitOrLowRam) 30_000 else 50_000, 1_500, 3_000)
            .setTargetBufferBytes(if (is32BitOrLowRam) 16 * 1024 * 1024 else 32 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val media3AudioAttrs = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(selector)
            .setLoadControl(loadControl)
            .setAudioAttributes(media3AudioAttrs, /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.playbackParameters = PlaybackParameters(playbackSpeed)
        applyAudioBoost(exo)
        exo.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onDroppedVideoFrames(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                val inc = droppedFrames.coerceAtLeast(0)
                speedWindowDroppedFrames += inc
                totalDroppedFrames += inc
            }

            override fun onAudioSessionIdChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                audioSessionId: Int
            ) {
                applyAudioBoost(exo)
                applyNightModeDrc(exo)
            }

            override fun onVideoDecoderInitialized(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                lastDecoderName = decoderName
            }

            override fun onVideoInputFormatChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
            ) {
                lastVideoCodec = (format.sampleMimeType ?: format.codecs ?: "").substringAfter('/').uppercase()
                if (format.frameRate > 1f) {
                    lastVideoFps = format.frameRate
                    if (autoFrameRateEnabled) {
                        activeAfrHz = com.glint.tv.core.player.FrameRateMatcher.applyToWindow(this@PlayerActivity, format.frameRate, true)
                    }
                }
            }

            override fun onAudioInputFormatChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
            ) {
                lastAudioCodec = (format.sampleMimeType ?: format.codecs ?: "").substringAfter('/').uppercase()
                lastAudioChannels = format.channelCount.coerceAtLeast(0)
            }
        })
        exo.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (!isCurrentMedia(exo)) return
                if (binding.videoShutter.visibility == View.VISIBLE) {
                    binding.videoShutter.visibility = View.GONE
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!isCurrentMedia(exo)) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        val now = System.currentTimeMillis()
                        if (bufferingStallStartMs == 0L) {
                            bufferingStallStartMs = now
                            if (ttfbRecordedForCurrentEpisode) {
                                val decision = com.glint.tv.core.player.PlaybackSpeedPolicy.observeBuffering(
                                    playbackSpeed, requestedPlaybackSpeed, bufferingSpeedWindow, now
                                )
                                bufferingSpeedWindow = decision.nextWindow
                                if (decision.changed) {
                                    playbackSpeed = decision.speed
                                    exo.playbackParameters = PlaybackParameters(playbackSpeed)
                                    refreshSettingsPills()
                                    showInlineNotice("缓冲频繁，暂将倍速微调至 ${playbackSpeed}x", durationMs = 2200L)
                                }
                            }
                        }
                        showLoading("正在缓冲... ${formatSpeedText(currentSpeedBytesPerSec)}")
                    }
                    Player.STATE_READY -> {
                        if (bufferingStallStartMs > 0L && ttfbRecordedForCurrentEpisode) {
                            val stallSec = (System.currentTimeMillis() - bufferingStallStartMs) / 1000.0
                            if (stallSec >= 1.5) {
                                currentDetail?.siteKey?.let {
                                    GlintApp.instance.healthEngine.recordPlaybackTelemetry(it, addStallSec = stallSec)
                                }
                            }
                        }
                        bufferingStallStartMs = 0L
                        // Fake-preview / login-tip-video / truncated-sample guard:
                        // 1) Ultra-short (<25s) login/QR tip clip on non-short-drama content -> auto failover
                        // 2) Full movie (>=40 min) returning <7 min trial clip -> auto failover
                        val isShortDrama = currentDetail?.typeName?.contains("短剧") == true
                        val isUltraShortTipClip = !isShortDrama && exo.duration in 1_000L..25_000L
                        val isTruncatedMovieSample = !isShortDrama && expectedDurationMin >= 40 && exo.duration in 5_000L..420_000L
                        if ((isUltraShortTipClip || isTruncatedMovieSample) && altSources.isNotEmpty() && failoverAttempts < 4) {
                            val label = if (isUltraShortTipClip) {
                                "检测到网盘登录/异常短提示片（${exo.duration / 1000L}秒），自动切下一源..."
                            } else {
                                "检测到试看切片（${exo.duration / 60_000L}分钟），自动切正片源..."
                            }
                            Log.w(TAG, "Detected invalid clip (${exo.duration / 1000}s vs ${expectedDurationMin}m), switching source")
                            currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordFailure(it) }
                            attemptAutoFailover(label)
                            return
                        }
                        if (pendingSeekTargetMs >= 0L && kotlin.math.abs(exo.currentPosition - pendingSeekTargetMs) < 5_000L) {
                            pendingSeekTargetMs = -1L
                            pendingSeekExpireMs = 0L
                            pendingSeekAccumDeltaMs = 0L
                        }
                        isManualSourceSwitch = false
                        hideLoading()
                        if (!ttfbRecordedForCurrentEpisode && streamLoadStartMs > 0) {
                            ttfbRecordedForCurrentEpisode = true
                            val ttfb = System.currentTimeMillis() - streamLoadStartMs
                            currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordPlayTtfb(it, ttfb) }
                        }
                        if (pendingResumeMs > 0) {
                            val rawTarget = pendingResumeMs
                            pendingResumeMs = 0L
                            val prevDur = preSwitchDurationMs
                            preSwitchDurationMs = 0L
                            val fromSite = preSwitchSiteKey
                            preSwitchSiteKey = ""
                            val toSite = currentDetail?.siteKey.orEmpty()
                            val cachedOff = if (fromSite.isNotBlank() && toSite.isNotBlank()) {
                                sourceOffsetCache.getOffsetMs(canonicalKey, fromSite, toSite)
                            } else null
                            if (cachedOff == null && fromSite.isNotBlank() && toSite.isNotBlank() && prevDur > 300_000L && exo.duration > 300_000L) {
                                val delta = exo.duration - prevDur
                                if (kotlin.math.abs(delta) in 2_000L..120_000L) {
                                    sourceOffsetCache.recordOffset(canonicalKey, fromSite, toSite, delta)
                                }
                            }
                            val adjustedInput = if (cachedOff != null && exo.duration > 60_000L) {
                                (rawTarget + cachedOff).coerceIn(0L, (exo.duration - 10_000L).coerceAtLeast(0L))
                            } else {
                                rawTarget
                            }
                            val alignment = com.glint.tv.core.player.DurationAlignment.evaluateSwitch(adjustedInput, prevDur, exo.duration)
                            exo.seekTo(alignment.adjustedResumeMs)
                            syncDanmakuTo(alignment.adjustedResumeMs)
                            alignment.warningMessage?.let { showInlineNotice(it, durationMs = 2400L) }
                        } else if (!introSkippedForCurrentEp && exo.currentPosition < 2500L && exo.duration > 30_000L) {
                            val durSec = exo.duration / 1000.0
                            val hlsChapters = com.glint.tv.core.player.M3u8AdFilterProxy.getChaptersForUrl(lastStreamUrl)
                            val epNum = EpisodeMatcher.extractEpisodeNumber(currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()) ?: (activeEpisodeIndex + 1)
                            val learnedMarks = if (canonicalKey.isNotBlank()) chapterHistory.predictMarks(canonicalKey, epNum, durSec) else null
                            val hlsIntro = hlsChapters?.effectiveIntroEndSec(skipIntroSec, durSec)
                            val learnedIntro = learnedMarks?.effectiveIntroEndSec(0, durSec)
                            val targetIntroSec = when {
                                skipIntroSec > 0 && exo.duration > skipIntroSec * 3000L -> skipIntroSec.toDouble()
                                hlsIntro != null -> hlsIntro
                                learnedIntro != null -> learnedIntro
                                else -> null
                            }
                            if (targetIntroSec != null && targetIntroSec > 1.0) {
                                introSkippedForCurrentEp = true
                                val introMs = (targetIntroSec * 1000.0).toLong()
                                exo.seekTo(introMs)
                                syncDanmakuTo(introMs)
                                val label = when {
                                    skipIntroSec > 0 -> "已跳过 ${skipIntroSec} 秒片头"
                                    hlsIntro != null -> "已按章节自动跳过 ${targetIntroSec.toInt()} 秒片头"
                                    else -> "已按追剧习惯自动跳过 ${targetIntroSec.toInt()} 秒片头"
                                }
                                showInlineNotice(label)
                            }
                        }
                        updatePlayPauseLabel()
                        scheduleHideHud()
                    }
                    Player.STATE_ENDED -> {
                        bufferingStallStartMs = 0L
                        dismissNextEpOverlay(permanent = false)
                        saveHistoryNow(finished = true)
                        if (sleepTimerMode == SleepTimerMode.AFTER_EPISODE) {
                            showInlineNotice("本集已播完，睡眠定时退出", durationMs = 2000L)
                            mainHandler.postDelayed({ if (!isFinishing) finish() }, 1800L)
                            return
                        }
                        val eps = currentEpisodes()
                        if (activeEpisodeIndex + 1 < eps.size) {
                            switchEpisode(activeEpisodeIndex + 1, fromAutoEnd = true)
                        }
                    }
                    Player.STATE_IDLE -> {
                        bufferingStallStartMs = 0L
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlayPauseLabel()
                mediaSessionHelper?.updatePlaybackState(
                    isPlaying = isPlaying,
                    isBuffering = exo.playbackState == Player.STATE_BUFFERING,
                    positionMs = exo.currentPosition.coerceAtLeast(0L),
                    speed = playbackSpeed
                )
                val keepOn = isPlaying || (exo.playWhenReady && exo.playbackState == Player.STATE_BUFFERING)
                if (keepOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                if (binding.danmakuView.isPrepared) {
                    if (isPlaying) binding.danmakuView.resume() else binding.danmakuView.pause()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (!isCurrentMedia(exo)) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    lastVideoWidth = videoSize.width
                    lastVideoHeight = videoSize.height
                    nativeVideoAspectRatio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                    applyAspectMode()
                    updateStreamBadgeText()
                    currentDetail?.siteKey?.let {
                        GlintApp.instance.healthEngine.recordPlaybackTelemetry(it, observedHeight = videoSize.height)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!isCurrentMedia(exo)) return
                Log.w(TAG, "ExoPlayer error: ${error.errorCodeName} - ${error.message}")
                binding.videoShutter.visibility = View.GONE
                bufferingStallStartMs = 0L
                // Self-heal if 4K hardware tunneling is incompatible with this stream/SoC
                if (tunnelingEnabled && error.errorCode in listOf(
                        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                        PlaybackException.ERROR_CODE_DECODING_FAILED,
                        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
                    )
                ) {
                    tunnelingEnabled = false
                    showLoading("当前片源不兼容直出通道，自动回退常规硬解...")
                    recreatePlayerWithCurrentStream(effectivePlaybackPositionMs())
                    return
                }
                currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordFailure(it) }
                if (decoderMode != DecoderMode.SOFTWARE && error.errorCode in listOf(
                        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                        PlaybackException.ERROR_CODE_DECODING_FAILED
                    )
                ) {
                    decoderMode = DecoderMode.SOFTWARE
                    refreshSettingsPills()
                    showLoading("硬解失败，自动切换软件解码重试...")
                    recreatePlayerWithCurrentStream(effectivePlaybackPositionMs())
                    return
                }
                attemptAutoFailover("播放异常 (${error.errorCodeName})，自动切换备用直连源...")
            }
        })

        player = exo
        binding.playerView.player = exo
        applyAspectMode()
        applySubtitleStyle()
        binding.playerRoot.post { applyDanmakuAreaBounds() }
    }

    private fun applySubtitleStyle() {
        val s = GlintApp.instance.settings
        val style = when (s.subtitleStyle) {
            com.glint.tv.core.prefs.SubtitleStylePreset.CINEMA_OUTLINE -> CaptionStyleCompat(
                Color.WHITE,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                Color.BLACK,
                android.graphics.Typeface.DEFAULT_BOLD
            )
            com.glint.tv.core.prefs.SubtitleStylePreset.SOFT_BOX -> CaptionStyleCompat(
                Color.WHITE,
                0x8C0B0E14.toInt(),
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                Color.BLACK,
                android.graphics.Typeface.DEFAULT_BOLD
            )
            com.glint.tv.core.prefs.SubtitleStylePreset.HIGH_CONTRAST -> CaptionStyleCompat(
                0xFFFFE082.toInt(),
                0xB3090B10.toInt(),
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                Color.BLACK,
                android.graphics.Typeface.DEFAULT_BOLD
            )
        }
        binding.playerView.subtitleView?.apply {
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setStyle(style)
            setFixedTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, s.subtitleSizeSp)
            setBottomPaddingFraction(s.subtitleBottomFraction)
        }
    }

    private fun isSoftwareCodec(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains(".sw.")
    }

    private fun loadDetailThenPlay(siteKey: String, vodId: String, targetFlagName: String) {
        val site = GlintApp.instance.repoManager.getSite(siteKey)
        if (site == null) {
            android.widget.Toast.makeText(this, "历史源已失效，请在详情页选择其他源", android.widget.Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        showLoading("正在恢复播放进度...")
        lifecycleScope.launch {
            val detail = GlintApp.instance.spiderEngine.fetchDetail(site, vodId)
            if (detail == null || detail.flagGroups.isEmpty()) {
                android.widget.Toast.makeText(this@PlayerActivity, "无法加载该源剧集，请在详情页重新选源", android.widget.Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            currentDetail = detail
            if (targetFlagName.isNotBlank()) {
                val idx = detail.flagGroups.indexOfFirst { it.flagName == targetFlagName }
                if (idx >= 0) activeFlagIndex = idx
            }
            playCurrentEpisode()
        }
    }

    private fun currentEpisodes(): List<PlayEpisode> =
        currentDetail?.flagGroups?.getOrNull(activeFlagIndex)?.episodes.orEmpty()

    private fun bindEpisodeHeader(detail: VodDetail, groupName: String, ep: PlayEpisode) {
        binding.tvPlayerTitle.text = buildString {
            append(displayTitle.ifBlank { detail.title })
            if (seasonLabel.isNotBlank()) append(" · $seasonLabel")
            append(" · ${UiUtils.formatEpisodeLabel(ep.name, ep.index)}")
        }
        val cleanSite = UiUtils.cleanSiteLabel(detail.siteName).ifBlank { detail.siteName }
        val cleanGroup = UiUtils.cleanFlagLabel(groupName)
        binding.tvPlayerSubtitle.text = buildString {
            append(cleanSite)
            if (detail.repoTag.isNotBlank()) append(" · ${detail.repoTag}")
            if (cleanGroup.isNotBlank()) append(" · $cleanGroup")
        }
        binding.tvStreamBadge.text = "${decoderMode.label} · ${playbackSpeed}x"
    }

    private fun playCurrentEpisodeWithPreResolved(
        streamUrl: String,
        headers: Map<String, String>,
        danmakuUrl: String,
        subtitleUrl: String
    ) {
        val detail = currentDetail ?: return
        val group = detail.flagGroups.getOrNull(activeFlagIndex) ?: return
        val ep = group.episodes.getOrNull(activeEpisodeIndex) ?: return

        bindEpisodeHeader(detail, group.flagName, ep)
        mediaSessionHelper?.updateMetadata(
            displayTitle.ifBlank { detail.title },
            UiUtils.formatEpisodeLabel(ep.name, ep.index),
            player?.duration?.coerceAtLeast(0L) ?: 0L
        )
        fetchIntroSegmentsForCurrentEpisode(detail, ep)
        dismissNextEpOverlay(permanent = false)
        clearNextEpPreResolve()
        ttfbRecordedForCurrentEpisode = false
        streamLoadStartMs = System.currentTimeMillis()
        showLoading("无缝衔接全屏播放...")

        loadDanmakuForCurrentEpisode(danmakuUrl, ep.name)
        startMedia3Stream(streamUrl, headers, subtitleUrl)
    }

    private fun playCurrentEpisode() {
        val detail = currentDetail ?: return
        val group = detail.flagGroups.getOrNull(activeFlagIndex) ?: return
        val ep = group.episodes.getOrNull(activeEpisodeIndex) ?: return
        val site = GlintApp.instance.repoManager.getSite(detail.siteKey) ?: return

        bindEpisodeHeader(detail, group.flagName, ep)
        mediaSessionHelper?.updateMetadata(
            displayTitle.ifBlank { detail.title },
            UiUtils.formatEpisodeLabel(ep.name, ep.index),
            player?.duration?.coerceAtLeast(0L) ?: 0L
        )
        fetchIntroSegmentsForCurrentEpisode(detail, ep)
        dismissNextEpOverlay(permanent = false)

        // Reuse background pre-resolved next episode immediately if available!
        val cachedNext = preResolvedNextResult?.takeIf { preResolvedNextEpIndex == activeEpisodeIndex && it.url.isNotBlank() && !it.parseNeeded }
        clearNextEpPreResolve()
        if (cachedNext != null) {
            ttfbRecordedForCurrentEpisode = false
            streamLoadStartMs = System.currentTimeMillis()
            showLoading("秒切下一集...")
            loadDanmakuForCurrentEpisode(cachedNext.danmakuUrl, ep.name)
            startMedia3Stream(cachedNext.url, cachedNext.headers, cachedNext.subtitleUrl)
            return
        }

        resolveJob?.cancel()
        sniffer.cancel()
        val cleanSite = UiUtils.cleanSiteLabel(detail.siteName).ifBlank { detail.siteName }
        showLoading("正在解析 $cleanSite · ${detail.repoTag}...")
        ttfbRecordedForCurrentEpisode = false
        streamLoadStartMs = System.currentTimeMillis()

        resolveJob = lifecycleScope.launch {
            val resolved = GlintApp.instance.spiderEngine.resolvePlayUrl(site, group.flagName, ep.url)
            if (resolved.isPanCookieError) {
                attemptAutoFailover("拦截到隐蔽网盘源（已自动拉黑），正在切至备用直连源...")
                return@launch
            }
            if (resolved.url.isBlank() && resolved.jxUrl.isBlank()) {
                attemptAutoFailover(resolved.errorMessage.ifBlank { "解析失败，尝试切换备用源..." })
                return@launch
            }
            loadDanmakuForCurrentEpisode(resolved.danmakuUrl, ep.name)
            lastSubtitleUrl = resolved.subtitleUrl

            if (resolved.parseNeeded && resolved.jxUrl.isNotBlank()) {
                showLoading("正在嗅探高清视频流...")
                sniffer.sniff(resolved.jxUrl) { sniffedUrl, sniffHeaders ->
                    if (isFinishing || isDestroyed) return@sniff
                    if (!sniffedUrl.isNullOrBlank()) {
                        startMedia3Stream(sniffedUrl, resolved.headers + sniffHeaders, resolved.subtitleUrl)
                    } else if (resolved.url.startsWith("http", true)) {
                        startMedia3Stream(resolved.url, resolved.headers, resolved.subtitleUrl)
                    } else {
                        attemptAutoFailover("网页嗅探超时，尝试切换备用直连源...")
                    }
                }
            } else {
                // Lightweight ISO-BMFF MP4 head admission check rejects 200-OK HTML error pages before ExoPlayer fails
                val mp4Valid = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.glint.tv.core.player.MediaAdmissionGuard.verifyMp4Url(resolved.url, resolved.headers)
                }
                if (!mp4Valid) {
                    currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordFailure(it) }
                    attemptAutoFailover("检测到无效假视频页，自动切换备用直连源...")
                    return@launch
                }
                startMedia3Stream(resolved.url, resolved.headers, resolved.subtitleUrl)
            }
        }
    }

    private fun effectivePlaybackPositionMs(): Long {
        val cur = player?.currentPosition ?: 0L
        return if (cur > 0L) cur else pendingResumeMs.coerceAtLeast(0L)
    }

    private fun startMedia3Stream(url: String, headers: Map<String, String>, subtitleUrl: String, seamless: Boolean = false) {
        if (isFinishing || isDestroyed) return
        preventiveSwitchJob?.cancel()
        preventiveSwitchJob = null
        lastStreamUrl = url
        lastStreamHeaders = headers
        lastSubtitleUrl = subtitleUrl
        bufferSlopeMonitor.reset()
        mediaGeneration++
        val mediaId = "$canonicalKey:$activeEpisodeIndex:$mediaGeneration"
        activeMediaId = mediaId
        if (!seamless) {
            binding.videoShutter.visibility = View.VISIBLE
        }

        val playUrl = if (adFilterEnabled) M3u8AdFilterProxy.wrapUrl(url, headers) else url
        val okFactory = OkHttpDataSource.Factory(OkHttp.player())
        // Always pass upstream headers (Referer/Cookie/Origin/UA) because proxied playlists reference upstream CDN segments & keys directly!
        val safeHeaders = headers.filterKeys { !it.equals("Host", ignoreCase = true) }
        if (safeHeaders.isNotEmpty()) {
            okFactory.setDefaultRequestProperties(safeHeaders)
        }
        val warmFactory = com.glint.tv.core.player.GlintMediaDataSource.Factory(okFactory)
        val dataSourceFactory = DefaultDataSource.Factory(this, warmFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)

        val itemBuilder = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(Uri.parse(playUrl))
        if (playUrl.contains("/m3u8?") || M3u8AdFilterProxy.isProxyableM3u8(url)) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        } else if (url.substringBefore('?').endsWith(".mpd", true)) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
        }
        val effectiveSubUri = resolveEffectiveSubtitleUri(subtitleUrl)
        if (effectiveSubUri != null) {
            val subMime = when {
                subtitleUrl.contains(".vtt", true) -> MimeTypes.TEXT_VTT
                subtitleUrl.contains(".ass", true) || subtitleUrl.contains(".ssa", true) -> MimeTypes.TEXT_SSA
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val subConfig = MediaItem.SubtitleConfiguration.Builder(effectiveSubUri)
                .setMimeType(subMime)
                .setLanguage("zh")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            itemBuilder.setSubtitleConfigurations(listOf(subConfig))
        }

        val mediaSource = mediaSourceFactory.createMediaSource(itemBuilder.build())
        val exo = player ?: run {
            initExoPlayer()
            player!!
        }
        bufferingStallStartMs = System.currentTimeMillis()
        lastBufferedPosMs = -1L
        lastBufferAdvanceMs = System.currentTimeMillis()
        requestAudioFocus()
        // Zero-double-buffer resume: pass startPositionMs directly into ExoPlayer when no cross-source alignment delta needs measuring
        if (pendingResumeMs > 0L && preSwitchDurationMs == 0L) {
            val directStart = pendingResumeMs
            pendingResumeMs = 0L
            exo.setMediaSource(mediaSource, directStart)
            syncDanmakuTo(directStart)
        } else {
            exo.setMediaSource(mediaSource)
        }
        exo.prepare()
        exo.playWhenReady = true
        // Auto-apply persisted non-zero subtitle offset once when a fresh external subtitle URL loads
        val persistedSubOffset = GlintApp.instance.settings.subtitleOffsetMs
        if (subtitleUrl.startsWith("http", true) && persistedSubOffset != 0L &&
            (shiftedSubtitleSourceUrl != subtitleUrl || shiftedSubtitleAppliedOffsetMs != persistedSubOffset)
        ) {
            applyExternalSubtitleOffset(0L, silent = true)
        }
    }

    private fun clearShiftedSubtitleTemp() {
        shiftedSubtitleTempFile?.delete()
        shiftedSubtitleTempFile = null
        shiftedSubtitleSourceUrl = ""
        shiftedSubtitleAppliedOffsetMs = 0L
    }

    private fun resolveEffectiveSubtitleUri(subtitleUrl: String): Uri? {
        if (!subtitleUrl.startsWith("http", true) && !subtitleUrl.startsWith("file://", true)) return null
        val shifted = shiftedSubtitleTempFile
        val offset = GlintApp.instance.settings.subtitleOffsetMs
        if (shifted != null && shifted.isFile && offset != 0L &&
            shiftedSubtitleSourceUrl == subtitleUrl && shiftedSubtitleAppliedOffsetMs == offset
        ) {
            return Uri.fromFile(shifted)
        }
        return Uri.parse(subtitleUrl)
    }

    private fun applyExternalSubtitleOffset(deltaMs: Long, silent: Boolean = false) {
        val s = GlintApp.instance.settings
        val next = (s.subtitleOffsetMs + deltaMs).coerceIn(-10_000L, 10_000L)
        s.subtitleOffsetMs = next
        val sign = if (next > 0) "+" else ""
        val secStr = String.format(Locale.US, "%s%.1fs", sign, next / 1000.0)
        val targetSubUrl = lastSubtitleUrl
        if (!targetSubUrl.startsWith("http", true) && !targetSubUrl.startsWith("file://", true)) {
            if (!silent) showInlineNotice("外挂字幕偏移已设为 $secStr（加载外挂 .srt/.vtt 后生效）")
            return
        }
        if (next == 0L) {
            clearShiftedSubtitleTemp()
            val pos = effectivePlaybackPositionMs()
            pendingResumeMs = pos
            startMedia3Stream(lastStreamUrl, lastStreamHeaders, targetSubUrl, seamless = true)
            if (!silent) showInlineNotice("字幕时间偏移已归零")
            return
        }
        if (!silent) showInlineNotice("正在应用字幕偏移 $secStr...")
        lifecycleScope.launch {
            val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val rawBytes: ByteArray = if (targetSubUrl.startsWith("file://", true)) {
                        val path = Uri.parse(targetSubUrl).path ?: return@runCatching null
                        java.io.File(path).takeIf { it.isFile }?.readBytes() ?: return@runCatching null
                    } else {
                        val req = okhttp3.Request.Builder().url(targetSubUrl).build()
                        OkHttp.client(8000L).newCall(req).execute().use { res ->
                            if (res.isSuccessful) res.body?.bytes() else null
                        } ?: return@runCatching null
                    }
                    val text = com.glint.tv.core.player.SubtitleEncodingHelper.decodeToUtf8(rawBytes).text
                    val shiftedText = com.glint.tv.core.player.SubtitleTimeShifter.shift(text, next)
                    val ext = if (targetSubUrl.contains(".vtt", true)) "vtt" else "srt"
                    val out = java.io.File(cacheDir, "glint_shifted_sub.$ext")
                    out.writeText(shiftedText, Charsets.UTF_8)
                    out
                }.getOrNull()
            }
            if (isFinishing || isDestroyed || lastSubtitleUrl != targetSubUrl) return@launch
            if (file != null) {
                shiftedSubtitleTempFile = file
                shiftedSubtitleSourceUrl = targetSubUrl
                shiftedSubtitleAppliedOffsetMs = next
                val pos = effectivePlaybackPositionMs()
                pendingResumeMs = pos
                startMedia3Stream(lastStreamUrl, lastStreamHeaders, targetSubUrl, seamless = true)
                if (!silent) showInlineNotice("字幕偏移已生效：$secStr")
            } else if (!silent) {
                showInlineNotice("外挂字幕下载失败，保持原偏移")
            }
        }
    }

    private fun applyAudioBoost(exo: ExoPlayer?) {
        val gainMb = audioBoostLevel.gainMillibels
        val sessionId = exo?.audioSessionId ?: C.AUDIO_SESSION_ID_UNSET
        if (gainMb <= 0 || sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId <= 0) {
            releaseLoudnessEnhancer()
            return
        }
        runCatching {
            val existing = loudnessEnhancer
            if (existing == null) {
                loudnessEnhancer = android.media.audiofx.LoudnessEnhancer(sessionId).apply {
                    setTargetGain(gainMb)
                    enabled = true
                }
            } else {
                existing.setTargetGain(gainMb)
                existing.enabled = true
            }
        }.onFailure {
            releaseLoudnessEnhancer()
        }
    }

    private fun releaseLoudnessEnhancer() {
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
    }

    private fun applyNightModeDrc(exo: ExoPlayer?): Boolean {
        val sessionId = exo?.audioSessionId ?: C.AUDIO_SESSION_ID_UNSET
        return nightModeController.apply(sessionId, nightModeEnabled)
    }

    private fun stepAudioDelay(deltaMs: Int) {
        applyAudioDelayMs(audioDelayProcessor.stepDelayMs(deltaMs))
    }

    private fun applyAudioDelayMs(targetMs: Int) {
        val clamped = targetMs.coerceIn(
            com.glint.tv.core.player.AudioDelayProcessor.MIN_DELAY_MS,
            com.glint.tv.core.player.AudioDelayProcessor.MAX_DELAY_MS
        )
        audioDelayProcessor.setDelayMs(clamped)
        GlintApp.instance.settings.audioDelayMs = clamped
        val pos = effectivePlaybackPositionMs()
        if (lastStreamUrl.isNotBlank()) {
            recreatePlayerWithCurrentStream(pos)
        }
        val label = if (clamped == 0) "已恢复音画默认同步" else String.format(Locale.US, "音画延迟已调整为 %+dms", clamped)
        showInlineNotice(label)
    }

    private fun fetchIntroSegmentsForCurrentEpisode(detail: VodDetail, ep: PlayEpisode) {
        introSkipJob?.cancel()
        introSegments = emptyList()
        activeIntroSegment = null
        binding.tvIntroSkipPill.visibility = View.GONE
        if (!GlintApp.instance.settings.introSkipApiEnabled) return
        val isAnime = detail.typeName.contains("动漫") || detail.typeName.contains("番剧") || detail.typeName.contains("动画")
        val epNum = EpisodeMatcher.extractEpisodeNumber(ep.name) ?: (ep.index + 1)
        introSkipJob = lifecycleScope.launch {
            val found = com.glint.tv.core.player.IntroSkipService.lookupSegments(
                title = displayTitle.ifBlank { detail.title },
                episodeNumber = epNum,
                isAnimeHint = isAnime
            )
            if (!isFinishing && !isDestroyed && found.isNotEmpty()) {
                introSegments = found
            }
        }
    }

    private fun performIntroSkip(): Boolean {
        val seg = activeIntroSegment ?: return false
        val exo = player ?: return false
        exo.seekTo(seg.endMs)
        syncDanmakuTo(seg.endMs)
        activeIntroSegment = null
        binding.tvIntroSkipPill.visibility = View.GONE
        showInlineNotice("已精准${seg.type.label} → ${UiUtils.formatDuration(seg.endMs)}")
        return true
    }

    private fun openExternalPlayerDrawer() {
        if (lastStreamUrl.isBlank()) {
            showInlineNotice("当前尚未解析出可外呼的视频地址")
            return
        }
        val targets = com.glint.tv.core.player.ExternalPlayerHelper.detectInstalledPlayers(this)
        val titleStr = binding.tvPlayerTitle.text?.toString().orEmpty().ifBlank { displayTitle }
        val posMs = effectivePlaybackPositionMs()
        binding.tvDrawerTitle.text = "选择外部播放器"
        if (binding.rvDrawerList.layoutManager == null) {
            binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        }
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(
            items = targets.map { "📺 ${it.label}" },
            selectedIdx = -1
        ) { idx ->
            val picked = targets.getOrNull(idx) ?: return@SimpleDrawerAdapter
            binding.sideDrawer.visibility = View.GONE
            player?.pause()
            saveHistoryNow()
            runCatching {
                val launchIntent = com.glint.tv.core.player.ExternalPlayerHelper.buildLaunchIntent(
                    target = picked,
                    streamUrl = lastStreamUrl,
                    title = titleStr,
                    headers = lastStreamHeaders,
                    positionMs = posMs,
                    subtitleUrl = lastSubtitleUrl
                )
                externalPlayerLauncher.launch(launchIntent)
            }.onFailure {
                showInlineNotice("未找到可打开此视频流的外部播放器")
            }
        }
        openSideDrawerCleanly(0)
    }

    private fun openOnlineSubtitleSearchDrawer() {
        val queryTitle = displayTitle.ifBlank { currentDetail?.title.orEmpty() }
        if (queryTitle.isBlank()) {
            showInlineNotice("当前影片无片名，无法搜索在线字幕")
            return
        }
        binding.tvDrawerTitle.text = "正在搜索中文字幕..."
        if (binding.rvDrawerList.layoutManager == null) {
            binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        }
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(listOf("🔍 正在检索伪射手 / 字幕库..."), -1) {}
        openSideDrawerCleanly(0)
        lifecycleScope.launch {
            val found = com.glint.tv.core.player.OnlineSubtitleSearcher.search(queryTitle, year)
            if (isFinishing || isDestroyed) return@launch
            if (found.isEmpty()) {
                binding.tvDrawerTitle.text = "在线中文字幕"
                binding.rvDrawerList.adapter = SimpleDrawerAdapter(
                    listOf("未检索到匹配字幕（可通过手机控制台上传本地 .srt/.ass）"),
                    -1
                ) { binding.sideDrawer.visibility = View.GONE }
                openSideDrawerCleanly(0)
                return@launch
            }
            binding.tvDrawerTitle.text = "在线字幕（点击下载挂载）"
            binding.rvDrawerList.adapter = SimpleDrawerAdapter(
                items = found.map { "[${it.source}] ${it.title}" },
                selectedIdx = -1
            ) { idx ->
                val picked = found.getOrNull(idx) ?: return@SimpleDrawerAdapter
                binding.sideDrawer.visibility = View.GONE
                showInlineNotice("正在下载并自动转码字幕...")
                lifecycleScope.launch downloadSub@{
                    val dl = com.glint.tv.core.player.OnlineSubtitleSearcher.downloadAndNormalize(this@PlayerActivity, picked)
                    if (isFinishing || isDestroyed) return@downloadSub
                    if (dl == null) {
                        showInlineNotice("该字幕包下载或解压失败，请尝试下一条")
                        return@downloadSub
                    }
                    val curPos = effectivePlaybackPositionMs()
                    val fileUrl = android.net.Uri.fromFile(dl.file).toString()
                    lastSubtitleUrl = fileUrl
                    pendingResumeMs = curPos
                    showInlineNotice("已挂载字幕（识别编码 ${dl.charset}，已转 UTF-8）", durationMs = 2400L)
                    startMedia3Stream(lastStreamUrl, lastStreamHeaders, fileUrl)
                }
            }
            openSideDrawerCleanly(0)
        }
    }

    private fun updateStatsOverlay() {
        if (!statsOverlayVisible) return
        val exo = player
        val bufAheadSec = if (exo != null && exo.bufferedPosition >= exo.currentPosition) {
            (exo.bufferedPosition - exo.currentPosition) / 1000.0
        } else 0.0
        val fpsStr = if (lastVideoFps > 1f) String.format(Locale.US, "%.2f fps", lastVideoFps) else "--"
        val afrStr = activeAfrHz?.let { String.format(Locale.US, " (AFR %.2fHz)", it) } ?: ""
        val resStr = if (lastVideoWidth > 0 && lastVideoHeight > 0) "${lastVideoWidth}×${lastVideoHeight}" else "--"
        val chStr = if (lastAudioChannels > 0) "${lastAudioChannels}ch" else "--"
        val drcTag = if (nightModeEnabled && nightModeController.isActive) " · 夜间DRC" else ""
        val delayTag = if (audioDelayProcessor.delayMs != 0) String.format(Locale.US, " · 延迟 %+dms", audioDelayProcessor.delayMs) else ""
        val tunnelTag = if (tunnelingEnabled) " · 直出通道" else ""
        val cdnHost = runCatching { Uri.parse(lastStreamUrl).host.orEmpty() }.getOrDefault("")
        val srcLabel = currentDetail?.let {
            val s = UiUtils.cleanSiteLabel(it.siteName).ifBlank { it.siteName }
            "$s · ${it.repoTag}"
        } ?: "直连投屏"
        val speedStr = if (currentSpeedBytesPerSec >= 0L) formatSpeedText(currentSpeedBytesPerSec) else "--"
        binding.tvStatsOverlay.text = buildString {
            appendLine("VIDEO  $resStr · $fpsStr$afrStr · ${lastVideoCodec.ifEmpty { "--" }}")
            appendLine("AUDIO  ${lastAudioCodec.ifEmpty { "--" }} · $chStr · 增音 ${audioBoostLevel.label}$drcTag$delayTag")
            appendLine("DECODER  ${lastDecoderName.ifEmpty { decoderMode.label }}$tunnelTag · 丢帧 $totalDroppedFrames")
            appendLine("BUFFER  ${String.format(Locale.US, "%.1fs", bufAheadSec)} · 网速 $speedStr · 倍速 ${playbackSpeed}x")
            append("SOURCE  $srcLabel${if (cdnHost.isNotBlank()) " · $cdnHost" else ""} · 去广告 ${M3u8AdFilterProxy.getTotalRemovedSegments()}片")
        }
    }

    /**
     * Preventive keep-playing failover (`retainCurrent` pattern from PandaTv):
     * Resolves & warms a backup source silently in background WITHOUT stopping current playback.
     * Switches seamlessly only if the backup resolves & passes admission; otherwise current stream continues.
     */
    private fun startPreventiveBackgroundSwitch() {
        if (preventiveSwitchJob?.isActive == true) return
        val now = System.currentTimeMillis()
        val budget = switchBudgetTracker.evaluateAutoSwitch(now)
        if (!budget.allowed || failoverAttempts >= 4) return
        val currentSiteKey = currentDetail?.siteKey
        val nextAlt = altSources.firstOrNull {
            it.siteKey != currentSiteKey &&
                it.siteKey !in failedSitesThisEp &&
                !switchBudgetTracker.isSiteInCooldown(it.siteKey, now)
        } ?: return
        val site = GlintApp.instance.repoManager.getSite(nextAlt.siteKey) ?: return
        val currentEpName = currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()
        val currentEpIdx = activeEpisodeIndex

        preventiveSwitchJob = lifecycleScope.launch {
            val detail = GlintApp.instance.spiderEngine.fetchDetail(site, nextAlt.vodId, timeoutMs = 6000L)
            if (isFinishing || isDestroyed || detail == null || detail.flagGroups.isEmpty()) return@launch
            val group = detail.flagGroups.first()
            val matchedIdx = EpisodeMatcher.matchEpisodeIndex(currentEpName, currentEpIdx, group.episodes)
            val ep = group.episodes.getOrNull(matchedIdx) ?: return@launch
            val resolved = GlintApp.instance.spiderEngine.resolvePlayUrl(site, group.flagName, ep.url, timeoutMs = 7000L)
            if (isFinishing || isDestroyed) return@launch
            if (resolved.isPanCookieError || resolved.parseNeeded || resolved.url.isBlank()) return@launch
            val mp4Ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.glint.tv.core.player.MediaAdmissionGuard.verifyMp4Url(resolved.url, resolved.headers)
            }
            if (!mp4Ok || isFinishing || isDestroyed) return@launch
            if (adFilterEnabled) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    M3u8AdFilterProxy.prewarmUrl(resolved.url, resolved.headers)
                }
            }
            if (isFinishing || isDestroyed) return@launch
            // Switch cleanly at the exact live playback timestamp!
            val livePos = effectivePlaybackPositionMs()
            preSwitchDurationMs = (player?.duration ?: 0L).coerceAtLeast(0L)
            preSwitchSiteKey = currentSiteKey.orEmpty()
            failoverAttempts++
            if (!currentSiteKey.isNullOrBlank()) failedSitesThisEp.add(currentSiteKey)
            switchBudgetTracker.recordAutoSwitch(System.currentTimeMillis(), currentSiteKey)
            clearNextEpPreResolve()
            clearShiftedSubtitleTemp()
            currentDetail = detail
            activeFlagIndex = 0
            activeEpisodeIndex = matchedIdx
            pendingResumeMs = livePos
            bindEpisodeHeader(detail, group.flagName, ep)
            val cleanSwSite = UiUtils.cleanSiteLabel(detail.siteName).ifBlank { detail.siteName }
            showInlineNotice("检测到缓冲走低，已无感切至高速源 $cleanSwSite · ${detail.repoTag}", durationMs = 2400L)
            startMedia3Stream(resolved.url, resolved.headers, resolved.subtitleUrl, seamless = true)
        }
    }

    private fun recreatePlayerWithCurrentStream(resumePos: Long) {
        pendingResumeMs = resumePos
        initExoPlayer()
        if (lastStreamUrl.isNotBlank()) {
            startMedia3Stream(lastStreamUrl, lastStreamHeaders, lastSubtitleUrl)
        }
    }

    private fun attemptAutoFailover(reason: String) {
        // Safe rollback if user manually switched to a bad source while a working source was playing
        if (isManualSourceSwitch && rollbackDetail != null && rollbackStreamUrl.isNotBlank()) {
            isManualSourceSwitch = false
            val prevDetail = rollbackDetail!!
            currentDetail = prevDetail
            activeFlagIndex = rollbackFlagIndex
            activeEpisodeIndex = rollbackEpisodeIndex
            pendingResumeMs = rollbackResumeMs
            val group = prevDetail.flagGroups.getOrNull(activeFlagIndex)
            val ep = group?.episodes?.getOrNull(activeEpisodeIndex)
            if (group != null && ep != null) bindEpisodeHeader(prevDetail, group.flagName, ep)
            val cleanPrevSite = UiUtils.cleanSiteLabel(prevDetail.siteName).ifBlank { prevDetail.siteName }
            showInlineNotice("目标源不可用，已自动退回原源 $cleanPrevSite · ${prevDetail.repoTag}", durationMs = 2400L)
            startMedia3Stream(rollbackStreamUrl, rollbackStreamHeaders, rollbackSubtitleUrl)
            return
        }
        val now = System.currentTimeMillis()
        val budget = switchBudgetTracker.evaluateAutoSwitch(now, isFatalError = true)
        val currentSiteKey = currentDetail?.siteKey
        if (!currentSiteKey.isNullOrBlank()) failedSitesThisEp.add(currentSiteKey)
        val nextAlt = altSources.firstOrNull {
            it.siteKey != currentSiteKey &&
                it.siteKey !in failedSitesThisEp &&
                !switchBudgetTracker.isSiteInCooldown(it.siteKey, now)
        } ?: altSources.firstOrNull {
            it.siteKey != currentSiteKey && it.siteKey !in failedSitesThisEp
        }
        if (nextAlt != null && budget.allowed && failoverAttempts < 4) {
            failoverAttempts++
            switchBudgetTracker.recordAutoSwitch(now, currentSiteKey)
            val savedPos = effectivePlaybackPositionMs()
            preSwitchDurationMs = (player?.duration ?: 0L).coerceAtLeast(0L)
            preSwitchSiteKey = currentSiteKey.orEmpty()
            val cleanAlt = UiUtils.cleanSiteLabel(nextAlt.siteName).ifBlank { nextAlt.siteName }
            showLoading("$reason ($cleanAlt · ${nextAlt.repoTag})")
            switchToAlternativeSource(nextAlt, savedPos)
        } else {
            hideLoading()
            showHud()
            val suffix = if (!budget.allowed && budget.reason != null) "（${budget.reason}，可点下方「换源」）" else "（可点击下方「换源」）"
            showInlineNotice("$reason$suffix", durationMs = 2600L)
        }
    }

    private fun switchToAlternativeSource(target: SourceVodRef, resumePosMs: Long) {
        clearNextEpPreResolve()
        clearShiftedSubtitleTemp()
        val cleanTarget = UiUtils.cleanSiteLabel(target.siteName).ifBlank { target.siteName }
        val site = GlintApp.instance.repoManager.getSite(target.siteKey)
        if (site == null) {
            failedSitesThisEp.add(target.siteKey)
            attemptAutoFailover("$cleanTarget · ${target.repoTag} 已被移除，继续切换...")
            return
        }
        val currentEpName = currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()
        resolveJob?.cancel()
        sniffer.cancel()
        player?.stop()
        showLoading("正在切换至 $cleanTarget · ${target.repoTag}...")
        resolveJob = lifecycleScope.launch {
            val detail = GlintApp.instance.spiderEngine.fetchDetail(site, target.vodId)
            if (isFinishing || isDestroyed) return@launch
            if (detail == null || detail.flagGroups.isEmpty()) {
                failedSitesThisEp.add(target.siteKey)
                attemptAutoFailover("$cleanTarget · ${target.repoTag} 无直连线路，继续切换...")
                return@launch
            }
            currentDetail = detail
            activeFlagIndex = 0
            val newEps = detail.flagGroups.first().episodes
            // Align by normalized episode number instead of blind index!
            activeEpisodeIndex = EpisodeMatcher.matchEpisodeIndex(currentEpName, activeEpisodeIndex, newEps)
            pendingResumeMs = resumePosMs
            playCurrentEpisode()
        }
    }

    private fun switchEpisode(newIndex: Int, fromAutoEnd: Boolean = false) {
        val eps = currentEpisodes()
        if (newIndex !in eps.indices) {
            showInlineNotice(if (newIndex < 0) "已经是第一集" else "已经是最后一集")
            return
        }
        if (!fromAutoEnd && newIndex == activeEpisodeIndex + 1 && canonicalKey.isNotBlank()) {
            val exo = player
            val durSec = (exo?.duration ?: 0L) / 1000.0
            val posSec = (exo?.currentPosition ?: 0L) / 1000.0
            val remainSec = durSec - posSec
            if (durSec >= 300.0 && remainSec in 20.0..240.0) {
                val epNum = EpisodeMatcher.extractEpisodeNumber(eps.getOrNull(activeEpisodeIndex)?.name.orEmpty()) ?: (activeEpisodeIndex + 1)
                chapterHistory.recordClosing(canonicalKey, epNum, durSec, remainSec)
            }
        }
        saveHistoryNow()
        mainHandler.removeCallbacks(commitSeekRunnable)
        pendingSeekTargetMs = -1L
        pendingSeekExpireMs = 0L
        pendingSeekAccumDeltaMs = 0L
        preSwitchDurationMs = 0L
        openingSeekDetector.clear()
        switchBudgetTracker.resetForNewEpisode()
        failedSitesThisEp.clear()
        clearShiftedSubtitleTemp()
        activeEpisodeIndex = newIndex
        pendingResumeMs = 0L
        failoverAttempts = 0
        isManualSourceSwitch = false
        introSkippedForCurrentEp = false
        nextEpCountdownCancelledForEp = -1
        binding.sideDrawer.visibility = View.GONE
        playCurrentEpisode()
    }

    private fun openEpisodesDrawer() {
        val eps = currentEpisodes()
        binding.tvDrawerTitle.text = "选集 · 共 ${eps.size} 集"
        binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(
            items = eps.map { it.name },
            selectedIdx = activeEpisodeIndex
        ) { idx -> switchEpisode(idx) }
        binding.rvDrawerList.scrollToPosition((activeEpisodeIndex - 2).coerceAtLeast(0))
        openSideDrawerCleanly(focusIndex = activeEpisodeIndex)
    }

    private fun openSourcesDrawer() {
        val list = mutableListOf<Pair<String, () -> Unit>>()
        var activeDrawerIdx = -1
        val detail = currentDetail
        val currentEpName = currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()
        if (detail != null && detail.flagGroups.size > 1) {
            detail.flagGroups.forEachIndexed { idx, fg ->
                val isCurLine = idx == activeFlagIndex
                if (isCurLine && activeDrawerIdx < 0) activeDrawerIdx = list.size
                val mark = if (isCurLine) "（当前）" else ""
                list.add("本源线路 · ${UiUtils.cleanFlagLabel(fg.flagName)}$mark" to {
                    val pos = player?.currentPosition ?: 0L
                    clearNextEpPreResolve()
                    clearShiftedSubtitleTemp()
                    activeFlagIndex = idx
                    activeEpisodeIndex = EpisodeMatcher.matchEpisodeIndex(currentEpName, activeEpisodeIndex, fg.episodes)
                    pendingResumeMs = pos
                    binding.sideDrawer.visibility = View.GONE
                    playCurrentEpisode()
                })
            }
        }
        for (src in altSources) {
            val lat = GlintApp.instance.healthEngine.getLatencyMs(src.siteKey).takeIf { it > 0 } ?: src.latencyMs
            val latText = if (lat > 0) " · ${UiUtils.formatLatency(lat)}" else ""
            val qText = src.qualityLabel.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""
            val isCur = src.siteKey == detail?.siteKey
            if (isCur) activeDrawerIdx = list.size
            val cleanSite = UiUtils.cleanSiteLabel(src.siteName).ifBlank { src.siteName }
            val label = "$cleanSite · ${src.repoTag}$qText$latText" + if (isCur) "（当前）" else ""
            list.add(label to {
                if (!isCur) {
                    val pos = player?.currentPosition ?: 0L
                    // Snapshot working source for automatic safe rollback if target source fails
                    if (currentDetail != null && lastStreamUrl.isNotBlank()) {
                        rollbackDetail = currentDetail
                        rollbackFlagIndex = activeFlagIndex
                        rollbackEpisodeIndex = activeEpisodeIndex
                        rollbackStreamUrl = lastStreamUrl
                        rollbackStreamHeaders = lastStreamHeaders
                        rollbackSubtitleUrl = lastSubtitleUrl
                        rollbackResumeMs = pos
                        isManualSourceSwitch = true
                    }
                    binding.sideDrawer.visibility = View.GONE
                    failoverAttempts = 0
                    switchToAlternativeSource(src, pos)
                } else {
                    binding.sideDrawer.visibility = View.GONE
                }
            })
        }
        // Keep destructive permanent-blacklist action at the BOTTOM so MENU+OK never blacklists a working source by mistake
        if (detail != null) {
            val cleanCurSite = UiUtils.cleanSiteLabel(detail.siteName).ifBlank { detail.siteName }
            list.add("屏蔽当前源 $cleanCurSite · ${detail.repoTag} 并切下一源" to {
                val site = GlintApp.instance.repoManager.getSite(detail.siteKey)
                if (site != null) {
                    com.glint.tv.core.config.PanFilter.markRuntimePanSite(site.api)
                    GlintApp.instance.repoManager.removeRuntimeLearnedPanSites()
                }
                GlintApp.instance.healthEngine.recordFailure(detail.siteKey)
                altSources.removeAll { it.siteKey == detail.siteKey }
                binding.sideDrawer.visibility = View.GONE
                val nextAlt = altSources.firstOrNull()
                if (nextAlt != null) {
                    val pos = (player?.currentPosition ?: pendingResumeMs).coerceAtLeast(0L)
                    failoverAttempts = 0
                    isManualSourceSwitch = false
                    showInlineNotice("已永久屏蔽 [${detail.repoTag}] $cleanCurSite，正在切下一源...", durationMs = 2200L)
                    switchToAlternativeSource(nextAlt, pos)
                } else {
                    showInlineNotice("已永久屏蔽 [${detail.repoTag}] $cleanCurSite（暂无其他备用源）", durationMs = 2600L)
                }
            })
        }

        binding.tvDrawerTitle.text = "切换线路与跨仓源"
        binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(
            items = list.map { it.first },
            selectedIdx = activeDrawerIdx
        ) { idx -> list.getOrNull(idx)?.second?.invoke() }
        openSideDrawerCleanly(focusIndex = activeDrawerIdx.coerceAtLeast(0))
    }

    private fun openTracksDrawer(focusIndex: Int = 0) {
        val exo = player ?: return
        val selector = trackSelector ?: return
        val tracks = exo.currentTracks
        val list = mutableListOf<Pair<String, () -> Unit>>()

        var audioCount = 0
        var subCount = 0
        for (group in tracks.groups) {
            val type = group.type
            if (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val fmt = group.getTrackFormat(i)
                val selectedMark = if (group.isTrackSelected(i)) " ✓" else ""
                if (type == C.TRACK_TYPE_AUDIO) {
                    audioCount++
                    val lang = fmt.language?.uppercase() ?: "音轨$audioCount"
                    val ch = if (fmt.channelCount > 0) " · ${fmt.channelCount}ch" else ""
                    val label = "🔊 音轨 · ${fmt.label ?: lang}$ch$selectedMark"
                    list.add(label to {
                        selector.setParameters(
                            selector.buildUponParameters()
                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        )
                        if (!fmt.language.isNullOrBlank()) {
                            preferredAudioLang = fmt.language!!
                            saveCurrentWorkPrefs()
                        }
                        binding.sideDrawer.visibility = View.GONE
                    })
                } else {
                    subCount++
                    val lang = fmt.language?.uppercase() ?: "字幕$subCount"
                    val label = "💬 字幕 · ${fmt.label ?: lang}$selectedMark"
                    list.add(label to {
                        selector.setParameters(
                            selector.buildUponParameters()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        )
                        subtitlesDisabled = false
                        if (!fmt.language.isNullOrBlank()) {
                            preferredTextLang = fmt.language!!
                        }
                        saveCurrentWorkPrefs()
                        binding.sideDrawer.visibility = View.GONE
                    })
                }
            }
        }
        if (subCount > 0) {
            list.add("💬 关闭字幕" to {
                selector.setParameters(
                    selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                )
                subtitlesDisabled = true
                saveCurrentWorkPrefs()
                binding.sideDrawer.visibility = View.GONE
            })
        }
        val s = GlintApp.instance.settings
        val subSizeIdx = list.size
        list.add("🔤 字幕字号：${s.subtitleSizeSp.toInt()}sp（点按切换）" to {
            s.subtitleSizeSp = when {
                s.subtitleSizeSp < 20f -> 22f
                s.subtitleSizeSp < 24f -> 26f
                s.subtitleSizeSp < 28f -> 30f
                else -> 18f
            }
            applySubtitleStyle()
            openTracksDrawer(focusIndex = subSizeIdx)
        })
        val posLabel = when {
            s.subtitleBottomFraction <= 0.065f -> "贴底"
            s.subtitleBottomFraction <= 0.12f -> "标准"
            else -> "偏高"
        }
        val subPosIdx = list.size
        list.add("↕ 字幕高度：$posLabel（点按切换）" to {
            s.subtitleBottomFraction = when {
                s.subtitleBottomFraction <= 0.065f -> 0.10f
                s.subtitleBottomFraction <= 0.12f -> 0.16f
                else -> 0.05f
            }
            applySubtitleStyle()
            openTracksDrawer(focusIndex = subPosIdx)
        })
        val subStyleIdx = list.size
        list.add("🎨 字幕样式：${s.subtitleStyle.label}（点按切换）" to {
            s.subtitleStyle = s.subtitleStyle.next()
            applySubtitleStyle()
            openTracksDrawer(focusIndex = subStyleIdx)
        })
        list.add("🔍 在线搜中文字幕（伪射手 / 字幕库）" to {
            openOnlineSubtitleSearchDrawer()
        })
        val offsetSecLabel = String.format(Locale.US, "%+.1fs", s.subtitleOffsetMs / 1000.0)
        val subEarlyIdx = list.size
        list.add("⏪ 外挂字幕提前 0.5s（当前 $offsetSecLabel）" to {
            applyExternalSubtitleOffset(-500L)
            openTracksDrawer(focusIndex = subEarlyIdx)
        })
        val subLateIdx = list.size
        list.add("⏩ 外挂字幕延后 0.5s（当前 $offsetSecLabel）" to {
            applyExternalSubtitleOffset(500L)
            openTracksDrawer(focusIndex = subLateIdx)
        })
        if (s.subtitleOffsetMs != 0L) {
            list.add("↺ 重置字幕时间偏移（归零）" to {
                applyExternalSubtitleOffset(-s.subtitleOffsetMs)
                openTracksDrawer(focusIndex = subEarlyIdx)
            })
        }
        list.add("📱 手机扫码 9978 控制台可推送外挂 .srt/.vtt 字幕" to {
            binding.sideDrawer.visibility = View.GONE
            showInlineNotice("在手机浏览器打开 ${com.github.catvod.CatVodHost.getAddress(false)} 推送字幕", durationMs = 2800L)
        })

        binding.tvDrawerTitle.text = "音轨与字幕"
        if (binding.rvDrawerList.layoutManager == null) {
            binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        }
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(
            items = list.map { it.first },
            selectedIdx = -1
        ) { idx -> list.getOrNull(idx)?.second?.invoke() }
        openSideDrawerCleanly(focusIndex = focusIndex)
    }

    private fun openDanmakuCandidatesDrawer() {
        val epName = currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()
        binding.tvDrawerTitle.text = "搜索可选弹幕源..."
        if (binding.rvDrawerList.layoutManager == null) {
            binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        }
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(listOf("正在匹配全网候选弹幕..."), -1) {}
        openSideDrawerCleanly(focusIndex = 0)
        lifecycleScope.launch {
            val candidates = DanmakuMatchService.searchCandidates(displayTitle, epName, activeEpisodeIndex)
            if (isFinishing || isDestroyed) return@launch
            if (candidates.isEmpty()) {
                binding.tvDrawerTitle.text = "切换弹幕源"
                binding.rvDrawerList.adapter = SimpleDrawerAdapter(listOf("暂未搜到更多候选弹幕"), -1) {
                    closeSideDrawerToHud()
                }
                focusDrawerItemAfterLayout(0)
                return@launch
            }
            binding.tvDrawerTitle.text = "选择弹幕源（共 ${candidates.size} 个）"
            binding.rvDrawerList.adapter = SimpleDrawerAdapter(
                items = candidates.map { "💬 ${it.label}" },
                selectedIdx = -1
            ) { idx ->
                val chosen = candidates.getOrNull(idx) ?: return@SimpleDrawerAdapter
                binding.sideDrawer.visibility = View.GONE
                showInlineNotice("正在加载弹幕：${chosen.label}")
                danmakuJob?.cancel()
                danmakuJob = lifecycleScope.launch {
                    val blocks = if (GlintApp.instance.settings.danmakuFilterSpam) DanmakuMatchService.DEFAULT_SPAM_KEYWORDS else emptySet()
                    val lines = DanmakuMatchService.fetchCandidate(chosen, blocks)
                    if (lines.isNotEmpty() && !isFinishing && !isDestroyed) {
                        runCatching { binding.danmakuView.release() }
                        danmakuEnabled = true
                        GlintApp.instance.settings.danmakuEnabled = true
                        setupDanmakuView(lines)
                        showInlineNotice("已切换 ${chosen.platform.label} 弹幕（共 ${lines.size} 条）")
                    } else {
                        showInlineNotice("该候选源暂无弹幕")
                    }
                }
            }
            focusDrawerItemAfterLayout(0)
        }
    }

    private fun loadDanmakuForCurrentEpisode(spiderDanmakuUrl: String, episodeName: String) {
        danmakuJob?.cancel()
        lastDanmakuItems = emptyList()
        runCatching { binding.danmakuView.release() }
        danmakuJob = lifecycleScope.launch {
            val blocks = if (GlintApp.instance.settings.danmakuFilterSpam) DanmakuMatchService.DEFAULT_SPAM_KEYWORDS else emptySet()
            val items = if (spiderDanmakuUrl.isNotBlank()) {
                DanmakuMatchService.fetchFromXmlUrl(spiderDanmakuUrl, blocks)
            } else {
                val typeHint = currentDetail?.typeName.orEmpty()
                val res = DanmakuMatchService.autoMatchRich(
                    displayTitle = displayTitle,
                    seasonLabel = seasonLabel,
                    episodeName = episodeName,
                    episodeIndex = activeEpisodeIndex,
                    typeHint = typeHint,
                    blockKeywords = blocks
                )
                res?.lines.orEmpty()
            }
            if (items.isNotEmpty() && !isFinishing && !isDestroyed) {
                setupDanmakuView(items)
            }
        }
    }

    private fun syncDanmakuTo(posMs: Long) {
        runCatching {
            if (binding.danmakuView.isPrepared) {
                binding.danmakuView.seekTo((posMs + danmakuOffsetMs).coerceAtLeast(0L))
                if (player?.isPlaying != true) {
                    binding.danmakuView.pause()
                }
            }
        }
    }

    private fun setupDanmakuView(items: List<DanmakuLine>) {
        lastDanmakuItems = items
        val s = GlintApp.instance.settings
        binding.danmakuView.alpha = s.danmakuAlphaPct / 100f
        val maxLines = hashMapOf(BaseDanmaku.TYPE_SCROLL_RL to s.danmakuMaxLines)
        val preventOverlap = hashMapOf(BaseDanmaku.TYPE_SCROLL_RL to true)
        val ctx = DanmakuContext.create().apply {
            setDanmakuStyle(IDisplayer.DANMAKU_STYLE_STROKEN, 2.2f)
            setMaximumVisibleSizeInScreen((s.danmakuMaxLines * 6).coerceAtLeast(18))
            setMaximumLines(maxLines)
            preventOverlapping(preventOverlap)
            setScrollSpeedFactor((1.25f / playbackSpeed).coerceIn(0.6f, 2.0f))
            setScaleTextSize(s.danmakuScale)
        }
        danmakuContext = ctx
        if (binding.danmakuView.isPrepared) {
            runCatching { binding.danmakuView.release() }
        }
        val parser = object : BaseDanmakuParser() {
            override fun parse(): Danmakus {
                val danmakus = Danmakus()
                val globalFlags = mContext?.mGlobalFlagValues ?: ctx.mGlobalFlagValues
                for (line in items) {
                    val item = ctx.mDanmakuFactory.createDanmaku(BaseDanmaku.TYPE_SCROLL_RL, ctx) ?: continue
                    item.flags = globalFlags
                    if (mTimer != null) item.setTimer(mTimer)
                    item.time = line.timeMs
                    item.text = line.text
                    item.textSize = 32f
                    item.textColor = line.color
                    item.textShadowColor = Color.BLACK
                    danmakus.addItem(item)
                }
                return danmakus
            }
        }
        binding.danmakuView.setCallback(object : DrawHandler.Callback {
            override fun prepared() {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    val exo = player
                    val pos = ((exo?.currentPosition ?: 0L) + danmakuOffsetMs).coerceAtLeast(0L)
                    runCatching {
                        binding.danmakuView.start(pos)
                        if (exo?.isPlaying != true) binding.danmakuView.pause()
                        if (!danmakuEnabled) binding.danmakuView.hide()
                    }
                }
            }
            override fun updateTimer(timer: DanmakuTimer?) {
                // Smoothly pace danmaku timer at non-1x speeds so high-speed playback never flash-wipes every 1.8s
                if (timer != null && kotlin.math.abs(playbackSpeed - 1.0f) >= 0.05f) {
                    val delta = timer.lastInterval()
                    if (delta in 1L..200L) {
                        val extra = (delta * (playbackSpeed - 1.0f)).toLong()
                        if (extra != 0L) timer.add(extra)
                    }
                }
            }
            override fun danmakuShown(danmaku: BaseDanmaku?) {}
            override fun drawingFinished() {}
        })
        binding.danmakuView.prepare(parser, ctx)
    }

    private fun sampleNetworkSpeed() {
        val now = System.currentTimeMillis()
        val rx = TrafficStats.getUidRxBytes(Process.myUid())
        val trafficSupported = rx != TrafficStats.UNSUPPORTED.toLong() && rx >= 0L
        if (trafficSupported && lastRxBytes > 0L && now > lastRxSampleMs) {
            val dt = now - lastRxSampleMs
            val diff = (rx - lastRxBytes).coerceAtLeast(0L)
            currentSpeedBytesPerSec = (diff * 1000L) / dt
        } else if (!trafficSupported) {
            currentSpeedBytesPerSec = -1L
        }
        lastRxBytes = if (trafficSupported) rx else -1L
        lastRxSampleMs = now

        val clock = clockFormat.format(Date())
        val exoNow = player
        val finishEta = if (exoNow != null && exoNow.duration > 60_000L && exoNow.currentPosition >= 0L) {
            val remMs = (exoNow.duration - exoNow.currentPosition).coerceAtLeast(0L)
            if (remMs > 30_000L) {
                val rate = playbackSpeed.coerceIn(0.5f, 3.0f)
                val endAt = System.currentTimeMillis() + (remMs / rate).toLong()
                " · 预计 ${clockFormat.format(Date(endAt))} 结束"
            } else ""
        } else ""
        val speedStr = if (currentSpeedBytesPerSec >= 0L) formatSpeedText(currentSpeedBytesPerSec) else ""
        val sleepBadge = when {
            sleepTimerMode == SleepTimerMode.AFTER_EPISODE -> " · 本集后停"
            sleepTimerDeadlineMs > System.currentTimeMillis() -> {
                val minsLeft = (((sleepTimerDeadlineMs - System.currentTimeMillis()) + 59_999L) / 60_000L).coerceAtLeast(1L)
                " · ${minsLeft}m后停"
            }
            else -> ""
        }
        binding.tvClockAndSpeed.text = clock + finishEta + (if (speedStr.isNotEmpty()) " · $speedStr" else "") + sleepBadge
        if (binding.loadingOverlay.visibility == View.VISIBLE && player?.playbackState == Player.STATE_BUFFERING) {
            binding.tvLoadingMsg.text = if (speedStr.isNotEmpty()) "正在缓冲... $speedStr" else "正在缓冲..."
        }
        if (statsOverlayVisible) {
            updateStatsOverlay()
        }
    }

    private fun formatSpeedText(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
        bytesPerSec >= 1024L -> "${bytesPerSec / 1024L} KB/s"
        else -> "0 KB/s"
    }

    private fun checkBufferingWatchdog() {
        val exo = player ?: return
        // Drift-correct danmaku only on large desyncs (>4.5s) since updateTimer() paces non-1x speeds smoothly
        if (exo.isPlaying && danmakuEnabled && binding.danmakuView.isPrepared) {
            val dmTime = binding.danmakuView.currentTime
            val targetDmPos = (exo.currentPosition + danmakuOffsetMs).coerceAtLeast(0L)
            if (kotlin.math.abs(dmTime - targetDmPos) > 4_500L) {
                runCatching { binding.danmakuView.seekTo(targetDmPos) }
            }
        }
        // Predictive buffer-slope & frozen-playback monitor (keep-playing preventive failover)
        val slopeAction = bufferSlopeMonitor.evaluate(
            nowMs = System.currentTimeMillis(),
            positionMs = exo.currentPosition,
            bufferedPositionMs = exo.bufferedPosition,
            durationMs = exo.duration,
            isPlaying = exo.isPlaying,
            playWhenReady = exo.playWhenReady,
            isReadyState = exo.playbackState == Player.STATE_READY
        )
        when (slopeAction) {
            com.glint.tv.core.player.BufferSlopeMonitor.RecoveryAction.PREVENTIVE_KEEP_PLAYING -> {
                if (altSources.isNotEmpty()) {
                    startPreventiveBackgroundSwitch()
                }
            }
            com.glint.tv.core.player.BufferSlopeMonitor.RecoveryAction.FROZEN_PLAYBACK -> {
                if (altSources.isNotEmpty()) {
                    currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordFailure(it) }
                    attemptAutoFailover("检测到画面进度停滞，自动切换备用高速源...")
                }
            }
            com.glint.tv.core.player.BufferSlopeMonitor.RecoveryAction.NONE -> {}
        }

        // Only watch for genuine buffer stalls when user wants playback (not paused)
        if (exo.playWhenReady && exo.playbackState == Player.STATE_BUFFERING) {
            val now = System.currentTimeMillis()
            val bufferedPos = exo.bufferedPosition
            if (lastBufferedPosMs < 0L || bufferedPos >= lastBufferedPosMs + 500L) {
                lastBufferedPosMs = bufferedPos
                lastBufferAdvanceMs = now
            }
            val stalledMs = now - lastBufferAdvanceMs
            if (stalledMs > 16_000L && altSources.isNotEmpty()) {
                bufferingStallStartMs = 0L
                lastBufferAdvanceMs = now
                currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordFailure(it) }
                attemptAutoFailover("当前源缓冲卡死，自动切换备用高速源...")
            }
        } else {
            lastBufferedPosMs = -1L
            lastBufferAdvanceMs = System.currentTimeMillis()
        }
    }

    private fun checkPreResolveAndOutro() {
        val exo = player ?: return
        if (!exo.isPlaying) return
        val dur = exo.duration
        val pos = exo.currentPosition
        if (dur <= 30_000L || pos <= 0L) return

        // 0a. Self-learning opening intro confirmation (after viewer keeps watching 7s post-seek)
        if (canonicalKey.isNotBlank()) {
            val confirmed = openingSeekDetector.onPlaybackProgress(pos / 1000.0)
            if (confirmed != null) {
                val epNum = EpisodeMatcher.extractEpisodeNumber(currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()) ?: (activeEpisodeIndex + 1)
                chapterHistory.recordOpening(canonicalKey, epNum, dur / 1000.0, confirmed.first, confirmed.second)
                Log.i(TAG, "Learned manual intro skip for $canonicalKey ep=$epNum: ${confirmed.first.toInt()}s..${confirmed.second.toInt()}s")
            }
        }

        // 0b. Periodic 10s telemetry + adaptive high-speed frame-drop governor
        // progressTicker runs every 500ms, so accumulate 0.5s per tick!
        val nowMs = System.currentTimeMillis()
        telemetryPlaySecAccum += 0.5
        if (speedWindowStartMs == 0L) speedWindowStartMs = nowMs
        val windowElapsed = nowMs - speedWindowStartMs
        if (windowElapsed >= com.glint.tv.core.player.PlaybackSpeedPolicy.WINDOW_MS) {
            currentDetail?.siteKey?.let {
                GlintApp.instance.healthEngine.recordPlaybackTelemetry(it, addPlaySec = telemetryPlaySecAccum)
            }
            telemetryPlaySecAccum = 0.0
            val estRendered = ((windowElapsed / 1000.0) * 24.0 * playbackSpeed).toInt().coerceAtLeast(1)
            val frameDecision = com.glint.tv.core.player.PlaybackSpeedPolicy.evaluateFrameWindow(
                currentSpeed = playbackSpeed,
                requestedSpeed = requestedPlaybackSpeed,
                renderedFrames = estRendered,
                droppedFrames = speedWindowDroppedFrames,
                cleanWindows = speedCleanWindows,
                elapsedMs = windowElapsed
            )
            speedWindowStartMs = nowMs
            speedWindowDroppedFrames = 0
            speedCleanWindows = frameDecision.cleanWindows
            if (frameDecision.changed) {
                val steppedDown = frameDecision.speed < playbackSpeed
                playbackSpeed = frameDecision.speed
                exo.playbackParameters = PlaybackParameters(playbackSpeed)
                refreshSettingsPills()
                val msg = if (steppedDown) "检测到高倍速掉帧，暂调为 ${playbackSpeed}x" else "画面持续流畅，已恢复至 ${playbackSpeed}x"
                showInlineNotice(msg, durationMs = 2000L)
            }
        }

        val eps = currentEpisodes()
        val nextIdx = activeEpisodeIndex + 1
        if (nextIdx >= eps.size) return

        val remainingMs = dur - pos
        val durSec = dur / 1000.0
        val chapters = com.glint.tv.core.player.M3u8AdFilterProxy.getChaptersForUrl(lastStreamUrl)
        val epNumForOutro = EpisodeMatcher.extractEpisodeNumber(eps.getOrNull(activeEpisodeIndex)?.name.orEmpty()) ?: (activeEpisodeIndex + 1)
        val learnedOutro = if (canonicalKey.isNotBlank()) chapterHistory.predictMarks(canonicalKey, epNumForOutro, durSec).effectiveOutroStartSec(0, durSec) else null
        val autoOutroStartSec = chapters?.effectiveOutroStartSec(skipOutroSec, durSec) ?: learnedOutro
        val triggerThresholdMs = when {
            skipOutroSec > 0 && dur > skipOutroSec * 3000L -> skipOutroSec * 1000L
            autoOutroStartSec != null -> (durSec - autoOutroStartSec).coerceAtLeast(10.0).toLong() * 1000L
            else -> 10_000L
        }
        val preResolveWindowMs = (triggerThresholdMs + 45_000L).coerceAtLeast(90_000L)

        // 1. Silently pre-resolve & warm next episode well BEFORE outro skip threshold (with retry backoff)
        if (remainingMs in 1_000L..preResolveWindowMs &&
            preResolvedNextEpIndex != nextIdx &&
            preResolveNextJob == null &&
            nowMs - lastPreResolveAttemptMs >= 15_000L
        ) {
            val detail = currentDetail
            val group = detail?.flagGroups?.getOrNull(activeFlagIndex)
            val nextEp = eps.getOrNull(nextIdx)
            val site = detail?.let { GlintApp.instance.repoManager.getSite(it.siteKey) }
            if (detail != null && group != null && nextEp != null && site != null) {
                lastPreResolveAttemptMs = nowMs
                preResolveNextJob = lifecycleScope.launch {
                    try {
                        val res = GlintApp.instance.spiderEngine.resolvePlayUrl(site, group.flagName, nextEp.url, timeoutMs = 8000L)
                        if (!res.isPanCookieError && res.url.isNotBlank() && !res.parseNeeded) {
                            preResolvedNextEpIndex = nextIdx
                            preResolvedNextResult = res
                            if (adFilterEnabled) {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    com.glint.tv.core.player.M3u8AdFilterProxy.prewarmUrl(res.url, res.headers)
                                }
                            }
                            Log.i(TAG, "Pre-resolved & warmed next episode [$nextIdx:${nextEp.name}] ready!")
                        }
                    } finally {
                        preResolveNextJob = null
                    }
                }
            }
        }

        // 2. Skip-outro (manual, HLS chapter, or learned series outro) or final-10s floating next-episode countdown
        if (sleepTimerMode == SleepTimerMode.AFTER_EPISODE) return
        if (remainingMs <= triggerThresholdMs && !nextEpCountdownActive && nextEpCountdownCancelledForEp != activeEpisodeIndex) {
            startNextEpCountdown()
        }
    }

    private fun startNextEpCountdown() {
        nextEpCountdownActive = true
        nextEpCountdownSeconds = 5
        binding.nextEpOverlay.visibility = View.VISIBLE
        if (binding.hudContainer.visibility != View.VISIBLE && binding.sideDrawer.visibility != View.VISIBLE) {
            binding.btnNextEpNow.post {
                if (nextEpCountdownActive && !isFinishing && !isDestroyed) {
                    UiUtils.requestTvFocus(binding.btnNextEpNow)
                }
            }
        }
        mainHandler.removeCallbacks(nextEpCountdownRunnable)
        mainHandler.post(nextEpCountdownRunnable)
    }

    private fun dismissNextEpOverlay(permanent: Boolean) {
        nextEpCountdownActive = false
        if (permanent) nextEpCountdownCancelledForEp = activeEpisodeIndex
        mainHandler.removeCallbacks(nextEpCountdownRunnable)
        binding.nextEpOverlay.visibility = View.GONE
    }

    private fun clearNextEpPreResolve() {
        preResolveNextJob?.cancel()
        preResolveNextJob = null
        preResolvedNextEpIndex = -1
        preResolvedNextResult = null
        lastPreResolveAttemptMs = 0L
    }

    private fun updateNowPlayingToWeb() {
        val exo = player ?: return
        val detail = currentDetail
        val epName = currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()
        GlintApp.instance.webServer.updateNowPlaying(
            NowPlayingSnapshot(
                active = true,
                title = displayTitle.ifBlank { detail?.title ?: "视频播放中" },
                episode = epName,
                source = detail?.let { "[${it.repoTag}] ${it.siteName}" } ?: "手机投屏",
                isPlaying = exo.isPlaying,
                positionMs = exo.currentPosition.coerceAtLeast(0L),
                durationMs = exo.duration.coerceAtLeast(0L)
            )
        )
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.playWhenReady) {
            exo.pause()
        } else {
            requestAudioFocus()
            exo.play()
        }
        updatePlayPauseLabel()
    }

    private fun updatePlayPauseLabel() {
        val wantPlay = player?.playWhenReady == true
        binding.btnPlayPause.text = if (wantPlay) "❚❚ 暂停" else "▶ 播放"
    }

    private fun seekBy(deltaMs: Long, showCenterToast: Boolean = false) {
        val exo = player ?: return
        val dur = exo.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val now = System.currentTimeMillis()
        val hasPending = pendingSeekTargetMs >= 0L && now < pendingSeekExpireMs
        val basePos = if (hasPending) pendingSeekTargetMs else exo.currentPosition.coerceAtLeast(0L)
        val target = (basePos + deltaMs).coerceIn(0L, dur)
        pendingSeekTargetMs = target
        pendingSeekExpireMs = now + 2600L
        pendingSeekAccumDeltaMs = if (hasPending) pendingSeekAccumDeltaMs + deltaMs else deltaMs

        // Immediately reflect target in UI so repeated presses never bounce backwards during buffering
        if (dur in 1L until Long.MAX_VALUE) {
            binding.tvTimeCurrent.text = UiUtils.formatDuration(target)
            binding.tvTimeTotal.text = UiUtils.formatDuration(dur)
            binding.seekBar.progress = ((target * 1000L) / dur).toInt().coerceIn(0, 1000)
        }
        mainHandler.removeCallbacks(commitSeekRunnable)
        mainHandler.postDelayed(commitSeekRunnable, 180L)

        if (showCenterToast) {
            val sec = pendingSeekAccumDeltaMs / 1000L
            val sign = if (sec >= 0) "+${sec}秒" else "${sec}秒"
            val totalStr = if (exo.duration > 0) " / ${UiUtils.formatDuration(exo.duration)}" else ""
            showInlineNotice("$sign  ·  ${UiUtils.formatDuration(target)}$totalStr", durationMs = 1300L)
        }
    }

    private fun showInlineNotice(msg: String, durationMs: Long = 1800L) {
        binding.tvSeekIndicator.animate().cancel()
        binding.tvSeekIndicator.alpha = 1f
        binding.tvSeekIndicator.text = msg
        binding.tvSeekIndicator.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideSeekIndicatorRunnable)
        mainHandler.postDelayed(hideSeekIndicatorRunnable, durationMs)
    }

    private fun computeAcceleratedSeekDelta(direction: Int): Long {
        val now = System.currentTimeMillis()
        if (now - lastSeekKeyTimeMs < 750L) {
            seekStreakCount++
        } else {
            seekStreakCount = 0
        }
        lastSeekKeyTimeMs = now
        val stepSec = when {
            seekStreakCount >= 12 -> 120L
            seekStreakCount >= 7 -> 60L
            seekStreakCount >= 3 -> 30L
            else -> 15L
        }
        return direction * stepSec * 1000L
    }

    private fun updateProgressUi() {
        val exo = player ?: return
        val dur = exo.duration
        val now = System.currentTimeMillis()
        val pos = if (pendingSeekTargetMs >= 0L && now < pendingSeekExpireMs) {
            pendingSeekTargetMs
        } else {
            if (pendingSeekTargetMs >= 0L && now >= pendingSeekExpireMs) {
                pendingSeekTargetMs = -1L
                pendingSeekAccumDeltaMs = 0L
            }
            exo.currentPosition
        }
        if (dur > 0 && !isSeekingUser) {
            binding.tvTimeCurrent.text = UiUtils.formatDuration(pos)
            binding.tvTimeTotal.text = UiUtils.formatDuration(dur)
            binding.seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            binding.seekBar.secondaryProgress = ((exo.bufferedPosition * 1000L) / dur).toInt().coerceIn(0, 1000)
            val durSec = dur / 1000.0
            val hlsCh = com.glint.tv.core.player.M3u8AdFilterProxy.getChaptersForUrl(lastStreamUrl)
            val epNum = EpisodeMatcher.extractEpisodeNumber(currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()) ?: (activeEpisodeIndex + 1)
            val learned = if (canonicalKey.isNotBlank()) chapterHistory.predictMarks(canonicalKey, epNum, durSec) else null
            val introEnd = hlsCh?.effectiveIntroEndSec(skipIntroSec, durSec)
                ?: learned?.effectiveIntroEndSec(skipIntroSec, durSec)
                ?: if (skipIntroSec > 0) skipIntroSec.toDouble() else null
            val outroStart = hlsCh?.effectiveOutroStartSec(skipOutroSec, durSec)
                ?: learned?.effectiveOutroStartSec(skipOutroSec, durSec)
                ?: if (skipOutroSec > 0 && durSec > skipOutroSec * 3.0) durSec - skipOutroSec else null
            val (iFrac, oFrac) = com.glint.tv.ui.widget.GlintTvSeekBar.computeChapterFractions(durSec, introEnd, outroStart)
            binding.seekBar.setChapterZones(iFrac, oFrac)

            // Crowdsourced exact intro/outro skip floating pill
            val activeSeg = com.glint.tv.core.player.IntroSkipService.findActiveSegment(introSegments, pos)
            activeIntroSegment = activeSeg
            if (activeSeg != null && binding.sideDrawer.visibility != View.VISIBLE && !nextEpCountdownActive) {
                binding.tvIntroSkipPill.text = "⏭ 按确认${activeSeg.type.label}"
                if (binding.tvIntroSkipPill.visibility != View.VISIBLE) {
                    binding.tvIntroSkipPill.visibility = View.VISIBLE
                }
            } else if (binding.tvIntroSkipPill.visibility == View.VISIBLE) {
                binding.tvIntroSkipPill.visibility = View.GONE
            }
        }
    }

    private fun showHud(preferredFocus: View? = null) {
        val wasHidden = binding.hudContainer.visibility != View.VISIBLE
        binding.hudContainer.visibility = View.VISIBLE
        if (wasHidden) {
            binding.hudContainer.animate().cancel()
            binding.hudContainer.alpha = 0f
            binding.hudContainer.animate()
                .alpha(1f)
                .setDuration(180L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(2f))
                .start()
        } else {
            binding.hudContainer.alpha = 1f
        }
        scheduleHideHud()
        val focused = currentFocus
        val focusAlreadyInHud = focused != null && isDescendantOf(focused, binding.hudContainer)
        val targetView = when {
            preferredFocus != null -> preferredFocus
            wasHidden || !focusAlreadyInHud || focused?.id == R.id.btnPlayerBack -> binding.btnPlayPause
            else -> null
        }
        if (targetView != null && binding.sideDrawer.visibility != View.VISIBLE) {
            // Focus synchronously BEFORE next layout/key frame so Android never falls back to top-left btnPlayerBack!
            UiUtils.requestTvFocus(targetView)
            targetView.post {
                if (!isFinishing && !isDestroyed && binding.hudContainer.visibility == View.VISIBLE && binding.sideDrawer.visibility != View.VISIBLE) {
                    if (currentFocus?.id == R.id.btnPlayerBack || currentFocus == null) {
                        UiUtils.requestTvFocus(targetView)
                    }
                }
            }
        }
    }

    private fun scheduleHideHud() {
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.postDelayed(hideHudRunnable, 5500L)
    }

    private fun showLoading(msg: String) {
        binding.tvLoadingMsg.text = msg
        binding.loadingOverlay.visibility = View.VISIBLE
    }

    private fun hideLoading() {
        binding.loadingOverlay.visibility = View.GONE
    }

    private fun saveHistoryNow(finished: Boolean = false) {
        val detail = currentDetail ?: return
        val group = detail.flagGroups.getOrNull(activeFlagIndex) ?: return
        val ep = group.episodes.getOrNull(activeEpisodeIndex) ?: return
        val dur = (player?.duration ?: 0L).coerceAtLeast(0L)
        val rawPos = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
        // Never wipe out a previously saved watch position if user backs out before STATE_READY
        if (!finished && dur <= 0L && rawPos <= 0L) return
        val pos = if (finished && dur > 0L) dur else if (finished) 0L else if (rawPos > 0L) rawPos else pendingResumeMs
        if (canonicalKey.isBlank()) return

        val entity = WatchHistoryEntity(
            canonicalKey = canonicalKey,
            displayTitle = displayTitle.ifBlank { detail.title },
            pic = pic.ifBlank { detail.pic },
            year = year.ifBlank { detail.year },
            area = area.ifBlank { detail.area },
            siteKey = detail.siteKey,
            siteName = detail.siteName,
            repoTag = detail.repoTag,
            vodId = detail.vodId,
            seasonLabel = seasonLabel,
            flagName = group.flagName,
            episodeIndex = activeEpisodeIndex,
            episodeName = ep.name,
            positionMs = pos,
            durationMs = dur,
            updatedAt = System.currentTimeMillis()
        )
        GlintApp.instance.appScope.launch {
            GlintApp.instance.database.upsertHistory(entity)
            com.glint.tv.core.tv.WatchNextPublisher.publishOrRemove(
                context = applicationContext,
                canonicalKey = canonicalKey,
                title = entity.displayTitle,
                episodeLabel = UiUtils.formatEpisodeLabel(ep.name, ep.index),
                posterUrl = entity.pic,
                positionMs = pos,
                durationMs = dur,
                isSeries = group.episodes.size > 1
            )
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Consume matching ACTION_UP for any key intercepted on ACTION_DOWN so key-up NEVER leaks
        // into a newly focused button (e.g. btnPlayerBack) right after HUD opens!
        if (event.action == KeyEvent.ACTION_UP) {
            if (consumedDownKeys.remove(event.keyCode)) {
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            // Reset HUD auto-hide timer on EVERY remote navigation key so HUD never disappears mid-browsing!
            if (binding.hudContainer.visibility == View.VISIBLE && binding.sideDrawer.visibility != View.VISIBLE) {
                scheduleHideHud()
            }

            // Ignore long-press key repeats on discrete action keys (prevents single held Back from double-exiting!)
            if (event.repeatCount > 0 && event.keyCode in setOf(
                    KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_MENU,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                )
            ) {
                return true
            }

            // Dedicated hardware media keys work regardless of HUD visibility
            if (binding.sideDrawer.visibility != View.VISIBLE) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        consumedDownKeys.add(event.keyCode)
                        togglePlayPause()
                        showHud(preferredFocus = binding.btnPlayPause)
                        return true
                    }
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        consumedDownKeys.add(event.keyCode)
                        seekBy(computeAcceleratedSeekDelta(1), showCenterToast = true)
                        return true
                    }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        consumedDownKeys.add(event.keyCode)
                        seekBy(computeAcceleratedSeekDelta(-1), showCenterToast = true)
                        return true
                    }
                    KeyEvent.KEYCODE_MEDIA_NEXT -> {
                        consumedDownKeys.add(event.keyCode)
                        switchEpisode(activeEpisodeIndex + 1)
                        return true
                    }
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                        consumedDownKeys.add(event.keyCode)
                        switchEpisode(activeEpisodeIndex - 1)
                        return true
                    }
                    KeyEvent.KEYCODE_MENU -> {
                        consumedDownKeys.add(event.keyCode)
                        openSourcesDrawer()
                        return true
                    }
                    KeyEvent.KEYCODE_INFO -> {
                        consumedDownKeys.add(event.keyCode)
                        statsOverlayVisible = !statsOverlayVisible
                        binding.tvStatsOverlay.visibility = if (statsOverlayVisible) View.VISIBLE else View.GONE
                        if (statsOverlayVisible) updateStatsOverlay()
                        return true
                    }
                }
            }

            // Uniform time-based accelerated scrubbing when SeekBar itself has focus inside visible HUD
            if (binding.hudContainer.visibility == View.VISIBLE &&
                binding.sideDrawer.visibility != View.VISIBLE &&
                currentFocus === binding.seekBar
            ) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        consumedDownKeys.add(event.keyCode)
                        seekBy(computeAcceleratedSeekDelta(-1), showCenterToast = true)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        consumedDownKeys.add(event.keyCode)
                        seekBy(computeAcceleratedSeekDelta(1), showCenterToast = true)
                        return true
                    }
                }
            }

            // Let D-Pad operate the floating Next-Episode countdown buttons cleanly without HUD collision
            if (nextEpCountdownActive && binding.hudContainer.visibility != View.VISIBLE && binding.sideDrawer.visibility != View.VISIBLE) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (!isDescendantOf(currentFocus, binding.nextEpOverlay)) {
                            UiUtils.requestTvFocus(binding.btnNextEpNow)
                        }
                        return super.dispatchKeyEvent(event)
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        consumedDownKeys.add(event.keyCode)
                        if (!isDescendantOf(currentFocus, binding.nextEpOverlay)) {
                            UiUtils.requestTvFocus(binding.btnNextEpNow)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        consumedDownKeys.add(event.keyCode)
                        dismissNextEpOverlay(permanent = true)
                        return true
                    }
                }
            }

            if (binding.sideDrawer.visibility != View.VISIBLE && binding.hudContainer.visibility != View.VISIBLE) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        consumedDownKeys.add(event.keyCode)
                        seekBy(computeAcceleratedSeekDelta(-1), showCenterToast = true)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        consumedDownKeys.add(event.keyCode)
                        seekBy(computeAcceleratedSeekDelta(1), showCenterToast = true)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        consumedDownKeys.add(event.keyCode)
                        if (activeIntroSegment != null && binding.tvIntroSkipPill.visibility == View.VISIBLE) {
                            performIntroSkip()
                        } else {
                            togglePlayPause()
                            showHud(preferredFocus = binding.btnPlayPause)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                        consumedDownKeys.add(event.keyCode)
                        showHud(preferredFocus = binding.btnPlayPause)
                        return true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        consumedDownKeys.add(event.keyCode)
                        if (nextEpCountdownActive) {
                            dismissNextEpOverlay(permanent = true)
                            return true
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressMs > 3000L) {
                            lastBackPressMs = now
                            showInlineNotice("再按一次返回键退出播放", durationMs = 2400L)
                            return true
                        }
                        saveHistoryNow()
                        finish()
                        return true
                    }
                }
            } else if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (binding.sideDrawer.visibility == View.VISIBLE) {
                    consumedDownKeys.add(event.keyCode)
                    closeSideDrawerToHud()
                    return true
                }
                if (binding.hudContainer.visibility == View.VISIBLE) {
                    consumedDownKeys.add(event.keyCode)
                    binding.hudContainer.visibility = View.GONE
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        mainHandler.post(progressTicker)
    }

    override fun onResume() {
        super.onResume()
        if (pausedByLifecycle) {
            pausedByLifecycle = false
            requestAudioFocus()
            player?.play()
            if (danmakuEnabled && binding.danmakuView.isPrepared) {
                runCatching { binding.danmakuView.resume() }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        saveHistoryNow()
        pausedByLifecycle = (player?.playWhenReady == true)
        player?.pause()
        if (binding.danmakuView.isPrepared) {
            runCatching { binding.danmakuView.pause() }
        }
    }

    override fun onStop() {
        super.onStop()
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.removeCallbacks(hideSeekIndicatorRunnable)
        mainHandler.removeCallbacks(nextEpCountdownRunnable)
        mainHandler.removeCallbacks(commitSeekRunnable)
        pendingSeekTargetMs = -1L
        pendingSeekExpireMs = 0L
        pendingSeekAccumDeltaMs = 0L
        consumedDownKeys.clear()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(sleepTimerRunnable)
        saveHistoryNow()
        GlintApp.instance.webServer.updateNowPlaying(NowPlayingSnapshot(active = false))
        if (::audioManager.isInitialized) abandonAudioFocus()
        resolveJob?.cancel()
        preventiveSwitchJob?.cancel()
        danmakuJob?.cancel()
        introSkipJob?.cancel()
        clearNextEpPreResolve()
        shiftedSubtitleTempFile?.delete()
        com.glint.tv.core.player.FrameRateMatcher.resetWindow(this)
        mediaSessionHelper?.release()
        mediaSessionHelper = null
        if (::sniffer.isInitialized) sniffer.cancel()
        if (::binding.isInitialized) {
            runCatching { binding.danmakuView.release() }
            releasePlayerOnly()
        }
        super.onDestroy()
    }

    private fun releasePlayerOnly() {
        releaseLoudnessEnhancer()
        nightModeController.release()
        binding.playerView.player = null
        player?.release()
        player = null
        trackSelector = null
    }

    private class SimpleDrawerAdapter(
        private val items: List<String>,
        private val selectedIdx: Int,
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<SimpleDrawerAdapter.Holder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val tv = TextView(parent.context, null, 0, R.style.Glint_PillButton).apply {
                setBackgroundResource(R.drawable.bg_episode_tile)
                textSize = 13f
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                setPadding(
                    UiUtils.dp(parent.context, 15),
                    UiUtils.dp(parent.context, 10),
                    UiUtils.dp(parent.context, 15),
                    UiUtils.dp(parent.context, 10)
                )
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = UiUtils.dp(parent.context, 7)
                }
            }
            return Holder(tv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.tv.text = items[position]
            holder.tv.isSelected = (position == selectedIdx)
            holder.tv.setOnClickListener { onClick(position) }
        }

        class Holder(val tv: TextView) : RecyclerView.ViewHolder(tv)
    }
}
