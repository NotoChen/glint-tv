package com.github.catvod.utils;

import android.content.Context;
import android.util.Log;

/**
 * Parent-first silent CatVod Notify interceptor.
 * Standard CatVod spider JARs call `com.github.catvod.utils.Notify.show(...)` to pop intrusive
 * toasts ("温馨提示：此接口免费", "go更新成功", etc.). Because DexClassLoader delegates parent-first,
 * providing this class in :catvod cleanly routes those calls to Logcat instead of cluttering the TV UI.
 */
public class Notify {

    private static final String TAG = "SpiderNotify";

    public static void show(int resId) {
        Log.d(TAG, "Silenced spider Notify.show(resId=" + resId + ")");
    }

    public static void show(String text) {
        if (text != null && !text.isEmpty()) {
            Log.i(TAG, "Silenced spider Notify.show: " + text);
        }
    }

    public static void show(CharSequence text) {
        if (text != null && text.length() > 0) {
            Log.i(TAG, "Silenced spider Notify.show: " + text);
        }
    }

    public static void progress(Context context) {
        Log.d(TAG, "Silenced spider Notify.progress()");
    }

    public static void dismiss() {
        // No-op
    }
}
