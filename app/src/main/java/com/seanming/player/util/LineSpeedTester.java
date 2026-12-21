package com.seanming.player.util;

import com.seanming.player.bean.Site;
import com.seanming.player.bean.Vod;
import com.seanming.player.ui.play.PlayUrlResolver;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 播放线路测速: 并行探测每条线路首集地址的首字节响应时间,
 * 用于详情页「自动选择最快可用线路」与播放页起播前的最优线路判断.
 * 仅探测直链(http/https)线路; 爬虫线路 ep.url 是编码 ID, 无法直接探测, 记为 UNKNOWN(不参与排序).
 */
public class LineSpeedTester {

    /** 探测失败/不可达 */
    public static final long FAIL = -1L;
    /** 非直链(爬虫)线路, 无法直接探测 */
    public static final long UNKNOWN = -2L;

    public static class Result {
        /** 成功线路按响应时间升序排列 */
        public final List<String> order = new ArrayList<>();
        /** flag -> 延迟(ms), 失败 FAIL, 未探测 UNKNOWN */
        public final Map<String, Long> latency = new HashMap<>();
    }

    public interface Callback {
        void onDone(Result result);
    }

    private static final OkHttpClient PROBE_CLIENT = OkHttpUtil.client().newBuilder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .writeTimeout(2500, TimeUnit.MILLISECONDS)
            .callTimeout(3500, TimeUnit.MILLISECONDS)
            .build();

    public static boolean isDirectUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase();
        return u.startsWith("http://") || u.startsWith("https://");
    }

    private static long probe(String url, Map<String, String> headers) {
        long t0 = System.currentTimeMillis();
        try {
            Request.Builder b = new Request.Builder().url(url)
                    .header("User-Agent", OkHttpUtil.UA)
                    .header("Range", "bytes=0-1");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    try { b.header(e.getKey(), e.getValue()); } catch (Throwable ignored) {}
                }
            }
            try (Response r = PROBE_CLIENT.newCall(b.build()).execute()) {
                int code = r.code();
                // m3u8/mp4 正常返回 200/206, 部分源 302 跟随重定向后也 ok
                if (code >= 200 && code < 400) {
                    return Math.max(1, System.currentTimeMillis() - t0);
                }
                return FAIL;
            }
        } catch (Throwable t) {
            return FAIL;
        }
    }

    /** 异步并行测速, 回调在子线程触发(调用方自行切主线程) */
    public static void test(final Site site, final Map<String, List<Vod.Episode>> playFlags,
                            final Callback cb) {
        final Result result = new Result();
        if (playFlags == null || playFlags.isEmpty()) {
            if (cb != null) cb.onDone(result);
            return;
        }
        final Map<String, String> baseHeaders = PlayUrlResolver.buildPlaybackHeaders(site, null);
        final Map<String, Callable<Long>> tasks = new HashMap<>();
        for (Map.Entry<String, List<Vod.Episode>> e : playFlags.entrySet()) {
            final String flag = e.getKey();
            List<Vod.Episode> eps = e.getValue();
            if (eps == null || eps.isEmpty()) {
                result.latency.put(flag, FAIL);
                continue;
            }
            final String url = eps.get(0).url;
            if (!isDirectUrl(url)) {
                result.latency.put(flag, UNKNOWN);
                continue;
            }
            tasks.put(flag, () -> {
                // 应用站点防盗链头(Referer/UA), 否则部分 CDN 直接 403
                Map<String, String> h = PlayUrlResolver.buildPlaybackHeaders(site, baseHeaders);
                return probe(url, h);
            });
        }
        if (tasks.isEmpty()) {
            if (cb != null) cb.onDone(result);
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(6, tasks.size()));
        try {
            Map<String, Future<Long>> futures = new HashMap<>();
            for (Map.Entry<String, Callable<Long>> t : tasks.entrySet()) {
                futures.put(t.getKey(), pool.submit(t.getValue()));
            }
            for (Map.Entry<String, Future<Long>> f : futures.entrySet()) {
                long lat;
                try {
                    lat = f.getValue().get(4, TimeUnit.SECONDS);
                } catch (Throwable t) {
                    lat = FAIL;
                }
                result.latency.put(f.getKey(), lat);
            }
        } finally {
            pool.shutdownNow();
        }
        List<Map.Entry<String, Long>> ok = new ArrayList<>();
        for (Map.Entry<String, Long> e : result.latency.entrySet()) {
            if (e.getValue() != null && e.getValue() >= 0) ok.add(e);
        }
        Collections.sort(ok, (a, b) -> Long.compare(a.getValue(), b.getValue()));
        for (Map.Entry<String, Long> e : ok) result.order.add(e.getKey());
        android.util.Log.i("LineSpeedTester", "latency=" + result.latency + " order=" + result.order);
        if (cb != null) cb.onDone(result);
    }
}
