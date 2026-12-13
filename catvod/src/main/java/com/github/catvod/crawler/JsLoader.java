package com.github.catvod.crawler;


import android.util.Log;

import com.github.catvod.CatVodHost;
import com.github.catvod.CatVodUtil;
import com.github.catvod.crawler.js.JsSpider;
import com.github.catvod.net.OkHttp;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import dalvik.system.DexClassLoader;
import okhttp3.Response;

public class JsLoader {
    private static final int MAX_JS_SPIDERS = 14;
    private static final long INIT_FAILURE_COOLDOWN_MS = 45_000L;
    private static final java.util.Set<JsLoader> ACTIVE_LOADERS = java.util.Collections.newSetFromMap(new ConcurrentHashMap<JsLoader, Boolean>());
    private final ConcurrentHashMap<String, Spider> spiders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Class<?>> classes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> failCooldownUntil = new ConcurrentHashMap<>();
    private final java.util.LinkedHashMap<String, Boolean> lruOrder = new java.util.LinkedHashMap<>(16, 0.75f, true);
    //当前的Js爬虫key
    private volatile String recentKey = "";

    public JsLoader() {
        ACTIVE_LOADERS.add(this);
    }

    private Object lockFor(String name) {
        Object existing = locks.get(name);
        if (existing != null) return existing;
        Object created = new Object();
        Object prev = locks.putIfAbsent(name, created);
        return prev != null ? prev : created;
    }

    private void touchAndEvictIfNeeded(String key) {
        java.util.List<Spider> toDestroy = null;
        synchronized (lruOrder) {
            lruOrder.put(key, Boolean.TRUE);
            if (lruOrder.size() > MAX_JS_SPIDERS) {
                java.util.Iterator<String> it = lruOrder.keySet().iterator();
                while (lruOrder.size() > MAX_JS_SPIDERS && it.hasNext()) {
                    String victimKey = it.next();
                    if (victimKey.equals(key) || victimKey.equals(recentKey)) continue;
                    it.remove();
                    Spider victim = spiders.remove(victimKey);
                    if (victim != null) {
                        if (toDestroy == null) toDestroy = new java.util.ArrayList<>();
                        toDestroy.add(victim);
                    }
                }
            }
        }
        if (toDestroy != null) {
            for (Spider s : toDestroy) {
                try {
                    s.cancelByTag();
                    s.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static void trimIdle(int keepCount) {
        int cap = Math.max(0, keepCount);
        for (JsLoader loader : ACTIVE_LOADERS) {
            java.util.List<Spider> toDestroy = new java.util.ArrayList<>();
            synchronized (loader.lruOrder) {
                java.util.Iterator<String> it = loader.lruOrder.keySet().iterator();
                while (loader.lruOrder.size() > cap && it.hasNext()) {
                    String victimKey = it.next();
                    if (cap > 0 && victimKey.equals(loader.recentKey)) continue;
                    it.remove();
                    Spider victim = loader.spiders.remove(victimKey);
                    if (victim != null) toDestroy.add(victim);
                }
            }
            for (Spider s : toDestroy) {
                try {
                    s.cancelByTag();
                    s.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static void destroy() {
        for (JsLoader loader : ACTIVE_LOADERS) {
            for (Spider spider : loader.spiders.values()) {
                spider.cancelByTag();
                spider.destroy();
            }
        }
    }

    public synchronized void clear() {
        for (Spider spider : spiders.values()) {
            spider.cancelByTag();
            spider.destroy();
        }
        spiders.clear();
        classes.clear();
        locks.clear();
        failCooldownUntil.clear();
        synchronized (lruOrder) {
            lruOrder.clear();
        }
        recentKey = "";
        ACTIVE_LOADERS.remove(this);
    }

    public static void stopAll() {
        for (JsLoader loader : ACTIVE_LOADERS) {
            for (Spider spider : loader.spiders.values()) {
                spider.cancelByTag();
            }
        }
    }

    private boolean loadClassLoader(String jar, String key) {
        boolean success = false;
        Class<?> classInit = null;
        try {
            File cacheDir = new File(CatVodHost.app().getCacheDir().getAbsolutePath() + "/catvod_jsapi");
            if (!cacheDir.exists())
                cacheDir.mkdirs();
            File jarFile = new File(jar);
            if (jarFile.exists()) jarFile.setReadOnly();
            DexClassLoader classLoader = new DexClassLoader(jar, cacheDir.getAbsolutePath(), null, CatVodHost.app().getClassLoader());
            int count = 0;
            do {
                try {
                    try {
                        classInit = classLoader.loadClass("com.github.catvod.js.Function");
                        classInit.getDeclaredConstructor(com.whl.quickjs.wrapper.QuickJSContext.class);
                        Log.i("JSLoader", "echo-load_com.github.catvod.js.Function");
                    } catch (Throwable ignored) {
                        classInit = classLoader.loadClass("com.github.catvod.js.Method");
                        classInit.getDeclaredConstructor(com.whl.quickjs.wrapper.QuickJSContext.class);
                        Log.i("JSLoader", "echo-load_com.github.catvod.js.Method");
                    }
                    if (classInit != null) {
                        Log.i("JSLoader", "echo-自定义jsapi代码加载成功!");
                        success = true;
                        break;
                    }
                    Thread.sleep(200);
                } catch (Throwable th) {
                    th.printStackTrace();
                }
                count++;
            } while (count < 5);

            if (success) {
                classes.put(key, classInit);
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
        return success;
    }

    private Class<?> loadJarInternal(String jar, String md5, String key) {
        if (classes.containsKey(key)){
            Log.i("JSLoader", "echo-loadJarInternal cached");
            return classes.get(key);
        }
        File cache = new File(CatVodHost.app().getFilesDir().getAbsolutePath() + "/csp/" + key + ".jar");
        if (cache.getParentFile() != null && !cache.getParentFile().exists()) cache.getParentFile().mkdirs();
        if (!md5.isEmpty()) {
            if (cache.exists() && CatVodUtil.fileMd5(cache).equalsIgnoreCase(md5)) {
                loadClassLoader(cache.getAbsolutePath(), key);
                return classes.get(key);
            }
        } else {
            if (cache.exists() && !CatVodUtil.isWeekAgo(cache)) {
                if (loadClassLoader(cache.getAbsolutePath(), key)) {
                    return classes.get(key);
                }
            }
        }
        try (Response response = OkHttp.newCall(jar).execute()) {
            if (!response.isSuccessful() || response.body() == null) return null;
            File tmp = new File(cache.getAbsolutePath() + ".tmp." + System.nanoTime());
            try (InputStream is = response.body().byteStream(); OutputStream os = new FileOutputStream(tmp)) {
                byte[] buffer = new byte[8192];
                int length;
                while ((length = is.read(buffer)) > 0) {
                    os.write(buffer, 0, length);
                }
                os.flush();
            }
            if (cache.exists()) cache.delete();
            if (!tmp.renameTo(cache)) {
                tmp.delete();
                return null;
            }
            loadClassLoader(cache.getAbsolutePath(), key);
            return classes.get(key);
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return null;
    }

    public Spider getSpider(String key, String api, String ext, String jar) {
        recentKey = key;
        Spider existing = spiders.get(key);
        if (existing != null) {
            touchAndEvictIfNeeded(key);
            Log.i("JSLoader", "echo-getSpider cached " + key);
            return existing;
        }
        Long cooldownUntil = failCooldownUntil.get(key);
        if (cooldownUntil != null && System.currentTimeMillis() < cooldownUntil) {
            return new SpiderNull();
        }
        Class<?> classLoader = null;
        if (jar != null && !jar.isEmpty()) {
            String[] urls = jar.split(";md5;");
            String jarUrl = urls[0];
            String jarKey = CatVodUtil.md5(jarUrl);
            String jarMd5 = urls.length > 1 ? urls[1].trim() : "";
            synchronized (lockFor("jar:" + jarKey)) {
                classLoader = loadJarInternal(jarUrl, jarMd5, jarKey);
            }
        }
        synchronized (lockFor("site:" + key)) {
            existing = spiders.get(key);
            if (existing != null) {
                touchAndEvictIfNeeded(key);
                return existing;
            }
            cooldownUntil = failCooldownUntil.get(key);
            if (cooldownUntil != null && System.currentTimeMillis() < cooldownUntil) {
                return new SpiderNull();
            }
            try {
                Log.i("JSLoader", "echo-getSpider load " + key);
                Spider sp = new JsSpider(key, api, classLoader);
                sp.siteKey = key;
                sp.init(CatVodHost.app(), ext);
                spiders.put(key, sp);
                failCooldownUntil.remove(key);
                touchAndEvictIfNeeded(key);
                return sp;
            } catch (Throwable th) {
                failCooldownUntil.put(key, System.currentTimeMillis() + INIT_FAILURE_COOLDOWN_MS);
                CatVodUtil.log("echo-getSpider-error " + th.getMessage());
            }
        }
        return new SpiderNull();
    }

    public Object[] proxyInvoke(Map<String, String> params) {
        try {
            Spider proxyFun = spiders.get(recentKey);
            if (proxyFun != null) {
                return proxyFun.proxyLocal(params);
            }
        } catch (Throwable th) {
        }
        return null;
    }
}
