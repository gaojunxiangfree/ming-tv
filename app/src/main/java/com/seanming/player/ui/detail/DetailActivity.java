package com.seanming.player.ui.detail;

import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.seanming.player.R;
import com.seanming.player.api.ApiConfig;
import com.seanming.player.bean.Result;
import com.seanming.player.bean.Site;
import com.seanming.player.bean.Vod;
import com.seanming.player.data.AppDatabase;
import com.seanming.player.data.Favorite;
import com.seanming.player.data.HistoryRecord;
import com.seanming.player.spider.SpiderManager;
import com.seanming.player.ui.adapter.EpisodeAdapter;
import com.seanming.player.ui.search.FastSearchActivity;
import com.seanming.player.ui.play.ExoKernel;
import com.seanming.player.ui.play.IjkKernel;
import com.seanming.player.ui.play.PlayActivity;
import com.seanming.player.ui.play.PlayerKernel;
import com.seanming.player.ui.play.PlayerSession;
import com.seanming.player.ui.play.PlayUrlResolver;
import com.seanming.player.util.ThreadUtils;
import com.seanming.player.util.ScreenUtil;
import com.seanming.player.util.ImageUtil;
import com.seanming.player.util.PrefUtils;
import com.seanming.player.util.TextScaleUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 详情页: 海报 + 简介 + 线路/选集 */
public class DetailActivity extends AppCompatActivity {

    private Vod vod;
    private Site site;
    private TextView tvName, tvMeta, tvContent, btnFavorite;
    private TextView btnReverse, btnContentToggle;
    private ImageView ivPoster;
    private LinearLayout episodeContainer;
    private boolean favorited;
    private String currentFlag;
    private List<Vod.Episode> currentEpisodes = new ArrayList<>();
    /** 当前选集网格视图(切换线路/倒序时先移除旧网格, 避免叠加) */
    private RecyclerView episodeGrid;
    /** 选集页码范围收纳: 每 30 集为一组(1-30 / 31-60 ...) */
    private static final int EPISODE_RANGE_SIZE = 30;
    /** 页码范围行(切换线路/倒序时重建, 需先从容器移除) */
    private HorizontalScrollView episodeRangeScroll;
    /** 选集倒序显示(影视仓"倒序"按钮) */
    private boolean episodesReversed = false;
    /** 简介是否展开(影视仓"内容简介"折叠开关) */
    private boolean contentExpanded = false;
    /** 是否从历史记录进入, 用于加载完剧集后自动续播 */
    private boolean resumeFromHistory;
    /** 当前选中的集下标(相对 currentEpisodes): 「播放」/小窗全屏/返回后再播都以它为准 */
    private int currentEpisodeIndex;
    /** 小窗当前已加载的集下标; -1 表示还没有成功加载 */
    private volatile int previewEpisodeIndex = -1;
    /** 选集适配器, 用于同步选中高亮 */
    private EpisodeAdapter episodeAdapter;
    /** 线路 tab 文本(测速后回填延迟, 选中态用 tag 判断) */
    private final Map<String, TextView> flagTabViews = new java.util.HashMap<>();
    /** 用户手动选过线路: 测速结果不再自动覆盖 */
    private boolean flagChosenByUser;
    /** 线路测速代次: 忽略过期的测速回调 */
    private int speedTestGen = 0;

    // ---- 小窗预览 ----
    private android.widget.FrameLayout previewFrame;
    private TextView tvPreviewHint;
    private PlayerKernel previewKernel;
    private String previewUrl;
    private Map<String, String> previewHeaders;
    /** 点小窗进全屏前暂停预览, 返回后从这里续播 */
    private long previewPausePos;
    /** 全屏播放期间预览是否曾播放(用于返回后自动续播) */
    private boolean previewStarted;
    /** 离开页面(进全屏/切后台)时小窗是否正在播放, 返回后据此续播 */
    private boolean previewWasPlaying;
    /** 小窗是否已从 Exo 回退到 IJK(只回退一次, 避免死循环) */
    private boolean previewFellBack;
    /** 小窗解析代次: 切换线路/选集会重新解析, 旧请求回来时直接丢弃, 避免起两个播放器叠音 */
    private int previewGen;
    /** 正在打开全屏页: 防止连点小窗重复 startActivity */
    private boolean openingFullscreen;
    /** 全屏页是否仍在前台(打开到返回之间): 这段时间内绝不创建/恢复小窗播放器 */
    private boolean fullscreenActive;
    /** 打开全屏页的请求码: 返回时在 onActivityResult 里重建小窗并续播 */
    private static final int REQ_PLAY = 1001;
    /** 页面是否在前台: 小窗只在前台出声, 后台/全屏期间绝不起播(否则与全屏叠音) */
    private boolean foreground = true;
    /** 小窗已就绪但当时不在前台, 等回到前台再起播 */
    private boolean previewPendingPlay;
    /** 全屏播放期间定时把小窗定位到全屏播放位置, 提前缓冲分片 */
    private final android.os.Handler previewSyncHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable previewSyncRunnable = new Runnable() {
        @Override
        public void run() {
            if (!previewWasPlaying || previewKernel == null) return;
            long target = PlayActivity.lastPlayPosition;
            if (target > 0 && Math.abs(target - previewKernel.getPosition()) > 3000) {
                previewKernel.seekTo(target);
            }
            previewSyncHandler.postDelayed(this, 6000);
        }
    };

    /** 竖屏适配是否已应用: 布局每次变化都会回调, 避免重复设置 */
    private boolean portraitApplied;

    /**
     * 手机竖屏时把小窗改成占满屏宽的 16:9 卡片, 信息区移到下方.
     * 不用 layout-port 限定符 / configuration 判断: 部分机型与模拟器下
     * 这些值会和真实窗口方向不一致(实测 1080x1920 的窗口被报成横屏),
     * 这里直接按布局完成后的实际宽高判断, 最可靠.
     *
     * 注意: 不能只在 onCreate 后 post 一次 —— Activity 重建/旋转过程中
     * 第一次布局可能是旧的横屏尺寸(实测 1920x1080), 只测一次会永远按横屏处理,
     * 竖屏页面就渲染成空白. 改为监听布局变化, 等真实竖屏尺寸出现后再应用.
     */
    private void adaptLayoutForPortrait() {
        View root = findViewById(android.R.id.content);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            int h = b - t;
            if (w <= 0 || h <= 0 || w >= h) return; // 横屏/大屏保持原样
            if (portraitApplied) return;
            android.util.Log.i("DetailActivity", "adapt layout w=" + w + " h=" + h);
            applyPortraitLayout(w);
        });
    }

    private void applyPortraitLayout(int w) {
        android.widget.LinearLayout card = findViewById(R.id.detailCard);
        View wrap = findViewById(R.id.posterWrap);
        View info = findViewById(R.id.infoPanel);
        if (card == null || wrap == null || info == null) return;
        portraitApplied = true;
        card.setOrientation(android.widget.LinearLayout.VERTICAL);
        float d = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout.LayoutParams lp =
                (android.widget.LinearLayout.LayoutParams) wrap.getLayoutParams();
        lp.width = android.widget.LinearLayout.LayoutParams.MATCH_PARENT;
        lp.height = Math.round(w * 9f / 16f);
        wrap.setLayoutParams(lp);
        android.widget.LinearLayout.LayoutParams ip =
                (android.widget.LinearLayout.LayoutParams) info.getLayoutParams();
        ip.width = android.widget.LinearLayout.LayoutParams.MATCH_PARENT;
        ip.weight = 0;
        ip.leftMargin = 0;
        ip.topMargin = Math.round(12 * d);
        info.setLayoutParams(ip);
        // 竖屏: 把简介挪到操作按钮下方, 保证「播放」在首屏可见
        // (原来简介在按钮上方, 长简介会把按钮挤到屏幕最底部甚至被裁掉)
        View action = findViewById(R.id.actionRow);
        if (action != null && tvContent != null && info instanceof android.widget.LinearLayout) {
            android.widget.LinearLayout panel = (android.widget.LinearLayout) info;
            if (panel.indexOfChild(tvContent) < panel.indexOfChild(action)) {
                panel.removeView(tvContent);
                panel.addView(tvContent, panel.indexOfChild(action) + 1);
            }
        }
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_detail);
        // 本页是共享播放器的归属页面: 全屏页退出后才由这里负责释放
        PlayerSession.get().ownerAlive = true;
        adaptLayoutForPortrait();
        ScreenUtil.applyTvTextSizes(findViewById(android.R.id.content));

        vod = (Vod) getIntent().getSerializableExtra("vod");
        if (vod == null) { finish(); return; }
        // siteKey 是 transient 字段, Intent 序列化 vod 后会丢失,
        // 优先使用单独传递的 siteKey extra(历史记录/跨站搜索都会传)
        String siteKey = getIntent().getStringExtra("siteKey");
        site = findSite(siteKey != null ? siteKey : vod.siteKey);
        // 恢复 vod.siteKey, 供历史记录查找/保存使用
        vod.siteKey = site.getKey();
        resumeFromHistory = getIntent().getBooleanExtra("resume", false);

        tvName = findViewById(R.id.tvName);
        tvMeta = findViewById(R.id.tvMeta);
        tvContent = findViewById(R.id.tvContent);
        ivPoster = findViewById(R.id.ivPoster);
        btnFavorite = findViewById(R.id.btnFavorite);
        btnReverse = findViewById(R.id.btnReverse);
        btnContentToggle = findViewById(R.id.btnContentToggle);
        episodeContainer = findViewById(R.id.episodeContainer);
        previewFrame = findViewById(R.id.previewFrame);
        tvPreviewHint = findViewById(R.id.tvPreviewHint);

        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        // 播放当前选中的集(默认第 1 集), 而不是永远从第 1 集开始
        findViewById(R.id.btnPlay).setOnClickListener(v -> play(previewIndex()));
        btnFavorite.setOnClickListener(v -> toggleFavorite());
        // 影视仓 4 胶囊按钮: 快速搜索 / 倒序 / 加入收藏 / 内容简介
        findViewById(R.id.btnQuickSearch).setOnClickListener(v -> quickSearch());
        btnReverse.setOnClickListener(v -> toggleReverse());
        btnContentToggle.setOnClickListener(v -> toggleContent());
        // 焦点缩放动画
        setupFocusAnim(findViewById(R.id.btnBack));
        setupFocusAnim(findViewById(R.id.btnPlay));
        setupFocusAnim(btnFavorite);
        setupFocusAnim(findViewById(R.id.btnQuickSearch));
        setupFocusAnim(btnReverse);
        setupFocusAnim(btnContentToggle);
        setupFocusAnim(previewFrame);

        // 简介小窗预览: 点击放大全屏播放, 返回后回到小窗续播
        previewFrame.setOnClickListener(v -> openFullscreenFromPreview());
        // 遥控器焦点: 播放键按上直接回到小窗, 小窗按下/右回到播放键, 保证小窗一定能被选中
        View btnPlayView = findViewById(R.id.btnPlay);
        previewFrame.setNextFocusDownId(R.id.btnPlay);
        previewFrame.setNextFocusRightId(R.id.btnPlay);
        if (btnPlayView != null) {
            // 触摸模式(手机点进来)下也要能被遥控器选中, 否则方向键会跳回"返回"
            btnPlayView.setFocusableInTouchMode(true);
            btnPlayView.setNextFocusUpId(R.id.previewFrame);
            btnPlayView.setNextFocusLeftId(R.id.previewFrame);
        }
        // 小窗聚焦时给外层容器置 selected, 驱动 bg_preview_frame 红框(视频 surface 会盖住内层背景)
        previewFrame.setOnFocusChangeListener((v, hasFocus) -> {
            View wrap = findViewById(R.id.posterWrap);
            if (wrap != null) wrap.setSelected(hasFocus);
        });

        // 动态文字大小(设置页"文字大小"): 应用到标题/简介
        applyTextScale();

        bindBasic();
        loadDetail();
    }

    /** 动态文字大小: 按档位资源 + 用户选择的缩放, 手机/平板不会再用电视档的大字号 */
    private void applyTextScale() {
        TextScaleUtil.applyDimen(tvName, R.dimen.sm_text_title);
        TextScaleUtil.applyDimen(tvMeta, R.dimen.sm_text_body);
        TextScaleUtil.applyDimen(tvContent, R.dimen.sm_text_body);
        TextScaleUtil.applyDimen(tvPreviewHint, R.dimen.sm_text_body);
    }

    @Override
    protected void onPause() {
        super.onPause();
        foreground = false;
        // 离开详情页(如进入全屏播放): 记录小窗播放状态并暂停.
        // 注意: 不能只判断 previewStarted —— 小窗还在缓冲/准备阶段时它仍是 false,
        // 此时若不暂停, 小窗会继续在后台出声, 与全屏播放叠在一起.
        // 进入全屏时例外: 播放器已移交给全屏页(同一个引擎), 这里暂停会把全屏播放一起停掉.
        if (previewKernel != null && !openingFullscreen) {
            previewWasPlaying = previewKernel.isPlaying();
            previewPausePos = previewKernel.getPosition();
            previewKernel.pause();
        }
        // 全屏播放期间小窗已被释放, 不再做后台定位预缓冲
        if (!fullscreenActive && (previewWasPlaying || previewPendingPlay)) {
            previewSyncHandler.post(previewSyncRunnable);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        previewSyncHandler.removeCallbacks(previewSyncRunnable);
        // 异常兜底: 全屏页已销毁却没有回到 onActivityResult(如被系统回收), 解除锁定,
        // 否则小窗再也起不来、点播放也会被防连点拦住
        if (fullscreenActive && !PlayActivity.alive) {
            fullscreenActive = false;
            openingFullscreen = false;
        }
        // 全屏播放页还在前台(或正在返回): 绝不能启动小窗, 否则两路声音重叠
        if (fullscreenActive || openingFullscreen) return;
        // 从后台切回详情页: 小窗续播。全屏页返回走 onActivityResult, 这里不处理
        if ((previewWasPlaying || previewPendingPlay) && previewKernel != null) {
            boolean wasPlaying = previewWasPlaying;
            previewWasPlaying = false;
            previewPendingPlay = false;
            long target = previewPausePos;
            // seek 会触发重新缓冲导致卡顿: 目标位置与当前接近(<3s)时直接续播, 更流畅
            if (target > 0) {
                long cur = previewKernel.getPosition();
                if (Math.abs(target - cur) > 3000) {
                    previewKernel.seekTo(target);
                }
            }
            previewKernel.play();
            android.util.Log.i("DetailActivity", "preview resume: wasPlaying=" + wasPlaying
                    + " target=" + target + " cur=" + previewKernel.getPosition());
        }
    }

    /**
     * 全屏播放页返回: 用全新的小窗播放器在"全屏结束位置"续播.
     * 进入全屏前小窗已被完全释放, 所以不会出现两个播放器同时出声.
     */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PLAY) return;
        fullscreenActive = false;
        openingFullscreen = false;
        // 焦点先落到固定按钮上, 再重建小窗/刷新选集:
        // 避免 ScrollView 仍持有已回收的列表项焦点, 在布局变化时崩溃
        View playBtn = findViewById(R.id.btnPlay);
        if (playBtn != null) playBtn.requestFocus();
        int playedIndex = PlayActivity.lastPlayIndex;
        long playedPos = PlayActivity.lastPlayPosition;
        PlayActivity.lastPlayIndex = -1;
        PlayActivity.lastPlayPosition = 0;
        if (currentEpisodes == null || currentEpisodes.isEmpty()) return;
        int target = playedIndex >= 0 ? Math.min(playedIndex, currentEpisodes.size() - 1)
                : Math.max(0, currentEpisodeIndex);
        currentEpisodeIndex = target;
        if (episodeAdapter != null) episodeAdapter.setSelected(target);
        previewWasPlaying = false;
        previewPendingPlay = false;
        previewPausePos = Math.max(0, playedPos);
        android.util.Log.i("DetailActivity", "return from player: index=" + target + " pos=" + playedPos);
        // 共享播放器: 全屏页把同一个引擎交还回来, 直接把画面接回小窗继续播, 零缓冲、零重建
        PlayerSession session = PlayerSession.get();
        if (session.matches(vodKey(), currentFlag, target)
                && session.kernel() instanceof ExoKernel) {
            previewKernel = session.kernel();
            previewUrl = session.url();
            previewHeaders = session.headers();
            previewEpisodeIndex = target;
            previewFellBack = false;
            session.handedOver = true;
            previewKernel.attachView(previewFrame);
            attachPreviewListener();
            long cur = previewKernel.getPosition();
            if (playedPos > 0 && Math.abs(playedPos - cur) > 2000) previewKernel.seekTo(playedPos);
            // 返回详情页就是要继续看: 直接续播(缓冲还在, 不会重新起播/卡顿)
            previewKernel.play();
            previewStarted = true;
            previewPendingPlay = false;
            android.util.Log.i("DetailActivity", "return from player: 接回共享播放器 index="
                    + target + " pos=" + cur);
            return;
        }
        startPreview(target, Math.max(0, playedPos));
    }

    @Override
    protected void onDestroy() {
        previewSyncHandler.removeCallbacks(previewSyncRunnable);
        PlayerSession session = PlayerSession.get();
        boolean sharedWithPlayer = previewKernel != null && previewKernel == session.kernel();
        if (sharedWithPlayer && PlayActivity.alive) {
            // 全屏页还在用这台播放器(非正常返回/多任务切换): 不能在这里释放,
            // 只交出归属, 由全屏页退出时负责释放
            session.ownerAlive = false;
            previewKernel = null;
        } else if (previewKernel != null) {
            previewKernel.release();
            previewKernel = null;
            session.clear();
            session.ownerAlive = false;
        } else {
            session.clear();
            session.ownerAlive = false;
        }
        super.onDestroy();
    }

    /** 点小窗 → 全屏播放(暂停小窗, 打开全屏页) */
    private void openFullscreenFromPreview() {
        if (currentEpisodes.isEmpty() && previewUrl == null) {
            Toast.makeText(this, "暂无播放源", Toast.LENGTH_SHORT).show();
            return;
        }
        PlayActivity.lastPlayPosition = 0; // 重置, 返回时以实际全屏结束位置为准
        play(previewIndex());              // 暂停小窗/记录进度/防连点都在 play() 内统一处理
    }

    /** 当前选中集下标: 越界时夹到有效范围 */
    private int previewIndex() {
        if (currentEpisodes == null || currentEpisodes.isEmpty()) return 0;
        if (currentEpisodeIndex < 0) return 0;
        if (currentEpisodeIndex >= currentEpisodes.size()) return currentEpisodes.size() - 1;
        return currentEpisodeIndex;
    }

    /** 在小窗中播放指定集(默认当前选中集, 由播放解析完成回调) */
    private void startPreview(final int index) {
        startPreview(index, 0);
    }

    /** 在小窗中播放指定集, 并从 startPos 开始 */
    private void startPreview(final int index, final long startPos) {
        if (previewFrame == null || currentEpisodes.isEmpty()) return;
        final int safeIndex = Math.max(0, Math.min(index, currentEpisodes.size() - 1));
        // 会话里已经是这一集(如全屏页刚返回): 直接把共享播放器接回小窗, 不重新解析/不重建解码器
        if (reuseSessionPreview(safeIndex, startPos)) return;
        final Vod.Episode ep = currentEpisodes.get(safeIndex);
        final String flag = currentFlag;
        // 代次: 切线路/选集会再次调用本方法, 旧请求晚回来时直接丢弃,
        // 否则会再建一个小窗播放器, 与新播放器同时出声
        final int gen = ++previewGen;
        // 需在主线/IO 解析真实播放地址(复用全屏同一套解析逻辑)
        ThreadUtils.io(() -> {
            PlayUrlResolver.Resolved r = PlayUrlResolver.resolve(site, flag, ep.url, null);
            if (gen != previewGen) return;
            if (r == null || r.url == null || r.url.isEmpty()) {
                // 解析失败: 显示点击提示(默认是小窗自动播放, 无文字)
                ThreadUtils.main(() -> {
                    if (gen != previewGen) return;
                    if (previewFrame == null || isFinishing()) return;
                    tvPreviewHint.setVisibility(View.VISIBLE);
                });
                return;
            }
            // P2P/网盘 无法直接小窗解码, 跳过自动预览
            String u = r.url;
            if (u.startsWith("magnet:") || u.startsWith("thunder:") || u.startsWith("ed2k://")) return;
            final String fUrl = u;
            final Map<String, String> fHeaders = r.headers;
            previewUrl = fUrl;
            previewHeaders = fHeaders;
            previewEpisodeIndex = safeIndex;
            ThreadUtils.main(() -> {
                if (gen != previewGen) return;
                if (previewFrame == null || isFinishing()) return;
                // 全屏页已经接管播放: 绝不能再建小窗, 否则会和全屏同时出声
                if (openingFullscreen || fullscreenActive) return;
                tvPreviewHint.setVisibility(View.GONE);
                if (previewKernel != null) {
                    if (previewKernel == PlayerSession.get().kernel()) {
                        // 共享引擎: 交给会话统一释放, 避免释放后会话仍指向已死的实例
                        PlayerSession.get().release();
                    } else {
                        previewKernel.release();
                    }
                    previewKernel = null;
                }
                PlayerSession.get().clear();
                previewFellBack = false;
                previewStarted = false;
                previewPendingPlay = false;
                previewKernel = new ExoKernel();
                previewKernel.init(DetailActivity.this, previewFrame);
                // 登记到共享会话: 全屏页可以直接接管这个已缓冲的播放器
                PlayerSession.get().bind(previewKernel, vodKey(), flag, safeIndex, fUrl, fHeaders);
                attachPreviewListener();
                previewKernel.setDataSource(fUrl, fHeaders, startPos);
                android.util.Log.i("DetailActivity", "preview create: index=" + safeIndex
                        + " start=" + startPos + " gen=" + gen);
                // 只在页面前台起播: 解析是异步的, 期间可能已经点开全屏,
                // 这时起播会和全屏抢声道(表现为两路声音重叠)
                if (foreground && !openingFullscreen && !fullscreenActive) {
                    previewKernel.play();
                } else {
                    // IJK 的 playWhenReady 默认是 true, 必须显式 pause 才能真正静音
                    previewKernel.pause();
                    previewPendingPlay = true;
                    android.util.Log.i("DetailActivity", "preview ready but background, delay play");
                }
                tvPreviewHint.setVisibility(View.GONE);
            });
        });
    }

    /** 小窗播放器监听: 硬解失败时回退 IJK 软解重试一次, 避免部分设备小窗一直黑屏 */
    private void attachPreviewListener() {
        if (previewKernel == null) return;
        final PlayerKernel self = previewKernel;
        previewKernel.setListener(new PlayerKernel.Listener() {
            @Override public void onStateChanged(int state) {}
            @Override public void onIsPlayingChanged(boolean p) {
                if (previewKernel != self) return;
                if (p) previewStarted = true;
            }
            @Override public void onError(String message) {
                // 已被新内核替换: 旧实例的回调直接忽略, 否则会多起一个播放器
                if (previewKernel != self) return;
                // 已进入全屏: 不再创建回退播放器
                if (openingFullscreen || fullscreenActive) return;
                if (previewFellBack || previewUrl == null || previewFrame == null) return;
                previewFellBack = true;
                long pos = previewKernel != null ? previewKernel.getPosition() : 0;
                if (previewKernel != null) {
                    previewKernel.release();
                    previewKernel = null;
                }
                // IJK 无法跨页面复用, 会话作废(全屏页会自己重新起播)
                PlayerSession.get().clear();
                android.util.Log.i("DetailActivity", "preview 回退 IJK 软解: " + message);
                previewKernel = new IjkKernel(false);
                previewKernel.init(DetailActivity.this, previewFrame);
                attachPreviewListener();
                previewKernel.setDataSource(previewUrl, previewHeaders, pos);
                if (foreground && !openingFullscreen && !fullscreenActive) {
                    previewKernel.play();
                } else {
                    previewKernel.pause();   // IJK 默认 playWhenReady=true, 必须 pause 才不出声
                    previewPendingPlay = true;
                }
            }
            @Override public void onQualitiesChanged(List<PlayerKernel.Quality> q) {}
            @Override public void onVideoSizeChanged(int w, int h) {}
        });
    }

    /** 切换线路/选集后刷新小窗预览 */
    private void refreshPreview() {
        previewGen++;                    // 让还在路上的旧解析结果失效, 避免起两个小窗播放器
        if (previewKernel != null) {
            if (previewKernel == PlayerSession.get().kernel()) {
                PlayerSession.get().release();
            } else {
                previewKernel.release();
            }
            previewKernel = null;
        }
        PlayerSession.get().clear();
        previewStarted = false;
        previewPausePos = 0;
        previewWasPlaying = false;
        previewPendingPlay = false;
        previewUrl = null;
        previewEpisodeIndex = -1;
        previewFellBack = false;
        // 默认小窗自动播放(无文字); 解析失败时由 startPreview 自行提示
        tvPreviewHint.setVisibility(View.GONE);
        if (!currentEpisodes.isEmpty()) startPreview(previewIndex());
    }

    /** 会话身份: 站点|影片, 与线路/集号一起判断"是不是同一集" */
    private String vodKey() {
        return (site == null ? "" : site.getKey()) + "|" + (vod == null ? "" : vod.vod_id);
    }

    /** 会话里已经是这一集时, 直接把共享播放器接回小窗(不重建解码器, 不重新缓冲) */
    private boolean reuseSessionPreview(int index, long startPos) {
        PlayerSession session = PlayerSession.get();
        if (!session.matches(vodKey(), currentFlag, index)) return false;
        if (!(session.kernel() instanceof ExoKernel)) return false;
        if (previewFrame == null) return false;
        previewKernel = session.kernel();
        previewUrl = session.url();
        previewHeaders = session.headers();
        previewEpisodeIndex = index;
        previewFellBack = false;
        previewKernel.attachView(previewFrame);
        attachPreviewListener();
        long cur = previewKernel.getPosition();
        if (startPos > 0 && Math.abs(startPos - cur) > 1500) previewKernel.seekTo(startPos);
        // 全屏页还在前台时不能起播(否则与全屏叠音)
        boolean canPlay = foreground && !PlayActivity.alive
                && !openingFullscreen && !fullscreenActive;
        if (canPlay) {
            previewKernel.play();
            previewStarted = true;
        } else {
            previewKernel.pause();
            previewPendingPlay = true;
        }
        tvPreviewHint.setVisibility(View.GONE);
        android.util.Log.i("DetailActivity", "preview 复用共享播放器: index=" + index + " pos=" + cur);
        return true;
    }

    private Site findSite(String key) {
        for (Site s : ApiConfig.get().getSites()) {
            if (s.getKey().equals(key)) return s;
        }
        return ApiConfig.get().getHomeSite();
    }

    private void bindBasic() {
        tvName.setText(vod.vod_name);
        StringBuilder meta = new StringBuilder();
        if (vod.vod_year != null && !vod.vod_year.isEmpty()) meta.append(vod.vod_year).append("  ");
        if (vod.vod_area != null && !vod.vod_area.isEmpty()) meta.append(vod.vod_area).append("  ");
        if (vod.vod_director != null && !vod.vod_director.isEmpty()) meta.append("导演: ").append(vod.vod_director);
        tvMeta.setText(meta.toString());
        tvContent.setText(plainText(vod.vod_content));
        if (ivPoster != null) ImageUtil.loadPoster(ivPoster, vod.vod_pic);
        refreshFavorite();
    }

    /**
     * 简介清洗: 采集接口常返回带 <p>/<br>/&nbsp; 的 HTML,
     * 直接 setText 会把源码显示出来(用户看到 "&lt;p&gt;&amp;nbsp;…"), 这里去掉标签并解码实体.
     */
    private static String plainText(String html) {
        if (html == null) return "";
        String t = html.replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</p>", "\n")
                .replaceAll("(?i)<p[^>]*>", "");
        try {
            t = android.os.Build.VERSION.SDK_INT >= 24
                    ? android.text.Html.fromHtml(t, android.text.Html.FROM_HTML_MODE_LEGACY).toString()
                    : android.text.Html.fromHtml(t).toString();
        } catch (Throwable ignored) {}
        // &nbsp; 解码后是不换行空格(U+00A0), 统一成普通空格; 再压掉多余空行
        t = t.replace('\u00A0', ' ')
                .replaceAll("[ \\t]+", " ")
                .replaceAll("\\n\\s*\\n+", "\n")
                .trim();
        return t;
    }

    private void loadDetail() {
        if (vod.playFromParsed) { renderEpisodes(); return; }
        ThreadUtils.io(() -> {
            List<String> ids = new ArrayList<>();
            ids.add(vod.vod_id);
            Result r = SpiderManager.detailContent(site, ids);

            // 跨站搜索回退: 当前站点(如 Douban 推荐站)不支持详情时,
            // 用视频名在其他视频站点搜索,找到后加载该站详情.
            // vod_id 以 "msearch:" 开头表示需要多站搜索.
            if (r.hasError() || r.list == null || r.list.isEmpty()) {
                android.util.Log.i("DetailActivity", "detailContent empty, cross-site search: " + vod.vod_name);
                r = searchAndDetail(vod.vod_name);
            }

            final Result fr = r;
            ThreadUtils.main(() -> {
                if (fr.hasError() || fr.list == null || fr.list.isEmpty()) {
                    Toast.makeText(this, "暂无可用片源", Toast.LENGTH_SHORT).show();
                    return;
                }
                Vod full = fr.list.get(0);
                vod.vod_content = full.vod_content;
                vod.vod_play_from = full.vod_play_from;
                vod.vod_play_url = full.vod_play_url;
                vod.parsePlayFrom();
                android.util.Log.i("DetailActivity", "parsePlayFrom: flags=" + vod.playFlags.size()
                        + " from=" + (vod.vod_play_from == null ? "null" : vod.vod_play_from.length() + " chars")
                        + " url=" + (vod.vod_play_url == null ? "null" : vod.vod_play_url.length() + " chars"));
                for (Map.Entry<String, List<Vod.Episode>> e : vod.playFlags.entrySet()) {
                    android.util.Log.i("DetailActivity", "  flag=" + e.getKey() + " eps=" + e.getValue().size());
                }
                bindBasic();
                renderEpisodes();
            });
        });
    }

    /**
     * 跨站搜索: 用关键词在各视频站点搜索, 找到后加载该站详情.
     * 跳过推荐站(Douban)、直播站、听书/儿歌/教育等非影视站.
     */
    private Result searchAndDetail(String keyword) {
        if (keyword == null || keyword.isEmpty()) return Result.error("empty keyword");
        int tried = 0;
        for (Site s : ApiConfig.get().getSites()) {
            if (s.getType() != 3) continue;
            if (s.getKey().equals(site.getKey())) continue;
            String api = s.getApi();
            if (api == null) continue;
            // 跳过推荐站、直播站、非影视站
            if (api.contains("Douban") || api.contains("Live") || api.contains("HuYa")
                    || api.contains("DouYu") || api.contains("BiLiLive") || api.contains("Push"))
                continue;
            if (api.contains("tingshu") || api.contains("erge") || api.contains("baobao")
                    || api.contains("beiwa") || api.contains("tuxiaobei") || api.contains("Iktv")
                    || api.contains("Lunhui") || api.contains("tangdou") || api.contains("liyuan")
                    || api.contains("Kanqiu") || api.contains("GZsport") || api.contains("diy")
                    || api.contains("AList") || api.contains("config") || api.contains("Notice")
                    || api.contains("Market") || api.contains("Local") || api.contains("Quark")
                    || api.contains("Drag") || api.contains("115") || api.contains("189")
                    || api.contains("123") || api.contains("ucpan") || api.contains("ydpan")
                    || api.contains("XunLei") || api.contains("BaiduPan") || api.contains("Woquark"))
                continue;
            if (++tried > 12) break; // 限制搜索站点数, 避免太慢
            try {
                android.util.Log.i("DetailActivity", "search on " + s.getKey() + " for: " + keyword);
                Result sr = SpiderManager.searchContent(s, keyword, true);
                if (sr.list == null || sr.list.isEmpty()) continue;
                Vod found = sr.list.get(0);
                android.util.Log.i("DetailActivity", "found on " + s.getKey() + " id=" + found.vod_id);
                List<String> dids = new ArrayList<>();
                dids.add(found.vod_id);
                Result dr = SpiderManager.detailContent(s, dids);
                if (!dr.hasError() && dr.list != null && !dr.list.isEmpty()) {
                    site = s;
                    vod.siteKey = s.getKey();
                    return dr;
                }
            } catch (Throwable t) {
                android.util.Log.w("DetailActivity", "search fail on " + s.getKey() + ": " + t.getMessage());
            }
        }
        return Result.error("no source found");
    }

    private void renderEpisodes() {
        episodeContainer.removeAllViews();
        // 遥控器初始焦点落到"播放"按钮, 方便直接确定键起播.
        // 放在最前面: 即使该片无线路(playFlags 为空), ScrollView 也会自动
        // 滚动让"播放"按钮可见, 避免遥控器焦点停在"返回"、找不到播放入口.
        findViewById(R.id.btnPlay).post(() -> findViewById(R.id.btnPlay).requestFocus());
        if (vod.playFlags.isEmpty()) return;
        // 若从历史记录进入, 优先选择上次观看的线路
        String resumeFlag = null;
        int resumeIndex = 0;
        if (resumeFromHistory) {
            HistoryRecord h = AppDatabase.get(this).historyDao().find(vod.siteKey + "|" + vod.vod_id);
            if (h != null && vod.playFlags.containsKey(h.flag)) {
                resumeFlag = h.flag;
                if (h.episodeIndex >= 0 && h.episodeIndex < vod.playFlags.get(h.flag).size()) {
                    resumeIndex = h.episodeIndex;
                }
            }
        }
        // 用户为该剧手动选过的线路优先(即使从首页进入也沿用)
        String manualFlag = PrefUtils.get(PrefUtils.lineKey(vod.siteKey, vod.vod_id), null);
        if (resumeFlag != null) {
            currentFlag = resumeFlag;
            currentEpisodes = vod.playFlags.get(resumeFlag);
        } else if (manualFlag != null && vod.playFlags.containsKey(manualFlag)) {
            currentFlag = manualFlag;
            currentEpisodes = vod.playFlags.get(manualFlag);
            flagChosenByUser = true;
        } else {
            // 默认线路优选"直链可播"(m3u8/mp4 等)的线路: 对齐 iOS 版 StreamResolver,
            // 绕开苹果CMS 防红跳转页(如 share/xxx 返回 HTML), 保证 iOS 源首次进入即可直接播放
            currentFlag = pickDefaultFlag();
            currentEpisodes = vod.playFlags.get(currentFlag);
        }
        // 倒序: 反转选集顺序, 续播/预览下标同步映射到反转后的列表
        if (episodesReversed && currentEpisodes != null && currentEpisodes.size() > 1) {
            resumeIndex = currentEpisodes.size() - 1 - resumeIndex;
            currentEpisodes = new ArrayList<>(currentEpisodes);
            java.util.Collections.reverse(currentEpisodes);
        }
        buildFlagTabs();
        buildEpisodeGrid(currentEpisodes);
        // 小窗预览: 播放当前选中的集(历史进入时为上次观看的集)
        currentEpisodeIndex = resumeFromHistory ? resumeIndex : 0;
        startPreview(currentEpisodeIndex);
        // 从历史记录进入时, 自动续播到上次的集
        if (resumeFromHistory && resumeFlag != null) {
            play(resumeIndex);
        } else {
            // 自动测速: 给线路 tab 标延迟, 并在当前线路明显慢/不可用时切到最快线路
            startLineSpeedTest();
        }
    }

    /** 并行探测各线路首字节延迟, 自动选择最快可用线路(用户手动选过则只展示延迟不切) */
    private void startLineSpeedTest() {
        if (vod == null || vod.playFlags == null || vod.playFlags.size() <= 1) return;
        final int gen = ++speedTestGen;
        final String initialFlag = currentFlag;
        final boolean userChosen = flagChosenByUser;
        com.seanming.player.util.LineSpeedTester.test(site, vod.playFlags, result -> runOnUiThread(() -> {
            if (gen != speedTestGen || isFinishing() || isDestroyed()) return;
            for (Map.Entry<String, TextView> e : flagTabViews.entrySet()) {
                Long lat = result.latency.get(e.getKey());
                String label = e.getKey();
                if (lat != null && lat >= 0) {
                    label = e.getKey() + " · " + lat + "ms";
                } else if (lat != null && lat == com.seanming.player.util.LineSpeedTester.FAIL) {
                    label = e.getKey() + " · 不可用";
                }
                e.getValue().setText(label);
            }
            if (userChosen || flagChosenByUser) return;
            if (!TextUtils.equals(initialFlag, currentFlag)) return;
            if (result.order.isEmpty()) return;
            String best = result.order.get(0);
            if (best.equals(currentFlag)) return;
            Long cur = result.latency.get(currentFlag);
            Long bestLat = result.latency.get(best);
            long curLat = cur == null ? com.seanming.player.util.LineSpeedTester.UNKNOWN : cur;
            if (curLat == com.seanming.player.util.LineSpeedTester.UNKNOWN) return; // 爬虫线路无法直接测速
            if (bestLat == null || bestLat < 0) return;
            // 当前线路响应还行(1.5s 内)或没比最快慢 2 倍以上, 不打扰
            if (curLat >= 0 && curLat <= 1500) return;
            if (curLat >= 0 && curLat < bestLat * 2) return;
            switchLineInternal(best);
            android.widget.Toast.makeText(this,
                    "已自动选择最快线路: " + best + " (" + bestLat + "ms)", android.widget.Toast.LENGTH_SHORT).show();
        }));
    }

    /** 切换当前线路: 更新选集/高亮/小窗预览(手动点 tab 与自动测速共用) */
    private void switchLineInternal(String flag) {
        if (vod == null || vod.playFlags == null || !vod.playFlags.containsKey(flag)) return;
        currentFlag = flag;
        currentEpisodes = vod.playFlags.get(flag);
        if (episodesReversed && currentEpisodes != null && currentEpisodes.size() > 1) {
            currentEpisodes = new ArrayList<>(currentEpisodes);
            java.util.Collections.reverse(currentEpisodes);
        }
        if (currentEpisodes != null && !currentEpisodes.isEmpty()
                && currentEpisodeIndex >= currentEpisodes.size()) {
            currentEpisodeIndex = currentEpisodes.size() - 1;
        }
        for (Map.Entry<String, TextView> e : flagTabViews.entrySet()) {
            e.getValue().setSelected(e.getKey().equals(flag));
        }
        buildEpisodeGrid(currentEpisodes);
        refreshPreview();
    }

    private void buildFlagTabs() {
        flagTabViews.clear();
        if (vod.playFlags.size() <= 1) return;
        // 线路选择行放入横向滚动容器: 賤片源等有 12+ 条线路,
        // 若用普通 LinearLayout 会被父宽挤压导致文字换行、按钮被撑高.
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setFocusable(false);
        hsv.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (String flag : vod.playFlags.keySet()) {
            TextView tv = new TextView(this);
            tv.setText(flag);
            TextScaleUtil.applyDimen(tv, R.dimen.sm_text_label);
            tv.setTextColor(getResources().getColor(R.color.sm_text));
            tv.setBackgroundResource(R.drawable.bg_button_selector);
            tv.setPadding(30, 12, 30, 12);
            tv.setSingleLine(true);
            tv.setMaxLines(1);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setFocusable(true);
            tv.setClickable(true);
            tv.setSelected(flag.equals(currentFlag));
            tv.setTag(flag);
            flagTabViews.put(flag, tv);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 16, 0);
            tv.setLayoutParams(lp);
            // 焦点缩放动画
            tv.setOnFocusChangeListener((view, hasFocus) -> {
                if (hasFocus) {
                    view.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
                } else {
                    view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
                }
            });
            tv.setOnClickListener(v -> {
                // 记录用户手动选择: 记忆到该剧, 后续进入默认沿用; 并取消尚未返回的自动测速
                flagChosenByUser = true;
                speedTestGen++;
                PrefUtils.put(PrefUtils.lineKey(vod.siteKey, vod.vod_id), flag);
                switchLineInternal(flag);
            });
            row.addView(tv);
        }
        hsv.addView(row);
        episodeContainer.addView(hsv);
    }

    private void buildEpisodeGrid(List<Vod.Episode> episodes) {
        RecyclerView rv = new RecyclerView(this);
        // 切换线路/倒序时先移除旧的页码行与选集网格, 避免在容器中叠加
        if (episodeRangeScroll != null) {
            episodeContainer.removeView(episodeRangeScroll);
            episodeRangeScroll = null;
        }
        if (episodeGrid != null) {
            episodeContainer.removeView(episodeGrid);
            episodeGrid = null;
        }
        // 播放列表布局: 默认 "grid" 平铺网格(每集平铺展示, 遥控器好选);
        // 仍保留设置页可切回 "column" 垂直列表
        String layout = PrefUtils.get(PrefUtils.K_PLAYLIST_LAYOUT, "grid");
        if ("column".equals(layout)) {
            rv.setLayoutManager(new androidx.recyclerview.widget.LinearLayoutManager(this));
        } else {
            rv.setLayoutManager(new GridLayoutManager(this, ScreenUtil.episodeColumns(this)));
        }
        // 遥控器: 选集区按"上"回到播放按钮, 避免焦点在 ScrollView 内丢失
        rv.setFocusable(true);
        rv.setNextFocusUpId(R.id.btnPlay);
        EpisodeAdapter adapter = new EpisodeAdapter();
        rv.setAdapter(adapter);
        episodeAdapter = adapter;
        // 高亮当前集(切线路/倒序/返回详情页后都能看出正在看哪一集)
        int sel = -1;
        if (episodes != null && !episodes.isEmpty()) {
            sel = Math.max(0, Math.min(currentEpisodeIndex, episodes.size() - 1));
        }
        adapter.submit(episodes, sel);
        adapter.setOnClick((index, ep) -> play(index));
        episodeGrid = rv;
        // 收纳: 超过 30 集时先按 1-30 / 31-60 ... 分页, 点页码再展开该页
        int total = episodes == null ? 0 : episodes.size();
        if (total > EPISODE_RANGE_SIZE) {
            adapter.setRange(0, EPISODE_RANGE_SIZE);
            episodeContainer.addView(buildRangeRow(adapter, total));
        }
        episodeContainer.addView(rv);
    }

    /** 构建剧集页码范围行(1-30 / 31-60 ...), 点击后只平铺该页剧集 */
    private View buildRangeRow(final EpisodeAdapter adapter, int total) {
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setFocusable(false);
        hsv.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        episodeRangeScroll = hsv;

        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int groups = (total + EPISODE_RANGE_SIZE - 1) / EPISODE_RANGE_SIZE;
        for (int g = 0; g < groups; g++) {
            final int group = g;
            int from = g * EPISODE_RANGE_SIZE + 1;
            int to = Math.min((g + 1) * EPISODE_RANGE_SIZE, total);
            TextView tv = new TextView(this);
            tv.setText(from + "-" + to);
            TextScaleUtil.applyDimen(tv, R.dimen.sm_text_label);
            tv.setTextColor(getResources().getColor(R.color.sm_text));
            tv.setBackgroundResource(R.drawable.bg_episode_selector);
            tv.setPadding(30, 12, 30, 12);
            tv.setFocusable(true);
            tv.setClickable(true);
            tv.setSelected(g == 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 16, 0);
            tv.setLayoutParams(lp);
            tv.setOnFocusChangeListener((view, hasFocus) -> {
                if (hasFocus) {
                    view.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
                } else {
                    view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
                }
            });
            tv.setOnClickListener(v -> {
                adapter.setRange(group * EPISODE_RANGE_SIZE,
                        Math.min((group + 1) * EPISODE_RANGE_SIZE, total));
                for (int i = 0; i < row.getChildCount(); i++) {
                    View child = row.getChildAt(i);
                    if (child instanceof TextView) ((TextView) child).setSelected(i == group);
                }
                if (episodeGrid != null) episodeGrid.scrollToPosition(0);
            });
            row.addView(tv);
        }
        hsv.addView(row);
        return hsv;
    }

    /** 默认线路优选"直链可播"(m3u8/mp4 等)的线路, 回退第一条 */
    private String pickDefaultFlag() {
        for (Map.Entry<String, List<Vod.Episode>> e : vod.playFlags.entrySet()) {
            List<Vod.Episode> eps = e.getValue();
            if (eps == null || eps.isEmpty()) continue;
            if (isDirectUrl(eps.get(0).url)) return e.getKey();
        }
        return vod.playFlags.keySet().iterator().next();
    }

    /** 判断是否为可直接播放的直链(去 query 后扩展名匹配, 对齐 iOS 版 StreamResolver.directExts) */
    private static boolean isDirectUrl(String url) {
        if (url == null) return false;
        String s = url.trim().toLowerCase();
        if (!s.startsWith("http://") && !s.startsWith("https://")) return false;
        String path = s.split("\\?", 2)[0];
        int dot = path.lastIndexOf('.');
        if (dot < 0) return false;
        switch (path.substring(dot + 1)) {
            case "m3u8": case "mp4": case "ts": case "flv":
            case "mkv": case "avi": case "mov": case "webm":
            case "mp3": case "m4a":
                return true;
            default:
                return false;
        }
    }

    private void play(int index) {
        if (currentEpisodes.isEmpty()) {
            Toast.makeText(this, "暂无播放源", Toast.LENGTH_SHORT).show();
            return;
        }
        // 记住当前集: 返回详情页后「播放」/小窗全屏都从这一集继续, 不再跳回第 1 集
        index = Math.max(0, Math.min(index, currentEpisodes.size() - 1));
        currentEpisodeIndex = index;
        if (episodeAdapter != null) episodeAdapter.setSelected(index);
        // 幂等: 防止连点(遥控器/触摸)重复打开全屏页, 造成两个播放器同时出声
        if (openingFullscreen) return;
        openingFullscreen = true;
        fullscreenActive = true;
        // 作废还在路上的小窗解析请求: 否则晚到的回调会再建一个播放器, 与全屏叠成两路声音
        previewGen++;
        // 共享播放器: 若小窗里正是这一集, 只暂停并摘下画面, 引擎与已缓冲的分片留给全屏页接管
        // (影视仓"小窗→全屏"零缓冲就是靠这一点); 换集时地址不同, 只能释放后重新起播.
        boolean sharePlayer = previewKernel != null
                && previewKernel.isSharedEngine()
                && PlayerSession.get().matches(vodKey(), currentFlag, index);
        if (previewKernel != null) {
            if (!previewWasPlaying) {
                previewWasPlaying = previewKernel.isPlaying();
                long pos = previewKernel.getPosition();
                if (pos > 0) previewPausePos = pos;
            }
            if (sharePlayer) {
                previewKernel.pause();
                previewKernel.detachView();
            } else {
                previewKernel.release();
                previewKernel = null;
                PlayerSession.get().clear();
            }
        }
        previewStarted = false;
        previewPendingPlay = false;
        android.util.Log.i("DetailActivity", "enter fullscreen: share=" + sharePlayer + " index=" + index);
        Intent i = new Intent(this, PlayActivity.class);
        // 交接同一个 Vod 对象: 爬虫站点(如玩偶哥哥)的剧集只存在内存 playFlags 里,
        // 经 Intent 序列化会丢(vod_play_url 为空), 播放页就会解析不到剧集直接退回
        PlayActivity.handoffVod = vod;
        PlayActivity.handoffSiteKey = site.getKey();
        // 不再把整部影片塞进 Intent: 剧集多的站点(如 4K 合集)序列化后可能超出 Binder 限制导致启动失败
        i.putExtra("siteKey", site.getKey());
        i.putExtra("flag", currentFlag);
        i.putExtra("index", index);
        // 小窗播放器已缓冲好当前集: 通知全屏页直接接管这台播放器(不重新解析/不重新缓冲)
        i.putExtra("reusePlayer", sharePlayer);
        // 从小窗预览进入全屏时, 带上小窗已播位置; 换集时不能带(位置是另一集的)
        if (previewPausePos > 0 && index == previewEpisodeIndex) {
            i.putExtra("startPos", previewPausePos);
        }
        // 全屏可能还没开始播放就返回: 先记下本次选的集, 返回详情页时小窗据此切集
        PlayActivity.lastPlayIndex = index;
        PlayActivity.lastPlayPosition = 0;
        // 把焦点先移回固定的"播放"按钮: 若焦点停在选集列表项上, 进入/返回全屏时
        // 列表项被回收会让 ScrollView 持有失效焦点, 在窗口尺寸变化时触发
        // "parameter must be a descendant of this view" 崩溃
        View playBtn = findViewById(R.id.btnPlay);
        if (playBtn != null) playBtn.requestFocus();
        // 用 forResult 打开: 返回时在 onActivityResult 里重建小窗, 避免 onResume 与
        // 全屏页生命周期交错导致重复起播
        startActivityForResult(i, REQ_PLAY);
    }

    private void refreshFavorite() {
        favorited = AppDatabase.get(this).favoriteDao().find(favId()) != null;
        btnFavorite.setText(favorited ? R.string.detail_unfavorite : R.string.detail_favorite);
    }

    private void toggleFavorite() {
        Favorite f = new Favorite();
        f.id = favId();
        f.siteKey = vod.siteKey;
        f.vodId = vod.vod_id;
        f.vodName = vod.vod_name;
        f.vodPic = vod.vod_pic;
        f.vodRemarks = vod.vod_remarks;
        f.createTime = System.currentTimeMillis();
        if (favorited) {
            AppDatabase.get(this).favoriteDao().remove(favId());
        } else {
            AppDatabase.get(this).favoriteDao().add(f);
            // 记录收藏时的总集数作为基线, 后续检测到更多集时提示"更新至第X集"
            com.seanming.player.util.FavoriteUpdateChecker.recordBaseline(favId(),
                    com.seanming.player.util.FavoriteUpdateChecker.countEpisodes(vod));
        }
        refreshFavorite();
    }

    private String favId() { return vod.siteKey + "|" + vod.vod_id; }

    /** 快速搜索: 用片名聚合搜索所有影视站点(对齐影视仓 FastSearchActivity) */
    private void quickSearch() {
        Intent i = new Intent(this, FastSearchActivity.class);
        i.putExtra(FastSearchActivity.EXTRA_KEYWORD, vod.vod_name);
        startActivity(i);
    }

    /** 倒序: 反转当前线路选集顺序, 再点恢复正序 */
    private void toggleReverse() {
        episodesReversed = !episodesReversed;
        btnReverse.setText(episodesReversed ? "正序" : "倒序");
        if (currentEpisodes != null && currentEpisodes.size() > 1) {
            int n = currentEpisodes.size();
            int old = previewIndex();   // 反转前的当前位置
            currentEpisodes = new ArrayList<>(currentEpisodes);
            java.util.Collections.reverse(currentEpisodes);
            // 倒序只改展示顺序, 当前集要映射到反转后的位置
            currentEpisodeIndex = n - 1 - old;
        }
        buildEpisodeGrid(currentEpisodes);
        // 选集顺序变化, 小窗跟随当前集
        refreshPreview();
    }

    /** 内容简介: 展开/收起简介文字(影视仓折叠开关) */
    private void toggleContent() {
        contentExpanded = !contentExpanded;
        tvContent.setMaxLines(contentExpanded ? 200 : 5);
        btnContentToggle.setText(contentExpanded ? "收起简介" : "内容简介");
    }

    /** 统一设置焦点缩放动画 */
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
