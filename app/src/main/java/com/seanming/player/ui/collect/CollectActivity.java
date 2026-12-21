package com.seanming.player.ui.collect;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.seanming.player.R;
import com.seanming.player.bean.Vod;
import com.seanming.player.data.AppDatabase;
import com.seanming.player.data.Favorite;
import com.seanming.player.ui.adapter.FavoriteAdapter;
import com.seanming.player.ui.detail.DetailActivity;

import java.util.List;

/** 收藏页: 展示收藏列表, 点击打开详情, 支持取消收藏/清空 */
public class CollectActivity extends AppCompatActivity {

    private FavoriteAdapter adapter;
    private TextView tvStatus;
    private TextView btnCheckUpdate;
    private TextView btnSort;
    private List<Favorite> items;
    /** 排序方式: 0=最近收藏 1=名称 2=有更新优先 */
    private int sortMode = 0;
    private boolean checking = false;
    private static final String K_COLLECT_SORT = "collect_sort_mode";

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_collect);

        tvStatus = findViewById(R.id.tvStatus);
        RecyclerView rv = findViewById(R.id.rvCollect);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new FavoriteAdapter();
        rv.setAdapter(adapter);

        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnClear).setOnClickListener(v -> confirmClear());
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate);
        btnSort = findViewById(R.id.btnSort);
        btnCheckUpdate.setOnClickListener(v -> checkUpdates(true));
        btnSort.setOnClickListener(v -> cycleSort());
        setupFocusAnim(findViewById(R.id.btnBack));
        setupFocusAnim(findViewById(R.id.btnClear));
        setupFocusAnim(btnCheckUpdate);
        setupFocusAnim(btnSort);

        adapter.setOnItemClickListener(new FavoriteAdapter.OnItemClickListener() {
            @Override
            public void onClick(Favorite favorite) {
                openDetail(favorite);
            }
            @Override
            public void onDelete(Favorite favorite) {
                AppDatabase.get(CollectActivity.this).favoriteDao().remove(favorite.id);
                reload();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        sortMode = com.seanming.player.util.PrefUtils.getInt(K_COLLECT_SORT, 0);
        updateSortLabel();
        reload();
        // 每 6 小时自动检测一次更新(有收藏时)
        if (!checking && items != null && !items.isEmpty()
                && com.seanming.player.util.FavoriteUpdateChecker.shouldAutoCheck()) {
            checkUpdates(false);
        }
    }

    private void updateSortLabel() {
        if (btnSort == null) return;
        btnSort.setText(sortMode == 1 ? "排序: 名称" : (sortMode == 2 ? "排序: 更新" : "排序: 最近"));
    }

    private void cycleSort() {
        sortMode = (sortMode + 1) % 3;
        com.seanming.player.util.PrefUtils.putInt(K_COLLECT_SORT, sortMode);
        updateSortLabel();
        reload();
    }

    private void applySort() {
        if (items == null) return;
        if (sortMode == 1) {
            java.util.Collections.sort(items, (a, b) -> {
                String na = a.vodName == null ? "" : a.vodName;
                String nb = b.vodName == null ? "" : b.vodName;
                return na.compareToIgnoreCase(nb);
            });
        } else if (sortMode == 2) {
            java.util.Collections.sort(items, (a, b) -> {
                boolean ua = com.seanming.player.util.FavoriteUpdateChecker.hasUpdate(a.id);
                boolean ub = com.seanming.player.util.FavoriteUpdateChecker.hasUpdate(b.id);
                if (ua != ub) return ua ? -1 : 1;
                return Long.compare(b.createTime, a.createTime);
            });
        } else {
            java.util.Collections.sort(items, (a, b) -> Long.compare(b.createTime, a.createTime));
        }
    }

    private void reload() {
        items = AppDatabase.get(this).favoriteDao().all();
        applySort();
        adapter.submit(items);
        if (items == null || items.isEmpty()) {
            tvStatus.setText("暂无收藏");
            tvStatus.setVisibility(View.VISIBLE);
        } else {
            tvStatus.setVisibility(View.GONE);
        }
    }

    /** 检查收藏更新; manual=true 时给出提示 */
    private void checkUpdates(final boolean manual) {
        if (checking || items == null || items.isEmpty()) {
            if (manual) android.widget.Toast.makeText(this, "暂无收藏", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        checking = true;
        btnCheckUpdate.setEnabled(false);
        btnCheckUpdate.setText("检测中...");
        final List<Favorite> snapshot = new java.util.ArrayList<>(items);
        com.seanming.player.util.FavoriteUpdateChecker.checkAll(snapshot,
                new com.seanming.player.util.FavoriteUpdateChecker.Callback() {
            @Override
            public void onProgress(int done, int total) {
                if (isFinishing()) return;
                btnCheckUpdate.setText("检测中 " + done + "/" + total);
            }

            @Override
            public void onDone(int updatedCount, int failedCount) {
                checking = false;
                if (isFinishing()) return;
                btnCheckUpdate.setEnabled(true);
                btnCheckUpdate.setText("检查更新");
                reload();
                if (updatedCount > 0) {
                    tvStatus.setVisibility(View.GONE);
                    android.widget.Toast.makeText(CollectActivity.this,
                            "发现 " + updatedCount + " 部收藏有更新", android.widget.Toast.LENGTH_LONG).show();
                } else if (manual) {
                    android.widget.Toast.makeText(CollectActivity.this,
                            failedCount > 0 ? "检测完成, 部分站点暂时无法访问" : "全部收藏已是最新",
                            android.widget.Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    /** 打开详情页(siteKey 是 transient 字段, 单独传) */
    private void openDetail(Favorite f) {
        Vod vod = new Vod();
        vod.vod_id = f.vodId;
        vod.vod_name = f.vodName;
        vod.vod_pic = f.vodPic;
        vod.siteKey = f.siteKey;
        Intent i = new Intent(this, DetailActivity.class);
        i.putExtra("vod", vod);
        i.putExtra("siteKey", f.siteKey);
        startActivity(i);
    }

    private void confirmClear() {
        if (items == null || items.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle("清空收藏")
                .setMessage("确定清空全部收藏？")
                .setPositiveButton("清空", (d, w) -> {
                    AppDatabase.get(this).favoriteDao().clear();
                    reload();
                    com.seanming.player.util.PrefUtils.removePrefix("fav_");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void setupFocusAnim(View view) {
        if (view == null) return;
        view.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                v.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
            } else {
                v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
            }
        });
    }
}
