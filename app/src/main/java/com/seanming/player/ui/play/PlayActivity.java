package com.seanming.player.ui.play;

import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.MotionEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.seanming.player.R;
import com.seanming.player.api.ApiConfig;
import com.seanming.player.bean.Parse;
import com.seanming.player.bean.Result;
import com.seanming.player.bean.Site;
import com.seanming.player.bean.Vod;
import com.seanming.player.data.AppDatabase;
import com.seanming.player.data.HistoryRecord;
import com.seanming.player.spider.SpiderManager;
import com.seanming.player.ui.RotatablePage;
import com.seanming.player.ui.adapter.EpisodeAdapter;
import com.seanming.player.util.LineSpeedTester;
import com.seanming.player.util.OkHttpUtil;
import com.seanming.player.util.PrefUtils;
import com.seanming.player.util.ScreenUtil;
import com.seanming.player.util.TextScaleUtil;
import com.seanming.player.util.ThreadUtils;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 播放页: 多内核 (Exo/IJK) + 选集 */
public class PlayActivity extends AppCompatActivity implements RotatablePage {

    /** 供详情页小窗预览使用: 全屏播放结束时的最后位置(ms).
     *  用户在全屏里快进/续播后返回, 详情页小窗由此位置续播. */
    public static long lastPlayPosition = 0;
    /** 全屏最后播放的集下标; -1 表示未知. 返回详情页时小窗据此切到同一集. */
    public static int lastPlayIndex = -1;
    /** 全屏播放页是否存活: 详情页用它兜底判断"是否是异常返回", 避免小窗被永久锁死 */
    public static volatile boolean alive;

    /**
     * 详情页 → 播放页的影片交接.
     * 部分爬虫站点(如玩偶哥哥)的剧集只存在于内存里的 playFlags, vod_play_url 是空的;
     * 而 playFlags 是 transient 字段, 经过 Intent 序列化会丢失, 播放页就会解析不到剧集直接退出.
     * 这里直接交接同一个 Vod 对象, 保证剧集完整; 每次播放覆盖保存, 不累积历史引用.
     */
    public static Vod handoffVod;
    public static String handoffSiteKey;

    private FrameLayout playerContainer;
    private PlayerKernel kernel;
    /** 是否接管了详情页小窗的共享播放器(进入全屏时不重建解码器, 直接续播已缓冲的画面) */
    private boolean adoptedKernel;
    /** 详情页要求复用共享播放器 */
    private boolean reuseSharedPlayer;
    /** 首次进入时是否还需要"直接续播共享播放器"(刷新/换集后要重新解析, 置 false) */
    private boolean sessionResumePending;
    /** 当前内核类型(exo/ijk), 用于失败自动回退 */
    private String currentKernel = PrefUtils.PLAYER_EXO;
    /** 最近一次播放信息, 用于内核失败时切换内核重试 */
    private String pendingUrl;
    private Map<String, String> pendingHeaders;
    /** 网盘直连等场景由外部传入的请求头(如 WebDAV Basic 认证) */
    private Map<String, String> directHeaders;
    private long pendingPos;
    /** 详情页小窗传入的开播位置: 只对本次启动的初始那一集生效一次.
     *  之前每次 playCurrent 都重新读 Intent, 导致下一集又从同一位置(中间)开始播 */
    private long launchStartPos;
    private int launchIndex;
    private boolean launchStartPosUsed;
    /** 刷新当前集/换线路时保留进度: 重新解析地址后从这里续播 */
    private long refreshResumePos = -1;
    /** 当前集本次的开播位置(换线重试时用来续播) */
    private long currentStartPos;
    /** 连续快进/快退的本地目标位置: Exo 刚 seek 后 getPosition 有延迟, 不累加会丢步 */
    private long seekTargetPos = -1;
    private long seekTargetAt;
    /** 遥控器方向键调进度条时的防抖目标 */
    private long keySeekTarget = -1;
    private long seekBarStepDur = -1;
    /** 重建内核前的播放状态: 原来在播则恢复播放(暂停状态保持不变) */
    private boolean pendingPlaying;
    private boolean kernelFellBack = false;
    /** 本次播放已尝试过的线路(flag): 播放失败/长时间卡顿时按需换线, 不来回跳 */
    private final java.util.Set<String> triedFlags = new java.util.HashSet<>();
    /** 连续缓冲 15 秒仍未起播则自动换线路(由缓冲状态回调投递) */
    private final Runnable stallRunnable = new Runnable() {
        @Override
        public void run() {
            if (kernel == null) return;
            posHandler.removeCallbacks(this);
            switchToNextLine("当前线路太慢，已自动切换线路");
        }
    };
    private Vod vod;
    private Site site;
    private String flag;
    private int index;
    private List<Vod.Episode> episodes;
    private EpisodeAdapter episodeAdapter;
    private LinearLayout episodePanel;
    /** 选集平铺网格(三行高, 列数按屏宽自适应) */
    private RecyclerView rvEpisodes;
    /** 选集页码范围收纳: 每 30 集为一组(1-30 / 31-60 ...) */
    private static final int EPISODE_RANGE_SIZE = 30;
    private View episodeRangeScroll;
    private LinearLayout episodeRangeRow;
    /** 当前展示页的首集全局下标 */
    private int episodeRangeStart = 0;
    private View btnBack;
    private View controlBar;
    /** 手机播放页右下角的全屏触发按钮; 大屏横屏布局没有该控件, 恒为 null */
    private ImageView btnFullscreen;
    /** 「更多」浮层: 收纳倍速/清晰度等第二行功能按钮, 点击展开/收起 */
    private View morePanel;
    private TextView btnMore;
    private TextView tvTitle;
    private TextView tvPosition;
    private TextView btnPlayPause;
    private TextView btnSpeed;
    private TextView btnQuality;
    private TextView btnSubtitle;
    private TextView btnDanmaku;
    private TextView btnP2P;
    private TextView btnRefresh;
    private TextView btnReplay;
    private TextView btnLoop;
    private TextView btnKernel;
    private TextView btnDecoder;
    private TextView btnRender;
    private TextView btnIntro;
    private TextView btnOutro;
    private TextView btnDefault;
    private TextView btnAudio;
    private TextView btnSleep;
    /** 睡眠定时: 截止时间戳(0=未启用) 与 "本集播完停止" 标记 */
    private long sleepAt = 0;
    private boolean sleepAtEpisodeEnd = false;
    private final Handler sleepHandler = new Handler(Looper.getMainLooper());
    private final Runnable sleepTicker = new Runnable() {
        @Override
        public void run() {
            if (sleepAt <= 0) return;
            long left = sleepAt - System.currentTimeMillis();
            if (left <= 0) {
                sleepAt = 0;
                sleepAtEpisodeEnd = false;
                updateSleepButton();
                if (kernel != null) kernel.pause();
                Toast.makeText(PlayActivity.this, "定时关闭已到，已暂停播放", Toast.LENGTH_LONG).show();
                showGesture("⏰ 定时关闭，已暂停播放");
                hideHandler.removeCallbacks(hideGestureRunnable);
                hideHandler.postDelayed(hideGestureRunnable, 2000);
                return;
            }
            updateSleepButton();
            sleepHandler.postDelayed(this, 1000);
        }
    };
    private TextView tvTopInfo;
    /** 缓冲/加载中浮层: 卡顿缓冲时屏幕中央显示加载动画 + 当前网速 */
    private View loadingView;
    private TextView tvLoadingSpeed;
    /** 屏幕中央的播放状态图标: 暂停时常显, 恢复播放时短暂显示 */
    private ImageView ivPlayState;
    private DanmakuView danmakuView;
    /** 循环播放开关(持久化): 播完自动重播本集 */
    private boolean loopOn = "1".equals(PrefUtils.get(PrefUtils.K_LOOP, "0"));
    /** 实际播放状态(由内核 onIsPlayingChanged 维护), 驱动播放/暂停按钮反显 */
    private boolean playingState = false;
    /** 当前集片头/片尾跳过秒数(按 vod+flag+index 持久化) */
    private int introSkipSec = 0;
    private int outroSkipSec = 0;
    /** 网速统计: 上次取样时间/字节数, 及计算出的网速(bytes/s) */
    private long lastNetTime = 0;
    private long lastNetBytes = 0;
    private long netSpeed = 0;
    /** P2P 加速开关(持久化): 通常用于磁力/迅雷等 P2P 分流地址 */
    private boolean p2pEnabled = "1".equals(PrefUtils.get(PrefUtils.K_P2P, "0"));
    /** 弹幕开关(持久化) */
    private boolean danmakuOn = true;
    /** 弹幕持久化键 */
    private static final String K_DANMAKU = "k_danmaku";
    private TextView tvQuality;
    private android.widget.SeekBar seekBar;
    /** 是否正在拖动进度条(拖动中暂停刷新, 避免跳动) */
    private boolean seeking = false;
    /** 当前可切换的清晰度列表 */
    private List<PlayerKernel.Quality> qualities = new ArrayList<>();
    private List<PlayerKernel.SubtitleTrack> subtitles = new ArrayList<>();
    /** 控制层(返回/标题/底部控制条/进度)是否可见 */
    private boolean controlsVisible = true;

    /** 手势控制: 亮度/音量/进度 */
    private TextView tvGesture;
    private android.media.AudioManager audioManager;
    private int maxVolume;
    private int gestureStartX, gestureStartY;
    private long gestureStartPos;
    private float gestureStartBrightness;
    private int gestureStartVolume;
    /** 0=未定 1=进度 2=亮度 3=音量 */
    private int gestureMode = 0;
    /** 横向拖动时的目标进度: 拖动过程只预览, 松手才真正 seek, 避免每帧 seek 导致卡顿/不跟手 */
    private long gestureTargetMs = -1;
    /** 遥控器方向键调进度条: 连续按键防抖后只跳一次 */
    private final Runnable keySeekRunnable = () -> {
        if (keySeekTarget >= 0) seekToTarget(keySeekTarget);
        keySeekTarget = -1;
    };

    /** 控制层停留 5 秒无操作后自动隐藏(播放 / 暂停均生效) */
    private static final long AUTO_HIDE_DELAY = 5000L;
    private final Handler hideHandler = new Handler(Looper.getMainLooper());
    private final Runnable hideRunnable = this::hideControls;
    /** 快进/快退浮层自动消失 */
    private final Runnable hideGestureRunnable = this::hideGesture;

    /** 倍速档位, 0.5x ~ 2.0x */
    private static final float[] SPEEDS = {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f};
    private int speedIndex = 2; // 默认 1.0x

    /** 定时刷新播放进度显示 */
    private final Handler posHandler = new Handler(Looper.getMainLooper());
    private final Runnable posTicker = new Runnable() {
        @Override
        public void run() {
            if (kernel != null && tvPosition != null) {
                long cur = kernel.getPosition();
                long dur = kernel.getDuration();
                // seek 后内核回报的位置有延迟(还在拉新分片): 短时间内以本地目标位置为准,
                // 这样连按快进能累加、进度条也能立刻回显, 不会"按了没反应"
                boolean seekPending = seekTargetPos >= 0
                        && System.currentTimeMillis() - seekTargetAt < 3000;
                if (seekPending && Math.abs(cur - seekTargetPos) < 1500) {
                    seekTargetPos = -1;
                    seekPending = false;
                }
                if (seekPending) cur = seekTargetPos;
                // 实时回传播放位置: 详情页小窗在后台据此预缓冲, 返回时无需重新等待
                if (cur > 0) {
                    lastPlayPosition = cur;
                    lastPlayIndex = index;
                }
                // 片头跳过: 播放中且停留在片头区间则跳到片头结束
                if (introSkipSec > 0 && !seeking && dur > 0 && cur < introSkipSec * 1000L) {
                    seekToTarget(introSkipSec * 1000L);
                }
                // 片尾跳过: 接近结尾则直接跳到末尾(触发播完/下一集)
                if (outroSkipSec > 0 && dur > 0 && dur - cur < outroSkipSec * 1000L && cur < dur) {
                    seekToTarget(dur);
                }
                // 拖动进度条时不刷新, 避免与用户拖动冲突
                if (!seeking) {
                    tvPosition.setText(formatMs(cur) + (dur > 0 ? " / " + formatMs(dur) : ""));
                    if (seekBar != null && dur > 0) {
                        // 遥控器方向键在进度条上默认一步 5%(动辄几分钟), 改为约 10 秒一步
                        if (dur != seekBarStepDur) {
                            seekBarStepDur = dur;
                            seekBar.setKeyProgressIncrement(
                                    (int) Math.max(1, Math.min(1000, 10000L * 1000 / dur)));
                        }
                        seekBar.setProgress((int) (cur * 1000 / dur));
                    }
                }
            }
            // 顶栏信息: 分辨率 | 网速 | 时间 (每秒更新一次网速)
            if (tvTopInfo != null) {
                long now = System.currentTimeMillis();
                long bytes = OkHttpUtil.totalBytes();
                if (lastNetTime == 0 || now - lastNetTime >= 1000) {
                    if (lastNetTime != 0) {
                        long dt = Math.max(now - lastNetTime, 1);
                        netSpeed = (bytes - lastNetBytes) * 1000 / dt;
                    }
                    lastNetBytes = bytes;
                    lastNetTime = now;
                }
                // IJK 内核自带网速统计(不走 OkHttp); Exo 走 OkHttp 用上面的统计值
                long displaySpeed = netSpeed;
                if (kernel != null) {
                    long s = kernel.getDownloadSpeed();
                    if (s >= 0) displaySpeed = s;
                }
                String q = tvQuality != null ? tvQuality.getText().toString() : "";
                String time = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                        .format(new java.util.Date());
                tvTopInfo.setText((q.isEmpty() ? "" : q + " | ") + formatSpeedBytes(displaySpeed) + " | " + time);
            }
            // 加载浮层: 卡顿缓冲时同步刷新中央网速显示
            if (loadingView != null && loadingView.getVisibility() == View.VISIBLE
                    && tvLoadingSpeed != null) {
                long ls = netSpeed;
                if (kernel != null) {
                    long s = kernel.getDownloadSpeed();
                    if (s >= 0) ls = s;
                }
                tvLoadingSpeed.setText("网速 " + formatSpeedBytes(ls));
            }
            posHandler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_play);
        alive = true;
        if (needImmersiveFullscreen()) enterImmersiveFullscreen();
        ScreenUtil.applyTvTextSizes(findViewById(android.R.id.content));

        vod = (Vod) getIntent().getSerializableExtra("vod");
        // Intent 里没有(或已丢失)时用详情页交接的对象, 爬虫站点的剧集才不会丢
        if (vod == null) vod = handoffVod;
        flag = getIntent().getStringExtra("flag");
        index = getIntent().getIntExtra("index", 0);
        reuseSharedPlayer = getIntent().getBooleanExtra("reusePlayer", false);
        if (vod == null) { finish(); return; }
        // siteKey 是 transient 字段, vod 经 Intent 序列化后会丢失,
        // 优先使用 DetailActivity 单独传递的 siteKey extra
        String siteKey = getIntent().getStringExtra("siteKey");
        if (siteKey == null || siteKey.isEmpty()) siteKey = handoffSiteKey;
        site = findSite(siteKey != null ? siteKey : vod.siteKey);
        // 网盘直连: 接收外部传入的请求头(WebDAV Basic 等)
        String headersJson = getIntent().getStringExtra("headers");
        if (headersJson != null && !headersJson.isEmpty()) {
            try { directHeaders = new Gson().fromJson(headersJson, Map.class); } catch (Throwable ignored) {}
        }
        // 恢复 vod.siteKey, 供历史记录查找/保存使用
        vod.siteKey = site.getKey();
        android.util.Log.i("PlayActivity", "onCreate siteKey=" + siteKey
                + " vod.siteKey=" + vod.siteKey + " => site=" + site.getKey()
                + " isSpider=" + site.isSpider());
        // transient playFlags 在 Intent 反序列化后丢失, 重新解析
        if (vod.playFlags == null || vod.playFlags.isEmpty()) {
            vod.parsePlayFrom();
        }
        // 爬虫站点的剧集可能只存在于内存 playFlags 中(vod_play_url 为空),
        // 此时直接用详情页交接过来的剧集, 否则会"点了播放直接退回"
        if ((vod.playFlags == null || vod.playFlags.isEmpty())
                && handoffVod != null && handoffVod.playFlags != null
                && !handoffVod.playFlags.isEmpty()) {
            vod.playFlags = handoffVod.playFlags;
            android.util.Log.i("PlayActivity", "复用详情页交接的剧集: " + vod.playFlags.keySet());
        }
        if (vod.playFlags == null || vod.playFlags.isEmpty()) {
            Toast.makeText(this, "播放信息缺失", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        if (flag == null || !vod.playFlags.containsKey(flag)) {
            flag = vod.playFlags.keySet().iterator().next();
        }
        episodes = vod.playFlags.get(flag);
        if (episodes == null || episodes.isEmpty()) {
            android.util.Log.w("PlayActivity", "episodes 为空: flag=" + flag
                    + " flags=" + vod.playFlags.keySet());
            Toast.makeText(this, "该线路暂无剧集，请切换其他线路", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        // 集号越界兜底: 换线路后集数可能变少, 不钳制会在 playCurrent 里越界崩溃(表现为点了播放直接退出)
        if (index < 0 || index >= episodes.size()) {
            android.util.Log.w("PlayActivity", "集号越界: index=" + index
                    + " size=" + episodes.size() + ", 已回到第 1 集");
            index = 0;
        }
        // 外部传入的开播位置(小窗续播): 只认初始这一集, 记下来后换集/刷新不再使用
        launchStartPos = getIntent().getLongExtra("startPos", 0);
        launchIndex = index;
        // 记录初始线路: 自动换线时不再跳回已失败的那条
        triedFlags.add(flag);

        playerContainer = findViewById(R.id.playerContainer);
        tvTitle = findViewById(R.id.tvTitle);
        episodePanel = findViewById(R.id.episodePanel);
        tvPosition = findViewById(R.id.tvPosition);
        btnPlayPause = findViewById(R.id.btnPlayPause);
        btnSpeed = findViewById(R.id.btnSpeed);
        btnQuality = findViewById(R.id.btnQuality);
        btnSubtitle = findViewById(R.id.btnSubtitle);
        btnDanmaku = findViewById(R.id.btnDanmaku);
        btnP2P = findViewById(R.id.btnP2P);
        btnRefresh = findViewById(R.id.btnRefresh);
        btnReplay = findViewById(R.id.btnReplay);
        btnLoop = findViewById(R.id.btnLoop);
        btnKernel = findViewById(R.id.btnKernel);
        btnDecoder = findViewById(R.id.btnDecoder);
        btnRender = findViewById(R.id.btnRender);
        btnIntro = findViewById(R.id.btnIntro);
        btnOutro = findViewById(R.id.btnOutro);
        btnDefault = findViewById(R.id.btnDefault);
        btnAudio = findViewById(R.id.btnAudio);
        btnSleep = findViewById(R.id.btnSleep);
        if (btnSleep != null) btnSleep.setOnClickListener(v -> showSleepTimerDialog());
        tvTopInfo = findViewById(R.id.tvTopInfo);
        loadingView = findViewById(R.id.loadingView);
        tvLoadingSpeed = findViewById(R.id.tvLoadingSpeed);
        ivPlayState = findViewById(R.id.ivPlayState);
        danmakuView = findViewById(R.id.danmakuView);
        tvQuality = findViewById(R.id.tvQuality);
        tvGesture = findViewById(R.id.tvGesture);
        seekBar = findViewById(R.id.seekBar);
        btnBack = findViewById(R.id.btnBack);
        controlBar = findViewById(R.id.controlBar);
        rvEpisodes = findViewById(R.id.rvEpisodes);
        episodeRangeScroll = findViewById(R.id.episodeRangeScroll);
        episodeRangeRow = findViewById(R.id.episodeRangeRow);
        // 手机竖屏布局才有该按钮, 大屏(横屏布局)为 null, 下面的判断都要判空
        btnFullscreen = findViewById(R.id.btnFullscreen);
        if (btnFullscreen != null) {
            btnFullscreen.setOnClickListener(v -> toggleFullscreen());
        }
        btnMore = findViewById(R.id.btnMore);
        morePanel = findViewById(R.id.morePanel);
        if (btnMore != null) {
            btnMore.setOnClickListener(v -> toggleMorePanel());
        }

        // 手势控制初始化
        audioManager = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        maxVolume = audioManager != null ? audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) : 0;

        btnBack.setOnClickListener(v -> finish());
        // 点击播放器区域切换控制层显隐(不遮挡视频)
        playerContainer.setOnClickListener(v -> toggleControls());
        playerContainer.setOnTouchListener((v, e) -> handleGesture(e));
        findViewById(R.id.btnEpisodes).setOnClickListener(v -> toggleEpisodePanel());
        // 快进: 打开跳转面板, 拖动选择目标时间并实时显示「目标 / 总时长」
        findViewById(R.id.btnSeek).setOnClickListener(v -> showSeekDialog());
        // 上一集/下一集
        findViewById(R.id.btnPrev).setOnClickListener(v -> playPrev());
        findViewById(R.id.btnNext).setOnClickListener(v -> playNext());
        // 播放/暂停
        btnPlayPause.setOnClickListener(v -> togglePlayPause());
        // 倍速: 点击弹出选择
        btnSpeed.setOnClickListener(v -> showSpeedDialog());
        // 清晰度: 点击弹出选择
        btnQuality.setOnClickListener(v -> showQualityDialog());
        // 字幕: 点击弹出选择
        btnSubtitle.setOnClickListener(v -> showSubtitleDialog());
        // 弹幕: 点击弹出开关/发送选项
        btnDanmaku.setOnClickListener(v -> showDanmakuDialog());
        // P2P: 点击弹出加速开关/降级选项
        btnP2P.setOnClickListener(v -> showP2PDialog());
        applyP2PState();
        // 刷新: 重新解析并重放当前集(从当前位置)
        btnRefresh.setOnClickListener(v -> {
            sessionResumePending = false; // 刷新要重新解析地址, 不能复用共享播放器
            long cur = kernel != null ? kernel.getPosition() : 0;
            if (cur <= 0) cur = lastPlayPosition;
            pendingPos = cur;
            // 记下当前进度: playCurrent 里会优先使用, 否则刷新会回到片头(或被旧 startPos 带偏)
            refreshResumePos = Math.max(0, cur);
            playCurrent();
        });
        // 重播: 从 0 重新播放当前集
        btnReplay.setOnClickListener(v -> {
            seekToTarget(0);
            if (kernel != null && !kernel.isPlaying()) kernel.play();
            Toast.makeText(this, "重新播放", Toast.LENGTH_SHORT).show();
            resetAutoHide();
        });
        // 循环: 播完自动重播本集
        btnLoop.setOnClickListener(v -> toggleLoop());
        // 内核: Exo <-> IJK 持久化切换并重放
        btnKernel.setOnClickListener(v -> toggleKernel());
        // 解码: IJK 硬解/软解切换(仅 IJK 生效)
        btnDecoder.setOnClickListener(v -> toggleDecoder());
        // 渲染: Exo 的 TextureView/SurfaceView 切换(仅 Exo 生效)
        btnRender.setOnClickListener(v -> toggleRender());
        // 片头跳过: 设置当前集跳过秒数
        btnIntro.setOnClickListener(v -> showIntroOutroDialog(true));
        // 片尾跳过: 设置当前集跳过秒数
        btnOutro.setOnClickListener(v -> showIntroOutroDialog(false));
        // 默认: 恢复默认音轨/字幕/倍速
        btnDefault.setOnClickListener(v -> resetDefault());
        // 音轨: 多音轨切换
        btnAudio.setOnClickListener(v -> showAudioDialog());
        updateKernelButton();
        updateDecoderButton();
        updateRenderButton();
        updateLoopButton();
        updateIntroOutroButtons();
        // 恢复上次弹幕开关设置 (兼容旧键 k_danmaku)
        String st = PrefUtils.get(PrefUtils.K_DANMU_ON, null);
        if (st == null) st = PrefUtils.get(K_DANMAKU, "1");
        danmakuOn = "1".equals(st);
        applyDanmakuState();
        // 应用弹幕样式(字号/透明度/速度/显示区域)
        danmakuView.applyStyle(
                Float.parseFloat(PrefUtils.get(PrefUtils.K_DANMU_SIZE, "24")),
                Float.parseFloat(PrefUtils.get(PrefUtils.K_DANMU_ALPHA, "1.0")),
                Float.parseFloat(PrefUtils.get(PrefUtils.K_DANMU_SPEED, "1.0")),
                Float.parseFloat(PrefUtils.get(PrefUtils.K_DANMU_AREA, "0.45")));

        // 进度条拖动: 拖动时预览时间, 松手后 seek
        seekBar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && kernel != null) {
                    long dur = kernel.getDuration();
                    if (dur > 0) {
                        long target = dur * progress / 1000;
                        tvPosition.setText(formatMs(target) + " / " + formatMs(dur));
                        // 拖动时中央大字浮层显示「目标 / 总时长」, 一眼看清快进到哪里
                        showGesture("⏩ " + formatMs(target) + "  /  " + formatMs(dur));
                        // 遥控器方向键调进度条(非触摸拖动): 原先只改显示、从不真正跳转, 表现就是"没反应"
                        if (!seeking) {
                            keySeekTarget = target;
                            sb.removeCallbacks(keySeekRunnable);
                            sb.postDelayed(keySeekRunnable, 180);
                        }
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar sb) {
                seeking = true;
                hideHandler.removeCallbacks(hideRunnable);
                hideHandler.removeCallbacks(hideGestureRunnable);
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar sb) {
                seeking = false;
                hideGesture();
                if (kernel != null) {
                    long dur = kernel.getDuration();
                    if (dur > 0) {
                        long target = dur * sb.getProgress() / 1000;
                        seekToTarget(target);
                    }
                }
                resetAutoHide();
            }
        });

        // 焦点缩放动画
        setupFocusAnim(btnBack);
        setupFocusAnim(findViewById(R.id.btnSeek));
        setupFocusAnim(findViewById(R.id.btnPrev));
        setupFocusAnim(findViewById(R.id.btnNext));
        setupFocusAnim(btnPlayPause);
        setupFocusAnim(btnSpeed);
        setupFocusAnim(btnQuality);
        setupFocusAnim(btnSubtitle);
        setupFocusAnim(btnDanmaku);
        setupFocusAnim(btnP2P);
        setupFocusAnim(btnRefresh);
        setupFocusAnim(btnReplay);
        setupFocusAnim(btnLoop);
        setupFocusAnim(btnKernel);
        setupFocusAnim(btnDecoder);
        setupFocusAnim(btnRender);
        setupFocusAnim(btnIntro);
        setupFocusAnim(btnOutro);
        setupFocusAnim(btnDefault);
        setupFocusAnim(btnAudio);
        setupFocusAnim(btnSleep);
        setupFocusAnim(findViewById(R.id.btnEpisodes));
        setupFocusAnim(btnMore);

        // 选集平铺网格: 列数按屏宽自适应(投影仪/电视更宽则更多列), 约三行铺满便于遥控器选择
        rvEpisodes.setLayoutManager(new GridLayoutManager(this, ScreenUtil.episodeColumns(this)));
        episodeAdapter = new EpisodeAdapter();
        rvEpisodes.setAdapter(episodeAdapter);
        episodeAdapter.submit(episodes, index);
        episodeAdapter.setOnClick((i, ep) -> {
            // 选完自动收起面板, 回到播放画面
            hideEpisodePanel();
            switchEpisode(i);
        });
        // 选集收纳: 超过 30 集时按 1-30 / 31-60 ... 分组
        buildEpisodeRangeRow();

        initPlayer();
        updatePlayPauseLabel();
        playCurrent();
        maybeAutoSelectFastestLine();
        // 首次进入不弹控制层(倍速/快进那一栏), 画面直接全屏播放;
        // 点一下画面或按遥控器方向键即可唤出控制条
        hideControls();
    }

    /** 会话身份: 站点|影片, 与线路/集号一起判断"是不是同一集" */
    private String vodKey() {
        return (site == null ? "" : site.getKey()) + "|" + (vod == null ? "" : vod.vod_id);
    }

    private Site findSite(String key) {
        // 网盘/推送直连: 使用非爬虫的合成站点, ep.url 即真实直链
        if ("_drive".equals(key) || "_push".equals(key)) {
            Site s = new Site();
            s.setKey(key);
            s.setName("_drive".equals(key) ? "网盘" : "推送");
            s.setType(0);
            return s;
        }
        for (Site s : ApiConfig.get().getSites()) {
            if (s.getKey().equals(key)) return s;
        }
        return ApiConfig.get().getHomeSite();
    }

    private void initPlayer() {
        // 复用详情页小窗的共享播放器: 引擎、解码器、已下载缓冲都是同一份,
        // 画面直接接过来就能继续播 —— 影视仓"小窗→全屏不带一丝卡顿"的关键.
        PlayerSession session = PlayerSession.get();
        if (reuseSharedPlayer && session.matches(vodKey(), flag, index)
                && session.kernel() instanceof ExoKernel) {
            kernel = session.kernel();
            adoptedKernel = true;
            sessionResumePending = true;
            currentKernel = PrefUtils.PLAYER_EXO;
            kernel.attachView(playerContainer);
            android.util.Log.i("PlayActivity", "adopt shared player index=" + index
                    + " pos=" + kernel.getPosition());
        } else {
            // 根据 PrefUtils 选择内核: exo / ijk (硬解/软解)
            String playerType = PrefUtils.get(PrefUtils.K_PLAYER, PrefUtils.PLAYER_EXO);
            currentKernel = playerType;
            kernel = createKernel(PrefUtils.PLAYER_IJK.equals(playerType));
            kernel.init(this, playerContainer);
        }
        // 恢复上次倍速
        float saved = loadSpeed();
        speedIndex = 2;
        for (int i = 0; i < SPEEDS.length; i++) {
            if (Math.abs(SPEEDS[i] - saved) < 0.01f) { speedIndex = i; break; }
        }
        kernel.setSpeed(SPEEDS[speedIndex]);
        btnSpeed.setText("倍速 " + formatSpeed(SPEEDS[speedIndex]));
        setupKernelListener();
        updateKernelButton();
        updateDecoderButton();
        updateRenderButton();
    }

    /** 按当前内核类型 + 解码/渲染配置创建内核 */
    private PlayerKernel createKernel(boolean ijk) {
        if (ijk) {
            String mode = PrefUtils.get(PrefUtils.K_IJK_DECODER, PrefUtils.IJK_HARDWARE);
            boolean hw = PrefUtils.IJK_HARDWARE.equals(mode);
            return new IjkKernel(hw);
        }
        return new ExoKernel();
    }

    /** 释放当前内核并按当前配置重建, 从当前进度续播(不回到片头) */
    private void rebuildKernel() {
        // 必须在 release 之前取位置: 否则重建后只能从 pendingPos(通常是开播位置/0)开始,
        // 表现为"换内核后从头播放"
        if (kernel != null) {
            long cur = kernel.getPosition();
            // 出错回退时 getPosition() 可能已经是 0, 用每秒刷新的最近进度兜底
            if (cur <= 0) cur = lastPlayPosition;
            if (cur > 0) pendingPos = cur;
            if (kernel.isPlaying()) pendingPlaying = true;
        }
        if (kernel != null) {
            if (adoptedKernel) {
                // 换内核/换渲染方式必须重建引擎: 共享会话作废(返回详情页后小窗会重新起播)
                PlayerSession.get().release();
                adoptedKernel = false;
            } else {
                kernel.release();
            }
            kernel = null;
        }
        kernel = createKernel(PrefUtils.PLAYER_IJK.equals(currentKernel));
        kernel.init(this, playerContainer);
        kernel.setSpeed(SPEEDS[speedIndex]);
        setupKernelListener();
        updateKernelButton();
        updateDecoderButton();
        updateRenderButton();
        if (pendingUrl != null && !pendingUrl.isEmpty()) {
            kernel.setDataSource(pendingUrl, pendingHeaders, pendingPos);
            // 原来在播就继续播; 原来是暂停状态则保持暂停
            if (pendingPlaying) {
                kernel.play();
            } else {
                // IJK 的 playWhenReady 默认 true, 新建内核不 pause 会自己播起来
                kernel.pause();
            }
        }
        pendingPlaying = false;
    }

    /** 绑定内核回调(初始化与内核回退切换后共用) */
    private void setupKernelListener() {
        kernel.setListener(new PlayerKernel.Listener() {
            @Override
            public void onStateChanged(int state) {
                if (state == PlayerKernel.STATE_ENDED) {
                    if (sleepAtEpisodeEnd) {
                        // 本集播完停止: 不自动下一集/循环, 停在结尾并清除定时
                        sleepAtEpisodeEnd = false;
                        updateSleepButton();
                        if (kernel != null) kernel.pause();
                        Toast.makeText(PlayActivity.this, "本集已播完，定时关闭", Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (loopOn) {
                        // 循环播放: 回到本集开头重播
                        seekToTarget(0);
                        if (kernel != null) kernel.play();
                    } else if (index < episodes.size() - 1) {
                        switchEpisode(index + 1);
                    } else {
                        finish();
                    }
                }
                // 卡顿监控: 连续缓冲超过 15 秒说明该线路太慢(源端限速/CDN 拥塞),
                // 自动换一条线路重试, 避免用户对着转圈干等.
                // 注意状态回调只在变化时触发, 所以用延时任务判断"一直没缓过来".
                if (state == PlayerKernel.STATE_BUFFERING) {
                    posHandler.removeCallbacks(stallRunnable);
                    posHandler.postDelayed(stallRunnable, 15000);
                } else {
                    posHandler.removeCallbacks(stallRunnable);
                }
                // 卡顿缓冲时屏幕中央显示加载动画 + 当前网速, 就绪/结束后隐藏
                if (state == PlayerKernel.STATE_BUFFERING) {
                    showLoading();
                    // 缓冲时中央让位给加载浮层, 避免两个居中元素叠在一起
                    hidePlayStateIcon();
                } else {
                    hideLoading();
                }
                updatePlayPauseLabel();
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                playingState = isPlaying;
                updatePlayPauseLabel();
                // 播放/暂停统一按「5 秒无操作自动隐藏」处理
                resetAutoHide();
            }

            @Override
            public void onError(String message) {
                // 内核自动回退: 首选内核失败时切换到另一内核重试一次
                if (!kernelFellBack && pendingUrl != null && !pendingUrl.isEmpty()) {
                    kernelFellBack = true;
                    switchKernel();
                    return;
                }
                // 两个内核都播不了: 同一部片的其它线路先顶上(很多采集站有多条线路,
                // 单条线路挂掉时不该让用户自己去选集面板里试)
                if (switchToNextLine("当前线路无法播放，已自动切换线路")) return;
                com.seanming.player.util.DiagnosticLog.log("Play", "play failed: " + message
                        + " vod=" + (vod != null ? vod.vod_name : "-"));
                Toast.makeText(PlayActivity.this, "播放失败: " + message, Toast.LENGTH_LONG).show();
            }

            @Override
            public void onQualitiesChanged(List<PlayerKernel.Quality> list) {
                qualities = list != null ? list : new ArrayList<>();
                // 更新清晰度按钮文案: 单档位隐藏按钮, 多档位显示档位数
                if (btnQuality != null) {
                    if (qualities.size() > 1) {
                        btnQuality.setVisibility(View.VISIBLE);
                        btnQuality.setText("清晰度");
                    } else {
                        btnQuality.setVisibility(View.GONE);
                    }
                }
                // 同步字幕轨道: "字幕"按钮始终可见(支持内嵌切换 + 外部字幕加载)
                subtitles = kernel != null ? kernel.getSubtitleTracks() : new ArrayList<>();
                if (btnSubtitle != null) {
                    btnSubtitle.setVisibility(View.VISIBLE);
                }
            }

            @Override
            public void onVideoSizeChanged(int width, int height) {
                if (tvQuality != null) {
                    tvQuality.setText(width + "x" + height);
                }
            }
        });
    }

    /** 释放当前内核并切换到另一内核, 重放当前地址(内核失败自动回退用, 不持久化) */
    private void switchKernel() {
        boolean toIjk = !PrefUtils.PLAYER_IJK.equals(currentKernel);
        currentKernel = toIjk ? PrefUtils.PLAYER_IJK : PrefUtils.PLAYER_EXO;
        rebuildKernel();
        Toast.makeText(this, "已切换到" + (toIjk ? "IJK" : "Exo") + "内核重试", Toast.LENGTH_SHORT).show();
    }

    /**
     * 自动换线路: 换到该片还没试过的下一条线路, 保持当前集序号续播.
     *
     * <p>采集站普遍提供 2~5 条线路, 且单条线路随时可能挂掉或限速;
     * 以前遇到这种情况只会弹"播放失败", 要用户自己进选集面板一条条试.
     * 现在失败/长时间卡顿会自动换线, 全部线路都试过才提示失败.
     *
     * @param reason 换线提示文案
     * @return 是否成功换到新线路
     */
    private boolean switchToNextLine(String reason) {
        if (vod == null || vod.playFlags == null || vod.playFlags.size() <= 1) return false;
        // 只换到"直链可播"的线路(m3u8/mp4 等).
        // 苹果CMS 常见的 share/xxx、/play/xxx 是网页播放页, 播放器解不了,
        // 换过去只会从"卡"变成"直接黑屏报错", 不如留在原线路继续缓冲.
        for (Map.Entry<String, List<Vod.Episode>> e : vod.playFlags.entrySet()) {
            String f = e.getKey();
            if (triedFlags.contains(f)) continue;
            List<Vod.Episode> eps = e.getValue();
            if (eps == null || eps.isEmpty()) continue;
            if (!isDirectUrl(eps.get(0).url)) continue;
            if (switchToLine(f, reason)) return true;
        }
        return false;
    }

    /** 切换到指定线路并保持当前集/进度续播 */
    private boolean switchToLine(String targetFlag, String reason) {
        if (vod == null || vod.playFlags == null) return false;
        List<Vod.Episode> eps = vod.playFlags.get(targetFlag);
        if (eps == null || eps.isEmpty()) return false;
        triedFlags.add(targetFlag);
        flag = targetFlag;
        episodes = eps;
        // 新线路集数可能更少: 序号夹到有效范围
        if (index >= episodes.size()) index = episodes.size() - 1;
        if (index < 0) index = 0;
        kernelFellBack = false;
        posHandler.removeCallbacks(stallRunnable);
        // 选集面板与页码范围按新线路重建
        if (episodeAdapter != null) {
            // 适配器持有的是选集数据副本, 换线后必须一起替换, 否则点选集还会播旧线路
            episodeAdapter.submit(episodes, index);
            buildEpisodeRangeRow();
            selectEpisodeRange(index / EPISODE_RANGE_SIZE);
        }
        // 换线保持当前进度续播(刚进播放页还没播起来时沿用本集的开播位置)
        long p = kernel != null ? kernel.getPosition() : 0;
        if (p <= 0) p = currentStartPos;
        refreshResumePos = Math.max(0, p);
        Toast.makeText(this, reason + ": " + targetFlag, Toast.LENGTH_SHORT).show();
        playCurrent();
        return true;
    }

    /**
     * 起播后后台测速: 当前线路明显比其它线路慢(>2 倍且超过 1.5s)或不可达时自动切到最快线路.
     * 用户为该剧手动选过线路时尊重用户选择, 不自动切换.
     */
    private void maybeAutoSelectFastestLine() {
        if (vod == null || vod.playFlags == null || vod.playFlags.size() <= 1 || site == null) return;
        String manual = PrefUtils.get(PrefUtils.lineKey(site.getKey(), vod.vod_id), null);
        if (manual != null && !manual.isEmpty()) return;
        final String initialFlag = flag;
        LineSpeedTester.test(site, vod.playFlags, result -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (!initialFlag.equals(flag)) return; // 期间已自动换线, 不再干预
            if (result.order.isEmpty()) return;
            String best = result.order.get(0);
            if (best.equals(flag)) return;
            Long cur = result.latency.get(flag);
            if (cur == null || cur == LineSpeedTester.UNKNOWN) return; // 爬虫线路无法测速
            Long bestLat = result.latency.get(best);
            if (bestLat == null || bestLat < 0) return;
            if (cur >= 0 && cur <= 1500) return; // 当前够快
            if (cur >= 0 && cur < bestLat * 2) return;
            switchToLine(best, "已自动选择最快线路(" + bestLat + "ms)");
        }));
    }

    /** 播放页「内核」按钮: 持久化切换 Exo <-> IJK 并重放 */
    private void toggleKernel() {
        boolean toIjk = !PrefUtils.PLAYER_IJK.equals(currentKernel);
        currentKernel = toIjk ? PrefUtils.PLAYER_IJK : PrefUtils.PLAYER_EXO;
        PrefUtils.put(PrefUtils.K_PLAYER, currentKernel);
        rebuildKernel();
        Toast.makeText(this, "已切换为 " + (toIjk ? "IJK 内核" : "Exo 内核") + ", 持久化保存", Toast.LENGTH_SHORT).show();
    }

    /** 解码按钮: IJK 硬解/软解切换(仅 IJK 生效) */
    private void toggleDecoder() {
        if (PrefUtils.PLAYER_EXO.equals(currentKernel)) {
            Toast.makeText(this, "解码切换仅 IJK 内核生效, 请先切换到 IJK", Toast.LENGTH_SHORT).show();
            return;
        }
        String cur = PrefUtils.get(PrefUtils.K_IJK_DECODER, PrefUtils.IJK_HARDWARE);
        String next = PrefUtils.IJK_HARDWARE.equals(cur) ? PrefUtils.IJK_SOFTWARE : PrefUtils.IJK_HARDWARE;
        PrefUtils.put(PrefUtils.K_IJK_DECODER, next);
        rebuildKernel();
        Toast.makeText(this, "已切换为 " + (PrefUtils.IJK_HARDWARE.equals(next) ? "硬解" : "软解"), Toast.LENGTH_SHORT).show();
    }

    /** 渲染按钮: Exo 的 TextureView/SurfaceView 切换(仅 Exo 生效) */
    private void toggleRender() {
        if (PrefUtils.PLAYER_IJK.equals(currentKernel)) {
            Toast.makeText(this, "渲染切换仅 Exo 内核生效, 请先切换到 Exo", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean surface = "surface".equals(PrefUtils.get(PrefUtils.K_RENDER, "texture"));
        PrefUtils.put(PrefUtils.K_RENDER, surface ? "texture" : "surface");
        rebuildKernel();
        Toast.makeText(this, "渲染方式: " + (surface ? "TextureView" : "SurfaceView"), Toast.LENGTH_SHORT).show();
    }

    /** 循环开关: 播完自动重播本集(持久化) */
    private void toggleLoop() {
        loopOn = !loopOn;
        PrefUtils.put(PrefUtils.K_LOOP, loopOn ? "1" : "0");
        updateLoopButton();
        Toast.makeText(this, loopOn ? "循环播放已开启" : "循环播放已关闭", Toast.LENGTH_SHORT).show();
    }

    /** 恢复默认: 音轨/字幕/倍速 1.0x */
    private void resetDefault() {
        if (kernel != null) {
            kernel.resetTracks();
            kernel.setSpeed(1.0f);
        }
        speedIndex = 2;
        btnSpeed.setText("倍速 1.0x");
        saveSpeed(1.0f);
        Toast.makeText(this, "已恢复默认(音轨/字幕/倍速 1.0x)", Toast.LENGTH_SHORT).show();
        resetAutoHide();
    }

    /** 音轨选择对话框 */
    private void showAudioDialog() {
        List<PlayerKernel.AudioTrack> tracks = kernel != null ? kernel.getAudioTracks() : new ArrayList<>();
        if (tracks.isEmpty()) {
            Toast.makeText(this, "当前视频无多音轨", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[tracks.size() + 1];
        labels[0] = "默认音轨";
        for (int i = 0; i < tracks.size(); i++) labels[i + 1] = tracks.get(i).label;
        new AlertDialog.Builder(this)
                .setTitle("选择音轨")
                .setItems(labels, (d, which) -> {
                    if (which == 0) {
                        kernel.selectAudioTrack(null);
                    } else {
                        kernel.selectAudioTrack(tracks.get(which - 1));
                    }
                    resetAutoHide();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 片头/片尾跳过对话框(秒数持久化到当前集) */
    private void showIntroOutroDialog(final boolean isIntro) {
        final int[] opts = {0, 2, 5, 10, 15, 30, 60};
        String[] labels = new String[opts.length];
        int cur = isIntro ? introSkipSec : outroSkipSec;
        for (int i = 0; i < opts.length; i++) {
            labels[i] = opts[i] == 0 ? "不跳过" : opts[i] + " 秒" + (opts[i] == cur ? "  ✓" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle(isIntro ? "片头跳过" : "片尾跳过")
                .setItems(labels, (d, which) -> {
                    int sec = opts[which];
                    String key = isIntro
                            ? PrefUtils.introKey(vod.vod_id, flag, index)
                            : PrefUtils.outroKey(vod.vod_id, flag, index);
                    PrefUtils.putInt(key, sec);
                    if (isIntro) introSkipSec = sec; else outroSkipSec = sec;
                    updateIntroOutroButtons();
                    Toast.makeText(this, (isIntro ? "片头" : "片尾") + "跳过已设为 "
                            + (sec == 0 ? "无" : sec + " 秒"), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void updateKernelButton() {
        if (btnKernel != null) {
            btnKernel.setText("内核 " + (PrefUtils.PLAYER_IJK.equals(currentKernel) ? "IJK" : "Exo"));
        }
    }

    private void updateDecoderButton() {
        if (btnDecoder != null) {
            boolean hw = PrefUtils.IJK_HARDWARE.equals(PrefUtils.get(PrefUtils.K_IJK_DECODER, PrefUtils.IJK_HARDWARE));
            btnDecoder.setText("解码 " + (hw ? "硬解" : "软解"));
        }
    }

    private void updateRenderButton() {
        if (btnRender != null) {
            boolean surface = "surface".equals(PrefUtils.get(PrefUtils.K_RENDER, "texture"));
            btnRender.setText("渲染 " + (surface ? "S" : "T"));
        }
    }

    private void updateLoopButton() {
        if (btnLoop != null) {
            btnLoop.setText(loopOn ? "循环 开" : "循环 关");
            btnLoop.setTextColor(getResources().getColor(loopOn ? R.color.sm_primary : R.color.sm_text_dim));
        }
    }

    private void updateIntroOutroButtons() {
        if (btnIntro != null) btnIntro.setText(introSkipSec > 0 ? "片头 跳" + introSkipSec + "s" : "片头 跳过");
        if (btnOutro != null) btnOutro.setText(outroSkipSec > 0 ? "片尾 跳" + outroSkipSec + "s" : "片尾 跳过");
    }

    /** bytes/s -> KB/s / MB/s 显示 */
    private static String formatSpeedBytes(long bytesPerSec) {
        if (bytesPerSec <= 0) return "0 B/s";
        if (bytesPerSec < 1024) return bytesPerSec + " B/s";
        if (bytesPerSec < 1024 * 1024) return String.format("%.1f KB/s", bytesPerSec / 1024.0);
        return String.format("%.1f MB/s", bytesPerSec / 1024.0 / 1024.0);
    }

    /** 显示缓冲/加载中浮层(屏幕中央: 加载动画 + 当前网速) */
    private void showLoading() {
        if (loadingView != null) loadingView.setVisibility(View.VISIBLE);
    }

    /** 隐藏缓冲/加载中浮层 */
    private void hideLoading() {
        if (loadingView != null) loadingView.setVisibility(View.GONE);
    }

    /** 「选集」按钮: 展开/收起选集平铺网格 */
    private void toggleEpisodePanel() {
        if (episodePanel == null) return;
        if (episodePanel.getVisibility() == View.VISIBLE) {
            hideEpisodePanel();
        } else {
            showEpisodePanel();
        }
    }

    /** 展开选集平铺网格: 收起底部控制条/进度, 焦点落到当前集 */
    private void showEpisodePanel() {
        if (episodePanel == null) return;
        episodePanel.setVisibility(View.VISIBLE);
        // 面板覆盖底部区域, 暂时收起控制条/进度/更多浮层, 避免重叠
        if (controlBar != null) controlBar.setVisibility(View.GONE);
        if (seekBar != null) seekBar.setVisibility(View.GONE);
        if (tvPosition != null) tvPosition.setVisibility(View.GONE);
        if (tvQuality != null) tvQuality.setVisibility(View.GONE);
        if (tvTopInfo != null) tvTopInfo.setVisibility(View.GONE);
        if (morePanel != null) morePanel.setVisibility(View.GONE);
        hideHandler.removeCallbacks(hideRunnable);
        // 收纳: 自动切到当前集所在的页码范围, 并把焦点落到当前集
        selectEpisodeRange(Math.max(index, 0) / EPISODE_RANGE_SIZE);
        if (rvEpisodes != null) {
            rvEpisodes.post(() -> {
                int local = Math.max(0, index - episodeRangeStart);
                if (local > 0) rvEpisodes.scrollToPosition(local);
                RecyclerView.ViewHolder vh = rvEpisodes.findViewHolderForAdapterPosition(local);
                if (vh != null) vh.itemView.requestFocus();
            });
        }
    }

    /** 收起选集网格并恢复底部控制条 */
    private void hideEpisodePanel() {
        if (episodePanel == null) return;
        episodePanel.setVisibility(View.GONE);
        setControlsVisibility(View.VISIBLE);
        controlsVisible = true;
        resetAutoHide();
    }

    // ================= 更多浮层(第二行功能按钮收纳) =================

    /** 「更多」是否展开 */
    private boolean morePanelOpen() {
        return morePanel != null && morePanel.getVisibility() == View.VISIBLE;
    }

    /** 「更多」按钮: 展开/收起第二行功能按钮 */
    private void toggleMorePanel() {
        if (morePanelOpen()) {
            hideMorePanel();
        } else {
            showMorePanel();
        }
    }

    /** 展开更多浮层: 焦点落到第一个功能按钮, 暂停自动隐藏计时 */
    private void showMorePanel() {
        if (morePanel == null) return;
        morePanel.setVisibility(View.VISIBLE);
        hideHandler.removeCallbacks(hideRunnable);
        morePanel.post(() -> {
            // 倍速已移到第1行, 这里聚焦浮层内第一个可见按钮
            View first = (btnQuality != null && btnQuality.getVisibility() == View.VISIBLE)
                    ? btnQuality : btnSubtitle;
            if (first != null) first.requestFocus();
        });
    }

    /** 收起更多浮层: 焦点回到「更多」按钮, 恢复自动隐藏计时 */
    private void hideMorePanel() {
        if (morePanel == null) return;
        morePanel.setVisibility(View.GONE);
        hideHandler.removeCallbacks(hideRunnable);
        if (btnMore != null && btnMore.getVisibility() == View.VISIBLE) btnMore.requestFocus();
        resetAutoHide();
    }

    /** 构建页码范围行(1-30 / 31-60 ...), 剧集不超过一页时不显示 */
    private void buildEpisodeRangeRow() {
        if (episodeRangeRow == null) return;
        episodeRangeRow.removeAllViews();
        int total = episodes == null ? 0 : episodes.size();
        int groups = (total + EPISODE_RANGE_SIZE - 1) / EPISODE_RANGE_SIZE;
        // 只有一页时无需收纳, 直接隐藏整行
        if (episodeRangeScroll != null) {
            episodeRangeScroll.setVisibility(groups > 1 ? View.VISIBLE : View.GONE);
        }
        if (groups <= 1) return;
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
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 14, 0);
            tv.setLayoutParams(lp);
            setupFocusAnim(tv);
            tv.setOnClickListener(v -> selectEpisodeRange(group));
            episodeRangeRow.addView(tv);
        }
    }

    /** 只展示第 group 页剧集(每 EPISODE_RANGE_SIZE 集一页), 并同步页码高亮 */
    private void selectEpisodeRange(int group) {
        int total = episodes == null ? 0 : episodes.size();
        int groups = (total + EPISODE_RANGE_SIZE - 1) / EPISODE_RANGE_SIZE;
        if (groups <= 0) groups = 1;
        if (group < 0) group = 0;
        if (group >= groups) group = groups - 1;
        episodeRangeStart = group * EPISODE_RANGE_SIZE;
        if (episodeAdapter != null) {
            episodeAdapter.setRange(episodeRangeStart, Math.min(episodeRangeStart + EPISODE_RANGE_SIZE, total));
        }
        if (episodeRangeRow != null) {
            for (int i = 0; i < episodeRangeRow.getChildCount(); i++) {
                View child = episodeRangeRow.getChildAt(i);
                if (child instanceof TextView) ((TextView) child).setSelected(i == group);
            }
        }
        if (rvEpisodes != null) rvEpisodes.scrollToPosition(0);
    }

    /** 切换控制层显隐: 播放时点击视频区域显示/隐藏控制条 */
    private void toggleControls() {
        if (controlsVisible) {
            hideControls();
        } else {
            showControls();
        }
    }

    /** 显示控制层, 播放状态下启动自动隐藏计时 */
    private void showControls() {
        controlsVisible = true;
        setControlsVisibility(View.VISIBLE);
        resetAutoHide();
        // 焦点落到播放/暂停按钮, 方便遥控器继续用方向键导航
        if (btnPlayPause != null) btnPlayPause.requestFocus();
    }

    /** 隐藏控制层(不遮挡视频) */
    private void hideControls() {
        controlsVisible = false;
        setControlsVisibility(View.GONE);
        // 选集面板一并隐藏, 避免遮挡视频
        if (episodePanel != null) episodePanel.setVisibility(View.GONE);
        hideHandler.removeCallbacks(hideRunnable);
    }

    /** 统一设置控制层各 View 的可见性 */
    private void setControlsVisibility(int visibility) {
        if (btnBack != null) btnBack.setVisibility(visibility);
        if (tvTitle != null) tvTitle.setVisibility(visibility);
        if (controlBar != null) controlBar.setVisibility(visibility);
        if (seekBar != null) seekBar.setVisibility(visibility);
        if (tvPosition != null) tvPosition.setVisibility(visibility);
        if (tvQuality != null) tvQuality.setVisibility(visibility);
        if (tvTopInfo != null) tvTopInfo.setVisibility(visibility);
        if (btnFullscreen != null) btnFullscreen.setVisibility(visibility);
        // 控制层整体隐藏时, 更多浮层一并收起
        if (morePanel != null && visibility == View.GONE) morePanel.setVisibility(View.GONE);
    }

    // ================= 手机全屏切换 =================

    /** 右下角全屏按钮: 横屏 <-> 竖屏 切换(对齐主流手机视频 App 的操作习惯) */
    private void toggleFullscreen() {
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        setRequestedOrientation(landscape
                ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
    }

    /**
     * 屏幕旋转回调.
     *
     * <p>播放页在清单里声明了 {@code configChanges=orientation|screenSize}, 所以旋转时 Activity
     * 不会重建、布局也不会重新加载 —— 手机横屏继续用竖屏那套布局, 靠"视频区占满整屏 + 控件浮层"
     * 直接得到全屏效果(视频区本就是 weight=1 的整屏容器)。这里只需同步两件事:
     * 全屏按钮图标、以及把下方选集抽屉收起, 让视频铺满。
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        if (landscape) enterImmersiveFullscreen();
        if (btnFullscreen != null) {
            btnFullscreen.setImageResource(landscape
                    ? R.drawable.ic_fullscreen_exit : R.drawable.ic_fullscreen);
            btnFullscreen.setContentDescription(landscape ? "退出全屏" : "全屏");
        }
        if (landscape && episodePanel != null && episodePanel.getVisibility() == View.VISIBLE) {
            hideEpisodePanel();
        }
    }

    /** 重置自动隐藏计时: 控制层可见时, 5 秒无操作即自动隐藏(播放/暂停均生效) */
    private void resetAutoHide() {
        hideHandler.removeCallbacks(hideRunnable);
        // 选集面板/更多浮层展开时不自动隐藏, 避免挑选时被收起
        boolean episodePanelOpen = episodePanel != null && episodePanel.getVisibility() == View.VISIBLE;
        if (controlsVisible && !episodePanelOpen && !morePanelOpen()) {
            hideHandler.postDelayed(hideRunnable, AUTO_HIDE_DELAY);
        }
    }

    /**
     * 所有用户主动跳转(快进快退/进度条/手势/对话框/片头跳过)统一走这里:
     * 记录目标位置并立即回显, 连续快进时才能正确累加(Exo seek 后 getPosition 有延迟, 直接基于它会丢步).
     */
    private void seekToTarget(long targetMs) {
        if (kernel == null) return;
        long dur = kernel.getDuration();
        if (targetMs < 0) targetMs = 0;
        if (dur > 0 && targetMs > dur) targetMs = dur;
        seekTargetPos = targetMs;
        seekTargetAt = System.currentTimeMillis();
        android.util.Log.i("PlayActivity", "seekTo target=" + targetMs + " cur=" + kernel.getPosition());
        kernel.seekTo(targetMs);
        if (tvPosition != null) {
            tvPosition.setText(formatMs(targetMs) + (dur > 0 ? " / " + formatMs(dur) : ""));
        }
        if (seekBar != null && dur > 0) {
            seekBar.setProgress((int) (targetMs * 1000 / dur));
        }
    }

    /** 快退/快进(遥控器媒体键/方向键): 中央浮层显示「目标 / 总时长」 */
    private void seekBy(long deltaMs) {
        if (kernel == null) return;
        long dur = kernel.getDuration();
        long base = kernel.getPosition();
        // 连续按键时基于上一次的目标位置累加, 否则每次都在原地 +10s
        if (seekTargetPos >= 0 && System.currentTimeMillis() - seekTargetAt < 3000) {
            base = seekTargetPos;
        }
        long target = base + deltaMs;
        if (target < 0) target = 0;
        if (dur > 0 && target > dur) target = dur;
        seekToTarget(target);
        // 无需固定 ±10s 按钮: 直接显示跳到的时间与总时长
        showGesture((deltaMs > 0 ? "⏩ 快进  " : "⏪ 快退  ") + formatMs(target)
                + (dur > 0 ? "  /  " + formatMs(dur) : ""));
        hideHandler.removeCallbacks(hideGestureRunnable);
        hideHandler.postDelayed(hideGestureRunnable, 1200);
        resetAutoHide();
    }

    /**
     * 快进/跳转面板: 拖动选择目标时间, 大字实时显示「目标时间 / 总时长」,
     * 这样一眼就知道快进到了哪里, 不再需要 ±10s 固定步进按钮.
     */
    private void showSeekDialog() {
        if (kernel == null) return;
        // 对话框期间不做自动隐藏, 关闭后再重新计时
        hideHandler.removeCallbacks(hideRunnable);
        final long dur = kernel.getDuration();
        if (dur <= 0) {
            Toast.makeText(this, "时长未知, 请稍后再试", Toast.LENGTH_SHORT).show();
            return;
        }
        final long cur = kernel.getPosition();

        final TextView tvTime = new TextView(this);
        tvTime.setGravity(android.view.Gravity.CENTER);
        ScreenUtil.setTextSize(tvTime, R.dimen.sm_text_clock);
        tvTime.setTextColor(getResources().getColor(R.color.sm_text));
        tvTime.setText(formatMs(cur) + "  /  " + formatMs(dur));

        final TextView tvHint = new TextView(this);
        tvHint.setGravity(android.view.Gravity.CENTER);
        ScreenUtil.setTextSize(tvHint, R.dimen.sm_text_small);
        tvHint.setTextColor(getResources().getColor(R.color.sm_text_dim));
        tvHint.setText("当前 " + formatMs(cur) + "  ·  拖动选择目标时间");

        final android.widget.SeekBar bar = new android.widget.SeekBar(this);
        bar.setMax(1000);
        // 遥控器方向键每按一次约 10 秒(默认 5% 动不动几分钟, 很难调到想去的点)
        bar.setKeyProgressIncrement((int) Math.max(1, Math.min(1000, 10000L * 1000 / dur)));
        bar.setProgress((int) (cur * 1000 / dur));
        bar.setPadding(30, 40, 30, 40);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 32, 48, 16);
        box.addView(tvTime);
        box.addView(tvHint);
        box.addView(bar);

        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar sb, int progress, boolean fromUser) {
                long target = dur * progress / 1000;
                tvTime.setText(formatMs(target) + "  /  " + formatMs(dur));
                tvHint.setText("当前 " + formatMs(kernel != null ? kernel.getPosition() : cur)
                        + "  ·  跳转到 " + formatMs(target));
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar sb) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar sb) { }
        });

        new AlertDialog.Builder(this)
                .setTitle("快进 / 跳转时间")
                .setView(box)
                .setPositiveButton("跳转", (d, w) -> {
                    long target = dur * bar.getProgress() / 1000;
                    seekToTarget(target);
                    showGesture("⏩ 已跳转  " + formatMs(target) + "  /  " + formatMs(dur));
                    hideHandler.removeCallbacks(hideGestureRunnable);
                    hideHandler.postDelayed(hideGestureRunnable, 1500);
                    resetAutoHide();
                })
                .setNegativeButton("取消", (d, w) -> resetAutoHide())
                .show();
    }

    /** 手势控制: 横向拖动=进度, 左侧纵向=亮度, 右侧纵向=音量 */
    private boolean handleGesture(MotionEvent e) {
        int width = playerContainer.getWidth();
        int height = playerContainer.getHeight();
        switch (e.getAction()) {
            case MotionEvent.ACTION_DOWN:
                gestureStartX = (int) e.getX();
                gestureStartY = (int) e.getY();
                long curPos = kernel != null ? kernel.getPosition() : 0;
                // 尚未落地的 seek 以本地目标为基准, 否则刚快进完再拖会从旧位置起算
                if (seekTargetPos >= 0 && System.currentTimeMillis() - seekTargetAt < 3000) {
                    curPos = seekTargetPos;
                }
                gestureStartPos = curPos;
                gestureTargetMs = -1;
                gestureStartBrightness = getWindow().getAttributes().screenBrightness;
                if (gestureStartBrightness < 0.01f) gestureStartBrightness = 0.5f;
                gestureStartVolume = audioManager != null
                        ? audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) : 0;
                gestureMode = 0;
                return true;
            case MotionEvent.ACTION_MOVE: {
                int dx = (int) e.getX() - gestureStartX;
                int dy = (int) e.getY() - gestureStartY;
                if (gestureMode == 0) {
                    if (Math.abs(dx) > 20 && Math.abs(dx) > Math.abs(dy)) {
                        gestureMode = 1; // 进度
                    } else if (Math.abs(dy) > 20) {
                        gestureMode = gestureStartX < width / 2 ? 2 : 3; // 亮度/音量
                    } else {
                        return true;
                    }
                }
                if (gestureMode == 1) {
                    long dur = kernel != null ? kernel.getDuration() : 0;
                    if (dur <= 0) return true;
                    long target = gestureStartPos + (long) (dx * 1.0 / width * dur);
                    if (target < 0) target = 0;
                    if (target > dur) target = dur;
                    // 拖动过程只预览目标时间, 松手才真正跳转:
                    // 之前每帧都 seekTo 会把 Exo 的加载任务反复打断, 表现就是拖了不跟手/跳不准
                    gestureTargetMs = target;
                    showGesture("进度  " + formatMs(target) + " / " + formatMs(dur));
                } else if (gestureMode == 2) {
                    float b = gestureStartBrightness + (gestureStartY - (int) e.getY()) * 1.0f / height;
                    b = Math.max(0.01f, Math.min(1.0f, b));
                    setBrightness(b);
                    showGesture("亮度  " + (int) (b * 100) + "%");
                } else if (gestureMode == 3) {
                    int vol = gestureStartVolume + (int) ((gestureStartY - (int) e.getY()) * 1.0f / height * maxVolume);
                    vol = Math.max(0, Math.min(maxVolume, vol));
                    setVolume(vol);
                    showGesture("音量  " + (maxVolume > 0 ? (int) (vol * 100.0 / maxVolume) : 0) + "%");
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                // 无拖动(=短按点击)时切换控制条显示, 让触屏设备也能点屏呼出控制层
                boolean tap = (gestureMode == 0);
                int mode = gestureMode;
                gestureMode = 0;
                if (mode == 1 && gestureTargetMs >= 0) {
                    seekToTarget(gestureTargetMs);
                    // 松手后短暂保留目标时间提示
                    hideHandler.removeCallbacks(hideGestureRunnable);
                    hideHandler.postDelayed(hideGestureRunnable, 700);
                } else {
                    hideGesture();
                }
                gestureTargetMs = -1;
                resetAutoHide();
                if (tap) toggleControls();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                gestureMode = 0;
                gestureTargetMs = -1;
                hideGesture();
                resetAutoHide();
                return true;
        }
        return false;
    }

    private void showGesture(String text) {
        if (tvGesture == null) return;
        tvGesture.setText(text);
        tvGesture.setVisibility(View.VISIBLE);
    }

    private void hideGesture() {
        if (tvGesture == null) return;
        tvGesture.setVisibility(View.GONE);
    }

    private void setBrightness(float b) {
        android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = b;
        getWindow().setAttributes(lp);
    }

    private void setVolume(int v) {
        if (audioManager != null) {
            audioManager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, v, 0);
        }
    }

    private void togglePlayPause() {
        if (kernel == null) return;
        if (playingState || kernel.isPlaying()) {
            kernel.pause();
            playingState = false;
        } else {
            kernel.play();
            // 乐观更新为播放态(实际播放由内核回调确认, 缓冲中回调会纠正为 false)
            playingState = true;
        }
        updatePlayPauseLabel();
        showPlayStateIcon(playingState);
    }

    /** 屏幕中央显示播放状态图标: 暂停时常显(一眼看出当前是暂停), 恢复播放时短暂提示后淡出 */
    private void showPlayStateIcon(boolean playing) {
        if (ivPlayState == null) return;
        ivPlayState.setImageResource(playing ? R.drawable.ic_state_play : R.drawable.ic_state_pause);
        ivPlayState.animate().cancel();
        ivPlayState.setAlpha(1f);
        ivPlayState.setVisibility(View.VISIBLE);
        if (playing) {
            ivPlayState.animate().alpha(0f).setStartDelay(600).setDuration(300)
                    .withEndAction(() -> {
                        if (ivPlayState != null) ivPlayState.setVisibility(View.GONE);
                    })
                    .start();
        }
    }

    private void hidePlayStateIcon() {
        if (ivPlayState == null) return;
        ivPlayState.animate().cancel();
        ivPlayState.setVisibility(View.GONE);
    }

    /**
     * 切换集数(下一集/上一集/选集/播完自动连播统一入口).
     * 换集前先把当前集进度写进历史, 新的一集一律从头播;
     * 不能走"外部传入的 startPos"或上一集的进度, 否则下一集会从中间开始播.
     */
    private void switchEpisode(int newIndex) {
        if (episodes == null || episodes.isEmpty()) return;
        if (newIndex < 0 || newIndex >= episodes.size() || newIndex == index) return;
        if (kernel != null) {
            long dur = kernel.getDuration();
            long pos = effectivePosition();
            // 已播完自动连播: 当前集记为从头开始, 否则下次从历史进来会停在片尾
            if (dur > 0 && pos >= dur - 1500) pos = 0;
            saveHistory(pos);
        }
        index = newIndex;
        launchStartPosUsed = true; // 开播位置只属于进入播放页的那一集
        refreshResumePos = -1;
        sessionResumePending = false;
        if (episodeAdapter != null) episodeAdapter.setSelected(index);
        playCurrent();
    }

    /** 下一集 */
    private void playNext() {
        if (episodes == null || episodes.isEmpty()) return;
        if (index < episodes.size() - 1) switchEpisode(index + 1);
    }

    /** 上一集 */
    private void playPrev() {
        if (episodes == null || episodes.isEmpty()) return;
        if (index > 0) switchEpisode(index - 1);
    }

    /**
     * 遥控器按键拦截: 支持投影仪/电视遥控器的方向键与媒体键控制播放.
     * 控制层隐藏(全屏播放)时, 方向键直接控制播放; 控制层显示时交给焦点系统导航.
     */
    /** 长按快进/快退状态: 短按 10s, 长按 2x→4x 加速预览目标时间, 松手才真正 seek */
    private int holdSeekDir = 0;
    private long holdSeekStart = 0;
    private long holdSeekTarget = -1;
    private final Handler holdSeekHandler = new Handler(Looper.getMainLooper());
    private final Runnable holdSeekTicker = new Runnable() {
        @Override
        public void run() {
            if (holdSeekDir == 0 || kernel == null) return;
            long elapsed = System.currentTimeMillis() - holdSeekStart;
            float mult = elapsed >= 2000 ? 4f : 2f;
            long dur = kernel.getDuration();
            // 每 250ms 一次, 倍速相对"10s/次快进": 2x = 20s/s, 4x = 40s/s
            holdSeekTarget += (long) (holdSeekDir * 10000L * mult * 0.25f);
            if (holdSeekTarget < 0) holdSeekTarget = 0;
            if (dur > 0 && holdSeekTarget > dur) holdSeekTarget = dur;
            showGesture((holdSeekDir > 0 ? "⏩ 快进 " : "⏪ 快退 ") + (int) mult + "x  "
                    + formatMs(holdSeekTarget) + (dur > 0 ? "  /  " + formatMs(dur) : ""));
            hideHandler.removeCallbacks(hideGestureRunnable);
            holdSeekHandler.postDelayed(this, 250);
        }
    };

    private void startHoldSeek(int dir) {
        holdSeekDir = dir;
        holdSeekStart = System.currentTimeMillis();
        long dur = kernel != null ? kernel.getDuration() : 0;
        long cur;
        if (seekTargetPos >= 0 && System.currentTimeMillis() - seekTargetAt < 3000) {
            cur = seekTargetPos;
        } else {
            cur = kernel != null ? kernel.getPosition() : 0;
        }
        if (cur < 0) cur = 0;
        if (dur > 0 && cur > dur) cur = dur;
        holdSeekTarget = cur;
        holdSeekHandler.removeCallbacks(holdSeekTicker);
        holdSeekHandler.postDelayed(holdSeekTicker, 300);
    }

    /** 松手: 长按已推进则一次性 seek 到预览目标; 短按在按下时已即时 seek */
    private void finishHoldSeek() {
        if (holdSeekDir == 0) return;
        holdSeekHandler.removeCallbacks(holdSeekTicker);
        long target = holdSeekTarget;
        boolean advanced = target >= 0 && Math.abs(target - seekTargetPos) > 100;
        holdSeekDir = 0;
        holdSeekTarget = -1;
        if (advanced) {
            seekToTarget(target);
            hideHandler.removeCallbacks(hideGestureRunnable);
            hideHandler.postDelayed(hideGestureRunnable, 800);
        }
        resetAutoHide();
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        // 长按快进/快退: 媒体键始终接管; 方向键仅在控制层隐藏(全屏观看)时接管
        int kc0 = event.getKeyCode();
        boolean isDpadSeek = kc0 == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                || kc0 == android.view.KeyEvent.KEYCODE_DPAD_RIGHT;
        boolean isMediaSeek = kc0 == android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                || kc0 == android.view.KeyEvent.KEYCODE_MEDIA_REWIND;
        if (isMediaSeek || (isDpadSeek && !controlsVisible)) {
            int dir = (kc0 == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                    || kc0 == android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) ? 1 : -1;
            if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                resetAutoHide();
                if (event.getRepeatCount() == 0) {
                    seekBy(dir * 10000L);
                    startHoldSeek(dir);
                }
                return true;
            } else if (event.getAction() == android.view.KeyEvent.ACTION_UP) {
                finishHoldSeek();
                return true;
            }
            return true;
        }
        if (event.getAction() == android.view.KeyEvent.ACTION_DOWN) {
            // 任意按键操作都重新计时: 控制层停留 5 秒无操作才隐藏
            resetAutoHide();
            switch (event.getKeyCode()) {
                case android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                case android.view.KeyEvent.KEYCODE_HEADSETHOOK:
                case android.view.KeyEvent.KEYCODE_MEDIA_PLAY:
                case android.view.KeyEvent.KEYCODE_MEDIA_PAUSE:
                    togglePlayPause();
                    return true;
                case android.view.KeyEvent.KEYCODE_MEDIA_NEXT:
                    playNext();
                    return true;
                case android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                    playPrev();
                    return true;
                case android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                    seekBy(10000);
                    return true;
                case android.view.KeyEvent.KEYCODE_MEDIA_REWIND:
                    seekBy(-10000);
                    return true;
                case android.view.KeyEvent.KEYCODE_BACK:
                    // 优先收起更多浮层/选集面板/控制层, 全部收起后才退出
                    if (morePanelOpen()) {
                        hideMorePanel();
                        return true;
                    }
                    if (episodePanel != null && episodePanel.getVisibility() == View.VISIBLE) {
                        hideEpisodePanel();
                        return true;
                    }
                    if (controlsVisible) {
                        hideControls();
                        return true;
                    }
                    // 浮层都收起后再按返回: 弹确认框, 防误触退出播放
                    showExitConfirm();
                    return true;
            }
            // 全屏播放(控制层隐藏)时, 遥控器方向键直接控制播放
            if (!controlsVisible) {
                switch (event.getKeyCode()) {
                    case android.view.KeyEvent.KEYCODE_DPAD_LEFT:
                        seekBy(-10000);
                        return true;
                    case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:
                        seekBy(10000);
                        return true;
                    case android.view.KeyEvent.KEYCODE_DPAD_CENTER:
                    case android.view.KeyEvent.KEYCODE_ENTER:
                    case android.view.KeyEvent.KEYCODE_NUMPAD_ENTER:
                    case android.view.KeyEvent.KEYCODE_BUTTON_A:
                        togglePlayPause();
                        return true;
                    case android.view.KeyEvent.KEYCODE_DPAD_UP:
                    case android.view.KeyEvent.KEYCODE_DPAD_DOWN:
                    case android.view.KeyEvent.KEYCODE_MENU:
                        showControls();
                        return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** 睡眠定时: 30/60/90 分钟后暂停播放, 或本集播完停止 */
    private void showSleepTimerDialog() {
        hideHandler.removeCallbacks(hideRunnable);
        final String[] labels = {"关闭", "30 分钟后停止", "60 分钟后停止", "90 分钟后停止", "本集播完停止"};
        new AlertDialog.Builder(this)
                .setTitle("睡眠定时")
                .setItems(labels, (d, which) -> {
                    sleepHandler.removeCallbacks(sleepTicker);
                    if (which == 0) {
                        sleepAt = 0;
                        sleepAtEpisodeEnd = false;
                        Toast.makeText(this, "已关闭睡眠定时", Toast.LENGTH_SHORT).show();
                    } else if (which >= 1 && which <= 3) {
                        int minutes = which == 1 ? 30 : (which == 2 ? 60 : 90);
                        sleepAt = System.currentTimeMillis() + minutes * 60_000L;
                        sleepAtEpisodeEnd = false;
                        sleepHandler.post(sleepTicker);
                        Toast.makeText(this, minutes + " 分钟后自动停止播放", Toast.LENGTH_SHORT).show();
                    } else if (which == 4) {
                        sleepAt = 0;
                        sleepAtEpisodeEnd = true;
                        Toast.makeText(this, "本集播完后将停止播放", Toast.LENGTH_SHORT).show();
                    }
                    updateSleepButton();
                    resetAutoHide();
                })
                .setOnCancelListener(d -> resetAutoHide())
                .show();
    }

    private void updateSleepButton() {
        if (btnSleep == null) return;
        if (sleepAtEpisodeEnd) {
            btnSleep.setText("定时 本集后");
            btnSleep.setTextColor(getResources().getColor(R.color.sm_primary));
        } else if (sleepAt > 0) {
            long leftMin = Math.max(1, (sleepAt - System.currentTimeMillis() + 59_000L) / 60_000L);
            btnSleep.setText("定时 " + leftMin + "分");
            btnSleep.setTextColor(getResources().getColor(R.color.sm_primary));
        } else {
            btnSleep.setText("定时 关");
            btnSleep.setTextColor(getResources().getColor(R.color.sm_text_dim));
        }
    }

    /** 返回键二次确认: 继续播放(默认) / 退出播放, 避免误触直接退出 */
    private void showExitConfirm() {
        if (isFinishing() || isDestroyed()) return;
        hideHandler.removeCallbacks(hideRunnable);
        new AlertDialog.Builder(this)
                .setTitle("退出播放")
                .setMessage("确定要退出当前播放吗？")
                .setPositiveButton("继续播放", (d, w) -> {
                    d.dismiss();
                    resetAutoHide();
                })
                .setNegativeButton("退出播放", (d, w) -> {
                    d.dismiss();
                    finish();
                })
                .setOnCancelListener(d -> resetAutoHide())
                .show();
    }

    private void updatePlayPauseLabel() {
        if (btnPlayPause == null) return;
        boolean playing = playingState || (kernel != null && kernel.isPlaying());
        btnPlayPause.setText(playing ? "⏸ 暂停" : "▶ 播放");
    }

    /** 倍速选择对话框 */
    private void showSpeedDialog() {
        String[] labels = new String[SPEEDS.length];
        for (int i = 0; i < SPEEDS.length; i++) {
            labels[i] = formatSpeed(SPEEDS[i]) + "x" + (i == speedIndex ? "  ✓" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("播放倍速")
                .setItems(labels, (d, which) -> {
                    if (which < 0 || which >= SPEEDS.length) return;
                    speedIndex = which;
                    float speed = SPEEDS[which];
                    if (kernel != null) kernel.setSpeed(speed);
                    btnSpeed.setText("倍速 " + formatSpeed(speed));
                    saveSpeed(speed);
                })
                .show();
    }

    /** 清晰度选择对话框: 列出可切换的清晰度档位 */
    private void showQualityDialog() {
        if (qualities == null || qualities.isEmpty()) {
            Toast.makeText(this, "当前源不支持清晰度切换", Toast.LENGTH_SHORT).show();
            return;
        }
        // 按分辨率去重(同一分辨率可能对应多个码率 track)
        List<PlayerKernel.Quality> unique = new ArrayList<>();
        for (PlayerKernel.Quality q : qualities) {
            boolean exists = false;
            for (PlayerKernel.Quality u : unique) {
                if (u.width == q.width && u.height == q.height) { exists = true; break; }
            }
            if (!exists) unique.add(q);
        }
        String[] labels = new String[unique.size()];
        for (int i = 0; i < unique.size(); i++) {
            labels[i] = unique.get(i).label + " (" + unique.get(i).width + "x" + unique.get(i).height + ")";
        }
        new AlertDialog.Builder(this)
                .setTitle("选择清晰度")
                .setItems(labels, (d, which) -> {
                    if (which < 0 || which >= unique.size()) return;
                    kernel.selectQuality(unique.get(which));
                    resetAutoHide();
                })
                .show();
    }

    /** 字幕选择对话框: 内嵌字幕轨道 + 关闭 + 加载外部字幕 */
    private void showSubtitleDialog() {
        List<String> labels = new ArrayList<>();
        labels.add("关闭字幕");
        for (PlayerKernel.SubtitleTrack t : subtitles) labels.add(t.label);
        labels.add("加载外部字幕(URL)");
        String[] arr = labels.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("选择字幕")
                .setItems(arr, (d, which) -> {
                    if (which == 0) {
                        kernel.selectSubtitle(null);
                        kernel.setSubtitleUrl(null);
                    } else if (which <= subtitles.size()) {
                        kernel.selectSubtitle(subtitles.get(which - 1));
                    } else {
                        showSubtitleUrlInput();
                    }
                    resetAutoHide();
                })
                .show();
    }

    /** 输入外部字幕 URL 并加载 */
    private void showSubtitleUrlInput() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("字幕 URL (.srt/.ass/.vtt)");
        input.setTextColor(getResources().getColor(R.color.sm_text));
        input.setHintTextColor(getResources().getColor(R.color.sm_text_dim));
        new AlertDialog.Builder(this)
                .setTitle("加载外部字幕")
                .setView(input)
                .setPositiveButton("加载", (d, w) -> {
                    String url = input.getText().toString().trim();
                    if (url.isEmpty()) return;
                    kernel.selectSubtitle(null);  // 清内嵌字幕
                    kernel.setSubtitleUrl(url);
                    Toast.makeText(this, "已加载外部字幕", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 弹幕对话框: 开关弹幕 / 发送弹幕 / 样式设置 (遥控器方向键可选中) */
    private void showDanmakuDialog() {
        final String[] items = {
                danmakuOn ? "关闭弹幕" : "开启弹幕",
                "发送弹幕",
                "弹幕样式设置",
        };
        new AlertDialog.Builder(this)
                .setTitle("弹幕")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        danmakuOn = !danmakuOn;
                        PrefUtils.put(PrefUtils.K_DANMU_ON, danmakuOn ? "1" : "0");
                        PrefUtils.put(K_DANMAKU, danmakuOn ? "1" : "0");
                        applyDanmakuState();
                        Toast.makeText(this, danmakuOn ? "弹幕已开启" : "弹幕已关闭", Toast.LENGTH_SHORT).show();
                    } else if (which == 1) {
                        showSendDanmakuInput();
                    } else {
                        showDanmakuStyleDialog();
                    }
                    resetAutoHide();
                })
                .show();
    }

    /** 弹幕样式设置: 字号 / 透明度 / 速度 / 显示区域 */
    private void showDanmakuStyleDialog() {
        final String size = PrefUtils.get(PrefUtils.K_DANMU_SIZE, "24");
        final String alpha = PrefUtils.get(PrefUtils.K_DANMU_ALPHA, "1.0");
        final String speed = PrefUtils.get(PrefUtils.K_DANMU_SPEED, "1.0");
        final String area = PrefUtils.get(PrefUtils.K_DANMU_AREA, "0.45");
        final String[] items = {
                "字号: " + size + " sp",
                "透明度: " + alpha,
                "速度: " + speed,
                "显示区域: " + (int) (Float.parseFloat(area) * 100) + "%",
        };
        // 各选项的可选值
        final String[][] opts = {
                {"18", "24", "30", "36", "42"},
                {"0.3", "0.5", "0.8", "1.0"},
                {"0.5", "1.0", "1.5", "2.0"},
                {"0.3", "0.45", "0.6", "0.8"},
        };
        final String[] keys = {
                PrefUtils.K_DANMU_SIZE, PrefUtils.K_DANMU_ALPHA,
                PrefUtils.K_DANMU_SPEED, PrefUtils.K_DANMU_AREA,
        };
        new AlertDialog.Builder(this)
                .setTitle("弹幕样式设置")
                .setItems(items, (d, index) -> {
                    new AlertDialog.Builder(this)
                            .setTitle(items[index])
                            .setItems(opts[index], (dd, oi) -> {
                                PrefUtils.put(keys[index], opts[index][oi]);
                                reapplyDanmakuStyle();
                            })
                            .setNegativeButton("取消", null)
                            .show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 重新读取样式并应用到弹幕层 */
    private void reapplyDanmakuStyle() {
        danmakuView.applyStyle(
                Float.parseFloat(PrefUtils.get(PrefUtils.K_DANMU_SIZE, "24")),
                Float.parseFloat(PrefUtils.get(PrefUtils.K_DANMU_ALPHA, "1.0")),
                Float.parseFloat(PrefUtils.get(PrefUtils.K_DANMU_SPEED, "1.0")),
                Float.parseFloat(PrefUtils.get(PrefUtils.K_DANMU_AREA, "0.45")));
        Toast.makeText(this, "弹幕样式已更新", Toast.LENGTH_SHORT).show();
        resetAutoHide();
    }

    /** 应用弹幕开关状态: 同步弹幕层可见性与按钮文案 */
    private void applyDanmakuState() {
        if (danmakuView != null) {
            danmakuView.setEnabled(danmakuOn);
            danmakuView.setVisibility(danmakuOn ? View.VISIBLE : View.GONE);
        }
        if (btnDanmaku != null) {
            btnDanmaku.setText(danmakuOn ? "弹幕 开" : "弹幕 关");
            btnDanmaku.setTextColor(getResources().getColor(
                    danmakuOn ? R.color.sm_primary : R.color.sm_text_dim));
        }
    }

    // ---------------- P2P 加速 ----------------
    /** 应用 P2P 开关状态: 同步按钮文案与颜色 */
    private void applyP2PState() {
        if (btnP2P == null) return;
        btnP2P.setText(p2pEnabled ? "P2P 加速 开" : "P2P 加速");
        btnP2P.setTextColor(getResources().getColor(
                p2pEnabled ? R.color.sm_primary : R.color.sm_text_dim));
    }

    /** P2P 对话框: 开关 + 说明 */
    private void showP2PDialog() {
        final String[] items = {
                p2pEnabled ? "关闭 P2P 加速" : "开启 P2P 加速",
                "P2P 说明",
        };
        new AlertDialog.Builder(this)
                .setTitle("P2P 加速")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        p2pEnabled = !p2pEnabled;
                        PrefUtils.put(PrefUtils.K_P2P, p2pEnabled ? "1" : "0");
                        applyP2PState();
                        Toast.makeText(this, p2pEnabled ? "P2P 加速已开启" : "P2P 加速已关闭",
                                Toast.LENGTH_SHORT).show();
                    } else {
                        new AlertDialog.Builder(this)
                                .setTitle("P2P 加速说明")
                                .setMessage("影视仓的 P2P 加速依赖专有 forcetech 内核(cdnp/peer 等磁力·迅雷·BT 分流)。\n\n"
                                        + "当前版本未集成该 SDK，遇磁力/迅雷/ed2k 等 P2P 地址时会降级为「复制链接」交由支持工具播放。\n\n"
                                        + "量子源中部分站点可能直接返回秒播直链(非 P2P)，此类可正常在线播放。")
                                .setPositiveButton("知道了", null)
                                .show();
                    }
                    resetAutoHide();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 判断某地址是否为 P2P/磁力/下载协议, 无法直接解码播放 */
    private boolean isP2PScheme(String url) {
        if (url == null || url.isEmpty()) return false;
        return url.startsWith("magnet:") || url.startsWith("thunder:")
                || url.startsWith("thunderx:") || url.startsWith("xunlei://")
                || url.startsWith("ed2k://") || url.startsWith("bth://")
                || url.startsWith("ftpbg://") || url.startsWith("cdnp:")
                || url.contains("forcetech");
    }

    /** 复制文本到系统剪贴板 */
    private void copyToClipboard(String text) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("p2p", text));
        } catch (Throwable ignored) {}
    }

    /** 输入并发送一条弹幕 */
    private void showSendDanmakuInput() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("输入弹幕内容");
        input.setTextColor(getResources().getColor(R.color.sm_text));
        input.setHintTextColor(getResources().getColor(R.color.sm_text_dim));
        new AlertDialog.Builder(this)
                .setTitle("发送弹幕")
                .setView(input)
                .setPositiveButton("发送", (d, w) -> {
                    String text = input.getText().toString().trim();
                    if (!text.isEmpty() && danmakuView != null) danmakuView.send(text);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static String formatSpeed(float s) {
        if (s == (int) s) return String.valueOf((int) s) + ".0";
        return String.valueOf(s);
    }

    /** 倍速按"当前这部片"记录, 而不是全局: 换一部剧回到 1.0x,
     *  只在同一部剧切集时沿用(连续追剧不用每集重新调) */
    private String speedPrefKey() {
        String siteKey = site != null ? site.getKey() : "";
        String vodId = (vod != null && vod.vod_id != null) ? vod.vod_id : "";
        if (vodId.isEmpty()) return PrefUtils.K_SPEED;
        return PrefUtils.K_SPEED + "_" + siteKey + "_" + vodId;
    }

    private float loadSpeed() {
        try {
            String s = PrefUtils.get(speedPrefKey(), "1.0");
            return Float.parseFloat(s);
        } catch (Throwable t) {
            return 1.0f;
        }
    }

    private void saveSpeed(float speed) {
        PrefUtils.put(speedPrefKey(), String.valueOf(speed));
    }

    /** 毫秒 -> mm:ss 或 h:mm:ss */
    private static String formatMs(long ms) {
        if (ms <= 0) return "00:00";
        long total = ms / 1000;
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        if (h > 0) return String.format("%d:%02d:%02d", h, m, s);
        return String.format("%02d:%02d", m, s);
    }

    private void playCurrent() {
        // 集号越界保护: 部分站点换线路后集数会变少, 越界会直接崩溃(点了播放像"退出")
        if (episodes == null || episodes.isEmpty()) return;
        if (index < 0) index = 0;
        if (index >= episodes.size()) index = episodes.size() - 1;
        Vod.Episode ep = episodes.get(index);
        tvTitle.setText(vod.vod_name + "  " + ep.name);

        // 加载当前集的片头/片尾跳过设置(按 vod+flag+index 持久化)
        introSkipSec = PrefUtils.getInt(PrefUtils.introKey(vod.vod_id, flag, index), 0);
        outroSkipSec = PrefUtils.getInt(PrefUtils.outroKey(vod.vod_id, flag, index), 0);
        updateIntroOutroButtons();

        // 共享播放器: 地址就是小窗已经缓冲好的这一集, 直接从当前进度继续播,
        // 不重新解析地址、不重新 prepare —— 小窗点进全屏时画面是连续的
        PlayerSession session = PlayerSession.get();
        if (adoptedKernel && sessionResumePending && kernel != null
                && session.matches(vodKey(), flag, index) && session.url() != null) {
            sessionResumePending = false;
            launchStartPosUsed = true;
            pendingUrl = session.url();
            pendingHeaders = session.headers();
            pendingPos = kernel.getPosition();
            kernelFellBack = false;
            playingState = kernel.isPlaying();
            kernel.play();
            android.util.Log.i("PlayActivity", "playCurrent: 复用共享播放器 pos=" + pendingPos);
            return;
        }

        // 开播位置优先级: 刷新/换线续播 > 外部(小窗)传入的初始一集续播 > 该集历史进度 > 0(从头)
        long startPos = 0;
        if (refreshResumePos >= 0) {
            startPos = refreshResumePos;
            refreshResumePos = -1;
        } else if (!launchStartPosUsed && launchStartPos > 0 && index == launchIndex) {
            startPos = launchStartPos;
        } else {
            // 优先取这一集自己的历史进度(换集后切回旧集也能续播)
            com.seanming.player.data.EpisodeProgress.Info epProg =
                    com.seanming.player.data.EpisodeProgress.get(vod.siteKey, vod.vod_id, flag, index);
            if (epProg != null && epProg.position > 0) {
                startPos = epProg.position;
                // 已播到结尾: 视为看完, 从头播放
                if (epProg.duration > 0 && epProg.position >= epProg.duration - 2000) startPos = 0;
            } else {
                HistoryRecord history = AppDatabase.get(this).historyDao().find(vod.siteKey + "|" + vod.vod_id);
                if (history != null && flag.equals(history.flag) && history.episodeIndex == index) {
                    startPos = history.position;
                }
            }
        }
        // 外部传入的 startPos 只用一次: 换集后不能再带着上一集的位置
        launchStartPosUsed = true;
        currentStartPos = startPos;
        android.util.Log.i("PlayActivity", "playCurrent index=" + index + " startPos=" + startPos
                + " launch=" + launchStartPos + "@" + launchIndex + " flag=" + flag);
        final long fStart = startPos;

        // 爬虫需二次解析真实地址
        ThreadUtils.io(() -> {
            String url = null;
            Map<String, String> headers = null;
            int needParse = 0;
            if (site != null && site.isSpider()) {
                // spider 站点的 ep.url 是编码后的 ID, 不是可播放地址,
                // 必须通过 playerContent 解析; 失败则不播放
                Result r = null;
                try {
                    r = SpiderManager.playerContent(site, flag, ep.url, null);
                } catch (Throwable t) {
                    // 部分爬虫(如带加固原生库的站点)解析时会抛异常, 不能让播放页直接崩掉
                    android.util.Log.e("PlayActivity", "playerContent 异常: " + t);
                    com.seanming.player.util.DiagnosticLog.log("Play", "playerContent exception", t);
                }
                if (r != null) {
                    android.util.Log.i("PlayActivity", "playerContent flag=" + flag + " ep.url=" + ep.url
                            + " => url=" + r.url + " parse=" + r.parse + " header=" + r.header
                            + " err=" + r.msg);
                }
                if (r != null && !r.hasError() && r.url != null && !r.url.isEmpty()) {
                    url = r.url;
                    needParse = r.parse;
                    Map<String, String> spiderHeaders = null;
                    if (r.header != null && !r.header.isEmpty()) {
                        try {
                            spiderHeaders = new Gson().fromJson(r.header, Map.class);
                        } catch (Throwable ignored) {}
                    }
                    // 浏览器 UA + 接口域名 Referer 打底, 爬虫返回的请求头优先
                    headers = PlayUrlResolver.buildPlaybackHeaders(site, spiderHeaders);
                }
            } else {
                // 非 spider 站点, ep.url 即为直链; 补防盗链头(浏览器 UA + Referer), 网盘认证头优先
                url = ep.url;
                headers = PlayUrlResolver.buildPlaybackHeaders(site, directHeaders);
            }
            // 回退: spider 解析失败(如加密原生库加载失败)时, 若 ep.url 本身已是直链(mp4/m3u8等), 直接播放
            if (url == null || url.isEmpty()) {
                if (isDirectUrl(ep.url)) {
                    android.util.Log.i("PlayActivity", "fallback to direct ep.url: " + ep.url);
                    url = ep.url;
                    if (headers == null) headers = PlayUrlResolver.buildPlaybackHeaders(site, null);
                }
            }
            android.util.Log.i("PlayActivity", "playCurrent final url=" + url + " needParse=" + needParse
                    + " headers=" + (headers == null ? "null" : headers.size()));
            // 若爬虫要求二次解析 (parse=1), 调用接口配置中的 parses 链路
            if (needParse == 1) {
                url = resolveWithParses(url);
            }
            final String fUrl = url;
            final Map<String, String> fHeaders = headers;
            final long fPos = fStart;
            ThreadUtils.main(() -> {
                if (fUrl == null || fUrl.isEmpty()) {
                    // 网盘类源(百度/夸克/115/阿里/迅雷等)需要账号登录才能解析出真实播放地址
                    String fl = flag == null ? "" : flag;
                    boolean netdisk = fl.contains("百度") || fl.contains("夸克") || fl.contains("115")
                            || fl.contains("阿里") || fl.contains("迅雷") || fl.contains("uc")
                            || fl.contains("原画");
                    Toast.makeText(PlayActivity.this,
                            netdisk ? "该资源需网盘账号登录(扫码)后才能播放，请切换到秒播/直链源或登录网盘"
                                    : "无法获取播放地址，请切换其他线路或站点",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                // P2P/磁力/迅雷 等非流式直链地址: 无法用 Exo/IJK 直接解码, 降级为复制链接
                if (isP2PScheme(fUrl)) {
                    final String p2pUrl = fUrl;
                    copyToClipboard(p2pUrl);
                    new AlertDialog.Builder(PlayActivity.this)
                            .setTitle("P2P 链接，无法直接在线播放")
                            .setMessage("该线路返回的是 P2P/磁力/迅雷 分流地址，当前未集成 forcetech P2P 内核，无法在线解码。\n\n"
                                    + "链接已复制到剪贴板，可粘贴到支持磁力/迅雷的工具下载后播放；或切换其他线路/站点。\n\n"
                                    + "开启「P2P 加速」仅为标识，其原生解码仍需专有 SDK。")
                            .setPositiveButton("知道了", null)
                            .setNegativeButton("再复制一次", (d, w) -> copyToClipboard(p2pUrl))
                            .show();
                    return;
                }
                if (kernel == null) return;
                // 记录本次播放信息, 供内核失败时自动回退重试
                pendingUrl = fUrl;
                pendingHeaders = fHeaders;
                pendingPos = fPos;
                kernelFellBack = false;
                playingState = false; // 新片源加载: 重置播放状态, 按钮先显示"播放"
                hidePlayStateIcon();  // 切换集时清掉上一集残留的中央状态图标
                kernel.setDataSource(fUrl, fHeaders, fPos);
                if (adoptedKernel && PlayerSession.get().hasKernel()) {
                    // 切集/换线后同步会话身份与地址: 返回详情页时小窗还能接着这台播放器播
                    PlayerSession.get().retarget(vodKey(), flag, index, fUrl, fHeaders);
                }
            });
        });
    }

    /**
     * 按接口配置中的 parses 列表依次尝试解析视频地址.
     * 各 parse 通常为 http://xxx/api/?key=...&url=<encoded>
     * 成功返回真实播放地址, 全部失败则返回原 url.
     */
    private String resolveWithParses(String rawUrl) {
        List<Parse> parses = ApiConfig.get().getParses();
        if (parses.isEmpty()) return rawUrl;
        for (Parse p : parses) {
            if (p.type != 1) continue;
            try {
                String full = p.url + URLEncoder.encode(rawUrl, "UTF-8");
                String resp = OkHttpUtil.get(full);
                if (resp == null || resp.isEmpty()) continue;
                String resolved = extractPlayableUrl(resp);
                if (resolved != null && !resolved.isEmpty()) return resolved;
            } catch (Throwable ignored) {}
        }
        return rawUrl;
    }

    /** 从解析接口的 JSON 响应中提取真实播放地址 */
    private String extractPlayableUrl(String resp) {
        try {
            JsonObject o = JsonParser.parseString(resp).getAsJsonObject();
            // 常见字段: url / playUrl / alyUrl / durl / src
            String[] keys = {"url", "playUrl", "alyUrl", "src"};
            for (String k : keys) {
                if (o.has(k) && o.get(k).isJsonPrimitive()) {
                    String v = o.get(k).getAsString();
                    if (v.startsWith("http")) return v;
                }
            }
            // data.url / data.durl 数组(取第一项)
            if (o.has("data") && o.get("data").isJsonObject()) {
                JsonObject d = o.getAsJsonObject("data");
                for (String k : keys) {
                    if (d.has(k) && d.get(k).isJsonPrimitive()) {
                        String v = d.get(k).getAsString();
                        if (v.startsWith("http")) return v;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 判断 ep.url 是否本身已是可直接播放的直链(带视频扩展名的 http 地址) */
    private boolean isDirectUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        String lower = url.toLowerCase();
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        return lower.contains(".mp4") || lower.contains(".m3u8") || lower.contains(".ts")
                || lower.contains(".flv") || lower.contains(".mkv") || lower.contains(".avi")
                || lower.contains(".mov") || lower.contains(".webm") || lower.contains(".mp3");
    }

    /** 画中画(小窗)相关: 离开播放页时缩成小窗, 播放器实例不销毁, 回全屏零缓冲 */
    private boolean pipRequested;

    private boolean pipSupported() {
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O
                && getPackageManager().hasSystemFeature(
                        android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    /** 当前是否在小窗里(minSdk 21, isInPictureInPictureMode 需要 API 24) */
    private boolean inPip() {
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N
                && isInPictureInPictureMode();
    }

    /**
     * 按下 Home / 被切到后台: 正在播放就进画中画小窗.
     * 小窗与全屏是同一个 Activity + 同一个播放器实例, 回来时不需要重新 prepare,
     * 因此不会像"退出再进"那样重新缓冲(对齐影视仓的小窗体验).
     */
    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (!pipSupported() || inPip()) return;
        if (kernel == null || !kernel.isPlaying()) return;
        try {
            pipRequested = true;
            android.app.PictureInPictureParams.Builder builder =
                    new android.app.PictureInPictureParams.Builder()
                            .setAspectRatio(new android.util.Rational(16, 9));
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                builder.setAutoEnterEnabled(true);
                builder.setSeamlessResizeEnabled(true);
            }
            setPictureInPictureParams(builder.build());
            enterPictureInPictureMode(builder.build());
        } catch (Throwable t) {
            pipRequested = false;
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPip, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPip, newConfig);
        // 小窗里藏掉所有控件, 只留画面; 回全屏再把控件和焦点恢复
        if (isInPip) {
            hideControls();
            if (episodePanel != null) episodePanel.setVisibility(View.GONE);
        } else {
            pipRequested = false;
            showControls();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 全屏结束位置回传给详情页小窗(供返回后续播)
        if (kernel != null) {
            lastPlayPosition = effectivePosition();
        }
        saveHistory();
        // 进画中画时不能暂停: 小窗要继续播, 否则回来还得重新缓冲
        if (kernel != null && !pipRequested && !inPip()) {
            kernel.pause();
            // 共享播放器: 只摘下画面(引擎和缓冲保留), 回全屏/详情页小窗都能直接接管
            if (adoptedKernel) kernel.detachView();
        }
        posHandler.removeCallbacks(posTicker);
        hideHandler.removeCallbacks(hideRunnable);
        hideHandler.removeCallbacks(hideGestureRunnable);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!inPip()) pipRequested = false;
        // 共享播放器在 onPause 时摘下了画面, 回到本页要重新挂上(否则只有声音没有画面)
        if (kernel != null && playerContainer != null) kernel.attachView(playerContainer);
        posHandler.postDelayed(posTicker, 200);
    }

    /** 是否需要沉浸式全屏: 电视/投影仪始终全屏, 手机仅在横屏播放时全屏 */
    private boolean needImmersiveFullscreen() {
        return ScreenUtil.deviceTier(this) == ScreenUtil.TIER_TV
                || getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
    }

    /**
     * 隐藏状态栏与导航栏并让画面铺到屏幕边缘.
     * <p>部分电视盒子会保留底部系统导航栏, 只靠主题的 windowFullscreen 会留下一条黑边,
     * 导致全屏播放时画面不能占满整个屏幕.
     */
    private void enterImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (controller == null) return;
        controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        controller.hide(WindowInsetsCompat.Type.systemBars());
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && needImmersiveFullscreen()) enterImmersiveFullscreen();
    }

    private void setupFocusAnim(android.view.View view) {
        if (view == null) return;
        view.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                v.animate().scaleX(1.1f).scaleY(1.1f).setDuration(120).start();
            } else {
                v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start();
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        alive = false;
        hideHandler.removeCallbacks(hideRunnable);
        hideHandler.removeCallbacks(hideGestureRunnable);
        holdSeekHandler.removeCallbacks(holdSeekTicker);
        sleepHandler.removeCallbacks(sleepTicker);
        if (kernel != null) {
            PlayerSession session = PlayerSession.get();
            if (adoptedKernel && session.handedOver) {
                // 详情页小窗已经把播放器接回去了: 这里什么都不做, 让它继续播
            } else if (adoptedKernel && session.hasKernel() && session.ownerAlive) {
                // 共享播放器交还详情页: 只暂停+摘画面, 不释放(回小窗零缓冲)
                lastPlayPosition = kernel.getPosition();
                lastPlayIndex = index;
                kernel.pause();
                kernel.detachView();
            } else {
                if (adoptedKernel) session.clear();
                kernel.release();
            }
        }
    }

    /** 当前真实进度: 最近 3 秒内有未落地的 seek 时取目标位置, 避免存到旧位置/回退 */
    private long effectivePosition() {
        if (kernel == null) return 0;
        if (seekTargetPos >= 0 && System.currentTimeMillis() - seekTargetAt < 3000) {
            return seekTargetPos;
        }
        return kernel.getPosition();
    }

    private void saveHistory() {
        saveHistory(effectivePosition());
    }

    private void saveHistory(long posOverride) {
        if (kernel == null || episodes == null || index < 0 || index >= episodes.size()) return;
        // 无痕浏览: 不记录播放历史
        if ("1".equals(PrefUtils.get(PrefUtils.K_INCOGNITO, "0"))) return;
        HistoryRecord r = new HistoryRecord();
        r.id = vod.siteKey + "|" + vod.vod_id;
        r.siteKey = vod.siteKey;
        r.vodId = vod.vod_id;
        r.vodName = vod.vod_name;
        r.vodPic = vod.vod_pic;
        r.flag = flag;
        r.episodeIndex = index;
        r.episodeName = episodes.get(index).name;
        r.position = Math.max(0, posOverride);
        r.duration = kernel.getDuration();
        r.updateTime = System.currentTimeMillis();
        AppDatabase.get(this).historyDao().upsert(r);
        // 同步记录本集进度: 切回旧集时从上次位置续播
        com.seanming.player.data.EpisodeProgress.save(vod.siteKey, vod.vod_id, flag, index,
                r.episodeName, r.position, r.duration);
    }
}
