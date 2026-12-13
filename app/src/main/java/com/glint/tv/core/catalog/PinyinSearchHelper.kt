package com.glint.tv.core.catalog

import java.nio.charset.Charset
import java.util.Locale

/**
 * Pure JVM offline Chinese Pinyin Initials search helper (GB2312 Level-1 phonetic boundaries
 * + common film-title polyphone overrides). Gives instant 0ms initials suggestions on TV remotes
 * (e.g. "st" -> "三体", "qyn" -> "庆余年", "zzx" -> "蜘蛛侠：崭新之日", "ycl" -> "云初令").
 */
object PinyinSearchHelper {

    private val GBK: Charset? = runCatching { Charset.forName("GB2312") }.getOrNull()
        ?: runCatching { Charset.forName("GBK") }.getOrNull()

    // Standard GB2312 Level-1 syllable boundary codes (A..Z excluding I, U, V)
    private val SEC_POS_VALUE = intArrayOf(
        1601, 1637, 1833, 2078, 2274, 2302, 2433, 2594, 2787,
        3106, 3212, 3472, 3635, 3722, 3730, 3858, 4027, 4086,
        4390, 4558, 4684, 4925, 5249, 5590
    )
    private val FIRST_LETTERS = charArrayOf(
        'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'j',
        'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's',
        't', 'w', 'x', 'y', 'z'
    )

    // Common polyphones & Level-2 characters frequent in movie/TV titles
    private val CHAR_OVERRIDES = mapOf(
        '重' to "cz", '长' to "cz", '乐' to "ly", '行' to "xh", '传' to "cz",
        '朝' to "cz", '藏' to "cz", '奇' to "qj", '秘' to "mb", '仇' to "cq",
        '单' to "ds", '解' to "jx", '曾' to "cz", '区' to "qo", '查' to "cz",
        '哪' to "n", '吒' to "z", '嬛' to "h", '甄' to "z", '镖' to "b",
        '岚' to "l", '穹' to "q", '枭' to "x", '烬' to "j", '烨' to "y",
        '宸' to "c", '璟' to "j", '玥' to "y", '曦' to "x", '魅' to "m",
        '狩' to "s", '诡' to "g", '谲' to "j", '谍' to "d", '飓' to "j",
        '鲨' to "s", '鳄' to "e", '猩' to "x", '喵' to "m", '铠' to "k",
        '穹' to "q", '苍' to "c", '穹' to "q", '殇' to "s", '绯' to "f",
        '穹' to "q", '饕' to "t", '餮' to "t", '穹' to "q", '穹' to "q",
        '穹' to "q", '谛' to "d", '穹' to "q", '冥' to "m", '幽' to "y",
        '雳' to "l", '霆' to "t", '骁' to "x", '骥' to "j", '麟' to "l"
    )

    val BUILTIN_POPULAR_TITLES: List<String> = listOf(
        "三体", "庆余年", "繁花", "漫长的季节", "狂飙", "甄嬛传", "琅琊榜", "知否知否应是绿肥红瘦",
        "流浪地球", "哪吒之魔童闹海", "封神第二部", "黑神话", "唐探1900", "射雕英雄传",
        "蜘蛛侠：崭新之日", "奥德赛", "挽救计划", "泥面人", "黑球", "云初令", "峡湾", "编个丈夫",
        "黑色五叶草", "名侦探柯南", "鬼灭之刃", "进击的巨人", "海贼王", "咒术回战", "凡人修仙传",
        "斗破苍穹", "完美世界", "吞噬星空", "仙逆", "剑来", "不良人", "一人之下",
        "奔跑吧", "歌手", "乘风", "披荆斩棘", "明星大侦探", "花儿与少年", "向往的生活", "五十公里桃花坞",
        "肖申克的救赎", "霸王别姬", "星际穿越", "盗梦空间", "千与千寻", "阿凡达", "沙丘", "奥本海默"
    )

    fun charInitials(ch: Char): String {
        if (ch in 'a'..'z') return ch.toString()
        if (ch in 'A'..'Z') return ch.lowercaseChar().toString()
        if (ch in '0'..'9') return ch.toString()
        CHAR_OVERRIDES[ch]?.let { return it }
        val cs = GBK ?: return ""
        val bytes = ch.toString().toByteArray(cs)
        if (bytes.size != 2) return ""
        val secPos = (bytes[0].toInt() and 0xFF) - 160
        val pos = (bytes[1].toInt() and 0xFF) - 160
        if (secPos !in 16..55 || pos !in 1..94) return ""
        val code = secPos * 100 + pos
        for (i in 0 until 23) {
            if (code >= SEC_POS_VALUE[i] && code < SEC_POS_VALUE[i + 1]) {
                return FIRST_LETTERS[i].toString()
            }
        }
        return ""
    }

    fun toInitials(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            val init = charInitials(ch)
            if (init.isNotEmpty()) sb.append(init[0])
        }
        return sb.toString()
    }

    /**
     * Checks whether `query` (e.g. "zzx", "qyn", "st") matches `title`'s character initials
     * supporting polyphones (e.g. "cq" or "zq" for "重庆"). Returns match score (>0) or 0.
     */
    fun matchInitialsScore(title: String, rawQuery: String): Int {
        val q = rawQuery.trim().lowercase(Locale.ROOT)
        if (q.isEmpty() || title.isBlank()) return 0

        // Direct substring match always scores highest
        val lowTitle = title.lowercase(Locale.ROOT)
        if (lowTitle == q) return 1000
        if (lowTitle.startsWith(q)) return 850
        if (lowTitle.contains(q)) return 700

        if (!q.all { it in 'a'..'z' || it in '0'..'9' }) return 0

        val slots = ArrayList<String>(title.length)
        for (ch in title) {
            val s = charInitials(ch)
            if (s.isNotEmpty()) slots.add(s)
        }
        if (slots.size < q.length) return 0

        // Prefix match on initials (e.g. "zzx" -> "蜘蛛侠：崭新之日")
        var prefixOk = true
        for (i in q.indices) {
            if (q[i] !in slots[i]) {
                prefixOk = false
                break
            }
        }
        if (prefixOk) {
            return if (slots.size == q.length) 920 else 780 - (slots.size - q.length).coerceAtMost(80)
        }

        // Contiguous substring match on initials
        for (start in 1..(slots.size - q.length)) {
            var ok = true
            for (i in q.indices) {
                if (q[i] !in slots[start + i]) {
                    ok = false
                    break
                }
            }
            if (ok) return 560 - start * 8
        }
        return 0
    }

    fun suggestFromVocabulary(
        rawQuery: String,
        vocabulary: Collection<String>,
        limit: Int = 8
    ): List<String> {
        val q = rawQuery.trim()
        if (q.isEmpty()) return emptyList()
        return vocabulary
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .mapNotNull { title ->
                val score = matchInitialsScore(title, q)
                if (score > 0) title to score else null
            }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
            .toList()
    }
}
