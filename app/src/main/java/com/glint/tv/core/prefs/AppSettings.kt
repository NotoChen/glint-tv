package com.glint.tv.core.prefs

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class WorkPlayPrefs(
    val skipIntroSec: Int = 0,
    val skipOutroSec: Int = 0,
    val speed: Float = 1.0f,
    val preferredAudioLang: String = "",
    val preferredTextLang: String = "",
    val subtitlesDisabled: Boolean = false,
    val danmakuOffsetMs: Long = 0L
)

enum class DecoderMode(val key: String, val label: String) {
    AUTO("auto", "智能硬解"),
    HARDWARE("hw", "强制硬解"),
    SOFTWARE("sw", "软件解码");

    fun next(): DecoderMode = when (this) {
        AUTO -> HARDWARE
        HARDWARE -> SOFTWARE
        SOFTWARE -> AUTO
    }

    companion object {
        fun fromKey(key: String?): DecoderMode = values().firstOrNull { it.key == key } ?: AUTO
    }
}

enum class AspectMode(val key: String, val label: String) {
    FIT("fit", "默认适应"),
    FILL("fill", "全屏铺满"),
    RATIO_16_9("16_9", "16:9"),
    RATIO_4_3("4_3", "4:3");

    fun next(): AspectMode = when (this) {
        FIT -> FILL
        FILL -> RATIO_16_9
        RATIO_16_9 -> RATIO_4_3
        RATIO_4_3 -> FIT
    }
}

enum class TvFontSize(val key: String, val label: String, val scale: Float) {
    STANDARD("standard", "标准", 1.0f),
    LARGE("large", "大号（适合远距观影）", 1.12f),
    XLARGE("xlarge", "特大号（长辈模式）", 1.24f);

    fun next(): TvFontSize = when (this) {
        STANDARD -> LARGE
        LARGE -> XLARGE
        XLARGE -> STANDARD
    }

    companion object {
        fun fromKey(key: String?): TvFontSize = values().firstOrNull { it.key == key } ?: STANDARD
    }
}

enum class DohProvider(val key: String, val label: String, val endpointUrl: String) {
    OFF("off", "关闭（系统 DNS）", ""),
    ALIDNS("alidns", "阿里加密 DNS (AliDNS)", "https://dns.alidns.com/resolve"),
    DNSPOD("dnspod", "腾讯加密 DNS (DNSPod)", "https://doh.pub/resolve"),
    CLOUDFLARE("cloudflare", "Cloudflare 加密 DNS", "https://cloudflare-dns.com/dns-query");

    fun next(): DohProvider = values()[(ordinal + 1) % values().size]

    companion object {
        fun fromKey(key: String?): DohProvider = values().firstOrNull { it.key == key } ?: OFF
    }
}

enum class AudioBoostLevel(val key: String, val label: String, val gainMillibels: Int) {
    OFF("off", "关闭（原声）", 0),
    SOFT("soft", "人声轻增 (+4dB)", 400),
    CINEMA("cinema", "影院增强 (+8dB)", 800),
    STRONG("strong", "强力增音 (+12dB)", 1200);

    fun next(): AudioBoostLevel = values()[(ordinal + 1) % values().size]

    companion object {
        fun fromKey(key: String?): AudioBoostLevel = values().firstOrNull { it.key == key } ?: OFF
    }
}

enum class SubtitleStylePreset(val key: String, val label: String) {
    CINEMA_OUTLINE("outline", "影院白字描边"),
    SOFT_BOX("soft_box", "柔黑半透底"),
    HIGH_CONTRAST("amber_box", "暖黄高对比");

    fun next(): SubtitleStylePreset = values()[(ordinal + 1) % values().size]

    companion object {
        fun fromKey(key: String?): SubtitleStylePreset = values().firstOrNull { it.key == key } ?: CINEMA_OUTLINE
    }
}

class AppSettings(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences("glint_settings_v1", Context.MODE_PRIVATE)

    var decoderMode: DecoderMode
        get() = DecoderMode.fromKey(prefs.getString("decoder_mode", DecoderMode.AUTO.key))
        set(value) = prefs.edit().putString("decoder_mode", value.key).apply()

    var defaultSpeed: Float
        get() = prefs.getFloat("default_speed", 1.0f).coerceIn(0.5f, 2.5f)
        set(value) = prefs.edit().putFloat("default_speed", value.coerceIn(0.5f, 2.5f)).apply()

    var skipIntroSec: Int
        get() = prefs.getInt("skip_intro_sec", 0).coerceIn(0, 300)
        set(value) = prefs.edit().putInt("skip_intro_sec", value.coerceIn(0, 300)).apply()

    var skipOutroSec: Int
        get() = prefs.getInt("skip_outro_sec", 0).coerceIn(0, 300)
        set(value) = prefs.edit().putInt("skip_outro_sec", value.coerceIn(0, 300)).apply()

    var danmakuEnabled: Boolean
        get() = prefs.getBoolean("danmaku_enabled", true)
        set(value) = prefs.edit().putBoolean("danmaku_enabled", value).apply()

    var aspectMode: AspectMode
        get() = AspectMode.values().firstOrNull { it.key == prefs.getString("aspect_mode", AspectMode.FIT.key) } ?: AspectMode.FIT
        set(value) = prefs.edit().putString("aspect_mode", value.key).apply()

    var adFilterEnabled: Boolean
        get() = prefs.getBoolean("ad_filter_enabled", true)
        set(value) = prefs.edit().putBoolean("ad_filter_enabled", value).apply()

    var filterCamEnabled: Boolean
        get() = prefs.getBoolean("filter_cam_enabled", true)
        set(value) {
            prefs.edit().putBoolean("filter_cam_enabled", value).apply()
            com.glint.tv.core.config.PanFilter.filterCamEnabled = value
        }

    var hiddenCategories: Set<String>
        get() = prefs.getString("hidden_categories", "").orEmpty()
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        set(value) = prefs.edit().putString("hidden_categories", value.joinToString(",")).apply()

    fun toggleCategoryHidden(catKey: String): Boolean {
        val next = hiddenCategories.toMutableSet()
        val nowHidden = if (catKey in next) {
            next.remove(catKey)
            false
        } else {
            next.add(catKey)
            true
        }
        hiddenCategories = next
        return nowHidden
    }

    var danmakuAlphaPct: Int
        get() = prefs.getInt("danmaku_alpha_pct", 80).coerceIn(30, 100)
        set(value) = prefs.edit().putInt("danmaku_alpha_pct", value.coerceIn(30, 100)).apply()

    var danmakuScale: Float
        get() = prefs.getFloat("danmaku_scale", 1.0f).coerceIn(0.75f, 1.4f)
        set(value) = prefs.edit().putFloat("danmaku_scale", value.coerceIn(0.75f, 1.4f)).apply()

    var danmakuMaxLines: Int
        get() = prefs.getInt("danmaku_max_lines", 5).coerceIn(2, 10)
        set(value) = prefs.edit().putInt("danmaku_max_lines", value.coerceIn(2, 10)).apply()

    var danmakuFilterSpam: Boolean
        get() = prefs.getBoolean("danmaku_filter_spam", true)
        set(value) = prefs.edit().putBoolean("danmaku_filter_spam", value).apply()

    var danmakuAreaHalf: Boolean
        get() = prefs.getBoolean("danmaku_area_half", true)
        set(value) = prefs.edit().putBoolean("danmaku_area_half", value).apply()

    var subtitleSizeSp: Float
        get() = prefs.getFloat("subtitle_size_sp", 22f).coerceIn(16f, 34f)
        set(value) = prefs.edit().putFloat("subtitle_size_sp", value.coerceIn(16f, 34f)).apply()

    var subtitleBottomFraction: Float
        get() = prefs.getFloat("subtitle_bottom_frac", 0.08f).coerceIn(0.04f, 0.20f)
        set(value) = prefs.edit().putFloat("subtitle_bottom_frac", value.coerceIn(0.04f, 0.20f)).apply()

    var subtitleOffsetMs: Long
        get() = prefs.getLong("subtitle_offset_ms", 0L).coerceIn(-10_000L, 10_000L)
        set(value) = prefs.edit().putLong("subtitle_offset_ms", value.coerceIn(-10_000L, 10_000L)).apply()

    var tvFontSize: TvFontSize
        get() = TvFontSize.fromKey(prefs.getString("tv_font_size", TvFontSize.STANDARD.key))
        set(value) = prefs.edit().putString("tv_font_size", value.key).apply()

    var dohProvider: DohProvider
        get() = DohProvider.fromKey(prefs.getString("doh_provider", DohProvider.OFF.key))
        set(value) = prefs.edit().putString("doh_provider", value.key).apply()

    var audioBoostLevel: AudioBoostLevel
        get() = AudioBoostLevel.fromKey(prefs.getString("audio_boost_level", AudioBoostLevel.OFF.key))
        set(value) = prefs.edit().putString("audio_boost_level", value.key).apply()

    var autoFrameRateEnabled: Boolean
        get() = prefs.getBoolean("auto_frame_rate_enabled", false)
        set(value) = prefs.edit().putBoolean("auto_frame_rate_enabled", value).apply()

    var nightModeEnabled: Boolean
        get() = prefs.getBoolean("night_mode_enabled", false)
        set(value) = prefs.edit().putBoolean("night_mode_enabled", value).apply()

    var tunnelingEnabled: Boolean
        get() = prefs.getBoolean("tunneling_enabled", false)
        set(value) = prefs.edit().putBoolean("tunneling_enabled", value).apply()

    var audioDelayMs: Int
        get() = prefs.getInt("audio_delay_ms", 0).coerceIn(-250, 600)
        set(value) = prefs.edit().putInt("audio_delay_ms", value.coerceIn(-250, 600)).apply()

    var subtitleStyle: SubtitleStylePreset
        get() = SubtitleStylePreset.fromKey(prefs.getString("subtitle_style", SubtitleStylePreset.CINEMA_OUTLINE.key))
        set(value) = prefs.edit().putString("subtitle_style", value.key).apply()

    var customDanmuApiUrl: String
        get() = prefs.getString("custom_danmu_api_url", "").orEmpty().trim()
        set(value) = prefs.edit().putString("custom_danmu_api_url", value.trim().trimEnd('/')).apply()

    var familySafeMode: Boolean
        get() = prefs.getBoolean("family_safe_mode", false)
        set(value) {
            prefs.edit().putBoolean("family_safe_mode", value).apply()
            com.glint.tv.core.config.PanFilter.familySafeMode = value
        }

    var introSkipApiEnabled: Boolean
        get() = prefs.getBoolean("intro_skip_api_enabled", true)
        set(value) = prefs.edit().putBoolean("intro_skip_api_enabled", value).apply()

    var webDavUrl: String
        get() = prefs.getString("webdav_url", "").orEmpty().trim()
        set(value) = prefs.edit().putString("webdav_url", value.trim()).apply()

    var webDavUser: String
        get() = prefs.getString("webdav_user", "").orEmpty().trim()
        set(value) = prefs.edit().putString("webdav_user", value.trim()).apply()

    var webDavPass: String
        get() = prefs.getString("webdav_pass", "").orEmpty()
        set(value) = prefs.edit().putString("webdav_pass", value).apply()

    var webDavLastSyncAt: Long
        get() = prefs.getLong("webdav_last_sync_at", 0L)
        set(value) = prefs.edit().putLong("webdav_last_sync_at", value).apply()

    fun exportToJson(): JSONObject = JSONObject().apply {
        put("decoder_mode", decoderMode.key)
        put("default_speed", defaultSpeed.toDouble())
        put("skip_intro_sec", skipIntroSec)
        put("skip_outro_sec", skipOutroSec)
        put("danmaku_enabled", danmakuEnabled)
        put("aspect_mode", aspectMode.key)
        put("ad_filter_enabled", adFilterEnabled)
        put("filter_cam_enabled", filterCamEnabled)
        put("hidden_categories", hiddenCategories.joinToString(","))
        put("danmaku_alpha_pct", danmakuAlphaPct)
        put("danmaku_scale", danmakuScale.toDouble())
        put("danmaku_max_lines", danmakuMaxLines)
        put("danmaku_filter_spam", danmakuFilterSpam)
        put("danmaku_area_half", danmakuAreaHalf)
        put("subtitle_size_sp", subtitleSizeSp.toDouble())
        put("subtitle_bottom_frac", subtitleBottomFraction.toDouble())
        put("subtitle_offset_ms", subtitleOffsetMs)
        put("tv_font_size", tvFontSize.key)
        put("doh_provider", dohProvider.key)
        put("audio_boost_level", audioBoostLevel.key)
        put("auto_frame_rate_enabled", autoFrameRateEnabled)
        put("night_mode_enabled", nightModeEnabled)
        put("tunneling_enabled", tunnelingEnabled)
        put("audio_delay_ms", audioDelayMs)
        put("subtitle_style", subtitleStyle.key)
        put("custom_danmu_api_url", customDanmuApiUrl)
        put("family_safe_mode", familySafeMode)
        put("intro_skip_api_enabled", introSkipApiEnabled)
        prefs.getString("work_play_prefs_v1", null)?.let { put("work_play_prefs_v1", it) }
        prefs.getString("search_history", null)?.let { put("search_history", it) }
    }

    fun importFromJson(obj: JSONObject?) {
        if (obj == null) return
        obj.optString("decoder_mode").takeIf { it.isNotBlank() }?.let { decoderMode = DecoderMode.fromKey(it) }
        if (obj.has("default_speed")) defaultSpeed = obj.optDouble("default_speed", 1.0).toFloat()
        if (obj.has("skip_intro_sec")) skipIntroSec = obj.optInt("skip_intro_sec", 0)
        if (obj.has("skip_outro_sec")) skipOutroSec = obj.optInt("skip_outro_sec", 0)
        if (obj.has("danmaku_enabled")) danmakuEnabled = obj.optBoolean("danmaku_enabled", true)
        obj.optString("aspect_mode").takeIf { it.isNotBlank() }?.let { k ->
            AspectMode.values().firstOrNull { it.key == k }?.let { aspectMode = it }
        }
        if (obj.has("ad_filter_enabled")) adFilterEnabled = obj.optBoolean("ad_filter_enabled", true)
        if (obj.has("filter_cam_enabled")) filterCamEnabled = obj.optBoolean("filter_cam_enabled", true)
        if (obj.has("hidden_categories")) {
            hiddenCategories = obj.optString("hidden_categories").split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }
        if (obj.has("danmaku_alpha_pct")) danmakuAlphaPct = obj.optInt("danmaku_alpha_pct", 80)
        if (obj.has("danmaku_scale")) danmakuScale = obj.optDouble("danmaku_scale", 1.0).toFloat()
        if (obj.has("danmaku_max_lines")) danmakuMaxLines = obj.optInt("danmaku_max_lines", 5)
        if (obj.has("danmaku_filter_spam")) danmakuFilterSpam = obj.optBoolean("danmaku_filter_spam", true)
        if (obj.has("danmaku_area_half")) danmakuAreaHalf = obj.optBoolean("danmaku_area_half", true)
        if (obj.has("subtitle_size_sp")) subtitleSizeSp = obj.optDouble("subtitle_size_sp", 22.0).toFloat()
        if (obj.has("subtitle_bottom_frac")) subtitleBottomFraction = obj.optDouble("subtitle_bottom_frac", 0.08).toFloat()
        if (obj.has("subtitle_offset_ms")) subtitleOffsetMs = obj.optLong("subtitle_offset_ms", 0L)
        obj.optString("tv_font_size").takeIf { it.isNotBlank() }?.let { tvFontSize = TvFontSize.fromKey(it) }
        obj.optString("doh_provider").takeIf { it.isNotBlank() }?.let { dohProvider = DohProvider.fromKey(it) }
        obj.optString("audio_boost_level").takeIf { it.isNotBlank() }?.let { audioBoostLevel = AudioBoostLevel.fromKey(it) }
        if (obj.has("auto_frame_rate_enabled")) autoFrameRateEnabled = obj.optBoolean("auto_frame_rate_enabled", false)
        if (obj.has("night_mode_enabled")) nightModeEnabled = obj.optBoolean("night_mode_enabled", false)
        if (obj.has("tunneling_enabled")) tunnelingEnabled = obj.optBoolean("tunneling_enabled", false)
        if (obj.has("audio_delay_ms")) audioDelayMs = obj.optInt("audio_delay_ms", 0)
        obj.optString("subtitle_style").takeIf { it.isNotBlank() }?.let { subtitleStyle = SubtitleStylePreset.fromKey(it) }
        if (obj.has("custom_danmu_api_url")) customDanmuApiUrl = obj.optString("custom_danmu_api_url", "")
        if (obj.has("family_safe_mode")) familySafeMode = obj.optBoolean("family_safe_mode", false)
        if (obj.has("intro_skip_api_enabled")) introSkipApiEnabled = obj.optBoolean("intro_skip_api_enabled", true)
        obj.optString("work_play_prefs_v1").takeIf { it.startsWith("{") }?.let {
            prefs.edit().putString("work_play_prefs_v1", it).apply()
        }
        obj.optString("search_history").takeIf { it.startsWith("[") }?.let {
            prefs.edit().putString("search_history", it).apply()
        }
    }

    fun getWorkPlayPrefs(canonicalKey: String): WorkPlayPrefs {
        if (canonicalKey.isBlank()) return WorkPlayPrefs(skipIntroSec, skipOutroSec, defaultSpeed)
        val raw = prefs.getString("work_play_prefs_v1", null) ?: return WorkPlayPrefs(skipIntroSec, skipOutroSec, defaultSpeed)
        return try {
            val o = JSONObject(raw).optJSONObject(canonicalKey)
                ?: return WorkPlayPrefs(skipIntroSec, skipOutroSec, defaultSpeed)
            WorkPlayPrefs(
                skipIntroSec = o.optInt("intro", skipIntroSec).coerceIn(0, 300),
                skipOutroSec = o.optInt("outro", skipOutroSec).coerceIn(0, 300),
                speed = o.optDouble("speed", defaultSpeed.toDouble()).toFloat().coerceIn(0.5f, 2.5f),
                preferredAudioLang = o.optString("audio_lang", ""),
                preferredTextLang = o.optString("text_lang", ""),
                subtitlesDisabled = o.optBoolean("sub_disabled", false),
                danmakuOffsetMs = o.optLong("dm_offset_ms", 0L).coerceIn(-60_000L, 60_000L)
            )
        } catch (_: Throwable) {
            WorkPlayPrefs(skipIntroSec, skipOutroSec, defaultSpeed)
        }
    }

    fun saveWorkPlayPrefs(canonicalKey: String, workPrefs: WorkPlayPrefs) {
        if (canonicalKey.isBlank()) return
        try {
            val root = prefs.getString("work_play_prefs_v1", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: JSONObject()
            root.put(canonicalKey, JSONObject().apply {
                put("intro", workPrefs.skipIntroSec.coerceIn(0, 300))
                put("outro", workPrefs.skipOutroSec.coerceIn(0, 300))
                put("speed", workPrefs.speed.toDouble())
                put("audio_lang", workPrefs.preferredAudioLang)
                put("text_lang", workPrefs.preferredTextLang)
                put("sub_disabled", workPrefs.subtitlesDisabled)
                put("dm_offset_ms", workPrefs.danmakuOffsetMs.coerceIn(-60_000L, 60_000L))
                put("ts", System.currentTimeMillis())
            })
            // Cap to 120 most recent works
            if (root.length() > 120) {
                val keys = mutableListOf<Pair<String, Long>>()
                root.keys().forEach { k -> keys.add(k to (root.optJSONObject(k)?.optLong("ts", 0L) ?: 0L)) }
                keys.sortedBy { it.second }.take(root.length() - 100).forEach { root.remove(it.first) }
            }
            prefs.edit().putString("work_play_prefs_v1", root.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    fun getSearchHistory(): List<String> {
        val raw = prefs.getString("search_history", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val s = arr.optString(i).trim()
                if (s.isNotEmpty() && !isGarbledQuery(s)) s else null
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun addSearchHistory(query: String) {
        val clean = query.trim()
        if (clean.isEmpty() || isGarbledQuery(clean)) return
        val list = getSearchHistory().filterNot { it.equals(clean, ignoreCase = true) }.toMutableList()
        list.add(0, clean)
        val trimmed = list.take(16)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it) }
        prefs.edit().putString("search_history", arr.toString()).apply()
    }

    fun removeSearchHistory(query: String) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        val list = getSearchHistory().filterNot { it.equals(clean, ignoreCase = true) }
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs.edit().putString("search_history", arr.toString()).apply()
    }

    fun clearSearchHistory() {
        prefs.edit().remove("search_history").apply()
    }

    companion object {
        fun isGarbledQuery(q: String): Boolean {
            val trimmed = q.trim()
            if (trimmed.isEmpty()) return true
            // Guard against mojibake "????" or replacement chars
            val qMarks = trimmed.count { it == '?' || it == '\uFFFD' }
            return qMarks >= 2 && qMarks * 2 >= trimmed.length
        }
    }
}
