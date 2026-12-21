package com.seanming.player.util;

import android.content.Context;
import android.content.SharedPreferences;

/** 配置持久化(SharedPreferences) */
public class PrefUtils {

    private static final String FILE = "sean_ming_pref";
    private static SharedPreferences sp;

    public static void init(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static void put(String key, String value) { sp.edit().putString(key, value).apply(); }
    public static String get(String key, String def) { return sp.getString(key, def); }
    /** 删除指定前缀的所有键(如清空分集进度 ep_prog_) */
    public static void removePrefix(String prefix) {
        if (sp == null) return;
        SharedPreferences.Editor ed = sp.edit();
        for (String k : sp.getAll().keySet()) {
            if (k.startsWith(prefix)) ed.remove(k);
        }
        ed.apply();
    }

    /** 导出全部配置键值(配置备份用) */
    public static java.util.Map<String, ?> getAll() {
        return sp == null ? new java.util.HashMap<>() : sp.getAll();
    }

    public static void putBool(String key, boolean v) { sp.edit().putBoolean(key, v).apply(); }
    public static boolean getBool(String key, boolean def) { return sp.getBoolean(key, def); }
    public static void putLong(String key, long v) { sp.edit().putLong(key, v).apply(); }
    public static long getLong(String key, long def) { return sp.getLong(key, def); }
    public static void putInt(String key, int v) { sp.edit().putInt(key, v).apply(); }
    public static int getInt(String key, int def) { return sp.getInt(key, def); }

    // ---- 常用键 ----
    public static final String K_API_URL = "api_url";
    /** 已推送的接口源列表(JSON 数组), 多源管理时可选其一生效 */
    public static final String K_API_SOURCES = "api_sources";
    /** 内置接口源是否已一次性并入列表(并入后用户长按删除不再复活) */
    public static final String K_API_SOURCES_SEEDED = "api_sources_seeded";
    /** iOS 版内置搜索源(assets://ios_config.json)是否已并入多源列表 */
    public static final String K_IOS_SOURCE_SEEDED = "ios_source_seeded";
    /** 独立直播源列表(JSON 数组), 与接口源分开配置; 列表内全部生效 */
    public static final String K_LIVE_SOURCES = "live_sources";
    /** 内置直播源是否已一次性并入列表 */
    public static final String K_LIVE_SOURCES_SEEDED = "live_sources_seeded";
    /** 1.2.11 新增直播源是否已给老用户补过一次 */
    public static final String K_LIVE_EXTRA_SEEDED = "live_extra_seeded";
    /** 1.2.14 内置央视源是否已给老用户补过一次 */
    public static final String K_LIVE_CCTV_SEEDED = "live_cctv_seeded";
    /** 1.2.15 新增直播源(芒果/歌手、B站直播)是否已补过一次 */
    public static final String K_LIVE_EXTRA_SEEDED_1215 = "live_extra_seeded_1215";
    /** 是否额外跟随接口自带的直播源: "1"是 / "0"否 */
    public static final String K_LIVE_USE_API = "live_use_api";
    public static final String K_HOME_SITE = "home_site";
    public static final String K_ANIMATION = "animation_enabled";
    public static final String K_BG_EFFECT = "bg_effect_enabled";
    public static final String K_SPEED = "play_speed";
    public static final String K_SKIP_HEAD = "skip_head_sec";
    public static final String K_SKIP_TAIL = "skip_tail_sec";
    /** 播放器内核选择: "exo" 或 "ijk" */
    public static final String K_PLAYER = "player_kernel";
    /** IJK 解码模式: "hardware" 硬解 / "software" 软解, 仅 K_PLAYER=ijk 时生效 */
    public static final String K_IJK_DECODER = "ijk_decoder";
    /** 搜索历史记录(JSON 数组字符串) */
    public static final String K_SEARCH_HISTORY = "search_history";
    /** 指定搜索源(JSON 数组字符串, 站点 key); 为空表示全部可搜索站点 */
    public static final String K_SEARCH_SITES = "search_sites";
    /** 无痕浏览: "1"开 / "0"关(默认), 开启后不记录搜索/播放等任何操作记录 */
    public static final String K_INCOGNITO = "incognito";

    // ---- 弹幕样式 ----
    public static final String K_DANMU_ON = "danmaku_on";
    public static final String K_DANMU_SIZE = "danmaku_size";
    public static final String K_DANMU_ALPHA = "danmaku_alpha";
    public static final String K_DANMU_SPEED = "danmaku_speed";
    public static final String K_DANMU_AREA = "danmaku_area";
    /** 字幕样式 */
    public static final String K_SUBTITLE_SIZE = "subtitle_size";
    public static final String K_SUBTITLE_COLOR = "subtitle_color";
    /** 播放列表布局: "column" 垂直列表 / "grid" 网格 */
    public static final String K_PLAYLIST_LAYOUT = "playlist_layout";
    /** P2P 加速开关 */
    public static final String K_P2P = "p2p_enabled";
    /** 渲染方式: "texture" TextureView / "surface" SurfaceView, 仅 Exo 内核生效 */
    public static final String K_RENDER = "render_mode";
    /** 循环播放开关: "1"开 / "0"关, 播完自动重播本集 */
    public static final String K_LOOP = "loop_enabled";
    /** 直播频道记忆: 上次停留的分组序号 / 频道序号 */
    public static final String K_LIVE_GROUP = "live_group_index";
    public static final String K_LIVE_CHANNEL = "live_channel_index";
    /** 动态文字大小档位: "0"标准 / "1"偏大 / "2"超大 */
    public static final String K_TEXT_SCALE = "text_scale";
    /** 被忽略的更新版本号(versionCode), 自动检查时跳过该版本 */
    public static final String K_UPDATE_IGNORE = "update_ignore_version";

    // ---- 开屏页 ----
    /** 情话展示开关: "1"开 / "0"关 */
    public static final String K_SPLASH_POEM_ON = "splash_poem_on";
    /** 自定义情话内容(多行, 以换行分隔; 为空则使用默认) */
    public static final String K_SPLASH_POEM = "splash_poem";
    /** 开屏背景图 URL(为空则使用默认渐变背景) */
    public static final String K_SPLASH_BG = "splash_bg";
    /** 开屏语音播报开关: "1"开 / "0"关 */
    public static final String K_SPLASH_TTS_ON = "splash_tts_on";
    /** 自定义播报内容(为空则播报默认问候语) */
    public static final String K_SPLASH_TTS_TEXT = "splash_tts_text";

    /** 用户手动选择的播放线路偏好(按 站点+影片 记忆) */
    public static String lineKey(String siteKey, String vodId) {
        return "k_line_" + siteKey + "_" + vodId;
    }

    /** 被隐藏的站点 key 列表(JSON 数组), 站点管理用 */
    public static final String K_HIDDEN_SITES = "hidden_sites";
    /** 站点自定义排序(JSON 数组, 按 key 顺序) */
    public static final String K_SITE_ORDER = "site_order";
    /** 接口源健康状态(JSON: url -> 延迟ms / -1 失败) */
    public static final String K_SOURCE_HEALTH = "source_health";
    /** 直播收藏频道(JSON 数组: group|name) */
    public static final String K_LIVE_FAV = "live_fav_channels";
    /** 开机直接进直播: "1"开 / "0"关(默认) */
    public static final String K_AUTO_LIVE = "auto_start_live";

    /** 默认播放器内核 */
    public static final String PLAYER_EXO = "exo";
    public static final String PLAYER_IJK = "ijk";
    public static final String IJK_HARDWARE = "hardware";
    public static final String IJK_SOFTWARE = "software";

    /** 片头跳过持久化键(按 视频ID+线路+集数 区分), 存秒数 */
    public static String introKey(String vodId, String flag, int index) {
        return "intro_" + vodId + "_" + flag + "_" + index;
    }

    /** 片尾跳过持久化键(按 视频ID+线路+集数 区分), 存秒数 */
    public static String outroKey(String vodId, String flag, int index) {
        return "outro_" + vodId + "_" + flag + "_" + index;
    }
}
