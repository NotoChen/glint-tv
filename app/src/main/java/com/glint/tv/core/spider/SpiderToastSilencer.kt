package com.glint.tv.core.spider

import android.annotation.SuppressLint
import android.util.Log
import android.widget.Toast
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Silences intrusive third-party CatVod spider JAR `Toast.makeText(...).show()` popups
 * (such as "温馨提示：此接口免费" or raw Java stacktrace toasts) inside the isolated
 * `:glint_plugins` background process, without breaking spider initialization or touching
 * GlintTV's own main-process UI toasts.
 */
object SpiderToastSilencer {

    private const val TAG = "SpiderToastSilencer"

    @Volatile
    private var installed = false

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    fun installInPluginProcess(): Boolean {
        if (installed) return true
        return try {
            val toastClass = Toast::class.java
            // Ensure Toast.sService is initialized first if needed, or resolve INotificationManager directly
            val nmInterface = Class.forName("android.app.INotificationManager")
            val serviceField = toastClass.getDeclaredField("sService").apply { isAccessible = true }

            val silentProxy = Proxy.newProxyInstance(
                nmInterface.classLoader,
                arrayOf(nmInterface)
            ) { _, method: Method, _ ->
                val name = method.name
                if (name.contains("Toast", ignoreCase = true)) {
                    Log.i(TAG, "Silenced third-party spider Toast via $name")
                }
                defaultReturnValue(method.returnType)
            }

            serviceField.set(null, silentProxy)
            installed = true
            Log.i(TAG, "Successfully installed silent Toast INotificationManager proxy in :glint_plugins")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Could not install Toast proxy (API restriction): ${t.message}")
            false
        }
    }

    private fun defaultReturnValue(returnType: Class<*>): Any? = when (returnType) {
        java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> true
        java.lang.Integer.TYPE, java.lang.Integer::class.java -> 0
        java.lang.Long.TYPE, java.lang.Long::class.java -> 0L
        java.lang.Float.TYPE, java.lang.Float::class.java -> 0f
        java.lang.Double.TYPE, java.lang.Double::class.java -> 0.0
        java.lang.Short.TYPE, java.lang.Short::class.java -> 0.toShort()
        java.lang.Byte.TYPE, java.lang.Byte::class.java -> 0.toByte()
        java.lang.Character.TYPE, java.lang.Character::class.java -> '\u0000'
        else -> null
    }
}
