package com.seanming.player.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.seanming.player.bean.Result;
import com.seanming.player.bean.Site;
import com.seanming.player.bean.Vod;
import com.seanming.player.bean.VodClass;
import com.seanming.player.util.OkHttpUtil;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 苹果cms 采集接口请求(type 0=xml, type 1=json).
 * 封装首页/分类/详情/搜索 API.
 */
public class CspApi {

    /** 首页并行请求用的小线程池: 分类、海报列表与首个分类预取互不依赖, 并行可省多个往返 */
    private static final java.util.concurrent.ExecutorService PARALLEL =
            java.util.concurrent.Executors.newFixedThreadPool(3);

    /** 接口响应短缓存: 反复进出首页/分类/详情时直接用上次 JSON, 免掉重复网络请求 */
    private static final long TTL_HOME = 5 * 60_000L;      // 首页 ac=list
    private static final long TTL_LIST = 3 * 60_000L;      // 分类列表 / 首页海报列表
    private static final long TTL_DETAIL = 10 * 60_000L;   // 详情
    private static final long TTL_SEARCH = 60_000L;        // 搜索
    private static final int CACHE_MAX = 60;
    private static final java.util.Map<String, Object[]> CACHE =
            new java.util.LinkedHashMap<String, Object[]>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Object[]> e) {
                    return size() > CACHE_MAX;
                }
            };
    /** 同一 URL 的在途请求: 首页预取与用户点击同时命中时只发一次网络请求 */
    private static final java.util.Map<String, java.util.concurrent.Future<String>> IN_FLIGHT =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 苹果CMS 接口统一用浏览器 UA 请求:
     * 实测光速/虎牙/金鹰等采集站会对 okhttp/3.15 直接返回 403(表现为"网络异常"),
     * 换成 Safari UA 后全部正常(见 2026-11 实测).
     */
    private static final java.util.Map<String, String> BROWSER_HEADERS = java.util.Collections.singletonMap(
            "User-Agent", com.seanming.player.ui.play.PlayUrlResolver.PLAYBACK_UA);

    private static String query(String url) {
        try { return OkHttpUtil.get(url, BROWSER_HEADERS); } catch (Exception e) { return null; }
    }

    /** 带短缓存的查询: 命中时直接返回上次响应, 省掉一次网络往返 */
    private static String queryCached(String url, long ttl) {
        long now = System.currentTimeMillis();
        synchronized (CACHE) {
            Object[] hit = CACHE.get(url);
            if (hit != null && now < (Long) hit[1]) {
                android.util.Log.i("CspApi", "cache hit: " + url);
                return (String) hit[0];
            }
        }
        // 在途去重: 同一 URL 已有请求在跑就等它, 避免"预取 + 用户点击"重复拉同一页
        boolean owner = false;
        java.util.concurrent.Future<String> running = IN_FLIGHT.get(url);
        if (running == null) {
            java.util.concurrent.FutureTask<String> task =
                    new java.util.concurrent.FutureTask<>(() -> query(url));
            running = IN_FLIGHT.putIfAbsent(url, task);
            if (running == null) {
                running = task;
                owner = true;
                task.run();
            }
        }
        String json;
        try {
            json = running.get(25, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            return null;
        } finally {
            if (owner) IN_FLIGHT.remove(url, running);
        }
        if (json != null) {
            synchronized (CACHE) {
                CACHE.put(url, new Object[]{json, System.currentTimeMillis() + ttl});
            }
        }
        return json;
    }

    /** 首页: class + vod list(带海报) */
    public static Result homeContent(Site site) {
        String base = site.getApi() + (site.getApi().endsWith("/") ? "" : "/");
        Result r = new Result();
        // 海报列表请求先在后台发起, 与下面的分类请求并行
        java.util.concurrent.Future<String> fList =
                PARALLEL.submit(() -> queryCached(base + "?ac=videolist&pg=1", TTL_LIST));
        // 1. ac=list 获取分类列表(class)
        String json = queryCached(base + "?ac=list", TTL_HOME);
        if (json == null) {
            fList.cancel(true);
            return Result.error("network error");
        }
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonArray clsArr = root.has("class") ? root.getAsJsonArray("class") : new JsonArray();
            for (JsonElement el : clsArr) {
                JsonObject o = el.getAsJsonObject();
                VodClass vc = new VodClass();
                vc.type_id = o.has("type_id") ? o.get("type_id").getAsString() : "";
                vc.type_name = o.has("type_name") ? o.get("type_name").getAsString() : "";
                vc.type_flag = o.has("type_flag") ? o.get("type_flag").getAsString() : "";
                if (!vc.type_name.isEmpty()) r.classes.add(vc);
            }
            // ac=list 的 list 作为兜底(部分源无 vod_pic)
            JsonArray listArr = root.has("list") ? root.getAsJsonArray("list") : new JsonArray();
            for (JsonElement el : listArr) {
                r.list.add(parseVod(el.getAsJsonObject()));
            }
            r.page = root.has("page") ? root.get("page").getAsInt() : 1;
            r.pagecount = root.has("pagecount") ? root.get("pagecount").getAsInt() : 1;
            r.total = root.has("total") ? root.get("total").getAsInt() : r.list.size();
        } catch (Exception e) {
            fList.cancel(true);
            return Result.error("parse: " + e.getMessage());
        }
        // 2. 取并行请求的带海报列表, 替换掉无海报的兜底列表.
        //    最多等 8 秒: 个别采集站列表接口很慢, 等太久会让首页一直转圈;
        //    超时就先用 ac=list 的兜底列表(有片名/备注, 只是海报为空), 不让用户干等
        String json2 = null;
        try {
            json2 = fList.get(8, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) {}
        if (json2 != null) {
            try {
                JsonObject root2 = JsonParser.parseString(json2).getAsJsonObject();
                JsonArray listArr2 = root2.has("list") ? root2.getAsJsonArray("list") : new JsonArray();
                if (listArr2.size() > 0) {
                    r.list.clear();
                    for (JsonElement el : listArr2) {
                        r.list.add(parseVod(el.getAsJsonObject()));
                    }
                    r.total = root2.has("total") ? root2.get("total").getAsInt() : r.list.size();
                }
            } catch (Exception ignored) {}
        }
        // 3. 预取首个分类第一页: 用户通常紧接着点第一个分类, 提前拉好即可秒开
        prefetchFirstCategory(base, r.classes);
        return r;
    }

    /** 后台预取首个分类(已缓存则直接命中缓存, 不产生额外请求) */
    private static void prefetchFirstCategory(String base, List<VodClass> classes) {
        if (classes == null || classes.isEmpty()) return;
        String tid = classes.get(0).type_id;
        if (tid == null || tid.isEmpty()) return;
        final String url = base + "?ac=videolist&t=" + tid + "&pg=1";
        try {
            PARALLEL.execute(() -> queryCached(url, TTL_LIST));
        } catch (Throwable ignored) {}
    }

    /** 首页推荐(用最近更新充数, 如需精确则改调用 homeContent) */
    public static Result homeVideoContent(Site site) {
        return homeContent(site);
    }

    /** 分类列表 */
    public static Result categoryContent(Site site, String tid, int pg) {
        StringBuilder sb = new StringBuilder();
        sb.append(site.getApi());
        if (!site.getApi().endsWith("/")) sb.append("/");
        // videolist 返回带 vod_pic 的列表, 供海报展示
        sb.append("?ac=videolist");
        if (tid != null && !tid.isEmpty()) sb.append("&t=").append(tid);
        sb.append("&pg=").append(pg);
        String json = queryCached(sb.toString(), TTL_LIST);
        if (json == null) return Result.error("network error");
        Result r = new Result();
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonArray listArr = root.has("list") ? root.getAsJsonArray("list") : new JsonArray();
            for (JsonElement el : listArr) {
                Vod v = parseVod(el.getAsJsonObject());
                r.list.add(v);
            }
            r.page = root.has("page") ? root.get("page").getAsInt() : pg;
            r.pagecount = root.has("pagecount") ? root.get("pagecount").getAsInt() : 1;
            r.total = root.has("total") ? root.get("total").getAsInt() : r.list.size();
        } catch (Exception e) {
            return Result.error("parse: " + e.getMessage());
        }
        return r;
    }

    /** 详情(支持批量, 只取首个) */
    public static Result detailContent(Site site, List<String> ids) {
        if (ids.isEmpty()) return Result.error("empty id");
        StringBuilder sb = new StringBuilder();
        sb.append(site.getApi());
        if (!site.getApi().endsWith("/")) sb.append("/");
        sb.append("?ac=detail");
        sb.append("&ids=").append(ids.get(0));
        String json = queryCached(sb.toString(), TTL_DETAIL);
        if (json == null) return Result.error("network error");
        Result r = new Result();
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonArray listArr = root.has("list") ? root.getAsJsonArray("list") : new JsonArray();
            for (JsonElement el : listArr) {
                Vod v = parseVod(el.getAsJsonObject());
                r.list.add(v);
            }
        } catch (Exception e) {
            return Result.error("parse: " + e.getMessage());
        }
        return r;
    }

    /** 搜索(关键词 wd 支持模糊匹配) */
    public static Result searchContent(Site site, String key, int pg) {
        StringBuilder sb = new StringBuilder();
        sb.append(site.getApi());
        if (!site.getApi().endsWith("/")) sb.append("/");
        sb.append("?ac=videolist");
        // 中文关键词需 URL 编码, 否则 URL 非法导致搜索失败
        try {
            sb.append("&wd=").append(URLEncoder.encode(key, "UTF-8"));
        } catch (Throwable ignored) {
            sb.append("&wd=").append(key);
        }
        sb.append("&pg=").append(pg);
        String json = queryCached(sb.toString(), TTL_SEARCH);
        if (json == null) return Result.error("network error");
        Result r = new Result();
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonArray listArr = root.has("list") ? root.getAsJsonArray("list") : new JsonArray();
            for (JsonElement el : listArr) {
                Vod v = parseVod(el.getAsJsonObject());
                r.list.add(v);
            }
            r.page = root.has("page") ? root.get("page").getAsInt() : pg;
            r.pagecount = root.has("pagecount") ? root.get("pagecount").getAsInt() : 1;
            r.total = root.has("total") ? root.get("total").getAsInt() : r.list.size();
        } catch (Exception e) {
            return Result.error("parse: " + e.getMessage());
        }
        return r;
    }

    private static Vod parseVod(JsonObject o) {
        Vod v = new Vod();
        v.vod_id = optStr(o, "vod_id");
        v.vod_name = optStr(o, "vod_name");
        v.vod_pic = optStr(o, "vod_pic");
        v.vod_remarks = optStr(o, "vod_remarks");
        v.vod_year = optStr(o, "vod_year");
        v.vod_area = optStr(o, "vod_area");
        v.vod_director = optStr(o, "vod_director");
        v.vod_actor = optStr(o, "vod_actor");
        v.vod_content = optStr(o, "vod_content");
        v.vod_play_from = optStr(o, "vod_play_from");
        v.vod_play_url = optStr(o, "vod_play_url");
        v.type_id = optStr(o, "type_id");
        v.type_name = optStr(o, "type_name");
        return v;
    }

    private static String optStr(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }
}
