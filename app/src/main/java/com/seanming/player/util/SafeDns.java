package com.seanming.player.util;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;

/**
 * 安全 DNS (对齐影视仓的 safeDns 能力):
 * 1. 系统 DNS 为主: 命中系统解析器缓存时只有几毫秒, 不额外增加任何握手开销;
 * 2. DoH (DNS over HTTPS) 作为备份并行准备: 部分运营商 DNS 被劫持/污染,
 *    或系统解析器不可用时, 用 DoH 拿到真实地址;
 * 3. 优先返回 IPv4, 规避部分 CDN 在 IPv6 路由不通时连接超时的问题;
 * 4. 解析结果做内存缓存: OkHttp 每次新建连接都会调用 lookup, 没有缓存时
 *    首页几十张海报会为同一域名重复解析, 白白多出多个往返.
 *
 * 重要: 早期版本"先 DoH 再系统 DNS", 当 DoH 被运营商阻断时,
 * 每个新域名都要先等满 3 秒连接超时(两台 DoH 服务器就是 6 秒)才回退,
 * 表现为"打开任何源都要先卡几秒". 现在系统 DNS 与 DoH 并行取结果,
 * DoH 最多等 0.7 秒, 然后把可信结果排在前面合并返回.
 */
public class SafeDns implements Dns {

    /** DoH 解析服务器(与影视仓一致: 腾讯 DNSPod / 阿里) */
    private static final String[] DOH_URLS = {
            "https://doh.pub/dns-query",
            "https://dns.alidns.com/dns-query",
    };

    /**
     * JSON DNS 兜底(直接用 IP, 不依赖任何域名解析):
     * 影视类域名经常被运营商 DNS 劫持/不解析, 而 DoH 服务器的域名本身也可能解析失败,
     * 这时用"IP + /resolve"接口拿真实地址, 保证饭太硬这类源能打开.
     */
    private static final String[] JSON_DNS_URLS = {
            "https://223.5.5.5/resolve?type=A&name=",
            "https://1.12.12.12/resolve?type=A&name=",
    };

    /** 正缓存 10 分钟: 足够覆盖一次浏览会话, 又不至于绑死已迁移的 CDN 地址 */
    private static final long TTL_MS = 10 * 60_000L;
    /** 负缓存 1 分钟: 域名确实不存在时快速失败, 但不会把临时故障记住太久 */
    private static final long NEGATIVE_TTL_MS = 60_000L;
    private static final int MAX_ENTRIES = 256;

    /** DoH 单台服务器的整体超时 */
    private static final long DOH_CALL_TIMEOUT_MS = 2500L;
    /** 等待 DoH 结果的预算: 超出就直接用系统 DNS 结果, 不拖慢首屏 */
    private static final long DOH_WAIT_MS = 700L;

    private static final class CacheEntry {
        /** null 表示解析失败(负缓存) */
        final List<InetAddress> addrs;
        final long expireAt;

        CacheEntry(List<InetAddress> addrs, long expireAt) {
            this.addrs = addrs;
            this.expireAt = expireAt;
        }

        boolean valid(long now) { return now < expireAt; }
    }

    private final List<DnsOverHttps> dohList = new ArrayList<>();
    private final Dns fallback = Dns.SYSTEM;
    private final ExecutorService dohExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "safe-doh");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, CacheEntry> cache = Collections.synchronizedMap(
            new LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                    return size() > MAX_ENTRIES;
                }
            });

    public SafeDns() {
        for (String url : DOH_URLS) {
            try {
                // bootstrap 客户端用系统 DNS 解析 DoH 服务器自身域名, 避免递归依赖
                OkHttpClient bootstrap = new OkHttpClient.Builder()
                        .dns(fallback)
                        .connectTimeout(2, TimeUnit.SECONDS)
                        .readTimeout(2, TimeUnit.SECONDS)
                        .callTimeout(DOH_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .build();
                dohList.add(new DnsOverHttps.Builder()
                        .client(bootstrap)
                        .url(HttpUrl.get(url))
                        .build());
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        if (hostname == null) throw new UnknownHostException("null hostname");
        long now = System.currentTimeMillis();
        CacheEntry cached = cache.get(hostname);
        if (cached != null && cached.valid(now)) {
            if (cached.addrs == null) throw new UnknownHostException(hostname);
            return cached.addrs;
        }
        // 两路并行: 系统 DNS 快但可能被运营商污染, DoH 慢但结果可信
        Future<List<InetAddress>> dohFuture = null;
        try {
            dohFuture = dohExecutor.submit(() -> dohLookup(hostname));
        } catch (Throwable ignored) {}

        List<InetAddress> sys = null;
        try {
            List<InetAddress> v = preferV4(fallback.lookup(hostname));
            if (!v.isEmpty()) sys = v;
        } catch (UnknownHostException ignored) {
        }

        List<InetAddress> doh = null;
        if (dohFuture != null) {
            try {
                // 系统 DNS 已经失败时多等一会儿 DoH: 否则慢网络下刚发起就被放弃,
                // 表现就是"饭太硬这类被墙/被劫持的域名直接打不开"
                long wait = sys == null ? 2500L : DOH_WAIT_MS;
                List<InetAddress> v = dohFuture.get(wait, TimeUnit.MILLISECONDS);
                if (v != null && !v.isEmpty()) doh = v;
            } catch (Throwable ignored) {
                // 超时/失败: 不等了, 用系统结果; DoH 任务留它跑完不阻塞调用
            }
        }

        // 合并结果, DoH 在前.
        // 依据: 网络运营商对影视域名普遍做 DNS 劫持, 系统 DNS 常返回 104.244.x / 128.242.x
        // 这类完全无关的 IP(实测 360zy.com 被指向 222.167.34.24, 只有 18KB/s,
        // 而 DoH 给出的真实地址有 355KB/s). 把可信结果排在前面, 播放器直接连对地址;
        // 万一 DoH 结果不可达, OkHttp 会按序自动换下一个候选 IP, 系统结果兜底.
        List<InetAddress> merged = new ArrayList<>();
        if (doh != null) merged.addAll(doh);
        if (sys != null) {
            for (InetAddress a : sys) if (!merged.contains(a)) merged.add(a);
        }
        if (!merged.isEmpty()) {
            cache.put(hostname, new CacheEntry(merged, now + TTL_MS));
            return merged;
        }
        // 系统 DNS 与 DoH 都没结果: 用 IP 直连的 JSON DNS 兜底(不依赖域名解析)
        List<InetAddress> json = jsonDnsLookup(hostname);
        if (!json.isEmpty()) {
            cache.put(hostname, new CacheEntry(json, now + TTL_MS));
            return json;
        }
        cache.put(hostname, new CacheEntry(null, now + NEGATIVE_TTL_MS));
        throw new UnknownHostException(hostname);
    }

    /** JSON DNS 兜底: 直接请求 DNS 服务器的 IP 接口, 解析失败/被劫持时也能拿到真实地址 */
    private List<InetAddress> jsonDnsLookup(String hostname) {
        for (String base : JSON_DNS_URLS) {
            try {
                okhttp3.Request req = new okhttp3.Request.Builder()
                        .url(base + java.net.URLEncoder.encode(hostname, "UTF-8"))
                        .header("User-Agent", OkHttpUtil.UA)
                        .build();
                try (okhttp3.Response resp = jsonClient().newCall(req).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) continue;
                    String body = resp.body().string();
                    com.google.gson.JsonObject obj =
                            com.google.gson.JsonParser.parseString(body).getAsJsonObject();
                    if (!obj.has("Answer")) continue;
                    List<InetAddress> addrs = new ArrayList<>();
                    for (com.google.gson.JsonElement e : obj.getAsJsonArray("Answer")) {
                        com.google.gson.JsonObject a = e.getAsJsonObject();
                        if (a.has("type") && a.get("type").getAsInt() != 1) continue;
                        String ip = a.has("data") ? a.get("data").getAsString() : null;
                        if (ip == null) continue;
                        try {
                            addrs.add(InetAddress.getByName(ip));
                        } catch (Throwable ignored) {}
                    }
                    List<InetAddress> v4 = preferV4(addrs);
                    if (!v4.isEmpty()) {
                        android.util.Log.i("SafeDns", "JSON DNS 解析成功: " + hostname + " -> " + v4);
                        return v4;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return Collections.emptyList();
    }

    /** JSON DNS 专用客户端: 目标是 IP 直连, 不能再走 SafeDns(会递归) */
    private static volatile OkHttpClient jsonClient;

    private static OkHttpClient jsonClient() {
        if (jsonClient == null) {
            synchronized (SafeDns.class) {
                if (jsonClient == null) {
                    jsonClient = new OkHttpClient.Builder()
                            .connectTimeout(2, TimeUnit.SECONDS)
                            .readTimeout(2, TimeUnit.SECONDS)
                            .build();
                }
            }
        }
        return jsonClient;
    }

    /** 后台 DoH 解析: 依次尝试各 DoH 服务器 */
    private List<InetAddress> dohLookup(String hostname) {
        for (DnsOverHttps doh : dohList) {
            if (Thread.currentThread().isInterrupted()) return Collections.emptyList();
            try {
                List<InetAddress> v4 = preferV4(doh.lookup(hostname));
                if (!v4.isEmpty()) return v4;
            } catch (Throwable ignored) {}
        }
        return Collections.emptyList();
    }

    /** 优先返回 IPv4 地址; 若域名只有 IPv6 则原样返回, 避免破坏 IPv6-only 域名 */
    private List<InetAddress> preferV4(List<InetAddress> addrs) {
        List<InetAddress> v4 = new ArrayList<>();
        for (InetAddress a : addrs) {
            if (a instanceof Inet4Address) v4.add(a);
        }
        return v4.isEmpty() ? addrs : v4;
    }
}
