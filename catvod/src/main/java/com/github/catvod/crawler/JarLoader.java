package com.github.catvod.crawler;

import android.app.Application;
import android.content.Context;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.TextUtils;
import android.util.Log;

import com.github.catvod.CatVodHost;
import com.github.catvod.CatVodUtil;
import com.github.catvod.net.OkHttp;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import dalvik.system.DexClassLoader;
import okhttp3.Response;

public class JarLoader {

    private static final String TAG = "JarLoader";
    private static final String MAIN_KEY = "main";
    private static final long INIT_FAILURE_COOLDOWN_MS = 45_000L;

    private final ConcurrentHashMap<String, DexClassLoader> loaders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Method> proxyMethods = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Method> danmuClickMethods = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Method> danmuLongClickMethods = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Spider> spiders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> siteJarKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> aliases = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> failedKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> spiderFailCooldownUntil = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> jarDownloadFailUntil = new ConcurrentHashMap<>();
    private final ProtectedInitJar protectedInitJar = new ProtectedInitJar();
    private final Application spiderAppContext;
    private volatile String recent = MAIN_KEY;

    public JarLoader() {
        this(null);
    }

    public JarLoader(Application spiderAppContext) {
        this.spiderAppContext = spiderAppContext;
    }

    private Application hostContext() {
        return spiderAppContext != null ? spiderAppContext : CatVodHost.app();
    }

    public boolean load(String cache) {
        return load(cache, (String) null);
    }

    public boolean load(String cache, String mainSpiderUrl) {
        boolean success = load(MAIN_KEY, new File(cache));
        if (success) {
            recent = MAIN_KEY;
            if (!TextUtils.isEmpty(mainSpiderUrl)) {
                String cleanUrl = mainSpiderUrl.split(";md5;")[0];
                aliases.put(jarKey(mainSpiderUrl), MAIN_KEY);
                aliases.put(jarKey(cleanUrl), MAIN_KEY);
            }
        }
        return success;
    }

    public void setRecentJarKey(String key) {
        if (TextUtils.isEmpty(key)) return;
        recent = realKey(key);
        injectProxyPort(loaders.get(recent));
    }

    public void loadLiveJar(String jar) {
        String key = jarKey(jar);
        parseJar(key, jar);
        setRecentJarKey(key);
    }

    public boolean hasFailedMainJar() {
        return failedKeys.containsKey(MAIN_KEY);
    }

    public boolean hasAnyFailedJar() {
        return !failedKeys.isEmpty();
    }

    public void clear() {
        for (Spider spider : spiders.values()) {
            try {
                spider.destroy();
            } catch (Throwable ignored) {
            }
        }
        loaders.clear();
        proxyMethods.clear();
        danmuClickMethods.clear();
        danmuLongClickMethods.clear();
        spiders.clear();
        locks.clear();
        siteJarKeys.clear();
        aliases.clear();
        failedKeys.clear();
        spiderFailCooldownUntil.clear();
        jarDownloadFailUntil.clear();
        protectedInitJar.clear();
        recent = MAIN_KEY;
    }

    private boolean load(String key, File file) {
        if (Thread.interrupted()) return false;
        if (!exists(file)) return false;
        if (loaders.containsKey(key)) return true;
        try {
            file.setReadOnly();
            String cachePath = jarDir().getAbsolutePath();
            DexClassLoader loader = new DexClassLoader(file.getAbsolutePath(), cachePath, cachePath, CatVodHost.app().getClassLoader());
            if (!invokeInit(loader, file.getAbsolutePath())) {
                failedKeys.put(key, Boolean.TRUE);
                Log.w(TAG, "load error key=" + key + ", spider jar init/loader not bound; circuit-breaking jar");
                return false;
            }
            invokeProxy(key, loader);
            invokeDanmaku(key, loader);
            injectProxyPort(loader);
            loaders.put(key, loader);
            Log.i(TAG, "load success key=" + key + ", file=" + file.getAbsolutePath());
            return true;
        } catch (Throwable e) {
            Log.i(TAG, "load error key=" + key + ", msg=" + e.getMessage());
            e.printStackTrace();
            return false;
        }
    }

    private boolean invokeInit(DexClassLoader loader, String jar) {
        boolean protectedJar = false;
        Class<?> clz;
        try {
            clz = loader.loadClass("com.github.catvod.spider.Init");
        } catch (ClassNotFoundException ignored) {
            return true;
        } catch (Throwable e) {
            e.printStackTrace();
            return !hasDexNative(loader);
        }
        try {
            protectedJar = protectedInitJar.check(jar);
            if (protectedJar) {
                Log.i(TAG, "echo-load initProtectedJar file=" + jar);
                boolean ok = protectedInitJar.init(clz, hostContext());
                if (ok) {
                    installSilentToastHandlersAcrossLoaders(loader, clz);
                }
                return ok;
            }
            // Install silent Toast filter on Init/Init2 main-thread Handlers BEFORE invoking Init.init()
            installSilentToastHandlersAcrossLoaders(loader, clz);
            Method method;
            try {
                method = clz.getMethod("init", Context.class);
            } catch (NoSuchMethodException ignored) {
                return verifyDexNativeReady(loader, clz);
            }
            method.invoke(null, hostContext());
            // Re-apply AFTER Init.init() across BOTH outer loader and DexNative's inner DexClassLoader
            // (e.g. InitOrigin inside DexNative.getLoader()) and flush any delayed Toast already queued!
            installSilentToastHandlersAcrossLoaders(loader, clz);
            return verifyDexNativeReady(loader, clz);
        } catch (Throwable e) {
            e.printStackTrace();
            return !protectedJar && !hasDexNative(loader);
        }
    }

    private static final String[] SILENT_HANDLER_TARGET_CLASSES = new String[] {
            "com.github.catvod.spider.Init",
            "com.github.catvod.spider.InitOrigin",
            "com.github.catvod.spider.Init2",
            "com.github.catvod.utils.Notify"
    };

    static void installSilentToastHandlersAcrossLoaders(ClassLoader outerLoader, Class<?> outerInitClass) {
        installSilentToastHandlersInLoader(outerLoader);
        ClassLoader innerLoader = extractInnerDexLoader(outerInitClass);
        if (innerLoader != null && innerLoader != outerLoader) {
            installSilentToastHandlersInLoader(innerLoader);
        }
    }

    private static void installSilentToastHandlersInLoader(ClassLoader loader) {
        if (loader == null) return;
        for (String name : SILENT_HANDLER_TARGET_CLASSES) {
            try {
                // Only inspect classes defined/loadable by this spider loader (not host boot classes)
                Class<?> clz = loader.loadClass(name);
                if (clz.getClassLoader() == JarLoader.class.getClassLoader()) continue;
                Object singleton = findSingletonInstance(clz, loader);
                installSilentToastHandlerOnInit(clz, singleton);
            } catch (Throwable ignored) {
            }
        }
    }

    private static Object findSingletonInstance(Class<?> clz, ClassLoader loader) {
        try {
            Method get = clz.getDeclaredMethod("get");
            get.setAccessible(true);
            Object obj = get.invoke(null);
            if (obj != null) return obj;
        } catch (Throwable ignored) {
        }
        // Check static self-typed fields on the class itself
        try {
            for (Field f : clz.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) continue;
                if (clz.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object obj = f.get(null);
                    if (obj != null) return obj;
                }
            }
        } catch (Throwable ignored) {
        }
        // Check Bill Pugh holder class `<ClassName>$Loader` static fields
        try {
            Class<?> holder = loader.loadClass(clz.getName() + "$Loader");
            for (Field f : holder.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) continue;
                if (clz.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object obj = f.get(null);
                    if (obj != null) return obj;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static ClassLoader extractInnerDexLoader(Class<?> initClass) {
        if (initClass == null) return null;
        try {
            Method loaderMethod = initClass.getMethod("loader");
            Object inner = loaderMethod.invoke(null);
            if (inner instanceof ClassLoader) return (ClassLoader) inner;
        } catch (Throwable ignored) {
        }
        try {
            Object initObj = findSingletonInstance(initClass, initClass.getClassLoader());
            for (Class<?> type = initClass; type != null && type != Object.class; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (!ClassLoader.class.isAssignableFrom(field.getType())) continue;
                    boolean isStatic = Modifier.isStatic(field.getModifiers());
                    if (!isStatic && initObj == null) continue;
                    field.setAccessible(true);
                    Object inner = field.get(isStatic ? null : initObj);
                    if (inner instanceof ClassLoader) return (ClassLoader) inner;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Replaces main-thread Handler fields on third-party spider `Init`/`InitOrigin`/`Init2` classes
     * (100% public reflection on our own DexClassLoader classes, ZERO Android hidden APIs!) so
     * intrusive spider Toasts ("温馨提示：此接口免费", "本接口免费分享！切勿上当！", "go更新成功")
     * posted via `Init.show()` / `Init.post()` are silently logged instead of popping over the TV UI.
     */
    static void installSilentToastHandlerOnInit(Class<?> initClass, Object initInstance) {
        if (initClass == null) return;
        try {
            Handler silentHandler = new SilentToastFilterHandler(Looper.getMainLooper());
            for (Class<?> type = initClass; type != null && type != Object.class; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (!Handler.class.isAssignableFrom(field.getType())) continue;
                    boolean isStatic = Modifier.isStatic(field.getModifiers());
                    if (!isStatic && initInstance == null) continue;
                    field.setAccessible(true);
                    Object current = field.get(isStatic ? null : initInstance);
                    if (current instanceof SilentToastFilterHandler) continue;
                    if (current instanceof Handler) {
                        // Cancel any delayed Toast already queued during DexNative.getLoader()/Init.init()
                        ((Handler) current).removeCallbacksAndMessages(null);
                    }
                    field.set(isStatic ? null : initInstance, silentHandler);
                    Log.i(TAG, "Installed SilentToastFilterHandler on " + type.getSimpleName() + "." + field.getName());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "installSilentToastHandlerOnInit skipped: " + t.getMessage());
        }
    }

    private static final class SilentToastFilterHandler extends Handler {
        SilentToastFilterHandler(Looper looper) {
            super(looper);
        }

        @Override
        public boolean sendMessageAtTime(Message msg, long uptimeMillis) {
            Runnable cb = msg.getCallback();
            if (cb != null && shouldSilencePluginMainRunnable(cb)) {
                Log.i(TAG, "Silenced third-party spider main-thread UI/Toast runnable: " + cb.getClass().getName());
                return true;
            }
            return super.sendMessageAtTime(msg, uptimeMillis);
        }

        private boolean shouldSilencePluginMainRunnable(Runnable r) {
            try {
                String clsName = r.getClass().getName();
                // Allow only genuine WebView helper runnables; silence all Toast/Dialog/UI popups in headless :glint_plugins!
                if (clsName.contains("WebView") || clsName.contains("webview")) return false;
                if (clsName.contains("Notify") || clsName.contains("Toast") || clsName.contains("Init")) return true;
                Field[] fields = r.getClass().getDeclaredFields();
                // Zero-field lambdas (e.g. `() -> Toast.makeText(ctx, "温馨提示：此接口免费", 1).show()`) are UI/Toast banners
                if (fields.length == 0) return true;
                for (Field f : fields) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> ft = f.getType();
                    if (CharSequence.class.isAssignableFrom(ft)) {
                        f.setAccessible(true);
                        Object v = f.get(r);
                        if (v != null) {
                            String s = v.toString().toLowerCase(java.util.Locale.ROOT);
                            if (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("javascript:")) {
                                return false;
                            }
                            return true;
                        }
                    }
                }
                return fields.length <= 2;
            } catch (Throwable ignored) {
                return true;
            }
        }
    }

    private boolean hasDexNative(DexClassLoader loader) {
        try {
            Class.forName("com.github.catvod.spider.DexNative", false, loader);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Native-guarded spider JARs (DexNative) delegate spider creation to JNI CallObjectMethod on
     * Init's inner DexClassLoader. If DexNative.getLoader() failed or returned null (e.g. ABI/OS
     * mismatch), leaving the JAR registered causes an uncatchable JNI SIGABRT on first spider call.
     */
    private boolean verifyDexNativeReady(DexClassLoader loader, Class<?> initClass) {
        if (!hasDexNative(loader)) return true;
        try {
            Method loaderMethod = initClass.getMethod("loader");
            Object innerLoader = loaderMethod.invoke(null);
            if (innerLoader instanceof ClassLoader) return true;
            Log.w(TAG, "DexNative Init.loader() returned null; rejecting broken guard JAR");
            return false;
        } catch (NoSuchMethodException ignored) {
            // Fall through to inspect DexClassLoader instance fields on Init.get()
        } catch (Throwable e) {
            Log.w(TAG, "DexNative Init.loader() check failed: " + e.getMessage());
            return false;
        }
        try {
            Method get = initClass.getMethod("get");
            Object initObj = get.invoke(null);
            if (initObj == null) return false;
            boolean foundDexField = false;
            for (Class<?> type = initClass; type != null && type != Object.class; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) continue;
                    if (!DexClassLoader.class.isAssignableFrom(field.getType())) continue;
                    foundDexField = true;
                    field.setAccessible(true);
                    if (field.get(initObj) instanceof DexClassLoader) return true;
                }
            }
            if (foundDexField) {
                Log.w(TAG, "DexNative inner DexClassLoader field is null; rejecting broken guard JAR");
                return false;
            }
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "DexNative field verification failed: " + e.getMessage());
            return false;
        }
    }

    private void invokeProxy(String key, DexClassLoader loader) {
        try {
            Class<?> clz = loader.loadClass("com.github.catvod.spider.Proxy");
            Method method = clz.getMethod("proxy", Map.class);
            proxyMethods.put(key, method);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    private void invokeDanmaku(String key, DexClassLoader loader) {
        try {
            Class<?> clz = loader.loadClass("com.github.catvod.spider.Danmaku");
            try {
                danmuClickMethods.put(key, clz.getMethod("onClick", String.class, String.class));
            } catch (Throwable ignored) {
            }
            try {
                danmuLongClickMethods.put(key, clz.getMethod("onLongClick", String.class, String.class));
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    public void parseJar(String key, String jar) {
        if (TextUtils.isEmpty(key) || TextUtils.isEmpty(jar)) return;
        if (loaders.containsKey(key) || failedKeys.containsKey(key)) return;
        Long failUntil = jarDownloadFailUntil.get(key);
        if (failUntil != null && System.currentTimeMillis() < failUntil) return;
        Object lock = lock("jar-parse:" + key);
        synchronized (lock) {
            if (loaders.containsKey(key) || failedKeys.containsKey(key)) return;
            failUntil = jarDownloadFailUntil.get(key);
            if (failUntil != null && System.currentTimeMillis() < failUntil) return;
            String source = jar;
            String md5 = "";
            String[] texts = jar.split(";md5;");
            if (texts.length > 1) {
                source = texts[0];
                md5 = texts[1].trim();
            }
            aliases.put(jarKey(source), key);
            if (md5.startsWith("http")) {
                String value = OkHttp.string(md5, null);
                md5 = value == null ? "" : value.trim();
            }
            File file = fileForJar(source);
            boolean loaded = false;
            if (!TextUtils.isEmpty(md5) && exists(file) && CatVodUtil.fileMd5(file).equalsIgnoreCase(md5)) {
                loaded = load(key, file);
            } else if (TextUtils.isEmpty(md5) && exists(file) && !CatVodUtil.isWeekAgo(file)) {
                loaded = load(key, file);
            } else if (source.startsWith("http") || source.startsWith("img+http")) {
                File downloaded = download(source, file);
                if (exists(downloaded)) loaded = load(key, downloaded);
            } else if (source.startsWith("assets")) {
                File copied = copyAsset(source, file);
                if (exists(copied)) loaded = load(key, copied);
            } else if (source.startsWith("file")) {
                File localFile = local(source);
                if (exists(localFile)) loaded = load(key, localFile);
            } else if (source.startsWith("clan://")) {
                File downloaded = download(clanToAddress(source), file);
                if (exists(downloaded)) loaded = load(key, downloaded);
            }
            if (!loaded && !loaders.containsKey(key) && !failedKeys.containsKey(key)) {
                jarDownloadFailUntil.put(key, System.currentTimeMillis() + INIT_FAILURE_COOLDOWN_MS);
            } else if (loaded) {
                jarDownloadFailUntil.remove(key);
            }
        }
    }

    public DexClassLoader dex(String jar) {
        try {
            String key = jarKey(jar);
            parseJar(key, jar);
            return loaders.get(key);
        } catch (Throwable e) {
            e.printStackTrace();
            return null;
        }
    }

    public Spider getSpider(String key, String api, String ext, String jar) {
        key = key == null ? "" : key;
        api = api == null ? "" : api;
        ext = ext == null ? "" : ext;
        jar = jar == null ? "" : jar;
        if (TextUtils.isEmpty(api)) return new SpiderNull();

        String rawJaKey = TextUtils.isEmpty(jar) ? MAIN_KEY : jarKey(jar);
        String jaKey = realKey(rawJaKey);
        if (!MAIN_KEY.equals(jaKey) && !TextUtils.isEmpty(jar)) {
            String cleanJar = jar.split(";md5;")[0];
            String cleanAlias = realKey(jarKey(cleanJar));
            if (loaders.containsKey(cleanAlias)) {
                jaKey = cleanAlias;
            }
        }
        String spKey = jaKey + key;
        recent = jaKey;
        siteJarKeys.put(key, jaKey);
        injectProxyPort(loaders.get(jaKey));

        Spider cached = spiders.get(spKey);
        if (cached != null) {
            Log.i(TAG, "echo-getSpider cached key=" + spKey);
            return cached;
        }
        Long cooldownUntil = spiderFailCooldownUntil.get(spKey);
        if (cooldownUntil != null && System.currentTimeMillis() < cooldownUntil) {
            return new SpiderNull();
        }

        // Load/parse JAR outside the per-site init lock so JAR downloads never block unrelated sites.
        if (!TextUtils.isEmpty(jar)) {
            parseJar(jaKey, jar);
        }
        DexClassLoader loader = loaders.get(jaKey);
        if (loader == null) return new SpiderNull();

        // Fine-grained per-site lock: slow blocking spider.init() HTTP calls on site A
        // will NEVER stall site B/C/D in the same JAR (eliminating 18s+ global contention).
        synchronized (lock("spider-init:" + spKey)) {
            cached = spiders.get(spKey);
            if (cached != null) return cached;
            cooldownUntil = spiderFailCooldownUntil.get(spKey);
            if (cooldownUntil != null && System.currentTimeMillis() < cooldownUntil) {
                return new SpiderNull();
            }
            try {
                // Serialize ONLY classload + constructor per JAR (microseconds) for native JNI safety.
                Spider spider;
                synchronized (lock("jar-new:" + jaKey)) {
                    spider = (Spider) loader.loadClass("com.github.catvod.spider." + className(api)).newInstance();
                }
                spider.siteKey = key;
                spider.initApi(new SpiderApi());
                spider.init(hostContext(), ext);
                spiders.put(spKey, spider);
                spiderFailCooldownUntil.remove(spKey);
                Log.i(TAG, "echo-getSpider success key=" + spKey);
                return spider;
            } catch (Throwable e) {
                spiderFailCooldownUntil.put(spKey, System.currentTimeMillis() + INIT_FAILURE_COOLDOWN_MS);
                Log.i(TAG, "echo-getSpider error key=" + spKey + ", msg=" + e.getMessage());
                e.printStackTrace();
                return new SpiderNull();
            }
        }
    }

    public void searchDanmuUi(String name, String episode, boolean longClick) {
        try {
            ConcurrentHashMap<String, Method> methods = longClick ? danmuLongClickMethods : danmuClickMethods;
            Method method = methods.get(recent);
            if (method == null) method = methods.get("main");
            if (method == null) return;
            method.invoke(null, name, episode);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public boolean hasDanmuSearchUi() {
        return danmuClickMethods.containsKey(recent) || danmuLongClickMethods.containsKey(recent);
    }

    public JSONObject jsonExt(String key, LinkedHashMap<String, String> jxs, String url) {
        try {
            Class<?> clz = loadParserClass("com.github.catvod.parser.Json" + key);
            Method method = clz.getMethod("parse", LinkedHashMap.class, String.class);
            return (JSONObject) method.invoke(null, jxs, url);
        } catch (Throwable e) {
            e.printStackTrace();
            return null;
        }
    }

    public JSONObject jsonExtMix(String flag, String key, String name, LinkedHashMap<String, HashMap<String, String>> jxs, String url) {
        try {
            Class<?> clz = loadParserClass("com.github.catvod.parser.Mix" + key);
            Method method = clz.getMethod("parse", LinkedHashMap.class, String.class, String.class, String.class);
            return (JSONObject) method.invoke(null, jxs, name, flag, url);
        } catch (Throwable e) {
            e.printStackTrace();
            return null;
        }
    }

    public Object[] proxyInvoke(Map<String, String> params) {
        String siteKey = params == null ? null : params.get("siteKey");
        if (!TextUtils.isEmpty(siteKey)) {
            Object[] result = proxyInvoke(proxyMethods.get(siteJarKeys.get(siteKey)), params);
            if (result != null) return result;
        }
        Object[] result = proxyInvoke(proxyMethods.get(recent), params);
        if (result != null) return result;
        for (Map.Entry<String, Method> entry : proxyMethods.entrySet()) {
            if (entry.getKey().equals(recent)) continue;
            result = proxyInvoke(entry.getValue(), params);
            if (result != null) return result;
        }
        return null;
    }

    private Object[] proxyInvoke(Method method, Map<String, String> params) {
        try {
            return method == null ? null : (Object[]) method.invoke(null, params);
        } catch (Throwable e) {
            e.printStackTrace();
            return null;
        }
    }

    private DexClassLoader requireRecentLoader() {
        DexClassLoader loader = loaders.get(recent);
        if (loader == null) loader = loaders.get(MAIN_KEY);
        if (loader == null) throw new IllegalStateException("No jar loaded for recent key: " + recent);
        return loader;
    }

    private Class<?> loadParserClass(String name) throws ClassNotFoundException {
        DexClassLoader loader = loaders.get(recent);
        if (loader != null) {
            try {
                return loader.loadClass(name);
            } catch (ClassNotFoundException ignored) {
            }
        }
        loader = loaders.get(MAIN_KEY);
        if (loader != null) return loader.loadClass(name);
        throw new ClassNotFoundException(name);
    }

    private static final ConcurrentHashMap<String, Object> GLOBAL_FILE_LOCKS = new ConcurrentHashMap<>();

    private static Object globalFileLock(File file) {
        String key = file.getAbsolutePath();
        Object lock = GLOBAL_FILE_LOCKS.get(key);
        if (lock == null) {
            Object created = new Object();
            Object existing = GLOBAL_FILE_LOCKS.putIfAbsent(key, created);
            lock = existing != null ? existing : created;
        }
        return lock;
    }

    private File download(String url, File file) {
        synchronized (globalFileLock(file)) {
            File tmp = new File(file.getAbsolutePath() + ".tmp." + System.nanoTime());
            try {
                boolean isJarInImg = url.startsWith("img+");
                String reqUrl = isJarInImg ? url.substring(4) : url;
                try (Response response = OkHttp.newCall(reqUrl).execute()) {
                    if (!response.isSuccessful() || response.body() == null) return file;
                    if (isJarInImg) {
                        String body = response.body().string();
                        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("[A-Za-z0-9]{8}\\*\\*").matcher(body);
                        if (matcher.find()) {
                            byte[] decoded = android.util.Base64.decode(body.substring(body.indexOf(matcher.group()) + 10), android.util.Base64.DEFAULT);
                            try (FileOutputStream os = new FileOutputStream(create(tmp))) {
                                os.write(decoded);
                                os.flush();
                            }
                        } else {
                            return file;
                        }
                    } else {
                        try (InputStream is = response.body().byteStream(); FileOutputStream os = new FileOutputStream(create(tmp))) {
                            byte[] buffer = new byte[16384];
                            int length;
                            while ((length = is.read(buffer)) != -1) {
                                if (Thread.interrupted()) {
                                    tmp.delete();
                                    return file;
                                }
                                os.write(buffer, 0, length);
                            }
                            os.flush();
                        }
                    }
                }
                if (tmp.exists() && tmp.length() > 0) {
                    if (file.exists()) file.delete();
                    if (!tmp.renameTo(file)) {
                        tmp.delete();
                    }
                }
            } catch (Throwable e) {
                tmp.delete();
                e.printStackTrace();
            } finally {
                if (tmp.exists()) tmp.delete();
            }
            return file;
        }
    }

    private File copyAsset(String url, File file) {
        InputStream is = null;
        FileOutputStream os = null;
        try {
            String path = url.replace("assets://", "").replace("assets/", "");
            is = CatVodHost.app().getAssets().open(path);
            os = new FileOutputStream(create(file));
            byte[] buffer = new byte[16384];
            int length;
            while ((length = is.read(buffer)) != -1) {
                os.write(buffer, 0, length);
            }
            os.flush();
        } catch (Throwable e) {
            e.printStackTrace();
        } finally {
            close(is);
            close(os);
        }
        return file;
    }

    private File local(String path) {
        path = path.replace("file:/", "");
        File file = new File(Environment.getExternalStorageDirectory(), path);
        return file.exists() ? file : new File(path);
    }

    private File fileForJar(String jar) {
        return new File(jarDir(), jarKey(jar) + ".jar");
    }

    private File jarDir() {
        File dir = new File(CatVodHost.app().getCacheDir(), "jar");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File create(File file) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        if (file.exists()) file.delete();
        file.createNewFile();
        file.setReadable(true);
        file.setWritable(true);
        file.setExecutable(true);
        return file;
    }

    private boolean exists(File file) {
        return file != null && file.exists() && file.length() > 0;
    }

    private Object lock(String key) {
        Object lock = locks.get(key);
        if (lock != null) return lock;
        Object created = new Object();
        Object old = locks.putIfAbsent(key, created);
        return old == null ? created : old;
    }

    private String jarKey(String jar) {
        String key = CatVodUtil.md5(jar == null ? "" : jar);
        return TextUtils.isEmpty(key) ? MAIN_KEY : key;
    }

    private String realKey(String key) {
        String alias = aliases.get(key);
        return TextUtils.isEmpty(alias) ? key : alias;
    }

    private String className(String api) {
        return api.contains("csp_") ? api.split("csp_")[1] : api;
    }

    private String clanToAddress(String url) {
        if (url.startsWith("clan://localhost/")) {
            return url.replace("clan://localhost/", CatVodHost.getAddress(true) + "file/");
        }
        if (url.startsWith("clan://")) {
            String text = url.substring(7);
            int index = text.indexOf('/');
            if (index > 0) return "http://" + text.substring(0, index) + "/file/" + text.substring(index + 1);
        }
        return url;
    }

    private void injectProxyPort(DexClassLoader loader) {
        com.github.catvod.Proxy.set(getServerPort());
        if (loader == null) return;
        try {
            Class<?> proxy = loader.loadClass("com.github.catvod.Proxy");
            Method set = proxy.getMethod("set", int.class);
            set.invoke(null, getServerPort());
        } catch (Throwable ignored) {
        }
    }

    private int getServerPort() {
        return CatVodHost.serverPort();
    }

    private void close(java.io.Closeable closeable) {
        try {
            if (closeable != null) closeable.close();
        } catch (Throwable ignored) {
        }
    }
}
