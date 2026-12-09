package com.glint.tv.core.prefs

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class WorkPlayPrefs(
    val skipIntroSec: Int = 0,
    val skipOutroSec: Int = 0,
    val speed: Float = 1.0f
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

    var subtitleSizeSp: Float
        get() = prefs.getFloat("subtitle_size_sp", 22f).coerceIn(16f, 34f)
        set(value) = prefs.edit().putFloat("subtitle_size_sp", value.coerceIn(16f, 34f)).apply()

    var subtitleBottomFraction: Float
        get() = prefs.getFloat("subtitle_bottom_frac", 0.08f).coerceIn(0.04f, 0.20f)
        set(value) = prefs.edit().putFloat("subtitle_bottom_frac", value.coerceIn(0.04f, 0.20f)).apply()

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
        put("subtitle_size_sp", subtitleSizeSp.toDouble())
        put("subtitle_bottom_frac", subtitleBottomFraction.toDouble())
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
        if (obj.has("subtitle_size_sp")) subtitleSizeSp = obj.optDouble("subtitle_size_sp", 22.0).toFloat()
        if (obj.has("subtitle_bottom_frac")) subtitleBottomFraction = obj.optDouble("subtitle_bottom_frac", 0.08).toFloat()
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
                speed = o.optDouble("speed", defaultSpeed.toDouble()).toFloat().coerceIn(0.5f, 2.5f)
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
