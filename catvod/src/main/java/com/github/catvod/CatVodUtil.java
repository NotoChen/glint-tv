package com.github.catvod;

import android.content.Context;
import android.content.res.AssetManager;
import android.text.TextUtils;
import android.util.Log;

import com.github.catvod.net.OkHttp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import okhttp3.Request;
import okhttp3.Response;

/**
 * Self-contained utility helpers for the CatVod kernel (MD5, JS module loader, cache TTL).
 */
public final class CatVodUtil {

    private static final String TAG = "CatVod";
    private static final Pattern URL_PATTERN = Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);

    private CatVodUtil() {
    }

    public static void log(String msg) {
        if (msg != null) Log.i(TAG, msg);
    }

    public static boolean isEmpty(CharSequence s) {
        return s == null || s.length() == 0;
    }

    public static boolean isNotEmpty(CharSequence s) {
        return !isEmpty(s);
    }

    public static void setCacheByte(String key, byte[] data) {
        if (TextUtils.isEmpty(key) || data == null) return;
        try {
            File f = new File(moduleCacheDir(), md5(key) + ".bin");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(data);
                fos.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    public static byte[] getCacheByte(String key) {
        if (TextUtils.isEmpty(key)) return null;
        try {
            File f = new File(moduleCacheDir(), md5(key) + ".bin");
            if (!f.exists() || f.length() == 0) return null;
            try (FileInputStream fis = new FileInputStream(f)) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
                return baos.toByteArray();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isWeekAgo(File file) {
        if (file == null || !file.exists()) return true;
        return System.currentTimeMillis() - file.lastModified() > TimeUnit.DAYS.toMillis(7);
    }

    public static String md5(String input) {
        if (input == null) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] bytes = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                int v = b & 0xff;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    public static String fileMd5(File file) {
        if (file == null || !file.exists() || !file.isFile()) return "";
        try (FileInputStream fis = new FileInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
            byte[] bytes = md.digest();
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                int v = b & 0xff;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    public static String loadModule(String name) {
        if (TextUtils.isEmpty(name)) return null;
        try {
            if (name.contains("gbk.js")) name = "gbk.js";
            else if (name.contains("模板.js")) name = "模板.js";
            else if (name.contains("cat.js")) name = "cat.js";

            if (URL_PATTERN.matcher(name).find()) {
                File cache = new File(moduleCacheDir(), md5(name) + ".js");
                if (cache.exists() && cache.length() > 0 && !isWeekAgo(cache)) {
                    return readFileText(cache);
                }
                String net = httpGet(name);
                if (!TextUtils.isEmpty(net)) {
                    writeFileText(cache, net);
                }
                return net;
            }
            if (name.startsWith("assets://")) {
                return readAssetText(name.substring(9));
            }
            if (isAssetFile(name, "js/lib")) {
                return readAssetText("js/lib/" + name);
            }
            if (name.startsWith("file://")) {
                String rel = name.replace("file:///", "").replace("file://", "");
                File local = new File(rel);
                if (local.exists()) return readFileText(local);
                return httpGet(CatVodHost.getAddress(true) + "file/" + rel);
            }
            if (name.startsWith("clan://localhost/")) {
                return httpGet(CatVodHost.getAddress(true) + "file/" + name.substring("clan://localhost/".length()));
            }
            if (name.startsWith("clan://")) {
                String rest = name.substring(7);
                int idx = rest.indexOf('/');
                if (idx > 0) {
                    return httpGet("http://" + rest.substring(0, idx) + "/file/" + rest.substring(idx + 1));
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "loadModule failed: " + name, e);
        }
        return null;
    }

    private static File moduleCacheDir() {
        File dir = new File(CatVodHost.app().getCacheDir(), "catvod_js_modules");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static boolean isAssetFile(String fileName, String dir) {
        try {
            AssetManager am = CatVodHost.app().getAssets();
            String[] list = am.list(dir);
            if (list != null) {
                for (String item : list) {
                    if (item.equals(fileName)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String readAssetText(String path) {
        try (InputStream is = CatVodHost.app().getAssets().open(path)) {
            return readStreamText(is);
        } catch (Throwable e) {
            return null;
        }
    }

    private static String readFileText(File file) {
        try (FileInputStream fis = new FileInputStream(file)) {
            return readStreamText(fis);
        } catch (Throwable e) {
            return null;
        }
    }

    private static void writeFileText(File file, String content) {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Throwable ignored) {
        }
    }

    private static String readStreamText(InputStream is) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
        return baos.toString("UTF-8");
    }

    private static String httpGet(String url) {
        try (Response res = OkHttp.client().newCall(new Request.Builder().url(url).build()).execute()) {
            return res.body() != null ? res.body().string() : "";
        } catch (Throwable e) {
            return "";
        }
    }
}
