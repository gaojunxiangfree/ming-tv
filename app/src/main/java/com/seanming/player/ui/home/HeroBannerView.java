package com.seanming.player.ui.home;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.seanming.player.R;
import com.seanming.player.bean.Vod;

import java.util.ArrayList;
import java.util.List;

/**
 * 首页顶部推荐轮播(参考芒果TV):
 * 大图 + 底部渐变 + 片名/年份地区 + 橙色「播放」按钮 + 页码点.
 *
 * 遥控器: 聚焦后左右键翻页, OK 进详情; 每 8 秒自动翻页(手动翻页后重新计时).
 * 只做展示与选择, 不带播放逻辑 —— 点击统一回调给首页去开详情页.
 */
public class HeroBannerView extends FrameLayout {

    public interface OnBannerClickListener {
        void onBannerClick(Vod vod);
    }

    private final List<Vod> items = new ArrayList<>();
    private int index = 0;
    private ImageView ivHero;
    private TextView tvTitle;
    private TextView tvSub;
    private LinearLayout dots;
    private View focusRing;
    private OnBannerClickListener listener;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable autoNext = new Runnable() {
        @Override
        public void run() {
            if (items.size() > 1) {
                show(index + 1);
                handler.postDelayed(this, 8000);
            }
        }
    };

    public HeroBannerView(Context context) {
        this(context, null);
    }

    public HeroBannerView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        LayoutInflater.from(context).inflate(R.layout.view_home_hero, this, true);
        ivHero = findViewById(R.id.ivHero);
        tvTitle = findViewById(R.id.tvHeroTitle);
        tvSub = findViewById(R.id.tvHeroSub);
        dots = findViewById(R.id.heroDots);
        focusRing = findViewById(R.id.heroFocusRing);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setOnClickListener(v -> {
            Vod cur = current();
            if (cur != null && listener != null) listener.onBannerClick(cur);
        });
    }

    public void setOnBannerClickListener(OnBannerClickListener l) {
        this.listener = l;
    }

    /** 设置推荐位; 为空则整个组件隐藏 */
    public void setItems(List<Vod> list) {
        items.clear();
        if (list != null) {
            for (Vod v : list) {
                if (v != null && v.vod_name != null) items.add(v);
                if (items.size() >= 6) break;   // 轮播最多 6 条, 再多价值不大
            }
        }
        handler.removeCallbacks(autoNext);
        if (items.isEmpty()) {
            setVisibility(GONE);
            return;
        }
        setVisibility(VISIBLE);
        show(0);
        if (items.size() > 1) handler.postDelayed(autoNext, 8000);
    }

    private Vod current() {
        return items.isEmpty() ? null : items.get(index % items.size());
    }

    private void show(int i) {
        if (items.isEmpty()) return;
        int size = items.size();
        index = ((i % size) + size) % size;
        Vod v = items.get(index);
        tvTitle.setText(v.vod_name == null ? "" : v.vod_name);
        StringBuilder sub = new StringBuilder();
        appendPart(sub, v.vod_year);
        appendPart(sub, v.vod_area);
        appendPart(sub, v.vod_remarks);
        tvSub.setText(sub.toString());
        Glide.with(this).load(v.vod_pic).centerCrop().into(ivHero);
        buildDots();
    }

    private static void appendPart(StringBuilder sb, String part) {
        if (part == null || part.trim().isEmpty()) return;
        if (sb.length() > 0) sb.append(" · ");
        sb.append(part.trim());
    }

    private void buildDots() {
        if (dots == null) return;
        dots.removeAllViews();
        if (items.size() <= 1) return;
        int d = Math.round(getResources().getDisplayMetrics().density);
        int dot = Math.round(6 * d);
        int gap = Math.round(5 * d);
        for (int i = 0; i < items.size(); i++) {
            View dotView = new View(getContext());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dot, dot);
            lp.setMargins(gap, 0, gap, 0);
            dotView.setLayoutParams(lp);
            dotView.setBackgroundResource(i == index
                    ? R.drawable.bg_dot_active : R.drawable.bg_dot_normal);
            dots.addView(dotView);
        }
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        if (focusRing != null) focusRing.setVisibility(gainFocus ? VISIBLE : GONE);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (items.size() > 1) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                show(index - 1);
                restartAuto();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                show(index + 1);
                restartAuto();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void restartAuto() {
        handler.removeCallbacks(autoNext);
        if (items.size() > 1) handler.postDelayed(autoNext, 8000);
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacks(autoNext);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        restartAuto();
    }
}
