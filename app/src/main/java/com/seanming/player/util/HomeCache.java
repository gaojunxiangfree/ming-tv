package com.seanming.player.util;

import android.content.Context;

import com.google.gson.Gson;
import com.seanming.player.bean.Result;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.InputStreamReader;

/** 首页缓存: 按站点缓存 homeContent 结果, 冷启动先展示缓存再后台刷新. */
public final class HomeCache {

    private static final Gson GSON = new Gson();
    private static final String DIR = "home_cache";

    private HomeCache() {}

    private static File fileOf(Context ctx, String siteKey) {
        File dir = new File(ctx.getFilesDir(), DIR);
        if (!dir.exists()) dir.mkdirs();
        String name = siteKey == null ? "default" : siteKey.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(dir, name + ".json");
    }

    public static void save(Context ctx, String siteKey, Result r) {
        if (ctx == null || siteKey == null || r == null || r.hasError()) return;
        try {
            File f = fileOf(ctx, siteKey);
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            fos.write(GSON.toJson(r).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            fos.close();
            if (f.exists()) f.delete();
            tmp.renameTo(f);
        } catch (Throwable ignored) {
        }
    }

    public static Result load(Context ctx, String siteKey) {
        if (ctx == null || siteKey == null) return null;
        try {
            File f = fileOf(ctx, siteKey);
            if (!f.isFile() || f.length() == 0) return null;
            FileInputStream fis = new FileInputStream(f);
            StringBuilder sb = new StringBuilder();
            InputStreamReader reader = new InputStreamReader(fis, java.nio.charset.StandardCharsets.UTF_8);
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) != -1) sb.append(buf, 0, n);
            reader.close();
            Result r = GSON.fromJson(sb.toString(), Result.class);
            if (r == null || r.hasError()) return null;
            return r;
        } catch (Throwable t) {
            return null;
        }
    }
}
