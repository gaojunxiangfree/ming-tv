package com.seanming.player.api;

import android.content.Context;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.seanming.player.bean.LiveChannel;
import com.seanming.player.bean.LiveChannelGroup;
import com.seanming.player.bean.Parse;
import com.seanming.player.bean.Site;
import com.seanming.player.spider.SpiderManager;
import com.seanming.player.util.OkHttpUtil;
import com.seanming.player.util.PrefUtils;
import com.seanming.player.util.ThreadUtils;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 接口配置中心: 加载/解析 TVBox 格式接口 JSON, 管理站点列表与直播源.
 */
public class ApiConfig {

    private static final ApiConfig INSTANCE = new ApiConfig();
    public static ApiConfig get() { return INSTANCE; }

    private final Gson gson = new Gson();
    private final List<Site> sites = new ArrayList<>();
    private final List<LiveChannelGroup> liveGroups = new ArrayList<>();
    /** 直播源声明中的 EPG 地址(x-tvg-url) */
    private final List<String> liveEpgUrls = new ArrayList<>();
    /** 当前接口自带的直播地址(仅"跟随接口自带直播源"开启时参与解析) */
    private final List<String> apiLiveUrls = new ArrayList<>();
    private final Map<String, String> apiLiveHeaders = new LinkedHashMap<>();
    /** 独立直播源列表(与接口源解耦, 设置页可增删) */
    private List<String> liveSources;
    /** 直播源变更后置位, 直播页 onResume 时据此重建列表 */
    private volatile boolean liveReloadPending;
    private final List<Parse> parses = new ArrayList<>();
    private final Map<String, String> globalHeaders = new LinkedHashMap<>();
    private String apiUrl = "";
    private boolean loaded;

    /** 饭太硬接口源(图片伪装配置, 必须用 okhttp UA 请求) */
    public static final String FANTAIYING_API_URL = "http://www.xn--sss604efuw.cc/tv";

    /** 默认接口源: 饭太硬(49 个 jar 站点, 首页/播放均实测可用).
     *  加载失败时 loadWithFallback 会自动回退到内置聚合源, 保证开屏不为空. */
    public static final String DEFAULT_API_URL = FANTAIYING_API_URL;

    /**
     * iOS 版内置搜索源(assets://ios_config.json): 与 iOS 版 SourceRegistry 一致的 12 个苹果CMS 采集源,
     * type=1 走 CspApi 全链路(首页/分类/详情/搜索), 与 iOS CmsClient 协议完全一致.
     * 通过"接口源"多源列表切换, 与饭太硬等接口源并列, 不影响既有任何功能.
     */
    public static final String IOS_API_URL = "assets://ios_config.json";

    /**
     * 已失效的内置源 -> 可用地址(null 表示直接移除).
     * 内置源站点迁移后, 老用户升级会自动替换, 不需要手动删源/重加.
     */
    private static final String[][] DEAD_SOURCE_REPLACEMENTS = {
            // 1.2.20: 接口源只保留 饭太硬(.cc)/影视仓, 其余旧 TVBox 源全部下架
            {"http://www.xn--sss604efuw.net/tv", null},
            {"http://www.xn--sss604efuw.net", null},
            {"http://www.xn--sss604efuw.art/tv", null},
            {"http://www.xn--sss604efuw.art", null},
            {"https://cdn09022024.gitlink.org.cn/api/v1/repos/xxooo/in/raw/in.bmp", null},
            {"https://raw.githubusercontent.com/gaotianliuyun/gao/master/0826.json", null},
            {"https://jijietvbox.lol/jieTVbox/jieluntan.json", null},
            {"https://9280.kstore.vip/aiwex.json", null},
            {"https://9280.kstore.space/aiwex.json", null},
            {"https://9280.kstore.vip/newwex.json", null},
            {"https://9280.kstore.vip/wex.json", null},
            // 菜妮丝: 原地址已变成 App 下载页, 无可用接口, 直接移除
            {"https://tv.xn--yhqu5zs87a.top", null},
            {"https://tv.菜妮丝.top", null},
            // 肥猫: 返回的是加密二进制(base64 后非 JSON), 本应用无法解析, 直接移除
            {"http://xn--z7x900a.net/tv", null},
            {"http://xn--z7x900a.net", null},
    };

    /** 内置源列表版本: 地址有迁移时 +1, 用于给老用户做一次失效地址替换 */
    private static final int BUILTIN_SOURCE_VERSION = 6;
    private static final String K_BUILTIN_SOURCE_VERSION = "builtin_source_version";

    /** 死链替换: 返回替换后的地址, null 表示该源已废弃需移除, 原样返回表示无需处理 */
    private static String replaceDeadSource(String url) {
        if (url == null) return null;
        for (String[] pair : DEAD_SOURCE_REPLACEMENTS) {
            if (pair[0].equalsIgnoreCase(url.trim())) return pair[1];
        }
        return url;
    }


    /**
     * 内置可切换接口源: 首次启动预置到多源列表, 设置页可点击切换 / 长按删除.
     * 1.2.20: 按用户要求只保留 内置聚合源 + 实测可用的 TVBox 源, 其余 TVBox 源(集结/gao 等)全部下架:
     *  - 饭太硬 http://www.xn--sss604efuw.cc/tv: 图片伪装配置(JPEG + base64, 见 normalizeConfig),
     *    实测 0.7s 拿到 49 个 jar 站点(展示 44 个), 首页 0.3s 出内容, 播放 1080p 正常.
     *    注意必须用 okhttp UA, 浏览器 UA 会被换成防爬 HTML.
     *  - 影视仓 http://tvbox.xn--4kq62z5rby2qupq9ub.top/: 明文 JSON, 实测 0.4s, 97 个站点(展示 89 个),
     *    spider jar 1.07MB 秒下, 播放 1080p 正常.
     * 未内置(实测不可用):
     *  - fty.xxooo.cf: 域名 NXDOMAIN, 任何 DNS 都解析不到;
     *  - cdn.qiaoji8.com: CNAME 指向的七牛域名没有 A 记录, 主站只返回建站 HTML;
     *  - yoursmile66/TVBox 的 XC.json: 加密配置本身已支持(见 decryptHexConfig), 但其 Yoursmile.jar
     *    在第三方播放器里会主动 System.exit(进程直接被杀, 实测两次), 不能作为内置源.
     */
    private static final String[] BUILTIN_SOURCES = {
            FANTAIYING_API_URL,                                            // 饭太硬(默认源, 图片伪装配置, 49 个 jar 站点)
            IOS_API_URL,                                                   // 内置聚合源(10 个实测可用的 CMS 直连源)
            "http://tvbox.xn--4kq62z5rby2qupq9ub.top/",                     // 影视仓(明文 JSON, 89 个 jar 站点)
    };

    /**
     * 预置直播源(首次启动写入"直播源"列表): 均为实测可用的公开源, 与接口源解耦.
     * 2026-10 实测: 综合直播/aptv/iptv-org 为央视/卫视电视直播(综合直播带EPG);
     * 虎牙/斗鱼一起看 为简片系(sub.ottiptv.cc, 走 jsdelivr 分发, 稳定性好)的互动直播间.
     */
    /**
     * 内置央视频道源(assets 内置文本, 不依赖任何外部站点).
     * 公开直播列表里的央视地址大量失效(aptv/live.264788 等实测 404/403),
     * 这里直接内置实测可播的 IPTV 直连节点, 每个频道带 3 条线路,
     * 播放失败时直播页会自动换下一条线路.
     */
    public static final String CCTV_LIVE_ASSET = "assets://live_cctv.txt";

    private static final String[] PRESET_LIVE_SOURCES = {
            CCTV_LIVE_ASSET,                                                        // 内置央视频道(直连节点, 每频道3条线路自动回退)
            "http://193.123.86.190:14888/TV/iptv.php",                              // 饭太硬·综合直播(222频道, 央视/卫视, 带EPG)
            "https://raw.githubusercontent.com/Kimentanm/aptv/master/m3u/iptv.m3u", // aptv(120频道, 含央视/卫视)
            "https://iptv-org.github.io/iptv/countries/cn.m3u",                     // iptv-org 国内源(145频道)
            "https://sub.ottiptv.cc/huyayqk.m3u",                                   // 简片系·虎牙一起看(1093路, 直播互动)
            "https://sub.ottiptv.cc/douyuyqk.m3u",                                  // 简片系·斗鱼一起看(941路, 直播互动)
            "https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.m3u",   // vbskycn(630频道, 央视/卫视/地方)
            "https://raw.githubusercontent.com/wwb521/live/main/tv.m3u",            // wwb521(280频道, 含港澳台)
            "https://mgtv.ottiptv.cc/mglist.m3u",                                   // 歌手/芒果直播(197路, 实测 1.8s)
            "https://sub.ottiptv.cc/bililive.m3u",                                  // B站直播(1311路, 实测 2.7s)
    };

    /** 1.2.11 新增的直播源: 老用户升级后补一次(删除过的不再复活) */
    private static final String[] EXTRA_LIVE_SOURCES = {
            "https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.m3u",
            "https://raw.githubusercontent.com/wwb521/live/main/tv.m3u",
    };

    /** 1.2.14 新增的内置央视源: 老用户升级后补一次(删除过的不再复活) */
    private static final String[] EXTRA_LIVE_SOURCES_1214 = {
            CCTV_LIVE_ASSET,
    };

    /** 1.2.15 新增的直播源(歌手/芒果、B站直播): 老用户升级后补一次 */
    private static final String[] EXTRA_LIVE_SOURCES_1215 = {
            "https://mgtv.ottiptv.cc/mglist.m3u",
            "https://sub.ottiptv.cc/bililive.m3u",
    };

    /** 兜底直播源: 配置的直播源全部解析失败时才启用, 保证直播页不为空 */
    private static final String[] FALLBACK_LIVE_URLS = {
            "https://raw.githubusercontent.com/YanG-1989/m3u/main/Gather.m3u",
            "https://nos.netease.com/ysf/3d75a78a0fc7ede372c03598d6d10367.m3u",
    };

    /** 伪装接口里的 base64 配置片段(取最长的一段解码) */
    private static final java.util.regex.Pattern B64_PATTERN =
            java.util.regex.Pattern.compile("[A-Za-z0-9+/]{512,}={0,2}");

    /** 去掉 UTF-8 BOM 与 JS 风格注释行, 便于判断是否已是 JSON */
    private static String stripComments(String s) {
        if (s == null) return "";
        String t = s;
        if (t.startsWith("\ufeff")) t = t.substring(1);
        return t.replaceAll("(?m)^\\s*//.*$", "").trim();
    }

    /**
     * 接口内容归一化:
     * 部分接口把整段配置 base64 后拼在图片末尾伪装成 .bmp/.jpg
     * (如 饭太硬 http://www.饭太硬.cc/tv 返回 JPEG + base64), 直接当 JSON 解析会失败.
     * 这里先判断是否已是 JSON, 否则取出最长的 base64 片段解码后再交给 Gson.
     */
    private static String normalizeConfig(String body) {
        if (body == null) return "";
        String trimmed = body.trim();
        String stripped = stripComments(trimmed);
        if (stripped.startsWith("{")) return stripped;
        String decrypted = decryptHexConfig(trimmed);
        if (decrypted != null) return decrypted;
        java.util.regex.Matcher m = B64_PATTERN.matcher(body);
        String best = null;
        while (m.find()) {
            if (best == null || m.group().length() > best.length()) best = m.group();
        }
        if (best != null) {
            try {
                byte[] dec = android.util.Base64.decode(best, android.util.Base64.DEFAULT);
                String json = new String(dec, java.nio.charset.StandardCharsets.UTF_8).trim();
                String jsonStripped = stripComments(json);
                if (jsonStripped.startsWith("{")) {
                    android.util.Log.i("ApiConfig", "unwrapped image+base64 config, b64len=" + best.length());
                    // 必须返回去注释后的内容: 部分配置里夹着 // 注释行, Gson 会直接解析失败
                    return jsonStripped;
                }
            } catch (Throwable ignored) {}
        }
        return stripped;
    }

    /**
     * 十六进制 + AES-128-CBC 加密配置(如 yoursmile66/TVBox 的 XC.json)解密.
     *
     * 文件本身是一整串 hex, 解码成文本后结构为:
     *   "$#&lt;密钥&gt;#$" + 若干字节 + 密文 + "." + 13 位时间戳
     * 规则(与各 TVBox 分支一致):
     *   密钥 = "$#" 与 "#$" 之间的文本, 不足 16 位用 '0' 补齐;
     *   IV   = 整个解码文本最后 13 个字符, 不足 16 位用 '0' 补齐;
     *   密文 = hex 文本从 "2324" 之后开始, 到末尾往前 26 个字符为止(即去掉尾部时间戳等元数据).
     * 解析失败返回 null, 交给后续的 base64/明文逻辑处理.
     */
    private static String decryptHexConfig(String content) {
        if (content == null || !content.startsWith("2423")) return null;
        try {
            int marker = content.indexOf("2324");
            if (marker < 0 || content.length() < 64) return null;
            String hexCipher = content.substring(marker + 4, content.length() - 26);
            if (hexCipher.isEmpty() || hexCipher.length() % 32 != 0) return null;
            String text = new String(hexToBytes(content.substring(0, content.length() / 2 * 2)),
                    java.nio.charset.StandardCharsets.UTF_8).toLowerCase();
            int keyStart = text.indexOf("$#");
            int keyEnd = text.indexOf("#$");
            if (keyStart < 0 || keyEnd <= keyStart) return null;
            String key = padTo16(text.substring(keyStart + 2, keyEnd));
            String iv = padTo16(text.substring(Math.max(0, text.length() - 13)));
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                    new javax.crypto.spec.SecretKeySpec(
                            key.getBytes(java.nio.charset.StandardCharsets.UTF_8), "AES"),
                    new javax.crypto.spec.IvParameterSpec(
                            iv.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            String json = new String(cipher.doFinal(hexToBytes(hexCipher)),
                    java.nio.charset.StandardCharsets.UTF_8);
            String jsonStripped = stripComments(json.trim());
            if (jsonStripped.startsWith("{")) {
                android.util.Log.i("ApiConfig", "decrypted hex+aes config, len=" + jsonStripped.length());
                return jsonStripped;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 补齐到 16 字节(不足补 '0'), 供 AES 密钥/IV 使用 */
    private static String padTo16(String s) {
        String v = s == null ? "" : s.trim();
        if (v.length() >= 16) return v.substring(0, 16);
        StringBuilder sb = new StringBuilder(v);
        while (sb.length() < 16) sb.append('0');
        return sb.toString();
    }

    /** hex 字符串转字节数组(长度按偶数截断) */
    private static byte[] hexToBytes(String hex) {
        int n = hex.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /** 全局 spider jar 地址(可为 ;md5; 格式), 供 type=3 站点共用 */
    private String globalSpider = "";

    /** 顶层 wallpaper 字段, 供开屏/背景使用 */
    private String wallpaper = "";

    public String getGlobalSpider() { return globalSpider; }

    /** 后台预热当前接口的 spider jar(只对 jar 类接口有效; 失败静默, 不影响使用) */
    private void preloadSpiderAsync() {
        final String jar = globalSpider;
        if (jar == null || jar.isEmpty() || appCtx == null) return;
        new Thread(() -> {
            try {
                com.seanming.player.spider.SpiderLoader.preload(appCtx, jar);
            } catch (Throwable ignored) {}
        }, "spider-preload").start();
    }
    public String getWallpaper() { return wallpaper; }
    public List<Parse> getParses() { return parses; }
    public Map<String, String> getGlobalHeaders() { return globalHeaders; }

    /** 当前接口地址 */
    public String getApiUrl() { return apiUrl; }
    public boolean isLoaded() { return loaded; }

    /** 站点列表(已过滤可切换) */
    public List<Site> getSites() { return sites; }

    /** 当前首页站点 */
    public Site getHomeSite() {
        String key = PrefUtils.get(PrefUtils.K_HOME_SITE, "");
        for (Site s : sites) {
            if (s.getKey().equals(key)) return s;
        }
        return sites.isEmpty() ? null : sites.get(0);
    }

    public void setHomeSite(String key) {
        PrefUtils.put(PrefUtils.K_HOME_SITE, key);
    }

    public List<LiveChannelGroup> getLiveGroups() { return liveGroups; }

    public List<String> getLiveEpgUrls() { return liveEpgUrls; }

    // ================= 直播源(与接口源分开配置) =================

    /** 独立直播源列表(设置页可增删; 首次启动预置内置直播源) */
    public List<String> getLiveSources() {
        if (liveSources == null) {
            liveSources = new ArrayList<>();
            try {
                String saved = PrefUtils.get(PrefUtils.K_LIVE_SOURCES, "");
                if (saved != null && !saved.isEmpty()) {
                    JsonArray arr = JsonParser.parseString(saved).getAsJsonArray();
                    for (JsonElement e : arr) {
                        String u = e.getAsString();
                        if (u != null && !u.isEmpty() && !liveSources.contains(u)) liveSources.add(u);
                    }
                }
            } catch (Throwable ignored) {}
            // 内置直播源一次性并入(之后用户长按删除不再复活)
            if (!PrefUtils.getBool(PrefUtils.K_LIVE_SOURCES_SEEDED, false)) {
                for (String u : PRESET_LIVE_SOURCES) {
                    if (!liveSources.contains(u)) liveSources.add(u);
                }
                PrefUtils.putBool(PrefUtils.K_LIVE_SOURCES_SEEDED, true);
                persistLiveSources();
            }
            // 新增的直播源对老用户补一次(已在列表中的不会重复添加)
            if (!PrefUtils.getBool(PrefUtils.K_LIVE_EXTRA_SEEDED, false)) {
                for (String u : EXTRA_LIVE_SOURCES) {
                    if (!liveSources.contains(u)) liveSources.add(u);
                }
                PrefUtils.putBool(PrefUtils.K_LIVE_EXTRA_SEEDED, true);
                persistLiveSources();
            }
            // 内置央视源对老用户补一次: 插到最前面, 直播页第一个分组就是央视
            if (!PrefUtils.getBool(PrefUtils.K_LIVE_CCTV_SEEDED, false)) {
                for (int i = EXTRA_LIVE_SOURCES_1214.length - 1; i >= 0; i--) {
                    String u = EXTRA_LIVE_SOURCES_1214[i];
                    liveSources.remove(u);
                    liveSources.add(0, u);
                }
                PrefUtils.putBool(PrefUtils.K_LIVE_CCTV_SEEDED, true);
                persistLiveSources();
            }
            // 1.2.15 新增直播源补种(芒果/歌手、B站直播)
            if (!PrefUtils.getBool(PrefUtils.K_LIVE_EXTRA_SEEDED_1215, false)) {
                for (String u : EXTRA_LIVE_SOURCES_1215) {
                    if (!liveSources.contains(u)) liveSources.add(u);
                }
                PrefUtils.putBool(PrefUtils.K_LIVE_EXTRA_SEEDED_1215, true);
                persistLiveSources();
            }
        }
        return liveSources;
    }

    private void persistLiveSources() {
        JsonArray arr = new JsonArray();
        for (String s : liveSources) arr.add(s);
        PrefUtils.put(PrefUtils.K_LIVE_SOURCES, arr.toString());
    }

    /** 新增直播源并重新解析 */
    public void addLiveSource(String url) {
        if (url == null || url.trim().isEmpty()) return;
        url = url.trim();
        getLiveSources();
        if (!liveSources.contains(url)) {
            liveSources.add(url);
            persistLiveSources();
        }
        liveReloadPending = true;
        loadLiveSources();
    }

    /** 删除直播源并重新解析 */
    public void removeLiveSource(String url) {
        if (url == null) return;
        getLiveSources();
        if (liveSources.remove(url)) {
            persistLiveSources();
            liveReloadPending = true;
            loadLiveSources();
        }
    }

    /** 是否额外跟随接口自带的直播源(默认关: 接口里的失效源会拖慢直播加载) */
    public boolean isLiveUseApi() { return "1".equals(PrefUtils.get(PrefUtils.K_LIVE_USE_API, "0")); }

    public void setLiveUseApi(boolean use) {
        PrefUtils.put(PrefUtils.K_LIVE_USE_API, use ? "1" : "0");
        liveReloadPending = true;
        loadLiveSources();
    }

    /** 当前接口自带的直播源数量(供设置页展示) */
    public int getApiLiveCount() { return apiLiveUrls.size(); }

    /** 直播页取用: 一次性读取"需要重建频道列表"标记 */
    public boolean consumeLiveReloadPending() {
        boolean p = liveReloadPending;
        liveReloadPending = false;
        return p;
    }

    /**
     * 解析直播源: 独立直播源 + (可选)接口自带源; 全部失效时用内置公开源兜底.
     * 结果先攒到局部列表再整体替换, 避免直播页读取时看到半截数据.
     */
    private void loadLiveSources() {
        final List<String> urls = new ArrayList<>(getLiveSources());
        if (isLiveUseApi()) {
            for (String u : apiLiveUrls) if (!urls.contains(u)) urls.add(u);
        }
        final Map<String, String> hdrs = apiLiveHeaders.isEmpty() ? null : new LinkedHashMap<>(apiLiveHeaders);
        ThreadUtils.io(() -> {
            List<LiveChannelGroup> groups = new ArrayList<>();
            List<String> epgs = new ArrayList<>();
            LiveMerger merger = new LiveMerger(groups, epgs);
            // 多个直播源并行拉取: 避免串行等待(尤其海外/代理源)导致直播页打开慢;
            // M3uParser 内部已有短超时(8s连接/12s读取), 这里再加整体上限兜底
            java.util.concurrent.ExecutorService pool =
                    java.util.concurrent.Executors.newFixedThreadPool(Math.min(4, Math.max(1, urls.size())));
            List<java.util.concurrent.Future<M3uParser.Result>> futures = new ArrayList<>();
            try {
                for (String url : urls) {
                    futures.add(pool.submit(() -> parseLiveSafe(url, hdrs)));
                }
                // 按"源列表顺序"合并(而不是完成先后): 内置央视源在列表首位,
                // 它的频道与线路就会排在前面, 自动播放优先走实测可播的线路
                for (java.util.concurrent.Future<M3uParser.Result> f : futures) {
                    try {
                        merger.merge(f.get(25, java.util.concurrent.TimeUnit.SECONDS));
                    } catch (Throwable ignored) {}
                }
            } finally {
                pool.shutdown();
            }
            // 配置的直播源全部失效时启用内置兜底, 保证直播页始终有频道
            if (groups.isEmpty()) {
                android.util.Log.w("ApiConfig", "no live channels from configured sources -> fallback");
                for (String url : FALLBACK_LIVE_URLS) {
                    merger.merge(parseLiveSafe(url, null));
                }
            }
            // 剔除缓存里已知失效的线路/频道, 保证 CCTV/地方台点开就能播
            com.seanming.player.ui.live.LiveHealth.prune(groups);
            liveGroups.clear();
            liveGroups.addAll(groups);
            liveEpgUrls.clear();
            liveEpgUrls.addAll(epgs);
            // 直播源就绪后异步加载 EPG 节目单(声明地址不可用时自动回退兜底 EPG)
            EpgManager.get().load(new ArrayList<>(epgs));
            // 后台探测没验证过的线路: 探测完成后剔除死链并通知直播页刷新列表
            com.seanming.player.ui.live.LiveHealth.probe(groups, () -> {
                if (com.seanming.player.ui.live.LiveHealth.prune(groups) > 0) {
                    liveGroups.clear();
                    liveGroups.addAll(groups);
                    liveReloadPending = true;
                    com.seanming.player.ui.live.LiveActivity.onHealthUpdated();
                    android.util.Log.i("ApiConfig", "直播源探测后剔除死链, 剩余分组: " + liveGroups.size());
                }
            });
        });
    }

    /**
     * 直播频道合并器: 按源顺序把多路直播源的频道并成一份.
     *
     * <p>解决两个问题:
     * 1. 多个源都带"央视频道"这类分组时, 同名频道会重复出现好几条,
     *    用户点到哪条全看运气(实测点到饭太硬源里的死链就一直在跳台);
     * 2. 同一频道在不同源有不同地址, 应该合成一个频道的多条线路,
     *    这样播放失败时直播页的换线路逻辑才能用上.
     *
     * <p>先合并进来的源优先级更高(内置央视源排在源列表首位), 其线路排在前面.
     */
    private static final class LiveMerger {
        private final List<LiveChannelGroup> groups;
        private final List<String> epgs;
        /** 分组名 -> 分组 */
        private final Map<String, LiveChannelGroup> groupIndex = new LinkedHashMap<>();
        /** 分组名 \u0000 归一化频道名 -> 频道 */
        private final Map<String, LiveChannel> channelIndex = new LinkedHashMap<>();

        LiveMerger(List<LiveChannelGroup> groups, List<String> epgs) {
            this.groups = groups;
            this.epgs = epgs;
        }

        void merge(M3uParser.Result r) {
            if (r == null) return;
            for (String epg : r.epgUrls) if (!epgs.contains(epg)) epgs.add(epg);
            for (LiveChannelGroup src : r.groups) {
                String gName = src.name == null ? "" : src.name;
                LiveChannelGroup dst = groupIndex.get(gName);
                if (dst == null) {
                    dst = new LiveChannelGroup(src.name);
                    groupIndex.put(gName, dst);
                    groups.add(dst);
                }
                for (LiveChannel c : src.channels) {
                    String key = gName + "\u0000" + normChannel(c.name);
                    LiveChannel exist = channelIndex.get(key);
                    if (exist == null) {
                        dst.channels.add(c);
                        channelIndex.put(key, c);
                        continue;
                    }
                    // 同名频道: 追加线路(保持先到的源在前), 播放时可自动换线
                    for (String u : c.urls) if (!exist.urls.contains(u)) exist.urls.add(u);
                    for (String u : c.recUrls) if (!exist.recUrls.contains(u)) exist.recUrls.add(u);
                    if (exist.logo == null || exist.logo.isEmpty()) exist.logo = c.logo;
                    if (exist.epgId == null || exist.epgId.isEmpty()) exist.epgId = c.epgId;
                    if (exist.group == null || exist.group.isEmpty()) exist.group = c.group;
                }
            }
        }

        /** 频道名归一化: 忽略空白/连字符/括号/大小写, CCTV1 与 CCTV-1 视为同一频道 */
        private static String normChannel(String name) {
            if (name == null) return "";
            return name.replaceAll("[\\s\\-_·（）()\\[\\]【】]+", "").toLowerCase();
        }
    }

    private static M3uParser.Result parseLiveSafe(String url, Map<String, String> hdrs) {
        try {
            // 内置直播源(assets://): 直接读安装包内文本解析, 不走网络
            if (url != null && url.startsWith("assets://")) {
                return M3uParser.parseSource(readAsset(url.substring("assets://".length())));
            }
            return M3uParser.parseFromUrl(url, hdrs);
        } catch (Throwable t) {
            android.util.Log.w("ApiConfig", "live source failed: " + url + " : " + t);
            return null;
        }
    }

    /** 恢复备份后调用: 清空内存缓存, 按恢复后的 Pref 重新加载接口与直播源 */
    public void reloadAfterRestore(ThreadUtils.Callback<Boolean> callback) {
        apiSources = null;
        liveSources = null;
        apiUrl = "";
        loaded = false;
        sites.clear();
        liveGroups.clear();
        liveEpgUrls.clear();
        apiLiveUrls.clear();
        apiLiveHeaders.clear();
        parses.clear();
        globalHeaders.clear();
        SpiderManager.clear();
        try {
            loadLiveSources();
        } catch (Throwable ignored) {
        }
        loadLast(callback);
    }

    /** 启动时尝试加载上次配置; 无配置时优先加载用户默认源, 失败回退到内置源 */
    public void loadLast(ThreadUtils.Callback<Boolean> callback) {
        getSources();                      // 先跑一次内置源迁移(失效地址替换/移除)
        migrateDefaultSource();
        clearCacheOnAppUpgrade();          // 每次安装新版本: 丢掉旧配置缓存, 拉最新站点列表
        String saved = PrefUtils.get(PrefUtils.K_API_URL, "");
        String url = saved.isEmpty() ? "" : replaceDeadSource(saved);
        if (url == null) url = "";         // 上次用的源已废弃: 回落到默认源
        if (!url.equals(saved)) {
            // 迁移后的地址要落盘, 否则下次启动还会拿到旧地址
            PrefUtils.put(PrefUtils.K_API_URL, url);
        }
        if (url.isEmpty()) {
            android.util.Log.i("ApiConfig", "no saved api url, try default source: " + DEFAULT_API_URL);
            loadWithFallback(DEFAULT_API_URL, callback);
            return;
        }
        // 接口地址已变更: 强制重新加载
        if (loaded && !url.equals(apiUrl)) {
            loaded = false;
            sites.clear();
            liveGroups.clear();
            liveEpgUrls.clear();
            parses.clear();
            globalHeaders.clear();
            SpiderManager.clear();
        }
        if (loaded) {
            ThreadUtils.main(() -> callback.onResult(true));
            return;
        }
        loadWithFallback(url, callback);
    }

    /**
     * 加载配置, 失败时自动回退到内置聚合源:
     * 第三方接口随时可能失效, 回退后至少首页/搜索还能用, 不至于开屏就是空白页.
     */
    private void loadWithFallback(final String url, final ThreadUtils.Callback<Boolean> callback) {
        loadStartup(url, new ThreadUtils.Callback<Boolean>() {
            @Override
            public void onResult(Boolean ok) {
                callback.onResult(true);
            }

            @Override
            public void onError(Throwable t) {
                android.util.Log.w("ApiConfig", "source failed: " + url + " : " + t.getMessage());
                // HTTP 被运营商阻断时再试一次 HTTPS(部分网络只放行 443)
                if (url.startsWith("http://")) {
                    final String https = "https://" + url.substring("http://".length());
                    loadInternal(https, false, false, new ThreadUtils.Callback<Boolean>() {
                        @Override
                        public void onResult(Boolean ok) {
                            callback.onResult(true);
                        }

                        @Override
                        public void onError(Throwable t2) {
                            android.util.Log.w("ApiConfig", "https source failed: " + https);
                            fallbackToBuiltInSource(url, callback);
                        }
                    });
                    return;
                }
                fallbackToBuiltInSource(url, callback);
            }
        });
    }

    /** 网络源都不可用时的兜底: 内置聚合源(不落盘), 最后是 assets 内置测试源 */
    private void fallbackToBuiltInSource(final String url, final ThreadUtils.Callback<Boolean> callback) {
        if (IOS_API_URL.equals(url)) {
            loadBuiltIn(callback);
            return;
        }
        // 兜底源不落盘: 保持"上次使用的源"仍是用户选的默认源,
        // 下次启动会继续尝试饭太硬, 而不是被悄悄改成内置源后再也回不来
        loadInternal(IOS_API_URL, false, false, new ThreadUtils.Callback<Boolean>() {
            @Override
            public void onResult(Boolean ok) {
                callback.onResult(true);
            }

            @Override
            public void onError(Throwable t2) {
                loadBuiltIn(callback);
            }
        });
    }

    /** 内置测试源回退: 加载 assets/test_config.json (豆瓣直链 CMS) */
    public void loadBuiltIn(ThreadUtils.Callback<Boolean> callback) {
        ThreadUtils.call(() -> {
            try {
                parse(normalizeConfig(readAsset("test_config.json")), "");
                return true;
            } catch (Throwable t) {
                throw new RuntimeException("load built-in failed: " + t.getMessage());
            }
        }, new ThreadUtils.Callback<Boolean>() {
            @Override
            public void onResult(Boolean ok) {
                apiUrl = "assets://test_config.json";
                loaded = true;
                PrefUtils.put(PrefUtils.K_API_URL, "");
                callback.onResult(true);
            }
            @Override
            public void onError(Throwable t) {
                callback.onError(t);
            }
        });
    }

    private static Context appCtx;
    public static void init(Context ctx) { appCtx = ctx.getApplicationContext(); }

    private List<String> apiSources;

    /** 已保存/推送的接口源列表(不含当前激活地址时自动并入) */
    public List<String> getSources() {
        if (apiSources == null) {
            apiSources = new ArrayList<>();
            try {
                String saved = PrefUtils.get(PrefUtils.K_API_SOURCES, "");
                if (saved != null && !saved.isEmpty()) {
                    JsonArray arr = JsonParser.parseString(saved).getAsJsonArray();
                    for (JsonElement e : arr) {
                        String u = e.getAsString();
                        if (u != null && !u.isEmpty() && !apiSources.contains(u)) apiSources.add(u);
                    }
                }
            } catch (Throwable ignored) {}
            // 内置源一次性并入(每个安装只并入一次, 之后用户长按删除不再复活)
            if (!PrefUtils.getBool(PrefUtils.K_API_SOURCES_SEEDED, false)) {
                for (String u : BUILTIN_SOURCES) {
                    if (!apiSources.contains(u)) apiSources.add(u);
                }
                PrefUtils.putBool(PrefUtils.K_API_SOURCES_SEEDED, true);
                persistSources();
            }
            // iOS 版搜索源(assets://ios_config.json)并入多源列表, 与饭太硬等接口源并列切换
            if (!PrefUtils.getBool(PrefUtils.K_IOS_SOURCE_SEEDED, false)) {
                if (!apiSources.contains(IOS_API_URL)) apiSources.add(IOS_API_URL);
                PrefUtils.putBool(PrefUtils.K_IOS_SOURCE_SEEDED, true);
                persistSources();
            }
            // 当前激活地址不在列表时并入, 保证列表里一定能看到"当前"
            String cur = apiUrl;
            if (cur != null && !cur.isEmpty() && !cur.startsWith("assets:")) {
                if (!apiSources.contains(cur)) apiSources.add(0, cur);
            }
            migrateDeadSources();
            // 默认源(饭太硬)必须始终排在源列表第一位:
            // 老安装的预置列表是旧版本写死的, 之后新增的默认源地址不会自动补进去,
            // 用户就会觉得"更新后没有这个域名的源". 这里每次补齐并置顶.
            if (apiSources.isEmpty() || !DEFAULT_API_URL.equals(apiSources.get(0))) {
                apiSources.remove(DEFAULT_API_URL);
                apiSources.add(0, DEFAULT_API_URL);
                persistSources();
                android.util.Log.i("ApiConfig", "默认源已补入源列表: " + DEFAULT_API_URL);
            }
        }
        return apiSources;
    }

    /** 默认源版本: 1 = 切饭太硬; 2 = 强制切源+清缓存; 3 = 修复被兜底源覆盖后重新切回(1.2.27 起) */
    private static final String K_DEFAULT_SOURCE_VERSION = "default_source_version";

    /**
     * 默认接口源切到饭太硬并强制刷新配置缓存.
     *
     * <p>之前只迁移"没选过源"的用户, 结果是装过旧版/手动选过源的用户升级后
     * 仍然停留在旧地址 + 旧缓存(6 小时 TTL)上, 站点列表看起来"还是之前的".
     * v2 起无条件切到饭太硬并清掉本地配置缓存, 保证升级后拿到的是最新站点列表.
     */
    private void migrateDefaultSource() {
        int v = PrefUtils.getInt(K_DEFAULT_SOURCE_VERSION, 0);
        if (v >= 3) return;
        PrefUtils.putInt(K_DEFAULT_SOURCE_VERSION, 3);
        PrefUtils.put(PrefUtils.K_API_URL, DEFAULT_API_URL);
        clearConfigCache();
        android.util.Log.i("ApiConfig", "已强制切换默认源并清空配置缓存: " + DEFAULT_API_URL);
    }

    /** 清空接口配置本地缓存(升级后重新拉取最新站点列表) */
    private void clearConfigCache() {
        try {
            java.io.File dir = new java.io.File(appCtx.getCacheDir(), "api_config");
            java.io.File[] files = dir.listFiles();
            if (files != null) {
                for (java.io.File f : files) f.delete();
            }
        } catch (Throwable ignored) {}
    }

    /** 应用版本变化(升级安装)时清一次配置缓存, 保证新版本拿到的是最新源链接 */
    private void clearCacheOnAppUpgrade() {
        try {
            int ver = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0).versionCode;
            if (PrefUtils.getInt(K_CONFIG_CACHE_APP_VER, 0) == ver) return;
            PrefUtils.putInt(K_CONFIG_CACHE_APP_VER, ver);
            clearConfigCache();
            android.util.Log.i("ApiConfig", "应用已升级到 " + ver + ", 配置缓存已清空");
        } catch (Throwable ignored) {}
    }

    private static final String K_CONFIG_CACHE_APP_VER = "config_cache_app_ver";

    /** 老用户升级: 把列表里已失效的内置源换成新地址, 废弃的源直接移除(只做一次) */
    private void migrateDeadSources() {
        if (PrefUtils.getInt(K_BUILTIN_SOURCE_VERSION, 0) >= BUILTIN_SOURCE_VERSION) return;
        boolean changed = false;
        for (int i = apiSources.size() - 1; i >= 0; i--) {
            String url = apiSources.get(i);
            String mapped = replaceDeadSource(url);
            if (mapped == null) {
                apiSources.remove(i);
                changed = true;
                android.util.Log.i("ApiConfig", "移除失效内置源: " + url);
            } else if (!mapped.equals(url)) {
                apiSources.set(i, mapped);   // 留下重复项由 addSource 去重
                changed = true;
                android.util.Log.i("ApiConfig", "失效内置源替换: " + url + " -> " + mapped);
            }
        }
        // 去掉替换后可能产生的重复地址
        List<String> dedup = new ArrayList<>();
        for (String u : apiSources) {
            if (!dedup.contains(u)) dedup.add(u);
        }
        if (dedup.size() != apiSources.size()) {
            apiSources.clear();
            apiSources.addAll(dedup);
            changed = true;
        }
        // 1.2.20: 接口源集合整体换新(只保留内置聚合源 + 用户指定的 3 个 TVBox 源),
        // 老用户升级时补齐缺失的内置源; 已经手动删掉的不再复活(版本号只会迁移一次)
        for (int i = BUILTIN_SOURCES.length - 1; i >= 0; i--) {
            String u = BUILTIN_SOURCES[i];
            if (!apiSources.contains(u)) {
                apiSources.add(0, u);
                changed = true;
            }
        }
        PrefUtils.putInt(K_BUILTIN_SOURCE_VERSION, BUILTIN_SOURCE_VERSION);
        if (changed) persistSources();
    }

    private void persistSources() {
        JsonArray arr = new JsonArray();
        for (String s : apiSources) arr.add(s);
        PrefUtils.put(PrefUtils.K_API_SOURCES, arr.toString());
    }

    /** 新增一个接口源(去重), 只是入库不切换 */
    public void addSource(String url) {
        if (url == null || url.trim().isEmpty()) return;
        url = url.trim();
        getSources();
        if (!apiSources.contains(url)) {
            apiSources.add(0, url);
            persistSources();
        }
    }

    /** 删除一个接口源; 若删的是当前激活地址则回退默认源 */
    public void removeSource(String url) {
        if (url == null) return;
        getSources();
        apiSources.remove(url);
        persistSources();
        if (url.equals(apiUrl) && PrefUtils.get(PrefUtils.K_API_URL, "").equals(url)) {
            PrefUtils.put(PrefUtils.K_API_URL, "");
        }
    }

    /** 新增接口源并立即切换生效 */
    public void addAndSelect(String url, ThreadUtils.Callback<Boolean> callback) {
        addSource(url);
        load(url, callback);
    }

    /**
     * 加载接口配置(异步).
     * 支持 assets:// 前缀加载内置资源(如 iOS 版搜索源 ios_config.json),
     * 其余视为远程 URL 用 OkHttp 拉取.
     * 显式加载(切换接口源)始终联网, 保证拿到的站点列表是最新的.
     */
    public void load(String url, ThreadUtils.Callback<Boolean> callback) {
        loadInternal(url, false, true, callback);
    }

    /**
     * 启动加载: 优先读本地缓存, 冷启动不再等几 MB 的远程配置.
     * 缓存超过 6 小时或没有缓存时联网; 联网失败则回退旧缓存, 最后才走内置兜底源.
     */
    private void loadStartup(String url, ThreadUtils.Callback<Boolean> callback) {
        loadInternal(url, true, true, callback);
    }

    /**
     * @param persist 是否把该地址写回"上次使用的源". 启动兜底(饭太硬临时打不开时回退内置源)
     *                必须传 false, 否则下次启动会一直用兜底源, 用户看到的就是"源还是旧的".
     */
    private void loadInternal(String url, final boolean preferCache, final boolean persist,
                              ThreadUtils.Callback<Boolean> callback) {
        final String target = url.trim();
        ThreadUtils.call(() -> {
            String json;
            if (target.startsWith("assets://")) {
                json = readAsset(target.substring("assets://".length()));
            } else {
                String cached = preferCache ? readConfigCache(target, CONFIG_CACHE_TTL_MS) : null;
                if (cached != null) {
                    android.util.Log.i("ApiConfig", "config cache hit: " + target);
                    json = cached;
                } else {
                    try {
                        json = OkHttpUtil.getWithGithubFallback(target);
                        writeConfigCache(target, json);
                    } catch (Throwable netErr) {
                        String stale = preferCache ? readConfigCache(target, 0) : null;
                        if (stale == null) {
                            if (netErr instanceof Exception) throw (Exception) netErr;
                            throw new RuntimeException(netErr);
                        }
                        android.util.Log.w("ApiConfig", "config net failed, use stale cache: " + target);
                        json = stale;
                    }
                }
            }
            parse(normalizeConfig(json), target);
            return true;
        }, new ThreadUtils.Callback<Boolean>() {
            @Override
            public void onResult(Boolean ok) {
                apiUrl = target;
                loaded = true;
                if (persist) {
                    PrefUtils.put(PrefUtils.K_API_URL, apiUrl);
                    // 切换成功的源自动进入多源列表
                    addSource(apiUrl);
                }
                callback.onResult(true);
            }

            @Override
            public void onError(Throwable t) {
                callback.onError(t);
            }
        });
    }

    /** 接口配置本地缓存时长: 30 分钟内冷启动直接用缓存, 之后联网拉最新(站点链接变动能尽快生效) */
    private static final long CONFIG_CACHE_TTL_MS = 30 * 60_000L;

    private static java.io.File configCacheFile(String url) {
        java.io.File dir = new java.io.File(appCtx.getCacheDir(), "api_config");
        if (!dir.exists()) dir.mkdirs();
        return new java.io.File(dir, md5Hex(url) + ".json");
    }

    /** 读取配置缓存; maxAgeMs=0 表示允许使用任意旧缓存 */
    private static String readConfigCache(String url, long maxAgeMs) {
        try {
            java.io.File f = configCacheFile(url);
            if (!f.isFile() || f.length() == 0) return null;
            if (maxAgeMs > 0 && System.currentTimeMillis() - f.lastModified() > maxAgeMs) return null;
            InputStream is = new java.io.FileInputStream(f);
            StringBuilder sb = new StringBuilder();
            InputStreamReader r = new InputStreamReader(is);
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) != -1) sb.append(buf, 0, n);
            r.close();
            String s = sb.toString();
            return s.isEmpty() ? null : s;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeConfigCache(String url, String json) {
        try {
            java.io.File f = configCacheFile(url);
            java.io.File tmp = new java.io.File(f.getAbsolutePath() + ".tmp");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp);
            fos.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            fos.close();
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (Throwable ignored) {}
    }

    private static String md5Hex(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /** 读取 assets 下的接口配置文件(供 assets:// 内置源使用) */
    private static String readAsset(String name) {
        try {
            InputStream is = appCtx.getAssets().open(name);
            StringBuilder sb = new StringBuilder();
            InputStreamReader r = new InputStreamReader(is);
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) != -1) sb.append(buf, 0, n);
            r.close();
            return sb.toString();
        } catch (Throwable t) {
            throw new RuntimeException("read asset config failed: " + name + " : " + t.getMessage());
        }
    }

    /** 解析接口 JSON (TVBox 单接口格式: sites + lives + parses + headers); baseUrl 用于补全相对地址 */
    private void parse(String json, String baseUrl) {
        sites.clear();
        liveGroups.clear();
        liveEpgUrls.clear();
        apiLiveUrls.clear();
        apiLiveHeaders.clear();
        parses.clear();
        globalHeaders.clear();
        SpiderManager.clear();

        JsonObject root = JsonParser.parseString(json).getAsJsonObject();

        // 全局 spider jar (TVBox 规范: "spider": "url;md5;xxx", url 可为 ./xxx 相对地址)
        globalSpider = root.has("spider") ? resolveUrl(root.get("spider").getAsString(), baseUrl) : "";

        // 顶层 wallpaper (开屏/首页背景可选)
        wallpaper = root.has("wallpaper") ? root.get("wallpaper").getAsString() : "";

        // 顶层 headers: 全局 HTTP 请求头 (含各站点的 UA / referer / cookie)
        if (root.has("headers") && root.get("headers").isJsonObject()) {
            JsonObject hdr = root.getAsJsonObject("headers");
            mergeHeaders(hdr, globalHeaders);
        }

        // parses: 视频解析接口 (type 0=无, 1=json解析, 2=聚合)
        if (root.has("parses") && root.get("parses").isJsonArray()) {
            for (JsonElement el : root.getAsJsonArray("parses")) {
                JsonObject o = el.getAsJsonObject();
                Parse p = new Parse();
                p.name = o.has("name") ? o.get("name").getAsString() : "";
                p.type = o.has("type") ? o.get("type").getAsInt() : 0;
                p.url = o.has("url") ? o.get("url").getAsString() : "";
                p.ext = o.has("ext") ? o.get("ext").toString() : "";
                if (!p.url.isEmpty()) parses.add(p);
            }
        }

        // sites
        JsonArray siteArr = root.has("sites") ? root.getAsJsonArray("sites") : new JsonArray();
        for (JsonElement el : siteArr) {
            JsonObject o = el.getAsJsonObject();
            // 先处理 ext: ext 可能是字符串或对象, Site.ext 是 String, 需统一转字符串后再 fromJson
            String extStr = "";
            if (o.has("ext")) {
                JsonElement extEl = o.get("ext");
                if (extEl.isJsonObject()) extStr = extEl.toString();
                else if (extEl.isJsonPrimitive()) extStr = extEl.getAsString();
            }
            // 复制一份避免改原对象, 移除 ext 字段后用 gson 解析, 再单独 setExt
            JsonObject clean = new JsonObject();
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                if ("ext".equals(e.getKey())) continue;
                clean.add(e.getKey(), e.getValue());
            }
            Site site = gson.fromJson(clean, Site.class);
            site.setExt(extStr);
            if (site.getName() == null) site.setName(site.getKey());
            // 相对地址(./xxx)按接口地址补全, 让 ./lib/xxx.js、./jar/xxx.jar 这类站点可用
            site.setApi(resolveUrl(site.getApi(), baseUrl));
            site.setJar(resolveUrl(site.getJar(), baseUrl));
            // 过滤不可用站点:
            //  - api 为空的是纯 jar 占位站点, 保留下来也点不开
            //  - api 指向 .js 的是 drpy2 脚本站点, 本应用的 JS 运行时跑不了
            //  - 配置中心/我的网盘/本地文件/推送/Emby-Alist-WebDAV 这类不是影视内容页,
            //    点开只会是空白或需要自己填配置, 统一跳过
            // 注意: changeable=0 不再整体过滤 —— 饭太硬/影视仓这类 FongMi 系配置里
            // 4K/秒播等主力站点全被标成 0(只是"不进切源栏"), 过滤掉会让 97 个站点只剩 3 个
            boolean noApi = site.getApi() == null || site.getApi().isEmpty();
            if (noApi) continue;
            if (isNonContentSite(site.getApi())) continue;
            // drpy JS 站点在 TVBox 接口里同样是 type=3, 但 api 指向 .js 文件:
            // 本应用的 JS 运行时只支持简单脚本, drpy2 无法运行, 直接跳过避免出现打不开的站点
            if (site.getType() == 3 && site.getApi() != null) {
                String path = site.getApi().toLowerCase(java.util.Locale.ROOT).split("\\?")[0];
                if (path.endsWith(".js")) continue;
            }
            sites.add(site);
        }

        // lives: type 0 = m3u/txt 直播地址; type 3 = spider 直播
        // 接口自带的直播地址单独暂存, 是否启用由"跟随接口自带直播源"开关决定(默认关)
        JsonArray liveArr = root.has("lives") ? root.getAsJsonArray("lives") : new JsonArray();
        apiLiveUrls.clear();
        for (JsonElement el : liveArr) {
            JsonObject o = el.getAsJsonObject();
            int type = o.has("type") ? o.get("type").getAsInt() : 0;
            String url = o.has("url") ? o.get("url").getAsString() : "";
            if (url.isEmpty()) continue;
            if (type == 0) {
                apiLiveUrls.add(resolveUrl(url, baseUrl));
                if (o.has("ua")) apiLiveHeaders.put("User-Agent", o.get("ua").getAsString());
            }
            // type 3 (spider 直播) 预留: 二期通过 Spider.liveContent 拉取
        }
        // 异步加载直播源(与接口加载解耦, 避免单个直播源超时阻塞接口完成)
        loadLiveSources();
        // 后台预热 spider jar: 切到饭太硬/集结这类 jar 接口后, 首次点开站点
        // 不用再等 jar 下载(实测 1.4MB)与 native 库解包
        preloadSpiderAsync();

        // 校验上次选中的站点仍存在
        String homeKey = PrefUtils.get(PrefUtils.K_HOME_SITE, "");
        boolean exists = false;
        for (Site s : sites) {
            if (s.getKey().equals(homeKey)) { exists = true; break; }
        }
        if (!exists && !sites.isEmpty()) {
            // 默认优先选"秒播/速播/瞬播"直链站点(网盘站需扫码登录, 直链站可直接播放)
            setHomeSite(findDefaultSiteKey());
        }
    }

    /**
     * 首页默认站点优选顺序(实测能正常出内容的站点), 按名称关键字命中即用.
     * 注意: "秒播"类里有坏源(如 韩剧┃秒播 长期因源侧异常加载失败),
     * 所以把它排在优选之后, 避免全新安装一进首页就是"加载失败".
     */
    private static final String[] PREFERRED_DEFAULT_SITES = {
            "賤片", "伯伯", "木偶", "爱看",
    };

    /** 默认首页站点: 优先 CMS 直连站点(无需加载 jar/初始化, 首页秒开),
     *  其次实测可用站, 再挑"秒播/速播/瞬播"直链站, 最后取第一个站点 */
    private String findDefaultSiteKey() {
        // 1. CMS 站点(type 0/1): 纯 HTTP 接口, 没有 jar 下载与爬虫初始化开销.
        //    实测部分 wex 网盘爬虫 init 要 30 秒, 优先选它会让首页首次加载极慢.
        for (String prefer : PREFERRED_DEFAULT_SITES) {
            for (Site s : sites) {
                if (s.isSpider()) continue;
                String name = s.getName();
                if (name != null && name.contains(prefer)) {
                    android.util.Log.i("ApiConfig", "findDefaultSiteKey -> CMS 优选站: " + s.getKey() + " / " + name);
                    return s.getKey();
                }
            }
        }
        for (Site s : sites) {
            if (!s.isSpider()) {
                android.util.Log.i("ApiConfig", "findDefaultSiteKey -> CMS 站点: " + s.getKey() + " / " + s.getName());
                return s.getKey();
            }
        }
        // 2. 全是爬虫站点时: 先按实测可用站优选, 再挑秒播类
        for (String prefer : PREFERRED_DEFAULT_SITES) {
            for (Site s : sites) {
                String name = s.getName();
                if (name != null && name.contains(prefer) && !isKnownSlowSite(s)) {
                    android.util.Log.i("ApiConfig", "findDefaultSiteKey -> 优选站: " + s.getKey() + " / " + name);
                    return s.getKey();
                }
            }
        }
        for (Site s : sites) {
            String name = s.getName();
            if (name != null && (name.contains("秒播") || name.contains("速播") || name.contains("瞬播"))
                    && !isKnownSlowSite(s)) {
                android.util.Log.i("ApiConfig", "findDefaultSiteKey -> 秒播站: " + s.getKey() + " / " + name);
                return s.getKey();
            }
        }
        for (Site s : sites) {
            if (!isKnownSlowSite(s)) {
                android.util.Log.i("ApiConfig", "findDefaultSiteKey -> 首个非慢站: " + s.getKey() + " / " + s.getName());
                return s.getKey();
            }
        }
        android.util.Log.i("ApiConfig", "findDefaultSiteKey -> 无常驻可用站, 取第一个: " + sites.get(0).getKey());
        return sites.get(0).getKey();
    }

    /** 该站点是否已被实测标记为慢站(爬虫 init 超过 10 秒), 见 SpiderLoader.loadJar */
    private static boolean isKnownSlowSite(Site s) {
        return "1".equals(PrefUtils.get("slow_spider_" + s.getKey(), ""));
    }

    /** 非影视内容类爬虫站点: 配置中心 / 我的网盘 / 本地文件 / 推送 / 需自行配置的 Emby-Alist-WebDAV */
    private static final String[] NON_CONTENT_SITE_APIS = {
            "configguard", "configcenter", "configamns", "mypan", "mydrive",
            "localfile", "pushguard", "emby", "alist", "webdav", "diyvod",
    };

    private static boolean isNonContentSite(String api) {
        if (api == null) return false;
        String a = api.toLowerCase(java.util.Locale.ROOT);
        for (String key : NON_CONTENT_SITE_APIS) {
            if (a.contains(key)) return true;
        }
        return false;
    }

    /**
     * 把 TVBox 的相对地址(./xxx 或 ../xxx)按接口源地址补全为绝对地址.
     * 仅处理 ./ 与 ../ 前缀: csp_Xxx 这类 spider 类名、以及已有协议的地址原样返回.
     * 保留 ;md5;xxx 校验后缀.
     */
    private static String resolveUrl(String url, String baseUrl) {
        if (url == null || url.isEmpty()) return url;
        if (!url.startsWith("./") && !url.startsWith("../")) return url;
        if (baseUrl == null || baseUrl.isEmpty()) return url;
        String path = url;
        String suffix = "";
        int idx = url.indexOf(";md5;");
        if (idx > 0) {
            path = url.substring(0, idx);
            suffix = url.substring(idx);
        }
        try {
            return new java.net.URL(new java.net.URL(baseUrl), path).toString() + suffix;
        } catch (Throwable t) {
            return url;
        }
    }

    /** 合并 headers 节点(支持嵌套: 全局 + 各站点)到目标 Map */
    private void mergeHeaders(JsonObject hdr, Map<String, String> out) {
        for (Map.Entry<String, JsonElement> e : hdr.entrySet()) {
            if (e.getValue().isJsonObject()) {
                // 子节点如 "Wogg": {"User-Agent": "..."}
                JsonObject child = e.getValue().getAsJsonObject();
                for (Map.Entry<String, JsonElement> c : child.entrySet()) {
                    out.putIfAbsent(c.getKey(), c.getValue().getAsString());
                }
            } else {
                out.putIfAbsent(e.getKey(), e.getValue().getAsString());
            }
        }
    }
}
