package com.glint.tv.core.spider

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import com.github.catvod.CatVodHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Main-process IPC client for [SpiderPluginService] (`:glint_plugins`).
 * Guarantees that third-party native spider crashes never kill the TV UI process,
 * auto-recovers the plugin process on subsequent calls, and exposes broken/incompatible
 * repo status for honest UI feedback in Settings.
 */
class SpiderPluginClient(private val context: Context) {

    companion object {
        private const val TAG = "SpiderPluginClient"
        private const val BIND_TIMEOUT_MS = 4500L
        private const val CRASH_COOLDOWN_MS = 60_000L
        private const val MAX_JSON_BYTES = 12 * 1024 * 1024
        private const val MAX_PROXY_BYTES = 8 * 1024 * 1024
    }

    data class PluginCallResult(
        val ok: Boolean,
        val data: String = "",
        val extra: String = "",
        val nullSpider: Boolean = false,
        val crashed: Boolean = false
    )

    private val bindLock = Object()
    @Volatile
    private var binder: IBinder? = null
    @Volatile
    private var bindingRequested = false

    private val crashCooldownUntil = ConcurrentHashMap<String, Long>()
    private val crashCountByRepo = ConcurrentHashMap<String, AtomicInteger>()
    private val inFlightByRepo = ConcurrentHashMap<String, AtomicInteger>()
    private val _brokenRepos = MutableStateFlow<Map<String, String>>(emptyMap())
    val brokenRepos: StateFlow<Map<String, String>> = _brokenRepos.asStateFlow()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            synchronized(bindLock) {
                binder = service
                bindLock.notifyAll()
            }
            Log.i(TAG, "Connected to isolated :glint_plugins process")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(bindLock) {
                binder = null
                bindLock.notifyAll()
            }
            Log.w(TAG, "Isolated :glint_plugins process disconnected (likely native crash in third-party spider)")
        }

        override fun onBindingDied(name: ComponentName) {
            unbindQuietly()
        }

        override fun onNullBinding(name: ComponentName) {
            unbindQuietly()
        }
    }

    private fun unbindQuietly() {
        synchronized(bindLock) {
            binder = null
            if (bindingRequested) {
                bindingRequested = false
                runCatching { context.unbindService(connection) }
            }
            bindLock.notifyAll()
        }
    }

    private fun ensureBinder(): IBinder? {
        synchronized(bindLock) {
            val current = binder
            if (current != null && current.isBinderAlive) return current
            binder = null
            if (!bindingRequested) {
                val intent = Intent(context, SpiderPluginService::class.java)
                val ok = runCatching {
                    context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                }.getOrDefault(false)
                if (!ok) return null
                bindingRequested = true
            }
            val deadline = SystemClock.elapsedRealtime() + BIND_TIMEOUT_MS
            while (binder == null) {
                val remain = deadline - SystemClock.elapsedRealtime()
                if (remain <= 0L) break
                runCatching { bindLock.wait(remain) }
            }
            return binder?.takeIf { it.isBinderAlive }
        }
    }

    fun getBrokenRepoReason(repoId: String): String? = _brokenRepos.value[repoId]

    private fun markBrokenRepo(repoId: String, reason: String) {
        if (repoId.isBlank()) return
        val next = LinkedHashMap(_brokenRepos.value)
        if (next[repoId] != reason) {
            next[repoId] = reason
            _brokenRepos.value = next
        }
    }

    private fun clearBrokenRepo(repoId: String) {
        if (repoId.isBlank()) return
        val current = _brokenRepos.value
        if (current.containsKey(repoId)) {
            val next = LinkedHashMap(current)
            next.remove(repoId)
            _brokenRepos.value = next
        }
        crashCountByRepo.remove(repoId)
    }

    fun clearRepo(repoId: String) {
        if (repoId.isBlank()) return
        crashCooldownUntil.keys.removeAll { it == repoId || it.startsWith("$repoId::") }
        clearBrokenRepo(repoId)
        val remote = binder?.takeIf { it.isBinderAlive } ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SpiderPluginService.DESCRIPTOR)
            data.writeString(repoId)
            remote.transact(SpiderPluginService.TX_CLEAR_REPO, data, reply, 0)
            reply.readException()
        } catch (_: Throwable) {
            unbindQuietly()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun trimPluginMemory() {
        val remote = binder?.takeIf { it.isBinderAlive } ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SpiderPluginService.DESCRIPTOR)
            remote.transact(SpiderPluginService.TX_TRIM_MEMORY, data, reply, 0)
            reply.readException()
        } catch (_: Throwable) {
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun warmMainJar(repoId: String, mainJar: String) {
        if (repoId.isBlank() || mainJar.isBlank()) return
        val until = crashCooldownUntil[repoId] ?: 0L
        if (SystemClock.elapsedRealtime() < until) return
        val remote = ensureBinder() ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SpiderPluginService.DESCRIPTOR)
            data.writeString(repoId)
            data.writeString(mainJar)
            data.writeInt(CatVodHost.serverPort())
            remote.transact(SpiderPluginService.TX_WARM_JAR, data, reply, 0)
            reply.readException()
        } catch (t: Throwable) {
            Log.w(TAG, "warmMainJar IPC error repo=$repoId: ${t.message}")
            if (t is DeadObjectException || t is RemoteException) {
                handlePluginProcessCrash(repoId)
            }
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun syncBrokenStatus() {
        val remote = binder?.takeIf { it.isBinderAlive } ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SpiderPluginService.DESCRIPTOR)
            remote.transact(SpiderPluginService.TX_STATUS, data, reply, 0)
            reply.readException()
            val raw = reply.readString().orEmpty()
            if (raw.startsWith("{")) {
                val obj = JSONObject(raw)
                val merged = LinkedHashMap(_brokenRepos.value)
                var changed = false
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k)
                    if (v.isNotBlank() && merged[k] != v) {
                        merged[k] = v
                        changed = true
                    }
                }
                if (changed) _brokenRepos.value = merged
            }
        } catch (_: Throwable) {
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun clearAll() {
        crashCooldownUntil.clear()
        crashCountByRepo.clear()
        _brokenRepos.value = emptyMap()
        val remote = binder?.takeIf { it.isBinderAlive } ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SpiderPluginService.DESCRIPTOR)
            remote.transact(SpiderPluginService.TX_CLEAR, data, reply, 0)
            reply.readException()
        } catch (_: Throwable) {
            unbindQuietly()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun callSpider(
        repoId: String,
        mainJar: String,
        rawKey: String,
        api: String,
        ext: String,
        jar: String,
        op: String,
        extraParams: JSONObject? = null,
        timeoutMs: Long = 8000L
    ): PluginCallResult {
        val cooldownKey = "$repoId::${jar.ifBlank { mainJar }}"
        val now = SystemClock.elapsedRealtime()
        val until = crashCooldownUntil[cooldownKey] ?: crashCooldownUntil[repoId] ?: 0L
        if (now < until) {
            return PluginCallResult(ok = false, nullSpider = true, crashed = true)
        }

        val remote = ensureBinder() ?: return PluginCallResult(ok = false, nullSpider = true)
        val req = JSONObject().apply {
            put("repoId", repoId)
            put("mainJar", mainJar)
            put("rawKey", rawKey)
            put("api", api)
            put("ext", ext)
            put("jar", jar)
            put("op", op)
            put("proxyPort", CatVodHost.serverPort())
            if (extraParams != null) {
                val keys = extraParams.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, extraParams.opt(k))
                }
            }
        }

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        var pfd: ParcelFileDescriptor? = null
        val counter = inFlightByRepo.getOrPut(repoId) { AtomicInteger(0) }
        counter.incrementAndGet()
        try {
            data.writeInterfaceToken(SpiderPluginService.DESCRIPTOR)
            data.writeString(req.toString())
            remote.transact(SpiderPluginService.TX_CALL, data, reply, 0)
            reply.readException()
            if (reply.readInt() != 0) {
                pfd = ParcelFileDescriptor.CREATOR.createFromParcel(reply)
            }
            val rawBytes = pfd?.let { fd ->
                readPipeBytesWithTimeout(fd, MAX_JSON_BYTES, timeoutMs)
            }
            val raw = if (rawBytes != null && rawBytes.isNotEmpty()) String(rawBytes, Charsets.UTF_8) else ""
            if (raw.isBlank()) {
                return PluginCallResult(ok = false)
            }
            val obj = JSONObject(raw)
            if (obj.optBoolean("jarBroken", false)) {
                val reason = obj.optString("brokenReason", "当前设备架构不兼容该仓主加密壳，已自动隔离跳过")
                markBrokenRepo(repoId, reason)
            } else if (obj.optBoolean("ok", false)) {
                clearBrokenRepo(repoId)
            }
            return PluginCallResult(
                ok = obj.optBoolean("ok", false),
                data = obj.optString("data", ""),
                extra = obj.optString("extra", ""),
                nullSpider = obj.optBoolean("nullSpider", false)
            )
        } catch (t: Throwable) {
            val isProcessDeath = t is DeadObjectException || t is RemoteException
            Log.w(TAG, "callSpider failed repo=$repoId api=$api op=$op dead=$isProcessDeath: ${t.message}")
            if (isProcessDeath) {
                crashCooldownUntil[cooldownKey] = SystemClock.elapsedRealtime() + CRASH_COOLDOWN_MS
                handlePluginProcessCrash(repoId)
                return PluginCallResult(ok = false, crashed = true)
            }
            return PluginCallResult(ok = false)
        } finally {
            counter.decrementAndGet()
            runCatching { pfd?.close() }
            data.recycle()
            reply.recycle()
        }
    }

    fun proxyInvoke(params: Map<String, String>, timeoutMs: Long = 8000L): Array<Any>? {
        val remote = binder?.takeIf { it.isBinderAlive } ?: return null
        val req = JSONObject().apply {
            put("proxyPort", CatVodHost.serverPort())
            put("params", JSONObject().apply {
                for ((k, v) in params) put(k, v)
            })
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        var pfd: ParcelFileDescriptor? = null
        try {
            data.writeInterfaceToken(SpiderPluginService.DESCRIPTOR)
            data.writeString(req.toString())
            remote.transact(SpiderPluginService.TX_PROXY, data, reply, 0)
            reply.readException()
            if (reply.readInt() == 0) return null
            pfd = ParcelFileDescriptor.CREATOR.createFromParcel(reply)
            val payload = readPipeBytesWithTimeout(pfd, MAX_PROXY_BYTES + 256 * 1024, timeoutMs) ?: return null
            if (payload.isEmpty()) return null
            DataInputStream(ByteArrayInputStream(payload)).use { dis ->
                val ok = dis.readBoolean()
                if (!ok) return null
                val status = dis.readInt()
                val mime = dis.readUTF()
                val hdrLen = dis.readInt().coerceIn(0, 128 * 1024)
                val hdrBytes = ByteArray(hdrLen)
                if (hdrLen > 0) dis.readFully(hdrBytes)
                val bodyLen = dis.readInt().coerceIn(0, MAX_PROXY_BYTES)
                val bodyBytes = ByteArray(bodyLen)
                if (bodyLen > 0) dis.readFully(bodyBytes)
                val headers = LinkedHashMap<String, String>()
                if (hdrBytes.isNotEmpty()) {
                    val hdrObj = JSONObject(String(hdrBytes, Charsets.UTF_8))
                    val keys = hdrObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        headers[k] = hdrObj.optString(k)
                    }
                }
                return if (headers.isEmpty()) {
                    arrayOf(status, mime, ByteArrayInputStream(bodyBytes))
                } else {
                    arrayOf(status, mime, ByteArrayInputStream(bodyBytes), headers)
                }
            }
        } catch (t: Throwable) {
            if (t is DeadObjectException || t is RemoteException) {
                unbindQuietly()
            }
            return null
        } finally {
            runCatching { pfd?.close() }
            data.recycle()
            reply.recycle()
        }
    }

    private fun handlePluginProcessCrash(repoId: String) {
        val activeRepos = inFlightByRepo.entries.count { it.value.get() > 0 }
        val crashes = crashCountByRepo.getOrPut(repoId) { AtomicInteger(0) }.incrementAndGet()
        if (activeRepos <= 1 || crashes >= 2) {
            crashCooldownUntil[repoId] = SystemClock.elapsedRealtime() + CRASH_COOLDOWN_MS
            markBrokenRepo(repoId, "该仓第三方原生插件异常崩溃，已由独立进程隔离保护")
        } else {
            // Multiple repos were concurrently in flight when :glint_plugins died; short transient cooldown only.
            crashCooldownUntil[repoId] = SystemClock.elapsedRealtime() + 8_000L
        }
        unbindQuietly()
    }

    /**
     * Reads from a Binder pipe FD with a real wall-clock deadline using [Os.poll].
     * Unlike blocking [java.io.FileInputStream.read], this immediately returns on timeout or thread interrupt
     * and closes the pipe, preventing spiderExecutor thread starvation when a plugin hangs.
     */
    private fun readPipeBytesWithTimeout(pfd: ParcelFileDescriptor, maxBytes: Int, timeoutMs: Long): ByteArray? {
        val effectiveTimeout = timeoutMs.coerceAtLeast(500L)
        val deadline = SystemClock.elapsedRealtime() + effectiveTimeout
        val out = ByteArrayOutputStream(4096)
        val buf = ByteArray(8192)
        val fd = pfd.fileDescriptor
        val pollFds = arrayOf(StructPollfd().apply {
            this.fd = fd
            this.events = (OsConstants.POLLIN or OsConstants.POLLHUP or OsConstants.POLLERR).toShort()
        })
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            var total = 0
            while (total < maxBytes) {
                if (Thread.currentThread().isInterrupted) return null
                val remain = deadline - SystemClock.elapsedRealtime()
                if (remain <= 0L) return null
                pollFds[0].revents = 0
                val ready = try {
                    Os.poll(pollFds, remain.coerceAtMost(1000L).toInt())
                } catch (e: android.system.ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue
                    return null
                }
                if (ready == 0) continue
                val revents = pollFds[0].revents.toInt()
                if ((revents and OsConstants.POLLIN) != 0) {
                    val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                } else if ((revents and (OsConstants.POLLHUP or OsConstants.POLLERR or OsConstants.POLLNVAL)) != 0) {
                    break
                }
            }
        }
        return out.toByteArray()
    }
}
