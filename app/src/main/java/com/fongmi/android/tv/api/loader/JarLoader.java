package com.fongmi.android.tv.api.loader;

import android.content.Context;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.exception.SpiderLoadException;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.crawler.Spider;
import com.github.catvod.net.Download;
import com.github.catvod.net.Net;
import com.github.catvod.utils.Crypto;
import com.github.catvod.utils.Local;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.RuntimeModule;

import org.json.JSONObject;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

import dalvik.system.DexClassLoader;
import dalvik.system.DexFile;

public class JarLoader extends SpiderLoader {

    private final ConcurrentHashMap<String, DexClassLoader> loaders;
    private final ConcurrentHashMap<String, Method> methods;
    private final ConcurrentHashMap<String, Object> locks;
    private volatile String recent;

    public JarLoader() {
        loaders = new ConcurrentHashMap<>();
        methods = new ConcurrentHashMap<>();
        locks = new ConcurrentHashMap<>();
    }

    @Override
    protected void clearReferences() {
        loaders.clear();
        methods.clear();
        locks.clear();
        recent = null;
    }

    public synchronized void setRecent(String recent) {
        checkOpen();
        this.recent = recent;
    }

    private void load(String key, File file) {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("Spider JAR load cancelled");
        if (!Path.exists(file) || !file.setReadOnly()) return;
        String cachePath = Path.jar().getAbsolutePath();
        DexClassLoader loader = new DexClassLoader(file.getAbsolutePath(), cachePath, cachePath, RuntimeModule.getSpiderClassLoader());
        try {
            initDex(loader);
        } catch (Exception e) {
            throw new SpiderLoadException(e);
        }
        cacheLoader(key, loader);
    }

    private synchronized void cacheLoader(String key, DexClassLoader loader) {
        checkOpen();
        invokeProxy(key, loader);
        loaders.put(key, loader);
    }

    static void initDex(DexClassLoader loader) throws Exception {
        try {
            Class<?> clz = loader.loadClass("com.github.catvod.spider.Init");
            clz.getMethod("init", Context.class).invoke(null, App.get());
        } catch (ClassNotFoundException ignored) {
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception error) throw error;
            if (e.getCause() instanceof Error error) throw error;
            throw e;
        }
    }

    private void invokeProxy(String key, DexClassLoader loader) {
        try {
            Class<?> clz = loader.loadClass("com.github.catvod.spider.Proxy");
            Method method = clz.getMethod("proxy", Map.class);
            methods.put(key, method);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public void parseJar(String key, String jar) {
        Object lock;
        synchronized (this) {
            checkOpen();
            if (loaders.containsKey(key)) return;
            lock = locks.computeIfAbsent(key, k -> new Object());
        }
        if (jar.startsWith("assets")) jar = UrlUtil.convert(jar);
        synchronized (lock) {
            checkOpen();
            if (!loaders.containsKey(key)) loadJar(key, jar);
        }
    }

    private void loadJar(String key, String jar) {
        JarSpec spec;
        try {
            spec = parseSpec(jar);
        } catch (IllegalArgumentException e) {
            throw new SpiderLoadException(e);
        }
        String url = spec.url();
        if (spec.hasDigest() && url.startsWith("http") && spec.matches(Path.jar(url))) {
            load(key, Path.jar(url));
        } else if (url.startsWith("http")) {
            File downloaded = Download.create(url, Path.jar(url)).get();
            if (spec.hasDigest() && !spec.matches(downloaded)) {
                downloaded.delete();
                throw new SpiderLoadException(new IllegalStateException(spec.mismatchMessage()));
            }
            load(key, downloaded);
        } else if (url.startsWith("file")) {
            File local = Path.local(url);
            // A local file is the user's own; reject a mismatch without deleting it.
            if (spec.hasDigest() && !spec.matches(local)) throw new SpiderLoadException(new IllegalStateException(spec.mismatchMessage()));
            load(key, local);
        }
    }

    // A JAR reference may carry ";md5;<hex>" and/or ";sha256;<hex>" after the
    // URL. SHA-256 wins when both are present. A digest fetched from a remote
    // URL proves nothing about the JAR, so it is rejected instead of trusted.
    // No digest keeps the existing behaviour: the user's own config is trusted.
    static JarSpec parseSpec(String jar) {
        int md5At = jar.indexOf(";md5;");
        int shaAt = jar.indexOf(";sha256;");
        if (md5At < 0 && shaAt < 0) return new JarSpec(jar, "", "");
        int first = md5At < 0 ? shaAt : shaAt < 0 ? md5At : Math.min(md5At, shaAt);
        String url = jar.substring(0, first);
        String tail = jar.substring(first);
        String md5 = "";
        String sha256 = "";
        while (!tail.isEmpty()) {
            boolean sha = tail.startsWith(";sha256;");
            if (!sha && !tail.startsWith(";md5;")) throw new IllegalArgumentException("Invalid JAR digest: " + jar);
            tail = tail.substring(sha ? ";sha256;".length() : ";md5;".length());
            int nextMd5 = tail.indexOf(";md5;");
            int nextSha = tail.indexOf(";sha256;");
            int next = nextMd5 < 0 ? nextSha : nextSha < 0 ? nextMd5 : Math.min(nextMd5, nextSha);
            String value = (next < 0 ? tail : tail.substring(0, next)).trim();
            if (sha) sha256 = value;
            else md5 = value;
            tail = next < 0 ? "" : tail.substring(next);
        }
        requireDigest(md5, 32);
        requireDigest(sha256, 64);
        if (!sha256.isEmpty()) return new JarSpec(url, "sha256", sha256);
        if (!md5.isEmpty()) return new JarSpec(url, "md5", md5);
        return new JarSpec(url, "", "");
    }

    private static void requireDigest(String value, int length) {
        if (value.isEmpty()) return;
        if (value.startsWith("http://") || value.startsWith("https://")) throw new IllegalArgumentException("Remote JAR digest is not trusted; put the digest itself in the config");
        if (value.length() != length || !value.chars().allMatch(c -> Character.digit(c, 16) >= 0)) throw new IllegalArgumentException("Invalid JAR digest: " + value);
    }

    record JarSpec(String url, String algorithm, String expected) {

        boolean hasDigest() {
            return !expected.isEmpty();
        }

        boolean matches(File file) {
            if (algorithm.equals("md5")) return Crypto.equals(file, expected);
            if (!algorithm.equals("sha256")) return false;
            try {
                return expected.equalsIgnoreCase(toHex(Crypto.sha256(file)));
            } catch (IOException e) {
                return false;
            }
        }

        String mismatchMessage() {
            return "JAR " + (algorithm.equals("sha256") ? "SHA-256" : "MD5") + " mismatch: " + url;
        }

        private static String toHex(byte[] bytes) {
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) hex.append(Character.forDigit((value >> 4) & 0xf, 16)).append(Character.forDigit(value & 0xf, 16));
            return hex.toString();
        }
    }

    public DexClassLoader dex(String jar) {
        if (TextUtils.isEmpty(jar)) return null;
        String jaKey = Crypto.md5(jar);
        parseJar(jaKey, jar);
        DexClassLoader loader = loaders.get(jaKey);
        if (loader == null) throw new SpiderLoadException(new IllegalStateException("Cannot load spider JAR: " + jar));
        return loader;
    }

    public Spider getSpider(String key, String api, String ext, String jar) {
        return load(Crypto.md5(jar) + key, App.get(), ext, () -> newSpider(key, api, jar));
    }

    Spider newSpider(String key, String api, String jar) throws Exception {
        String jaKey = Crypto.md5(jar);
        parseJar(jaKey, jar);
        DexClassLoader loader = loaders.get(jaKey);
        if (loader == null) throw new IllegalStateException("Cannot load spider JAR: " + jar);
        return newSpider(key, api, loader);
    }

    private static DexClassLoader openDex(File file) throws Exception {
        if (!Path.exists(file)) throw new IllegalArgumentException("JAR is missing or empty: " + file);
        if (!file.setReadOnly()) throw new IllegalStateException("Cannot mark JAR read-only: " + file);
        String cachePath = file.getParent();
        return new DexClassLoader(file.getAbsolutePath(), cachePath, cachePath, RuntimeModule.getSpiderClassLoader());
    }

    @SuppressWarnings("deprecation")
    static List<String> spiders(File file) throws Exception {
        DexClassLoader loader = openDex(file);
        TreeSet<String> names = new TreeSet<>();
        DexFile dex = new DexFile(file);
        try (Closeable close = dex::close) {
            readSpiders(dex, loader, names);
        }
        return new ArrayList<>(names);
    }

    private static void readSpiders(DexFile dex, DexClassLoader loader, TreeSet<String> names) throws Exception {
        Enumeration<String> entries = dex.entries();
        while (entries.hasMoreElements()) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("Crawler test session has ended");
            addSpider(entries.nextElement().replace('/', '.'), loader, names);
        }
    }

    private static void addSpider(String name, DexClassLoader loader, TreeSet<String> names) throws Exception {
        String prefix = "com.github.catvod.spider.";
        if (!name.startsWith(prefix)) return;
        Class<?> clz = Class.forName(name, false, loader);
        if (clz.getClassLoader() != loader || !Spider.class.isAssignableFrom(clz) || !Modifier.isPublic(clz.getModifiers()) || Modifier.isAbstract(clz.getModifiers())) return;
        if (Arrays.stream(clz.getConstructors()).anyMatch(constructor -> constructor.getParameterTypes().length == 0)) names.add("csp_" + name.substring(prefix.length()));
    }

    static DexClassLoader newDex(File file) throws Exception {
        DexClassLoader loader = openDex(file);
        initDex(loader);
        return loader;
    }

    static Spider newSpider(String key, String api, DexClassLoader loader) throws Exception {
        Spider spider;
        try {
            spider = (Spider) loader.loadClass("com.github.catvod.spider." + api.substring(4)).getDeclaredConstructor().newInstance();
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception error) throw error;
            if (e.getCause() instanceof Error error) throw error;
            throw e;
        }
        spider.siteKey = key;
        spider.net = new Net(JsHost.INSTANCE, key);
        spider.local = new Local(key);
        return spider;
    }

    private DexClassLoader requireRecentLoader() {
        DexClassLoader loader = loaders.get(recent);
        if (loader == null) throw new IllegalStateException("No jar loaded for recent key: " + recent);
        return loader;
    }

    public JSONObject jsonExt(String key, LinkedHashMap<String, String> jxs, String url) throws Throwable {
        Class<?> clz = requireRecentLoader().loadClass("com.github.catvod.parser.Json" + key);
        Method method = clz.getMethod("parse", LinkedHashMap.class, String.class);
        return (JSONObject) method.invoke(null, jxs, url);
    }

    public JSONObject jsonExtMix(String flag, String key, String name, LinkedHashMap<String, HashMap<String, String>> jxs, String url) throws Throwable {
        Class<?> clz = requireRecentLoader().loadClass("com.github.catvod.parser.Mix" + key);
        Method method = clz.getMethod("parse", LinkedHashMap.class, String.class, String.class, String.class);
        return (JSONObject) method.invoke(null, jxs, name, flag, url);
    }

    public Object[] proxy(Map<String, String> params) throws Exception {
        // Only the recent JAR answers a siteKey-less proxy request. Trying
        // every other loaded JAR crosses sites and runs their proxy code
        // with this request's parameters.
        Method method = recent != null ? methods.get(recent) : null;
        return proxyInvoke(method, params);
    }

    private Object[] proxyInvoke(Method method, Map<String, String> params) {
        try {
            return method == null ? null : (Object[]) method.invoke(null, params);
        } catch (Throwable e) {
            RuntimeModule.MissingException missing = RuntimeModule.MissingException.find(e);
            if (missing != null) throw missing;
            e.printStackTrace();
            return null;
        }
    }
}
