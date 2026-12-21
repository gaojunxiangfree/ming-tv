package com.seanming.player.util;

import android.content.Context;
import android.util.Log;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.seanming.player.bean.Site;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 源管理: 站点隐藏/自定义排序, 站点与接口源健康状态(失败降权).
 */
public final class SiteManager {

    private static final String TAG = "SiteManager";
    private static final Gson GSON = new Gson();
    private static final String K_SITE_HEALTH_PREFIX = "site:";

    private SiteManager() {}

    // ================= 站点隐藏 =================

    public static List<String> getHidden() {
        try {
            String s = PrefUtils.get(PrefUtils.K_HIDDEN_SITES, "");
            if (s == null || s.isEmpty()) return new ArrayList<>();
            Type t = new TypeToken<List<String>>() {}.getType();
            List<String> list = GSON.fromJson(s, t);
            return list == null ? new ArrayList<>() : list;
        } catch (Throwable e) {
            return new ArrayList<>();
        }
    }

    public static boolean isHidden(String key) {
        return key != null && getHidden().contains(key);
    }

    public static void setHidden(String key, boolean hidden) {
        if (key == null) return;
        List<String> list = getHidden();
        if (hidden) {
            if (!list.contains(key)) list.add(key);
        } else {
            list.remove(key);
        }
        PrefUtils.put(PrefUtils.K_HIDDEN_SITES, GSON.toJson(list));
    }

    // ================= 自定义排序 =================

    public static List<String> getOrder() {
        try {
            String s = PrefUtils.get(PrefUtils.K_SITE_ORDER, "");
            if (s == null || s.isEmpty()) return new ArrayList<>();
            Type t = new TypeToken<List<String>>() {}.getType();
            List<String> list = GSON.fromJson(s, t);
            return list == null ? new ArrayList<>() : list;
        } catch (Throwable e) {
            return new ArrayList<>();
        }
    }

    public static void setOrder(List<String> keys) {
        PrefUtils.put(PrefUtils.K_SITE_ORDER, GSON.toJson(keys == null ? new ArrayList<>() : keys));
    }

    /** 按自定义顺序 + 健康状态整理站点: 过滤隐藏站点, 失败的站点排到最后 */
    public static List<Site> apply(List<Site> sites) {
        if (sites == null) return new ArrayList<>();
        Set<String> hidden = new HashSet<>(getHidden());
        List<String> order = getOrder();
        List<Site> out = new ArrayList<>();
        for (Site s : sites) {
            if (s == null || s.getKey() == null) continue;
            if (!hidden.contains(s.getKey())) out.add(s);
        }
        final Map<String, Integer> idx = new HashMap<>();
        for (int i = 0; i < order.size(); i++) idx.put(order.get(i), i);
        Collections.sort(out, (a, b) -> {
            boolean fa = isSiteFailed(a.getKey());
            boolean fb = isSiteFailed(b.getKey());
            if (fa != fb) return fa ? 1 : -1;
            Integer ia = idx.get(a.getKey());
            Integer ib = idx.get(b.getKey());
            if (ia != null && ib != null) return Integer.compare(ia, ib);
            if (ia != null) return -1;
            if (ib != null) return 1;
            return 0;
        });
        return out;
    }

    // ================= 健康状态 =================

    private static Map<String, Long> loadHealth() {
        try {
            String s = PrefUtils.get(PrefUtils.K_SOURCE_HEALTH, "");
            if (s == null || s.isEmpty()) return new HashMap<>();
            Type t = new TypeToken<Map<String, Long>>() {}.getType();
            Map<String, Long> m = GSON.fromJson(s, t);
            return m == null ? new HashMap<>() : m;
        } catch (Throwable e) {
            return new HashMap<>();
        }
    }

    private static void saveHealth(Map<String, Long> m) {
        PrefUtils.put(PrefUtils.K_SOURCE_HEALTH, GSON.toJson(m));
    }

    /** 记录接口源探测结果: latencyMs < 0 表示不可用 */
    public static void markSourceResult(String url, long latencyMs) {
        if (url == null) return;
        Map<String, Long> m = loadHealth();
        m.put("src:" + url, latencyMs);
        saveHealth(m);
    }

    public static long getSourceLatency(String url) {
        Long v = loadHealth().get("src:" + url);
        return v == null ? -1L : v;
    }

    public static boolean isSourceFailed(String url) {
        Long v = loadHealth().get("src:" + url);
        return v != null && v < 0;
    }

    /** 正常源排前, 已知失败源降权到后面 */
    public static List<String> orderSources(List<String> sources) {
        if (sources == null) return new ArrayList<>();
        List<String> ok = new ArrayList<>();
        List<String> bad = new ArrayList<>();
        for (String s : sources) {
            if (isSourceFailed(s)) bad.add(s);
            else ok.add(s);
        }
        ok.addAll(bad);
        return ok;
    }

    public static void markSiteResult(String siteKey, boolean ok) {
        if (siteKey == null) return;
        Map<String, Long> m = loadHealth();
        m.put(K_SITE_HEALTH_PREFIX + siteKey, ok ? 1L : -1L);
        saveHealth(m);
    }

    public static boolean isSiteFailed(String siteKey) {
        Long v = loadHealth().get(K_SITE_HEALTH_PREFIX + siteKey);
        return v != null && v < 0;
    }

    // ================= 接口源可用性探测 =================

    public interface ProbeCallback {
        void onProgress(String url, long latencyMs, int done, int total);
        void onDone();
    }

    /**
     * 一键校验接口源: 逐个请求, 返回首字节耗时(约等于加载耗时), 失败记 -1.
     * 结果写回健康表; 回调在后台线程.
     */
    public static void probeSources(Context ctx, final List<String> sources, final ProbeCallback cb) {
        if (sources == null || sources.isEmpty()) {
            if (cb != null) cb.onDone();
            return;
        }
        final List<String> list = new ArrayList<>(sources);
        ThreadUtils.io(() -> {
            int total = list.size();
            final java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(Math.min(4, total));
            for (final String url : list) {
                pool.execute(() -> {
                    long latency;
                    if (url.startsWith("assets://")) {
                        latency = 1;
                    } else {
                        long t0 = System.currentTimeMillis();
                        try {
                            okhttp3.OkHttpClient client = OkHttpUtil.client().newBuilder()
                                    .callTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                                    .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                                    .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                                    .build();
                            okhttp3.Request req = new okhttp3.Request.Builder().url(url).build();
                            try (okhttp3.Response resp = client.newCall(req).execute()) {
                                String body = resp.body() == null ? "" : resp.body().string();
                                boolean ok = resp.isSuccessful() && (body.contains("\"sites\"") || body.contains("\"spider\""));
                                latency = ok ? (System.currentTimeMillis() - t0) : -1L;
                            }
                        } catch (Throwable t) {
                            latency = -1L;
                        }
                    }
                    markSourceResult(url, latency);
                    Log.i(TAG, "probe " + url + " -> " + latency);
                    int d = done.incrementAndGet();
                    if (cb != null) cb.onProgress(url, latency, d, total);
                    if (d >= total && cb != null) cb.onDone();
                });
            }
            pool.shutdown();
        });
    }
}
