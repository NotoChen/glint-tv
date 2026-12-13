package com.glint.tv.core.spider

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import java.io.File

/**
 * Per-repo sandboxed Application context inspired by PandaTv's SpiderContext.
 * Isolates each third-party CatVod JAR's `filesDir`, `cacheDir`, `externalFilesDir`, and
 * `SharedPreferences` under `glint-plugin-data/<repoId>` so plugins can never overwrite
 * host app preferences or collide with each other.
 */
class SpiderPluginContext(
    base: Context,
    repoId: String
) : Application() {

    private val safeId: String = repoId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32).ifBlank { "default" }
    private val sandboxRoot: File = File(base.filesDir, "glint-plugin-data/$safeId")

    init {
        attachBaseContext(base)
    }

    override fun getApplicationContext(): Context = this

    override fun getFilesDir(): File = File(sandboxRoot, "files").apply { mkdirs() }

    override fun getCacheDir(): File = File(sandboxRoot, "cache").apply { mkdirs() }

    override fun getExternalFilesDir(type: String?): File =
        File(sandboxRoot, "external").let { if (type == null) it else File(it, type) }.apply { mkdirs() }

    override fun getExternalFilesDirs(type: String?): Array<File> = arrayOf(getExternalFilesDir(type))

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
        val safeName = (name ?: "default").replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return super.getSharedPreferences("glint-spider-$safeId.$safeName", MODE_PRIVATE)
    }
}
