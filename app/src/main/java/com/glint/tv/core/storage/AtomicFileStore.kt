package com.glint.tv.core.storage

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Power-loss-safe atomic file writer for Android TVs (where users frequently unplug/power-off).
 * Writes to a sibling temp file, calls fsync (`fd.sync()`), keeps a backup copy, and atomically
 * renames into place so JSON state is never truncated to 0 bytes.
 */
object AtomicFileStore {

    private val fileLocks = ConcurrentHashMap<String, Any>()

    private fun lockFor(target: File): Any {
        val key = runCatching { target.canonicalPath }.getOrDefault(target.absolutePath)
        return fileLocks.getOrPut(key) { Any() }
    }

    fun writeAtomic(target: File, bytes: ByteArray) = synchronized(lockFor(target)) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.path}")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Cannot create directory ${parent.path}")
        }
        val tmp = File(parent, "${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        val bak = File(parent, "${target.name}.bak")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (target.isFile && target.length() > 0L) {
                runCatching {
                    val prev = target.readBytes()
                    FileOutputStream(bak).use { bf ->
                        bf.write(prev)
                        bf.flush()
                        runCatching { bf.fd.sync() }
                    }
                }
            }
            if (tmp.renameTo(target)) return
            // Fallback for filesystems that disallow rename-over-existing
            val rollback = File(parent, "${target.name}.${UUID.randomUUID().toString().take(8)}.rollback")
            try {
                if (target.exists() && !target.renameTo(rollback)) {
                    throw IOException("Cannot stage existing file ${target.name}")
                }
                if (!tmp.renameTo(target)) {
                    if (rollback.exists()) rollback.renameTo(target)
                    throw IOException("Cannot commit atomic file ${target.name}")
                }
            } finally {
                if (target.isFile && rollback.exists()) rollback.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun readWithBackupFallback(target: File): String? {
        if (target.isFile && target.length() > 0L) {
            val primary = runCatching { target.readText(Charsets.UTF_8) }.getOrNull()
            if (!primary.isNullOrBlank()) return primary
        }
        val bak = File(target.parentFile ?: return null, "${target.name}.bak")
        if (bak.isFile && bak.length() > 0L) {
            return runCatching { bak.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        return null
    }
}
