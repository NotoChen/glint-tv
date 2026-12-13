package com.glint.tv.ui.common

import android.app.ActivityManager
import android.content.Context
import com.bumptech.glide.Glide
import com.bumptech.glide.Registry
import com.bumptech.glide.annotation.GlideModule
import com.bumptech.glide.integration.okhttp3.OkHttpUrlLoader
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.executor.GlideExecutor
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.module.AppGlideModule
import com.bumptech.glide.request.RequestOptions
import com.github.catvod.net.OkHttp
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.InputStream
import java.util.concurrent.TimeUnit

@GlideModule
class GlintGlideModule : AppGlideModule() {

    override fun applyOptions(context: Context, builder: com.bumptech.glide.GlideBuilder) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val is32Bit = android.os.Build.SUPPORTED_64_BIT_ABIS.isEmpty()
        val isLowRam = is32Bit || am?.isLowRamDevice == true || (am?.memoryClass ?: 256) <= 192

        // Tight native-heap budget for 1GB-2GB 32-bit Android TVs (cuts GraphicBuffer/Native Heap bloat sharply)
        val memCacheBytes = if (isLowRam) 10L * 1024L * 1024L else 20L * 1024L * 1024L
        val bitmapPoolBytes = if (isLowRam) 8L * 1024L * 1024L else 14L * 1024L * 1024L
        val decodeThreads = if (isLowRam) 2 else 3

        builder.setMemoryCache(com.bumptech.glide.load.engine.cache.LruResourceCache(memCacheBytes))
        builder.setBitmapPool(com.bumptech.glide.load.engine.bitmap_recycle.LruBitmapPool(bitmapPoolBytes))
        builder.setSourceExecutor(
            GlideExecutor.newSourceBuilder()
                .setThreadCount(decodeThreads)
                .setName("glint-glide-src")
                .build()
        )
        val defaultOpts = RequestOptions().format(DecodeFormat.PREFER_RGB_565)
        if (isLowRam) {
            // Avoid 32-bit GraphicBuffer/Hardware-Bitmap native heap bloat on Skyworth/Android TV boxes
            defaultOpts.disallowHardwareConfig()
        }
        builder.setDefaultRequestOptions(defaultOpts)
    }

    override fun registerComponents(context: Context, glide: Glide, registry: Registry) {
        // Dedicated OkHttpClient + ConnectionPool for posters so slow spiders never starve Glide or churn OkHttp.client()
        val dispatcher = Dispatcher().apply {
            maxRequests = 48
            maxRequestsPerHost = 12
        }
        val imageClient: OkHttpClient = OkHttp.client().newBuilder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(12, 1, TimeUnit.MINUTES))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        registry.replace(
            GlideUrl::class.java,
            InputStream::class.java,
            OkHttpUrlLoader.Factory(imageClient)
        )
    }

    override fun isManifestParsingEnabled(): Boolean = false
}
