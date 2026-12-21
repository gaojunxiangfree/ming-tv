package com.seanming.player.data;

import com.seanming.player.util.PrefUtils;

/**
 * 按 站点|影片|线路|集数 记忆每一集的播放进度.
 * 存在 SharedPreferences 里, 避免改动 Room 表结构导致迁移.
 * 这样看完第 3 集切回第 1 集时仍能回到上次看到的位置.
 */
public class EpisodeProgress {

    public static class Info {
        public long position;
        public long duration;
        public String episodeName;
    }

    private static String key(String siteKey, String vodId, String flag, int index) {
        return "ep_prog_" + siteKey + "|" + vodId + "|" + flag + "|" + index;
    }

    public static void save(String siteKey, String vodId, String flag, int index,
                            String episodeName, long position, long duration) {
        if (siteKey == null || vodId == null || flag == null || index < 0) return;
        if (position <= 0 && duration <= 0) return;
        String name = episodeName == null ? "" : episodeName.replace("|", " ");
        PrefUtils.put(key(siteKey, vodId, flag, index),
                Math.max(0, position) + "|" + Math.max(0, duration) + "|" + name);
    }

    public static Info get(String siteKey, String vodId, String flag, int index) {
        if (siteKey == null || vodId == null || flag == null || index < 0) return null;
        String v = PrefUtils.get(key(siteKey, vodId, flag, index), null);
        if (v == null || v.isEmpty()) return null;
        String[] parts = v.split("\\|", 3);
        if (parts.length < 2) return null;
        try {
            Info info = new Info();
            info.position = Long.parseLong(parts[0]);
            info.duration = Long.parseLong(parts[1]);
            info.episodeName = parts.length > 2 ? parts[2] : "";
            return info;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 清空所有分集进度(导出/导入或清空历史时使用) */
    public static void clear() {
        PrefUtils.removePrefix("ep_prog_");
    }

    /** 删除某部影片的全部分集进度 */
    public static void removeFor(String siteKey, String vodId) {
        if (siteKey == null || vodId == null) return;
        PrefUtils.removePrefix("ep_prog_" + siteKey + "|" + vodId + "|");
    }
}
