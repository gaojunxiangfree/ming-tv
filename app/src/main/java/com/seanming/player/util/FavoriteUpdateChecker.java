package com.seanming.player.util;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.seanming.player.api.ApiConfig;
import com.seanming.player.bean.Result;
import com.seanming.player.bean.Site;
import com.seanming.player.bean.Vod;
import com.seanming.player.data.Favorite;
import com.seanming.player.spider.SpiderManager;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 收藏更新检测: 拉取每个收藏详情, 对比总集数判断是否有新集.
 * 结果存 SharedPreferences(记录收藏时的基线集数 / 最新集数), 列表据此显示"更新至第X集"角标.
 */
public class FavoriteUpdateChecker {

    private static final String K_BASE = "fav_base_";
    private static final String K_LATEST = "fav_latest_";
    private static final String K_LAST_CHECK = "fav_last_check";

    /** 自动检测间隔: 6 小时 */
    private static final long AUTO_CHECK_INTERVAL = 6 * 60 * 60 * 1000L;

    public interface Callback {
        void onProgress(int done, int total);
        void onDone(int updatedCount, int failedCount);
    }

    /** 剧集总数: 取所有线路里集数最多的一条 */
    public static int countEpisodes(Vod vod) {
        if (vod == null || vod.playFlags == null) return 0;
        int max = 0;
        for (List<Vod.Episode> eps : vod.playFlags.values()) {
            if (eps != null) max = Math.max(max, eps.size());
        }
        return max;
    }

    /** 收藏时记录基线集数(已有则不动, 避免把之后的更新覆盖掉) */
    public static void recordBaseline(String favId, int count) {
        if (favId == null || count <= 0) return;
        if (getBase(favId) <= 0) {
            PrefUtils.put(K_BASE + favId, String.valueOf(count));
            PrefUtils.put(K_LATEST + favId, String.valueOf(count));
        }
    }

    public static int getBase(String favId) {
        return parseInt(PrefUtils.get(K_BASE + favId, "0"));
    }

    public static int getLatest(String favId) {
        int latest = parseInt(PrefUtils.get(K_LATEST + favId, "0"));
        return latest > 0 ? latest : getBase(favId);
    }

    /** 最新集数大于基线: 有更新 */
    public static boolean hasUpdate(String favId) {
        int base = getBase(favId);
        int latest = getLatest(favId);
        return base > 0 && latest > base;
    }

    public static long lastCheckTime() {
        return parseLong(PrefUtils.get(K_LAST_CHECK, "0"));
    }

    public static boolean shouldAutoCheck() {
        return System.currentTimeMillis() - lastCheckTime() > AUTO_CHECK_INTERVAL;
    }

    /**
     * 批量检测收藏更新(后台线程, 最多 3 并发).
     * 老收藏首次检测只记录基线不标更新; 之后集数变多才标"更新至第X集".
     */
    public static void checkAll(final List<Favorite> favorites, final Callback cb) {
        if (favorites == null || favorites.isEmpty()) {
            if (cb != null) cb.onDone(0, 0);
            return;
        }
        final Handler main = new Handler(Looper.getMainLooper());
        final int total = favorites.size();
        final AtomicInteger done = new AtomicInteger(0);
        final AtomicInteger updated = new AtomicInteger(0);
        final AtomicInteger failed = new AtomicInteger(0);
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(3, total));
        for (final Favorite f : favorites) {
            pool.execute(() -> {
                try {
                    Site site = null;
                    for (Site s : ApiConfig.get().getSites()) {
                        if (s.getKey().equals(f.siteKey)) { site = s; break; }
                    }
                    if (site != null) {
                        Result r = SpiderManager.detailContent(site, java.util.Collections.singletonList(f.vodId));
                        Vod v = (r != null && r.list != null && !r.list.isEmpty()) ? r.list.get(0) : null;
                        int count = countEpisodes(v);
                        if (count > 0) {
                            int base = getBase(f.id);
                            if (base <= 0) {
                                // 老收藏首次检测: 只记录基线
                                recordBaseline(f.id, count);
                            } else {
                                PrefUtils.put(K_LATEST + f.id, String.valueOf(count));
                                if (count > base) updated.incrementAndGet();
                            }
                        } else {
                            failed.incrementAndGet();
                        }
                    } else {
                        failed.incrementAndGet();
                    }
                } catch (Throwable t) {
                    failed.incrementAndGet();
                }
                final int d = done.incrementAndGet();
                main.post(() -> {
                    if (cb != null) cb.onProgress(d, total);
                    if (d >= total) {
                        PrefUtils.put(K_LAST_CHECK, String.valueOf(System.currentTimeMillis()));
                        if (cb != null) cb.onDone(updated.get(), failed.get());
                    }
                });
            });
        }
        pool.shutdown();
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s); } catch (Throwable t) { return 0; }
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (Throwable t) { return 0; }
    }
}
