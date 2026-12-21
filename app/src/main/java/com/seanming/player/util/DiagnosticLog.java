package com.seanming.player.util;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;

import com.seanming.player.api.ApiConfig;
import com.seanming.player.data.AppDatabase;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 诊断日志(问题反馈用): 记录关键错误/事件到本地环形缓冲, 用户可在设置页一键导出反馈文件.
 * 只保存在本机, 不上传.
 */
public final class DiagnosticLog {

    private static final String K_LOGS = "diag_logs";
    private static final int MAX_LINES = 200;
    private static final SimpleDateFormat TIME = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);
    private static final Object LOCK = new Object();

    private DiagnosticLog() {}

    public static void log(String tag, String msg) {
        try {
            String line = TIME.format(new Date()) + " [" + tag + "] " + (msg == null ? "" : msg);
            Log.i("DiagLog", line);
            synchronized (LOCK) {
                String old = PrefUtils.get(K_LOGS, "");
                List<String> lines = new ArrayList<>();
                if (old != null && !old.isEmpty()) {
                    for (String s : old.split("\n")) {
                        if (!s.isEmpty()) lines.add(s);
                    }
                }
                lines.add(line);
                while (lines.size() > MAX_LINES) lines.remove(0);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < lines.size(); i++) {
                    if (i > 0) sb.append('\n');
                    sb.append(lines.get(i));
                }
                PrefUtils.put(K_LOGS, sb.toString());
            }
        } catch (Throwable ignored) {
        }
    }

    public static void log(String tag, String msg, Throwable t) {
        log(tag, msg + (t == null ? "" : " " + t.getClass().getSimpleName() + ": " + t.getMessage()));
    }

    /** 导出反馈内容到文件, 返回文件路径; 失败返回 null */
    public static String export(Context ctx) {
        try {
            File dir = new File(ctx.getExternalFilesDir(null), "feedback");
            if (!dir.exists()) dir.mkdirs();
            File out = new File(dir, "feedback_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date()) + ".txt");
            String text = buildReport(ctx);
            FileOutputStream fos = new FileOutputStream(out);
            fos.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            fos.close();
            return out.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 组装诊断报告文本 */
    public static String buildReport(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("===== 茗影院诊断报告 =====\n");
        sb.append("时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date())).append('\n');
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            sb.append("版本: ").append(pi.versionName).append(" (").append(pi.versionCode).append(")\n");
        } catch (Throwable ignored) {
        }
        sb.append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" / Android ").append(Build.VERSION.RELEASE).append(" (API ")
                .append(Build.VERSION.SDK_INT).append(")\n");
        try {
            sb.append("屏幕: ").append(ctx.getResources().getDisplayMetrics().widthPixels)
                    .append('x').append(ctx.getResources().getDisplayMetrics().heightPixels).append('\n');
        } catch (Throwable ignored) {
        }
        sb.append("接口: ").append(ApiConfig.get().getApiUrl()).append('\n');
        sb.append("站点数: ").append(ApiConfig.get().getSites().size()).append('\n');
        sb.append("当前首页站点: ").append(PrefUtils.get(PrefUtils.K_HOME_SITE, "")).append('\n');
        try {
            sb.append("收藏数: ").append(AppDatabase.get(ctx).favoriteDao().all().size())
                    .append(" / 历史数: ").append(AppDatabase.get(ctx).historyDao().all().size()).append('\n');
        } catch (Throwable ignored) {
        }
        sb.append("播放器内核: ").append(PrefUtils.get(PrefUtils.K_PLAYER, PrefUtils.PLAYER_EXO))
                .append(" / 解码: ").append(PrefUtils.get(PrefUtils.K_IJK_DECODER, PrefUtils.IJK_HARDWARE))
                .append('\n');
        sb.append("\n----- 最近事件/错误日志 -----\n");
        String logs = PrefUtils.get(K_LOGS, "");
        sb.append(logs == null || logs.isEmpty() ? "(暂无日志)" : logs).append('\n');
        return sb.toString();
    }
}
