package com.glint.tv.core.config

import com.glint.tv.core.model.SiteConfig
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Built-in 3-layer Anti-Pan engine:
 * 1. Static keyword & Spider API token filtering (covering mainstream repos like 饭太硬 & 王二小)
 * 2. Play flag & episode URL filtering (strips cloud-drive/magnet lines even inside hybrid sites)
 * 3. Runtime auto-learning blacklist (catches disguised pan sites that demand pan Cookie/Token on play)
 */
object PanFilter {

    interface LearnedStore {
        fun load(): Set<String>
        fun save(apis: Set<String>)
    }

    private var store: LearnedStore? = null
    private val learnedApis = CopyOnWriteArraySet<String>()
    @Volatile
    var filterCamEnabled: Boolean = true
    @Volatile
    var familySafeMode: Boolean = false

    private val FAMILY_SAFE_BLOCK_TOKENS = arrayOf(
        "恐怖", "惊悚", "血腥", "僵尸", "鬼片", "丧尸", "限制级", "r级", "18+", "成人", "午夜", "情色", "伦理", "三级",
        "犯罪", "黑帮", "暴力", "杀手", "虐杀", "禁片", "nc-17", "nsfw", "av", "色情"
    )

    fun isBlockedByFamilySafeMode(title: String?, typeName: String? = "", remarks: String? = ""): Boolean {
        if (!familySafeMode) return false
        val combined = "${safeLower(title)} ${safeLower(typeName)} ${safeLower(remarks)}"
        return FAMILY_SAFE_BLOCK_TOKENS.any { token ->
            if (token == "av") containsWordBoundary(combined, "av") else combined.contains(token)
        }
    }

    fun attachStore(learnedStore: LearnedStore) {
        store = learnedStore
        learnedApis.clear()
        learnedApis.addAll(learnedStore.load().map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() })
    }

    private val PAN_KEYWORDS = arrayOf(
        "网盘", "云盘", "盘搜", "搜盘", "盘聚", "盘友", "盘库", "盘迷", "盘她", "盘他", "爱盘", "全盘", "四盘", "原盘",
        "分享盘", "小纸条", "玩偶", "木偶", "蜡笔", "虎斑", "雷鲸", "花卷", "七味", "蜗牛", "逸动", "多多", "快影", "剧透",
        "二小", "欧歌", "至臻",
        "夸克", "夸父", "quark", "优汐", "抠抠", "嘟嘟",
        "阿里云盘", "阿里盘", "alipan", "aliyunpan", "aliyundrive",
        "115网盘", "115盘", "115云", "115share", "115┃", "115分享",
        "uc网盘", "uc盘", "ucpan", "ucdisk", "drive.uc.cn", "uc4k", "uc原画",
        "天翼云盘", "天翼盘", "tianyi", "cloud.189.cn", "189pan",
        "移动云盘", "和彩云", "caiyun", "139pan", "yun.139.com",
        "百度网盘", "百度云盘", "baidupan", "pan.baidu.com",
        "123网盘", "123盘", "123pan", "123684", "123865",
        "迅雷云盘", "迅雷网盘", "pan.xunlei.com", "xunleipan",
        "蓝奏", "lanzou",
        "pikpak", "mypikpak",
        "alist", "webdav", "emby",
        "磁力", "magnet", "bt天堂", "种子", "配置┃中心", "配置中心", "扫码登录", "网盘登录"
    )

    private val PAN_API_TOKENS = arrayOf(
        "csp_wogg", "csp_wobg", "csp_mogg", "csp_labi", "csp_erxiao", "csp_huban", "csp_leijing",
        "csp_yiso", "csp_yisou", "csp_zhaozy", "csp_upyun", "csp_pansou", "csp_pansearch",
        "csp_qkpanso", "csp_quark", "csp_ali", "csp_alipan", "csp_paper", "csp_dovx",
        "csp_gitcafe", "csp_alist", "csp_webdav", "csp_115", "csp_123",
        "csp_tianyi", "csp_uc", "csp_baidu", "csp_thunder", "csp_xunlei", "csp_yunpan",
        "csp_yingso", "csp_tgsou", "csp_tgsearch", "csp_ouge", "csp_mihdr", "csp_zhizhen",
        "csp_duoduo", "csp_xiaosa", "csp_muou", "csp_wanou", "csp_yidong",
        "csp_mydrive", "csp_mypan", "csp_panconfig", "csp_seedhub",
        "csp_s_zps", "csp_ypanso", "csp_bpanso", "csp_kkss", "csp_uuss",
        "csp_ainewhuajuan", "csp_ainewwogg", "csp_ainewguanying", "csp_aiqwmkv",
        "csp_ainewpianku", "csp_ainewhuban", "csp_ainewmuou", "csp_ainewduoduo",
        "csp_ainewkuaiying", "csp_ainewlabi", "csp_ainewjutou", "csp_ainewlibvio",
        "csp_ainewzhinan4k", "csp_ainewwoniu4k", "csp_aipan1me", "csp_ainewyidong4k",
        "csp_fakeai115share", "csp_emby", "csp_soaihaiyin", "csp_soaipansoo",
        "csp_soaiaipan", "csp_sokaka", "csp_soaiquanpan", "csp_sixv",
        "csp_manjuai", "csp_duanjuai",
        "csp_wexconfig", "csp_wexquark", "csp_wexali", "csp_wexuc", "csp_wex115",
        "csp_wex123", "csp_wextianyi", "csp_wexbaidu", "csp_wexbaiduyun", "csp_wexxunlei",
        "csp_wexyidong", "csp_wexemby", "csp_wexalist", "csp_wexalllive",
        "type=quark", "type=uc", "type=ali", "type=115", "type=123", "type=baidu",
        "type=tianyi", "type=mobile", "type=xunlei", "type=pan", "type=alist"
    )

    private val NON_VIDEO_UTILITY_TOKENS = arrayOf(
        "push_agent", "csp_push", "csp_config", "csp_local", "csp_bili", "csp_yinyue",
        "csp_kugou", "csp_music", "csp_book", "csp_xs", "csp_ting", "csp_radio",
        "csp_douban", "csp_ygp", "csp_market", "csp_notice"
    )

    fun isPanOrUtilitySite(key: String?, name: String?, api: String?, ext: String?, type: Int): Boolean {
        val k = safeLower(key)
        val n = safeLower(name)
        val a = safeLower(api)
        val e = safeLower(ext)

        // Exclude non-movie/TV push/config/book/radio utility sites from catalog
        if (k == "push_agent" || NON_VIDEO_UTILITY_TOKENS.any { a.contains(it) || k == it }) {
            return true
        }
        if (n.contains("配置") && (n.contains("中心") || n.contains("扫码") || n.contains("token"))) {
            return true
        }
        if (n.contains("有声") || n.contains("听书") || n.contains("小说") || n.contains("相声") || n.contains("评书") || n.contains("戏曲") || n.contains("音乐") || n.contains("mv┃") || n.contains("ktv")) {
            return true
        }
        if (n.contains("直播") || n.contains("看球") || n.contains("体育") || n.contains("球赛") || a.contains("csp_doubao")) {
            // Live / sports replay sources are excluded per user preference (no live TV)
            return true
        }
        if (n.contains("预告") || n.contains("豆瓣") || n.contains("免费分享") || n.contains("更新日期") || n.contains("公告")) {
            return true
        }
        if (n.contains("解说") || n.contains("说电影") || n.contains("讲电影") || n.contains("速看") || n.contains("影评") || n.contains("混剪") || a.contains("jieshuo")) {
            return true
        }

        // Layer 3: Runtime auto-learned hidden pan APIs
        if (a.isNotEmpty() && learnedApis.contains(a)) {
            return true
        }

        // Layer 1A: Explicit spider API tokens
        for (token in PAN_API_TOKENS) {
            if (a.contains(token) || k == token) {
                return true
            }
        }

        // Layer 1B: Traditional CMS (type 0 / 1) — avoid false positives like "百度资源"
        if (type == 0 || type == 1) {
            val combined = "$k $n $a"
            return PAN_KEYWORDS.any { combined.contains(it) }
        }

        // Layer 1C: Spider / JS / App sites (type 3 / 4)
        val meta = "$k $n $a"
        if (PAN_KEYWORDS.any { meta.contains(it) }) {
            return true
        }

        if (n.contains("盘") || n.contains("推送") || k.contains("pan") || a.contains("pan")) {
            if (!n.contains("盘古") && !n.contains("棋盘") && !n.contains("沙盘") && !n.contains("复盘")) {
                if (n.contains("盘") || n.contains("推送")
                    || containsWordBoundary(k, "pan")
                    || containsWordBoundary(a, "pan")
                ) {
                    return true
                }
            }
        }

        // Layer 1D: Check ext for cloud-drive links or cookie/token keys (preserve hybrid libvio)
        if (e.isNotEmpty() && !a.contains("libvio")) {
            if (e.contains("cloud-drive")
                || e.contains("pan.quark.cn")
                || e.contains("www.alipan.com")
                || e.contains("www.aliyundrive.com")
                || e.contains("drive.uc.cn")
                || e.contains("pan.baidu.com")
                || e.contains("cloud.189.cn")
                || e.contains("115.com")
                || e.contains("123pan.com")
                || e.contains("pan.xunlei.com")
                || e.contains("mypikpak.com")
                || e.contains("ali_token")
                || e.contains("quark_cookie")
                || e.contains("uc_cookie")
                || e.contains("115_cookie")
            ) {
                return true
            }
        }

        return false
    }

    fun isPanSite(site: SiteConfig): Boolean =
        isPanOrUtilitySite(site.rawKey, site.name, site.api, site.ext, site.type)

    fun isPanPlayFlag(flag: String?): Boolean {
        val lower = safeLower(flag)
        if (lower.isEmpty()) return false
        if (PAN_KEYWORDS.any { lower.contains(it) }) return true
        if (containsWordBoundary(lower, "uc") || lower.startsWith("uc") && (lower.length <= 4 || lower.contains("4k") || lower.contains("原画") || lower.contains("线") || lower.contains("盘") || lower.contains("普画"))) {
            return true
        }
        if (containsWordBoundary(lower, "pan") || containsWordBoundary(lower, "ali") || containsWordBoundary(lower, "push")) {
            return true
        }
        return lower.contains("夸克") || lower.contains("阿里") || lower.contains("115")
            || lower.contains("天翼") || lower.contains("189") || lower.contains("139")
            || lower.contains("移动4k") || lower.contains("移动云") || lower.contains("百度")
            || lower.contains("123") && (lower.contains("盘") || lower.contains("云") || lower.contains("4k") || lower.contains("原画"))
            || lower.contains("迅雷") || lower.contains("网盘") || lower.contains("云盘")
            || lower.contains("推送") || lower.contains("扫码") || lower.contains("登录")
            || lower.contains("预告") || lower.contains("花絮")
            || lower.contains("解说") || lower.contains("速看") || lower.contains("影评") || lower.contains("混剪")
    }

    private val TRAILER_TITLE_TOKENS = arrayOf(
        "预告片", "先导预告", "终极预告", "定档预告", "剧场版预告", "官方预告", "首支预告", "最新预告",
        "先导片", "宣传片", "幕后花絮", "精彩花絮", "trailer", "teaser",
        "电影解说", "影视解说", "剧集解说", "动漫解说", "动画解说", "美剧解说", "韩剧解说", "日剧解说",
        "一口气看完", "一口气看", "分钟看完", "分钟讲完", "分钟带你看", "分钟速看", "速看版", "速看",
        "说电影", "讲电影", "聊电影", "评电影", "深度解析", "深度解读", "深度影评", "影评",
        "高燃混剪", "混剪", "烂片吐槽", "吐槽电影", "电影吐槽", "拉片",
        "毒舌电影", "宇哥讲电影", "刘哔电影", "阿斗归来了", "哇萨比抓马"
    )

    private val COMMENTARY_TITLE_REGEX = Regex("解说(?!员)")
    private val QUICK_RECAP_TITLE_REGEX = Regex("(?:\\d+|[一二两三四五六七八九十几]+)\\s*分钟(?:带你)?(?:看完|讲完|聊完|速看|解析|解读|了解)")

    private val TRAILER_REMARK_TOKENS = arrayOf(
        "预告", "先导", "花絮", "片花", "彩蛋", "宣传片", "敬请期待", "即将上映", "未上映",
        "筹备中", "定档", "预约", "解说", "速看", "影评", "混剪", "剪辑", "说电影", "讲电影",
        "吐槽", "深度解析", "深度解读", "trailer", "teaser", "pv"
    )

    private val TRAILER_TITLE_SUFFIX_REGEX = Regex(
        "(?:[\\s\\[【(（·:：\\-]|^)(?:预告|先导|花絮|片花|彩蛋|宣传片|解说|速看|影评|混剪|剪辑|吐槽|pv|cm|trailer|teaser)[\\]】)）\\s0-9]*$",
        RegexOption.IGNORE_CASE
    )

    /**
     * Filters out standalone trailers, teasers, clips, movie recaps/commentaries (电影解说),
     * and unreleased future-year placeholders across Home, Category, and Search.
     */
    fun isTrailerOrNoiseItem(
        title: String?,
        remarks: String? = "",
        typeName: String? = "",
        year: String? = ""
    ): Boolean {
        val t = title?.trim().orEmpty()
        val tLower = t.lowercase(Locale.ROOT)
        val rLower = safeLower(remarks)
        val gLower = safeLower(typeName)

        if (gLower.contains("预告") || gLower.contains("花絮") || gLower.contains("片花")
            || gLower.contains("解说") || gLower.contains("速看") || gLower.contains("影评")
            || gLower.contains("混剪") || gLower.contains("剪辑") || gLower.contains("说电影")
            || gLower.contains("讲电影") || gLower.contains("吐槽")
            || gLower.contains("伦理") || gLower.contains("福利") || gLower.contains("里番")
            || gLower.contains("情色") || gLower.contains("午夜") || gLower.contains("演唱会")
        ) {
            return true
        }
        if (isBlockedByFamilySafeMode(t, typeName, remarks)) {
            return true
        }
        if (tLower.contains("演唱会") || tLower.contains("mv合集") || tLower.contains("纯享mv")
            || tLower.contains("游戏实况") || tLower.contains("福利片")
        ) {
            return true
        }
        if (TRAILER_TITLE_TOKENS.any { tLower.contains(it) }) {
            return true
        }
        if (COMMENTARY_TITLE_REGEX.containsMatchIn(tLower) || QUICK_RECAP_TITLE_REGEX.containsMatchIn(tLower)) {
            return true
        }
        if (TRAILER_TITLE_SUFFIX_REGEX.containsMatchIn(tLower)) {
            return true
        }
        if (rLower.isNotEmpty() && TRAILER_REMARK_TOKENS.any { token ->
                if (token == "pv") rLower == "pv" || rLower.startsWith("pv") || rLower.contains(" pv")
                else rLower.contains(token)
            }
        ) {
            return true
        }
        // Reject unreleased future-year entries (e.g. 2027 upcoming trailers like "流浪地球3 上")
        val yNum = Regex("(19|20)\\d{2}").find(year.orEmpty())?.value?.toIntOrNull()
        val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        if (yNum != null && yNum > currentYear) {
            return true
        }
        return false
    }

    /**
     * Filters out trailer/teaser/BTS/recap clips inside an episode list so playback always starts on real episodes.
     */
    fun isTrailerEpisodeName(episodeName: String?): Boolean {
        val n = safeLower(episodeName)
        if (n.isEmpty()) return false
        if (n.contains("预告") || n.contains("先导") || n.contains("花絮") || n.contains("片花")
            || n.contains("彩蛋") || n.contains("宣传片") || n.contains("trailer") || n.contains("teaser")
            || n.contains("解说") || n.contains("速看") || n.contains("影评") || n.contains("混剪")
            || n.contains("剪辑") || n.contains("说电影") || n.contains("讲电影") || n.contains("一口气看完")
            || n.contains("分钟看完") || n.contains("深度解析") || n.contains("深度解读") || n.contains("抢先看")
        ) {
            return true
        }
        return n.matches(Regex("^(pv|cm)\\s*\\d*$"))
    }

    private val CAM_WORD_REGEX = Regex(
        "(?:枪版|抢先版|抢先|尝鲜版|清晰tc|清晰ts|hdtc|hdts|camrip|hdcam|tsrip|tcrip|(?:^|[^a-z])(?:tc|ts|cam)(?:[^a-z]|$))",
        RegexOption.IGNORE_CASE
    )

    fun isCamQuality(title: String?, remarks: String? = ""): Boolean {
        val t = title?.trim().orEmpty()
        val r = remarks?.trim().orEmpty()
        if (t.isEmpty() && r.isEmpty()) return false
        return CAM_WORD_REGEX.containsMatchIn(t) || CAM_WORD_REGEX.containsMatchIn(r)
    }

    /**
     * Extracts normalized quality label for source badges and ranking:
     * 0=4K, 1=蓝光, 2=1080P, 3=高清, 4=普通, 9=枪版/TC
     */
    fun extractQualityLabel(title: String?, remarks: String? = ""): String {
        val combined = "${title.orEmpty()} ${remarks.orEmpty()}"
        if (isCamQuality(title, remarks)) return "枪版"
        return when {
            Regex("(?i)(?:4k|2160p|uhd|hdr|杜比)").containsMatchIn(combined) -> "4K"
            Regex("(?i)(?:蓝光|bluray|blu-ray|remux|(?:^|[^a-z])bd(?:[^a-z]|$))").containsMatchIn(combined) -> "蓝光"
            Regex("(?i)(?:1080p|超清|fhd)").containsMatchIn(combined) -> "1080P"
            Regex("(?i)(?:720p|高清|(?:^|[^a-z])hd(?:[^a-z]|$)|正片)").containsMatchIn(combined) -> "高清"
            else -> ""
        }
    }

    fun qualityRank(title: String?, remarks: String? = ""): Int = when (extractQualityLabel(title, remarks)) {
        "4K" -> 0
        "蓝光" -> 1
        "1080P" -> 2
        "高清" -> 3
        "枪版" -> 9
        else -> 4
    }

    private val GARBAGE_META_EXACT = setOf(
        "内详", "未知", "暂无", "暂无简介", "暂无介绍", "无", "无简介", "null", "none", "n/a", "--", "-", "0", "."
    )

    fun isGarbageMetaText(raw: String?): Boolean {
        val s = raw?.trim().orEmpty()
        if (s.length <= 1) return true
        val lower = s.lowercase(Locale.ROOT)
        if (lower in GARBAGE_META_EXACT) return true
        if (s.matches(Regex("^[\\d\\s\\p{Punct}]+$"))) return true
        return false
    }

    fun containsCjk(text: String): Boolean = text.any { it in '\u4E00'..'\u9FFF' }

    /**
     * Prefers clean Chinese metadata over spider placeholders ("内详") or ASCII-only pinyin strings
     * (e.g. "Frant Gwo", "ArkadySharogradsky/HaoyuYang/WuJing") when Chinese Douban metadata exists.
     */
    fun preferCleanChineseText(primary: String?, fallback: String?): String {
        val p = primary?.trim().orEmpty().takeUnless { isGarbageMetaText(it) }.orEmpty()
        val f = fallback?.trim().orEmpty().takeUnless { isGarbageMetaText(it) }.orEmpty()
        if (p.isEmpty()) return f
        if (f.isEmpty()) return p
        if (!containsCjk(p) && containsCjk(f)) return f
        // If primary is a very short stub (< 15 chars) and fallback is a much richer Chinese synopsis
        if (p.length < 15 && f.length >= p.length * 2 && containsCjk(f)) return f
        return p
    }

    private val PAN_PROXY_DO_TOKENS = setOf(
        "quark", "ali", "alipan", "aliyun", "uc", "115", "123", "123pan",
        "tianyi", "189", "baidu", "baiduyun", "xunlei", "thunder", "yidong", "139", "caiyun",
        "pan", "yunpan", "cloud", "pikpak", "alist", "webdav", "emby", "push",
        "wexquark", "wexali", "wexuc", "wex115", "wex123", "wextianyi", "wexbaidu",
        "wexbaiduyun", "wexxunlei", "wexyidong", "wexconfig", "wexscan", "scan", "qrcode", "login"
    )

    fun isPanProxyParams(params: Map<String, String>): Boolean {
        val doVal = safeLower(params["do"])
        if (doVal.isNotEmpty() && (doVal in PAN_PROXY_DO_TOKENS || PAN_PROXY_DO_TOKENS.any { it.length >= 4 && doVal.contains(it) })) {
            return true
        }
        val typeVal = safeLower(params["type"])
        if (typeVal.isNotEmpty() && (typeVal == "qrcode" || typeVal == "login" || typeVal == "cookie" || typeVal == "token" || typeVal in PAN_PROXY_DO_TOKENS)) {
            return true
        }
        val siteVal = safeLower(params["site"])
        if (siteVal.isNotEmpty() && PAN_API_TOKENS.any { siteVal.contains(it) }) {
            return true
        }
        return false
    }

    fun isPanPlayUrl(url: String?): Boolean {
        val lower = safeLower(url)
        if (lower.isEmpty()) return false
        if (lower.startsWith("magnet:")
            || lower.startsWith("ed2k://")
            || lower.startsWith("thunder://")
            || lower.startsWith("push://")
            || lower.startsWith("push_agent")
            || lower.contains("pan.quark.cn")
            || lower.contains("www.alipan.com")
            || lower.contains("www.aliyundrive.com")
            || lower.contains("drive.uc.cn")
            || lower.contains("pan.baidu.com")
            || lower.contains("cloud.189.cn")
            || lower.contains("yun.139.com")
            || lower.contains("caiyun.139.com")
            || lower.contains("115.com/s/")
            || lower.contains("115cdn")
            || lower.contains("123pan.com/s/")
            || lower.contains("123684.com/s/")
            || lower.contains("123865.com/s/")
            || lower.contains("pan.xunlei.com")
            || lower.contains("mypikpak.com")
        ) return true

        // Catch local CatVod proxy URLs targeting cloud-drive handlers (e.g. /proxy?do=quark&...)
        if (lower.contains("/proxy?") || lower.startsWith("proxy://")) {
            val doMatch = Regex("[?&]do=([^&]+)").find(lower)?.groupValues?.getOrNull(1).orEmpty()
            if (doMatch.isNotEmpty() && (doMatch in PAN_PROXY_DO_TOKENS || PAN_PROXY_DO_TOKENS.any { it.length >= 4 && doMatch.contains(it) })) {
                return true
            }
        }

        // Catch static "please login / scan QR code for cloud drive" placeholder tip videos
        if (lower.endsWith(".mp4") || lower.contains(".mp4?") || lower.endsWith(".m3u8")) {
            val pathPart = lower.substringBefore('?')
            val tipTokens = arrayOf(
                "/tishi", "cookie.mp4", "login.mp4", "qrcode.mp4", "token.mp4",
                "quark.mp4", "alipan.mp4", "ucpan.mp4", "115.mp4", "wangpan", "网盘", "扫码", "登录"
            )
            if (tipTokens.any { pathPart.contains(it) }) return true
        }
        return false
    }

    fun isPanCookieErrorMsg(msg: String?): Boolean {
        val lower = safeLower(msg)
        if (lower.isEmpty()) return false
        val directAuthPhrases = arrayOf(
            "请扫码登录", "扫码登录", "请配置cookie", "请设置cookie", "请配置token",
            "请先登录网盘", "网盘未登录", "未登录网盘", "请绑定网盘", "未绑定网盘",
            "前往配置中心", "配置中心扫码", "cookie失效", "cookie已过期", "token失效", "token已过期",
            "请登录夸克", "请登录阿里", "请登录uc", "请登录115", "请登录天翼", "请登录百度", "请登录迅雷"
        )
        if (directAuthPhrases.any { lower.contains(it) }) return true
        val mentionsPan = lower.contains("网盘") || lower.contains("云盘")
            || lower.contains("夸克") || lower.contains("quark")
            || lower.contains("阿里") || lower.contains("alipan")
            || lower.contains("115") || containsWordBoundary(lower, "uc")
            || lower.contains("天翼") || lower.contains("百度") || lower.contains("123")
            || lower.contains("迅雷") || lower.contains("移动云")
        val mentionsAuth = lower.contains("cookie") || lower.contains("token")
            || lower.contains("配置中心") || lower.contains("登录") || lower.contains("登陆")
            || lower.contains("扫码") || lower.contains("授权") || lower.contains("vip")
        return mentionsPan && mentionsAuth
    }

    fun markRuntimePanSite(api: String?): Boolean {
        val normalized = safeLower(api)
        if (normalized.isEmpty()) return false
        val added = learnedApis.add(normalized)
        if (added) {
            store?.save(learnedApis.toSet())
        }
        return added
    }

    fun getLearnedPanApis(): Set<String> = learnedApis.toSet()

    fun getLearnedPanCount(): Int = learnedApis.size

    fun clearLearnedPanApis() {
        learnedApis.clear()
        store?.save(emptySet())
    }

    private fun safeLower(s: String?): String = s?.trim()?.lowercase(Locale.ROOT) ?: ""

    private fun containsWordBoundary(text: String, word: String): Boolean {
        if (text.isEmpty()) return false
        var idx = text.indexOf(word)
        while (idx >= 0) {
            val prevOk = idx == 0 || !text[idx - 1].isLetter()
            val end = idx + word.length
            val nextOk = end >= text.length || !text[end].isLetter()
            if (prevOk && nextOk) return true
            idx = text.indexOf(word, idx + 1)
        }
        return false
    }
}
