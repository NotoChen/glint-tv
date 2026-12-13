package com.glint.tv.core

import com.glint.tv.core.model.CanonicalWork
import com.glint.tv.core.model.SourceVodRef
import com.glint.tv.core.model.VodDetail
import java.util.Collections
import java.util.UUID

/**
 * Bounded in-memory handoff store for heavy navigation objects (CanonicalWork, VodDetail, altSources).
 * Prevents Android Binder TransactionTooLargeException (>1MB IPC limit) on long-running dramas/anime
 * with 500+ episodes across multiple play lines.
 */
object NavigationPayloadStore {

    private const val MAX_ENTRIES = 32

    data class PlayPayload(
        val detail: VodDetail,
        val altSources: List<SourceVodRef>
    )

    private val workStore: MutableMap<String, CanonicalWork> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CanonicalWork>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CanonicalWork>?): Boolean =
                size > MAX_ENTRIES
        }
    )

    private val playStore: MutableMap<String, PlayPayload> = Collections.synchronizedMap(
        object : LinkedHashMap<String, PlayPayload>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlayPayload>?): Boolean =
                size > MAX_ENTRIES
        }
    )

    fun putWork(work: CanonicalWork): String {
        val token = "w_" + UUID.randomUUID().toString().replace("-", "").take(12)
        workStore[token] = work
        return token
    }

    fun getWork(token: String?): CanonicalWork? {
        if (token.isNullOrBlank()) return null
        return workStore[token]
    }

    fun putPlayPayload(detail: VodDetail, altSources: List<SourceVodRef>): String {
        val token = "p_" + UUID.randomUUID().toString().replace("-", "").take(12)
        playStore[token] = PlayPayload(detail, ArrayList(altSources))
        return token
    }

    fun getPlayPayload(token: String?): PlayPayload? {
        if (token.isNullOrBlank()) return null
        return playStore[token]
    }
}
