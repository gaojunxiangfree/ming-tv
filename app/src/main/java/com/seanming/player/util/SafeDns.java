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
 * 表现为"打开任何源都要先卡几秒". 现在系统 DNS 走快路径,
 * DoH 延迟 250ms 才发起(系统 DNS 已返回就取消, 不发请求), 两者都不拖慢首屏.
 */
public class SafeDns implements Dns {

    /** DoH 解析服务器(与影视仓一致: 腾讯 DNSPod / 阿里) */
    private static final String[] DOH_URLS = {
            "https://doh.pub/dns-query",
            "https://dns.alidns.com/dns-query",
    };

    /** 正缓存 10 分钟: 足够覆盖一次浏览会话, 又不至于绑死已迁移的 CDN 地址 */
    private static final long TTL_MS = 10 * 60_000L;
    /** 负缓存 1 分钟: 域名确实不存在时快速失败, 但不会把临时故障记住太久 */
    private static final long NEGATIVE_TTL_MS = 60_000L;
    private static final int MAX_ENTRIES = 256;

    /** DoH 让位时间: 系统 DNS 在此时限内返回就不发 DoH 请求, 避免无谓的额外流量 */
    private static final long DOH_HEAD_START_MS = 250L;
    /** DoH 单台服务器的整体超时 */
    private static final long DOH_CALL_TIMEOUT_MS = 2500L;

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
        // DoH 只作备份: 先挂起一个延迟任务, 系统 DNS 正常返回时立即取消(不会发出请求)
        Future<List<InetAddress>> dohFuture = null;
        try {
            dohFuture = dohExecutor.submit(() -> dohLookup(hostname));
        } catch (Throwable ignored) {}

        // 1. 系统 DNS 快路径
        try {
            List<InetAddress> sys = preferV4(fallback.lookup(hostname));
            if (!sys.isEmpty()) {
                cache.put(hostname, new CacheEntry(sys, now + TTL_MS));
                if (dohFuture != null) dohFuture.cancel(true);
                return sys;
            }
        } catch (UnknownHostException ignored) {
            // 系统解析失败或被劫持成空结果: 继续等 DoH
        }

        // 2. 系统 DNS 不可用: 用 DoH 结果
        if (dohFuture != null) {
            try {
                List<InetAddress> doh = dohFuture.get(DOH_CALL_TIMEOUT_MS * 2, TimeUnit.MILLISECONDS);
                if (doh != null && !doh.isEmpty()) {
                    cache.put(hostname, new CacheEntry(doh, now + TTL_MS));
                    return doh;
                }
            } catch (Throwable ignored) {
            } finally {
                dohFuture.cancel(true);
            }
        }
        cache.put(hostname, new CacheEntry(null, now + NEGATIVE_TTL_MS));
        throw new UnknownHostException(hostname);
    }

    /** 后台 DoH 解析: 先等一小段时间给系统 DNS 让位, 再依次尝试各 DoH 服务器 */
    private List<InetAddress> dohLookup(String hostname) {
        try {
            Thread.sleep(DOH_HEAD_START_MS);
        } catch (InterruptedException e) {
            return Collections.emptyList();
        }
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
