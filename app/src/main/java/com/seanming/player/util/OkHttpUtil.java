package com.seanming.player.util;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 全局 OkHttp 封装.
 * UA 使用 "okhttp/3.15" 兼容大部分 TVBox 接口的 UA 防爬:
 * 部分接口(如 tvbox.xn--4kq62z5rby2qupq9ub.top)对非 okhttp/* UA 会返回 302 重定向或 403.
 */
public class OkHttpUtil {

    private static final AtomicLong TOTAL_BYTES = new AtomicLong();

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .dns(new SafeDns())
            // 播放与接口共用连接池: 解析接口已建立的 TLS 连接可被播放器直接复用,
            // 省掉 CDN 握手(实测 0.4~2.5s), 明显加快起播.
            // 池子放大到 16: 首页同时拉 20+ 张海报时不会反复关旧连接、重开新连接
            .connectionPool(new okhttp3.ConnectionPool(16, 10, TimeUnit.MINUTES))
            .dispatcher(buildDispatcher())
            .retryOnConnectionFailure(true)
            // 统计下载字节数, 供播放页顶栏实时显示网速
            .addInterceptor(chain -> {
                Response resp = chain.proceed(chain.request());
                okhttp3.ResponseBody body = resp.body();
                if (body == null) return resp;
                okio.BufferedSource source = okio.Okio.buffer(new CountingSource(body.source(), TOTAL_BYTES));
                return resp.newBuilder()
                        .body(okhttp3.ResponseBody.create(body.contentType(), body.contentLength(), source))
                        .build();
            })
            .build();

    /** 累计下载字节数(全网所有 OkHttp 请求), 用于计算网速 */
    public static long totalBytes() { return TOTAL_BYTES.get(); }

    /**
     * 并发调度: 默认每主机只允许 5 个请求, 首页十几张海报来自同一图床时会被排队,
     * 表现为"海报一张张慢慢冒出来". 这里放宽到每主机 12 个并发, 总并发 64.
     */
    private static okhttp3.Dispatcher buildDispatcher() {
        okhttp3.Dispatcher d = new okhttp3.Dispatcher();
        d.setMaxRequests(64);
        d.setMaxRequestsPerHost(12);
        return d;
    }

    /** 包装 Source 统计读取字节数 */
    private static final class CountingSource extends okio.ForwardingSource {
        private final AtomicLong total;

        CountingSource(okio.Source delegate, AtomicLong total) {
            super(delegate);
            this.total = total;
        }

        @Override
        public long read(okio.Buffer sink, long byteCount) throws IOException {
            long read = super.read(sink, byteCount);
            if (read > 0) total.addAndGet(read);
            return read;
        }
    }

    /** TVBox 标准 UA, 部分接口有 UA 检测 */
    public static final String UA = "okhttp/3.15";

    public static OkHttpClient client() { return CLIENT; }

    /** 播放专用客户端: 与基础客户端共享连接池/线程池, 额外开启磁盘缓存.
     *  很多 CDN 的 m3u8/ts 分片带 cache-control: max-age=大值(实测 30 天),
     *  开启缓存后重播/续播可直接命中, 弱网或 CDN 单连接限速时尤其明显. */
    private static volatile OkHttpClient MEDIA_CLIENT;

    public static OkHttpClient mediaClient(android.content.Context ctx) {
        if (MEDIA_CLIENT == null) {
            synchronized (OkHttpUtil.class) {
                if (MEDIA_CLIENT == null) {
                    java.io.File dir = new java.io.File(ctx.getApplicationContext().getCacheDir(),
                            "media_http");
                    okhttp3.Cache cache = new okhttp3.Cache(dir, 256L * 1024 * 1024);
                    MEDIA_CLIENT = CLIENT.newBuilder().cache(cache).build();
                }
            }
        }
        return MEDIA_CLIENT;
    }

    /** 同步 GET, 返回字符串; 失败抛 IOException */
    public static String get(String url) throws IOException {
        return get(url, null);
    }

    public static String get(String url, Map<String, String> headers) throws IOException {
        Request.Builder b = new Request.Builder().url(url).header("User-Agent", UA);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                b.header(e.getKey(), e.getValue());
            }
        }
        IOException lastErr = null;
        // 最多重试 2 次, 适配不稳定接口
        for (int attempt = 0; attempt < 2; attempt++) {
            android.util.Log.i("OkHttpUtil", "GET attempt=" + attempt + " url=" + url);
            try (Response resp = CLIENT.newCall(b.build()).execute()) {
                int code = resp.code();
                String ct = resp.header("Content-Type");
                long len = resp.body() != null ? resp.body().contentLength() : -1;
                android.util.Log.i("OkHttpUtil", "RESP code=" + code + " ct=" + ct + " len=" + len + " url=" + url);
                if (!resp.isSuccessful() || resp.body() == null) {
                    throw new IOException("http " + code + " for " + url);
                }
                return resp.body().string();
            } catch (IOException ioe) {
                android.util.Log.w("OkHttpUtil", "ERR attempt=" + attempt + " url=" + url + " : " + ioe);
                lastErr = ioe;
                if (attempt == 0) {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                }
            }
        }
        throw lastErr;
    }

    /** 下载二进制(jar 等) */
    public static byte[] getBytes(String url) throws IOException {
        IOException lastErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Request req = new Request.Builder().url(url).header("User-Agent", UA).build();
                try (Response resp = CLIENT.newCall(req).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        throw new IOException("http " + resp.code() + " for " + url);
                    }
                    return resp.body().bytes();
                }
            } catch (IOException ioe) {
                lastErr = ioe;
                if (attempt == 0) {
                    try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                }
            }
        }
        throw lastErr;
    }

    /**
     * GitHub raw 反代前缀.
     * 国内网络直连 raw.githubusercontent.com 经常被重置(实测模拟器上就是这样),
     * 接口配置与爬虫 jar 都在这个域名上, 失败时必须换反代重试, 否则整仓站点全部不可用.
     */
    private static final String[] GH_PROXIES = {
            "https://gh-proxy.com/",
            "https://ghfast.top/",
            "https://ghproxy.net/",
    };

    /** 是否 GitHub raw 地址(仅这类地址才值得走反代回退) */
    private static boolean isGithubRaw(String url) {
        return url != null && url.contains("raw.githubusercontent.com/");
    }

    /** 拉取文本, 直连失败时对 GitHub raw 地址尝试反代 */
    public static String getWithGithubFallback(String url) throws IOException {
        if (!isGithubRaw(url)) return get(url);
        // 直连 + 全部反代并行发起, 谁先成功用谁: 国内直连经常被重置,
        // 串行重试会白白等上几十秒, 并行能把等待压到最快一路的耗时
        String[] candidates = new String[GH_PROXIES.length + 1];
        candidates[0] = url;
        for (int i = 0; i < GH_PROXIES.length; i++) candidates[i + 1] = GH_PROXIES[i] + url;
        try {
            return getFirst(candidates, 20000);
        } catch (IOException e) {
            android.util.Log.w("OkHttpUtil", "github raw all failed: " + url + " : " + e);
            throw e;
        }
    }

    /** 多地址并行竞速: 返回第一个成功且响应体非空的文本 */
    private static String getFirst(String[] urls, long timeoutMs) throws IOException {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<String> ok =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<IOException> err =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(urls.length);
        final java.util.List<Call> calls = new java.util.ArrayList<>(urls.length);
        for (String u : urls) {
            Request req = new Request.Builder().url(u).header("User-Agent", UA).build();
            Call call = CLIENT.newCall(req);
            calls.add(call);
            call.enqueue(new Callback() {
                @Override
                public void onFailure(Call c, IOException e) {
                    err.set(e);
                    if (pending.decrementAndGet() == 0) latch.countDown();
                }

                @Override
                public void onResponse(Call c, Response response) {
                    String body = null;
                    try (Response r = response) {
                        if (!r.isSuccessful() || r.body() == null) {
                            throw new IOException("http " + r.code() + " for " + c.request().url());
                        }
                        body = r.body().string();
                    } catch (IOException e) {
                        err.set(e);
                    }
                    if (body != null && ok.compareAndSet(null, body)) {
                        latch.countDown();
                    } else if (pending.decrementAndGet() == 0) {
                        latch.countDown();
                    }
                }
            });
        }
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {}
        for (Call c : calls) {
            try { c.cancel(); } catch (Throwable ignored) {}
        }
        String result = ok.get();
        if (result != null) return result;
        IOException e = err.get();
        throw e != null ? e : new IOException("timeout for " + urls[0]);
    }

    /** 下载二进制, 直连失败时对 GitHub raw 地址尝试反代(爬虫 jar 用) */
    public static byte[] getBytesWithGithubFallback(String url) throws IOException {
        if (!isGithubRaw(url)) return getBytes(url);
        String[] candidates = new String[GH_PROXIES.length + 1];
        candidates[0] = url;
        for (int i = 0; i < GH_PROXIES.length; i++) candidates[i + 1] = GH_PROXIES[i] + url;
        try {
            return getBytesFirst(candidates, 30000);
        } catch (IOException e) {
            android.util.Log.w("OkHttpUtil", "github jar all failed: " + url + " : " + e);
            throw e;
        }
    }

    /** 多地址并行竞速: 返回第一个成功下载的字节 */
    private static byte[] getBytesFirst(String[] urls, long timeoutMs) throws IOException {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<byte[]> ok =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<IOException> err =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(urls.length);
        final java.util.List<Call> calls = new java.util.ArrayList<>(urls.length);
        for (String u : urls) {
            Request req = new Request.Builder().url(u).header("User-Agent", UA).build();
            Call call = CLIENT.newCall(req);
            calls.add(call);
            call.enqueue(new Callback() {
                @Override
                public void onFailure(Call c, IOException e) {
                    err.set(e);
                    if (pending.decrementAndGet() == 0) latch.countDown();
                }

                @Override
                public void onResponse(Call c, Response response) {
                    byte[] body = null;
                    try (Response r = response) {
                        if (!r.isSuccessful() || r.body() == null) {
                            throw new IOException("http " + r.code() + " for " + c.request().url());
                        }
                        body = r.body().bytes();
                    } catch (IOException e) {
                        err.set(e);
                    }
                    if (body != null && ok.compareAndSet(null, body)) {
                        latch.countDown();
                    } else if (pending.decrementAndGet() == 0) {
                        latch.countDown();
                    }
                }
            });
        }
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {}
        for (Call c : calls) {
            try { c.cancel(); } catch (Throwable ignored) {}
        }
        byte[] result = ok.get();
        if (result != null) return result;
        IOException e = err.get();
        throw e != null ? e : new IOException("timeout for " + urls[0]);
    }
}
