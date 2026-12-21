package com.seanming.player.ui.settings;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.seanming.player.R;
import com.seanming.player.api.ApiConfig;
import com.seanming.player.data.AppDatabase;
import com.seanming.player.server.WifiConfigServer;
import com.seanming.player.ui.update.UpdateDialog;
import com.seanming.player.util.PrefUtils;
import com.seanming.player.util.TextScaleUtil;
import com.seanming.player.util.ThreadUtils;
import com.seanming.player.util.UpdateManager;

import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.seanming.player.util.ScreenUtil;

/** 设置页: 接口配置(多源管理) + 站点切换 + 扫码推送 + 播放器内核 */
public class SettingsActivity extends AppCompatActivity {

    private EditText etApiUrl;
    private TextView tvApiStatus;
    private TextView tvPushUrl;
    private LinearLayout playerContainer;
    private LinearLayout ijkDecoderContainer;
    private LinearLayout danmuStyleContainer;
    private LinearLayout subtitleStyleContainer;
    private LinearLayout playlistContainer;
    private LinearLayout textScaleContainer;
    private TextView tvTextScaleSample;
    private LinearLayout splashContainer;
    private LinearLayout apiSourcesContainer;
    private LinearLayout liveSourcesContainer;
    private LinearLayout liveUseApiContainer;
    private TextView tvLiveStatus;
    private EditText etLiveUrl;
    private LinearLayout renderContainer;
    private LinearLayout danmuToggleContainer;
    private LinearLayout loopContainer;
    private LinearLayout p2pContainer;
    private LinearLayout dataContainer;
    private LinearLayout autoLiveContainer;
    private LinearLayout siteManageContainer;
    private TextView tvVersion;
    private TextView tvUpdateStatus;
    private boolean probingSources = false;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        etApiUrl = findViewById(R.id.etApiUrl);
        tvApiStatus = findViewById(R.id.tvApiStatus);
        tvPushUrl = findViewById(R.id.tvPushUrl);
        apiSourcesContainer = findViewById(R.id.apiSourcesContainer);
        liveSourcesContainer = findViewById(R.id.liveSourcesContainer);
        liveUseApiContainer = findViewById(R.id.liveUseApiContainer);
        tvLiveStatus = findViewById(R.id.tvLiveStatus);
        etLiveUrl = findViewById(R.id.etLiveUrl);
        playerContainer = findViewById(R.id.playerContainer);
        ijkDecoderContainer = findViewById(R.id.ijkDecoderContainer);
        danmuStyleContainer = findViewById(R.id.danmuStyleContainer);
        subtitleStyleContainer = findViewById(R.id.subtitleStyleContainer);
        playlistContainer = findViewById(R.id.playlistContainer);
        textScaleContainer = findViewById(R.id.textScaleContainer);
        tvTextScaleSample = findViewById(R.id.tvTextScaleSample);
        splashContainer = findViewById(R.id.splashContainer);
        renderContainer = findViewById(R.id.renderContainer);
        danmuToggleContainer = findViewById(R.id.danmuToggleContainer);
        loopContainer = findViewById(R.id.loopContainer);
        p2pContainer = findViewById(R.id.p2pContainer);
        dataContainer = findViewById(R.id.dataContainer);
        autoLiveContainer = findViewById(R.id.autoLiveContainer);
        siteManageContainer = findViewById(R.id.siteManageContainer);
        tvVersion = findViewById(R.id.tvVersion);
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus);

        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnLoadApi).setOnClickListener(v -> loadApi());
        findViewById(R.id.btnAddLive).setOnClickListener(v -> addLiveSource());
        findViewById(R.id.btnCheckUpdate).setOnClickListener(v -> checkUpdate());
        tvVersion.setText("当前版本 v" + UpdateManager.currentVersionName());

        etApiUrl.setText(PrefUtils.get(PrefUtils.K_API_URL, ""));
        refreshStatus();
        renderApiSources();
        renderLiveSection();
        renderAutoLive();
        renderPlayerSection();
        renderPlayToggles();
        renderDataSection();
        renderStyleSections();
        renderTextScale();
        renderSiteManage();
        renderSplashSettings();

        // 启动局域网配置服务
        WifiConfigServer.get().start(this);
        tvPushUrl.setText("手机浏览器访问: " + WifiConfigServer.get().getAddress());
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        WifiConfigServer.get().stop();
    }

    /** 手动检查更新(码云发行版): 有新版本弹升级框, 无则提示已是最新 */
    private void checkUpdate() {
        tvUpdateStatus.setText("检查中…");
        UpdateManager.check(new UpdateManager.CheckCallback() {
            @Override
            public void onResult(UpdateManager.ReleaseInfo info) {
                tvUpdateStatus.setText(info.hasUpdate
                        ? "发现新版本 v" + info.versionName : "已是最新版本");
                UpdateDialog.show(SettingsActivity.this, info, true);
            }

            @Override
            public void onError(Throwable t) {
                tvUpdateStatus.setText("检查失败, 请检查网络");
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        // 从"安装未知来源应用"授权页返回: 已授权则提示再次检查
        if (requestCode == UpdateDialog.REQUEST_INSTALL_PERMISSION && UpdateManager.canInstall(this)) {
            Toast.makeText(this, "已授权, 请再点一次「检查更新」完成升级", Toast.LENGTH_LONG).show();
        }
    }

    private void loadApi() {
        String url = etApiUrl.getText().toString().trim();
        if (url.isEmpty()) {
            Toast.makeText(this, "请输入接口地址", Toast.LENGTH_SHORT).show();
            return;
        }
        tvApiStatus.setText("加载中…");
        ApiConfig.get().addAndSelect(url, new ThreadUtils.Callback<Boolean>() {
            @Override
            public void onResult(Boolean ok) {
                Toast.makeText(SettingsActivity.this, "接口加载成功", Toast.LENGTH_SHORT).show();
                refreshStatus();
                renderApiSources();
            }

            @Override
            public void onError(Throwable t) {
                tvApiStatus.setText("加载失败: " + t.getMessage());
            }
        });
    }

    /** 渲染已推送/保存的接口源列表: 点击切换生效, 长按删除 */
    private void renderApiSources() {
        if (apiSourcesContainer == null) return;
        apiSourcesContainer.removeAllViews();
        List<String> sources = ApiConfig.get().getSources();
        if (sources.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无推送的接口源, 可在上方输入或手机扫码推送多个接口");
            ScreenUtil.setTextSize(empty, R.dimen.sm_text_empty);
            empty.setTextColor(getColor(R.color.sm_text_dim));
            empty.setPadding(0, 6, 0, 6);
            apiSourcesContainer.addView(empty);
        }
        // 列表最前面放"+"按钮: 自己新增接口源(输入地址后立即保存并切换).
        // 放最前面保证源再多也能一眼看到, 且不会被横向滚动挤出屏幕.
        TextView add = (TextView) LayoutInflater.from(this).inflate(R.layout.item_tab, apiSourcesContainer, false);
        add.setText("＋ 新增");
        addFocus(add);
        add.setOnClickListener(v -> showAddSourceDialog());
        apiSourcesContainer.addView(add);
        // 一键校验接口源可用性
        TextView probe = (TextView) LayoutInflater.from(this).inflate(R.layout.item_tab, apiSourcesContainer, false);
        probe.setText(probingSources ? "校验中…" : "⚡ 校验");
        probe.setEnabled(!probingSources);
        addFocus(probe);
        probe.setOnClickListener(v -> probeAllSources());
        apiSourcesContainer.addView(probe);
        String active = ApiConfig.get().getApiUrl();
        // 已知失败的接口源降权排到后面
        for (final String url : com.seanming.player.util.SiteManager.orderSources(sources)) {
            final boolean isActive = url.equals(active);
            TextView tv = (TextView) LayoutInflater.from(this).inflate(R.layout.item_tab, apiSourcesContainer, false);
            // 单行横排: 省去协议前缀压缩宽度, ★ 标记当前生效源; 内置 assets 源显示友好名
            String label = url.startsWith("assets://")
                    ? (url.equals(ApiConfig.IOS_API_URL) ? "📦内置聚合源" : url)
                    : url.replaceFirst("^https?://", "");
            boolean failed = com.seanming.player.util.SiteManager.isSourceFailed(url);
            long latency = com.seanming.player.util.SiteManager.getSourceLatency(url);
            String extra = failed ? " ⚠" : (latency > 0 && !url.startsWith("assets://") ? " " + latency + "ms" : "");
            tv.setText((isActive ? "★ " : "") + label + extra);
            tv.setSelected(isActive);
            addFocus(tv);
            // 点击切换生效
            tv.setOnClickListener(v -> switchSource(url));
            // 长按删除
            tv.setOnLongClickListener(v -> {
                ApiConfig.get().removeSource(url);
                renderApiSources();
                Toast.makeText(SettingsActivity.this, "已删除接口源", Toast.LENGTH_SHORT).show();
                return true;
            });
            apiSourcesContainer.addView(tv);
        }
    }

    /** 弹窗新增接口源: 输入地址后入库并立即切换生效 */
    private void showAddSourceDialog() {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint("http://example.com/tvbox.json");
        et.setText(etApiUrl.getText());
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        et.setPadding(pad, pad, pad, pad);
        new AlertDialog.Builder(this)
                .setTitle("新增接口源")
                .setView(et)
                .setPositiveButton("添加并切换", (d, w) -> {
                    String url = et.getText().toString().trim();
                    if (url.isEmpty()) {
                        Toast.makeText(this, "请输入接口地址", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    etApiUrl.setText(url);
                    tvApiStatus.setText("切换中: " + url);
                    ApiConfig.get().addAndSelect(url, new ThreadUtils.Callback<Boolean>() {
                        @Override
                        public void onResult(Boolean ok) {
                            Toast.makeText(SettingsActivity.this, "已新增并切换接口源", Toast.LENGTH_SHORT).show();
                            refreshStatus();
                            renderApiSources();
                        }

                        @Override
                        public void onError(Throwable t) {
                            tvApiStatus.setText("加载失败: " + t.getMessage());
                            renderApiSources();
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 切换到指定接口源并重新加载 */
    private void switchSource(String url) {
        tvApiStatus.setText("切换中: " + url);
        ApiConfig.get().load(url, new ThreadUtils.Callback<Boolean>() {
            @Override
            public void onResult(Boolean ok) {
                com.seanming.player.util.SiteManager.markSourceResult(url, 1);
                com.seanming.player.util.DiagnosticLog.log("Api", "switch ok " + url);
                Toast.makeText(SettingsActivity.this, "接口切换成功", Toast.LENGTH_SHORT).show();
                refreshStatus();
                renderApiSources();
                renderSiteManage();
            }

            @Override
            public void onError(Throwable t) {
                com.seanming.player.util.SiteManager.markSourceResult(url, -1);
                com.seanming.player.util.DiagnosticLog.log("Api", "switch fail " + url, t);
                tvApiStatus.setText("切换失败: " + t.getMessage());
                renderApiSources();
            }
        });
    }

    /** 一键校验所有接口源: 显示每个源延迟, 失败源标 ⚠ 并降权 */
    private void probeAllSources() {
        if (probingSources) return;
        final List<String> sources = ApiConfig.get().getSources();
        if (sources.isEmpty()) {
            Toast.makeText(this, "暂无接口源可校验", Toast.LENGTH_SHORT).show();
            return;
        }
        probingSources = true;
        renderApiSources();
        Toast.makeText(this, "开始校验 " + sources.size() + " 个接口源…", Toast.LENGTH_SHORT).show();
        com.seanming.player.util.SiteManager.probeSources(this, sources,
                new com.seanming.player.util.SiteManager.ProbeCallback() {
            @Override
            public void onProgress(String url, long latencyMs, int done, int total) {
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    tvApiStatus.setText("校验接口源 " + done + "/" + total + "  " + url
                            + (latencyMs < 0 ? " (不可用)" : " (" + latencyMs + "ms)"));
                });
            }

            @Override
            public void onDone() {
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    probingSources = false;
                    renderApiSources();
                    // 统计可用/失败数
                    int bad = 0;
                    for (String s : sources) {
                        if (com.seanming.player.util.SiteManager.isSourceFailed(s)) bad++;
                    }
                    Toast.makeText(SettingsActivity.this,
                            bad == 0 ? "全部接口源可用" : ("校验完成, " + bad + " 个源不可用(已降权)"),
                            Toast.LENGTH_LONG).show();
                    com.seanming.player.util.DiagnosticLog.log("Api",
                            "probe done total=" + sources.size() + " bad=" + bad);
                });
            }
        });
    }

    private void refreshStatus() {
        String url = ApiConfig.get().getApiUrl();
        int count = ApiConfig.get().getSites().size();
        tvApiStatus.setText("当前接口: " + (url.isEmpty() ? "未配置" : url) + "  |  站点数: " + count);
    }

    // ================= 直播源(与接口源分开) =================

    /** 添加一个直播源并立即重新解析 */
    private void addLiveSource() {
        String url = etLiveUrl.getText().toString().trim();
        if (url.isEmpty()) {
            Toast.makeText(this, "请输入直播源地址", Toast.LENGTH_SHORT).show();
            return;
        }
        ApiConfig.get().addLiveSource(url);
        etLiveUrl.setText("");
        renderLiveSection();
        Toast.makeText(this, "已添加直播源, 正在重新加载", Toast.LENGTH_SHORT).show();
    }

    /** 渲染直播源列表(长按删除) + 是否跟随接口自带直播源的开关 */
    private void renderLiveSection() {
        if (liveSourcesContainer == null) return;
        liveSourcesContainer.removeAllViews();
        List<String> sources = ApiConfig.get().getLiveSources();
        if (sources.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无直播源, 可在下方输入添加");
            empty.setTextSize(22);
            empty.setTextColor(getColor(R.color.sm_text_dim));
            empty.setPadding(0, 6, 0, 6);
            liveSourcesContainer.addView(empty);
        } else {
            for (final String url : sources) {
                TextView tv = (TextView) LayoutInflater.from(this)
                        .inflate(R.layout.item_tab, liveSourcesContainer, false);
                // 单行横排: 省去协议前缀压缩宽度; 内置源显示为可读名称
                tv.setText(url.startsWith("assets://")
                        ? "内置央视频道(15 个频道, 每频道 3 条线路)"
                        : url.replaceFirst("^https?://", ""));
                addFocus(tv);
                tv.setOnLongClickListener(v -> {
                    ApiConfig.get().removeLiveSource(url);
                    renderLiveSection();
                    Toast.makeText(this, "已删除直播源, 正在重新加载", Toast.LENGTH_SHORT).show();
                    return true;
                });
                liveSourcesContainer.addView(tv);
            }
        }
        if (tvLiveStatus != null) {
            tvLiveStatus.setText("已保存的直播源: 长按删除; 列表内全部同时生效"
                    + "  |  接口自带: " + ApiConfig.get().getApiLiveCount() + " 条");
        }
        // 是否跟随接口自带的直播源
        if (liveUseApiContainer == null) return;
        liveUseApiContainer.removeAllViews();
        boolean useApi = ApiConfig.get().isLiveUseApi();
        final String[][] opts = {{"0", "不跟随"}, {"1", "跟随"}};
        for (String[] p : opts) {
            TextView tv = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, liveUseApiContainer, false);
            boolean sel = useApi == "1".equals(p[0]);
            tv.setText(p[1] + (sel ? " (当前)" : ""));
            tv.setSelected(sel);
            addFocus(tv);
            tv.setOnClickListener(v -> {
                ApiConfig.get().setLiveUseApi("1".equals(p[0]));
                renderLiveSection();
                Toast.makeText(this, "已更新, 正在重新加载直播源", Toast.LENGTH_SHORT).show();
            });
            liveUseApiContainer.addView(tv);
        }
    }

    /** 开机直接进入直播开关 */
    private void renderAutoLive() {
        if (autoLiveContainer == null) return;
        autoLiveContainer.removeAllViews();
        String current = PrefUtils.get(PrefUtils.K_AUTO_LIVE, "0");
        final String[][] opts = {{"0", "关闭"}, {"1", "开启"}};
        for (String[] p : opts) {
            TextView tv = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, autoLiveContainer, false);
            boolean sel = current.equals(p[0]);
            tv.setText(p[1] + (sel ? " (当前)" : ""));
            tv.setSelected(sel);
            addFocus(tv);
            tv.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_AUTO_LIVE, p[0]);
                renderAutoLive();
                Toast.makeText(this, "1".equals(p[0])
                        ? "已开启: 下次启动直接进入直播" : "已关闭: 启动进入首页",
                        Toast.LENGTH_SHORT).show();
            });
            autoLiveContainer.addView(tv);
        }
    }

    // ================= 站点管理: 隐藏 / 排序 =================

    private void renderSiteManage() {
        if (siteManageContainer == null) return;
        siteManageContainer.removeAllViews();
        List<com.seanming.player.bean.Site> raw = ApiConfig.get().getSites();
        if (raw == null || raw.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无站点, 请先加载接口源");
            ScreenUtil.setTextSize(empty, R.dimen.sm_text_empty);
            empty.setTextColor(getColor(R.color.sm_text_dim));
            empty.setPadding(0, 6, 0, 6);
            siteManageContainer.addView(empty);
            return;
        }
        // 按自定义顺序列出所有站点(含已隐藏, 已隐藏排后面)
        List<String> order = com.seanming.player.util.SiteManager.getOrder();
        final java.util.List<com.seanming.player.bean.Site> ordered = new java.util.ArrayList<>();
        for (String key : order) {
            for (com.seanming.player.bean.Site s : raw) {
                if (key.equals(s.getKey()) && !ordered.contains(s)) { ordered.add(s); break; }
            }
        }
        for (com.seanming.player.bean.Site s : raw) {
            if (!ordered.contains(s)) ordered.add(s);
        }
        final java.util.List<String> keys = new java.util.ArrayList<>();
        for (com.seanming.player.bean.Site s : ordered) keys.add(s.getKey());

        for (int i = 0; i < ordered.size(); i++) {
            final com.seanming.player.bean.Site s = ordered.get(i);
            final int idx = i;
            boolean hidden = com.seanming.player.util.SiteManager.isHidden(s.getKey());
            boolean failed = com.seanming.player.util.SiteManager.isSiteFailed(s.getKey());
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, 4, 0, 4);

            TextView name = new TextView(this);
            name.setText((hidden ? "🚫 " : "") + s.getName() + (failed ? " ⚠" : ""));
            ScreenUtil.setTextSize(name, R.dimen.sm_text_body);
            name.setTextColor(getColor(hidden ? R.color.sm_text_dim : R.color.sm_text));
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(name, lp);

            TextView btnHide = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, row, false);
            btnHide.setText(hidden ? "显示" : "隐藏");
            addFocus(btnHide);
            btnHide.setOnClickListener(v -> {
                com.seanming.player.util.SiteManager.setHidden(s.getKey(), !hidden);
                renderSiteManage();
            });
            row.addView(btnHide);

            TextView btnUp = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, row, false);
            btnUp.setText("↑");
            btnUp.setEnabled(idx > 0);
            addFocus(btnUp);
            btnUp.setOnClickListener(v -> {
                if (idx <= 0) return;
                java.util.Collections.swap(keys, idx, idx - 1);
                com.seanming.player.util.SiteManager.setOrder(keys);
                renderSiteManage();
            });
            row.addView(btnUp);

            TextView btnDown = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, row, false);
            btnDown.setText("↓");
            btnDown.setEnabled(idx < ordered.size() - 1);
            addFocus(btnDown);
            btnDown.setOnClickListener(v -> {
                if (idx >= ordered.size() - 1) return;
                java.util.Collections.swap(keys, idx, idx + 1);
                com.seanming.player.util.SiteManager.setOrder(keys);
                renderSiteManage();
            });
            row.addView(btnDown);

            siteManageContainer.addView(row);
        }
    }

    // ================= 配置备份与恢复 / 问题反馈 =================

    private void doBackup() {
        ThreadUtils.io(() -> {
            try {
                final com.seanming.player.util.BackupManager.ExportResult res =
                        com.seanming.player.util.BackupManager.export(this);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    final String json = res.json;
                    new AlertDialog.Builder(SettingsActivity.this)
                            .setTitle("备份成功")
                            .setMessage("备份文件已保存:\n" + res.file.getAbsolutePath()
                                    + "\n\n也可以复制备份内容到剪贴板(同样可用于恢复):")
                            .setPositiveButton("复制到剪贴板", (d, w) -> copyToClipboard("茗影院备份", json))
                            .setNegativeButton("关闭", null)
                            .show();
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    Toast.makeText(SettingsActivity.this, "备份失败: " + t.getMessage(),
                            Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void copyToClipboard(String label, String text) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text));
            Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败", Toast.LENGTH_SHORT).show();
        }
    }

    /** 恢复配置: 先选备份文件或剪贴板, 确认后应用并重新加载接口 */
    private void doRestore() {
        final List<java.io.File> files = com.seanming.player.util.BackupManager.listBackups(this);
        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                getSystemService(CLIPBOARD_SERVICE);
        boolean hasClip = cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null
                && cm.getPrimaryClip().getItemCount() > 0
                && cm.getPrimaryClip().getItemAt(0).getText() != null
                && cm.getPrimaryClip().getItemAt(0).getText().toString().trim().startsWith("{");
        final String clipJson = hasClip ? cm.getPrimaryClip().getItemAt(0).getText().toString() : null;

        final List<String> labels = new java.util.ArrayList<>();
        for (java.io.File f : files) labels.add("备份文件: " + f.getName());
        if (hasClip) labels.add("从剪贴板恢复");
        if (labels.isEmpty()) {
            Toast.makeText(this, "没有找到备份文件, 也可以先复制备份内容到剪贴板再恢复",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择要恢复的备份")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    try {
                        final String json = which < files.size()
                                ? com.seanming.player.util.BackupManager.readFile(files.get(which))
                                : clipJson;
                        String desc = com.seanming.player.util.BackupManager.describe(json);
                        new AlertDialog.Builder(SettingsActivity.this)
                                .setTitle("确认恢复配置")
                                .setMessage(desc + "\n\n恢复会覆盖相同项并合并收藏/历史(不会删除现有数据), 确定继续?")
                                .setPositiveButton("恢复", (dd, ww) -> applyRestore(json))
                                .setNegativeButton("取消", null)
                                .show();
                    } catch (Throwable t) {
                        Toast.makeText(SettingsActivity.this, "读取备份失败: " + t.getMessage(),
                                Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyRestore(final String json) {
        ThreadUtils.io(() -> {
            String summary;
            try {
                summary = com.seanming.player.util.BackupManager.restore(this, json);
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    if (!isFinishing()) Toast.makeText(SettingsActivity.this,
                            "恢复失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
                });
                return;
            }
            final String okSummary = summary;
            ApiConfig.get().reloadAfterRestore(new ThreadUtils.Callback<Boolean>() {
                @Override
                public void onResult(Boolean ok) {
                    runOnUiThread(() -> {
                        if (isFinishing()) return;
                        Toast.makeText(SettingsActivity.this, "配置已恢复: " + okSummary,
                                Toast.LENGTH_LONG).show();
                        refreshAfterRestore();
                    });
                }

                @Override
                public void onError(Throwable t) {
                    runOnUiThread(() -> {
                        if (isFinishing()) return;
                        Toast.makeText(SettingsActivity.this,
                                "设置已恢复, 但接口加载失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
                        refreshAfterRestore();
                    });
                }
            });
        });
    }

    private void refreshAfterRestore() {
        etApiUrl.setText(PrefUtils.get(PrefUtils.K_API_URL, ""));
        refreshStatus();
        renderApiSources();
        renderLiveSection();
        renderAutoLive();
        renderPlayToggles();
        renderDataSection();
        renderStyleSections();
        renderTextScale();
        renderSiteManage();
        renderSplashSettings();
        renderPlayerSection();
    }

    private void doExportFeedback() {
        final String path = com.seanming.player.util.DiagnosticLog.export(this);
        if (path == null) {
            Toast.makeText(this, "导出失败", Toast.LENGTH_SHORT).show();
            return;
        }
        final String text = com.seanming.player.util.DiagnosticLog.buildReport(this);
        new AlertDialog.Builder(this)
                .setTitle("问题反馈 / 诊断日志")
                .setMessage("已导出诊断日志到:\n" + path
                        + "\n\n把该文件发给开发者即可帮助定位问题; 也可以直接复制报告内容:")
                .setPositiveButton("复制报告", (d, w) -> copyToClipboard("茗影院诊断报告", text))
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 渲染播放器内核选择 (Exo/IJK) + IJK 解码模式 (硬解/软解) */
    private void renderPlayerSection() {
        playerContainer.removeAllViews();
        ijkDecoderContainer.removeAllViews();
        String current = PrefUtils.get(PrefUtils.K_PLAYER, PrefUtils.PLAYER_EXO);

        // Exo 按钮
        TextView tvExo = (TextView) LayoutInflater.from(this)
                .inflate(R.layout.item_tab, playerContainer, false);
        tvExo.setText("Exo" + (PrefUtils.PLAYER_EXO.equals(current) ? " (当前)" : ""));
        tvExo.setSelected(PrefUtils.PLAYER_EXO.equals(current));
        tvExo.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) {
                view.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
            } else {
                view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
            }
        });
        tvExo.setOnClickListener(v -> {
            PrefUtils.put(PrefUtils.K_PLAYER, PrefUtils.PLAYER_EXO);
            renderPlayerSection();
        });
        playerContainer.addView(tvExo);

        // IJK 按钮
        TextView tvIjk = (TextView) LayoutInflater.from(this)
                .inflate(R.layout.item_tab, playerContainer, false);
        tvIjk.setText("IJK" + (PrefUtils.PLAYER_IJK.equals(current) ? " (当前)" : ""));
        tvIjk.setSelected(PrefUtils.PLAYER_IJK.equals(current));
        tvIjk.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) {
                view.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
            } else {
                view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
            }
        });
        tvIjk.setOnClickListener(v -> {
            PrefUtils.put(PrefUtils.K_PLAYER, PrefUtils.PLAYER_IJK);
            renderPlayerSection();
        });
        playerContainer.addView(tvIjk);

        // IJK 解码模式子选项, 仅 IJK 选中时显示
        if (PrefUtils.PLAYER_IJK.equals(current)) {
            ijkDecoderContainer.setVisibility(View.VISIBLE);
            TextView label = new TextView(this);
            label.setText("IJK 解码模式");
            ScreenUtil.setTextSize(label, R.dimen.sm_text_label);
            label.setTextColor(getColor(R.color.sm_text));
            label.setTypeface(label.getTypeface());
            label.setPadding(0, 8, 0, 4);
            label.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            ijkDecoderContainer.addView(label);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            ijkDecoderContainer.addView(row);

            String mode = PrefUtils.get(PrefUtils.K_IJK_DECODER, PrefUtils.IJK_HARDWARE);
            TextView tvHw = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, row, false);
            tvHw.setText("硬解" + (PrefUtils.IJK_HARDWARE.equals(mode) ? " (当前)" : ""));
            tvHw.setSelected(PrefUtils.IJK_HARDWARE.equals(mode));
            tvHw.setOnFocusChangeListener((view, hasFocus) -> {
                if (hasFocus) {
                    view.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
                } else {
                    view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
                }
            });
            tvHw.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_IJK_DECODER, PrefUtils.IJK_HARDWARE);
                renderPlayerSection();
            });
            row.addView(tvHw);

            TextView tvSw = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, row, false);
            tvSw.setText("软解" + (PrefUtils.IJK_SOFTWARE.equals(mode) ? " (当前)" : ""));
            tvSw.setSelected(PrefUtils.IJK_SOFTWARE.equals(mode));
            tvSw.setOnFocusChangeListener((view, hasFocus) -> {
                if (hasFocus) {
                    view.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
                } else {
                    view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
                }
            });
            tvSw.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_IJK_DECODER, PrefUtils.IJK_SOFTWARE);
                renderPlayerSection();
            });
            row.addView(tvSw);
        } else {
            ijkDecoderContainer.setVisibility(View.GONE);
        }
    }

    // ================= 播放设置 / 数据设置 =================

    /** 渲染播放设置四组开关: 渲染方式 / 弹幕开关 / 循环播放 / P2P加速 */
    private void renderPlayToggles() {
        renderOpts(renderContainer, PrefUtils.K_RENDER, "texture",
                new String[][]{{"texture", "纹理渲染"}, {"surface", "表面渲染"}}, null);
        renderOpts(danmuToggleContainer, PrefUtils.K_DANMU_ON, "1",
                new String[][]{{"1", "弹幕开启"}, {"0", "弹幕关闭"}}, null);
        renderOpts(loopContainer, PrefUtils.K_LOOP, "0",
                new String[][]{{"1", "循环开启"}, {"0", "循环关闭"}}, null);
        renderOpts(p2pContainer, PrefUtils.K_P2P, "0",
                new String[][]{{"1", "P2P开启"}, {"0", "P2P关闭"}}, null);
    }

    /** 渲染一组开关按钮(对齐影视仓设置项): 选中高亮, 点击持久化并重绘 */
    private void renderOpts(LinearLayout container, String key, String defVal,
                            String[][] opts, Runnable after) {
        container.removeAllViews();
        String current = PrefUtils.get(key, defVal);
        for (String[] p : opts) {
            TextView tv = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, container, false);
            boolean sel = current.equals(p[0]);
            tv.setText(p[1] + (sel ? " (当前)" : ""));
            tv.setSelected(sel);
            addFocus(tv);
            tv.setOnClickListener(v -> {
                PrefUtils.put(key, p[0]);
                if (after != null) after.run();
                renderOpts(container, key, defVal, opts, after);
            });
            container.addView(tv);
        }
    }

    /** 渲染数据设置: 无痕浏览开关 + 清空搜索记录 / 播放历史 / 收藏, 均带确认弹窗 */
    private void renderDataSection() {
        dataContainer.removeAllViews();

        // ---- 无痕浏览开关 ----
        TextView label = new TextView(this);
        label.setText("无痕浏览 (开启后不记录搜索/播放等任何操作记录)");
        ScreenUtil.setTextSize(label, R.dimen.sm_text_label);
        label.setTextColor(getColor(R.color.sm_text));
        label.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        label.setPadding(0, 8, 0, 4);
        dataContainer.addView(label);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        dataContainer.addView(row);
        boolean incognito = "1".equals(PrefUtils.get(PrefUtils.K_INCOGNITO, "0"));
        final String[][] toggles = {{"0", "关闭"}, {"1", "开启"}};
        for (String[] p : toggles) {
            TextView tv = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, row, false);
            boolean sel = incognito == "1".equals(p[0]);
            tv.setText(p[1] + (sel ? " (当前)" : ""));
            tv.setSelected(sel);
            addFocus(tv);
            tv.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_INCOGNITO, p[0]);
                renderDataSection();
                Toast.makeText(this, "1".equals(p[0]) ? "无痕浏览已开启" : "无痕浏览已关闭",
                        Toast.LENGTH_SHORT).show();
            });
            row.addView(tv);
        }

        // ---- 数据清理按钮 ----
        addDataButton("清空搜索记录", () -> {
            PrefUtils.put(PrefUtils.K_SEARCH_HISTORY, "");
        });
        addDataButton("清空播放历史", () -> {
            AppDatabase.get(this).historyDao().clear();
        });
        addDataButton("清空收藏", () -> {
            AppDatabase.get(this).favoriteDao().clear();
        });

        // ---- 配置备份 / 恢复 ----
        TextView bkLabel = new TextView(this);
        bkLabel.setText("配置备份与恢复 (接口源 / 直播源 / 设置 / 收藏 / 历史)");
        ScreenUtil.setTextSize(bkLabel, R.dimen.sm_text_label);
        bkLabel.setTextColor(getColor(R.color.sm_text));
        bkLabel.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        bkLabel.setPadding(0, 16, 0, 4);
        dataContainer.addView(bkLabel);

        LinearLayout bkRow = new LinearLayout(this);
        bkRow.setOrientation(LinearLayout.HORIZONTAL);
        dataContainer.addView(bkRow);
        TextView btnBackup = (TextView) LayoutInflater.from(this)
                .inflate(R.layout.item_tab, bkRow, false);
        btnBackup.setText("备份配置");
        addFocus(btnBackup);
        btnBackup.setOnClickListener(v -> doBackup());
        bkRow.addView(btnBackup);
        TextView btnRestore = (TextView) LayoutInflater.from(this)
                .inflate(R.layout.item_tab, bkRow, false);
        btnRestore.setText("恢复配置");
        addFocus(btnRestore);
        btnRestore.setOnClickListener(v -> doRestore());
        bkRow.addView(btnRestore);

        // ---- 诊断日志 / 问题反馈 ----
        TextView fbLabel = new TextView(this);
        fbLabel.setText("问题反馈 (导出设备信息与最近错误日志到本机文件)");
        ScreenUtil.setTextSize(fbLabel, R.dimen.sm_text_label);
        fbLabel.setTextColor(getColor(R.color.sm_text));
        fbLabel.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        fbLabel.setPadding(0, 16, 0, 4);
        dataContainer.addView(fbLabel);
        TextView btnFeedback = (TextView) LayoutInflater.from(this)
                .inflate(R.layout.item_tab, dataContainer, false);
        btnFeedback.setText("导出诊断日志");
        addFocus(btnFeedback);
        btnFeedback.setOnClickListener(v -> doExportFeedback());
        dataContainer.addView(btnFeedback);
    }

    /** 生成一个数据清理按钮(确认后执行) */
    private void addDataButton(String text, Runnable action) {
        TextView tv = (TextView) LayoutInflater.from(this)
                .inflate(R.layout.item_tab, dataContainer, false);
        tv.setText(text);
        addFocus(tv);
        tv.setOnClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setTitle("确认")
                    .setMessage("确定要" + text + "吗?")
                    .setPositiveButton("确定", (d, w) -> {
                        action.run();
                        Toast.makeText(this, text + "完成", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });
        dataContainer.addView(tv);
    }

    // ================= 播放样式设置 =================

    /** 渲染弹幕默认样式 / 字幕样式 / 播放列表布局 三组选项 */
    private void renderStyleSections() {
        renderDanmuStyle();
        renderSubtitleStyle();
        renderPlaylistLayout();
    }

    /** 弹幕默认样式: 字号 / 速度两档快捷预设 */
    private void renderDanmuStyle() {
        danmuStyleContainer.removeAllViews();
        final String[][] presets = {
                {"小/稍快", "20", "1.2"},
                {"标准", "24", "1.0"},
                {"大字/舒缓", "30", "0.8"},
        };
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        danmuStyleContainer.addView(row);
        for (String[] p : presets) {
            TextView tv = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, row, false);
            final String size = p[1], spd = p[2];
            boolean current = PrefUtils.get(PrefUtils.K_DANMU_SIZE, "24").equals(size)
                    && PrefUtils.get(PrefUtils.K_DANMU_SPEED, "1.0").equals(spd);
            tv.setText(p[0] + (current ? " (当前)" : ""));
            tv.setSelected(current);
            tv.setOnFocusChangeListener((view, hasFocus) -> {
                if (hasFocus) {
                    view.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
                } else {
                    view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
                }
            });
            tv.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_DANMU_SIZE, size);
                PrefUtils.put(PrefUtils.K_DANMU_SPEED, spd);
                renderDanmuStyle();
            });
            row.addView(tv);
        }
    }

    /** 字幕样式: 字号(小/标准/大) + 颜色(白/黄/青) */
    private void renderSubtitleStyle() {
        subtitleStyleContainer.removeAllViews();

        LinearLayout sizeRow = new LinearLayout(this);
        sizeRow.setOrientation(LinearLayout.HORIZONTAL);
        subtitleStyleContainer.addView(sizeRow);
        final String[][] sizes = {{"小", "28"}, {"标准", "34"}, {"大", "40"}};
        for (String[] p : sizes) {
            TextView tv = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, sizeRow, false);
            final String v = p[1];
            boolean current = PrefUtils.get(PrefUtils.K_SUBTITLE_SIZE, "34").equals(v);
            tv.setText(p[0] + (current ? " (当前)" : ""));
            tv.setSelected(current);
            addFocus(tv);
            tv.setOnClickListener(v2 -> {
                PrefUtils.put(PrefUtils.K_SUBTITLE_SIZE, v);
                renderSubtitleStyle();
            });
            sizeRow.addView(tv);
        }

        LinearLayout colorRow = new LinearLayout(this);
        colorRow.setOrientation(LinearLayout.HORIZONTAL);
        subtitleStyleContainer.addView(colorRow);
        final String[][] colors = {{"白色", "#FFFFFF"}, {"亮黄", "#FFEB3B"}, {"青色", "#4FC3F7"}};
        for (String[] p : colors) {
            TextView tv = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, colorRow, false);
            final String v = p[1];
            boolean current = PrefUtils.get(PrefUtils.K_SUBTITLE_COLOR, "#FFFFFF").equalsIgnoreCase(v);
            tv.setText(p[0] + (current ? " (当前)" : ""));
            tv.setSelected(current);
            addFocus(tv);
            tv.setOnClickListener(v2 -> {
                PrefUtils.put(PrefUtils.K_SUBTITLE_COLOR, v);
                renderSubtitleStyle();
            });
            colorRow.addView(tv);
        }
    }

    /** 全局文字大小: 标准 / 偏大 / 超大 */
    private void renderTextScale() {
        if (textScaleContainer == null) return;
        textScaleContainer.removeAllViews();
        final String[][] opts = {{"0", "标准"}, {"1", "偏大"}, {"2", "超大"}};
        String current = PrefUtils.get(PrefUtils.K_TEXT_SCALE, "0");
        for (String[] p : opts) {
            TextView tv = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, textScaleContainer, false);
            boolean sel = current.equals(p[0]);
            tv.setText(p[1] + (sel ? " (当前)" : ""));
            tv.setSelected(sel);
            addFocus(tv);
            tv.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_TEXT_SCALE, p[0]);
                renderTextScale();
            });
            textScaleContainer.addView(tv);
        }
        // 预览取样文字随缩放即时变化
        if (tvTextScaleSample != null) {
            TextScaleUtil.applyDimen(tvTextScaleSample, R.dimen.sm_text_label);
        }
    }

    /** 开屏页: 情话开关 / 自定义情话 / 背景图 URL */
    private void renderSplashSettings() {
        if (splashContainer == null) return;
        splashContainer.removeAllViews();
        boolean poemOn = !"0".equals(PrefUtils.get(PrefUtils.K_SPLASH_POEM_ON, "1"));

        // ---- 情话开关 ----
        TextView label = new TextView(this);
        label.setText("情话展示");
        ScreenUtil.setTextSize(label, R.dimen.sm_text_label);
        label.setTextColor(getColor(R.color.sm_text));
        label.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        label.setPadding(0, 8, 0, 4);
        splashContainer.addView(label);

        LinearLayout onRow = new LinearLayout(this);
        onRow.setOrientation(LinearLayout.HORIZONTAL);
        splashContainer.addView(onRow);
        final String[][] toggles = {{"1", "开启"}, {"0", "关闭"}};
        for (String[] p : toggles) {
            TextView tv = (TextView) LayoutInflater.from(this).inflate(R.layout.item_tab, onRow, false);
            boolean sel = poemOn == "1".equals(p[0]);
            tv.setText(p[1] + (sel ? " (当前)" : ""));
            tv.setSelected(sel);
            addFocus(tv);
            tv.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_SPLASH_POEM_ON, p[0]);
                renderSplashSettings();
            });
            onRow.addView(tv);
        }

        // ---- 自定义情话 ----
        if (poemOn) {
            TextView label2 = new TextView(this);
            label2.setText("自定义情话 (每行一句, 留空为默认)");
            ScreenUtil.setTextSize(label2, R.dimen.sm_text_label);
            label2.setTextColor(getColor(R.color.sm_text));
            label2.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            label2.setPadding(0, 16, 0, 4);
            splashContainer.addView(label2);

            android.widget.EditText etPoem = new android.widget.EditText(this);
            etPoem.setText(PrefUtils.get(PrefUtils.K_SPLASH_POEM, ""));
            etPoem.setHint("示例: 山野万里\n藏在我心里的温柔➟");
            ScreenUtil.setTextSize(etPoem, R.dimen.sm_text_label);
            etPoem.setTextColor(getColor(R.color.sm_text));
            etPoem.setHintTextColor(getColor(R.color.sm_text_dim));
            etPoem.setGravity(android.view.Gravity.TOP | android.view.Gravity.LEFT);
            etPoem.setLines(5);
            etPoem.setBackground(getDrawable(R.drawable.bg_search_box));
            etPoem.setPadding(24, 24, 24, 24);
            splashContainer.addView(etPoem);

            LinearLayout row2 = new LinearLayout(this);
            row2.setOrientation(LinearLayout.HORIZONTAL);
            row2.setPadding(0, 12, 0, 0);
            splashContainer.addView(row2);
            TextView btnSavePoem = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, row2, false);
            btnSavePoem.setText("保存情话");
            addFocus(btnSavePoem);
            btnSavePoem.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_SPLASH_POEM, etPoem.getText().toString().trim());
                Toast.makeText(this, "情话已保存", Toast.LENGTH_SHORT).show();
            });
            row2.addView(btnSavePoem);

            TextView btnResetPoem = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, row2, false);
            btnResetPoem.setText("恢复默认");
            addFocus(btnResetPoem);
            btnResetPoem.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_SPLASH_POEM, "");
                etPoem.setText("");
                Toast.makeText(this, "已恢复默认情话", Toast.LENGTH_SHORT).show();
            });
            row2.addView(btnResetPoem);
        }

        // ---- 语音播报开关 ----
        boolean ttsOn = !"0".equals(PrefUtils.get(PrefUtils.K_SPLASH_TTS_ON, "1"));

        TextView labelTts = new TextView(this);
        labelTts.setText("开屏语音播报 (进入 App 时朗读一句)");
        ScreenUtil.setTextSize(labelTts, R.dimen.sm_text_label);
        labelTts.setTextColor(getColor(R.color.sm_text));
        labelTts.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        labelTts.setPadding(0, 16, 0, 4);
        splashContainer.addView(labelTts);

        LinearLayout ttsRow = new LinearLayout(this);
        ttsRow.setOrientation(LinearLayout.HORIZONTAL);
        splashContainer.addView(ttsRow);
        for (String[] p : toggles) {
            TextView tv = (TextView) LayoutInflater.from(this).inflate(R.layout.item_tab, ttsRow, false);
            boolean sel = ttsOn == "1".equals(p[0]);
            tv.setText(p[1] + (sel ? " (当前)" : ""));
            tv.setSelected(sel);
            addFocus(tv);
            tv.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_SPLASH_TTS_ON, p[0]);
                renderSplashSettings();
            });
            ttsRow.addView(tv);
        }

        // ---- 自定义播报内容 ----
        if (ttsOn) {
            TextView labelTtsText = new TextView(this);
            labelTtsText.setText("自定义播报内容 (留空则播报: " + getString(R.string.tts_greeting) + ")");
            ScreenUtil.setTextSize(labelTtsText, R.dimen.sm_text_label);
            labelTtsText.setTextColor(getColor(R.color.sm_text));
            labelTtsText.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            labelTtsText.setPadding(0, 16, 0, 4);
            splashContainer.addView(labelTtsText);

            android.widget.EditText etTts = new android.widget.EditText(this);
            etTts.setText(PrefUtils.get(PrefUtils.K_SPLASH_TTS_TEXT, ""));
            etTts.setHint("示例: 欢迎回家, 茗雅");
            ScreenUtil.setTextSize(etTts, R.dimen.sm_text_label);
            etTts.setTextColor(getColor(R.color.sm_text));
            etTts.setHintTextColor(getColor(R.color.sm_text_dim));
            etTts.setSingleLine(true);
            etTts.setBackground(getDrawable(R.drawable.bg_search_box));
            etTts.setPadding(24, 24, 24, 24);
            splashContainer.addView(etTts);

            LinearLayout rowTts = new LinearLayout(this);
            rowTts.setOrientation(LinearLayout.HORIZONTAL);
            rowTts.setPadding(0, 12, 0, 0);
            splashContainer.addView(rowTts);
            TextView btnSaveTts = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, rowTts, false);
            btnSaveTts.setText("保存播报内容");
            addFocus(btnSaveTts);
            btnSaveTts.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_SPLASH_TTS_TEXT, etTts.getText().toString().trim());
                Toast.makeText(this, "播报内容已保存, 下次打开 App 生效", Toast.LENGTH_SHORT).show();
            });
            rowTts.addView(btnSaveTts);

            TextView btnResetTts = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, rowTts, false);
            btnResetTts.setText("恢复默认");
            addFocus(btnResetTts);
            btnResetTts.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_SPLASH_TTS_TEXT, "");
                etTts.setText("");
                Toast.makeText(this, "已恢复默认播报内容", Toast.LENGTH_SHORT).show();
            });
            rowTts.addView(btnResetTts);
        }

        // ---- 背景图 ----
        TextView label3 = new TextView(this);
        label3.setText("背景图 URL (留空为默认渐变)");
        ScreenUtil.setTextSize(label3, R.dimen.sm_text_label);
        label3.setTextColor(getColor(R.color.sm_text));
        label3.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        label3.setPadding(0, 16, 0, 4);
        splashContainer.addView(label3);

        android.widget.EditText etBg = new android.widget.EditText(this);
        etBg.setText(PrefUtils.get(PrefUtils.K_SPLASH_BG, ""));
        etBg.setHint("如 https://xxxx/photo.jpg");
        ScreenUtil.setTextSize(etBg, R.dimen.sm_text_label);
        etBg.setTextColor(getColor(R.color.sm_text));
        etBg.setHintTextColor(getColor(R.color.sm_text_dim));
        etBg.setSingleLine(true);
        etBg.setBackground(getDrawable(R.drawable.bg_search_box));
        etBg.setPadding(24, 24, 24, 24);
        splashContainer.addView(etBg);

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        row3.setPadding(0, 12, 0, 0);
        splashContainer.addView(row3);
        TextView btnBg = (TextView) LayoutInflater.from(this).inflate(R.layout.item_tab, row3, false);
        btnBg.setText("保存背景图");
        addFocus(btnBg);
        btnBg.setOnClickListener(v -> {
            PrefUtils.put(PrefUtils.K_SPLASH_BG, etBg.getText().toString().trim());
            Toast.makeText(this, "背景图已保存", Toast.LENGTH_SHORT).show();
        });
        row3.addView(btnBg);

        TextView btnClearBg = (TextView) LayoutInflater.from(this).inflate(R.layout.item_tab, row3, false);
        btnClearBg.setText("清除背景");
        addFocus(btnClearBg);
        btnClearBg.setOnClickListener(v -> {
            PrefUtils.put(PrefUtils.K_SPLASH_BG, "");
            etBg.setText("");
            Toast.makeText(this, "已清除背景图", Toast.LENGTH_SHORT).show();
        });
        row3.addView(btnClearBg);
    }

    /** 播放列表布局: 网格(平铺) / 垂直列表 */
    private void renderPlaylistLayout() {
        playlistContainer.removeAllViews();
        String current = PrefUtils.get(PrefUtils.K_PLAYLIST_LAYOUT, "grid");
        final String[][] opts = {{"grid", "网格(平铺)"}, {"column", "垂直列表"}};
        for (String[] p : opts) {
            TextView tv = (TextView) LayoutInflater.from(this)
                    .inflate(R.layout.item_tab, playlistContainer, false);
            boolean sel = current.equals(p[0]);
            tv.setText(p[1] + (sel ? " (当前)" : ""));
            tv.setSelected(sel);
            addFocus(tv);
            tv.setOnClickListener(v -> {
                PrefUtils.put(PrefUtils.K_PLAYLIST_LAYOUT, p[0]);
                renderPlaylistLayout();
            });
            playlistContainer.addView(tv);
        }
    }

    /** 统一焦点缩放动画 */
    private void addFocus(View v) {
        v.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) {
                view.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
            } else {
                view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
            }
        });
    }
}
