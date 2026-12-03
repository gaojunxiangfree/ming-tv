package com.seanming.player.util;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;

/**
 * 安全 DNS (对齐影视仓的 safeDns 能力):
 * 1. 优先走 DoH (DNS over HTTPS) 解析, 避免运营商 DNS 劫持/污染导致的域名解析失败;
 * 2. 优先返回 IPv4, 规避部分 CDN 在 IPv6 路由不通时连接超时的问题(模拟器常见);
 * 3. DoH 失败自动回退系统 DNS, 保证兼容性;
 * 4. 解析结果做内存缓存: OkHttp 每次新建连接都会调用 lookup, 没有缓存时
 *    首页几十张海报会为同一域名重复发起多次 DoH 查询, 白白多出多个 HTTPS 往返,
 *    这是"点开就卡一下"的主要来源.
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
                // 超时压到 3 秒: DoH 服务不可用时快速回退系统 DNS, 不能堵住建连
                OkHttpClient bootstrap = new OkHttpClient.Builder()
                        .dns(fallback)
                        .connectTimeout(3, TimeUnit.SECONDS)
                        .readTimeout(3, TimeUnit.SECONDS)
                        .callTimeout(4, TimeUnit.SECONDS)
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
        // 1. 依次尝试 DoH 服务器
        for (DnsOverHttps doh : dohList) {
            try {
                List<InetAddress> v4 = preferV4(doh.lookup(hostname));
                if (!v4.isEmpty()) {
                    cache.put(hostname, new CacheEntry(v4, now + TTL_MS));
                    return v4;
                }
            } catch (Throwable ignored) {}
        }
        // 2. DoH 全失败: 回退系统 DNS, 仍优先 IPv4
        try {
            List<InetAddress> sys = preferV4(fallback.lookup(hostname));
            if (!sys.isEmpty()) {
                cache.put(hostname, new CacheEntry(sys, now + TTL_MS));
                return sys;
            }
        } catch (UnknownHostException e) {
            cache.put(hostname, new CacheEntry(null, now + NEGATIVE_TTL_MS));
            throw e;
        }
        cache.put(hostname, new CacheEntry(null, now + NEGATIVE_TTL_MS));
        throw new UnknownHostException(hostname);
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
