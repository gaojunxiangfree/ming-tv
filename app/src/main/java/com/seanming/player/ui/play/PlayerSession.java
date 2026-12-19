package com.seanming.player.ui.play;

import java.util.Map;

/**
 * 跨页面共享的播放器会话: 详情页小窗与全屏播放页复用同一个 ExoPlayer 实例.
 *
 * <p>影视仓的小窗↔全屏之所以"不带一丝卡顿", 是因为切换时只换渲染视图:
 * 解码器、已下载的分片缓冲始终是同一份, 不需要重新 prepare.
 * 这里采用同样的思路: 引擎归会话所有, 页面只负责把 PlayerView 挂上去/摘下来,
 * 离开页面时不 release. 只有当播放地址真的变了(切集/切线路)才重新 setDataSource.
 */
public final class PlayerSession {

    private static final PlayerSession INSTANCE = new PlayerSession();

    public static PlayerSession get() {
        return INSTANCE;
    }

    /** 当前会话持有的播放引擎(可能为 null) */
    private PlayerKernel kernel;
    /** 会话身份: 站点|影片 + 线路 + 集号, 三者一致才说明是"同一集" */
    private String vodKey = "";
    private String flag = "";
    private int index = -1;
    private String url;
    private Map<String, String> headers;
    /** 详情页是否还活着: 详情页销毁后由全屏页负责释放共享引擎, 避免泄漏 */
    public volatile boolean ownerAlive;
    /** 详情页是否已经把引擎接回小窗(全屏页销毁时据此不再暂停/摘画面) */
    public volatile boolean handedOver;

    private PlayerSession() {}

    public PlayerKernel kernel() {
        return kernel;
    }

    public boolean hasKernel() {
        return kernel != null;
    }

    public String url() {
        return url;
    }

    public Map<String, String> headers() {
        return headers;
    }

    /** 会话里是否已经是这一集(同片 + 同线路 + 同集) */
    public boolean matches(String vodKey, String flag, int index) {
        return kernel != null && index >= 0 && index == this.index
                && eq(vodKey, this.vodKey) && eq(flag, this.flag);
    }

    /** 绑定引擎与当前集信息 */
    public void bind(PlayerKernel kernel, String vodKey, String flag, int index,
                     String url, Map<String, String> headers) {
        this.kernel = kernel;
        this.vodKey = vodKey == null ? "" : vodKey;
        this.flag = flag == null ? "" : flag;
        this.index = index;
        this.url = url;
        this.headers = headers;
        this.handedOver = false;
    }

    /** 全屏页切集/换线后同步身份与地址, 保证返回详情页时还能复用同一个引擎 */
    public void retarget(String vodKey, String flag, int index,
                         String url, Map<String, String> headers) {
        if (kernel == null) return;
        this.vodKey = vodKey == null ? "" : vodKey;
        this.flag = flag == null ? "" : flag;
        this.index = index;
        this.url = url;
        this.headers = headers;
        this.handedOver = false;
    }

    /** 只清空引用, 释放由持有方负责(避免误杀正在别的页面播放的引擎) */
    public void clear() {
        kernel = null;
        vodKey = "";
        flag = "";
        index = -1;
        url = null;
        headers = null;
        handedOver = false;
    }

    /** 释放共享引擎并清空会话 */
    public void release() {
        if (kernel != null) {
            kernel.release();
        }
        clear();
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
