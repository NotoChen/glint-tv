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
            putExtra(EXTRA_CANONICAL_KEY, canonicalKey)
            putExtra(EXTRA_TITLE, displayTitle)
            putExtra(EXTRA_PIC, pic)
            putExtra(EXTRA_YEAR, year)
            putExtra(EXTRA_AREA, area)
            putExtra(EXTRA_DETAIL, detail as Serializable)
            putExtra(EXTRA_SEASON_LABEL, seasonLabel)
            putExtra(EXTRA_FLAG_INDEX, flagIndex)
            putExtra(EXTRA_EP_INDEX, episodeIndex)
            putExtra(EXTRA_RESUME_MS, resumePositionMs)
            putExtra(EXTRA_ALT_SOURCES, alternativeSources)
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
    private var aspectMode = AspectMode.FIT
    private var danmakuEnabled = true
    private var adFilterEnabled = true
    private var skipIntroSec = 0
    private var skipOutroSec = 0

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

    // Network speed & buffering stall watchdog
    private var lastRxBytes = -1L
    private var lastRxSampleMs = 0L
    private var currentSpeedBytesPerSec = 0L
    private var bufferingStallStartMs = 0L

    // Smart remote ergonomics (accelerating seek + double-back exit guard)
    private var lastSeekKeyTimeMs = 0L
    private var seekStreakCount = 0
    private var lastBackPressMs = 0L

    private var isSeekingUser = false
    private var resolveJob: Job? = null
    private var danmakuJob: Job? = null
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                player?.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                player?.volume = 0.25f
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                player?.volume = 1.0f
            }
        }
    }

    private val hideHudRunnable = Runnable {
        if (binding.sideDrawer.visibility != View.VISIBLE && player?.isPlaying == true) {
            binding.hudContainer.visibility = View.GONE
        }
    }

    private val hideSeekIndicatorRunnable = Runnable {
        binding.tvSeekIndicator.visibility = View.GONE
    }

    private val nextEpCountdownRunnable = object : Runnable {
        override fun run() {
            if (!nextEpCountdownActive) return
            val nextEp = currentEpisodes().getOrNull(activeEpisodeIndex + 1)
            if (nextEp == null) {
                dismissNextEpOverlay(permanent = false)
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
        aspectMode = settings.aspectMode
        danmakuEnabled = settings.danmakuEnabled
        adFilterEnabled = settings.adFilterEnabled
        skipIntroSec = workPrefs.skipIntroSec
        skipOutroSec = workPrefs.skipOutroSec

        (intent.getSerializableExtra(EXTRA_ALT_SOURCES) as? ArrayList<*>)?.forEach {
            if (it is SourceVodRef) altSources.add(it)
        }

        setupHudControls()
        initExoPlayer()
        observeWebRemoteCommands()

        if (directCastUrl.isNotBlank()) {
            binding.tvPlayerTitle.text = displayTitle.ifBlank { "手机投屏视频" }
            binding.tvPlayerSubtitle.text = "9978 手机直链投屏"
            binding.tvStreamBadge.text = "${decoderMode.label} · 投屏"
            showLoading("正在缓冲手机投屏流...")
            startMedia3Stream(directCastUrl, emptyMap(), "")
            return
        }

        val passedDetail = intent.getSerializableExtra(EXTRA_DETAIL) as? VodDetail
        val preUrl = intent.getStringExtra(EXTRA_PRERESOLVED_URL).orEmpty()
        @Suppress("UNCHECKED_CAST")
        val preHeaders = (intent.getSerializableExtra(EXTRA_PRERESOLVED_HEADERS) as? Map<String, String>).orEmpty()
        val preDanmaku = intent.getStringExtra(EXTRA_PRERESOLVED_DANMAKU).orEmpty()
        val preSub = intent.getStringExtra(EXTRA_PRERESOLVED_SUBTITLE).orEmpty()

        if (passedDetail != null) {
            currentDetail = passedDetail
            if (preUrl.isNotBlank()) {
                playCurrentEpisodeWithPreResolved(preUrl, preHeaders, preDanmaku, preSub)
            } else {
                playCurrentEpisode()
            }
        } else {
            val siteKey = intent.getStringExtra(EXTRA_SITE_KEY).orEmpty()
            val vodId = intent.getStringExtra(EXTRA_VOD_ID).orEmpty()
            val targetFlagName = intent.getStringExtra(EXTRA_FLAG_NAME).orEmpty()
            loadDetailThenPlay(siteKey, vodId, targetFlagName)
        }
    }

    private fun observeWebRemoteCommands() {
        lifecycleScope.launch {
            GlintApp.instance.webServer.remoteCommands.collectLatest { action ->
                when (action) {
                    "play_pause" -> { togglePlayPause(); showHud() }
                    "seek_back" -> { seekBy(-15_000L, showCenterToast = true) }
                    "seek_fwd" -> { seekBy(15_000L, showCenterToast = true) }
                    "prev_ep" -> switchEpisode(activeEpisodeIndex - 1)
                    "next_ep" -> switchEpisode(activeEpisodeIndex + 1)
                    "back" -> { saveHistoryNow(); finish() }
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
            showHud()
        }

        binding.btnRewind.setOnClickListener {
            seekBy(-10_000L, showCenterToast = true)
            showHud()
        }

        binding.btnForward.setOnClickListener {
            seekBy(10_000L, showCenterToast = true)
            showHud()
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
            binding.sideDrawer.visibility = View.GONE
            showHud()
        }

        binding.btnSpeed.setOnClickListener {
            cyclePlaybackSpeed()
            showHud()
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

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = player?.duration ?: 0L
                    if (dur > 0) {
                        binding.tvTimeCurrent.text = UiUtils.formatDuration((dur * progress) / 1000L)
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
                if (dur > 0) player?.seekTo(pos)
                scheduleHideHud()
            }
        })

        refreshSettingsPills()
    }

    private fun saveCurrentWorkPrefs() {
        val settings = GlintApp.instance.settings
        if (canonicalKey.isNotBlank()) {
            settings.saveWorkPlayPrefs(canonicalKey, WorkPlayPrefs(skipIntroSec, skipOutroSec, playbackSpeed))
        } else {
            settings.defaultSpeed = playbackSpeed
            settings.skipIntroSec = skipIntroSec
            settings.skipOutroSec = skipOutroSec
        }
    }

    private fun cyclePlaybackSpeed() {
        val nextIdx = (SPEEDS.indexOfFirst { kotlin.math.abs(it - playbackSpeed) < 0.05f } + 1) % SPEEDS.size
        playbackSpeed = SPEEDS[nextIdx]
        saveCurrentWorkPrefs()
        player?.playbackParameters = PlaybackParameters(playbackSpeed)
        refreshSettingsPills()
    }

    private fun refreshSettingsPills() {
        binding.btnSpeed.text = "${playbackSpeed}x"
        binding.btnDrawerSettings.text = "⚙ 播放设置"
    }

    private fun openSettingsDrawer() {
        val exo = player
        val curPosMs = (exo?.currentPosition ?: 0L).coerceAtLeast(0L)
        val totalDurMs = (exo?.duration ?: 0L).coerceAtLeast(0L)
        val remSec = if (totalDurMs > curPosMs) ((totalDurMs - curPosMs) / 1000L).toInt() else 0

        val items = mutableListOf<Pair<String, () -> Unit>>(
            "⚡ 播放倍速：${playbackSpeed}x（点按切换）" to {
                cyclePlaybackSpeed()
                openSettingsDrawer()
            },
            "🎞 解码引擎：${decoderMode.label}（点按切换）" to {
                decoderMode = decoderMode.next()
                GlintApp.instance.settings.decoderMode = decoderMode
                val pos = player?.currentPosition ?: pendingResumeMs
                recreatePlayerWithCurrentStream(pos)
                openSettingsDrawer()
            },
            "🖼 画面比例：${aspectMode.label}（点按切换）" to {
                aspectMode = aspectMode.next()
                GlintApp.instance.settings.aspectMode = aspectMode
                applyAspectMode()
                openSettingsDrawer()
            },
            "💬 全网弹幕：${if (danmakuEnabled) "已开启（上半屏防挡字幕）" else "已关闭"}" to {
                danmakuEnabled = !danmakuEnabled
                GlintApp.instance.settings.danmakuEnabled = danmakuEnabled
                if (danmakuEnabled) binding.danmakuView.show() else binding.danmakuView.hide()
                openSettingsDrawer()
            },
            "🎨 弹幕透明度：${GlintApp.instance.settings.danmakuAlphaPct}%（点按切换）" to {
                val s = GlintApp.instance.settings
                val nextAlpha = when (s.danmakuAlphaPct) {
                    40 -> 60
                    60 -> 80
                    80 -> 100
                    else -> 40
                }
                s.danmakuAlphaPct = nextAlpha
                binding.danmakuView.alpha = nextAlpha / 100f
                openSettingsDrawer()
            },
            "📐 弹幕字号与行数：${GlintApp.instance.settings.danmakuScale}x · ${GlintApp.instance.settings.danmakuMaxLines}行" to {
                val s = GlintApp.instance.settings
                val (nextScale, nextLines) = when {
                    s.danmakuMaxLines <= 3 -> 1.0f to 5
                    s.danmakuMaxLines <= 5 -> 1.2f to 8
                    else -> 0.85f to 3
                }
                s.danmakuScale = nextScale
                s.danmakuMaxLines = nextLines
                if (lastDanmakuItems.isNotEmpty()) {
                    runCatching { if (binding.danmakuView.isPrepared) binding.danmakuView.release() }
                    setupDanmakuView(lastDanmakuItems)
                }
                openSettingsDrawer()
            },
            "🔍 切换弹幕源（手动选择匹配剧集）" to {
                openDanmakuCandidatesDrawer()
            },
            "📍 设当前进度为片头（${UiUtils.formatDuration(curPosMs)}）" to {
                val sec = (curPosMs / 1000L).toInt().coerceIn(5, 300)
                skipIntroSec = sec
                saveCurrentWorkPrefs()
                showInlineNotice("已将 ${UiUtils.formatDuration(curPosMs)} 设为本剧跳过片头")
                openSettingsDrawer()
            },
            "⏩ 本剧跳过片头：${skipIntroSec} 秒（点按 +30s / 归零）" to {
                skipIntroSec = if (skipIntroSec >= 180) 0 else ((skipIntroSec / 30) + 1) * 30
                saveCurrentWorkPrefs()
                openSettingsDrawer()
            },
            "🏁 设当前剩余为片尾（距尾 ${remSec.coerceAtMost(300)}s）" to {
                if (remSec in 5..300) {
                    skipOutroSec = remSec
                    saveCurrentWorkPrefs()
                    showInlineNotice("已将距结尾 ${remSec} 秒设为本剧跳过片尾")
                } else {
                    showInlineNotice("请拖动至距片尾 5 分钟内再标记")
                }
                openSettingsDrawer()
            },
            "⏭ 本剧跳过片尾：${skipOutroSec} 秒（点按 +30s / 归零）" to {
                skipOutroSec = if (skipOutroSec >= 210) 0 else ((skipOutroSec / 30) + 1) * 30
                saveCurrentWorkPrefs()
                openSettingsDrawer()
            },
            "🌙 睡眠定时：${sleepTimerLabel()}" to {
                cycleSleepTimer()
                openSettingsDrawer()
            },
            "🛡 M3U8 去插播广告：${if (adFilterEnabled) "已开启" else "已关闭"}" to {
                adFilterEnabled = !adFilterEnabled
                GlintApp.instance.settings.adFilterEnabled = adFilterEnabled
                val pos = player?.currentPosition ?: 0L
                recreatePlayerWithCurrentStream(pos)
                openSettingsDrawer()
            }
        )

        binding.tvDrawerTitle.text = "播放设置（本剧独立记忆）"
        binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(
            items = items.map { it.first },
            selectedIdx = -1
        ) { idx -> items.getOrNull(idx)?.second?.invoke() }
        openSideDrawerCleanly()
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

    private fun openSideDrawerCleanly() {
        binding.hudContainer.visibility = View.GONE
        binding.sideDrawer.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideHudRunnable)
    }

    private fun applyAspectMode() {
        binding.playerView.resizeMode = when (aspectMode) {
            AspectMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            AspectMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            AspectMode.RATIO_16_9 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            AspectMode.RATIO_4_3 -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT
        }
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

        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)

        val selector = DefaultTrackSelector(this)
        trackSelector = selector

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
            .build()

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(selector)
            .setLoadControl(loadControl)
            .build()

        exo.playbackParameters = PlaybackParameters(playbackSpeed)
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (bufferingStallStartMs == 0L) bufferingStallStartMs = System.currentTimeMillis()
                        showLoading("正在缓冲... ${formatSpeedText(currentSpeedBytesPerSec)}")
                    }
                    Player.STATE_READY -> {
                        bufferingStallStartMs = 0L
                        // Fake-preview / truncated-sample guard: full movie (>=40 min) returning <7 min clip auto-fails over
                        val isShortDrama = currentDetail?.typeName?.contains("短剧") == true
                        if (!isShortDrama && expectedDurationMin >= 40 && exo.duration in 5_000L..420_000L && altSources.isNotEmpty() && failoverAttempts < 4) {
                            Log.w(TAG, "Detected truncated sample (${exo.duration / 1000}s vs ${expectedDurationMin}m), switching source")
                            currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordFailure(it) }
                            attemptAutoFailover("检测到试看切片（${exo.duration / 60_000L}分钟），自动切正片源...")
                            return
                        }
                        isManualSourceSwitch = false
                        hideLoading()
                        if (!ttfbRecordedForCurrentEpisode && streamLoadStartMs > 0) {
                            ttfbRecordedForCurrentEpisode = true
                            val ttfb = System.currentTimeMillis() - streamLoadStartMs
                            currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordPlayTtfb(it, ttfb) }
                        }
                        if (pendingResumeMs > 0) {
                            exo.seekTo(pendingResumeMs)
                            pendingResumeMs = 0L
                        } else if (skipIntroSec > 0 && exo.currentPosition < 2000L && exo.duration > skipIntroSec * 3000L) {
                            exo.seekTo(skipIntroSec * 1000L)
                            showInlineNotice("已跳过 ${skipIntroSec} 秒片头")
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
                            switchEpisode(activeEpisodeIndex + 1)
                        }
                    }
                    Player.STATE_IDLE -> {
                        bufferingStallStartMs = 0L
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlayPauseLabel()
                if (binding.danmakuView.isPrepared) {
                    if (isPlaying) binding.danmakuView.resume() else binding.danmakuView.pause()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val adTag = if (adFilterEnabled && M3u8AdFilterProxy.isProxyableM3u8(lastStreamUrl)) " · 去广告" else ""
                    binding.tvStreamBadge.text = "${videoSize.width}×${videoSize.height} · ${decoderMode.label}$adTag"
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "ExoPlayer error: ${error.errorCodeName} - ${error.message}")
                bufferingStallStartMs = 0L
                currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordFailure(it) }
                if (decoderMode != DecoderMode.SOFTWARE && error.errorCode in listOf(
                        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                        PlaybackException.ERROR_CODE_DECODING_FAILED
                    )
                ) {
                    decoderMode = DecoderMode.SOFTWARE
                    refreshSettingsPills()
                    showLoading("硬解失败，自动切换软件解码重试...")
                    recreatePlayerWithCurrentStream(exo.currentPosition)
                    return
                }
                attemptAutoFailover("播放异常 (${error.errorCodeName})，自动切换备用直连源...")
            }
        })

        player = exo
        binding.playerView.player = exo
        applyAspectMode()
        applySubtitleStyle()
    }

    private fun applySubtitleStyle() {
        val s = GlintApp.instance.settings
        binding.playerView.subtitleView?.apply {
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
            showInlineNotice("历史源已失效，请在详情页选择其他源")
            finish()
            return
        }
        showLoading("正在恢复播放进度...")
        lifecycleScope.launch {
            val detail = GlintApp.instance.spiderEngine.fetchDetail(site, vodId)
            if (detail == null || detail.flagGroups.isEmpty()) {
                showInlineNotice("无法加载该源剧集，请重新搜索切换源")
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
        binding.tvPlayerSubtitle.text = "[${detail.repoTag}] ${detail.siteName} · $groupName"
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
        showLoading("正在解析 [${detail.repoTag}] ${detail.siteName} 播放地址...")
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
                    if (!sniffedUrl.isNullOrBlank()) {
                        startMedia3Stream(sniffedUrl, resolved.headers + sniffHeaders, resolved.subtitleUrl)
                    } else if (resolved.url.startsWith("http", true)) {
                        startMedia3Stream(resolved.url, resolved.headers, resolved.subtitleUrl)
                    } else {
                        attemptAutoFailover("网页嗅探超时，尝试切换备用直连源...")
                    }
                }
            } else {
                startMedia3Stream(resolved.url, resolved.headers, resolved.subtitleUrl)
            }
        }
    }

    private fun startMedia3Stream(url: String, headers: Map<String, String>, subtitleUrl: String) {
        lastStreamUrl = url
        lastStreamHeaders = headers
        lastSubtitleUrl = subtitleUrl

        val playUrl = if (adFilterEnabled) M3u8AdFilterProxy.wrapUrl(url, headers) else url
        val okFactory = OkHttpDataSource.Factory(OkHttp.client())
        if (headers.isNotEmpty() && playUrl == url) {
            okFactory.setDefaultRequestProperties(headers)
        }
        val dataSourceFactory = DefaultDataSource.Factory(this, okFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)

        val itemBuilder = MediaItem.Builder().setUri(Uri.parse(playUrl))
        if (url.contains(".m3u8", true) || url.contains("m3u8", true) || playUrl.contains("/m3u8?")) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        } else if (url.contains(".mpd", true)) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
        }
        if (subtitleUrl.startsWith("http", true)) {
            val subMime = when {
                subtitleUrl.contains(".vtt", true) -> MimeTypes.TEXT_VTT
                subtitleUrl.contains(".ass", true) || subtitleUrl.contains(".ssa", true) -> MimeTypes.TEXT_SSA
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val subConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitleUrl))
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
        exo.setMediaSource(mediaSource)
        exo.prepare()
        exo.playWhenReady = true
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
            showInlineNotice("目标源不可用，已自动退回原源 [${prevDetail.repoTag}] ${prevDetail.siteName}", durationMs = 2400L)
            startMedia3Stream(rollbackStreamUrl, rollbackStreamHeaders, rollbackSubtitleUrl)
            return
        }
        val currentSiteKey = currentDetail?.siteKey
        val nextAlt = altSources.firstOrNull { it.siteKey != currentSiteKey }
        if (nextAlt != null && failoverAttempts < 3) {
            failoverAttempts++
            val savedPos = (player?.currentPosition ?: pendingResumeMs).coerceAtLeast(0L)
            showLoading("$reason (${nextAlt.repoTag}·${nextAlt.siteName})")
            altSources.remove(nextAlt)
            switchToAlternativeSource(nextAlt, savedPos)
        } else {
            hideLoading()
            showHud()
            showInlineNotice("$reason（可点击下方「换源」）", durationMs = 2600L)
        }
    }

    private fun switchToAlternativeSource(target: SourceVodRef, resumePosMs: Long) {
        val site = GlintApp.instance.repoManager.getSite(target.siteKey) ?: return
        val currentEpName = currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()
        showLoading("正在切换至 [${target.repoTag}] ${target.siteName}...")
        lifecycleScope.launch {
            val detail = GlintApp.instance.spiderEngine.fetchDetail(site, target.vodId)
            if (detail == null || detail.flagGroups.isEmpty()) {
                attemptAutoFailover("[${target.repoTag}] ${target.siteName} 无直连线路，继续切换...")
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

    private fun switchEpisode(newIndex: Int) {
        val eps = currentEpisodes()
        if (newIndex !in eps.indices) {
            showInlineNotice(if (newIndex < 0) "已经是第一集" else "已经是最后一集")
            return
        }
        saveHistoryNow()
        activeEpisodeIndex = newIndex
        pendingResumeMs = 0L
        failoverAttempts = 0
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
        openSideDrawerCleanly()
    }

    private fun openSourcesDrawer() {
        val list = mutableListOf<Pair<String, () -> Unit>>()
        val detail = currentDetail
        val currentEpName = currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()
        if (detail != null && detail.flagGroups.size > 1) {
            detail.flagGroups.forEachIndexed { idx, fg ->
                val mark = if (idx == activeFlagIndex) "（当前）" else ""
                list.add("本源线路 · ${fg.flagName}$mark" to {
                    val pos = player?.currentPosition ?: 0L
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
            val label = "[${src.repoTag}] ${src.siteName}$qText$latText" + if (isCur) "（当前）" else ""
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

        binding.tvDrawerTitle.text = "切换线路与跨仓源"
        binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(
            items = list.map { it.first },
            selectedIdx = -1
        ) { idx -> list.getOrNull(idx)?.second?.invoke() }
        openSideDrawerCleanly()
    }

    private fun openTracksDrawer() {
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
                binding.sideDrawer.visibility = View.GONE
            })
        }
        val s = GlintApp.instance.settings
        list.add("🔤 字幕字号：${s.subtitleSizeSp.toInt()}sp（点按切换）" to {
            s.subtitleSizeSp = when {
                s.subtitleSizeSp < 20f -> 22f
                s.subtitleSizeSp < 24f -> 26f
                s.subtitleSizeSp < 28f -> 30f
                else -> 18f
            }
            applySubtitleStyle()
            openTracksDrawer()
        })
        val posLabel = when {
            s.subtitleBottomFraction <= 0.065f -> "贴底"
            s.subtitleBottomFraction <= 0.12f -> "标准"
            else -> "偏高"
        }
        list.add("↕ 字幕高度：$posLabel（点按切换）" to {
            s.subtitleBottomFraction = when {
                s.subtitleBottomFraction <= 0.065f -> 0.10f
                s.subtitleBottomFraction <= 0.12f -> 0.16f
                else -> 0.05f
            }
            applySubtitleStyle()
            openTracksDrawer()
        })
        list.add("📱 手机扫码 9978 控制台可推送外挂 .srt/.vtt 字幕" to {
            binding.sideDrawer.visibility = View.GONE
            showInlineNotice("在手机浏览器打开 ${com.github.catvod.CatVodHost.getAddress(false)} 推送字幕", durationMs = 2800L)
        })

        binding.tvDrawerTitle.text = "音轨与字幕"
        binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(
            items = list.map { it.first },
            selectedIdx = -1
        ) { idx -> list.getOrNull(idx)?.second?.invoke() }
        openSideDrawerCleanly()
    }

    private fun openDanmakuCandidatesDrawer() {
        val epName = currentEpisodes().getOrNull(activeEpisodeIndex)?.name.orEmpty()
        binding.tvDrawerTitle.text = "搜索可选弹幕源..."
        binding.rvDrawerList.layoutManager = LinearLayoutManager(this)
        binding.rvDrawerList.adapter = SimpleDrawerAdapter(listOf("正在匹配全网候选弹幕..."), -1) {}
        openSideDrawerCleanly()
        lifecycleScope.launch {
            val candidates = DanmakuMatchService.searchCandidates(displayTitle, epName, activeEpisodeIndex)
            if (isFinishing || isDestroyed) return@launch
            if (candidates.isEmpty()) {
                binding.tvDrawerTitle.text = "切换弹幕源"
                binding.rvDrawerList.adapter = SimpleDrawerAdapter(listOf("暂未搜到更多候选弹幕"), -1) {
                    binding.sideDrawer.visibility = View.GONE
                }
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
                    val lines = DanmakuMatchService.fetchByEpisodeId(chosen.episodeId)
                    if (lines.isNotEmpty() && !isFinishing && !isDestroyed) {
                        runCatching { if (binding.danmakuView.isPrepared) binding.danmakuView.release() }
                        danmakuEnabled = true
                        GlintApp.instance.settings.danmakuEnabled = true
                        setupDanmakuView(lines)
                        showInlineNotice("已切换弹幕（共 ${lines.size} 条）")
                    } else {
                        showInlineNotice("该候选源暂无弹幕")
                    }
                }
            }
        }
    }

    private fun loadDanmakuForCurrentEpisode(spiderDanmakuUrl: String, episodeName: String) {
        danmakuJob?.cancel()
        runCatching {
            if (binding.danmakuView.isPrepared) binding.danmakuView.release()
        }
        danmakuJob = lifecycleScope.launch {
            val items = if (spiderDanmakuUrl.isNotBlank()) {
                DanmakuMatchService.fetchFromXmlUrl(spiderDanmakuUrl)
            } else {
                DanmakuMatchService.autoMatch(displayTitle, seasonLabel, episodeName, activeEpisodeIndex)
            }
            if (items.isNotEmpty() && !isFinishing && !isDestroyed) {
                setupDanmakuView(items)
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
            setScrollSpeedFactor(1.25f)
            setScaleTextSize(s.danmakuScale)
        }
        danmakuContext = ctx
        val parser = object : BaseDanmakuParser() {
            override fun parse(): Danmakus {
                val danmakus = Danmakus()
                for (line in items) {
                    val item = ctx.mDanmakuFactory.createDanmaku(BaseDanmaku.TYPE_SCROLL_RL, ctx) ?: continue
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
                binding.danmakuView.start(player?.currentPosition ?: 0L)
                if (!danmakuEnabled) binding.danmakuView.hide()
            }
            override fun updateTimer(timer: DanmakuTimer?) {}
            override fun danmakuShown(danmaku: BaseDanmaku?) {}
            override fun drawingFinished() {}
        })
        binding.danmakuView.prepare(parser, ctx)
    }

    private fun sampleNetworkSpeed() {
        val now = System.currentTimeMillis()
        val rx = TrafficStats.getUidRxBytes(Process.myUid())
        if (rx > 0 && lastRxBytes > 0 && now > lastRxSampleMs) {
            val dt = now - lastRxSampleMs
            val diff = (rx - lastRxBytes).coerceAtLeast(0L)
            currentSpeedBytesPerSec = (diff * 1000L) / dt
        }
        lastRxBytes = rx
        lastRxSampleMs = now

        val clock = clockFormat.format(Date())
        val speedStr = formatSpeedText(currentSpeedBytesPerSec)
        val sleepBadge = when {
            sleepTimerMode == SleepTimerMode.AFTER_EPISODE -> " · 🌙 本集后停"
            sleepTimerDeadlineMs > System.currentTimeMillis() -> {
                val minsLeft = (((sleepTimerDeadlineMs - System.currentTimeMillis()) + 59_999L) / 60_000L).coerceAtLeast(1L)
                " · 🌙 ${minsLeft}m"
            }
            else -> ""
        }
        binding.tvClockAndSpeed.text = (if (speedStr.isNotEmpty()) "$clock · $speedStr" else clock) + sleepBadge
        if (binding.loadingOverlay.visibility == View.VISIBLE && player?.playbackState == Player.STATE_BUFFERING) {
            binding.tvLoadingMsg.text = "正在缓冲... $speedStr"
        }
    }

    private fun formatSpeedText(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
        bytesPerSec >= 1024L -> "${bytesPerSec / 1024L} KB/s"
        else -> "0 KB/s"
    }

    private fun checkBufferingWatchdog() {
        val exo = player ?: return
        if (exo.playbackState == Player.STATE_BUFFERING && bufferingStallStartMs > 0L) {
            val stalledMs = System.currentTimeMillis() - bufferingStallStartMs
            if (stalledMs > 16_000L && currentSpeedBytesPerSec < 8_192L && altSources.isNotEmpty()) {
                bufferingStallStartMs = 0L
                currentDetail?.siteKey?.let { GlintApp.instance.healthEngine.recordFailure(it) }
                attemptAutoFailover("当前源缓冲卡死，自动切换备用高速源...")
            }
        }
    }

    private fun checkPreResolveAndOutro() {
        val exo = player ?: return
        if (!exo.isPlaying) return
        val dur = exo.duration
        val pos = exo.currentPosition
        if (dur <= 30_000L || pos <= 0L) return

        val eps = currentEpisodes()
        val nextIdx = activeEpisodeIndex + 1
        if (nextIdx >= eps.size) return

        val remainingMs = dur - pos

        // 1. Silently pre-resolve next episode during the final 75 seconds for zero-wait transition
        if (remainingMs in 1_000L..75_000L && preResolvedNextEpIndex != nextIdx && preResolveNextJob == null) {
            val detail = currentDetail
            val group = detail?.flagGroups?.getOrNull(activeFlagIndex)
            val nextEp = eps.getOrNull(nextIdx)
            val site = detail?.let { GlintApp.instance.repoManager.getSite(it.siteKey) }
            if (detail != null && group != null && nextEp != null && site != null) {
                preResolveNextJob = lifecycleScope.launch {
                    val res = GlintApp.instance.spiderEngine.resolvePlayUrl(site, group.flagName, nextEp.url, timeoutMs = 8000L)
                    if (!res.isPanCookieError && res.url.isNotBlank() && !res.parseNeeded) {
                        preResolvedNextEpIndex = nextIdx
                        preResolvedNextResult = res
                        Log.i(TAG, "Pre-resolved next episode [$nextIdx:${nextEp.name}] ready!")
                    }
                }
            }
        }

        // 2. Skip-outro or final-10s floating next-episode countdown card
        val triggerThresholdMs = if (skipOutroSec > 0 && dur > skipOutroSec * 3000L) {
            skipOutroSec * 1000L
        } else {
            10_000L
        }
        if (remainingMs <= triggerThresholdMs && !nextEpCountdownActive && nextEpCountdownCancelledForEp != activeEpisodeIndex) {
            startNextEpCountdown()
        }
    }

    private fun startNextEpCountdown() {
        nextEpCountdownActive = true
        nextEpCountdownSeconds = 5
        binding.nextEpOverlay.visibility = View.VISIBLE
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
        if (exo.isPlaying) exo.pause() else exo.play()
        updatePlayPauseLabel()
    }

    private fun updatePlayPauseLabel() {
        binding.btnPlayPause.text = if (player?.isPlaying == true) "❚❚ 暂停" else "▶ 播放"
    }

    private fun seekBy(deltaMs: Long, showCenterToast: Boolean = false) {
        val exo = player ?: return
        val dur = exo.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, dur)
        exo.seekTo(target)
        updateProgressUi()
        if (showCenterToast) {
            val sec = deltaMs / 1000L
            val sign = if (sec >= 0) "+${sec}秒" else "${sec}秒"
            val totalStr = if (exo.duration > 0) " / ${UiUtils.formatDuration(exo.duration)}" else ""
            showInlineNotice("$sign  ·  ${UiUtils.formatDuration(target)}$totalStr", durationMs = 1300L)
        }
    }

    private fun showInlineNotice(msg: String, durationMs: Long = 1800L) {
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
        val pos = exo.currentPosition
        if (dur > 0 && !isSeekingUser) {
            binding.tvTimeCurrent.text = UiUtils.formatDuration(pos)
            binding.tvTimeTotal.text = UiUtils.formatDuration(dur)
            binding.seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            binding.seekBar.secondaryProgress = ((exo.bufferedPosition * 1000L) / dur).toInt().coerceIn(0, 1000)
        }
    }

    private fun showHud() {
        binding.hudContainer.visibility = View.VISIBLE
        scheduleHideHud()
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
        val pos = if (finished && dur > 0L) dur else if (finished) 0L else (player?.currentPosition ?: 0L)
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
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            // Reset HUD auto-hide timer on EVERY remote navigation key so HUD never disappears mid-browsing!
            if (binding.hudContainer.visibility == View.VISIBLE && binding.sideDrawer.visibility != View.VISIBLE) {
                scheduleHideHud()
            }

            if (binding.sideDrawer.visibility != View.VISIBLE && binding.hudContainer.visibility != View.VISIBLE) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        seekBy(computeAcceleratedSeekDelta(-1), showCenterToast = true)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        seekBy(computeAcceleratedSeekDelta(1), showCenterToast = true)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        togglePlayPause(); showHud(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                        showHud(); return true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        if (nextEpCountdownActive) {
                            dismissNextEpOverlay(permanent = true)
                            return true
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressMs > 2500L) {
                            lastBackPressMs = now
                            showInlineNotice("再按一次返回键退出播放", durationMs = 2000L)
                            return true
                        }
                        saveHistoryNow()
                        finish()
                        return true
                    }
                }
            } else if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (binding.sideDrawer.visibility == View.VISIBLE) {
                    binding.sideDrawer.visibility = View.GONE
                    showHud()
                    return true
                }
                if (binding.hudContainer.visibility == View.VISIBLE) {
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

    override fun onPause() {
        super.onPause()
        saveHistoryNow()
        player?.pause()
    }

    override fun onStop() {
        super.onStop()
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.removeCallbacks(hideSeekIndicatorRunnable)
        mainHandler.removeCallbacks(nextEpCountdownRunnable)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(sleepTimerRunnable)
        saveHistoryNow()
        GlintApp.instance.webServer.updateNowPlaying(NowPlayingSnapshot(active = false))
        abandonAudioFocus()
        resolveJob?.cancel()
        danmakuJob?.cancel()
        clearNextEpPreResolve()
        sniffer.cancel()
        runCatching { binding.danmakuView.release() }
        releasePlayerOnly()
        super.onDestroy()
    }

    private fun releasePlayerOnly() {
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
                textSize = 13f
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = UiUtils.dp(parent.context, 8)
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
