package com.glint.tv.core.spider

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.util.Log
import com.github.catvod.CatVodHost
import com.github.catvod.crawler.JarLoader
import com.github.catvod.crawler.JsLoader
import com.github.catvod.crawler.Spider
import com.github.catvod.crawler.SpiderNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Isolated Android Service running in `:glint_plugins` process.
 * Any native SIGSEGV / SIGABRT / CheckJNI crash inside a third-party CatVod spider `.so`
 * only terminates this worker process — the main TV UI process stays 100% alive and
 * automatically circuit-breaks the offending repo/JAR.
 */
class SpiderPluginService : Service() {

    companion object {
        private const val TAG = "SpiderPluginService"
        const val DESCRIPTOR = "com.glint.tv.core.spider.ISpiderPlugin"
        const val TX_CALL = IBinder.FIRST_CALL_TRANSACTION
        const val TX_PROXY = IBinder.FIRST_CALL_TRANSACTION + 1
        const val TX_WARM_JAR = IBinder.FIRST_CALL_TRANSACTION + 2
        const val TX_CLEAR = IBinder.FIRST_CALL_TRANSACTION + 3
        const val TX_STATUS = IBinder.FIRST_CALL_TRANSACTION + 4
        const val TX_CLEAR_REPO = IBinder.FIRST_CALL_TRANSACTION + 5
        const val TX_TRIM_MEMORY = IBinder.FIRST_CALL_TRANSACTION + 6
        private const val MAX_PROXY_BYTES = 8 * 1024 * 1024
    }

    private data class RepoPluginRuntime(
        val repoId: String,
        val mainJar: String,
        val jarLoader: JarLoader,
        val jsLoader: JsLoader
    )

    private val runtimes = ConcurrentHashMap<String, RepoPluginRuntime>()
    private val runtimeLock = Object()
    private val brokenRepos = ConcurrentHashMap<String, String>()
    private val warmExecutor = Executors.newFixedThreadPool(3)
    private val callExecutor = ThreadPoolExecutor(
        4,
        18,
        45L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(48)
    ).apply { allowCoreThreadTimeOut(true) }

    private fun getOrCreateRuntime(repoId: String, mainJar: String): RepoPluginRuntime {
        val fast = runtimes[repoId]
        if (fast != null && fast.mainJar == mainJar) return fast
        var oldToClear: RepoPluginRuntime? = null
        val active = synchronized(runtimeLock) {
            val existing = runtimes[repoId]
            if (existing != null && existing.mainJar == mainJar) {
                existing
            } else {
                val pluginCtx = SpiderPluginContext(applicationContext, repoId)
                val created = RepoPluginRuntime(
                    repoId = repoId,
                    mainJar = mainJar,
                    jarLoader = JarLoader(pluginCtx),
                    jsLoader = JsLoader()
                )
                oldToClear = runtimes.put(repoId, created)
                created
            }
        }
        oldToClear?.let { prev ->
            if (prev !== active) {
                runCatching { prev.jarLoader.clear() }
                runCatching { prev.jsLoader.clear() }
            }
        }
        return active
    }

    private fun obtainSpider(
        rt: RepoPluginRuntime,
        rawKey: String,
        api: String,
        ext: String,
        jar: String
    ): Spider {
        if (rt.mainJar.isNotBlank()) {
            runCatching { rt.jarLoader.parseJar("main", rt.mainJar) }
            if (rt.jarLoader.hasFailedMainJar()) {
                brokenRepos[rt.repoId] = "当前设备架构不兼容该仓主加密壳，已自动隔离跳过"
            }
        }
        return try {
            val effectiveJar = if (jar.isBlank() || jar == rt.mainJar) "" else jar
            when {
                api.startsWith("csp_", true) -> rt.jarLoader.getSpider(rawKey, api, ext, effectiveJar)
                api.endsWith(".js", true) || api.contains("drpy", true) || api.startsWith("assets://", true) ->
                    rt.jsLoader.getSpider(rawKey, api, ext, effectiveJar)
                else -> SpiderNull()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "obtainSpider failed repo=${rt.repoId} api=$api: ${t.message}")
            SpiderNull()
        }
    }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return when (code) {
                TX_CALL -> {
                    data.enforceInterface(DESCRIPTOR)
                    val reqJson = data.readString().orEmpty()
                    val pipe = ParcelFileDescriptor.createPipe()
                    val readEnd = pipe[0]
                    val writeEnd = pipe[1]
                    if (reply != null) {
                        reply.writeNoException()
                        reply.writeInt(1)
                        readEnd.writeToParcel(reply, ParcelFileDescriptor.PARCELABLE_WRITE_RETURN_VALUE)
                    } else {
                        runCatching { readEnd.close() }
                    }
                    // Run on bounded worker pool so Binder returns readEnd immediately (prevents >64KB pipe deadlock).
                    // Always close writeEnd if executor rejects to prevent client hang.
                    runCatching {
                        callExecutor.execute { executeCall(reqJson, writeEnd) }
                    }.onFailure { err ->
                        Log.w(TAG, "callExecutor rejected TX_CALL: ${err.message}")
                        runCatching {
                            ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { os ->
                                os.write("""{"ok":false,"error":"plugin busy"}""".toByteArray(Charsets.UTF_8))
                                os.flush()
                            }
                        }.onFailure { runCatching { writeEnd.close() } }
                    }
                    true
                }
                TX_PROXY -> {
                    data.enforceInterface(DESCRIPTOR)
                    val reqJson = data.readString().orEmpty()
                    val pipe = ParcelFileDescriptor.createPipe()
                    val readEnd = pipe[0]
                    val writeEnd = pipe[1]
                    if (reply != null) {
                        reply.writeNoException()
                        reply.writeInt(1)
                        readEnd.writeToParcel(reply, ParcelFileDescriptor.PARCELABLE_WRITE_RETURN_VALUE)
                    } else {
                        runCatching { readEnd.close() }
                    }
                    runCatching {
                        callExecutor.execute { executeProxy(reqJson, writeEnd) }
                    }.onFailure { err ->
                        Log.w(TAG, "callExecutor rejected TX_PROXY: ${err.message}")
                        runCatching { writeEnd.close() }
                    }
                    true
                }
                TX_WARM_JAR -> {
                    data.enforceInterface(DESCRIPTOR)
                    val repoId = data.readString().orEmpty()
                    val mainJar = data.readString().orEmpty()
                    val proxyPort = data.readInt()
                    if (proxyPort > 0) CatVodHost.setServerPort(proxyPort)
                    warmExecutor.execute {
                        runCatching {
                            val rt = getOrCreateRuntime(repoId, mainJar)
                            if (mainJar.isNotBlank()) {
                                rt.jarLoader.parseJar("main", mainJar)
                                if (rt.jarLoader.hasFailedMainJar()) {
                                    brokenRepos[repoId] = "当前设备架构不兼容该仓主加密壳，已自动隔离跳过"
                                }
                            }
                        }
                    }
                    reply?.writeNoException()
                    true
                }
                TX_CLEAR -> {
                    data.enforceInterface(DESCRIPTOR)
                    val snapshot = synchronized(runtimeLock) {
                        val list = runtimes.values.toList()
                        runtimes.clear()
                        brokenRepos.clear()
                        list
                    }
                    for (rt in snapshot) {
                        runCatching { rt.jarLoader.clear() }
                        runCatching { rt.jsLoader.clear() }
                    }
                    reply?.writeNoException()
                    true
                }
                TX_CLEAR_REPO -> {
                    data.enforceInterface(DESCRIPTOR)
                    val repoId = data.readString().orEmpty()
                    if (repoId.isNotBlank()) {
                        val removed = synchronized(runtimeLock) {
                            brokenRepos.remove(repoId)
                            runtimes.remove(repoId)
                        }
                        removed?.let { rt ->
                            runCatching { rt.jarLoader.clear() }
                            runCatching { rt.jsLoader.clear() }
                        }
                    }
                    reply?.writeNoException()
                    true
                }
                TX_TRIM_MEMORY -> {
                    data.enforceInterface(DESCRIPTOR)
                    runCatching { JsLoader.trimIdle(4) }
                    reply?.writeNoException()
                    true
                }
                TX_STATUS -> {
                    data.enforceInterface(DESCRIPTOR)
                    val obj = JSONObject()
                    for ((k, v) in brokenRepos) obj.put(k, v)
                    reply?.writeNoException()
                    reply?.writeString(obj.toString())
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    private fun executeCall(reqJson: String, writeEnd: ParcelFileDescriptor) {
        val outObj = JSONObject()
        try {
            val req = JSONObject(reqJson)
            val proxyPort = req.optInt("proxyPort", 0)
            if (proxyPort > 0) CatVodHost.setServerPort(proxyPort)

            val repoId = req.optString("repoId")
            val mainJar = req.optString("mainJar")
            val rawKey = req.optString("rawKey")
            val api = req.optString("api")
            val ext = req.optString("ext")
            val jar = req.optString("jar")
            val op = req.optString("op")

            val rt = getOrCreateRuntime(repoId, mainJar)
            val sp = obtainSpider(rt, rawKey, api, ext, jar)
            if (rt.jarLoader.hasFailedMainJar()) {
                outObj.put("jarBroken", true)
                outObj.put("brokenReason", brokenRepos[repoId] ?: "当前设备架构不兼容该仓主加密壳")
            }
            if (sp is SpiderNull) {
                outObj.put("ok", false)
                outObj.put("nullSpider", true)
            } else {
                when (op) {
                    "home" -> {
                        val homeJson = sp.homeContent(false).orEmpty()
                        outObj.put("ok", true)
                        outObj.put("data", homeJson)
                        val extra = runCatching { sp.homeVideoContent() }.getOrNull().orEmpty()
                        if (extra.isNotBlank()) outObj.put("extra", extra)
                    }
                    "category" -> {
                        val tid = req.optString("tid")
                        val page = req.optString("page", "1")
                        val filterObj = req.optJSONObject("filters")
                        val filterMap = HashMap<String, String>()
                        if (filterObj != null) {
                            val keys = filterObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                filterMap[k] = filterObj.optString(k)
                            }
                        }
                        val res = sp.categoryContent(tid, page, filterMap.isNotEmpty(), filterMap).orEmpty()
                        outObj.put("ok", true)
                        outObj.put("data", res)
                    }
                    "search" -> {
                        val keyword = req.optString("keyword")
                        val quick = req.optBoolean("quick", true)
                        val res = sp.searchContent(keyword, quick).orEmpty()
                        outObj.put("ok", true)
                        outObj.put("data", res)
                    }
                    "detail" -> {
                        val vodId = req.optString("vodId")
                        val res = sp.detailContent(listOf(vodId)).orEmpty()
                        outObj.put("ok", true)
                        outObj.put("data", res)
                    }
                    "player" -> {
                        val flag = req.optString("flag")
                        val episodeUrl = req.optString("episodeUrl")
                        val vipArr = req.optJSONArray("vipFlags")
                        val vipFlags = ArrayList<String>()
                        if (vipArr != null) {
                            for (i in 0 until vipArr.length()) {
                                vipArr.optString(i).takeIf { it.isNotBlank() }?.let { vipFlags.add(it) }
                            }
                        }
                        val res = sp.playerContent(flag, episodeUrl, vipFlags).orEmpty()
                        outObj.put("ok", true)
                        outObj.put("data", res)
                    }
                    else -> {
                        outObj.put("ok", false)
                        outObj.put("error", "unknown op: $op")
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "executeCall error: ${t.message}")
            outObj.put("ok", false)
            outObj.put("error", t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { os ->
                    os.write(outObj.toString().toByteArray(Charsets.UTF_8))
                    os.flush()
                }
            }
        }
    }

    private fun executeProxy(reqJson: String, writeEnd: ParcelFileDescriptor) {
        runCatching {
            val req = JSONObject(reqJson)
            val proxyPort = req.optInt("proxyPort", 0)
            if (proxyPort > 0) CatVodHost.setServerPort(proxyPort)
            val paramsObj = req.optJSONObject("params")
            val params = LinkedHashMap<String, String>()
            if (paramsObj != null) {
                val keys = paramsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    params[k] = paramsObj.optString(k)
                }
            }

            var found: Array<Any>? = null
            for (rt in runtimes.values) {
                val r1 = runCatching { rt.jarLoader.proxyInvoke(params) }.getOrNull()
                if (r1 != null) {
                    found = r1
                    break
                }
                val r2 = runCatching { rt.jsLoader.proxyInvoke(params) }.getOrNull()
                if (r2 != null) {
                    found = r2
                    break
                }
            }

            DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)).use { dos ->
                if (found == null || found.size < 3) {
                    dos.writeBoolean(false)
                    dos.flush()
                    return
                }
                val status = (found[0] as? Number)?.toInt() ?: 200
                val mime = found[1].toString()
                val bodyBytes = when (val body = found[2]) {
                    is InputStream -> readBounded(body, MAX_PROXY_BYTES)
                    is ByteArray -> body
                    else -> body.toString().toByteArray(Charsets.UTF_8)
                }
                val hdrJson = JSONObject()
                if (found.size >= 4 && found[3] is Map<*, *>) {
                    for ((k, v) in found[3] as Map<*, *>) {
                        if (k != null && v != null) hdrJson.put(k.toString(), v.toString())
                    }
                }
                dos.writeBoolean(true)
                dos.writeInt(status)
                dos.writeUTF(mime)
                val hdrBytes = hdrJson.toString().toByteArray(Charsets.UTF_8)
                dos.writeInt(hdrBytes.size)
                dos.write(hdrBytes)
                dos.writeInt(bodyBytes.size)
                dos.write(bodyBytes)
                dos.flush()
            }
        }.onFailure {
            runCatching { writeEnd.close() }
        }
    }

    private fun readBounded(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        stream.use { s ->
            while (total < limit) {
                val n = s.read(buf, 0, minOf(buf.size, limit - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        return out.toByteArray()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        for (rt in runtimes.values) {
            runCatching { rt.jarLoader.clear() }
            runCatching { rt.jsLoader.clear() }
        }
        runtimes.clear()
        warmExecutor.shutdownNow()
        callExecutor.shutdownNow()
        super.onDestroy()
    }
}
