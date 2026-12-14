package com.hchenpan.carplay.client;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.hchenpan.carplay.common.Protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * FloatService — 唯一的网络/解码/信令持有者（doc/13 阶段二方案 A）。
 * 常驻服务：accept-loop + MediaCodec 解码 + control 双向通道。
 * 渲染目标切换：全屏（SimpleReceiverActivity）↔ 悬浮窗（内部面板），通过 setOutputSurface 无缝换面。
 * SimpleReceiverActivity 是纯 UI 壳（Surface + 触控转发），零网络代码。
 */
public class FloatService extends Service {

    private static final String TAG = "FloatService";
    private static final String CHANNEL_ID = "float_service";
    private static final int NOTIF_ID = 1;
    /** 详细打点开关（交付时置 false 或整段删除，用户知情同意的临时基建） */
    private static final boolean TRACE = true;
    /** 我方发送 0xF4 暂停的状态跟踪（贴边暂停时视频读超时属预期，不触发重建） */
    private volatile boolean videoPausedByUs;
    private static final int DATA_PORT = Protocol.DATA_PORT;

    private static volatile FloatService sInstance;
    private volatile boolean serviceRunning;

    private Thread acceptThread;
    private volatile OutputStream controlOut;
    /** 进程级唯一出站队列（static：sender 线程跨服务重启复用，绑定实例会导致重启后出站黑洞） */
    private static final LinkedBlockingQueue<byte[]> outbound = new LinkedBlockingQueue<>();
    private static Thread outboundSender;

    private volatile MediaCodec codec;
    /** 解码器创建计数（2.2 验收：收展循环期间零增长 = 解码器零重建） */
    private int codecCreateCount;
    private volatile Surface currentSurface;
    /** 最近注册的全屏 Activity surface（fallback 链优先级高于面板） */
    private volatile Surface activitySurface;
    /** 视频尺寸不可变快照（原子复合读，替代两个 volatile int 的撕裂读） */
    private volatile int[] videoDims;
    private volatile boolean lowLatencyActive = true;
    /** 仅解码线程写（volatile 仅为可见性保险）；setOutputSurface 只在解码线程调用 */
    private volatile Surface lastRenderTarget;
    private volatile ServerSocket logServerSocket;

    private WindowManager wm;
    private LinearLayout floatingPanel;
    private WindowManager.LayoutParams floatingParams;
    private SurfaceView floatingSurfaceView;
    private TextView floatingStatus;
    // ── 贴边交互状态机（doc/03：NONE 无窗口 / EXPANDED 展开 / ANIMATING 动画中 / DOCKED 贴边把手）──
    private static final int STATE_NONE = 0, STATE_EXPANDED = 1, STATE_ANIMATING = 2, STATE_DOCKED = 3;
    private static final int SIDE_LEFT = 0, SIDE_RIGHT = 1;
    private static final int TAB_W_DP = 32, TAB_H_DP = 120, EDGE_SNAP_DP = 48, TAB_DIM_DELAY_MS = 3000; // 【4B-3】加大触控面（用户实测选中率低）
    private int panelState = STATE_NONE;
    // 【4B-2 交互】悬浮窗宽度（= screenW × panelWidthRatio，比例锁定由 AspectRatioSurfaceView
    // 保证；拖拽边角连续调整，prefs 持久化跨重启）+ 全局唯一把手（悬浮窗/全屏两模式常驻）
    private float panelWidthRatio = 0.6f; // 默认 0.6 = 历史行为
    private volatile boolean panelDetached; // 全屏模式：面板窗口已真移除（多屏防泄漏，2026-12-11 用户裁定）
    private int tabWpx, tabHpx; // 把手实际像素尺寸（按屏高比例，G636 160dpi 1:1dp 教训）
    private long lastPanelLayoutMs; // 【4B-3 卡顿修复】拖动/缩放窗口重排节流（拖动 30ms、缩放 40ms，UP 终提交）
    private float tabDownX;    // 把手手势：按下横坐标
    private float tabDownY;    // 把手手势：按下纵坐标
    private int tabStartX;     // 把手手势：起始窗口 x
    private int tabStartY;     // 把手手势：起始窗口 y
    private boolean tabMoved;  // 把手手势：拖动/轻点判定（16px 阈值）
    private int tabSide = SIDE_RIGHT; // 把手贴边侧（独立持久化；面板展开跟随）
    private int dockSide = SIDE_RIGHT;
    /** dock 时暂停了推流（0xF4）标记：仅"贴边且无全屏活动"时为 true */
    private boolean videoPausedByDock;
    // ── 自动息屏（doc/03 v2 / doc/08：首帧渲染后自动触发被控端息屏，prefs.autoBlackout 默认开）──
    private boolean autoBlackout;
    private boolean autoBlackoutSent; // 每条连接仅触发一次
    private View autoBlackoutBtn;

    // ──【4B-2】息屏/恢复状态机（专家两条编码细节：首帧精确埋点 + 互斥防抖）──
    private final java.util.concurrent.atomic.AtomicBoolean awaitingFirstFrameAfterResume =
            new java.util.concurrent.atomic.AtomicBoolean(false); // 恢复后首帧 CAS 闸（恰一次锚点）
    private volatile long resumeT0;                // 恢复动作单调时钟基准（elapsedRealtime）
    private volatile long lastScreenOnCmdTs;       // 亮屏指令防连击节流（规则 B，250ms）
    // ──【4B-2 视频延迟预算门】帧到达→渲染年龄超预算则解码不渲染（防积压丢帧，doc/51）──
    private volatile com.hchenpan.carplay.common.video.VideoLatencyGate videoGate;
    private volatile int videoLatencyBudgetMs = 200; // 默认 200ms（CMD:vl=<ms> 在线调）
    // 【2026-12-11 用户裁定】息屏≠暂停编码：息屏唯一目的=防手机/车机双屏同显（防操作干扰），
    // 投影必须连续（车机是主观看屏）。已撤销"息屏→0xF4 暂停"复合策略——P17 延迟 fatal 由
    // 自愈兜底（server 退出→1s 重拉），不做编码暂停。
    /** 贴边态心跳（doc/03 开放点）：暂停态周期写探测包，促使死连接尽快暴露（读线程收尾→把手置灰） */
    private final Runnable dockWatchdog = new Runnable() {
        @Override
        public void run() {
            if (panelState != STATE_DOCKED || !serviceRunning) {
                return;
            }
            if (videoPausedByDock) {
                enqueuePacket(Protocol.setVideoPaused(true)); // 暂停态重发为无操作探测
            }
            mainHandler.postDelayed(this, 5000);
        }
    };
    /** 屏内展开位记忆（dock 前记录；服务重启后恢复用） */
    private int savedPanelX, savedPanelY;
    /** 贴边把手窗（doc/03 Edge Tab：24×96dp，点击展开；颜色随连接状态，3s 无操作变暗） */
    private View tabView;
    private WindowManager.LayoutParams tabParams;
    private final Runnable tabDimRunnable = () -> {
        if (tabView != null && tabView.getParent() != null) {
            tabView.animate().alpha(0.3f).setDuration(300).start();
        }
    };
    private android.content.SharedPreferences prefs;
    private int screenW;

    private long lastMoveAt;

    private volatile OutputStream logOut;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** 【doc/28-范例3 O2】最近一次从手机同步的剪贴板内容——防双端剪贴板同步回环 */
    private volatile String lastSyncedFromHostClip = "";
    private static int bpAcceptSeq; // 【蓝图埋点】accept 会话累计序号（onCreate 清零）

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Diag.init(this); // 埋点落盘本地文件（USB 直连环境主日志通道）
        Diag.bp("SVC.onCreate", "开始（8155 闪退诊断：分步锚点）"); // 【4B-0】
        bpAcceptSeq = 0;
        startAsForeground(); // FGS 契约：startForegroundService 启动后 5s 内必须 startForeground
        Diag.bp("SVC.onCreate", "startForeground 完成"); // 【4B-0】
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        screenW = getResources().getDisplayMetrics().widthPixels;
        prefs = getSharedPreferences("floatui", MODE_PRIVATE);
        panelWidthRatio = prefs.getFloat("panelWidthRatio", 0.6f);

        if (!Settings.canDrawOverlays(this)) {
            // 【4B-0 实车修复】8155 Flyme Auto 无标准悬浮窗授权页 Activity——
            // startActivity 抛 ActivityNotFoundException → onCreate 闪退（16:39:44 crash.log 实证）。
            // 修复：捕获 + 引导走 adb appops / 车机设置手动授权；不再闪退。
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                Diag.bp("SVC.权限跳转", "已跳转悬浮窗授权页（请开启'显示在应用上层'）");
            } catch (Exception e) {
                Diag.bp("SVC.权限页缺失", "车机无悬浮窗授权页（" + e.getClass().getSimpleName()
                        + "）→ 请 adb appops set " + getPackageName()
                        + " SYSTEM_ALERT_WINDOW allow 或在车机设置手动开启");
            }
            stopSelf();
            return;
        }
        Diag.bp("SVC.onCreate", "悬浮窗权限 ✓ → createFloatingPanel"); // 【4B-0】

        createFloatingPanel();
        Diag.bp("SVC.onCreate", "面板/把手窗口挂载完成"); // 【4B-0】
        prefs = getSharedPreferences("floatui", MODE_PRIVATE);
        dockSide = prefs.getInt("dockSide", SIDE_RIGHT);
        // 【4B-2 红线 3】息屏影子自 prefs 恢复：物理息屏态存于 SurfaceFlinger 层（跨进程持久、
        // 无查询 API），prefs 是车机侧唯一跨重启真源——否则车机重启后影子默认"亮屏"与物理息屏分歧
        hostScreenOn = prefs.getBoolean("hostScreenOn", true);
        // 【4A-4】车机语音助手反向避让（专家红线四）：自身唤醒录音 → 投屏音 10% Ducking
        micDuckMonitor = new com.hchenpan.carplay.client.audio.MicDuckMonitor(
                getApplicationContext(), ducked -> {
            com.hchenpan.carplay.client.audio.OpusAudioPlayer ap = audioPlayer;
            if (ap != null) {
                ap.setGain(ducked ? 0.1f : 1.0f);
            }
        });
        micDuckMonitor.register();
        autoBlackout = prefs.getBoolean("autoBlackout", false); // P17（2026-12-06）：默认关——MTK 息屏(0xa)触发 SurfaceEncoder fatal → server 退出 → 会话死（18:3x-19:17 实测），等 server 侧修复后再放开
        floatingParams.x = clampInt(prefs.getInt("panelX", 24), 0, Math.max(screenW - floatingParams.width, 0));
        floatingParams.y = prefs.getInt("panelY", 120);
        serviceRunning = true;
        startAcceptLoop();
        startLogServer();
        Diag.bp("SVC.onCreate", "accept/log server 启动完成"); // 【4B-0】
        // 面板不自动弹出：由 cmd=float / 悬浮窗按钮 / Activity surface 回落触发显示
        sInstance = this; // 完整初始化成功后才暴露实例（权限早退路径不留半初始化实例）
        // 开机/重启自愈统一链（2026-12-04）：此前 CarLinkService 仅由 cmd=go extras 触发，
        // 车机重启后（BootReceiver 只拉 FloatService 无 extras）GO 建群永不执行 → 投屏无法恢复。
        // 现任何路径拉起 FloatService 即自动建群 + BLE 广播（与 CMD:go 同代码路径）。
        startForegroundService(new Intent(this, CarLinkService.class));
        clog("CarLinkService 已自动启动（GO 建群 + BLE 广播编排）");
        clog("FloatService 就绪");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String cmd = intent.getStringExtra("cmd");
            Diag.event("float", "FloatService.onStartCommand(cmd=" + cmd + ")");
            // 联调触发通道（doc/13 1.4c 同款 am extras 模式）：dock/expand 供收展循环压测脚本化
            if ("float".equals(cmd) || "expand".equals(cmd)) {
                mainHandler.post(this::doExpand);
            } else if ("dock".equals(cmd)) {
                mainHandler.post(() -> doDock(nearestSide()));
            } else if ("go".equals(cmd)) {
                // 阶段三：车机侧无感建连编排（CarLinkService 非导出，经 Activity 中继）
                startForegroundService(new Intent(this, CarLinkService.class));
            } else if ("stopgo".equals(cmd)) {
                stopService(new Intent(this, CarLinkService.class));
            } else if ("audiodrop".equals(cmd)) {
                // 【4A-1 调试钩子】强制断开音频链——验证 Q-I 降级隔离（视频画面必须不断）
                Diag.bp("C-AUDIO.调试断链", "cmd=audiodrop → 关闭音频 socket（5s 后判死降级）");
                stopAudioPlayer();
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        serviceRunning = false; // accept-loop 检测后退出（否则僵尸线程每秒空转报错）
        sInstance = null;
        sStatusListener = null;
        if (micDuckMonitor != null) { // 【4A-4】避让监听注销（3-7 同款无残留纪律）
            micDuckMonitor.unregister();
            micDuckMonitor = null;
        }
        ConnMgr.killAll();
        ServerSocket lss = logServerSocket;
        if (lss != null) {
            try { lss.close(); } catch (Exception ignored) {}
        }
        mainHandler.removeCallbacksAndMessages(null);
        removeFloatingPanel();
        super.onDestroy();
    }

    public static boolean isRunning() {
        return sInstance != null;
    }

    /** control 出站通道是否就绪（连接建立后为 true） */
    public static boolean isConnected() {
        FloatService i = sInstance;
        return i != null && i.controlOut != null;
    }

    /** 当前视频尺寸 [w, h]；未连接返回 null */
    public static int[] videoSize() {
        FloatService i = sInstance;
        int[] d = i == null ? null : i.videoDims;
        return d == null ? null : d.clone();
    }

    /** HUD 状态回调（回调已 post 到主线程；SimpleReceiverActivity 注入） */
    public interface StatusListener {
        void onStatus(String msg, boolean connected);
    }

    private static volatile StatusListener sStatusListener;
    private static volatile Object sStatusOwner;

    /** owner 令牌：Activity 重建时旧实例 onDestroy 不再误清新实例的监听器 */
    public static void setStatusListener(Object owner, StatusListener l) {
        sStatusOwner = owner;
        sStatusListener = l;
    }

    public static void clearStatusListener(Object owner) {
        if (sStatusOwner == owner) {
            sStatusOwner = null;
            sStatusListener = null;
        }
    }

    public static void sendTouchPacket(byte[] pkt) {
        FloatService inst = sInstance;
        if (inst != null) {
            inst.enqueuePacket(pkt);
        }
    }

    /** 被控端屏幕电源状态跟踪（0xF2 回报校正；息屏态双击唤醒等交互依赖此状态） */
    private volatile boolean hostScreenOn = true;
    

    /** 跨服务日志桥：CarLinkService 等兄弟服务 → logcat + 27185 日志流 */
    public static void plog(String msg) {
        android.util.Log.i("CarLink", msg);
        FloatService inst = sInstance;
        if (inst != null) {
            inst.clog("[CarLink] " + msg);
        }
    }
    // ── 息屏态双击唤醒手势状态（主线程独占）──
    private long lastTapAt;
    private float lastTapX, lastTapY;
    private boolean suppressTouch;
    private float resizeStartX; // 【4B-2 交互】拖拽调宽起点
    private int resizeStartW;

    public static void sendDisplayPowerSignal(boolean on) {
        FloatService inst = sInstance;
        if (inst != null) {
            if (on) {
                // 【4B-2 修复】复合感知亮屏：NORMAL→0xF4[0]→0xF3+防连击——直调 sendPowerInternal(true)
                // 会绕过编码恢复，复合暂停态下"亮屏但视频不渲染"（2026-12-11 用户实测实证）
                inst.trySendScreenOn("receiver-btn");
            } else {
                inst.sendPowerInternal(false); // 息屏：复合暂停联动
            }
            inst.clog("信令: " + (on ? "亮屏" : "息屏"));
        }
    }

    /** 息屏/亮屏统一出口：所有电源指令（按钮/自动息屏/PC 命令/双击唤醒）都走这里，同步状态跟踪 */
    private void sendPowerInternal(boolean on) {
        enqueuePacket(Protocol.setDisplayPower(on));
        hostScreenOn = on;
        // 【4B-2 红线 3 完整闭环】息屏影子持久化到 prefs：物理息屏态存于 SurfaceFlinger 层
        // （跨进程持久、无查询 API——PowerManager/Display state 恒报 ON，4B-1 实测），车机影子
        // 是唯一可靠真源，必须活过服务重启（D1：状态源生命周期 ≥ 观察者）。
        // 【2026-12-11 用户裁定】息屏不联动 0xF4 暂停——投影连续性优先（车机是主观看屏，
        // 息屏仅为防双屏同显）；P17 延迟 fatal 由 server 自愈兜底。
        if (prefs != null) {
            prefs.edit().putBoolean("hostScreenOn", on).apply();
        }
    }

    // ──【4B-2】恢复序列与首帧埋点（doc/51 + 专家两细节）──

    /** 恢复后首帧观察闸开启（t0 基准；解码线程首帧渲染时 CAS 锚点恰发一次）。 */
    private void beginResumeWatch() {
        resumeT0 = android.os.SystemClock.elapsedRealtime();
        awaitingFirstFrameAfterResume.set(true);
    }

    /**
     * 亮屏恢复序列（专家规则 B，顺序严格锁死）：①type=10 NORMAL（先恢复显示总线与
     * SurfaceFlinger 合成管线）→ ②0xF4[0]（仅复合策略启用时，默认关留位）→ ③0xF3
     * （最后注入，防黑屏态吐全黑 IDR）。250ms 防连击节流防指令队列乱序。
     */
    private void trySendScreenOn(String scenario) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastScreenOnCmdTs < 250) {
            return; // 防连击节流
        }
        lastScreenOnCmdTs = now;
        sendPowerInternal(true); // ①
        enqueuePacket(Protocol.requestIdr()); // ② 0xF3 秒开（息屏不暂停编码——0xF4[0] 无需）
        beginResumeWatch();
        Diag.bp("H-CAM.亮屏序列", "scenario=" + scenario + " → NORMAL→0xF3（顺序锁死）+ 首帧观察闸开启");
    }

    /** 【4B-2/B-2】首帧渲染精确时戳（解码线程于 releaseOutputBuffer(true) 成功处调用，CAS 恰一次）。 */
    private void onFrameRenderedAfterResume() {
        if (awaitingFirstFrameAfterResume.compareAndSet(true, false)) {
            Diag.bp("RESUME_FIRST_FRAME",
                    "dt=" + (android.os.SystemClock.elapsedRealtime() - resumeT0) + "ms");
        }
    }

    /**
     * 息屏态双击画面 = 唤醒被控端（doc/08 唤醒通道的车机侧适配：无 BLE 阶段经控制通道补发亮屏）。
     * 返回 true = 本手势为双击唤醒，触摸不注入（防唤醒误触）。主线程调用。
     */
    private boolean consumeDoubleTapWake(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                long now = android.os.SystemClock.uptimeMillis();
                boolean dbl = !hostScreenOn && isConnected()
                        && now - lastTapAt < 300
                        && Math.hypot(e.getRawX() - lastTapX, e.getRawY() - lastTapY) < 80;
                suppressTouch = dbl;
                lastTapAt = now;
                lastTapX = e.getRawX();
                lastTapY = e.getRawY();
                if (dbl) {
                    trySendScreenOn("double-tap-wake"); // 【4B-2 规则 B】亮屏序列+防连击
                    clog("双击唤醒被控端屏幕");
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                boolean s = suppressTouch;
                suppressTouch = false;
                return s;
            default:
                break;
        }
        return suppressTouch;
    }

    /** Activity 全屏触控入口调用：息屏态双击唤醒拦截（面板/全屏共用同一手势状态） */
    public static boolean interceptMirrorTap(MotionEvent e) {
        FloatService inst = sInstance;
        return inst != null && inst.isConnected() && inst.consumeDoubleTapWake(e);
    }

    public static void setRenderTarget(Surface s) {
        FloatService inst = sInstance;
        if (inst != null) {
            inst.mainHandler.post(() -> inst.switchRenderSurface(s));
        }
    }

    /** 唤出面板：贴边把手态滑入展开；无窗口态直接展开（服务重启后首次召唤）。 */
    public static void showFloatingPanel() {
        FloatService inst = sInstance;
        if (inst != null) {
            inst.mainHandler.post(() -> {
                inst.attachPanelIfRemoved();
                inst.doExpand();
            });
        }
    }

    /** 【4B-2 交互】全屏模式边缘条回调：面板重新挂载 + 展开（渲染面落回面板）。 */
    public static void exitFullscreenToPanel() {
        FloatService inst = sInstance;
        if (inst != null) {
            inst.mainHandler.post(() -> {
                inst.attachPanelIfRemoved();
                inst.doExpand();
            });
        }
    }

    /** 收起面板为贴边把手（就近侧） */
    public static void hideFloatingPanel() {
        FloatService inst = sInstance;
        if (inst != null) {
            inst.mainHandler.post(() -> inst.doDock(inst.nearestSide()));
        }
    }

    /** 只更新渲染目标引用；setOutputSurface 一律由解码线程 syncRenderTarget 应用（单线程独占，避免并发换面） */
    /** 【doc/55 V1】Surface 切换平移失步根治标志：切换渲染面时置位，decodeLoop 顶部消费清队 */
    private volatile boolean clearLatencyQueueRequested;

    private void switchRenderSurface(Surface newSurface) {
        if (newSurface != null) {
            activitySurface = newSurface;
            currentSurface = newSurface;
            // 全屏面接管渲染：【多屏裁定】面板窗口真移除（贴边负坐标隐藏在多屏车机会泄漏到
            // 第二屏——用户实证）；把手由全屏 Activity 内边缘条承担；暂停过的推流此时恢复
            clearLatencyQueueRequested = true; // 切换渲染面 → 标记清空延迟队列（防平移失步）
            resumeVideoIfPaused();
            detachPanelForFullscreen();
        } else {
            // null：Activity 的 surface 销毁。
            // EXPANDED 面板在场 → 回落面板渲染；DOCKED/NONE（把手态/无窗口）→ 保持暂停静默，点把手回面板
            activitySurface = null;
            Surface ps = bestSurfaceOrNull();
            if (ps != null) {
                currentSurface = ps;
                clearLatencyQueueRequested = true; // 回落面板渲染 → 标记清空延迟队列
            }
        }
    }

    /** 贴边时暂停过推流则恢复：0xF4[0] 恢复编码 + 0xF3[1] 请求 IDR 防花屏（doc/13 1.3c 链路） */
    private void resumeVideoIfPaused() {
        if (videoPausedByDock) {
            videoPausedByDock = false;
            enqueuePacket(Protocol.setVideoPaused(false));
            enqueuePacket(Protocol.requestIdr());
            beginResumeWatch(); // 【4B-2/B-2】dock-resume 首帧观察闸
            clog("恢复推流（贴边暂停解除）");
        }
    }

    /** 候选渲染面：全屏 Activity surface 优先，其次悬浮窗面板 */
    private Surface bestSurfaceOrNull() {
        Surface a = activitySurface;
        if (a != null && a.isValid()) {
            return a;
        }
        return panelSurfaceOrNull();
    }

    private void applyRenderTarget(MediaCodec c, Surface s, String okMsg) {
        try {
            c.setOutputSurface(s);
            lastRenderTarget = s;
            clog(okMsg);
        } catch (Exception e) {
            clog("渲染面切换失败: " + e.getMessage() + "（解码循环将重试）");
        }
    }

    /** 悬浮窗面板已 attach 且 surface 有效时返回其 surface，否则 null */
    private Surface panelSurfaceOrNull() {
        if (floatingPanel != null && floatingPanel.getParent() != null && floatingSurfaceView != null) {
            Surface s = floatingSurfaceView.getHolder().getSurface();
            if (s != null && s.isValid()) {
                return s;
            }
        }
        return null;
    }

    /** 解码循环内：渲染目标漂移检测 + 面板回落。返回当前渲染面是否可用 */
    private boolean syncRenderTarget(MediaCodec c) {
        Surface target = currentSurface;
        if (target != null && !target.isValid()) {
            target = null;
        }
        if (target == null) {
            target = bestSurfaceOrNull();
            if (target != null) {
                currentSurface = target;
            }
        }
        if (target != null && target != lastRenderTarget) {
            applyRenderTarget(c, target, "渲染面已切换");
        }
        return lastRenderTarget != null && lastRenderTarget.isValid();
    }

    private void createFloatingPanel() {
        floatingPanel = new LinearLayout(this);
        floatingPanel.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0x66000000);

        TextView drag = new TextView(this);
        drag.setText("≡"); // 拖动手柄（文字放大一倍，用户实测 12-14）
        drag.setTextColor(Color.WHITE);
        drag.setTextSize(32f);
        drag.setPadding(12, 8, 12, 8);
        drag.setOnTouchListener(dragListener());
        bar.addView(drag);

        bar.addView(barButton("◁", v -> tapKey(Protocol.KEYCODE_BACK)));
        bar.addView(barButton("◎", v -> tapKey(Protocol.KEYCODE_HOME)));
        bar.addView(barButton("通知", v -> enqueuePacket(Protocol.expandNotificationPanel())));
        bar.addView(barButton("全屏", v -> {
            doDock(nearestSide()); // 面板收起为贴边把手；switchRenderSurface 内部 doDock 幂等
            // Activity 未销毁时 surfaceCreated 不会重触发（面板 detach 后重建才有新 surface）：
            // 显式切回全屏渲染面，否则视频画到旧面板 surface 上、全屏冻结
            Surface a = activitySurface;
            if (a != null && a.isValid()) {
                switchRenderSurface(a);
            }
            Intent i = new Intent(this, SimpleReceiverActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        }));
        bar.addView(barButton("−", v -> {
            videoPausedByUs = true;  // 贴边暂停：视频读超时属预期
            enqueuePacket(Protocol.setVideoPaused(true));
            doDock(nearestSide());
        }));
        autoBlackoutBtn = barButton("自息", v -> toggleAutoBlackout());
        applyAutoBlackoutColor();
        bar.addView(autoBlackoutBtn);
        bar.addView(barButton("息", v -> sendPowerInternal(false)));
        bar.addView(barButton("亮", v -> trySendScreenOn("panel-btn"))); // 【4B-2 规则 B】
        TextView resizeGrip = new TextView(this);
        resizeGrip.setText("⟷");
        resizeGrip.setTextColor(Color.rgb(255, 200, 100));
        resizeGrip.setTextSize(24f);
        resizeGrip.setPadding(8, 8, 8, 8);
        resizeGrip.setOnTouchListener(panelResizeListener()); // 【4B-2 交互】拖拽连续调宽（比例锁定）
        bar.addView(resizeGrip);
        bar.addView(barButton("✕", v -> {
            removeFloatingPanel();
            stopSelf();
        }));

        // 栏横向可滚（按钮 11 项在最小档 0.4×屏宽下会溢出，滚动兜底）
        android.widget.HorizontalScrollView barScroll = new android.widget.HorizontalScrollView(this);
        barScroll.setHorizontalScrollBarEnabled(false);
        barScroll.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT));
        floatingPanel.addView(barScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (int) (72 * getResources().getDisplayMetrics().density)));

        floatingSurfaceView = new AspectRatioSurfaceView(this);
        floatingSurfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                currentSurface = holder.getSurface();
                clog("悬浮窗 surface 就绪");
            }

            @Override
            public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                if (currentSurface == holder.getSurface()) {
                    currentSurface = null;
                }
            }
        });
        floatingSurfaceView.setOnTouchListener(surfaceTouchListener());
        floatingPanel.addView(floatingSurfaceView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        floatingStatus = new TextView(this);
        floatingStatus.setTextColor(Color.rgb(0, 200, 0));
        floatingStatus.setTextSize(34f);
        floatingStatus.setMinHeight((int) (76 * getResources().getDisplayMetrics().density));
        floatingStatus.setPadding(12, 8, 12, 8);
        floatingPanel.addView(floatingStatus, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        floatingParams = new WindowManager.LayoutParams(
                (int) (screenW * panelWidthRatio), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        // 允许窗口出屏：off-screen 隐藏依赖负坐标（无此 flag 时 WM 钳制回屏内，面板关不掉）
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        floatingParams.gravity = Gravity.TOP | Gravity.START;
        floatingParams.x = 24;
        floatingParams.y = 120;
        // 【位置记忆 2026-12-14】服务启动恢复上次自由位置（无历史用默认 24,120）
        if (prefs.contains("panelX")) {
            floatingParams.x = prefs.getInt("panelX", floatingParams.x);
            floatingParams.y = prefs.getInt("panelY", floatingParams.y);
        }

        buildTabWindow();
        // 【4B-2 交互】固定拖手：屏幕边缘常驻（含全屏模式），点击切换 悬浮窗↔全屏
        showTab(dockSide);
    }

    /** 贴边把手窗（doc/03 Edge Tab）：【4B-3】尺寸按屏幕比例（低密度大屏 1:1 dp 过小——G636 160dpi 实证）；常驻点击 显隐切换；颜色随连接状态，3s 无操作变暗 */
    private void buildTabWindow() {
        int density = (int) getResources().getDisplayMetrics().density;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        tabWpx = Math.max((int) (screenH * 0.09f), TAB_W_DP * 2 * density);  // 【用户需求 12-14】宽度×2（高度不变）：≈屏高 9%（G636 1920→172px）
        tabHpx = Math.max((int) (screenH * 0.15f), TAB_H_DP * density);   // ≈屏高 15%（G636→288px）
        tabView = new View(this);
        tabView.setBackground(tabBg(0xCC2E7D32));
        // 【4B-3 交互二轮】统一手势：轻点 = 显隐切换；自由拖动（XY 跟手）= 换位，
        // 松手按中心点自动贴左右缘（side+tabY 双持久化）。消费事件（返回 true）。
        tabView.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    tabDownX = e.getRawX();
                    tabDownY = e.getRawY();
                    tabStartX = tabParams.x;
                    tabStartY = tabParams.y;
                    tabMoved = false;
                    tabView.animate().alpha(1f).setDuration(150).start();
                    mainHandler.removeCallbacks(tabDimRunnable);
                    mainHandler.postDelayed(tabDimRunnable, TAB_DIM_DELAY_MS);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - tabDownX;
                    float dy = e.getRawY() - tabDownY;
                    if (!tabMoved && Math.abs(dx) < 16 && Math.abs(dy) < 16) {
                        return true; // 轻点判定窗（16px 内不算拖动）
                    }
                    tabMoved = true;
                    int sh = getResources().getDisplayMetrics().heightPixels;
                    tabParams.x = clampInt(tabStartX + (int) dx, 0, screenW - tabWpx);
                    tabParams.y = clampInt(tabStartY + (int) dy, 96, sh - tabHpx - 140);
                    try {
                        wm.updateViewLayout(tabView, tabParams);
                    } catch (Exception ignored) {
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    mainHandler.postDelayed(tabDimRunnable, TAB_DIM_DELAY_MS);
                    if (tabMoved) {
                        // 边缘吸附：中心点在左半屏 → 贴左缘，否则贴右缘（side+tabY 持久化）
                        tabSide = (tabParams.x + tabWpx / 2 < screenW / 2) ? SIDE_LEFT : SIDE_RIGHT;
                        dockSide = tabSide; // 面板展开/收起跟随把手侧
                        tabParams.x = (tabSide == SIDE_LEFT) ? 0 : screenW - tabWpx;
                        prefs.edit().putInt("tabSide", tabSide).putInt("tabY", tabParams.y).apply();
                        try {
                            wm.updateViewLayout(tabView, tabParams);
                        } catch (Exception ignored) {
                        }
                    } else {
                        togglePanelVisibility(); // 轻点 = 显隐切换
                    }
                    return true;
                default:
                    return false;
            }
        });
        tabParams = new WindowManager.LayoutParams(
                tabWpx, tabHpx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        tabParams.gravity = Gravity.TOP | Gravity.START;
    }

    private android.graphics.drawable.GradientDrawable tabBg(int color) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setCornerRadius(10 * getResources().getDisplayMetrics().density);
        d.setColor(color);
        return d;
    }

    private View barButton(String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.rgb(255, 200, 100));
        b.setTextSize(32f); // 按钮文字放大一倍（用户实测 12-14）
        b.setPadding(12, 8, 12, 8); // 溢出由 HorizontalScrollView 横向滚动兜底
        b.setOnClickListener(l);
        return b;
    }

    /** letterbox 过滤后的触控包入队（黑边区 buildTouch 返回 null → 跳过） */
    private void enqueueTouch(byte[] pkt) {
        if (pkt != null) {
            enqueuePacket(pkt);
        }
    }

    /** 按键单击 = DOWN+UP 成对注入（scrcpy type=0）；未连接时忽略并记日志 */
    private void tapKey(int keycode) {
        if (!isConnected()) {
            clog("未连接，按键忽略");
            return;
        }
        enqueuePacket(Protocol.injectKeycode(Protocol.ACTION_DOWN, keycode));
        enqueuePacket(Protocol.injectKeycode(Protocol.ACTION_UP, keycode));
    }

    /** 自动息屏开关（doc/03 v2 prefs.autoBlackout）：开启后每条连接首帧渲染完成即自动息屏 */
    private void toggleAutoBlackout() {
        autoBlackout = !autoBlackout;
        prefs.edit().putBoolean("autoBlackout", autoBlackout).apply();
        applyAutoBlackoutColor();
        notifyStatus("自动息屏: " + (autoBlackout ? "开" : "关"), isConnected());
    }

    /** 自息按钮色编码：橙=开（自动息屏生效），灰=关（单字符宽度预算内表达状态） */
    private void applyAutoBlackoutColor() {
        if (autoBlackoutBtn instanceof TextView) {
            ((TextView) autoBlackoutBtn).setTextColor(
                    autoBlackout ? Color.rgb(255, 200, 100) : Color.rgb(170, 170, 170));
        }
    }

    private View.OnTouchListener dragListener() {
        return new View.OnTouchListener() {
            private float downRawX, downRawY;
            private int startX, startY;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        if (panelState != STATE_EXPANDED) {
                            return true; // 动画中/贴边态不拖动
                        }
                        // 拖动柄在 HorizontalScrollView 内：禁止父容器拦截横向拖动
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                        downRawX = e.getRawX();
                        downRawY = e.getRawY();
                        startX = floatingParams.x;
                        startY = floatingParams.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (panelState != STATE_EXPANDED) {
                            return true;
                        }
                        int sh = getResources().getDisplayMetrics().heightPixels;
                        floatingParams.x = clampInt(startX + (int) (e.getRawX() - downRawX),
                                0, screenW - floatingPanel.getWidth());
                        floatingParams.y = clampInt(startY + (int) (e.getRawY() - downRawY),
                                0, sh - floatingPanel.getHeight());
                        // 【4B-3 卡顿修复】MOVE 事件 ~60-120Hz，每次都 updateViewLayout（含
                        // SurfaceView 的窗口重排）在真车机负载下卡顿 → 帧节流 30ms + UP 终提交
                        long nowMs = android.os.SystemClock.elapsedRealtime();
                        if (nowMs - lastPanelLayoutMs >= 30) {
                            lastPanelLayoutMs = nowMs;
                            try {
                                wm.updateViewLayout(floatingPanel, floatingParams);
                            } catch (Exception ignored) {
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (panelState == STATE_EXPANDED) {
                            // 拖动终提交（节流期间最后一次 MOVE 可能未落）——UP 必落最终位置
                            try {
                                wm.updateViewLayout(floatingPanel, floatingParams);
                            } catch (Exception ignored) {
                            }
                            // doc/03 吸附判定：释放时窗口中心距左右边缘 <48dp → 吸附；否则仅记忆位置
                            int snap = (int) (EDGE_SNAP_DP * getResources().getDisplayMetrics().density);
                            int cx = floatingParams.x + floatingParams.width / 2;
                            if (cx < snap) {
                                doDock(SIDE_LEFT);
                            } else if (cx > screenW - snap) {
                                doDock(SIDE_RIGHT);
                            } else {
                                savedPanelX = floatingParams.x;
                                savedPanelY = floatingParams.y;
                                savePanelPrefs();
                            }
                        }
                        return true;
                }
                return false;
            }
        };
    }

    /**
     * 贴边收起（doc/03 dock）：窗口动画滑出屏（保留 24dp 把手宽度在屏内）→ 保留窗口 attach
     * （仅加 FLAG_NOT_TOUCHABLE 触控穿透）→ 显示把手。surface 永不销毁 → 解码器零重建（2.2 验收关键）。
     * 幂等：ANIMATING/DOCKED 直接返回。无全屏活动时暂停推流（0xF4，控制链路保活，doc/03 贴边资源优化）。
     */
    private void doDock(int side) {
        if (panelState == STATE_ANIMATING || panelState == STATE_DOCKED) {
            return;
        }
        dockSide = side;
        savedPanelX = (side == SIDE_LEFT) ? 0 : screenW - floatingParams.width;
        savedPanelY = floatingParams.y;
        savePanelPrefs();
        if (floatingPanel == null || floatingPanel.getParent() == null) {
            // 面板未显示（服务刚起/已收起）：直接进入把手态（全屏切换时把手常驻可点回）
            panelState = STATE_DOCKED;
            showTab(side);
            return;
        }
        panelState = STATE_ANIMATING;
        int tabW = TAB_W_DP * (int) getResources().getDisplayMetrics().density;
        int dockedX = (side == SIDE_LEFT) ? -(floatingParams.width - tabW) : screenW - tabW;
        animatePanelX(dockedX, 240, () -> {
            if (!isActivitySurfaceAlive()) {
                enqueuePacket(Protocol.setVideoPaused(true));
                videoPausedByDock = true;
            }
            // 保留窗口 attach（surface 保活，2.2 解码器零重建），仅屏蔽触控
            floatingParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            try {
                wm.updateViewLayout(floatingPanel, floatingParams);
            } catch (Exception ignored) {
            }
            panelState = STATE_DOCKED;
            showTab(side);
            clog("面板贴边收起（" + (side == SIDE_LEFT ? "左" : "右") + "）"
                    + (videoPausedByDock ? "，推流已暂停" : ""));
        });
    }

    /** 展开（doc/03 expand）：把手移除 → 面板滑入（surface 恒活，仅解除触控屏蔽）→ 渲染目标重指向 → 恢复推流。 */
    /**
     * 【4B-3 交互用户裁定】固定拖手 = 悬浮窗<b>显示/隐藏</b>纯切换（不含全屏——全屏经面板
     * "全屏"按钮）：隐藏态（真移除）→ 重新挂载+即时展开（无滑入动画，响应灵敏）；
     * 展开态 → 真移除隐藏（多屏防泄漏）。渲染面随 surface 挂/销自然切换。
     */
    private void togglePanelVisibility() {
        if (panelState == STATE_ANIMATING) {
            return; // 动画中防抖
        }
        // 【卡死根治 2026-12-14】以窗口真值（parent!=null）+ 状态双条件判"可见"：
        // 原实现只信 panelState，漂移态（EXPANDED+窗口已移除，异常吞掉所致）会让
        // 显示分支永不执行——每次点击都走隐藏空操作，悬浮窗永远切不出来（实测）
        boolean attached = floatingPanel != null && floatingPanel.getParent() != null;
        boolean visible = attached && panelState == STATE_EXPANDED;
        if (visible) {
            detachPanelForFullscreen(); // 真移除隐藏（多屏防泄漏）
            ensureTabOnTop(); // 【自愈护栏】面板移除后重挂把手保 z 序/输入路由（ECARX 实测点击失效对策）
            Diag.bp("H-CAM.拖手切换", "悬浮窗 → 隐藏");
        } else {
            if (attached) {
                // 窗口在但非展开态（DOCKED 贴边/NONE/漂移）：原位展开
                panelState = STATE_EXPANDED;
                resumeVideoIfPaused();
                floatingParams.x = (dockSide == SIDE_LEFT)
                        ? tabWpx
                        : Math.max(screenW - floatingParams.width - tabWpx, tabWpx);
                clearPanelTouchThrough();
                try {
                    wm.updateViewLayout(floatingPanel, floatingParams);
                } catch (Exception e) {
                    Diag.bp("H-CAM.拖手切换", "updateViewLayout 失败: " + e);
                }
            } else {
                // 窗口已移除（panelDetached 或漂移）：重挂载
                attachPanelIfRemoved();
                if (floatingPanel == null || floatingPanel.getParent() == null) {
                    // 重挂载失败：保持可重试状态（绝不置 EXPANDED——否则回到卡死态）
                    panelState = STATE_DOCKED;
                    Diag.bp("H-CAM.拖手切换", "显示失败：面板重挂载未成功（下次点击重试）");
                    return;
                }
                panelState = STATE_EXPANDED;
                resumeVideoIfPaused();
                // 【位置记忆 2026-12-14】隐藏→重开：恢复隐藏前的自由位置（拖动 UP /
                // 隐藏时持久化的 panelX/panelY），不再强制贴边展开位；无历史则维持现值
                if (prefs.contains("panelX")) {
                    floatingParams.x = prefs.getInt("panelX", floatingParams.x);
                    floatingParams.y = prefs.getInt("panelY", floatingParams.y);
                }
                clearPanelTouchThrough();
                try {
                    wm.updateViewLayout(floatingPanel, floatingParams);
                } catch (Exception e) {
                    Diag.bp("H-CAM.拖手切换", "updateViewLayout 失败: " + e);
                }
            }
            // 【用户需求 2026-12-14】全屏 → 悬浮窗：面板亮出后把全屏 Activity 退后台，
            // 两条显示子路径（原位展开/重挂载）统一覆盖——"全屏"按钮的进全屏走 doDock
            //（面板 attached 贴边）+ startActivity，退出时命中 attached 分支，必须在此
            // 统一处理。原缺陷：把手统一手势重构后 moveBackIfUp 无人调用成死代码——
            // 面板悬浮于冻结的全屏画面之上。顺序=先挂面板再退 Activity：Activity 的
            // surfaceDestroyed → setRenderTarget(null) → bestSurfaceOrNull 回落面板面，
            // 无渲染空窗；live==null（非全屏）时内部 no-op
            SimpleReceiverActivity.moveBackIfUp();
            ensureTabOnTop();
            Diag.bp("H-CAM.拖手切换", "悬浮窗 → 显示（贴边展开位，让开把手）");
        }
    }

    /**
     * 【穿透 bug 根治 2026-12-14】恢复面板触控：doDock 收起时置位 FLAG_NOT_TOUCHABLE
     * （面板触控让给把手/下层应用），所有"面板重新可见"的路径必须统一清除——
     * 原缺陷：togglePanelVisibility 显示分支不清除 → 收起后点把手展开，面板可见但
     * 触控全部穿透到下层应用（系统桌面响应滑动，用户实测）。
     */
    private void clearPanelTouchThrough() {
        if ((floatingParams.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) {
            floatingParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            Diag.bp("H-CAM.触控恢复", "清除 dock 残留 FLAG_NOT_TOUCHABLE（穿透根治）");
        }
    }

    /**
     * 【多屏裁定】全屏模式下面板窗口真移除：贴边负坐标隐藏在多屏车机会泄漏到第二屏
     * （2026-12-11 用户实证）。真移除后把手由全屏 Activity 内边缘条承担。
     */
    private void detachPanelForFullscreen() {
        if (floatingPanel == null) {
            return;
        }
        // 【卡死根治】不做 panelDetached 短路——以 parent 真值强制对齐（标志漂移时
        // 窗口仍在屏上就必须真移除），removeView 异常落盘
        if (floatingPanel.getParent() != null) {
            try {
                wm.removeView(floatingPanel);
            } catch (Exception e) {
                Diag.bp("H-CAM.面板移除失败", "removeView 异常: " + e);
            }
        }
        // 【位置记忆 2026-12-14】隐藏前把面板当前真实位置写入自由位置记忆——
        // 重开时恢复到隐藏前位置（原缺陷：show 分支强制贴边展开位，拖动位置被冲掉）
        savedPanelX = floatingParams.x;
        savedPanelY = floatingParams.y;
        panelDetached = true;
        panelState = STATE_DOCKED; // 语义 = 面板不可见
        savePanelPrefs();
        // 【4B-2 交互】全局唯一把手：overlay 把手在全屏模式保持常驻（TYPE_APPLICATION_OVERLAY
        // 高于应用窗口）——不随面板移除，任何模式都有且仅有一个切换把手
        Diag.bp("H-CAM.面板移除", "全屏模式 → 面板窗口真移除（多屏防泄漏），全局把手常驻");
    }

    /** 悬浮窗模式回归：面板窗口重新挂载（surfaceCreated 自动回落渲染面）。
     *  【卡死根治】以 parent 真值为准（panelDetached 标志可能漂移）——窗口不在就挂，
     *  挂载异常落盘不再静默吞（本次卡死的 addView 异常此前零痕迹）。 */
    private void attachPanelIfRemoved() {
        if (floatingPanel == null) {
            return;
        }
        if (floatingPanel.getParent() == null) {
            try {
                clearPanelTouchThrough(); // 残留穿透标志随挂载清除（可见即可触控）
                wm.addView(floatingPanel, floatingParams);
            } catch (Exception e) {
                Diag.bp("H-CAM.面板回归失败", "addView 异常: " + e);
                return; // 挂载失败：panelDetached 保持 true（真实状态），调用方可重试
            }
        }
        panelDetached = false; // 窗口在（或本次挂载成功）→ 标志对齐真值
        panelState = STATE_DOCKED;
        // 【4B-2 交互】面板重挂载晚于把手 add → 同层 overlay 按添加序定 z，面板会压住
        // 把手 → 重挂把手恢复置顶（全局唯一把手任何模式可见，用户实测裁定）
        ensureTabOnTop();
        Diag.bp("H-CAM.面板回归", "悬浮窗模式 → 面板窗口重新挂载");
    }

    /** 把手 z 序置顶（WM 同层窗口无 raise API → 移除重挂）。 */
    private void ensureTabOnTop() {
        if (tabView != null && tabView.getParent() != null) {
            try {
                wm.removeView(tabView);
                wm.addView(tabView, tabParams);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 【4B-2 交互】拖拽连续调宽（用户裁定：不做固定档位）：锚定面板左缘，拖动改右缘；
     * 比例由 AspectRatioSurfaceView 锁定不变形；松手持久化（prefs 跨重启）。
     */
    private View.OnTouchListener panelResizeListener() {
        return (v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    // 抓手在 HorizontalScrollView 内：禁止父容器拦截横向拖动（否则 MOVE 被吃、响应迟钝）
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    resizeStartX = e.getRawX();
                    resizeStartW = floatingParams.width;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int newW = (int) (resizeStartW + (e.getRawX() - resizeStartX));
                    newW = clampInt(newW, (int) (screenW * 0.3f), screenW - floatingParams.x);
                    if (newW != floatingParams.width) {
                        floatingParams.width = newW;
                        // 【4B-3 卡顿修复】宽度变化触发 SurfaceView 重测量+窗口重排（含解码
                        // Surface 调整）——真车机负载下逐事件重排卡顿 → 帧节流 40ms + UP 终提交
                        long nowMs = android.os.SystemClock.elapsedRealtime();
                        if (nowMs - lastPanelLayoutMs >= 40) {
                            lastPanelLayoutMs = nowMs;
                            try {
                                wm.updateViewLayout(floatingPanel, floatingParams);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    // 终提交（节流期间最后一次宽度必落）再持久化
                    try {
                        wm.updateViewLayout(floatingPanel, floatingParams);
                    } catch (Exception ignored) {
                    }
                    panelWidthRatio = (float) floatingParams.width / screenW;
                    prefs.edit().putFloat("panelWidthRatio", panelWidthRatio).apply();
                    Diag.bp("H-CAM.面板缩放", "宽=" + floatingParams.width + "px（"
                            + String.format("%.0f", panelWidthRatio * 100) + "% 屏宽，已持久化）");
                    return true;
                default:
                    return false;
            }
        };
    }

    private void doExpand() {
        if (panelState == STATE_ANIMATING || panelState == STATE_EXPANDED) {
            return;
        }
        if (videoPausedByUs) {
            videoPausedByUs = false;
            enqueuePacket(Protocol.setVideoPaused(false));
            enqueuePacket(Protocol.requestIdr());
            beginResumeWatch(); // 【4B-2/B-2】expand 恢复首帧观察闸
        }
        if (floatingPanel == null) {
            return; // 悬浮窗权限缺失早退路径：面板未创建
        }
        mainHandler.removeCallbacks(tabDimRunnable);
        // 【4B-2 交互】固定拖手常驻：展开不再移除把手（把手=悬浮窗↔全屏唯一切换点）
        resumeVideoIfPaused();
        boolean animate = panelState == STATE_DOCKED;
        panelState = STATE_ANIMATING;
        int tabW = TAB_W_DP * (int) getResources().getDisplayMetrics().density;
        int slideOutX = (dockSide == SIDE_LEFT) ? -(floatingParams.width - tabW) : screenW - tabW;
        int restX = (dockSide == SIDE_LEFT) ? 0 : screenW - floatingParams.width;
        if (animate) {
            floatingParams.x = slideOutX;
        } else {
            floatingParams.x = restX; // NONE：直接落在屏内贴边位
        }
        clog("面板展开开始（" + dockSide + "）");
        clearPanelTouchThrough(); // 展开即恢复触控（addView/updateViewLayout 两分支统一前置清除）
        try {
            if (floatingPanel.getParent() == null) {
                wm.addView(floatingPanel, floatingParams);
            } else {
                wm.updateViewLayout(floatingPanel, floatingParams);
            }
        } catch (Exception e) {
            // 运行时撤销悬浮窗权限等：避免 BadTokenException 主线程崩溃
            clog("面板显示失败: " + e.getMessage());
            panelState = STATE_NONE;
            return;
        }
        // surface 恒活（dock 不销毁），surfaceCreated 不会再触发：展开即重指向渲染目标（PIP 语义：召唤即出画）
        Surface ps = floatingSurfaceView.getHolder().getSurface();
        if (ps != null && ps.isValid()) {
            currentSurface = ps;
        }
        if (animate) {
            animatePanelX(restX, 220, () -> {
                panelState = STATE_EXPANDED;
                clog("面板展开（动画）");
            });
        } else {
            panelState = STATE_EXPANDED;
            clog("面板展开（直接）");
        }
    }

    private boolean isActivitySurfaceAlive() {
        Surface a = activitySurface;
        return a != null && a.isValid();
    }

    /** 面板中心就近侧（面板未显示时沿用上次贴边侧） */
    private int nearestSide() {
        if (floatingPanel == null || floatingPanel.getParent() == null) {
            return dockSide;
        }
        return floatingParams.x + floatingParams.width / 2 < screenW / 2 ? SIDE_LEFT : SIDE_RIGHT;
    }

    /**
     * 窗口级 X 平移动画（SurfaceView 兼容方案：内容随窗口移动，出屏部分被屏幕自然裁剪）。
     * Handler 驱动 16ms 步进插值——不用 ValueAnimator（DT50 实测 start 后 playTime=0 即被结束，
     * 疑似 vendor 环境行为差异，Handler 版确定性可控）。
     */
    private void animatePanelX(int toX, long durMs, Runnable end) {
        final int fromX = floatingParams.x;
        final long startMs = android.os.SystemClock.uptimeMillis();
        final Runnable[] step = new Runnable[1];
        step[0] = () -> {
            if (floatingPanel == null || floatingPanel.getParent() == null) {
                end.run(); // 窗口已移除（服务停止等）：直接收尾
                return;
            }
            long t = android.os.SystemClock.uptimeMillis() - startMs;
            if (t >= durMs) {
                floatingParams.x = toX;
                try {
                    wm.updateViewLayout(floatingPanel, floatingParams);
                } catch (Exception ignored) {
                }
                end.run();
                return;
            }
            float f = t / (float) durMs;
            f = 1f - (1f - f) * (1f - f); // DecelerateInterpolator 等效（二次缓出）
            floatingParams.x = fromX + (int) ((toX - fromX) * f);
            try {
                wm.updateViewLayout(floatingPanel, floatingParams);
            } catch (Exception ignored) {
            }
            mainHandler.postDelayed(step[0], 16);
        };
        mainHandler.post(step[0]);
    }

    /** 显示贴边把手（连接状态着色 + 3s 变暗计时） */
    private void showTab(int side) {
        if (tabView == null) {
            return;
        }
        // 【4B-3 交互】把手贴边侧/纵位持久化：prefs 优先（缺省=参数侧+居中）
        int savedSide = prefs.getInt("tabSide", side);
        int savedTabY = prefs.getInt("tabY", Integer.MIN_VALUE);
        tabParams.x = (savedSide == SIDE_LEFT) ? 0 : screenW - tabParams.width;
        tabParams.y = (savedTabY != Integer.MIN_VALUE)
                ? clampInt(savedTabY, 96, getResources().getDisplayMetrics().heightPixels - tabParams.height - 140)
                : (getResources().getDisplayMetrics().heightPixels - tabParams.height) / 2;
        try {
            if (tabView.getParent() == null) {
                wm.addView(tabView, tabParams);
            } else {
                wm.updateViewLayout(tabView, tabParams);
            }
        } catch (Exception e) {
            clog("把手显示失败: " + e.getMessage());
            return;
        }
        tabView.setAlpha(1f);
        applyTabState();
        mainHandler.removeCallbacks(tabDimRunnable);
        mainHandler.postDelayed(tabDimRunnable, TAB_DIM_DELAY_MS);
        // 贴边态心跳启动（暂停态周期写探针，促使死连接尽快暴露）
        mainHandler.removeCallbacks(dockWatchdog);
        mainHandler.postDelayed(dockWatchdog, 5000);
    }

    private void removeTab() {
        mainHandler.removeCallbacks(dockWatchdog);
        if (tabView != null && tabView.getParent() != null) {
            try {
                wm.removeView(tabView);
            } catch (Exception ignored) {
            }
        }
    }

    /** 把手颜色 = 连接状态（绿=链路就绪/推流中，灰=断开） */
    private void applyTabState() {
        if (tabView == null || tabView.getParent() == null) {
            return;
        }
        tabView.setBackground(tabBg(isConnected() ? 0xCC2E7D32 : 0xCC555555));
    }

    /** 记忆屏内展开位与贴边侧（off-screen 滑出坐标不入 prefs） */
    private void savePanelPrefs() {
        prefs.edit()
                .putInt("dockSide", dockSide)
                .putInt("panelX", savedPanelX)
                .putInt("panelY", savedPanelY)
                .apply();
    }

    private void removeFloatingPanel() {
        if (floatingPanel != null && floatingPanel.getParent() != null) {
            wm.removeView(floatingPanel);
        }
        removeTab();
        panelDetached = false;
        panelState = STATE_NONE;
    }

    private static int clampInt(int v, int min, int max) {
        return v < min ? min : Math.min(v, max);
    }

    private View.OnTouchListener surfaceTouchListener() {
        return (v, e) -> {
            if (consumeDoubleTapWake(e)) {
                return true; // 双击唤醒手势：不注入
            }
            int[] dims = videoDims;
            if (!isConnected() || dims == null || dims[0] == 0) {
                return false;
            }
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            int sw = v.getWidth();
            int sh = v.getHeight();
            try {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        enqueueTouch(buildTouch(e, 0, loc, sw, sh, 0xFFFF));
                        break;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        enqueueTouch(buildTouch(e, e.getActionIndex(), loc, sw, sh, 0xFFFF));
                        break;
                    case MotionEvent.ACTION_MOVE:
                        long now = System.currentTimeMillis();
                        if (now - lastMoveAt > 8) {
                            for (int i = 0; i < e.getPointerCount(); i++) {
                                enqueueTouch(buildTouch(e, i, loc, sw, sh, 0xFFFF));
                            }
                            lastMoveAt = now;
                        }
                        break;
                    case MotionEvent.ACTION_POINTER_UP:
                        enqueueTouch(buildTouch(e, e.getActionIndex(), loc, sw, sh, 0));
                        break;
                    case MotionEvent.ACTION_UP:
                        enqueueTouch(buildTouch(e, 0, loc, sw, sh, 0));
                        break;
                    case MotionEvent.ACTION_CANCEL:
                        for (int i = 0; i < e.getPointerCount(); i++) {
                            enqueueTouch(buildTouch(e, i, loc, sw, sh, 0));
                        }
                        break;
                }
            } catch (Exception ignored) {
            }
            return true;
        };
    }

    /** 防溢出（doc/13 2.5）：面板尺寸/位置变化后 clamp 回屏内（仅展开态；贴边出屏位不可钳） */
    private void clampPanelOnScreen() {
        if (floatingPanel == null || floatingPanel.getParent() == null
                || panelState != STATE_EXPANDED) {
            return;
        }
        int h = getResources().getDisplayMetrics().heightPixels;
        floatingParams.x = clampInt(floatingParams.x, 0, Math.max(screenW - floatingPanel.getWidth(), 0));
        floatingParams.y = clampInt(floatingParams.y, 0, Math.max(h - floatingPanel.getHeight(), 0));
        try {
            wm.updateViewLayout(floatingPanel, floatingParams);
        } catch (Exception ignored) {
        }
    }

    private byte[] buildTouch(MotionEvent e, int i, int[] loc, int sw, int sh, int pressure) {
        int[] dims = videoDims;
        if (dims == null || dims[0] == 0) {
            return null;
        }
        // letterbox 过滤（doc/03）：黑边区指针跳过注入（屏幕坐标未减偏移前的原始值判定）
        float scale = Math.min((float) sw / dims[0], (float) sh / dims[1]);
        int cw = (int) (dims[0] * scale), ch = (int) (dims[1] * scale);
        int ox = (sw - cw) / 2, oy = (sh - ch) / 2;
        float rawX = e.getRawX(i) - loc[0], rawY = e.getRawY(i) - loc[1];
        if (rawX < ox || rawX > ox + cw || rawY < oy || rawY > oy + ch) {
            return null;
        }
        float vx = clampF(rawX, 0, sw - 1);
        float vy = clampF(rawY, 0, sh - 1);
        int action;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                action = Protocol.ACTION_MOVE;
                break;
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                action = Protocol.ACTION_DOWN;
                break;
            default:
                action = Protocol.ACTION_UP;
                break;
        }
        return Protocol.injectTouch(action, e.getPointerId(i),
                (int) (vx / sw * dims[0]), (int) (vy / sh * dims[1]), dims[0], dims[1], pressure);
    }

    private static float clampF(float v, float min, float max) {
        return v < min ? min : Math.min(v, max);
    }

    private void startAcceptLoop() {
        ConnMgr.killAll();
        acceptThread = new Thread(() -> {
            // 自愈守护循环（专家矩阵 4/5）：TPSP 冻结解除或网络波动引发的 SocketException
            // 会导致监听线程静默退出且不重建——这里永不退出，异常后 300ms 自动重建监听
            while (true) {
                try {
                    runAcceptLoop();
                } catch (Throwable t) {
                    Log.e(TAG, "accept 循环异常退出，300ms 后重建", t);
                    Diag.event("float", "accept 循环重建: " + t);
                }
                if (!serviceRunning) {
                    return;
                }
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }, "accept-guard");
        acceptThread.start();
    }

    // ──【4A-1 2026-12-10】音频链（自描述分类 + Q-I 降级隔离，doc/40 §三）──

    private com.hchenpan.carplay.client.audio.OpusAudioPlayer audioPlayer;
    private int pendingAudioCodecId = -1; // 分类 peek 消费的 codec id（移交播放器）

    // ──【4A-4】0xF1 联动（mute+AudioFocus）与语音助手 10% Ducking ──
    private boolean carMicMuted; // 0xF1 车机侧影子：投屏流静音态（主线程 confined）
    private android.media.AudioFocusRequest micFocusRequest; // 0xF1 ACTIVE 抢的临时独占焦点
    private com.hchenpan.carplay.client.audio.MicDuckMonitor micDuckMonitor;

    /**
     * 自描述分类第二连接：server audio=true 时音频 socket 连接即写 4B codec id
     *（'opus'=0x6f707573 或 00000000=捕获失败标记——Streamer.writeAudioHeader/
     * writeDisableStream）；audio=false 时 control 服务端不主动发数 → 1.2s peek
     * 超时 = control。scrcpy 客户端同款技巧，零协议变更（doc/40 §二）。
     */
    private boolean classifyAudio(Socket s) {
        try {
            s.setSoTimeout(1200);
            java.io.InputStream in = s.getInputStream();
            byte[] four = new byte[4];
            int off = 0;
            while (off < 4) {
                int r = in.read(four, off, 4 - off);
                if (r < 0) {
                    return false; // EOF——按 control 处理（后续 meta 超时走会话重建）
                }
                off += r;
            }
            boolean isOpus = four[0] == 'o' && four[1] == 'p' && four[2] == 'u' && four[3] == 's';
            // 【4B-3】RAW PCM（audio_codec=raw）：codec id 0x00726177（首字节 0x00，区别于全零 disable）
            boolean isRaw = four[0] == 0 && four[1] == 'r' && four[2] == 'a' && four[3] == 'w';
            boolean isDisabled = (four[0] | four[1] | four[2] | four[3]) == 0;
            if (isOpus || isRaw || isDisabled) {
                pendingAudioCodecId = ((four[0] & 0xFF) << 24) | ((four[1] & 0xFF) << 16)
                        | ((four[2] & 0xFF) << 8) | (four[3] & 0xFF);
                return true;
            }
            // 极早到达的 control 数据（理论不发生）——按 control 且数据已消费，容忍
            return false;
        } catch (java.net.SocketTimeoutException e) {
            return false; // 1.2s 无数据 = control
        } catch (Exception e) {
            Diag.bp("C-AUDIO.异常", "classifyAudio: " + e + " → 按 control 处理");
            return false;
        }
    }

    private void startAudioPlayer(Socket s) {
        stopAudioPlayer();
        // 【4A-2 Y-1】生产默认 ENFORCE 常驻，DT50 标定阈值 high=120ms / low=80ms（doc/47 §2.3）
        audioPlayer = new com.hchenpan.carplay.client.audio.OpusAudioPlayer(s, pendingAudioCodecId,
                com.hchenpan.carplay.client.audio.OpusAudioPlayer.DEFAULT_HIGH_MS,
                com.hchenpan.carplay.client.audio.OpusAudioPlayer.DEFAULT_LOW_MS, true);
        pendingAudioCodecId = -1;
        audioPlayer.start();
    }

    private void stopAudioPlayer() {
        com.hchenpan.carplay.client.audio.OpusAudioPlayer ap = audioPlayer;
        audioPlayer = null;
        if (ap != null) {
            ap.stopPlayer();
        }
    }

    /** 单轮 accept 循环（由守护线程调用，异常抛回守护层重建） */
    private void runAcceptLoop() {
        {
            ServerSocket ss;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(DATA_PORT), 8);
            } catch (Exception e) {
                Log.e(TAG, "bind 失败", e);
                notifyStatus("bind 失败: " + e.getMessage(), false);
                return;
            }
            ConnMgr.setServerSocket(ss);
            notifyStatus("27183 监听就绪", false);
            try {
                while (serviceRunning) {
                    Socket video = null;
                    Socket control = null;
                    String bpStage = "等待video";
                    try {
                        video = ss.accept();
                        bpStage = "等待control（6s 窗口）";
                        Diag.bp("C-STREAM.accept视频", video.getRemoteSocketAddress() + "（累计 #" + ++bpAcceptSeq + "）");
                        Diag.event("float", "accept: video 连接到达 " + video.getRemoteSocketAddress());
                        video.setTcpNoDelay(true);
                        video.setKeepAlive(true); // 半开连接兜底探测（默认 2h idle，配合贴边 5s 心跳写探针）
                        // 15s 流头等待（2026-12-06 F9，原 30s）：server 侧 MediaCodec 冷启动可超
                        // 10s 需留余量；但连接级黑洞（doc/17 Q-F）场景每轮浪费=本窗口，
                        // 30s×7 轮=首渲染延迟 4 分钟，15s 平衡冷启动与黑洞快速判死。
                        // 流头 magic 校验在 VideoParser.readStreamMeta（已有）。
                        video.setSoTimeout(6_000); // T12d（专家确认 6s 安全）：编码器冷启动实测 <1.5s
                        ConnMgr.setVideoSocket(video);
                        // 【4A-1】自描述分类第二连接（audio=true 时=音频，false 时=control）
                        Socket second = ss.accept();
                        second.setTcpNoDelay(true);
                        second.setKeepAlive(true);
                        bpStage = "分类第二连接（1.2s peek）";
                        Diag.bp("C-STREAM.accept第二连接", second.getRemoteSocketAddress()
                                + "（#" + ++bpAcceptSeq + "）");
                        boolean audioHit = classifyAudio(second);
                        if (audioHit) {
                            Diag.bp("C-AUDIO.分类", "第二连接=音频 → 启动 OpusAudioPlayer（control 移交第三条）");
                            startAudioPlayer(second);
                            control = ss.accept();
                            Diag.bp("C-STREAM.accept控制", String.valueOf(control.getRemoteSocketAddress())
                                    + "（audio 会话第三条）");
                            Diag.event("float", "accept: control 连接到达（audio 会话第三条）");
                        } else {
                            Diag.bp("C-STREAM.accept控制", second.getRemoteSocketAddress()
                                    + "（peek 超时=control，audio=false）");
                            Diag.event("float", "accept: control 连接到达（第二条，audio=false）");
                            control = second;
                        }
                        bpStage = "readStreamMeta";
                        control.setTcpNoDelay(true);
                        control.setKeepAlive(true);
                        ConnMgr.setControlSocket(control);
                        controlOut = control.getOutputStream(); // ★ 出站通道（缺此行 = 触控/信令黑洞）
                        VideoParser parser = new VideoParser(video.getInputStream());
                        parser.readStreamMeta();
                        // R4（2026-12-06）：decode 期 SoTimeout=5s——server 端 500ms 心跳
                        // （scrcpy Streamer.startHeartbeat，12B 空包头）使活连接永不满超时，
                        // 静默 5s = 连接死亡实锤（FIN 黑洞网络 Q-D 下唯一可靠信号）→
                        // 立即重建会话回 accept。原 60s+暂停/息屏豁免（F7/F7b）已随心跳废弃。
                        video.setSoTimeout(5_000);
                        videoDims = new int[]{parser.videoW, parser.videoH};
                        autoBlackoutSent = false; // 新连接：自动息屏待首帧重新触发
                        notifyStatus("连接建立 " + parser.videoW + "x" + parser.videoH, true);
                        Diag.event("float", "视频连接建立 " + parser.videoW + "x" + parser.videoH);
                        Diag.bp("C-STREAM.流头", parser.videoW + "x" + parser.videoH
                                + "（流头+解码器配置送达，视频面就绪）");
                        bpStage = "decodeLoop";
                        // 悬浮窗面板按视频比例 letterbox（触控映射更准）
                        if (floatingSurfaceView instanceof AspectRatioSurfaceView) {
                            ((AspectRatioSurfaceView) floatingSurfaceView)
                                    .setRatio((double) parser.videoW / parser.videoH);
                        }
                        for (int i = 0; i < 100 && (currentSurface == null || !currentSurface.isValid()); i++) {
                            Thread.sleep(50);
                        }
                        startControlReader(control.getInputStream());
                        ensureOutboundSender();
                        restoreMicStateOnSessionBoundary("新会话建立"); // 【4A-4】断链兜底（Q-J）
                        // 【4B-2 红线 3】重拉息屏影子对齐（D1 经验复用）：物理息屏在 SurfaceFlinger 层
                        // 跨 app_process 持久（4B-1 实测），而新 server 进程内状态未知——若车机影子
                        // =息屏则补发 type=10 OFF 重申（幂等对齐，防"推流已恢复但息屏状态漂移"）；
                        // 影子=亮屏（用户已唤醒）则无需动作。
                        if (!hostScreenOn) {
                            enqueuePacket(Protocol.setDisplayPower(false));
                            Diag.bp("H-CAM.息屏对齐", "新会话建立 + 影子=息屏 → 重申 type=10 OFF（红线 3）");
                        }
                        decodeLoop(parser, currentSurface);
                        closeQuietly(video);
                        closeQuietly(control);
                        controlOut = null;
                        stopAudioPlayer(); // 【4A-1】会话收尾连音频链
                        restoreMicStateOnSessionBoundary("会话收尾"); // 【4A-4】断链兜底（Q-J）
                        outbound.clear(); // 丢弃旧连接残留包（防重连瞬间幽灵点击）
                        notifyStatus("连接断开，等待重连", false);
                    } catch (Exception e) {
                        Log.e(TAG, "accept 循环异常（重收）", e);
                        Diag.bp("C-STREAM.accept异常", bpStage + " | " + e.getClass().getSimpleName()
                                + ": " + e.getMessage()); // 蓝图埋点：卡死在哪一段（video前/control前/meta/decode）
                        Diag.event("float", "accept 异常: " + e.getClass().getSimpleName()
                                + ": " + e.getMessage()); // 异常栈落 diag（2026-12-04 用户埋点要求）
                        closeQuietly(video);
                        closeQuietly(control);
                        controlOut = null;
                        stopAudioPlayer(); // 【4A-1】异常收尾连音频链
                        restoreMicStateOnSessionBoundary("会话异常收尾"); // 【4A-4】断链兜底（Q-J）
                        outbound.clear();
                        if (!serviceRunning) {
                            return;
                        }
                        notifyStatus("连接异常，重收中…", false);
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException ignored) {
                            return;
                        }
                    }
                }
            } catch (Exception e) {
                Log.i(TAG, "accept-loop 轮次退出");
            }
        }
        // 连接断开后清残留状态
        controlOut = null;
    }

    private void decodeLoop(VideoParser parser, Surface surface) {
        if (surface == null || !surface.isValid()) {
            clog("surface 未就绪，跳过解码");
            return;
        }
        MediaCodec c = null;
        try {
            List<byte[]> csd = new ArrayList<>();
            while (csd.size() < 2) {
                VideoParser.Frame f = parser.readFrame();
                if (f.isConfig) {
                    csd.addAll(parser.splitConfig(f.payload));
                }
            }
            boolean[] llFlag = {true};
            boolean session = true;
            while (session && serviceRunning) {
                // ── 解码会话：configure（含 LL 降级/表面重试）→ 解码 → 参数集变化则重建 ──
                int retries = 0;
                Surface configured = null;
                while (true) {
                    try {
                        Surface s = currentSurface;
                        if (s == null || !s.isValid()) {
                            throw new IllegalStateException("surface 已失效");
                        }
                        c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                        codecCreateCount++;
                        clog("解码器创建 #" + codecCreateCount + "（LL=" + llFlag[0] + "）");
                        if (TRACE) {
                            clog("[TRACE] csd=" + csd.size() + "段 surface=" + (s != null && s.isValid()));
                        }
                        c.configure(makeFormat(parser, csd, llFlag[0]), s, null, 0);
                        configured = s;
                        break;
                    } catch (Exception fail) {
                        if (c != null) {
                            try {
                                c.release();
                            } catch (Exception ignored) {
                            }
                            c = null;
                        }
                        if (llFlag[0]) {
                            llFlag[0] = false;
                            lowLatencyActive = false;
                            clog("KEY_LOW_LATENCY 不支持，降级常规延迟");
                            continue;
                        }
                        if (++retries > 10) {
                            throw fail;
                        }
                        Thread.sleep(200);
                    }
                }
                lowLatencyActive = llFlag[0];
                c.start();
                codec = c;
                lastRenderTarget = configured; // configure 实际使用的面（期间 currentSurface 可能已漂移）
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean reconfigure = false;
                long lastFrameTs = 0; // 【doc/28 审计】最后收帧时刻——R4 判死时算静默时长
                // 【4B-2 视频延迟预算门】到达时戳 FIFO（与解码输出 1:1 配对）+ 每会话独立门
                java.util.ArrayDeque<Long> pendingArrivals = new java.util.ArrayDeque<>();
                videoGate = new com.hchenpan.carplay.common.video.VideoLatencyGate(videoLatencyBudgetMs);
                long lastGateStatsTs = 0;
                while (codec == c && serviceRunning && !reconfigure) {
                    if (clearLatencyQueueRequested) {
                        // 【doc/55 V1】平移失步根治：setOutputSurface 切换瞬间在途帧可能被
                        // 底层丢弃 → FIFO 与输出错位（队列不增长，深度>64 守卫永不触发，
                        // 只能等 10s 荒谬年龄清队）→ 切换时主动清空，消除整类风险
                        clearLatencyQueueRequested = false;
                        pendingArrivals.clear();
                        Diag.bp("H-CAM.切换清队", "渲染 Surface 切换 → 主动清空 pendingArrivals");
                    }
                    syncRenderTarget(c);
                    VideoParser.Frame f;
                    try {
                        f = parser.readFrame();
                        lastFrameTs = System.currentTimeMillis(); // 【doc/28 审计】静默起点锚点
                    } catch (java.net.SocketTimeoutException te) {
                        // R4（2026-12-06）：server 500ms 心跳使活连接永不满超时——
                        // SoTimeout 5s 触发 = 连接死亡实锤（FIN 黑洞网络下唯一可靠信号，
                        // Q-D）→ 重建会话回 accept。原 F7/F7b 的暂停/息屏豁免随之撤销
                        //（心跳在暂停/息屏期间持续流动，静默只可能来自死亡）。
                        // 【doc/28 审计 2026-12-08】补静默起点——"从何时开始无数据"此前不可知，
                        // 无法区分"瞬时断流 5s"与"早就断了 60s 才判死"（重建风暴归因）
                        long silentMs = lastFrameTs <= 0 ? -1
                                : System.currentTimeMillis() - lastFrameTs;
                        Diag.bp("R8-DT50-20.判死", "27183 通道 5s 无帧（含空包头）→ 关会话回 accept"
                                + "（FIN 黑洞下唯一可靠判据）静默时长=" + silentMs + "ms"
                                + "（最后收帧=" + (lastFrameTs <= 0 ? "从未" : String.format("%tT", lastFrameTs)) + "）");
                        Diag.event("float", "decode 5s 无数据（心跳断流）→ 判死重建会话（R4）静默=" + silentMs + "ms");
                        throw te;
                    }
                    if (f.isConfig) {
                        // 流中参数集（旋转/编码器重启重发 SPS/PPM）：MTK 解码器对运行中
                        // CODEC_CONFIG 热更新支持差（实测花屏卡住）→ 整机重配置，流不断
                        List<byte[]> newCsd = parser.splitConfig(f.payload);
                        if (newCsd.size() >= 2) {
                            clog("收到新参数集（旋转/编码器重启）→ 重建解码器");
                            csd = newCsd;
                            reconfigure = true;
                        }
                        continue;
                    }
                    long arrivedAt = android.os.SystemClock.elapsedRealtime(); // 【4B-2】到达时戳
                    // 延迟门统计采样（5s 一行，回填 doc/51）
                    if (arrivedAt - lastGateStatsTs >= 5000) {
                        lastGateStatsTs = arrivedAt;
                        Diag.bp("H-CAM.延迟门", "budget=" + videoGate.getBudgetMs() + "ms"
                                + " dropped=" + videoGate.getDroppedCount()
                                + " lastAge=" + videoGate.getLastAgeMs() + "ms"
                                + " maxAge=" + videoGate.getMaxAgeMs() + "ms");
                    }
                    int inIdx = c.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer bb = c.getInputBuffer(inIdx);
                        if (bb != null) {
                            bb.clear();
                            bb.put(f.payload);
                            c.queueInputBuffer(inIdx, 0, f.payload.length, System.nanoTime() / 1000, 0);
                            // 配对失步护栏：setOutputSurface（全屏↔悬浮切换）可能内部丢弃在途
                            // 输出缓冲 → FIFO 只进不出膨胀 → 新帧配旧戳 → 门全量误丢（2026-12-11
                            // 实证 maxAge=30.6s/262 帧误丢）。超过管线合理深度即清队自愈。
                            if (pendingArrivals.size() > 64) {
                                pendingArrivals.clear();
                                Diag.bp("H-CAM.延迟门失步", "FIFO 深度超限 → 清队自愈（疑似 setOutputSurface 丢在途输出）");
                            }
                            pendingArrivals.addLast(arrivedAt); // 与解码输出 1:1 配对
                        }
                    }
                    int outIdx = c.dequeueOutputBuffer(info, 10_000);
                    // 【4B-2 渲染最新帧】MTK 解码器无 KEY_LOW_LATENCY 时内部管线可达 10-20 帧——
                    // 排干已就绪输出只渲染最新一帧（旧帧 release(false) 保 P 链完整），稳态延迟降一个量级
                    Long frameArrival = outIdx >= 0 ? pendingArrivals.poll() : null;
                    if (outIdx >= 0) {
                        try {
                            while (true) {
                                int next = c.dequeueOutputBuffer(info, 0);
                                if (next == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    c.releaseOutputBuffer(outIdx, false); // 被格式切换取代
                                    outIdx = next;
                                    break;
                                }
                                if (next < 0) {
                                    break; // 暂无更多就绪输出
                                }
                                c.releaseOutputBuffer(outIdx, false); // 被更新帧取代：旧帧不渲染
                                outIdx = next;
                                frameArrival = pendingArrivals.poll();
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // 被控端内容旋转（doc/13 2.5 场景1）：分辨率翻转 → 刷新触控映射/面板比例/防溢出
                        try {
                            MediaFormat of = c.getOutputFormat();
                            int nw = of.getInteger(MediaFormat.KEY_WIDTH);
                            int nh = of.getInteger(MediaFormat.KEY_HEIGHT);
                            int[] d = videoDims;
                            if (nw > 0 && nh > 0 && (d == null || d[0] != nw || d[1] != nh)) {
                                videoDims = new int[]{nw, nh};
                                if (floatingSurfaceView instanceof AspectRatioSurfaceView) {
                                    ((AspectRatioSurfaceView) floatingSurfaceView)
                                            .setRatio((double) nw / nh);
                                }
                                mainHandler.postDelayed(this::clampPanelOnScreen, 80);
                                notifyStatus("视频方向变化 " + nw + "x" + nh, true);
                            }
                        } catch (Exception ignored) {
                        }
                    } else if (outIdx >= 0) {
                        if (!syncRenderTarget(c)) {
                            // 无有效渲染面（面板隐藏且无全屏 Activity）：解码继续不渲染，连接保温
                            c.releaseOutputBuffer(outIdx, false);
                            continue;
                        }
                        // 【4B-2 视频延迟预算门】到达→渲染年龄超预算：解码不渲染（P 链完整），延迟自封顶
                        if (videoGate != null && frameArrival != null) {
                            long age = android.os.SystemClock.elapsedRealtime() - frameArrival;
                            if (age > 10_000) {
                                // 失步证据：年龄荒谬（>10s）= 旧戳残留 → 清队并按新帧渲染
                                pendingArrivals.clear();
                                Diag.bp("H-CAM.延迟门失步", "age=" + age + "ms 荒谬 → 清队自愈");
                            } else if (!videoGate.shouldRenderByAge(age)) {
                                c.releaseOutputBuffer(outIdx, false);
                                continue;
                            }
                        }
                        try {
                            c.releaseOutputBuffer(outIdx, true);
                            onFrameRenderedAfterResume(); // 【4B-2/B-2】恢复后首帧精确时戳（CAS 恰一次）
                            // 自动息屏（doc/08）：连接后首帧渲染完成即触发（每条连接一次，开关见"自息"）
                            if (autoBlackout && !autoBlackoutSent) {
                                autoBlackoutSent = true;
                                sendPowerInternal(false);
                                notifyStatus("自动息屏已触发", true);
                            }
                        } catch (Exception re) {
                            // 渲染失败：回落面板或暂停渲染，不断连接
                            if (!syncRenderTarget(c)) {
                                try { c.releaseOutputBuffer(outIdx, false); } catch (Exception ignored) {}
                            } else {
                                try {
                                    c.releaseOutputBuffer(outIdx, true);
                                    onFrameRenderedAfterResume(); // 回落重渲染路径同计首帧
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                }
                // 解码会话结束（参数集重建 / 退出）：释放当前解码器
                try {
                    c.stop();
                } catch (Exception ignored) {
                }
                try {
                    c.release();
                } catch (Exception ignored) {
                }
                if (codec == c) {
                    codec = null;
                }
                c = null;
                if (!reconfigure || !serviceRunning) {
                    session = false; // 非重配置退出（连接断开/服务停止）→ 外层收尾
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "decodeLoop 异常", e);
            Diag.event("float", "decodeLoop 异常: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage()); // P18（2026-12-06）：解码死亡原因落 diag（此前只进 logcat）
        } finally {
            if (c != null) {
                try {
                    c.stop();
                } catch (Exception ignored) {
                }
                try {
                    c.release();
                } catch (Exception ignored) {
                }
                if (codec == c) {
                    codec = null;
                }
            }
        }
    }

    private MediaFormat makeFormat(VideoParser parser, List<byte[]> csd, boolean lowLatency) {
        MediaFormat fmt = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, parser.videoW, parser.videoH);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024); // 横屏 1280 宽关键帧可能超 512KB
        if (lowLatency) {
            fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd.get(0)));
        fmt.setByteBuffer("csd-1", ByteBuffer.wrap(csd.get(1)));
        return fmt;
    }

    private void ensureOutboundSender() {
        synchronized (FloatService.class) {
            if (outboundSender != null && outboundSender.isAlive()) {
                return;
            }
            outboundSender = new Thread(() -> {
                while (true) {
                    try {
                        byte[] pkt = outbound.take(); // static 队列：跨服务实例复用
                        if (TRACE && pkt.length > 0 && (pkt[0] & 0xFF) != Protocol.TYPE_INJECT_TOUCH) {
                            clog("[TRACE] TX type=0x" + Integer.toHexString(pkt[0] & 0xFF)
                                    + " len=" + pkt.length + " 队列深=" + outbound.size());
                        }
                        FloatService i = sInstance;   // 始终写当前实例的通道
                        OutputStream out = i == null ? null : i.controlOut;
                        if (out == null) {
                            continue; // 未连接：丢包保活
                        }
                        out.write(pkt);
                        out.flush();
                    } catch (Exception e) {
                        Log.e(TAG, "outbound write", e);
                    }
                }
            }, "outbound-sender");
            outboundSender.setDaemon(true);
            outboundSender.start();
        }
    }

    private void enqueuePacket(byte[] pkt) {
        if (outbound.size() > 256) {
            outbound.poll();
        }
        outbound.offer(pkt);
    }

    // ──【4A-4】0xF1 双重动作（专家红线三）与断链兜底恢复（Q-J）──

    /**
     * 0xF1 ACTIVE/RELEASED 处理（主线程）：投屏流硬件静音（setMuted，PCM 流与水位线照常推进，
     * 恢复零堆积）+ AudioFocus GAIN_TRANSIENT 临时独占（车机本地音乐系统级自动暂停/无缝恢复）。
     */
    private void handleHostMicState(boolean active) {
        if (active == carMicMuted) {
            Diag.bp("H-MIC.重复忽略", "state=" + (active ? "ACTIVE" : "RELEASED") + "（影子已一致）");
            return;
        }
        carMicMuted = active;
        if (audioPlayer != null) {
            audioPlayer.setMuted(active);
        }
        android.media.AudioManager am = (android.media.AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return;
        }
        if (active) {
            if (micFocusRequest == null) {
                micFocusRequest = new android.media.AudioFocusRequest.Builder(
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setOnAudioFocusChangeListener(focus ->
                                Diag.bp("H-MIC.焦点变化", "focusChange=" + focus))
                        .build();
            }
            int r = am.requestAudioFocus(micFocusRequest);
            Diag.bp("H-MIC.静音+抢焦点", "0xF1 ACTIVE → setMuted(true)+requestAudioFocus=" + r
                    + "（车机音乐秒停；<30ms 目标，漏声不进手机麦）");
        } else {
            if (micFocusRequest != null) {
                am.abandonAudioFocusRequest(micFocusRequest);
                Diag.bp("H-MIC.恢复+放焦点", "0xF1 RELEASED → setMuted(false)+abandonAudioFocus"
                        + "（车机音乐无缝恢复，时机误差<1s）");
            }
        }
    }

    /**
     * 断链/重建兜底（Q-J）：会话建立与拆除锚点强制回未静音态 + 释放焦点——防断链后车机
     * 永远静音。静音自愈有缺口：新会话 audio=false 时无新播放器实例（muted 语义随旧实例
     * 消失但影子仍 true），故显式复位影子 + 焦点双保险。
     */
    private void restoreMicStateOnSessionBoundary(String where) {
        if (carMicMuted || micFocusRequest != null) {
            android.media.AudioManager am =
                    (android.media.AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null && micFocusRequest != null) {
                am.abandonAudioFocusRequest(micFocusRequest);
            }
            if (audioPlayer != null) {
                audioPlayer.setMuted(false);
            }
            Diag.bp("H-MIC.兜底恢复", where + " → unmute+abandonAudioFocus（断链防永久静音）");
        }
        carMicMuted = false;
    }

    private void startControlReader(InputStream in) {
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    int type = in.read();
                    if (type < 0) {
                        return;
                    }
                    if (TRACE) {
                        clog("[TRACE] RX control type=0x" + Integer.toHexString(type));
                    }
                    switch (type) {
                        case 0xF2: {
                            int result = in.read();
                            if (result == 0) {
                                hostScreenOn = false;
                            } else if (result == 1) {
                                hostScreenOn = true;
                            } // FAIL(result=2) 保留乐观值
                            notifyStatus("0xF2 回报: " + (result == 0 ? "息屏 OK" : result == 1 ? "亮屏 OK" : "FAIL"), true);
                            break;
                        }
                        case 0xF1: { // 【4A-4】[0xF1][state 1B]：手机录音激活/释放（wire 同 common Protocol.TYPE_MIC_STATE）
                            // 必须先于 server 首发 0xF1 上线：default 分支会杀整个 control-reader
                            // 线程（0xF2 回报/剪贴板全失联），此处为预存陷阱的堵点
                            int state = in.read();
                            final boolean active = state == 1;
                            Diag.bp("H-MIC.收到0xF1", "state=" + (active ? "ACTIVE(1)" : "RELEASED(0)")
                                    + "（reader 线程→主线程处理）");
                            mainHandler.post(() -> handleHostMicState(active));
                            break;
                        }
                        case 0: { // TYPE_CLIPBOARD: [4B 大端长度][UTF-8 文本]——手机剪贴板同步至车机
                            byte[] l = readFully(in, 4);
                            int len = ((l[0] & 0xFF) << 24) | ((l[1] & 0xFF) << 16)
                                    | ((l[2] & 0xFF) << 8) | (l[3] & 0xFF);
                            // 【doc/28-范例3 O2 2026-12-08】原实现读完即丢（手机剪贴板无法到达车机）。
                            // 限制 256KB 防 OOM；lastSyncedFromHostClip 防回环（当前车机无剪贴板
                            // 监听回传，此防环为前瞻性保护）
                            if (len <= 0 || len > 262144) {
                                Diag.bp("CLIP.拒绝", "异常长度 len=" + len + "（防 OOM 丢弃）");
                                break;
                            }
                            byte[] payload = readFully(in, len);
                            final String clipText = new String(payload, java.nio.charset.StandardCharsets.UTF_8);
                            if (!clipText.equals(lastSyncedFromHostClip)) {
                                lastSyncedFromHostClip = clipText;
                                mainHandler.post(() -> {
                                    try {
                                        android.content.ClipboardManager cm =
                                                (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                                        if (cm != null) {
                                            cm.setPrimaryClip(android.content.ClipData.newPlainText("CarCastSync", clipText));
                                            Diag.bp("CLIP.同步", "手机剪贴板 → 车机 len=" + clipText.length()
                                                    + "（已写入系统剪贴板）");
                                        } else {
                                            Diag.bp("CLIP.同步", "ClipboardManager null → 未写入");
                                        }
                                    } catch (Exception e) {
                                        Diag.bp("CLIP.同步", "写入异常: " + e);
                                    }
                                });
                            } else {
                                Diag.bp("CLIP.同步", "内容未变化（防回环命中）len=" + len);
                            }
                            break;
                        }
                        case 1: {
                            readFully(in, 8);
                            break;
                        }
                        case 2: {
                            readFully(in, 2);
                            byte[] l = readFully(in, 2);
                            readFully(in, ((l[0] & 0xFF) << 8) | (l[1] & 0xFF));
                            break;
                        }
                        default:
                            return;
                    }
                }
            } catch (IOException ignored) {
            }
        }, "control-reader");
        t.setDaemon(true);
        t.start();
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) {
                throw new IOException("EOF");
            }
            off += r;
        }
        return b;
    }

    /** 前台服务化（S3/MTK：后台服务被系统停 → 27183 监听线程死亡实证 → FGS 常驻） */
    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "投屏服务",
                NotificationManager.IMPORTANCE_LOW));
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("投屏服务运行中")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true).build();
        startForeground(NOTIF_ID, notif);
    }

    /** 车机剪贴板写入（剪贴板 WRITE 不受 Android 10+ 后台限制，READ 才受限） */
    private void setCarClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("mirror", text));
                FloatService.plog("剪贴板已同步到车机（" + text.length() + " 字符）");
            }
        } catch (Exception e) {
            FloatService.plog("剪贴板写入失败: " + e);
        }
    }

    private void startLogServer() {
        Thread t = new Thread(() -> {
            try (ServerSocket ss = new ServerSocket(27185, 4,
                    java.net.InetAddress.getByName("0.0.0.0"))) {
                logServerSocket = ss;
                while (serviceRunning) {
                    Socket s = ss.accept();
                    s.setTcpNoDelay(true);
                    try {
                        logOut = s.getOutputStream();
                        logOut.write("[FloatService log ready]\n".getBytes());
                        logOut.flush();
                    } catch (Exception e) {
                        continue; // 客户端瞬间断开不得拖垮 accept 线程
                    }
                    // PC 命令通道：CMD:<命令> 行 = 模拟 APP 按钮事件（联调基建，交付时移除）
                    final Socket cs = s;
                    Thread reader = new Thread(() -> {
                        try (java.io.BufferedReader br = new java.io.BufferedReader(
                                new java.io.InputStreamReader(cs.getInputStream(),
                                        java.nio.charset.StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                if (line.startsWith("CMD:")) {
                                    Log.i(TAG, "CMD 接收: " + line);
                                    handlePcCommand(line.substring(4).trim());
                                }
                            }
                        } catch (Exception ignored) {
                        }
                    }, "pc-cmd-reader");
                    reader.setDaemon(true);
                    reader.start();
                }
            } catch (Exception e) {
                if (serviceRunning) {
                    Log.e(TAG, "log server", e);
                }
            }
        }, "client-log");
        t.setDaemon(true);
        t.start();
    }

    /** PC 端按钮事件模拟（与面板按钮同代码路径，打点一致） */
    private void handlePcCommand(String cmd) {
        clog("[TRACE] PC 命令: " + cmd);
        mainHandler.post(() -> {
            // ──【4A-2 水位线调试钩子】前缀命令（doc/47 §2.3：wm=observe|enforce / wm=<lowMs>:<highMs> / wm? / audiostall=<ms>）──
            if (cmd.startsWith("wm=")) {
                String arg = cmd.substring(3).trim();
                if ("observe".equalsIgnoreCase(arg)) {
                    if (audioPlayer != null) {
                        audioPlayer.setEnforceMode(false);
                    }
                } else if ("enforce".equalsIgnoreCase(arg)) {
                    if (audioPlayer != null) {
                        audioPlayer.setEnforceMode(true);
                    }
                } else if (arg.contains(":")) {
                    try {
                        String[] parts = arg.split(":");
                        int lowMs = Integer.parseInt(parts[0].trim());
                        int highMs = Integer.parseInt(parts[1].trim());
                        if (audioPlayer != null) {
                            audioPlayer.updateThresholds(highMs, lowMs);
                        }
                    } catch (Exception e) {
                        Diag.bp("C-AUDIO.阈值更新", "解析失败: " + cmd + " (" + e + ")");
                    }
                }
                return;
            }
            if ("wm?".equals(cmd)) {
                String snap = (audioPlayer != null)
                        ? audioPlayer.queryWatermarkSnapshot() : "player=null";
                Diag.bp("C-AUDIO.快照", snap);
                return;
            }
            if (cmd.startsWith("audiostall=")) {
                try {
                    long stallMs = Long.parseLong(cmd.substring("audiostall=".length()).trim());
                    if (audioPlayer != null) {
                        audioPlayer.injectStallMs(stallMs);
                        Diag.bp("C-AUDIO.注入停顿", "CMD 受理 stall=" + stallMs + "ms");
                    }
                } catch (Exception e) {
                    Diag.bp("C-AUDIO.注入停顿", "解析失败: " + cmd + " (" + e + ")");
                }
                return;
            }
            // ──【4B-2 视频延迟预算门】vl=<ms> 在线调参 / vl? 快照（doc/51 防积压丢帧）──
            if (cmd.startsWith("vl=")) {
                try {
                    int budgetMs = Integer.parseInt(cmd.substring(3).trim());
                    videoLatencyBudgetMs = budgetMs;
                    if (videoGate != null) {
                        videoGate.setBudgetMs(budgetMs);
                    }
                    Diag.bp("H-CAM.延迟门调参", "budget=" + budgetMs + "ms");
                } catch (Exception e) {
                    Diag.bp("H-CAM.延迟门调参", "解析失败: " + cmd + " (" + e + ")");
                }
                return;
            }
            if ("vl?".equals(cmd)) {
                com.hchenpan.carplay.common.video.VideoLatencyGate g = videoGate;
                Diag.bp("H-CAM.延迟门快照", g == null ? "gate=null（无活动解码会话）"
                        : "budget=" + g.getBudgetMs() + "ms dropped=" + g.getDroppedCount()
                        + " lastAge=" + g.getLastAgeMs() + "ms maxAge=" + g.getMaxAgeMs() + "ms");
                return;
            }
            // ──【doc/56 专家核准指令 1】jump=off|on 跳板灰度开关（默认 off=纯直连）──
            if (cmd.startsWith("jump=")) {
                String v = cmd.substring("jump=".length()).trim();
                boolean enableJump = "on".equals(v);
                CarLinkService.setJumpDisabledPersistent(this, !enableJump);
                Diag.bp("CAR.JUMP.开关", "CMD jump=" + v + " → jumpDisabled=" + (!enableJump));
                return;
            }
            // ──【4B-0 诊断】tab=程序化触发把手点击处理（与物理点击同一 handler，闪退/无效分流定位）──
            if ("tab".equals(cmd)) {
                Diag.bp("H-CAM.诊断触发", "CMD:tab → togglePanelVisibility()（模拟把手点击）");
                togglePanelVisibility();
                return;
            }
            // ──【方案B 对照实验 2026-12-10】goWatchdog 整轮暂停开关（丢包源定性，专家拍板）──
            if (cmd.startsWith("recycle=")) {
                CarLinkService.setGoWatchdogSuspended(cmd.endsWith("off"));
                return;
            }
            switch (cmd) {
                case "dock":
                    doDock(nearestSide());
                    break;
                case "expand":
                    doExpand();
                    break;
                case "screen_off":
                    sendPowerInternal(false);
                    clog("PC: 息屏");
                    break;
                case "screen_on":
                    trySendScreenOn("cmd-screen-on"); // 【4B-2 规则 B】亮屏序列+防连击
                    clog("PC: 亮屏");
                    break;
                case "audiodrop":
                    // 【4A-1 调试钩子】强制断音频链——Q-I 降级隔离验证（视频画面必须不断）
                    Diag.bp("C-AUDIO.调试断链", "PC 命令 audiodrop → 关闭音频 socket");
                    stopAudioPlayer();
                    break;
                case "auto_on":
                    if (!autoBlackout) {
                        toggleAutoBlackout();
                    }
                    break;
                case "auto_off":
                    if (autoBlackout) {
                        toggleAutoBlackout();
                    }
                    break;
                case "key_back":
                    tapKey(Protocol.KEYCODE_BACK);
                    break;
                case "key_home":
                    tapKey(Protocol.KEYCODE_HOME);
                    break;
                case "notify":
                    enqueuePacket(Protocol.expandNotificationPanel());
                    break;
                case "diag":
                    Diag.netSnapshot(getApplicationContext());
                    Diag.dump();
                    break;
                case "go":
                    startForegroundService(new Intent(this, CarLinkService.class));
                    break;
                case "stopgo":
                    stopService(new Intent(this, CarLinkService.class));
                    break;
                default:
                    clog("未知 PC 命令: " + cmd);
            }
        });
    }

    private void clog(String s) {
        Diag.event("log", s); // 全量落 diag.log（2026-12-04 用户要求：日志输出到设备文件）
        Log.i(TAG, s);
        OutputStream o = logOut;
        if (o != null) {
            try {
                o.write((s + "\n").getBytes());
                o.flush();
            } catch (Exception ignored) {
            }
        }
    }

    /** clog + HUD 状态广播（connected 指示连接建立与否；回调已切主线程） */
    private void notifyStatus(String s, boolean connected) {
        clog(s);
        if (!connected) {
            videoPausedByDock = false; // 连接已断：暂停标记失效（新连接默认未暂停）
        }
        StatusListener l = sStatusListener;
        if (l != null) {
            mainHandler.post(() -> l.onStatus(s, connected));
        }
        mainHandler.post(this::applyTabState); // 把手颜色随连接状态
    }

    private static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }
}
