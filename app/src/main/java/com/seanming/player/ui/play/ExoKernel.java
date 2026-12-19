package com.seanming.player.ui.play;

import android.content.Context;
import android.view.ViewGroup;

import com.seanming.player.R;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import com.seanming.player.util.OkHttpUtil;
import com.seanming.player.util.PrefUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ExoPlayer 内核实现.
 * 包装 Media3 ExoPlayer, 渲染视图用 PlayerView.
 * 支持多码率源的清晰度切换 + 分辨率展示 + 音轨切换.
 * 渲染方式由设置页/播放页「渲染」按钮决定: TextureView(默认) / SurfaceView.
 */
public class ExoKernel implements PlayerKernel {

    private ExoPlayer player;
    private PlayerView playerView;
    private Listener listener;
    private boolean playWhenReady = true;
    private DefaultTrackSelector trackSelector;
    private final List<Quality> qualities = new ArrayList<>();
    private final List<SubtitleTrack> subtitleTracks = new ArrayList<>();
    private final List<TrackGroup> subtitleTrackGroups = new ArrayList<>();
    private final List<AudioTrack> audioTracks = new ArrayList<>();
    private final List<TrackGroup> audioTrackGroups = new ArrayList<>();
    private Quality currentQuality;
    private String currentUrl;
    /** ffmpeg 音频软解是否启用(音频报错时会临时关掉并重试一次) */
    private boolean ffmpegAudio = true;
    /** 是否已经因音频错误重试过, 避免无限重建 */
    private boolean ffmpegRetryDone;
    private Context appCtx;
    private long lastStartPos;
    private OkHttpDataSource.Factory dataSourceFactory;
    /** 最近一次视频尺寸: 视图尚未完成布局时先记下, 布局完成后重新计算画面模式 */
    private int lastVideoW;
    private int lastVideoH;
    private float lastVideoPar = 1f;

    @Override
    public void init(Context ctx, ViewGroup container) {
        if (player == null) createPlayer(ctx);
        attachView(container);
    }

    /**
     * 把渲染视图挂到容器上.
     * 播放引擎只创建一次, 详情页小窗 / 全屏页各自挂一个 PlayerView 到同一个引擎,
     * 切换页面时只换渲染视图, 解码器与已下载缓冲保留 —— 影视仓小窗↔全屏零缓冲就是这个原理.
     */
    @Override
    public void attachView(ViewGroup container) {
        if (container == null) return;
        Context ctx = container.getContext();
        if (player == null) createPlayer(ctx);
        // 已经挂在同一个容器上: 只确保播放器绑定正确, 不重建视图(避免播放中花屏)
        if (playerView != null && playerView.getParent() == container) {
            playerView.setPlayer(player);
            return;
        }
        detachView();
        // 跨页面复用时必须用当前页面的 Context 重建 PlayerView: 旧视图的 Context 已随旧页面失效
        // 渲染方式: 设置页/播放页 K_RENDER 决定 TextureView / SurfaceView.
        // 默认 SurfaceView: TextureView 在多数电视/盒子上会把 HDR/广色域片源显示得发暗
        // (直播走 SurfaceView 所以色彩正常, 点播用 TextureView 于是"电影偏暗"),
        // 而且 SurfaceView 是独立图层, 4K/HDR 直通与硬件合成都由系统处理, 更省电.
        boolean surface = !"texture".equals(PrefUtils.get(PrefUtils.K_RENDER, "surface"));
        playerView = (PlayerView) android.view.LayoutInflater.from(ctx)
                .inflate(surface ? R.layout.player_surface : R.layout.player_texture, container, false);
        playerView.setUseController(false);
        container.removeAllViews();
        container.addView(playerView);
        // 视频尺寸回调往往早于 PlayerView 完成布局(此时宽高为 0, 无法算出该用 FIT 还是 ZOOM),
        // 必须在布局变化后重算一次, 否则平板/非 16:9 屏幕上会一直停在默认 FIT, 底部留出大片黑边
        playerView.addOnLayoutChangeListener((v, left, top, right, bottom,
                                              oldLeft, oldTop, oldRight, oldBottom) -> {
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                applyResizeMode(lastVideoW, lastVideoH, lastVideoPar);
            }
        });
        playerView.setPlayer(player);
        applyResizeMode(lastVideoW, lastVideoH, lastVideoPar);
    }

    /** 摘下渲染视图但保留播放引擎(页面退出时用, 播放器继续存在供下一个页面接管) */
    @Override
    public void detachView() {
        if (playerView == null) return;
        playerView.setPlayer(null);
        if (playerView.getParent() instanceof ViewGroup) {
            ((ViewGroup) playerView.getParent()).removeView(playerView);
        }
        playerView = null;
    }

    /** 创建播放引擎(只创建一次, 详情页小窗与全屏页共用同一个实例) */
    private void createPlayer(Context ctx) {
        appCtx = ctx.getApplicationContext();
        // 创建 ExoPlayer, 使用 OkHttp DataSource 支持自定义 headers 和 UA,
        // 使用 DefaultTrackSelector 支持多码率清晰度切换
        trackSelector = new DefaultTrackSelector(ctx);
        // 自适应码率优化: 允许不同分辨率/不同编码的轨道之间直接切换(无需等待关键帧),
        // HLS 多码率源在弱网时可更快降档, 减少卡顿; 音轨声道数按设备能力收敛, 避免不支持的 5.1 导致无声
        try {
            trackSelector.setParameters(trackSelector.buildUponParameters()
                    .setAllowVideoMixedMimeTypeAdaptiveness(true)
                    .setAllowVideoNonSeamlessAdaptiveness(true)
                    .setConstrainAudioChannelCountToDeviceCapabilities(true));
        } catch (Throwable ignored) {}
        dataSourceFactory = new OkHttpDataSource.Factory(OkHttpUtil.mediaClient(ctx))
                .setUserAgent(OkHttpUtil.UA);
        // 超时由底层 OkHttp 客户端统一控制(连接 10s / 读 20s, 弱网读超时放宽)
        // 缓冲策略(对齐影视仓 5.x 的 DefaultLoadControl 实测参数):
        // 最小缓冲 45 秒(原 15 秒), 4K/高码率源不再刚播几秒就断流;
        // 起播只需 1.5 秒内容, 卡顿恢复等 5 秒再播(影视仓同为 5 秒);
        // 缓冲上限 90 秒, 弱网/CDN 单连接限速时提前多下载, 减少播放中卡顿.
        // prioritizeTimeOverSizeThresholds: 高码率源按时间而非固定字节数缓冲, 4K 源不再因字节上限提前停止预载.
        // 缓冲策略(对齐影视仓 5.x): 最小 50 秒 / 上限 90 秒 / 卡顿恢复等 5 秒.
        // 注意不要开 prioritizeTimeOverSizeThresholds: 4K 高码率源按时间无限预载会把堆吃到几百 MB,
        // 盒子内存紧张时会频繁 GC, 表现就是"一卡一卡像 PPT"; 影视仓保持按字节上限预载.
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(50000, 90000, 1500, 5000)
                .build();
        // 渲染器完全对齐影视仓 5.x(qn.java):
        //  - ffmpeg 音频渲染器放在硬解之前(软解优先), 音轨是 AC-3/E-AC3/DTS 时不会有
        //    "盒子声明支持但只支持直通/静音"导致的无声, 也不会因为音频解码失败把整片拖死;
        //  - 视频不做解码器自动回退(影视仓默认也是关闭): 回退到软解会让 4K 片源变成"一张一张出图"的 PPT,
        //    硬件解不了时宁可明确换内核, 也不要静默降级.
        androidx.media3.exoplayer.DefaultRenderersFactory renderersFactory =
                new androidx.media3.exoplayer.DefaultRenderersFactory(ctx) {
                    @Override
                    protected void buildAudioRenderers(Context context, int extensionRendererMode,
                            androidx.media3.exoplayer.mediacodec.MediaCodecSelector mediaCodecSelector,
                            boolean enableDecoderFallback,
                            androidx.media3.exoplayer.audio.AudioSink audioSink,
                            android.os.Handler eventHandler,
                            androidx.media3.exoplayer.audio.AudioRendererEventListener eventListener,
                            java.util.ArrayList<androidx.media3.exoplayer.Renderer> out) {
                        if (ffmpegAudio && ffmpegAudioAvailable()) {
                            try {
                                // 放在最前: 音频优先软解(与影视仓一致), 保证任何音轨都能出声
                                out.add(new io.github.anilbeesetti.nextlib.media3ext.ffdecoder
                                        .FfmpegAudioRenderer(eventHandler, eventListener, audioSink));
                                android.util.Log.i("ExoKernel", "ffmpeg 音频软解已启用(优先)");
                            } catch (Throwable t) {
                                android.util.Log.w("ExoKernel", "ffmpeg 音频软解不可用: " + t);
                            }
                        }
                        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector,
                                enableDecoderFallback, audioSink, eventHandler, eventListener, out);
                    }
                }.setEnableDecoderFallback(false);
        // 传输流(直播/部分 4K 源)解析参数对齐影视仓: 提高时间戳搜索范围, 避免 TS 时间戳错乱导致解码失败
        androidx.media3.extractor.DefaultExtractorsFactory extractors =
                new androidx.media3.extractor.DefaultExtractorsFactory()
                        .setTsExtractorFlags(64)
                        .setTsExtractorTimestampSearchBytes(338400);
        player = new ExoPlayer.Builder(ctx, renderersFactory)
                .setTrackSelector(trackSelector)
                .setLoadControl(loadControl)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(ctx, extractors)
                        .setDataSourceFactory(new AdFilterDataSource.Factory(dataSourceFactory)))
                .build();
        // 拖动进度条时按最近关键帧定位: 不必解码到精确帧, 进度跳转明显更快
        player.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC);
        // 耳机拔出自动暂停, 避免外放突响
        player.setHandleAudioBecomingNoisy(true);
        player.setPlayWhenReady(playWhenReady);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                int mapped;
                switch (state) {
                    case Player.STATE_IDLE: mapped = STATE_IDLE; break;
                    case Player.STATE_BUFFERING: mapped = STATE_BUFFERING; break;
                    case Player.STATE_READY: mapped = STATE_READY; break;
                    case Player.STATE_ENDED: mapped = STATE_ENDED; break;
                    default: mapped = state;
                }
                if (listener != null) listener.onStateChanged(mapped);
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                if (listener != null) listener.onIsPlayingChanged(isPlaying);
            }

            @Override
            public void onPlayerError(androidx.media3.common.PlaybackException error) {
                // 音频软解出错(部分设备的 ffmpeg 解码器不兼容): 关掉软解重建引擎, 从原位置继续.
                // 视频硬解不受影响, 也避免"音频解不了→整片报错→切 IJK→4K 变 PPT"的连锁反应.
                if (isAudioError(error) && retryWithoutFfmpeg()) return;
                android.util.Log.e("ExoKernel", "onPlayerError code=" + error.errorCode
                        + " " + error.getMessage());
                if (listener != null) listener.onError(error.getMessage());
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                // 收集所有视频轨道的分辨率作为可切换清晰度
                qualities.clear();
                subtitleTracks.clear();
                subtitleTrackGroups.clear();
                audioTracks.clear();
                audioTrackGroups.clear();
                for (Tracks.Group group : tracks.getGroups()) {
                    if (group.getType() == C.TRACK_TYPE_VIDEO) {
                        for (int i = 0; i < group.length; i++) {
                            Format f = group.getTrackFormat(i);
                            if (f.width > 0 && f.height > 0) {
                                qualities.add(new Quality(labelFor(f.width, f.height), f.width, f.height));
                            }
                        }
                    } else if (group.getType() == C.TRACK_TYPE_TEXT) {
                        // 收集字幕轨道(记录 TrackGroup 供选择时使用)
                        TrackGroup tg = group.getMediaTrackGroup();
                        if (tg == null) continue;
                        int gi = subtitleTrackGroups.size();
                        subtitleTrackGroups.add(tg);
                        for (int i = 0; i < group.length; i++) {
                            Format f = group.getTrackFormat(i);
                            String lang = f.language == null ? "" : f.language;
                            subtitleTracks.add(new SubtitleTrack(
                                    labelForLang(lang) + (i > 0 ? " " + (i + 1) : ""),
                                    lang, gi, i));
                        }
                    } else if (group.getType() == C.TRACK_TYPE_AUDIO) {
                        // 收集音轨(多音轨源: 国语/粤语/原声 等)
                        TrackGroup tg = group.getMediaTrackGroup();
                        if (tg == null) continue;
                        int gi = audioTrackGroups.size();
                        audioTrackGroups.add(tg);
                        for (int i = 0; i < group.length; i++) {
                            Format f = group.getTrackFormat(i);
                            String lang = f.language == null ? "" : f.language;
                            String label = labelForAudioLang(lang, i);
                            audioTracks.add(new AudioTrack(label, lang, gi, i));
                        }
                    }
                }
                android.util.Log.i("ExoKernel", "onTracksChanged video=" + qualities.size()
                        + " subtitle=" + subtitleTracks.size() + " audio=" + audioTracks.size());
                if (listener != null) listener.onQualitiesChanged(new ArrayList<>(qualities));
            }

            @Override
            public void onVideoSizeChanged(VideoSize videoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    currentQuality = new Quality(labelFor(videoSize.width, videoSize.height),
                            videoSize.width, videoSize.height);
                    lastVideoW = videoSize.width;
                    lastVideoH = videoSize.height;
                    lastVideoPar = videoSize.pixelWidthHeightRatio;
                    android.util.Log.i("ExoKernel", "onVideoSizeChanged " + videoSize.width + "x" + videoSize.height);
                    applyResizeMode(videoSize.width, videoSize.height,
                            videoSize.pixelWidthHeightRatio);
                    if (listener != null) listener.onVideoSizeChanged(videoSize.width, videoSize.height);
                }
            }
        });
    }

    /**
     * 宽画幅视频(如 2160x1080)铺满屏幕: 视频比屏幕更宽时用 ZOOM 裁掉少量左右边缘,
     * 避免上下留黑边; 窄画幅(4:3 等)仍按 FIT 等比显示, 防止裁掉过多内容.
     */
    private void applyResizeMode(int width, int height, float par) {
        if (playerView == null || width <= 0 || height <= 0) return;
        int vw = playerView.getWidth();
        int vh = playerView.getHeight();
        if (vw <= 0 || vh <= 0) return;
        float videoAspect = width * (par > 0 ? par : 1f) / height;
        float screenAspect = (float) vw / vh;
        playerView.setResizeMode(videoAspect > screenAspect + 0.01f
                ? AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                : AspectRatioFrameLayout.RESIZE_MODE_FIT);
    }

    @Override
    public void setDataSource(String url, Map<String, String> headers, long startPosMs) {
        if (player == null) return;
        currentUrl = url;
        lastStartPos = startPosMs;
        // 下发源解析返回的请求头(如 Referer / Cookie / UA 等),
        // 部分源缺 Referer 等请求头会加载失败或黑屏, 必须在建立数据源前设置
        if (headers != null && !headers.isEmpty() && dataSourceFactory != null) {
            try {
                dataSourceFactory.setDefaultRequestProperties(headers);
            } catch (Throwable ignored) {}
        }
        player.setMediaItem(buildMediaItem(url), startPosMs);
        player.prepare();
    }

    /**
     * 按 URL 后缀显式指定容器类型.
     * 4K 源常用无扩展名的跳转地址(如 /4k/xxx?id=), 光靠探测可能误判成普通文件,
     * 影视仓在错误码 3003/2000 时同样会强制按 m3u8 解析.
     */
    private static MediaItem buildMediaItem(String url) {
        MediaItem.Builder b = new MediaItem.Builder().setUri(url);
        String low = url == null ? "" : url.toLowerCase();
        if (low.contains(".m3u8")) {
            b.setMimeType(MimeTypes.APPLICATION_M3U8);
        } else if (low.contains(".mpd")) {
            b.setMimeType(MimeTypes.APPLICATION_MPD);
        }
        return b.build();
    }

    /** ffmpeg 软解的这个 so 是否真的能加载(部分精简系统/ABI 会缺库) */
    private static Boolean sFfmpegAvailable;

    private static synchronized boolean ffmpegAudioAvailable() {
        if (sFfmpegAvailable != null) return sFfmpegAvailable;
        try {
            System.loadLibrary("media3ext");
            sFfmpegAvailable = true;
        } catch (Throwable t) {
            android.util.Log.w("ExoKernel", "ffmpeg 本地库加载失败: " + t);
            sFfmpegAvailable = false;
        }
        return sFfmpegAvailable;
    }

    /** 是否是音频侧的错误(音频轨初始化/写入失败, 或解码失败且与音轨相关) */
    private static boolean isAudioError(androidx.media3.common.PlaybackException e) {
        if (e == null) return false;
        int code = e.errorCode;
        if (code == androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
                || code == androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED) {
            return true;
        }
        if (code == androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                || code == androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED) {
            String m = (e.getMessage() == null ? "" : e.getMessage()).toLowerCase();
            return m.contains("audio") || m.contains("ffmpeg") || m.contains("ac3")
                    || m.contains("eac3") || m.contains("dts") || m.contains("truehd")
                    || m.contains("audio decoder");
        }
        return false;
    }

    /** 关掉 ffmpeg 音频软解后重建引擎(只重试一次), 从原位置续播 */
    private boolean retryWithoutFfmpeg() {
        if (!ffmpegAudio || ffmpegRetryDone || appCtx == null) return false;
        ffmpegRetryDone = true;
        ffmpegAudio = false;
        long pos = player != null ? player.getCurrentPosition() : lastStartPos;
        boolean wasPlaying = player != null && player.getPlayWhenReady();
        if (player != null) {
            player.release();
            player = null;
        }
        createPlayer(appCtx);
        if (playerView != null) playerView.setPlayer(player);
        if (currentUrl != null) {
            player.setMediaItem(buildMediaItem(currentUrl), Math.max(0, pos));
            player.prepare();
            player.setPlayWhenReady(wasPlaying);
        }
        android.util.Log.w("ExoKernel", "音频软解失败, 已禁用 ffmpeg 音频并重建引擎 pos=" + pos);
        if (listener != null) listener.onStateChanged(STATE_BUFFERING);
        return true;
    }

    @Override
    public void setSpeed(float speed) {
        if (player != null) player.setPlaybackSpeed(speed);
    }

    @Override
    public void seekTo(long positionMs) {
        if (player != null) player.seekTo(positionMs);
    }

    @Override
    public void play() {
        if (player != null) {
            playWhenReady = true;
            player.setPlayWhenReady(true);
        }
    }

    @Override
    public void pause() {
        if (player != null) {
            playWhenReady = false;
            player.setPlayWhenReady(false);
        }
    }

    @Override
    public long getPosition() {
        return player != null ? player.getCurrentPosition() : 0;
    }

    @Override
    public long getDuration() {
        return player != null ? player.getDuration() : 0;
    }

    @Override
    public boolean isReady() {
        return player != null && player.getPlaybackState() == Player.STATE_READY;
    }

    @Override
    public boolean isPlaying() {
        return player != null && player.getPlayWhenReady()
                && player.getPlaybackState() == Player.STATE_READY;
    }

    @Override
    public long getDownloadSpeed() {
        // Exo 经 OkHttpUtil 下载, 由 PlayActivity 基于 OkHttp 统计, 这里返回 -1
        return -1;
    }

    @Override
    public List<Quality> getQualities() {
        return new ArrayList<>(qualities);
    }

    @Override
    public void selectQuality(Quality quality) {
        if (player == null || quality == null) return;
        // 通过 min/max 尺寸约束, 让 ExoPlayer 选择指定分辨率的轨道
        TrackSelectionParameters params = player.getTrackSelectionParameters()
                .buildUpon()
                .setMaxVideoSize(quality.width, quality.height)
                .setMinVideoSize(quality.width, quality.height)
                .build();
        player.setTrackSelectionParameters(params);
    }

    @Override
    public Quality getCurrentQuality() {
        return currentQuality;
    }

    @Override
    public List<SubtitleTrack> getSubtitleTracks() {
        return new ArrayList<>(subtitleTracks);
    }

    @Override
    public void selectSubtitle(SubtitleTrack track) {
        if (player == null) return;
        TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon();
        if (track == null) {
            // 关闭字幕: 清除文本轨道的 override
            b.clearOverridesOfType(C.TRACK_TYPE_TEXT);
        } else {
            TrackGroup tg = subtitleTrackGroups.get(track.groupIndex);
            b.setOverrideForType(new TrackSelectionOverride(tg, track.trackIndex));
        }
        player.setTrackSelectionParameters(b.build());
    }

    @Override
    public void setSubtitleUrl(String url) {
        if (player == null || currentUrl == null) return;
        long pos = player.getCurrentPosition();
        MediaItem.Builder b = new MediaItem.Builder().setUri(currentUrl);
        if (url != null && !url.isEmpty()) {
            MediaItem.SubtitleConfiguration sub = new MediaItem.SubtitleConfiguration.Builder(
                    android.net.Uri.parse(url))
                    .setMimeType(mimeFor(url))
                    .setLanguage("zh")
                    .build();
            b.setSubtitleConfigurations(java.util.Collections.singletonList(sub));
        }
        player.setMediaItem(b.build(), pos);
        player.prepare();
        android.util.Log.i("ExoKernel", "setSubtitleUrl: " + (url == null ? "clear" : url));
    }

    /** 根据扩展名推断字幕 MIME 类型 */
    private static String mimeFor(String url) {
        String u = url.toLowerCase();
        if (u.contains(".ass") || u.contains(".ssa")) return MimeTypes.TEXT_SSA;
        if (u.contains(".vtt")) return MimeTypes.TEXT_VTT;
        return MimeTypes.APPLICATION_SUBRIP; // .srt 默认
    }

    /** 按分辨率高度映射常见清晰度标签 */
    private static String labelFor(int width, int height) {
        if (height >= 2160 || width >= 3840) return "4K";
        if (height >= 1080 || width >= 1920) return "1080p";
        if (height >= 720 || width >= 1280) return "720p";
        if (height >= 480 || width >= 640) return "480p";
        if (height >= 360) return "360p";
        return height + "p";
    }

    /** 按语言码映射字幕标签 */
    private static String labelForLang(String lang) {
        if (lang == null || lang.isEmpty()) return "字幕";
        switch (lang.toLowerCase()) {
            case "zh": case "chi": case "zho": case "cmn": return "中文";
            case "en": case "eng": return "English";
            case "ja": case "jpn": return "日语";
            case "ko": case "kor": return "韩语";
            case "zh-hans": return "简体中文";
            case "zh-hant": return "繁体中文";
            default: return lang;
        }
    }

    /** 按语言码映射音轨标签: 国语/粤语/日语/韩语/原声 等 */
    private static String labelForAudioLang(String lang, int index) {
        if (lang == null || lang.isEmpty()) {
            // 无语言码: 组内第 0 轨通常为默认音轨
            return index == 0 ? "原声" : "音轨 " + (index + 1);
        }
        switch (lang.toLowerCase()) {
            case "zh": case "chi": case "zho": case "cmn": return "国语";
            case "yue": return "粤语";
            case "en": case "eng": return "English";
            case "ja": case "jpn": return "日语";
            case "ko": case "kor": return "韩语";
            case "zh-hans": return "国语";
            case "zh-hant": return "粤语";
            default: return lang;
        }
    }

    @Override
    public List<AudioTrack> getAudioTracks() {
        return new ArrayList<>(audioTracks);
    }

    @Override
    public void selectAudioTrack(AudioTrack track) {
        if (player == null) return;
        TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon();
        if (track == null) {
            // 恢复默认音轨
            b.clearOverridesOfType(C.TRACK_TYPE_AUDIO);
        } else {
            TrackGroup tg = audioTrackGroups.get(track.groupIndex);
            b.setOverrideForType(new TrackSelectionOverride(tg, track.trackIndex));
        }
        player.setTrackSelectionParameters(b.build());
    }

    @Override
    public void resetTracks() {
        if (player == null) return;
        // 清除用户对音轨/字幕的覆盖, 恢复默认选择
        TrackSelectionParameters params = player.getTrackSelectionParameters()
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .build();
        player.setTrackSelectionParameters(params);
    }

    @Override
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    public void release() {
        detachView();
        if (player != null) {
            player.release();
            player = null;
        }
    }

    @Override
    public boolean isSharedEngine() {
        return true;
    }
}
