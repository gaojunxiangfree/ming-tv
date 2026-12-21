package com.seanming.player.util;

import android.content.Context;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.seanming.player.data.AppDatabase;
import com.seanming.player.data.Favorite;
import com.seanming.player.data.HistoryRecord;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 配置备份与恢复: 接口源/直播源/设置/收藏/历史 导出为 JSON 文件, 支持从文件或剪贴板恢复.
 */
public final class BackupManager {

    private static final Gson GSON = new Gson();
    private static final int BACKUP_VERSION = 1;
    private static final String DIR = "backup";
    private static final String[] EXCLUDE_PREFIX = {"ep_prog_", "fav_", "k_line_", "diag_logs"};
    private static final String[] EXCLUDE_KEYS = {"source_health", "api_url", "api_sources", "live_sources"};

    private BackupManager() {}

    public static class ExportResult {
        public File file;
        public String json;
    }

    private static boolean isExcludedKey(String key) {
        if (key == null) return true;
        for (String k : EXCLUDE_KEYS) if (k.equals(key)) return true;
        for (String p : EXCLUDE_PREFIX) if (key.startsWith(p)) return true;
        return false;
    }

    /** 导出配置备份(写文件 + 返回 JSON) */
    public static ExportResult export(Context ctx) throws Exception {
        JsonObject root = new JsonObject();
        root.addProperty("version", BACKUP_VERSION);
        root.addProperty("time", System.currentTimeMillis());
        root.addProperty("apiUrl", PrefUtils.get(PrefUtils.K_API_URL, ""));
        root.addProperty("apiSources", PrefUtils.get(PrefUtils.K_API_SOURCES, ""));
        root.addProperty("liveSources", PrefUtils.get(PrefUtils.K_LIVE_SOURCES, ""));

        // 设置(带类型标记, 恢复时写回原始类型)
        JsonObject settings = new JsonObject();
        Map<String, ?> all = PrefUtils.getAll();
        for (Map.Entry<String, ?> e : all.entrySet()) {
            String key = e.getKey();
            if (isExcludedKey(key)) continue;
            Object v = e.getValue();
            if (v == null) continue;
            JsonObject item = new JsonObject();
            if (v instanceof Boolean) {
                item.addProperty("t", "b");
                item.addProperty("v", String.valueOf(v));
            } else if (v instanceof Integer) {
                item.addProperty("t", "i");
                item.addProperty("v", String.valueOf(v));
            } else if (v instanceof Long) {
                item.addProperty("t", "l");
                item.addProperty("v", String.valueOf(v));
            } else if (v instanceof Float) {
                item.addProperty("t", "f");
                item.addProperty("v", String.valueOf(v));
            } else {
                item.addProperty("t", "s");
                item.addProperty("v", String.valueOf(v));
            }
            settings.add(key, item);
        }
        root.add("settings", settings);

        // 收藏更新检测基线
        JsonObject favMeta = new JsonObject();
        for (Map.Entry<String, ?> e : all.entrySet()) {
            String key = e.getKey();
            if (key.startsWith("fav_base_") || key.startsWith("fav_latest_")) {
                favMeta.addProperty(key, String.valueOf(e.getValue()));
            }
        }
        root.add("favMeta", favMeta);

        // 收藏
        JsonArray favArr = new JsonArray();
        for (Favorite f : AppDatabase.get(ctx).favoriteDao().all()) {
            favArr.add(GSON.toJsonTree(f));
        }
        root.add("favorites", favArr);

        // 历史
        JsonArray hisArr = new JsonArray();
        for (HistoryRecord h : AppDatabase.get(ctx).historyDao().all()) {
            hisArr.add(GSON.toJsonTree(h));
        }
        root.add("history", hisArr);

        String json = GSON.toJson(root);
        File dir = new File(ctx.getExternalFilesDir(null), DIR);
        if (!dir.exists()) dir.mkdirs();
        File file = new File(dir, "mingtv_backup_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + ".json");
        FileOutputStream fos = new FileOutputStream(file);
        fos.write(json.getBytes(StandardCharsets.UTF_8));
        fos.close();

        ExportResult res = new ExportResult();
        res.file = file;
        res.json = json;
        return res;
    }

    /** 恢复配置: 写回设置/接口源/直播源/收藏/历史. 返回恢复摘要; 调用方需再触发 ApiConfig 重新加载 */
    public static String restore(Context ctx, String json) throws Exception {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        int sCount = 0, fCount = 0, hCount = 0;

        // 1. 设置
        if (root.has("settings") && root.get("settings").isJsonObject()) {
            JsonObject settings = root.getAsJsonObject("settings");
            for (Map.Entry<String, JsonElement> e : settings.entrySet()) {
                try {
                    JsonObject item = e.getValue().getAsJsonObject();
                    String t = item.has("t") ? item.get("t").getAsString() : "s";
                    String v = item.has("v") ? item.get("v").getAsString() : "";
                    switch (t) {
                        case "b":
                            PrefUtils.putBool(e.getKey(), Boolean.parseBoolean(v));
                            break;
                        case "i":
                            PrefUtils.putInt(e.getKey(), Integer.parseInt(v));
                            break;
                        case "l":
                            PrefUtils.putLong(e.getKey(), Long.parseLong(v));
                            break;
                        default:
                            PrefUtils.put(e.getKey(), v);
                            break;
                    }
                    sCount++;
                } catch (Throwable ignored) {
                }
            }
        }

        // 2. 接口源 / 直播源
        if (root.has("apiUrl")) {
            PrefUtils.put(PrefUtils.K_API_URL, root.get("apiUrl").getAsString());
        }
        if (root.has("apiSources")) {
            PrefUtils.put(PrefUtils.K_API_SOURCES, root.get("apiSources").getAsString());
        }
        if (root.has("liveSources")) {
            PrefUtils.put(PrefUtils.K_LIVE_SOURCES, root.get("liveSources").getAsString());
        }

        // 3. 收藏更新基线
        if (root.has("favMeta") && root.get("favMeta").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("favMeta").entrySet()) {
                PrefUtils.put(e.getKey(), e.getValue().getAsString());
            }
        }

        // 4. 收藏(合并, 已存在则覆盖)
        if (root.has("favorites") && root.get("favorites").isJsonArray()) {
            JsonArray arr = root.getAsJsonArray("favorites");
            for (JsonElement el : arr) {
                try {
                    Favorite f = GSON.fromJson(el, Favorite.class);
                    if (f != null && f.id != null && !f.id.isEmpty()) {
                        AppDatabase.get(ctx).favoriteDao().add(f);
                        fCount++;
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        // 5. 历史(合并, 已存在则覆盖)
        if (root.has("history") && root.get("history").isJsonArray()) {
            JsonArray arr = root.getAsJsonArray("history");
            for (JsonElement el : arr) {
                try {
                    HistoryRecord h = GSON.fromJson(el, HistoryRecord.class);
                    if (h != null && h.id != null && !h.id.isEmpty()) {
                        AppDatabase.get(ctx).historyDao().upsert(h);
                        hCount++;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return "已恢复设置 " + sCount + " 项, 收藏 " + fCount + " 条, 历史 " + hCount + " 条";
    }

    /** 备份文件列表(按时间倒序) */
    public static List<File> listBackups(Context ctx) {
        List<File> out = new ArrayList<>();
        File dir = new File(ctx.getExternalFilesDir(null), DIR);
        if (dir.isDirectory()) {
            File[] files = dir.listFiles((d, n) -> n.endsWith(".json"));
            if (files != null) {
                Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                out.addAll(Arrays.asList(files));
            }
        }
        return out;
    }

    public static String readFile(File f) throws Exception {
        FileInputStream fis = new FileInputStream(f);
        InputStreamReader r = new InputStreamReader(fis, StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        while ((n = r.read(buf)) != -1) sb.append(buf, 0, n);
        r.close();
        return sb.toString();
    }

    /** 预览/确认摘要 */
    public static String describe(String json) {
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            int f = root.has("favorites") && root.get("favorites").isJsonArray()
                    ? root.getAsJsonArray("favorites").size() : 0;
            int h = root.has("history") && root.get("history").isJsonArray()
                    ? root.getAsJsonArray("history").size() : 0;
            int s = root.has("settings") && root.get("settings").isJsonObject()
                    ? root.getAsJsonObject("settings").size() : 0;
            long t = root.has("time") ? root.get("time").getAsLong() : 0;
            return "时间: " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(t))
                    + "\n设置 " + s + " 项 / 收藏 " + f + " 条 / 历史 " + h + " 条";
        } catch (Throwable e) {
            return "无法解析的备份内容";
        }
    }
}
