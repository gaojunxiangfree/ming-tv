package com.seanming.player.ui.live;

import com.seanming.player.bean.LiveChannel;
import com.seanming.player.bean.LiveChannelGroup;
import com.seanming.player.util.OkHttpUtil;
import com.seanming.player.util.PrefUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 直播源健康度: 记录哪些线路真的能播放, 把死链从频道列表里剔除.
 *
 * <p>公开直播源里"地址能解析但拉不到流"的频道非常多(打开就是黑屏/一直转圈).
 * 这里在后台对每条线路做一次轻量探测(只等响应头, 不下载媒体内容),
 * 结果缓存 12 小时~3 天, 之后加载直播列表时直接剔除已知死链, 保证 CCTV/地方台点开就能播.
 */
public final class LiveHealth {

    private static final String K_ALIVE = "live_health_alive_v1";
    private static final String K_DEAD = "live_health_dead_v1";
    /** 可用: 3 天内不重复探测 */
    private static final long ALIVE_TTL = 3L * 24 * 3600 * 1000;
    /** 不可用: 12 小时后重新探测, 免得源修好了还一直被过滤 */
    private static final long DEAD_TTL = 12L * 3600 * 1000;
    /** 并发探测线程数: 太大容易被源站限速, 太小探测太慢 */
    private static final int THREADS = 12;

    private static final Map<String, Long> alive = new HashMap<>(); // url -> 过期时间
    private static final Map<String, Long> dead = new HashMap<>();  // url -> 过期时间
    /** 播放失败计数: 同一线路连续失败两次才判定为死链, 避免网络抖动误杀 */
    private static final Map<String, Integer> fails = new HashMap<>();
    private static boolean loaded;
    private static boolean probing;
    private static okhttp3.OkHttpClient client;

    private LiveHealth() {}

    private static synchronized void load() {
        if (loaded) return;
        loaded = true;
        parse(PrefUtils.get(K_ALIVE, ""), alive);
        parse(PrefUtils.get(K_DEAD, ""), dead);
    }

    private static void parse(String raw, Map<String, Long> target) {
        if (raw == null || raw.isEmpty()) return;
        for (String line : raw.split("\n")) {
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            try {
                target.put(line.substring(tab + 1), Long.parseLong(line.substring(0, tab)));
            } catch (Throwable ignored) {}
        }
    }

    private static String encode(Map<String, Long> map) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> e : map.entrySet()) {
            if (e.getValue() < System.currentTimeMillis()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(e.getValue()).append('\t').append(e.getKey());
        }
        return sb.toString();
    }

    private static synchronized void save() {
        long now = System.currentTimeMillis();
        alive.entrySet().removeIf(e -> e.getValue() < now);
        dead.entrySet().removeIf(e -> e.getValue() < now);
        PrefUtils.put(K_ALIVE, encode(alive));
        PrefUtils.put(K_DEAD, encode(dead));
    }

    /** 已知可用(未过期) */
    public static boolean isAlive(String url) {
        if (url == null || url.isEmpty()) return false;
        load();
        synchronized (LiveHealth.class) {
            Long until = alive.get(url);
            if (until == null) return false;
            if (until < System.currentTimeMillis()) {
                alive.remove(url);
                return false;
            }
            return true;
        }
    }

    /** 已知死链(未过期) */
    public static boolean isDead(String url) {
        if (url == null || url.isEmpty()) return false;
        load();
        synchronized (LiveHealth.class) {
            Long until = dead.get(url);
            if (until == null) return false;
            if (until < System.currentTimeMillis()) {
                dead.remove(url);
                return false;
            }
            return true;
        }
    }

    /** 播放失败时标记为死链(12 小时内不再出现在列表) */
    public static void markDead(String url) {
        if (url == null || url.isEmpty()) return;
        load();
        synchronized (LiveHealth.class) {
            alive.remove(url);
            fails.remove(url);
            dead.put(url, System.currentTimeMillis() + DEAD_TTL);
        }
        save();
    }

    /** 播放失败上报: 同一线路连续失败 2 次才记为死链, 避免偶发网络抖动误杀可用源 */
    public static void reportFailure(String url) {
        if (url == null || url.isEmpty()) return;
        boolean dead;
        synchronized (LiveHealth.class) {
            int n = fails.getOrDefault(url, 0) + 1;
            dead = n >= 2;
            if (dead) fails.remove(url);
            else fails.put(url, n);
        }
        if (dead) markDead(url);
    }

    /** 播放成功后标记为可用(3 天内优先保留) */
    public static void markAlive(String url) {
        if (url == null || url.isEmpty()) return;
        load();
        synchronized (LiveHealth.class) {
            dead.remove(url);
            fails.remove(url);
            alive.put(url, System.currentTimeMillis() + ALIVE_TTL);
        }
        save();
    }

    /**
     * 剔除已知死链: 线路全死的频道移除, 频道全空的分组移除.
     *
     * @return 被移除的频道数(大于 0 表示列表变了)
     */
    public static int prune(List<LiveChannelGroup> groups) {
        if (groups == null || groups.isEmpty()) return 0;
        load();
        int removed = 0;
        Iterator<LiveChannelGroup> gi = groups.iterator();
        while (gi.hasNext()) {
            LiveChannelGroup g = gi.next();
            Iterator<LiveChannel> ci = g.channels.iterator();
            while (ci.hasNext()) {
                LiveChannel ch = ci.next();
                ch.urls.removeIf(LiveHealth::isDead);
                if (ch.urls.isEmpty()) {
                    ci.remove();
                    removed++;
                } else if (ch.urlIndex >= ch.urls.size()) {
                    ch.urlIndex = 0;
                }
            }
            if (g.channels.isEmpty()) gi.remove();
        }
        return removed;
    }

    /**
     * 后台探测尚未记录过的线路: 只等响应头, 不下载媒体内容.
     * 完成后回调在主线程, 调用方可以据此刷新频道列表.
     */
    public static void probe(final List<LiveChannelGroup> groups, final Runnable onDone) {
        if (groups == null || groups.isEmpty()) return;
        load();
        if (probing) return;
        final List<String> targets = new ArrayList<>();
        for (LiveChannelGroup g : groups) {
            for (LiveChannel ch : g.channels) {
                if (targets.size() >= 1200) break;   // 总量上限: 避免首次探测拖太久
                int n = 0;
                for (String url : ch.urls) {
                    if (n >= 2) break;               // 每个频道最多探测 2 条线路
                    if (url == null || url.isEmpty()) continue;
                    if (!url.startsWith("http")) continue; // rtmp/rtsp 不参与探测
                    boolean known;
                    synchronized (LiveHealth.class) {
                        long now = System.currentTimeMillis();
                        known = (alive.getOrDefault(url, 0L) > now) || (dead.getOrDefault(url, 0L) > now);
                    }
                    if (!known && !targets.contains(url)) {
                        targets.add(url);
                        n++;
                    }
                }
            }
            if (targets.size() >= 1200) break;
        }
        if (targets.isEmpty()) {
            if (onDone != null) new android.os.Handler(android.os.Looper.getMainLooper()).post(onDone);
            return;
        }
        probing = true;
        new Thread(() -> {
            ExecutorService pool = Executors.newFixedThreadPool(THREADS);
            final CountDownLatch latch = new CountDownLatch(targets.size());
            for (final String url : targets) {
                pool.submit(() -> {
                    Boolean ok = probeOne(url);
                    if (ok != null) {
                        synchronized (LiveHealth.class) {
                            long now = System.currentTimeMillis();
                            if (ok) {
                                dead.remove(url);
                                alive.put(url, now + ALIVE_TTL);
                            } else {
                                alive.remove(url);
                                dead.put(url, now + DEAD_TTL);
                            }
                        }
                    }
                    latch.countDown();
                });
            }
            try {
                latch.await(90, TimeUnit.SECONDS);
            } catch (Throwable ignored) {}
            pool.shutdown();
            save();
            probing = false;
            android.util.Log.i("LiveHealth", "直播线路探测完成: " + targets.size() + " 条");
            if (onDone != null) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(onDone);
            }
        }, "live-health").start();
    }

    /**
     * 单条线路探测: 拿到响应头即认为可用; m3u8 再确认一下内容确实是播放列表.
     *
     * @return TRUE 可用 / FALSE 明确不可用 / null 超时等不确定情况(不写缓存, 避免误杀慢速可用源)
     */
    private static Boolean probeOne(String url) {
        try {
            okhttp3.Request req = new okhttp3.Request.Builder()
                    .url(url)
                    .header("User-Agent", OkHttpUtil.UA)
                    .header("Range", "bytes=0-0")
                    .get()
                    .build();
            try (okhttp3.Response resp = client().newCall(req).execute()) {
                int code = resp.code();
                if (code >= 400 && code != 403) return false;
                if (code == 403) return null; // 部分源对探测请求返回 403, 但播放器带 Referer 能播
                String type = resp.header("Content-Type");
                boolean playlist = url.contains(".m3u8")
                        || (type != null && type.toLowerCase().contains("mpegurl"));
                if (playlist && resp.body() != null) {
                    okio.BufferedSource src = resp.body().source();
                    String first = src.readUtf8Line();
                    return first != null && first.contains("#EXT");
                }
                return true;
            }
        } catch (java.net.SocketTimeoutException t) {
            return null;
        } catch (java.net.UnknownHostException | java.net.ConnectException t) {
            return false;
        } catch (Throwable t) {
            return null;
        }
    }

    private static synchronized okhttp3.OkHttpClient client() {
        if (client == null) {
            client = new okhttp3.OkHttpClient.Builder()
                    .connectTimeout(2500, TimeUnit.MILLISECONDS)
                    .readTimeout(3000, TimeUnit.MILLISECONDS)
                    .followRedirects(true)
                    .retryOnConnectionFailure(false)
                    .build();
        }
        return client;
    }
}
