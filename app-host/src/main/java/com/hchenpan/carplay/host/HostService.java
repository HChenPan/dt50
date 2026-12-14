package com.hchenpan.carplay.host;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.Network;
import android.os.Handler;
import android.os.IBinder;

import com.hchenpan.carplay.host.adb.AdbKeyManager;
import com.hchenpan.carplay.host.audio.DualTrackScoManager;
import com.hchenpan.carplay.host.adb.FastLoopbackScanner;
import com.hchenpan.carplay.host.adb.ProcTcpReader;
import com.hchenpan.carplay.host.adb.RawMdnsProbe;
import com.hchenpan.carplay.host.adb.AdbPortHunter;
import com.hchenpan.carplay.host.adb.LocalAdbClient;
import com.hchenpan.carplay.host.adb.LogServer;
import com.hchenpan.carplay.host.adb.MdnsAdbDiscovery;
import com.hchenpan.carplay.host.adb.Diag;
import java.util.List;
import com.hchenpan.carplay.host.adb.LocalAdbPortScanner;
import com.hchenpan.carplay.host.adb.NetUtil;
import com.hchenpan.carplay.host.adb.SysProps;
import com.hchenpan.carplay.common.Protocol;
import android.net.wifi.WifiManager;

import com.hchenpan.carplay.host.ble.LocalP2pRelay;
import com.hchenpan.carplay.host.ble.PhoneBleClient;
import com.hchenpan.carplay.host.fsm.HostStateMachine;
import com.hchenpan.carplay.host.fsm.HotspotOffloadHelper;
import com.hchenpan.carplay.host.fsm.NativeP2pConnector;
import com.hchenpan.carplay.host.fsm.P2pGroupCleaner;
import com.hchenpan.carplay.host.fsm.ShellWifiConnector;

import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.p2p.WifiP2pManager;

import java.util.concurrent.TimeUnit;
import com.hchenpan.carplay.host.fsm.P2pBroadcastMirror;
import com.hchenpan.carplay.host.ble.PhoneP2pClient;
import com.hchenpan.carplay.host.server.ServerLauncher;

import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 被控端前台服务（doc/15 步骤 1，已批方案）：
 *  - 前台服务（DATA_SYNC）+ START_STICKY：进程被杀自动重启，投屏连接不随 UI 死亡
 *  - 单点持有 adbClient/launcher/自动模式监控循环（MainActivity 变纯 UI 壳，单一所有者）
 *  - onCreate 即自动模式（读 prefs）——上电/杀进程重启后自动恢复投屏
 *  - PC hub 命令通道（27184 CMD:）在本服务接线，与端上按钮同代码路径
 *  - ⚠ onDestroy 不关流：显式停止走 stop()（关流即停 + pkill 兜底）；系统回收靠 START_STICKY 重启恢复
 */
public class HostService extends Service {

    private static final String TAG = "HostService";
    private static final String CHANNEL_ID = "host_mirror";
    private static final int NOTIF_ID = 1;
    private static final String PREFS = "mirror";

    /** 状态机（从 MainActivity 原样迁移） */
    private enum State {
        READY("未连接"),
        CONNECTING("自连中…"),
        CONNECTED("已连接（shell 就绪）"),
        LAUNCHING("拉起中…"),
        STREAMING("推流中"),
        STOPPED("已停止"),
        ERROR("出错");

        final String label;

        State(String label) {
            this.label = label;
        }
    }

    /** UI 回调（MainActivity 注入；已切主线程） */
    public interface UiListener {
        void onLog(String line);

        void onState(String stateLabel, String hud);
    }

    private static volatile HostService sInstance;
    private static volatile UiListener sUiListener;
    private static volatile Object sUiOwner;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final StringBuilder serverLogTail = new StringBuilder();
    private PhoneBleClient bleClient;
    private PhoneP2pClient p2pClient;
    /** 【doc/27 §六-2】ShellWifiConnector（cmd wifi STA 直连车机 GO 主路径） */
    private ShellWifiConnector shellWifiConnector;
    /** 【doc/34-P1 2026-12-09】轻量发现链独立线程池——不占共享 executor（12-09 倒退根治：
     *  发现链 43s 阻塞 FSM 全部事件处理的教训）。预算 <3s（L0 2.5s + L1 0.3s）。 */
    private final java.util.concurrent.ExecutorService pairingProbeExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "pairing-probe");
                t.setDaemon(true);
                return t;
            });
    /** 【doc/28 蜂窝保活】注册幂等标志 + callback 引用。生命周期=服务进程（进程死亡系统自动
     *  清理 callback，无需显式注销；HostService 无 onDestroy——见类注释"显式停止走 stop()"） */
    private volatile boolean cellularKeepAliveRegistered;
    private ConnectivityManager.NetworkCallback cellularKeepAliveCallback;
    private LocalP2pRelay p2pRelay;
    private WifiManager.WifiLock wifiLockLowLatency;   // S3：FULL_LOW_LATENCY（API29+，HIGH_PERF 已废弃）
    private android.os.PowerManager.WakeLock cpuWakeLock; // S3：PARTIAL_WAKE_LOCK（CPU 唤醒先行）
    /** S3：50ms 微心跳（1B UDP → GO IP:27183，内核丢弃无副作用）——防 MTK 固件 PS-Poll 休眠（>200ms 无包即睡） */
    private static final long HEARTBEAT_INTERVAL_MS = 50;
    private volatile String heartbeatDst;   // GO IP（建群后设置）
    private java.net.DatagramSocket heartbeatSocket;
    private volatile boolean tcpipResidentThisBoot; // 5555 驻留标记（进程内：重启后重置重走激活链）
    private volatile boolean hotspotJumpPending;    // 无 WRITE_SECURE 时请求车机开热点跳板
    // ── FSM（doc/22 M1：四态快路径，控制层替换 stepAuto 监控循环）──
    private HostStateMachine fsm;                   // 非空 = FSM 模式
    private volatile boolean fsmMode;
    private volatile String fsmLastSsid, fsmLastPwd, fsmLastGoIp, fsmLastOwnerMac;
    private volatile int fsmLastDataPort;
    private volatile String fsmJumpSsid, fsmJumpPwd;
    private volatile java.util.List<android.net.wifi.WifiNetworkSuggestion> fsmJumpSuggestions;
    private volatile ConnectivityManager.NetworkCallback fsmJumpNetCallback;
    private HotspotOffloadHelper.OffloadHandle fsmOffloadHandle;
    // 【2026-12-08 用户指令 2/4】5555 未固化期间持续广播 hotspot_open（车机据此顺延 LOH 计时）；
    // 固化后停发并广播 hotspot_ready（车机关热点重建 GO）
    private int fsmJumpAdvSeq;
    /** 【doc/56 指令 1】跳板灰度开关（默认 true=纯直连）：debug 广播 TOGGLE_JUMP 或
     *  adb `am broadcast` 切换并持久化；jumpDisabled=false 秒级回滚跳板救援链 */
    private volatile boolean jumpDisabled;
    private long lastCarWifiHintTs; // 0xE1 提示节流（60s）
    private boolean fsmJumpCloseSent;
    private final Runnable fsmJumpAdvTask = new Runnable() {
        @Override
        public void run() {
            if (!fsmMode || fsm == null || bleClient == null) {
                return; // 非 FSM 模式自停
            }
            if (jumpDisabled) {
                return; // 【doc/56 指令 1】灰度纯直连模式：不发跳板请求广播（自停）
            }
            if (tcpipResidentThisBoot) {
                // 【用户指令 4】固化 → 停发 hotspot_open + 发关闭热点广播（一次性）
                if (!fsmJumpCloseSent) {
                    fsmJumpCloseSent = true;
                    bleClient.stopJumpAdvertise();
                    bleClient.writeCtrl("hotspot_ready");   // GATT 兜底（会话若活）
                    bleClient.advertiseJumpCmd(2);          // 广播 hotspot_ready（常驻 15s 供车机可靠接收）
                    Diag.bp("A-19/JUMP.停止请求+关热点广播", "5555 已固化 → 停发 hotspot_open + 广播 hotspot_ready（15s 后停播）");
                    mainHandler().postDelayed(() -> {
                        if (bleClient != null) {
                            bleClient.stopJumpAdvertise();
                        }
                    }, 15_000);
                }
                return; // 已固化：停止调度
            }
            // 【用户指令 2】未固化：持续广播 hotspot_open（幂等——同指令常驻中则跳过重启）
            fsmJumpAdvSeq++;
            bleClient.advertiseJumpCmd(1);
            if (fsmJumpAdvSeq == 1 || fsmJumpAdvSeq % 10 == 0) {
                Diag.bp("A-4b/JUMP.持续请求", "第 " + fsmJumpAdvSeq + " 次 hotspot_open 广播"
                        + "（车机每次收到顺延 LOH 计时）");
            }
            mainHandler().postDelayed(this, 3000);
        }
    };
    // 【F-A】server 存活看门狗：relay 流量采样（心跳计入——连接活必有增量），12s 零增量=管道死
    private long fsmLastTraffic;
    private int fsmStallStreak;
    private final Runnable fsmTrafficWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!fsmMode) {
                return; // 非 FSM 模式自停
            }
            if (!p2pActive) {
                // 【F-A 补强 2026-12-08 修正】失同步（p2pActive=false @H_STREAMING）时数据面
                // 残缺（Relay 可能已死）——server-only 重拉会 ECONNREFUSED 空转。
                // 正确恢复 = LINK_LOST 事件 → FSM 全闭环（拆链→扫描→命中→重新 join→全新数据面）
                Diag.bp("F-A.异常态", "p2pActive=false @H_STREAMING → LINK_LOST 走 FSM 全闭环");
                fsmStallStreak = 0;
                fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
                return; // 事件驱动，不在此重调度（H_STREAMING 退出即停表）
            }
            long now = p2pRelay != null ? p2pRelay.trafficSnapshot() : 0;
            if (now == fsmLastTraffic) {
                fsmStallStreak++;
            } else {
                fsmStallStreak = 0;
                fsmLastTraffic = now;
            }
            if (fsmStallStreak >= 4) { // 4×3s = 12s 零增量（车机 5s 判死必然已先发生并关闭连接）
                Diag.bp("F-A.看门狗", "12s 零流量（onServerExit 可能被 EOF 丢失吞掉）→ 主动 reap+重拉");
                fsmStallStreak = 0;
                if (launcher != null) {
                    try {
                        launcher.close();
                    } catch (Exception ignored) {
                    }
                    launcher = null;
                }
                killZombieServers();
                executor.execute(() -> selfConnectAndLaunchInner(null));
                mainHandler().postDelayed(this, 3000);
                return;
            }
            mainHandler().postDelayed(this, 3000);
        }
    };
    /** 专家方案一（2026-12-03）：TCP 保活（27186 双向 Ping/Pong 刷 NUD_REACHABLE）+ 低延迟锁
     *  在 onCreate 内创建（字段初始化器会在 Service context attach 前执行 → NPE） */
    private com.hchenpan.carplay.host.ble.SpecifierTcpKeepAlive tcpKeepAlive;
    private final Runnable heartbeatTask = new Runnable() {
        @Override
        public void run() {
            String dst = heartbeatDst;
            if (dst != null && p2pActive) {
                // P25（2026-12-06）：网络 I/O 移出主线程——heartbeatTask 经
                // mainHandler().postDelayed 调度在【主线程】执行，send 抛
                // NetworkOnMainThreadException（P24 埋点实锤 ×N，异常被吞导致
                // 50ms 微心跳自 S3 引入起从未真正发出过）
                executor.execute(() -> {
                    try {
                        if (heartbeatSocket == null) {
                            heartbeatSocket = new java.net.DatagramSocket();
                            // 专项二绑定分流 ——【S2 实证修订（2026-12-07）】v3（n==null）
                            // 不再 bindToP2pDevice（SO_BINDTODEVICE 内核 4.19 + app uid 必败，
                            // 且对已 bind 的 UDP socket 调用必抛 already bound）：
                            // 普通 UDP 经 main 表 p2p0 路由直达 goIp:27186
                            android.net.Network n = p2pClient == null ? null : p2pClient.currentNetwork();
                            if (n != null) {
                                try {
                                    n.bindSocket(heartbeatSocket);
                                } catch (java.io.IOException ignored) {
                                }
                            }
                            hbFailStreak = 0;
                        }
                        byte[] payload = {0};
                        // 目标改 27186/udp——车机 P24 UDP 心跳吸收器监听处（27183 为 TCP 端口，
                        // UDP 打过去每包触发 ICMP 端口不可达毒化 socket）
                        heartbeatSocket.send(new java.net.DatagramPacket(payload, payload.length,
                                java.net.InetAddress.getByName(dst), 27186));
                        hbFailStreak = 0;
                    } catch (Exception e) {
                        hbFailStreak++;
                        if (hbFailStreak == 1 || hbFailStreak % 40 == 0) {
                            Diag.bp("HB2.UDP连败", "×" + hbFailStreak + " ("
                                    + e.getClass().getSimpleName() + "): " + e.getMessage());
                            Diag.event("host", "微心跳发送失败 ×" + hbFailStreak + " ("
                                    + e.getClass().getSimpleName() + "): " + e.getMessage());
                        }
                        // P24：连续失败 20 次（1s）→ 重建 socket（毒化/失效自愈）
                        if (hbFailStreak >= 20) {
                            try {
                                heartbeatSocket.close();
                            } catch (Exception ignored) {
                            }
                            heartbeatSocket = null;
                            Diag.event("host", "微心跳连续失败 ×" + hbFailStreak
                                    + " → socket 重建（P24 自愈）");
                        }
                    }
                });
            }
            mainHandler().postDelayed(this, HEARTBEAT_INTERVAL_MS);
        }
    };
    private volatile boolean p2pActive;   // specifier 网络存活 + 中继运行
    private volatile boolean p2pJoining;  // specifier 入网在途（防监控循环竞争发射）
    private volatile long p2pJoiningTs;   // F6：入网请求发起时刻（看门狗用——回调全丢时强制复位）
    private volatile long lastSkipLaunchLogTs; // F1：跳过直连发射的日志节流（30s 一条）
    private volatile int hbFailStreak; // P23/P24：微心跳失败连击（跨线程访问，主线程/executor 双写）
    private int specifierRetries; // 首配超时→带前台重试（白名单建立后 onAvailable 即成功，不再走此路径）
    private static final int RELAY_PORT = 27200;
    private volatile State state = State.READY;
    private volatile LocalAdbClient adbClient;
    private volatile ServerLauncher launcher;
    /** 当前 server 的出站目标（黑洞 server 占位检测：入网就绪后旧目标自动切换 P2P） */
    private volatile String launchTarget;
    private volatile boolean autoMode;
    private volatile boolean userStopped;
    private volatile long connectCostMs = -1;
    private volatile long launchCostMs = -1;
    private SharedPreferences prefs;

    public static void start(Context context) {
        context.startForegroundService(new Intent(context, HostService.class));
    }

    // ── 静态入口（MainActivity 按钮 / PC hub 命令统一走这里，内部 post 到服务线程）──
    /** 【doc/22 对齐 2026-12-08】FSM 模式下旧静态入口一律拦截（状态机唯一控制者，
     *  防 UI/PC 命令在 FSM 旁拉起 stepAuto/stepLaunch 双控制器打架——22:49 实测） */
    private static boolean fsmIntercept(String entry) {
        HostService s = sInstance;
        if (s != null && s.fsmMode && s.fsm != null) {
            Diag.bp("旧路入口拦截", entry + "（FSM 拥有控制权）");
            return true;
        }
        return false;
    }

    public static void connect() {
        Diag.event("host", "connect() 入口");
        if (fsmIntercept("connect")) {
            return;
        }
        HostService s = sInstance;
        if (s != null) {
            s.executor.execute(() -> {
                try {
                    s.stepConnect();
                } catch (Exception e) {
                    s.fail("✗ 自连异常: " + e);
                }
            });
        }
    }

    public static void launch() {
        Diag.event("host", "launch() 入口");
        if (fsmIntercept("launch")) {
            return;
        }
        HostService s = sInstance;
        if (s != null) {
            s.executor.execute(() -> {
                try {
                    s.stepLaunch();
                } catch (Exception e) {
                    s.fail("✗ 拉起异常: " + e);
                }
            });
        }
    }

    public static void stop() {
        Diag.event("host", "stop() 入口");
        if (fsmIntercept("stop")) {
            return;
        }
        HostService s = sInstance;
        if (s != null) {
            s.executor.execute(s::stepStop);
        }
    }

    public static void startAuto() {
        Diag.event("host", "startAuto() 入口");
        if (fsmIntercept("startAuto")) {
            return;
        }
        HostService s = sInstance;
        if (s != null) {
            s.executor.execute(s::stepAuto);
        }
    }

    public static void stopAuto() {
        Diag.event("host", "stopAuto() 入口");
        if (fsmIntercept("stopAuto")) {
            return;
        }
        HostService s = sInstance;
        if (s != null) {
            s.executor.execute(s::stepStopAuto);
        }
    }

    public static void setUiListener(Object owner, UiListener l) {
        sUiOwner = owner;
        sUiListener = l;
    }

    public static void clearUiListener(Object owner) {
        if (sUiOwner == owner) {
            sUiOwner = null;
            sUiListener = null;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "被控端投屏服务",
                NotificationManager.IMPORTANCE_LOW));
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("MirrorHost 被控端运行中")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true).build();
        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        Diag.init(this); // 埋点落盘本地文件（USB 直连环境主日志通道）
        tcpKeepAlive = new com.hchenpan.carplay.host.ble.SpecifierTcpKeepAlive(this);
        // 方案A（2026-12-04 已批）：曾连通后连续 3 次握手失败 = specifier 网络死亡
        //（车机重启/GO 网段轮换时旧网络静默消失、无 onLost——死锁根因），触发全量拆除重建
        tcpKeepAlive.setDeathListener(new com.hchenpan.carplay.host.ble.SpecifierTcpKeepAlive.DeathListener() {
            @Override
            public void onKeepAliveDead() {
                Diag.bp("HB3.判死", "TCP keepalive 连续 3 次握手失败 → 网络死亡（方案A）");
                Diag.event("host", "keepalive判定网络死亡 → p2pLostInternal（方案A）");
                if (fsmMode && fsm != null) {
                    // 【doc/22 对齐】FSM 模式：网络死亡 = LINK_LOST 事件，由状态机统一处置
                    //（H_STREAMING: killServer+拆链退扫描；不得绕过 FSM 直接 p2pLostInternal）
                    fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
                    return;
                }
                executor.execute(HostService.this::p2pLostInternal);
            }

            @Override
            public void onRouteStale() {
                // R3+T6（2026-12-06）：连接存活但连续 3 周期（1.5s）无 PONG = 策略路由表
                // 被静默销毁（Q-D，NetworkCallback 不触发）→ 不拆网，socket 级重建：
                // 关 server（监控循环 3s 内重拉，新 socket 新路由查找）；relay 旧出站
                // socket 由 TCP_USER_TIMEOUT 2s 内核自杀 + EOF 级联关闭，无需手动拆。
                Diag.event("host", "keepalive 判定路由静默销毁 → 关 server 触发 socket 级重建（T6，不拆网）");
                if (launcher != null) {
                    try {
                        launcher.close();
                    } catch (Exception ignored) {
                    }
                    launcher = null; // 监控循环下一周期重拉
                }
            }
        });
        startAsForeground();
        LogServer.start();
        LogServer.setCommandHandler(this::dispatchCommand);
        ensureMicMonitor(); // 【4A-4】全局麦克风监听早注册（中途开始的会话首个 config 事件即上报）
        requestBatteryWhitelistOnce();
        log("HostService 就绪（前台服务，自动恢复投屏）");
        // 阶段三步骤 3：BLE 发现循环（四元组到达 → 步骤 4 specifier 挂载点）
        // 【doc/22 M1】FSM 模式：命中事件投递状态机（adv flag=0 → 0x01 GO 就绪）；
        // 非命中数据（ssid/pwd/goIp/port）缓存供 connectP2pGoNative/launch 钩子使用
        fsmMode = prefs.getBoolean("fsmEnabled", true);
        bleClient = new PhoneBleClient(this, (ssid, pwd, goIp, dataPort, ownerMac) -> {
            if (fsmMode && fsm != null) {
                fsmLastSsid = ssid;
                fsmLastPwd = pwd;
                // 【doc/34 步骤2 凭证持久化 2026-12-09】BLE 命中即持久化——重启后 FSM
                // 不等 BLE 命中即可凭 prefs 直接提交 suggestion 连 wifi（破"扫描死→
                // 无凭证→不连→监听不起→全链卡死"环）。
                prefs.edit().putString("lastGoSsid", ssid)
                        .putString("lastGoPwd", pwd)
                        .putString("lastGoIp", goIp).apply();
                Diag.bp("CRED.持久化", "ssid=" + ssid + " goIp=" + goIp + "（prefs 持久化）");
                fsmLastGoIp = goIp;
                fsmLastDataPort = dataPort;
                fsmLastOwnerMac = ownerMac;
                // 【doc/56 指令 2】状态字节统一常量（0x01=GO_READY）
                fsm.postEvent(HostStateMachine.EventType.BLE_ADV_HIT,
                        (byte) Protocol.BLE_ADV_STATE_GO_READY);
            } else {
                new Thread(() -> onBleCreds(ssid, pwd, goIp, dataPort), "p2p-flow").start();
            }
        });
        // 热点跳板（2026-12-04 用户协议终版）：凭证经 GATT read 特征到手 → specifier 连热点
        bleClient.setHotspotCallback((ssid, pwd) ->
                new Thread(() -> onJumpHotspotCreds(ssid, pwd), "hotspot-jump").start());
        // 【doc/55 H7/0xE1】车机状态广播通道：0xE1 Wi-Fi 离线 → 节流提示用户开关车机 Wi-Fi
        bleClient.setCarStateCallback(state -> {
            if (state == Protocol.BLE_ADV_STATE_WIFI_DISABLED) {
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastCarWifiHintTs > 60_000) {
                    lastCarWifiHintTs = now;
                    Diag.bp("CAR.WIFI.离线提示", "车机广播 0xE1 → 提示用户开关车机 Wi-Fi（60s 节流）");
                    notifyCarWifiDisabled();
                } else {
                    Diag.bp("CAR.WIFI.离线提示", "0xE1 节流窗口内，跳过提示");
                }
            }
            // 0x00（建群中）：勿扰，静默等待（FSM H_BLE_SCANNING 无需事件）
        });
        // 【doc/56 指令 1】灰度开关初始化 + 调试广播切换（仅 debug 构建响应）
        jumpDisabled = prefs.getBoolean("jumpDisabled", true);
        registerJumpToggleReceiver();
        if (fsmMode) {
            initFsm(); // FSM onEnter(H_BLE_SCANNING) 内自行 startBleScan + probe
        } else {
            bleClient.start();
            // 启动即自动模式（读 prefs）：上电/杀进程重启后自动恢复
            executor.execute(this::stepAuto);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 【doc/29 单步测试入口 2026-12-09】外部命令触发：
        // am start-foreground-service -n com.hchenpan.carplay.host/.HostService --es cmd toggle_wifiadb
        if (intent != null && "toggle_wifiadb".equals(intent.getStringExtra("cmd"))) {
            executor.execute(this::appToggleWirelessAdb);
        }
        return START_STICKY;
    }

    /**
     * 【专家收尾建议 1】动态广播注销兜底：常规生命周期"显式停止走 stop()"不经过 onDestroy，
     * 但系统回收（START_STICKY 重建前的销毁）会走——不注销 jumpToggleReceiver 会报
     * IntentReceiverLeaked 警告。对齐 CarLinkService.onDestroy 的 wifiStateReceiver 写法。
     */
    @Override
    public void onDestroy() {
        if (jumpToggleReceiver != null) {
            try {
                unregisterReceiver(jumpToggleReceiver);
            } catch (Exception ignored) {
            }
            jumpToggleReceiver = null;
        }
        super.onDestroy();
    }

    /**
     * 【doc/29 步骤1 2026-12-09】app 域点亮无线调试（WRITE_SECURE putInt，不依赖 shell/PC）。
     * 前置：wifi 已稳定连接（GO 内网）。输出全程蓝图埋点，供单步验证。
     */
    private void appToggleWirelessAdb() {
        try {
            int before = android.provider.Settings.Global.getInt(
                    getContentResolver(), "adb_wifi_enabled", -1);
            if (before == 1) {
                // 【doc/34 幂等修复 2026-12-09】已为 1 → 跳过（不触发 AdbDebuggingManager
                // 重绑 → 监听端口不漂移 → 发现链候选稳定 → TLS 试连成功）
                Diag.bp("APP.点亮无线调试", "已为 1 → 幂等跳过（防端口漂移恶性循环）");
                return;
            }
            Diag.bp("APP.点亮无线调试", "翻转前=" + before + "（wifi 已连 GO 稳定态）");
            android.provider.Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 0);
            Thread.sleep(250);
            android.provider.Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 1);
            Thread.sleep(500);
            int after = android.provider.Settings.Global.getInt(
                    getContentResolver(), "adb_wifi_enabled", -1);
            Diag.bp("APP.点亮无线调试", "翻转后回读=" + after
                    + (after == 1 ? "（保持 ✓——app 域写入生效）" : "（⚠ 被系统清零——app 域写入无效实锤）"));
        } catch (Throwable t) {
            Diag.bp("APP.点亮无线调试", "异常: " + t);
        }
    }

    // ── 【doc/22 M1】FSM 胶水层：Hooks 逐个委托既有已验证逻辑 ──

    private void initFsm() {
        fsm = new HostStateMachine(this, new HostStateMachine.Hooks() {
            @Override
            public void probeSelf5555Async() {
                executor.execute(() -> {
                    boolean ok;
                    long probeStart = android.os.SystemClock.elapsedRealtime();
                    try {
                        LocalAdbClient c = connectSelf5555(AdbKeyManager.ensure(HostService.this));
                        c.close();
                        ok = true;
                        Diag.bp("PROBE.5555", "probeSelf5555 ✓ CNXN 全握手 耗时="
                                + (android.os.SystemClock.elapsedRealtime() - probeStart) + "ms");
                    } catch (Exception e) {
                        ok = false;
                        // 【doc/28 审计 2026-12-08】失败细分（重启恢复实测：仅异常类名无法区分
                        // "adbd 无 tcp 监听"（Connect refused）与"密钥/TLS 失败"——两者后续
                        // 修复路径完全不同）——bp 带目标/异常类/message 首段
                        String msg = e.getMessage() == null ? "" : e.getMessage();
                        Diag.bp("PROBE.5555", "probeSelf5555 ✗ " + e.getClass().getSimpleName()
                                + " msg=" + msg.substring(0, Math.min(msg.length(), 80))
                                + " 耗时=" + (android.os.SystemClock.elapsedRealtime() - probeStart) + "ms"
                                + "（重启后无 tcp 监听Connect refused=已知缺口，走跳板/端口发现）");
                    }
                    // 【doc/34-P1 2026-12-09】5555 ✗ → 轻量发现链移【独立线程池】执行
                    //（12-09 倒退根治：共享 executor 零阻塞——发现链预算 <3s，结果回投 FSM）。
                    // 三态分类：TLS_TRUSTED（固化）/ NEED_PAIRING（首装配对信号）/
                    // WIRELESS_OFF（无线调试关）——零行为变化（失败仍走跳板）。
                    if (!ok) {
                        pairingProbeExecutor.execute(() -> {
                            int disc = 0;
                            try {
                                disc = tryLocalTlsDiscovery(AdbKeyManager.ensure(HostService.this));
                            } catch (Exception e2) {
                                Diag.bp("PROBE.本地发现", "入口异常（走跳板）: " + e2);
                            }
                            // 【doc/56 指令 3】disc==2（NEED_PAIRING）时 discovery 内部已投
                            // FSM 锁定态，此处只回 PROBE_RESULT=false 刷新探测标志，防双事件竞态
                            fsm.postEvent(HostStateMachine.EventType.PROBE_RESULT, disc == 1);
                        });
                        return; // PROBE_RESULT 由 pairingProbeExecutor 回投
                    }
                    fsm.postEvent(HostStateMachine.EventType.PROBE_RESULT, ok);
                });
            }

            @Override
            public void startBleScan() {
                // 【doc/28-范例4 B5 死锁修复 2026-12-08】H_BLE_SCANNING 弹回必经：
                // 强制退出 jumpMode 独占态（停 hotCredsPoll 空转轮询 + 断残留 GATT + 恢复常规
                // 0x0059 扫描）——21:23/21:44 双机重启实测冻结死锁的根治点。幂等：无跳板
                // 残留时快速返回（abortJumpPolling 返回 false 不打日志）。
                if (bleClient != null && bleClient.abortJumpPolling()) {
                    hotspotJumpPending = false; // 跳板残留清理：激活在途标记同步复位
                    Diag.bp("SCAN.跳板收敛", "hotspotJumpPending 复位 → 常规扫描恢复（等下一命中重新裁决 B-2/B-3）");
                }
                // 【doc/28 审计 2026-12-08】回扫描期 wifi/wlan0 状态采样——重启恢复实测中
                // "wifi autojoin 不发生"（保存网络在/beacon RSSI -2 可见/却不连）当时零观测点，
                // 是排查最费劲的一环。每次 H_BLE_SCANNING 进入采一条（状态变化可对齐 FSM 轨迹）
                executor.execute(() -> {
                    try {
                        android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                                getSystemService(Context.WIFI_SERVICE);
                        android.net.wifi.WifiInfo wi = wm == null ? null : wm.getConnectionInfo();
                        String sta = wi == null ? "null" : wi.getSupplicantState() + "/" + wi.getSSID()
                                + "/rssi=" + wi.getRssi();
                        java.net.NetworkInterface nif = java.net.NetworkInterface.getByName("wlan0");
                        String ip = "?";
                        if (nif != null) {
                            java.util.Enumeration<java.net.InetAddress> it = nif.getInetAddresses();
                            ip = "down";
                            while (it.hasMoreElements()) {
                                java.net.InetAddress a = it.nextElement();
                                if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                                    ip = a.getHostAddress();
                                    break;
                                }
                            }
                        } else {
                            ip = "iface-null";
                        }
                        Diag.bp("SCAN.wifi采样", "wifi=" + sta + " wlan0Ip=" + ip
                                + "（autojoin 滞后/失败时此点为空态锚点）");
                    } catch (Throwable t) {
                        Diag.bp("SCAN.wifi采样", "采样异常（忽略）: " + t);
                    }
                });
                if (bleClient != null) {
                    bleClient.setFsmContinuous(true); // FSM 模式：命中不停扫（状态机拥有扫描生命周期）
                    bleClient.start();
                }
            }

            @Override
            public void stopBleScan() {
                if (bleClient != null) {
                    bleClient.setFsmContinuous(false); // 状态机要求停止：恢复旧"命中即停"语义
                    bleClient.stop();
                }
            }

            @Override
            public void requestJumpHotspotViaGatt() {
                executor.execute(() -> {
                    if (bleClient == null) {
                        return;
                    }
                    // 【doc/29 步骤1 自愈 2026-12-09】B-2 每轮执行 app 域 toggle——
                    // DT50 的 GO 群周期重建（BSSID/IP 漂移）会终止无线调试监听并清
                    // adb_wifi_enabled 键值（11:07/12:2x 两次实测）——B-2 轮次是
                    // "重建后重新点亮"的自然节拍（wifi 稳定窗口内 putInt 生效，
                    // 23:39 步骤1 PC 版 + 12:2x app 版同机制）
                    appToggleWirelessAdb();
                    // 【doc/28 冷启动修复 2026-12-08】B-2 路径对称恢复跳板广播（与 B-3 的停止
                    // 配对）——未固化循环中双通道请求（0x0060 广播 + GATT 写）必须保持
                    mainHandler().removeCallbacks(fsmJumpAdvTask);
                    mainHandler().postDelayed(fsmJumpAdvTask, 1000);
                    Diag.bp("A-4d/JUMP.广播恢复", "B-2 未固化路径 → 重挂 fsmJumpAdvTask（3s 广播继续）");
                    // 【M2】复用旧已验证 GATT 跳板链：jumpMode 命中 → 写 hotspot_open →
                    // 轮询 0004/0005 → hotspotCb → onJumpHotspotCreds → HOTSPOT_CREDS_READY。
                    // （:prov 600s 变体待首配自动化落地，本版恒发 hotspot_open/180s 窗口）
                    bleClient.setFsmContinuous(false); // jumpMode GATT 链：命中即停扫（GATT 会话独占）
                    bleClient.setJumpMode(true);
                    bleClient.start(); // 重启扫描：下一命中进入 jumpMode GATT 分支
                    Diag.bp("A-5/JUMP.请求热点", "jumpMode=true + 扫描重启（GATT 写 hotspot_open → read 0004/0005）");
                });
            }

            @Override
            public void connectHotspotAndSolidify() {
                executor.execute(() -> {
                    Diag.bp("A-10/JUMP.连热点", "suggestion 连入 LOH ssid=" + fsmJumpSsid
                            + "（Q1 自检后激活链：adbwifi 翻转→端口发现→固化）");
                    acquireWifiLocks(); // 【2026-12-08】跳板态持有射频锁——省电模式致端口扫描全超时（01:27 sweep 全零实证）
                    connectJumpHotspotViaSuggestion(fsmJumpSsid, fsmJumpPwd);
                });
            }

            @Override
            public void unregisterHotspotCallbackSafely() {
                executor.execute(() -> {
                    try {
                        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
                        if (cm != null && fsmJumpNetCallback != null) {
                            cm.unregisterNetworkCallback(fsmJumpNetCallback);
                        }
                        if (fsmJumpSuggestions != null) {
                            WifiManager wm = (WifiManager) getSystemService(Context.WIFI_SERVICE);
                            if (wm != null) {
                                wm.removeNetworkSuggestions(fsmJumpSuggestions);
                            }
                        }
                        Diag.bp("JUMP.回调注销", "unregister + removeSuggestions 完成");
                    } catch (Exception e) {
                        Diag.bp("JUMP.回调注销", "异常（忽略）: " + e);
                    }
                });
            }

            @Override
            public void disconnectP2pSafely() {
                executor.execute(HostService.this::fsmTeardownDataPlane);
            }

            @Override
            public void connectP2pGoNative() {
                executor.execute(() -> {
                    // 【doc/28 冷启动修复 2026-12-08】B-3 路径停发跳板请求广播——fsmJumpAdvTask
                    // 原先无条件 3s 循环广播 hotspot_open 直到固化成功，即使 FSM 已走 B-3/SHELL
                    // 直连也持续骚扰车机 GO 守卫（22:42 实测每 0.2~3s 一条拒绝）。
                    // 对称性：B-2（requestJumpHotspotViaGatt）重新挂载 task——跳板路径广播不中断；
                    // 跳板固化成功场景的 cmd=2 广播由本 task 固化分支发出（该路径 task 未被停）。
                    if (fsmMode && fsm != null && !tcpipResidentThisBoot) {
                        mainHandler().removeCallbacks(fsmJumpAdvTask);
                        if (bleClient != null) {
                            bleClient.stopJumpAdvertise();
                        }
                        Diag.bp("A-4c/JUMP.广播停止", "B-3 已固化路径 → 停发 hotspot_open（车机守卫噪音消除）");
                    }
                    // 【doc/31 主链重构 2026-12-09】未固化（5555 死）→ 直连链优先：
                    // wifi suggestion（凭证直携）+ toggle 点亮 + 轻量发现 + TLS 固化——
                    // 全 app 层，无 shell/PC/LOH 依赖（跳板降级为直连失败后的救援）。
                    AdbKeyManager.AdbCredentials credPre;
                    boolean probeOk = false;
                    try {
                        credPre = AdbKeyManager.ensure(HostService.this);
                        LocalAdbClient c = connectSelf5555(credPre);
                        c.close();
                        probeOk = true;
                    } catch (Exception e) {
                        Diag.bp("DIRECT.链", "5555 ✗（" + e.getClass().getSimpleName() + "）→ goDirectConnectChain");
                        credPre = null;
                    }
                    if (!probeOk) {
                        // 【doc/56 指令 3】三态：1=固化成功继续 / 2=NEED_PAIRING 已接管 FSM
                        //（绝不发 LINK_LOST——否则在途失败事件会把用户踢出 H_NEED_PAIRING
                        // 锁定态，HostService.java:715 竞态实锤）/ 0=失败走 LINK_LOST
                        int chain = goDirectConnectChain();
                        if (chain == 2) {
                            Diag.bp("DIRECT.链", "NEED_PAIRING 已接管状态机 → 保持 GO 网络等待配对");
                            return;
                        }
                        if (chain == 0) {
                            Diag.bp("DIRECT.链", "直连失败 → LINK_LOST（跳板降级救援）");
                            fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
                            return;
                        }
                        Diag.bp("DIRECT.链", "固化成功（tcpip:5555 驻留）→ 5555 活，走 SHELL 通道");
                    }
                    // 【小米17 实测 2026-12-14】suggestion autojoin 可能已完成关联——
                    // wlan0 已在目标 GO 上时 SHELL connect 冗余（且 Android 17 上
                    // `cmd wifi connect-network` 受理异常空消息→整链误判失败死循环）
                    // → 直接入流（P2P_READY），SHELL/Native 兜底仅在未连接时走
                    try {
                        android.net.wifi.WifiManager wmConn =
                                (android.net.wifi.WifiManager) getSystemService(Context.WIFI_SERVICE);
                        android.net.wifi.WifiInfo wi =
                                wmConn != null ? wmConn.getConnectionInfo() : null;
                        String ssid = wi == null ? null : wi.getSSID();
                        String curIp = readWlan0Ipv4Safe();
                        if (ssid != null && ssid.contains("DIRECT-AC-8155")
                                && !"?" .equals(curIp)) {
                            Diag.bp("DIRECT.已入网", "wlan0=" + curIp + " @" + ssid
                                    + " 且 5555 已固化 → 直接 P2P_READY（跳过 SHELL/Native）");
                            String goIp = fsmLastGoIp != null ? fsmLastGoIp
                                    : prefs.getString("lastGoIp", null);
                            fsm.postEvent(HostStateMachine.EventType.P2P_READY, goIp);
                            return;
                        }
                    } catch (Exception e) {
                        Diag.bp("DIRECT.已入网", "检查异常（忽略）: " + e);
                    }
                    // 【doc/27 §六-2 2026-12-08】ShellWifiConnector 优先（5555 shell 可用时）：
                    // cmd wifi connect-network STA 直连车机 GO——绕开 MTK WifiP2pManager
                    // 发现盲区/持久群死锁/伪 MAC 过滤（doc/25 现象 B），实测 5G GO
                    // 802.11ac 390Mbps + 27s NUD 断连消失（doc/27）。失败退 NativeP2pConnector。
                    if (connectViaShellWifi()) {
                        return;
                    }
                    try {
                        if (p2pClient == null) {
                            p2pClient = new PhoneP2pClient(HostService.this);
                        }
                        // 【E1 提前落地 2026-12-07】NativeP2pConnector：ownerMac 精准匹配
                        // （办公室 HP 打印机 DIRECT-* 干扰源误连事故根治）；复用 p2pClient 单例
                        // manager/channel。ownerMac 缺失（旧车机/广播直携）→ fail-fast 拒连。
                        Diag.event("fsm", "connectP2pGoNative: NativeP2pConnector ssid=" + fsmLastSsid
                                + " ownerMac=" + fsmLastOwnerMac);
                        p2pJoining = true;
                        NativeP2pConnector.connectToGoNative(
                                p2pClient.managerAccessor(), p2pClient.channelAccessor(),
                                fsm.getFsmHandler(), fsmLastSsid, fsmLastPwd, fsmLastOwnerMac,
                                new NativeP2pConnector.ConnectCallback() {
                                    @Override
                                    public void onP2pConnected(String groupOwnerIp) {
                                        p2pJoining = false;
                                        Diag.event("fsm", "P2P_READY（v3, goIp=" + groupOwnerIp + "）→ H_STREAMING");
                                        fsmLastGoIp = groupOwnerIp; // 以群信息实际值为准（覆盖 BLE adv 旧值）
                                        fsm.postEvent(HostStateMachine.EventType.P2P_READY, groupOwnerIp);
                                    }

                                    @Override
                                    public void onP2pFailed(String reason) {
                                        p2pJoining = false;
                                        Diag.event("fsm", "P2P 失败: " + reason + " → LINK_LOST");
                                        fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
                                    }
                                });
                    } catch (Exception e) {
                        p2pJoining = false;
                        Diag.event("fsm", "connectP2pGoNative 异常: " + e);
                        fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
                    }
                });
            }

            @Override
            public void launchCarLinkServerAndHeartbeat() {
                executor.execute(() -> {
                    try {
                        Diag.bp("STREAM.建立", "H_STREAMING 入口：数据面就绪链 + server 拉起链（goIp="
                                + fsmLastGoIp + ":" + fsmLastDataPort + "）");
                        // 【doc/27 2026-12-08】推流态持有射频锁（原仅跳板路径有）——
                        // shell 直连的 STA 链路同样受 PS-Poll 困扰（doc/26 发送路径 36% 丢包）
                        acquireWifiLocks();
                        // 【F-A】存活看门狗启动（3s 采样，12s 零流量→主动重拉）
                        fsmLastTraffic = 0;
                        fsmStallStreak = 0;
                        mainHandler().removeCallbacks(fsmTrafficWatchdog);
                        mainHandler().postDelayed(fsmTrafficWatchdog, 3000);
                        // 数据面就绪链（既有已验证）：p2pActive + 心跳重建 + Relay(v3 SO_BINDTODEVICE)
                        // + keepalive + 静态 ARP + 扫描压制
                        onP2pReady(null, fsmLastGoIp, fsmLastDataPort);
                        // server 拉起链（既有已验证）：多候选 5555 自连 → 固化确认 → 回环 27200 拉起。
                        // 失败路径在 fsmMode 下转投 RUNTIME_5555_LOST（见 selfConnectAndLaunchInner 补丁）
                        selfConnectAndLaunchInner(null);
                    } catch (Exception e) {
                        Diag.event("fsm", "launch 异常: " + e + "\n"
                                + android.util.Log.getStackTraceString(e));
                        fsm.postEvent(HostStateMachine.EventType.RUNTIME_5555_LOST, null);
                    }
                });
            }

            @Override
            public void killServerProcessSafely() {
                executor.execute(() -> {
                    if (launcher != null) {
                        try {
                            launcher.close();
                        } catch (Exception ignored) {
                        }
                        launcher = null;
                    }
                    killZombieServers();
                });
            }

            @Override
            public void resetWifiStack() {
                executor.execute(() -> {
                    try {
                        if (adbClient == null) {
                            adbClient = connectSelf5555(AdbKeyManager.ensure(HostService.this));
                        }
                        // 【改造 2-3】MTK P2P 状态机彻底死锁 → 驱动级冷复位
                        //（等效不重启手机的 Wi-Fi 芯片复位，恢复冷启动 4s 秒连状态）
                        Diag.bp("改造2-3.驱动复位", "svc wifi disable → 2s → enable（经 5555 shell）");
                        adbClient.shellSync("svc wifi disable");
                        Thread.sleep(2000);
                        adbClient.shellSync("svc wifi enable");
                        Diag.bp("改造2-3.驱动复位", "Wi-Fi 协议栈冷复位完成（P2P 状态清零）");
                    } catch (Exception e) {
                        Diag.bp("改造2-3.驱动复位", "失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                });
            }

            @Override
            public boolean isJumpDisabled() {
                return jumpDisabled;
            }

            @Override
            public void onNeedPairing() {
                // 【doc/55 H5】H_NEED_PAIRING 进入钩子：通知引导（GO 网络保持在线）
                notifyPairingNeeded();
            }
        });
        fsm.start();
        Diag.event("fsm", "FSM 已启动（M1 四态快路径）");
        P2pBroadcastMirror.register(this); // 【诊断埋点】P2P 系统广播镜像（框架状态机流转落盘）
        NativeP2pConnector.init(this);     // 【诊断埋点】wifi 状态采样 Context 注入
        // 【用户指令 2/4】跳板请求广播任务（自管：未固化持续广播 hotspot_open，固化后停发+广播 ready）
        fsmJumpAdvSeq = 0;
        fsmJumpCloseSent = false;
        mainHandler().postDelayed(fsmJumpAdvTask, 1000);
        // 【doc/28 专家方案 2026-12-08】5G 蜂窝网络并发保活（实车迁移前置补丁）：
        // 显式声明"我需要 INTERNET+CELLULAR 网络"——对抗小米澎湃 OS 连 Wi-Fi 后的
        // 基带省电休眠、降低 WLAN 助手切网动机。DT50 无 SIM 时 onUnavailable
        // no-op（保持注册，插 SIM 后系统自动补发 onAvailable）。
        registerCellularKeepAlive();
    }

    /** 【doc/28 蜂窝保活 2026-12-08】服务生命周期级常驻注册（不与 H_STREAMING 绑定——
     *  断线重连间隙蜂窝同样需要在线）。防重复：cellularKeepAliveRegistered 幂等。 */
    private void registerCellularKeepAlive() {
        if (cellularKeepAliveRegistered) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                Diag.bp("NET.蜂窝保活", "ConnectivityManager null → 未注册");
                return;
            }
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .build(); // 刻意不加 VALIDATED——刚插 SIM 时蜂窝可能仍在验证中，加了会延迟回调
            cellularKeepAliveCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    Diag.bp("NET.蜂窝保活", "蜂窝网络已获取 network=" + network
                            + "（外网流量走蜂窝 / 投屏内网流量走 wlan0 —— 双网并发）");
                }

                @Override
                public void onUnavailable() {
                    Diag.bp("NET.蜂窝保活", "无蜂窝可用（DT50 无 SIM 联调环境预期 no-op；"
                            + "保持注册，插 SIM/恢复后系统自动补发 onAvailable）");
                }

                @Override
                public void onLost(Network network) {
                    Diag.bp("NET.蜂窝保活", "蜂窝丢失（保持注册不注销，系统恢复后自动回调）");
                }
            };
            cm.requestNetwork(req, cellularKeepAliveCallback);
            cellularKeepAliveRegistered = true;
            Diag.bp("NET.蜂窝保活", "注册完成（INTERNET+CELLULAR 持久需求：对抗小米省电休眠基带、"
                    + "降低 WLAN 助手切网动机；无 SIM 环境 onUnavailable no-op）");
        } catch (Throwable t) {
            Diag.bp("NET.蜂窝保活", "注册异常（不影响投屏，继续运行）: " + t);
            cellularKeepAliveRegistered = false;
        }
    }

    /** FSM 数据面拆除（disconnectP2pSafely）：不重启 BLE——由 FSM onEnter(H_BLE_SCANNING) 统一启动 */
    private void fsmTeardownDataPlane() {
        Diag.event("fsm", "fsmTeardownDataPlane()");
        mainHandler().removeCallbacks(fsmTrafficWatchdog); // 【F-A】看门狗停
        releaseWifiLocks(); // 【2026-12-08】跳板态射频锁同步释放
        if (shellWifiConnector != null) {
            shellWifiConnector.cancel(); // 【doc/27】中止进行中的 shell 连接尝试
        }
        p2pActive = false;
        p2pJoining = false;
        heartbeatDst = null;
        tcpKeepAlive.stop();
        mainHandler().removeCallbacks(heartbeatTask);
        if (heartbeatSocket != null) {
            try {
                heartbeatSocket.close();
            } catch (Exception ignored) {
            }
            heartbeatSocket = null;
        }
        if (p2pRelay != null) {
            p2pRelay.stop();
            p2pRelay = null;
        }
        if (p2pClient != null) {
            p2pClient.releaseV3(); // v3 removeGroup 断群（REG-C 拆链语义）
        }
    }

    /** 电池优化白名单（一次性系统弹窗；R4：FGS+白名单是息屏存活前提） */
    private void requestBatteryWhitelistOnce() {
        if (prefs.getBoolean("batteryPrompted", false)) {
            return;
        }
        try {
            prefs.edit().putBoolean("batteryPrompted", true).apply();
            Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            log("已请求电池优化白名单（请选择允许，保障后台推流）");
        } catch (Exception e) {
            log("电池白名单请求失败（可手动设置）: " + e.getMessage());
        }
    }

    /** 4A-3 设备验收触发器（3-1~3-7 经 PC 通道 CMD:sco=start|stop 驱动；4A-4 起由 MicMonitor 正式业务接线驱动） */
    private DualTrackScoManager scoManager;

    // ──【4A-4】MicMonitor（全局麦克风监听 → 0xF1 带内直通 + SCO 切麦）──
    private com.hchenpan.carplay.host.audio.MicMonitor micMonitor;
    private volatile boolean micLinkUp; // 推流链路就绪（server 拉起成功）——链路未就绪时忽略麦占用触发

    /** PC hub 命令分发（与按钮同代码路径）；UI 类命令转发 MainActivity 钩子 */
    private void dispatchCommand(String cmd) {
        Diag.event("host", "dispatchCommand(cmd=" + cmd + ")");
        log("[TRACE] PC 命令: " + cmd);
        switch (cmd) {
            case "connect":
                connect();
                break;
            case "launch":
                launch();
                break;
            case "stop":
                stop();
                break;
            case "auto":
                startAuto();
                break;
            case "stopauto":
                stopAuto();
                break;
            case "diag":
                Diag.netSnapshot(this);
                Diag.dump();
                break;
            case "blescan":
                if (bleClient != null) {
                    bleClient.start(); // 门禁自检+重启扫描（FINE_LOCATION 授权后重试入口）
                }
                break;
            default:
                if (cmd.startsWith("sco=")) {
                    handleScoCommand(cmd.substring(4));
                    break;
                }
                if (cmd.startsWith("mic=")) { // 【4A-4】模拟外部录音会话（4-1~4-4 验收钩子）
                    handleMicCommand(cmd.substring(4));
                    break;
                }
                MainActivity.dispatchUiCommand(cmd); // pair/discover/keys
        }
    }

    /** 4A-3 SCO 设备验收命令（sco=start / sco=stop / sco=thresh=<n>；听感与 dumpsys 对照由验收规程执行） */
    private void handleScoCommand(String action) {
        if (action.startsWith("thresh=")) { // 3-5 校准：允许 start 前预设阈值
            try {
                ensureScoManager().setEnergyThreshold(Integer.parseInt(action.substring(7)));
            } catch (NumberFormatException e) {
                log("[SCO] thresh 参数非法: " + action);
            }
        } else if ("start".equals(action)) {
            ensureScoManager().startSco();
        } else if ("stop".equals(action)) {
            if (scoManager != null) {
                scoManager.releaseSco();
            }
        }
    }

    /** 惰性构造（start/thresh 共用；4A-4 起由 MicMonitor 正式业务接线驱动）。 */
    private DualTrackScoManager ensureScoManager() {
        if (scoManager == null) {
            scoManager = new DualTrackScoManager(getApplicationContext(),
                    new DualTrackScoManager.Listener() {
                        @Override
                        public void onScoReady() {
                            log("[SCO] 顶棚麦就绪（首声命中，8s deadline 取消）");
                        }

                        @Override
                        public void onScoFallbackOrReleased(String reason) {
                            log("[SCO] 回退/释放: " + reason);
                        }
                    });
        }
        return scoManager;
    }

    // ──【4A-4】MicMonitor → 0xF1 带内直通（Q-J）+ SCO 切麦（专家时序联动）──

    /** 惰性构造并注册（onCreate 早注册——中途开始的录音会话首个 config 事件即上报）。 */
    private com.hchenpan.carplay.host.audio.MicMonitor ensureMicMonitor() {
        if (micMonitor == null) {
            micMonitor = new com.hchenpan.carplay.host.audio.MicMonitor(getApplicationContext(),
                    // 自滤数据源：SCO 管理器的监控/路由探针会话 id（动态查询，专家防自激红线一）
                    () -> scoManager != null ? scoManager.selfCaptureSessionIds() : new int[0],
                    new com.hchenpan.carplay.host.audio.MicMonitor.Listener() {
                        @Override
                        public void onMicActive() {
                            if (!micLinkUp) {
                                log("[MIC] 外部录音激活但推流链路未就绪 → 忽略（不触发 0xF1/SCO）");
                                return;
                            }
                            log("[MIC] 外部录音激活 → 0xF1[0x01] 秒发 + SCO 并行拉起");
                            fsm.setRemoteMicActive(true); // Q-J 影子：仅记录，不迁移（4-4）
                            sendMicState(true);           // 先发（车机音乐 <30ms 秒停）
                            ensureScoManager().startSco(); // 并行异步（不等 SCO 握手）
                        }

                        @Override
                        public void onMicReleased() {
                            log("[MIC] 外部录音结束（300ms 防抖）→ 0xF1[0x00] + SCO 释放");
                            fsm.setRemoteMicActive(false);
                            sendMicState(false);
                            if (scoManager != null) {
                                scoManager.releaseSco();
                            }
                        }
                    });
            micMonitor.register();
        }
        return micMonitor;
    }

    /**
     * 0xF1 带内直通最后一跳（Q-J）：app-host → server loopback 桥（127.0.0.1:27202，
     * 短连接 1 字节即用即断，server 重拉免疫）→ server 写 control 流 [0xF1][state] → 车机。
     * 对账路径可能撞上"身份行先于桥监听"的启动时序（实测差 ~200ms）→ 有界重试 3 次 × 600ms。
     */
    private void sendMicState(boolean active) {
        sendMicStateRetry(active, 3);
    }

    private void sendMicStateRetry(boolean active, int attemptsLeft) {
        final byte cmd = active ? com.hchenpan.carplay.common.Protocol.MIC_ACTIVE
                : com.hchenpan.carplay.common.Protocol.MIC_RELEASED;
        final long t0 = android.os.SystemClock.elapsedRealtime();
        executor.execute(() -> {
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", 27202), 500);
                s.getOutputStream().write(cmd);
                s.getOutputStream().flush();
                Diag.bp("H-MIC.0xF1发送", "state=" + (active ? "ACTIVE" : "RELEASED")
                        + " → server 桥(27202) 耗时=" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms"
                        + (attemptsLeft < 3 ? "（第" + (4 - attemptsLeft) + "次尝试成功）" : ""));
            } catch (Exception e) {
                Diag.bp("H-MIC.0xF1失败", e + "（剩余重试=" + (attemptsLeft - 1) + "）");
                if (attemptsLeft > 1) {
                    mainHandler().postDelayed(() -> sendMicStateRetry(active, attemptsLeft - 1), 600);
                }
            }
        });
    }

    /**
     * 【4A-4/Q-J 4-3】server 重拉成功即影子对账（FSM 日志锚点）。
     * 杀 server 的快速重拉不经 FSM transitionTo（P2P 链路未断，H_STREAMING 内监控循环直接
     * 重拉，2026-12-11 实测 1.3s 恢复）——transitionTo 的出口复位覆盖不到此路径。而车机侧
     * 新会话已被兜底恢复复位为"未静音"，两侧必须重新对齐：麦占用中 → 重发 0xF1[0x01] 让
     * 车机重新静音（录音不中断语义）；已无占用 → 影子复位 false。
     */
    private void reconcileMicShadowOnRestream() {
        if (fsm == null) {
            return;
        }
        boolean occupied = micMonitor != null && micMonitor.isOccupied();
        fsm.setRemoteMicActive(occupied);
        if (occupied) {
            Diag.bp("4A-4.影子对账", "server 重拉 + 麦占用中 → shadow=true 重发 0xF1[0x01] 同步车机静音");
            sendMicState(true);
        } else {
            Diag.bp("4A-4.影子对账", "server 重拉 → 影子复位 false（无占用）");
        }
    }

    /** 4A-4 设备验收命令（mic=start|stop 合成外部录音会话 / mic=state 快照）。 */
    private void handleMicCommand(String action) {        if ("start".equals(action)) {
            ensureMicMonitor().simulateExternalStart();
        } else if ("stop".equals(action)) {
            if (micMonitor != null) {
                micMonitor.simulateExternalStop();
            }
        } else if ("state".equals(action)) {
            log("[MIC] gate占用=" + (micMonitor != null && micMonitor.isOccupied())
                    + " shadow=" + (fsm != null && fsm.isRemoteMicActive())
                    + " sco=" + (scoManager != null ? scoManager.getStateLabel() : "null")
                    + " micLinkUp=" + micLinkUp);
        }
    }

    // ── 状态机（从 MainActivity 原样迁移；输入源改为 prefs）──

    private void setState(State s) {
        state = s;
        renderState();
    }

    private void renderState() {
        State s = state;
        StringBuilder hud = new StringBuilder();
        if (connectCostMs >= 0) {
            hud.append("自连耗时: ").append(connectCostMs).append("ms  ");
        }
        if (launchCostMs >= 0) {
            hud.append("拉起耗时: ").append(launchCostMs).append("ms");
        }
        hud.append('\n');
        hud.append("server 日志尾: ").append(serverLogTail.length() == 0 ? "（无）"
                : serverLogTail.substring(serverLogTail.lastIndexOf("\n") + 1));
        UiListener l = sUiListener;
        if (l != null) {
            runOnMain(() -> l.onState(s.label, hud.toString()));
        }
    }

    private void runOnMain(Runnable r) {
        mainHandler().post(r);
    }

    private Handler mainHandler() {
        return new Handler(getMainLooper());
    }

    private void log(String line) {
        Diag.event("log", line); // 全量落 diag.log（2026-12-04 用户要求：日志输出到设备文件）
        LogServer.broadcast(line);
        UiListener l = sUiListener;
        if (l != null) {
            runOnMain(() -> {
                if (sUiListener != null) {
                    sUiListener.onLog(line);
                }
            });
        }
    }

    private void fail(String msg) {
        log(msg);
        setState(State.ERROR);
    }

    private String prefIp() {
        return prefs.getString("ip", "172.16.1.111");
    }

    private String prefConnPort() {
        return prefs.getString("connPort", "34627");
    }

    private String prefReceiverIp() {
        return prefs.getString("receiverIp", "172.16.1.109");
    }

    // ── 自连（1.4c）──

    private void stepConnect() throws Exception {
        stepConnect(prefIp(), Integer.parseInt(prefConnPort()));
    }

    private void stepConnect(String ip, int connPort) throws Exception {
        Diag.event("host", "stepConnect(ip=" + ip + ", connPort=" + connPort + ")");
        setState(State.CONNECTING);
        long t0 = System.currentTimeMillis();
        AdbKeyManager.AdbCredentials cred = AdbKeyManager.ensure(this);
        try {
            LocalAdbClient client = LocalAdbClient.connect(ip, connPort, cred);
            connectCostMs = System.currentTimeMillis() - t0;
            if (adbClient != null) {
                adbClient.close();
            }
            adbClient = client;
            setState(State.CONNECTED);
            log("✓ 自连成功 " + connectCostMs + "ms（TLS+AUTH+shell 身份校验）");
            // 5555 驻留 + 授权（LAN 路径同样固化；切换后重连 5555 继续会话）
            if (ensureTcpipResident(client, ip, connPort)) {
                client.close();
                LocalAdbClient c2 = reconnectAfterTcpip(cred);
                if (c2 == null) {
                    setState(State.ERROR);
                    log("✗ 5555 重连失败");
                    return;
                }
                client = c2;
                connectCostMs = System.currentTimeMillis() - t0;
                adbClient = client;
                log("✓ 5555 驻留完成，后续会话走 5555（本开机周期抗切网）");
            }
            String path = client.shellSync("pm path com.hchenpan.carplay.host");
            log("  base.apk => " + path.replace("package:", "").trim());
        } catch (io.github.muntashirakon.adb.AdbPairingRequiredException e) {
            setState(State.ERROR);
            log("✗ 未配对——请执行配对（设置→无线调试→使用配对码配对设备）");
            return;
        } catch (java.net.ConnectException e) {
            setState(State.ERROR);
            log("✗ 连接被拒——无线调试可能已关闭");
            return;
        }
        // 自动拉起（receiverIp 已填且未在推流时，自连成功即推流）
        if (state == State.CONNECTED && !prefReceiverIp().isEmpty() && launcher == null) {
            log("自动拉起（receiverIp 已填）…");
            stepLaunch();
        }
    }

    // ── 拉起（1.5a）──

    private void stepLaunch() throws Exception {
        stepLaunch(prefReceiverIp(), com.hchenpan.carplay.common.Protocol.DATA_PORT);
    }

    private void stepLaunch(String tunnelHost, int tunnelPort) throws Exception {
        Diag.event("host", "stepLaunch(tunnelHost=" + tunnelHost + ", tunnelPort=" + tunnelPort + ")");
        String rip = tunnelHost;
        if (rip.isEmpty()) {
            log("✗ 请填写接收端 IP");
            return;
        }
        if (adbClient == null) {
            setState(State.CONNECTING);
            stepConnect();
            if (adbClient == null) {
                return;
            }
        }
        setState(State.LAUNCHING);
        userStopped = false;
        long t0 = System.currentTimeMillis();
        if (launcher != null) {
            launcher.close();
        }
        killZombieServers(); // 关流即停对 app_process 不可靠：pkill 兜底防多实例灌视频
        ServerLauncher sl = new ServerLauncher(adbClient);
        // onExit 绑定自身实例：旧 server 的迟到退出回调不得清掉新 launcher
        final ServerLauncher slFinal = sl;
        sl.launch(rip, tunnelPort, this::onServerLine, () -> {
            if (launcher == slFinal) {
                onServerExit();
            }
        });
        launcher = sl;
        launchTarget = rip + ":" + tunnelPort; // 监控循环切换判定用（黑洞 server 占位检测）
        launchCostMs = System.currentTimeMillis() - t0;
        log("✓ 拉起命令已下发（等待 server 出站连接 " + tunnelHost + ":" + tunnelPort + "）");
        renderState();
    }

    /**
     * 推流期锁组（S3 修正版）：
     * ①PARTIAL_WAKE_LOCK（CPU 唤醒先行）②FULL_LOW_LATENCY WifiLock（HIGH_PERF 在 10+ 废弃已移除）。
     * MTK 对纯 WifiLock 响应弱 → 叠加 50ms 微心跳（防固件 PS-Poll 休眠，见 HeartbeatGenerator）。
     */
    private void acquireWifiLocks() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && cpuWakeLock == null) {
                cpuWakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "carplay:host-cpu");
                cpuWakeLock.setReferenceCounted(false);
            }
            if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                cpuWakeLock.acquire();
            }
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                if (wifiLockLowLatency == null) {
                    // P19（专家 T12 方案 2）：LOW_LATENCY 在 MTK 上致 ARP 探测丢包 → NUD_FAILED
                    // 周期断流——降级 HIGH_PERF（CAM 模式，ARP 应答率 100%）
                    wifiLockLowLatency = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "carlink:hp");
                    wifiLockLowLatency.setReferenceCounted(false);
                }
                wifiLockLowLatency.acquire();
            }
            log("锁组已持有（PARTIAL_WAKE_LOCK + FULL_HIGH_PERF）");
        } catch (Exception e) {
            log("锁组获取失败: " + e.getMessage());
        }
    }

    private void releaseWifiLocks() {
        try {
            if (wifiLockLowLatency != null && wifiLockLowLatency.isHeld()) {
                wifiLockLowLatency.release();
            }
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) {
                cpuWakeLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 杀残留 server 进程：关 shell 流 ≠ 杀死 app_process（stdout EPIPE 检测不可靠，
     * 残留进程继续向接收端灌视频 → 多实例僵尸连接）。拉起/停止前 pkill + ps 兜底。
     */
    private void killZombieServers() {
        Diag.event("server", "killZombieServers() adbClient=" + (adbClient != null));
        if (adbClient == null) {
            return;
        }
        try {
            String cls = com.hchenpan.carplay.common.Protocol.SERVER_CLASS;
            String cmd = "pkill -f " + cls + ";"
                    + " for p in $(ps -A | grep -F " + cls + " | grep -v grep | awk '{print $2}');"
                    + " do kill -9 $p 2>/dev/null; done;"
                    + " echo done";
            String out = adbClient.shellSync(cmd);
            log("server 进程清理: " + out.trim());
        } catch (Exception e) {
            log("server 进程清理失败（继续执行）: " + e.getMessage());
        }
    }

    /** server stdout 分类：启动确认/错误/普通日志 */
    private void onServerLine(String line) {
        Diag.event("server", "onServerLine(line=" + (line == null ? "null" : line.length() + "B") + ")");
        boolean serverIdentity = line.contains("INFO: Device:"); // server 启动身份行（每次拉起恰一条）
        if (serverIdentity || line.contains("INFO:")) {
            if (state != State.STREAMING) {
                setState(State.STREAMING);
                log("✓ server 已启动并推流");
                micLinkUp = true; // 【4A-4】链路就绪：MicMonitor 触发开始放行
            }
            if (serverIdentity) {
                // 【4A-4/Q-J 4-3】每次 server 拉起都对账——快速重拉路径 state 始终 STREAMING
                //（不 setState），对账必须挂在身份行而非 state 迁移上（2026-12-11 4-3 实测修正）
                reconcileMicShadowOnRestream();
            }
        } else if (line.contains("ERROR") || line.contains("Exception")) {
            log("[srv][ERR] " + line);
            serverLogTailAppend(line);
            // F2（2026-12-06）：致命连接类错误 → 立即 reap。原缺陷：server 打完
            // ECONNREFUSED/UnknownHost 栈后若 onServerExit 丢失（02:44:58 实测），
            // launcher 永不置空 → 监控循环 19 个周期哑火（02:45:25 Relay 就绪后无发射）。
            if (line.contains("ECONNREFUSED") || line.contains("UnknownHostException")
                    || line.contains("ConnectException")) {
                Diag.event("server", "致命连接错误 → reap launcher（F2 防僵尸占位）");
                reapLauncherFatal();
            }
            return;
        }
        serverLogTailAppend(line);
        log("[srv] " + line);
    }

    /** F2 配套：关闭并置空 launcher（不动 adbClient——shellSync 同客户端线程安全未知） */
    private void reapLauncherFatal() {
        if (launcher != null) {
            try {
                launcher.close();
            } catch (Exception ignored) {
            }
            launcher = null; // 直接置空：onServerExit 迟到也不影响监控循环重拉
            if (fsmMode) {
                // 【doc/22 对齐 2026-12-08 修正】F2 触发条件 = server 连不上隧道（ECONNREFUSED
                // 27200 等）= 数据面（Relay）残缺——server-only 重拉必然复现同错误（22:31 实测
                // 1s 空转循环）。恢复 = LINK_LOST 事件 → FSM 全闭环（拆链→扫描→重新 join）。
                Diag.bp("F2.reap", "致命错误 reap → LINK_LOST 走 FSM 全闭环");
                fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
            }
        }
    }

    private void serverLogTailAppend(String line) {
        synchronized (serverLogTail) {
            serverLogTail.append(line).append('\n');
            if (serverLogTail.length() > 4096) {
                serverLogTail.delete(0, serverLogTail.length() - 4096);
            }
        }
        renderState();
    }

    /** server 进程退出：统一处理（发射决策归监控循环——按当前最优路径重拉，不拆 P2P 流程） */
    private void onServerExit() {
        micLinkUp = false; // 【4A-4】链路拆除：MicMonitor 触发放行关闭（0xF1 影子由 FSM 复位）
        String tail;
        synchronized (serverLogTail) {
            tail = serverLogTail.toString();
        }
        // Q-E 埋点（2026-12-06）：server 2-5min 周期性死亡原因未知（存活 30s→227s 递增），
        // 退出时带上 stdout 尾部 300 字符，定位静默退出的最后状态
        Diag.event("server", "onServerExit() userStopped=" + userStopped
                + " | stdout尾部: " + (tail.length() > 300
                ? tail.substring(tail.length() - 300).replace('\n', '¦') : tail.replace('\n', '¦')));
        launcher = null; // 监控循环依赖此置空重拉
        if (userStopped) {
            setState(State.STOPPED);
            log("server 已停止");
        } else if (fsmMode) {
            // FSM 模式：无监控循环，server 退出即原链路重拉（与 stepAuto 的 relay 分支等价）。
            // 拉起失败（5555 失效）由 selfConnectAndLaunchInner 的 fsmMode 分支转投 RUNTIME_5555_LOST
            setState(State.ERROR);
            Diag.bp("STREAM.server退出", "→ FSM 原链路重拉（自愈循环）");
            log("server 退出 → FSM 原链路重拉");
            executor.execute(() -> selfConnectAndLaunchInner(null));
        } else {
            setState(State.ERROR);
            log("server 退出 → 监控循环按当前路径重拉");
        }
    }

    // ── 阶段三：BLE 四元组 → specifier 入网 → LocalP2pRelay → 回环拉起（doc/15 §0.5 R1/R2）──

    /**
     * 蓝牙热点跳板（2026-12-04 v2，专家五轮结论整合）：
     * 凭证经 GATT read 特征到手后 → **WifiNetworkSuggestion 连热点**（专家 Q1：
     * suggestion 走 WifiConfigManager 正规托管，分配真实 networkId+BSSID，触发全局
     * NETWORK_STATE_CHANGED 广播——AdbDebuggingManager 认可与手动连接 100% 等效；
     * specifier 无 networkId 不触发广播 = 假开，实测 18:45 失败根因）。
     * → 连接自检（getNetworkId() != -1）→ adb_wifi_enabled 0→1 翻转（专家 Q5：
     * 无补偿状态机，失败时系统回写 0，必须强制上升沿）→ mDNS 绑热点网络组播（Q4）
     * → 自连 → 5555 固化（本开机周期永久存活）→ GATT hotspot_done。
     * 有 WRITE_SECURE（日常重启 95%）全自动；无权限（全新手机）通知引导拨开关 +
     * RSA 框点一次 + shell 内 pm grant 自授 → 此后永久全自动。
     */
    private void onJumpHotspotCreds(String ssid, String pwd) {
        if (fsmMode && fsm != null) {
            // 【M2 2026-12-08】FSM 模式：热点凭证到手 → 事件驱动（不直接连）
            fsmJumpSsid = ssid;
            fsmJumpPwd = pwd;
            Diag.bp("A-8/JUMP.凭证到手", "热点 ssid=" + ssid + " → H_JUMP_SOLIDIFYING");
            fsm.postEvent(HostStateMachine.EventType.HOTSPOT_CREDS_READY, ssid);
            return;
        }
        connectJumpHotspotViaSuggestion(ssid, pwd);
    }

    /** 跳板连接（既有已验证链提取）：suggestion 连 LOH + Q1 自检 + 激活链。
     *  FSM 模式由 connectHotspotAndSolidify 钩子调用；非 FSM 模式由 onJumpHotspotCreds 调用。 */
    private void connectJumpHotspotViaSuggestion(String ssid, String pwd) {
        if (tcpipResidentThisBoot || jumpNetworkRequested) {
            return;
        }
        jumpNetworkRequested = true;
        try {
            Diag.event("jump", "凭证据 GATT 到手 ssid=" + ssid + " → suggestion 连接热点");
            android.net.wifi.WifiManager wm =
                    (android.net.wifi.WifiManager) getSystemService(Context.WIFI_SERVICE);
            if (wm == null) {
                Diag.event("jump", "跳板失败：WifiManager 不可用");
                jumpNetworkRequested = false;
                return;
            }
            wm.removeNetworkSuggestions(new java.util.ArrayList<>()); // 清旧列表防冲突
            android.net.wifi.WifiNetworkSuggestion sug =
                    new android.net.wifi.WifiNetworkSuggestion.Builder()
                            .setSsid(ssid)
                            .setWpa2Passphrase(pwd)
                            .build();
            java.util.ArrayList<android.net.wifi.WifiNetworkSuggestion> list =
                    new java.util.ArrayList<>();
            list.add(sug);
            fsmJumpSuggestions = list; // 【M2】五步卸载需要（removeNetworkSuggestions）
            int res = wm.addNetworkSuggestions(list);
            Diag.event("jump", "addNetworkSuggestions 结果=" + res
                    + "（0=成功；首次弹系统通知需用户允许一次）");
            // suggestion 由系统调度连接（扫描命中 AP 即连）；注册 Wi-Fi 网络监听拿 Network
            // 对象 + 自检 Q1 判定（getNetworkId() != -1），确认后走激活链
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            AdbKeyManager.AdbCredentials cred = AdbKeyManager.ensure(this);
            fsmJumpNetCallback = new ConnectivityManager.NetworkCallback() { // 【M2】卸载五步需要引用
                @Override
                public void onAvailable(Network network) {
                    jumpNetwork = network;
                    // Q1 自检：connectionInfo 必须有合法 networkId/BSSID（suggestion 连接
                    // 需系统完成 DHCP/IP 分配，延迟 300ms 再激活链稳妥——专家 Q5 时序）
                    mainHandler().postDelayed(() -> {
                        android.net.wifi.WifiInfo info = wm.getConnectionInfo();
                        boolean valid = info != null && info.getNetworkId() != -1
                                && info.getBSSID() != null;
                        Diag.event("jump", "热点网络 available handle=" + network
                                + " Q1自检(networkId=" + (info == null ? -1 : info.getNetworkId())
                                + ")=" + (valid ? "PASS" : "FAIL"));
                        if (!valid) {
                            return; // 等 onAvailable 之外的连接事件，激活链不启动
                        }
                        notifyEnableWirelessDebugging(); // 无权限场景的用户引导
                        executor.execute(() -> runJumpActivation(cred, network));
                    }, 300);
                }

                @Override
                public void onLost(Network network) {
                    // 重置在途标记（00:38 实测：热点 300s 窗口到期 onLost 后标记卡 true，
                    // 重试循环的 suggestion 全部被幂等保护拦截 → 跳板死锁）
                    jumpNetworkRequested = false;
                    jumpNetwork = null;
                    Diag.event("jump", "热点网络丢失 → 重置在途标记（允许下轮重试）");
                    if (fsmOffloadHandle != null) {
                        fsmOffloadHandle.notifyOnLostReceived(); // 【M2】卸载五步：onLost 触发冷却
                    }
                }
            };
            cm.registerNetworkCallback(req, fsmJumpNetCallback, new Handler(getMainLooper()));
            // suggestion 兜底自检：30s 内系统未完成连接 → 重启扫描形成重试循环
            //（jumpMode 命中走 GATT 分支会 stopScan——无重启路径则跳板死锁，00:23 实测）
            mainHandler().postDelayed(() -> {
                if (jumpNetwork == null) {
                    Diag.event("jump", "30s 未检测到热点网络（suggestion 未生效？"
                            + "首次需点系统通知'允许'）→ 重启扫描重试");
                    jumpNetworkRequested = false;
                    if (bleClient != null) {
                        bleClient.start(); // 重启扫描：下轮命中重新走 GATT→suggestion
                    }
                }
            }, 30_000);
        } catch (Exception e) {
            Diag.event("jump", "跳板流程异常: " + e);
            jumpNetworkRequested = false;
        }
    }

    /** 激活链（v2）：有 WRITE_SECURE → 0→1 强制上升沿（专家 Q5）自动起监听；
     *  无权限（全新手机）→ 跳过写入不中断，mDNS 轮询等用户手动拨开关（通知已引导，
     *  热点网络有效时拨开关有效——用户实测 2026-12-04）。其余同链。 */
    private void runJumpActivation(AdbKeyManager.AdbCredentials cred, Network hotspotNet) {
        // F4a（2026-12-06）：5555 已驻留 → 激活链无意义直接短路。tcpip 切换后无线调试
        // TLS 监听已随 adbd 重启消失（实测），mDNS 永不可能命中；原缺陷：手动固化后
        // hotspotJumpPending 残留，激活链照跑且窗口结束无间隔重入 → 220ms/轮 ×80+ 轮
        // 自旋（02:42:48-57 实测）+ 重复翻转 adb_wifi_enabled + 重复 hotspot_open。
        if (tcpipResidentThisBoot) {
            Diag.event("jump", "runJumpActivation 入口: 5555 已驻留 → 激活链短路（F4a）");
            clearJumpStateOnResident();
            return;
        }
        Diag.event("jump", "runJumpActivation(credHash=" + System.identityHashCode(cred)
                + ", hotspotNet=" + hotspotNet + ") 激活链启动");
        // 【doc/28 审计 2026-12-08】轮末开关门控状态：
        // everOn = 本窗口内曾见 adb_wifi_enabled=1（自身翻转成功或用户手拨）
        // gatedOff = 曾开现关（系统回写清零/用户关闭）→ 监听不可能存在 → 停止本窗口扫描，
        //   不再空转剩余轮次（实测竞态：单轮 5~20s × 8 轮 + 30s 冷却续期 = 无限空转）
        boolean everOn = false;
        boolean gatedOff = false;
        try {
            // Q5 修正：无补偿状态机——写 1 失败时系统回写 0 且网络恢复后不自动补。
            // 强制 0→1 上升沿触发 onChange 评估（此时已确认热点网络有效）。
            // 无 WRITE_SECURE 时 SecurityException → 不中断，走用户手动拨开关路径。
            boolean hasSec = checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (hasSec) {
                int before = android.provider.Settings.Global.getInt(getContentResolver(),
                        "adb_wifi_enabled", -1);
                Diag.bp("A-14/JUMP.adbwifi翻转", "翻转前=" + before + "（Q5：必须 0→1 上升沿）");
                Diag.event("jump", "激活翻转: 翻转前 adb_wifi_enabled=" + before);
                if (before == 1) {
                    // 端口churn 修复（2026-12-06）：已开启时严禁重翻转——每次 0→1 重启监听
                    // 并换随机端口，用户刚从屏幕读的端口立即失效（15:31-15:32 实测 34399
                    // ECONNREFUSED）。监听已在有效网络上运行，保端口稳定优先。
                    Diag.event("jump", "激活翻转: 已为 1 → 跳过翻转（保端口稳定）");
                } else {
                    try {
                        android.provider.Settings.Global.putInt(getContentResolver(),
                                "adb_wifi_enabled", 0);
                        Thread.sleep(200);
                    } catch (Exception ignored) {
                    }
                    android.provider.Settings.Global.putInt(getContentResolver(),
                            "adb_wifi_enabled", 1);
                    int after = android.provider.Settings.Global.getInt(getContentResolver(),
                            "adb_wifi_enabled", -1);
                    if (after == 1) {
                        everOn = true; // 【门控】翻转成功即视为"曾开"——后续被清零即触发停止
                    }
                    Diag.event("jump", "激活翻转: 0→1 完成翻转后=" + after
                            + (after == 0 ? "（⚠ 被系统回写 0）" : "（保持 1 ✓）")
                            + "——TLS 监听应在此后数秒内起");
                }
            } else {
                Diag.event("jump", "无 WRITE_SECURE → 等待用户手动拨无线调试开关"
                        + "（热点网络有效，拨开关有效——通知已引导，轮询窗口 105s）");
            }
            for (int round = 0; round < 8 && !tcpipResidentThisBoot; round++) {
                // 【M2 三版 2026-12-08】每轮：属性 1s → 三层漏斗（doc/23：L1 mDNS-QU →
                // L2 /proc uid=2000 → L3 127.0.0.1 并发嗅探）→ 候选逐个 TLS 试连分类。
                Diag.bp("A-16/JUMP.轮询", "round " + (round + 1) + "/8：属性 1s → 三层漏斗 → 候选试连");
                Diag.event("jump", "激活轮询 round " + (round + 1)
                        + "/8: Q-A 属性+三层漏斗");
                int tlsPort = SysProps.pollTlsPort(1_000);
                String scanHit = tlsPort > 0 ? "127.0.0.1:" + tlsPort : "";
                if (scanHit.isEmpty()) {
                    // 【M2 主路径】三层漏斗（doc/23）：L1 mDNS-QU → L2 /proc uid=2000
                    // → L3 127.0.0.1 并发嗅探。候选逐个 TLS 试连分类（连接端口 vs 配对端口）。
                    List<Integer> candidates = AdbPortHunter.huntPorts(AdbPortHunter.SERVICE_CONNECT);
                    for (int cPort : candidates) {
                        Diag.bp("A-16.候选试连", "127.0.0.1:" + cPort + " → LocalAdbClient TLS 握手");
                        try {
                            LocalAdbClient probe = LocalAdbClient.connect("127.0.0.1", cPort, cred);
                            probe.close();
                            Diag.bp("A-16.候选确认", "127.0.0.1:" + cPort + " = TLS 连接端口");
                            scanHit = "127.0.0.1:" + cPort;
                            break;
                        } catch (Exception pe) {
                            Diag.bp("A-16.候选排除", "127.0.0.1:" + cPort + " "
                                    + pe.getClass().getSimpleName() + "（可能=配对端口/未信任）");
                        }
                    }
                }
                if (scanHit.isEmpty()) {
                    scanHit = LocalAdbPortScanner.scanAndClassify(this, cred, 15_000)[LocalAdbPortScanner.TLS];
                    if (!scanHit.isEmpty()) {
                        Diag.bp("A-16.扫描命中", scanHit);
                    }
                }
                if (scanHit.isEmpty()) {
                    // 【doc/28 门控 2026-12-08】轮末检查无线调试开关——监听只可能在开关为 1 时
                    // 存在（且只绑 wifi 接口 IP）。曾开现关 = 系统回写清零/用户关闭 → 剩余轮次
                    // 必然全空，立即停止本窗口（继续扫只会空转 5~20s/轮 × N 轮 + 30s 冷却续期）。
                    // cur==0 且从未见 1（无 WRITE_SECURE 手拨等待期）→ 继续扫等用户拨开关。
                    int adbWifiNow = android.provider.Settings.Global.getInt(
                            getContentResolver(), "adb_wifi_enabled", -1);
                    if (adbWifiNow == 1) {
                        everOn = true;
                    } else if (everOn) {
                        Diag.bp("A-16.开关门控", "round " + (round + 1) + "/8: adb_wifi_enabled="
                                + adbWifiNow + "（曾开现关）→ 无线调试已关，监听不可能存在 → 停止本窗口扫描"
                                + "（跳过剩余 " + (7 - round) + " 轮，回 FSM/续期收敛）");
                        gatedOff = true;
                        break;
                    }
                    Diag.event("jump", "激活轮询 round " + (round + 1) + ": 未命中（继续）"
                            + " adb_wifi_enabled=" + adbWifiNow + " everOn=" + everOn);
                    continue;
                }
                String[] hp = scanHit.split(":");
                Diag.event("jump", "激活轮询 round " + (round + 1)
                        + ": Q-A 命中 adbd " + scanHit + " → 自连固化 5555");
                Diag.bp("A-17/JUMP.端口命中", "round " + (round + 1) + " " + scanHit + " → TLS 自连");
                LocalAdbClient c = LocalAdbClient.connect(hp[0], Integer.parseInt(hp[1]), cred);
                if (ensureTcpipResident(c, hp[0], Integer.parseInt(hp[1]))) {
                    c.close();
                    LocalAdbClient c2 = reconnectAfterTcpip(cred);
                    if (c2 != null) {
                        if (adbClient != null) {
                            adbClient.close();
                        }
                        adbClient = c2;
                    }
                } else if (adbClient != null) {
                    adbClient.close();
                }
                adbClient = null;
                // 【M2 2026-12-08】FSM 模式：固化成功 → SOLIDIFY_SUCCESS + 五步卸载
                if (fsmMode && fsm != null) {
                    tcpipResidentThisBoot = true;
                    prefs.edit().putBoolean("everPaired", true).apply();
                    if (bleClient != null) {
                        bleClient.setJumpMode(false);
                        bleClient.writeCtrl("hotspot_ready"); // BLE 兜底（GATT 会话仍活；P11 已验证）
                    }
                    Diag.bp("A-18/JUMP.固化成功", "tcpip 5555 驻留 ✓ → 五步卸载（带内 27186 + BLE 兜底）");
                    fsmOffloadHandle = HotspotOffloadHelper.sendReadyAndOffload(
                            this, jumpNetwork, fsmJumpSuggestions, fsmJumpNetCallback, fsm);
                    fsm.postEvent(HostStateMachine.EventType.SOLIDIFY_SUCCESS, null);
                    return;
                }
                // 跳板完成：5555 已固化 → 通知车机关热点（用户协议终态）。
                // F5（2026-12-06）：中央路径 clearJumpStateOnResident 已在 ensureTcpipResident
                // 内处理过则此处跳过（hotspotJumpPending 已为 false），防重复 hotspot_done。
                if (bleClient != null && hotspotJumpPending) {
                    bleClient.writeCtrl("hotspot_ready"); // P11（2026-12-06）：改发 hotspot_ready——车机处理器只认 close/ready，
                    // hotspot_done 被静默忽略导致热点悬空 300s（14:56-14:59 实测）
                    bleClient.setJumpMode(false);
                    bleClient.start(); // 重启扫描：命中恢复的 GO 广播 → 正式入网
                }
                hotspotJumpPending = false;
                log("✓ 跳板完成：5555 已固化，已通知车机关热点");
                Diag.event("jump", "跳板完成:5555固化+hotspot_done已发");
                return;
            }
            // 【doc/28 门控 2026-12-08】开关被关（曾开现关）导致的提前退出：**不续期**——
            // 续期重开窗口后 everOn 局部变量重置，会再空转一个 8 轮；收敛路径 = 回 FSM
            // 扫描（H_JUMP_SOLIDIFYING 200s 看门狗超时兜底 / 车机热点 600s 兜底关热点），
            // 用户重新拨开关或重新触发跳板时自然重走激活链。
            if (gatedOff) {
                Diag.bp("JUMP.门控退出", "无线调试已关 → 本窗口收敛（不续期），回 FSM 扫描");
                if (bleClient != null) {
                    bleClient.start(); // 重启扫描：等下一命中/重新触发
                }
                return;
            }
            Diag.bp("JUMP.窗口结束", "15 轮耗尽（105s）——P13b 重探 5555");
            Diag.event("jump", "跳板激活窗口结束（未检测到无线调试开启）");
            // P13b（2026-12-06）：窗口期并行路径（PC 注入/手动）可能已固化 5555——
            // 续期前重探，存活则清跳板态（发 hotspot_ready）收尾，不再续期
            try {
                LocalAdbClient c0 = connectSelf5555(cred);
                c0.close();
                tcpipResidentThisBoot = true;
                Diag.event("jump", "窗口结束重探: 5555 存活（并行已固化）→ 清跳板态收尾（P13b）");
                clearJumpStateOnResident();
                return;
            } catch (Exception ignored) {
                // 5555 不可达 → 正常续期
            }
            // 循环续期（00:43 实测断点）：窗口结束但热点可能还连着（300s 兜底 > 105s 窗口）
            // ——此时扫描已死且 onAvailable 不会再触发 → 热点在则重开激活窗口，不在则重启扫描
            if (jumpNetwork != null) {
                // F4b（2026-12-06）：30s 冷却再重开窗口——原 executor.execute 立即重入
                // 无任何间隔（220ms/轮自旋 80+ 轮实测）。postDelayed 到主线程再回 executor，
                // 不阻塞共享线程池。
                Diag.bp("F4b.冷却", "30s 后重开激活窗口（防自旋）");
                Diag.event("jump", "激活窗口结束 → 30s 冷却后重开（F4b 防自旋）");
                mainHandler().postDelayed(() -> executor.execute(
                        () -> runJumpActivation(cred, jumpNetwork)), 30_000);
            } else if (bleClient != null) {
                bleClient.start(); // 热点已关：重启扫描走完整重试（命中→GATT→suggestion）
            }
        } catch (Exception e) {
            Diag.event("jump", "跳板激活异常: " + e);
        }
    }

    /** 跳板热点 specifier 请求在途标记（防重复 requestNetwork） */
    private volatile boolean jumpNetworkRequested;
    /** 跳板热点网络（NetworkCallback onAvailable 捕获；激活链 mDNS 绑定用） */
    private volatile Network jumpNetwork;

    /** 配对 UI 取热点网络（无线调试 6 位码配对：mDNS 查 _adb-tls-pairing 需绑热点网络） */
    public static Network getJumpNetwork() {
        HostService s = sInstance;
        return s == null ? null : s.jumpNetwork;
    }

    /**
     * 【doc/56 指令 3】配对完成 → FSM 解锁：H_NEED_PAIRING --PAIRING_DONE--> H_P2P_CONNECTING
     * （重走直连固化；GO 网络全程在线）。非 FSM 模式 no-op（旧静态入口互不干扰）。
     */
    public static void notifyPairingDone() {
        HostService s = sInstance;
        if (s != null && s.fsmMode && s.fsm != null) {
            Diag.bp("APP.PAIRING_DONE", "配对成功 → 投递 PAIRING_DONE（解锁 H_NEED_PAIRING）");
            s.fsm.postEvent(HostStateMachine.EventType.PAIRING_DONE, null);
        }
    }

    /** 配对成功后立即重跑激活链（免等下一轮窗口；RSA/配对信任已建立，直连闭环） */
    public static void triggerJumpActivation() {
        HostService s = sInstance;
        if (s == null || s.jumpNetwork == null) {
            return;
        }
        Diag.event("jump", "配对成功 → 立即重跑激活链");
        s.executor.execute(() -> {
            try {
                s.runJumpActivation(AdbKeyManager.ensure(s), s.jumpNetwork);
            } catch (Exception e) {
                Diag.event("jump", "配对后激活链异常: " + e);
            }
        });
    }

    /** 跳板活跃判定（MainActivity 配对成功后分流：跳板走激活链，常规走 connect） */
    public static boolean isJumpHotspotActive() {
        HostService s = sInstance;
        return s != null && (s.hotspotJumpPending || s.jumpNetworkRequested || s.jumpNetwork != null);
    }

    /** 单次 mDNS 查询本机 adbd（阻塞 ~6s，可绑热点网络），返回 [host, port] 或 null */
    private String[] mdnsQueryBlocking(Network bindNet) {
        final java.util.concurrent.SynchronousQueue<String[]> q =
                new java.util.concurrent.SynchronousQueue<>();
        new MdnsAdbDiscovery(this).discover(MdnsAdbDiscovery.TYPE_CONNECT, bindNet,
                new MdnsAdbDiscovery.Callback() {
                    @Override
                    public void onResolved(String host, int port) {
                        Diag.event("mdns", "discover onResolved " + host + ":" + port);
                        try {
                            q.put(new String[]{host, String.valueOf(port)});
                        } catch (Exception ignored) {
                        }
                    }

                    @Override
                    public void onFailed(String reason) {
                        Diag.event("mdns", "discover onFailed: " + reason);
                        try {
                            q.put(null);
                        } catch (Exception ignored) {
                        }
                    }
                });
        try {
            String[] r = q.poll(8, java.util.concurrent.TimeUnit.SECONDS);
            Diag.event("mdns", "mdnsQueryBlocking 结果=" + (r == null ? "null（8s 超时/失败）"
                    : r[0] + ":" + r[1]) + " bindNet=" + bindNet);
            return r;
        } catch (InterruptedException e) {
            Diag.event("mdns", "mdnsQueryBlocking 被中断");
            return null;
        }
    }

    /** 跳板提示：手机通知栏引导用户开启无线调试 */
    private void notifyEnableWirelessDebugging() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            Notification notif = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("无路由器模式：最后一步")
                    .setContentText("请在 设置→开发者选项→无线调试 中打开开关（60 秒内完成）")
                    .setOngoing(true).build();
            nm.notify(2001, notif);
        } catch (Exception ignored) {
        }
    }

    /** P2P 入网就绪统一处理（v3 WifiP2pManager / v2 specifier 共用；network 可为 null=v3 模式） */
    private void onP2pReady(Network network, String goIp, int dataPort) {
        p2pActive = true;
        p2pJoining = false;
        specifierRetries = 0;
        // 【doc/27 2026-12-08】shell 直连路径下 p2pClient 未初始化（无 WifiP2pManager 会话）
        // ——本机 IP 以 wlan0 实测值为准，p2pClient 仅为日志增强，null 安全降级
        String myIp = p2pClient != null ? p2pClient.myIpv4() : readWlan0Ipv4Safe();
        log("✓ P2P 入网成功 本机P2P IP=" + myIp + " GO=" + goIp
                + " 模式=" + (network == null ? "v3(WifiP2pManager)" : "v2(specifier)"));
        if (network != null) {
            Diag.event("host", "specifier入网 ✓ handle=" + network.getNetworkHandle());
        } else {
            Diag.event("host", "v3入网 ✓（无 NetworkAgent——MtkWifiService 无从回收）");
        }
        Diag.netSnapshot(HostService.this); // 入网瞬间网络全景（拆网对照基线）
        heartbeatDst = goIp;
        // P23（2026-12-06）：重连后强制重建微心跳 socket——旧 socket 绑定旧 Network
        //（mark 失效后 send 静默失败被吞），50ms 心跳停发 → 车机侧 NUD 30s STALE
        //（车机 ip monitor 实锤 STALE→PROBE 链）→ NUD_FAILED 级联放大断流
        heartbeatSocket = null;
        hbFailStreak = 0;
        startP2pRelay(network, goIp, dataPort);
        // 专家方案一：毫秒级窗口内预拨 TCP 保活（双向 Ping/Pong 刷 NUD_REACHABLE，
        // 抢在 IpReachabilityMonitor 3-5 秒 NUD_FAILED 判定前）
        // 专项二终局：keepalive 绑定分流（Network 存在走 Network.bindSocket，v3 走 SO_BINDTODEVICE）
        tcpKeepAlive.start(network, goIp);
        // P19（专家 T12 方案 1）：静态 ARP 绑定 GO 网关——NUD 永久化，根治 27s 周期断流。
        // 等 keepalive 首连完成 ARP 解析后，经本地 shell 通道（5555 自连，uid 2000 豁免）
        // 执行 ip neigh replace ... nud permanent。失败自动降级（原行为不变）。
        mainHandler().postDelayed(() -> executor.execute(() -> applyStaticArp(goIp)), 3_000);
        // P21（专家 T13 绕过 1）：压制 Android 11 周期性后台扫描——嫌疑 1 头号机制：
        // WifiConnectivityManager 每 20-30s 全信道扫描 → MTK 驱动离信道切信道 →
        // TX Ring 挂起卡死（对端为软 GO 无 NoA 协商）。上车投屏期间不需要系统扫描
        try {
            android.provider.Settings.Global.putInt(getContentResolver(),
                    "wifi_scan_always_enabled", 0);
            android.provider.Settings.Global.putInt(getContentResolver(),
                    "wifi_supplicant_scan_interval_ms", 3_600_000);
            Diag.event("host", "P21: 后台扫描压制已写入（scan_always=0, supplicant_scan=1h）");
        } catch (Exception e) {
            Diag.event("host", "P21 扫描压制写入失败: " + e);
        }
        mainHandler().removeCallbacks(heartbeatTask);
        mainHandler().post(heartbeatTask); // S3：50ms 微心跳启动
        // 5555 前置固化已在 onBleCreds（入网前 STA 环境）完成；此处不加激活逻辑
        // 发射决策归监控循环（单点所有者）：下一周期自动回环拉起。
        // 跳板走 BLE GATT 通道——首次命中已停扫描，jumpMode 下必须重启扫描才能进跳板分支
        if (hotspotJumpPending) {
            mainHandler().postDelayed(() -> {
                if (bleClient != null) {
                    bleClient.start();
                }
            }, 1000);
        }
    }

    private void onBleCreds(String ssid, String pwd, String goIp, int dataPort) {
        // MTK 的 STA autojoin 又会在 3-6s 内拆掉 specifier 网络——无线调试监听随切网反复生死，
        // 激活链（写1→监听→mDNS→自连，5-10s）在窗口内必败。正解 = 入网前 STA 还在时完成固化：
        // 此时监听绑 STA IP，mDNS/自连走标准 Wi-Fi 环境；tcpip 5555 为全接口监听，
        // 之后 specifier 切网/拆除均不影响。失败回滚标记，下一轮 BLE 命中重试。
        if (!tcpipResidentThisBoot && !hotspotJumpPending) {
            // hotspotJumpPending 已置位时跳过激活链（无有效 Wi-Fi 必败，10s mDNS 纯浪费
            //——跳板 suggestion 连上热点后由 runJumpActivation 的 0→1 翻转完成激活）
            tcpipResidentThisBoot = true;
            try {
                String[] r = tryActivateWirelessDebugging();
                if (r == null) {
                    tcpipResidentThisBoot = false; // 失败回滚（权限缺失/mDNS 未发现）
                } else {
                    AdbKeyManager.AdbCredentials cred = AdbKeyManager.ensure(this);
                    LocalAdbClient c = LocalAdbClient.connect("127.0.0.1",
                            Integer.parseInt(r[1]), cred);
                    log("✓ 前置自连成功（127.0.0.1:" + r[1] + "）");
                    Diag.event("host", "前置激活:自连成功 port=" + r[1]);
                    if (ensureTcpipResident(c, "127.0.0.1", Integer.parseInt(r[1]))) {
                        c.close();
                        LocalAdbClient c2 = reconnectAfterTcpip(cred);
                        if (c2 != null) {
                            if (adbClient != null) {
                                adbClient.close();
                            }
                            adbClient = c2;
                            log("✓ 5555 已固化驻留—— specifier 切网无影响，进入入网流程");
                        } else {
                    Diag.event("host", "前置激活:5555固化 ✓");
                            tcpipResidentThisBoot = false;
                        }
                    } else {
                        if (adbClient != null) {
                            adbClient.close();
                        }
                        adbClient = c;
                        log("✓ 5555 驻留就绪");
                    }
                }
            } catch (Exception e) {
                log("⚠ 前置激活失败: " + e);
                Diag.event("host", "前置激活:失败（回滚重试）");
                tcpipResidentThisBoot = false;
            }
        }
        // 用户协议（2026-12-04）：无 5555 时先走蓝牙热点跳板，不入网。
        // 原因：specifier 入网成功会停掉 BLE 扫描，跳板广播（车机 flag=1 凭证）永远收不到
        // ——入网与跳板互斥，5555 固化后下一轮命中自动恢复正式流程。
        // 2026-12-04 专家漏洞一采纳（跳板 v2）：jumpMode 时短路跳过 specifier 入网——
        // ①入网后 300ms~6s 被 MTK 拆（GO 网络 TCP 死路已废）②GO 与 LocalOnlyHotspot
        // 共存时广播被抑制。跳板全流程走 BLE GATT + suggestion 连热点，不入网；
        // 5555 固化后 bleClient.start() 重启扫描 → 重新命中 → 正常入网。
        if (hotspotJumpPending && !tcpipResidentThisBoot) {
            p2pJoining = false;
            log("⏸ 暂缓入网：5555 未固化，跳板流程接管（扫描保持活跃）");
            Diag.event("host", "跳板pending → 暂缓入网保扫描（v2）");
            if (bleClient != null) {
                bleClient.start(); // 重启扫描：jumpMode 已置位，下轮命中走 GATT 跳板
            }
            return;
        }
        if (p2pClient == null) {
            p2pClient = new PhoneP2pClient(this);
        }
        String bssid = p2pClient.deriveBssid(ssid);
        log("BSSID 推导: " + (bssid != null ? bssid : "未找到（退 SSID 匹配，可能弹窗一次）"));
        // F6（2026-12-06）：入网请求在途置位——原 p2pJoining 只有 =false 赋值从未置 true
        // （全文件 grep 实证），"防监控循环竞争发射"守卫是死代码：02:44:58 的 server
        // 拉起就发生在 specifier 入网请求期间。回调处（onReady/onLost/onUnavailable）回 false。
        p2pJoining = true;
        p2pJoiningTs = System.currentTimeMillis();
        Diag.event("p2p", "p2pJoining=true（入网请求在途，90s 看门狗生效）");
        // 专项二（2026-12-04）：入网方式开关——v3=WifiP2pManager.connect 直连（无
        // NetworkAgent，MtkWifiService 无从回收，数据面 p2p 源 IP 绑定）；v2=specifier
        // （伴生网络被回收，20~139s 死亡循环）。
        // v3 默认关闭：DT50 首测 connect 确定性失败 reason=0（<50ms，非 busy），需系统侧
        // 日志定位（WifiP2pServiceImpl connect 校验链）——下次专项。v2 specifier 保底可用。
        if (prefs.getBoolean("p2pV3", true)) {
            p2pClient.connectViaP2pManager(ssid, pwd, new PhoneP2pClient.Listener() {
                @Override
                public void onReady(Network network) {
                    onP2pReady(network, goIp, dataPort);
                }

                @Override
                public void onLost() {
                    p2pJoining = false;
                    log("P2P 链路丢失 → 回落 BLE 发现循环");
                    p2pLostInternal();
                }

                @Override
                public void onUnavailable() {
                    if (p2pActive) {
                        log("忽略迟到的 onUnavailable（网络已入网存活）");
                        return;
                    }
                    specifierRetries++;
                    p2pJoining = false;
                    log("v3 入网超时（第 " + specifierRetries + " 次）→ 应用带前台+亮屏重试");
                    bringAppToFront();
                    p2pLostInternal();
                }
            });
            return;
        }
        p2pClient.connect(ssid, pwd, bssid, new PhoneP2pClient.Listener() {
            @Override
            public void onReady(Network network) {
                onP2pReady(network, goIp, dataPort);
            }

            @Override
            public void onLost() {
                p2pJoining = false;
                log("P2P 链路丢失 → 回落 BLE 发现循环");
                p2pLostInternal();
            }

            @Override
            public void onUnavailable() {
                // 竞态防护（2026-12-03 实测）：60s 窗口的迟到 onUnavailable 会把「已入网成功
                // 的活网络」release 掉（p2pLostInternal→release→系统拆网→入网循环风暴）
                if (p2pActive) {
                    log("忽略迟到的 onUnavailable（该请求网络已入网成功并存活）");
                    return;
                }
                // Android 10/11：specifier 确认框只对前台应用弹出；首配时 App 在后台=静默拒绝。
                // 把 MainActivity 带到前台 + 亮屏后重试（白名单建立后 onAvailable 即成功，不再进此路径）
                specifierRetries++;
                p2pJoining = false;
                log("specifier 入网超时（第 " + specifierRetries + " 次）→ 应用带前台+亮屏重试");
                bringAppToFront();
                p2pLostInternal(); // 内部会重启 BLE 发现 → 自动重发 specifier
            }
        });
    }

    private void startP2pRelay(Network network, String goIp, int dataPort) {
        if (p2pRelay != null) {
            p2pRelay.stop();
        }
        // 【doc/27 2026-12-08】shell 直连路径 p2pClient 为 null（无 WifiP2pManager 会话）
        // ——Network 供应器 null 安全降级：v3 模式 network 本可为 null（Relay 内部不绑定）
        java.util.function.Supplier<android.net.Network> netSupplier =
                p2pClient != null ? p2pClient::currentNetwork : () -> null;
        // 专项二终局：Relay 绑定分流（Network 存在走 Network.bindSocket，v3 走 SO_BINDTODEVICE）
        p2pRelay = new LocalP2pRelay(netSupplier, goIp, dataPort, RELAY_PORT,
                new LocalP2pRelay.StatusListener() {
                    @Override
                    public void onClientConnected(int connId) {
                        log("Relay#" + connId + " 客户端接入（server ↔ 车机）");
                    }

                    @Override
                    public void onClientDisconnected(int connId) {
                        log("Relay#" + connId + " 客户端断开");
                    }

                    @Override
                    public void onFatalBindError(String lastReason) {
                        Diag.bp("F-A2.Relay死亡", "连续 bind/connect 失败 → " + lastReason);
                        Diag.event("relay", "Relay连续bind失败 → p2pLostInternal（方案B）: " + lastReason);
                        if (fsmMode && fsm != null) {
                            // 【doc/22 对齐】FSM 模式：Relay 管线死亡 = LINK_LOST 事件（拆链退扫描重走闭环）
                            fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
                            return;
                        }
                        executor.execute(() -> p2pLostInternal());
                    }
                });
        p2pRelay.start();
        Diag.event("relay", "Relay启动 127.0.0.1:" + RELAY_PORT + " → " + goIp + ":" + dataPort);
        log("LocalP2pRelay 启动 127.0.0.1:" + RELAY_PORT + " → " + goIp + ":" + dataPort);
    }

    /**
     * 5555 驻留 + WRITE_SECURE_SETTINGS 自授权（重启自愈链，2026-12-03 实测）：
     * ①pm grant 经 shell uid 通道自授（T3/T4"Urovo 忽略写入"系当年 app 无权限误判——shell 写实测生效）
     * ②非 5555 连接（无线调试动态端口）→ 切 tcpip:5555，本连接随 adbd 重启断开 → 调用方须重连 127.0.0.1:5555
     * ③tcpip 切换后系统自动清无线调试开关/监听（实测）→ 弹窗与状态栏图标隐患一并消除
     *
     * @return true = 已切换，当前 client 已失效
     */
    /**
     * F5（2026-12-06）：5555 驻留达成即清跳板态——手动固化路径同样生效。
     * 原缺陷：只有 mDNS 命中路径（runJumpActivation 尾部）发 hotspot_done，
     * 用户手动输端口固化后 hotspotJumpPending 残留 + jumpMode 不退 → 激活链自旋 +
     * 二次 hotspot_open → 车机热点#2 悬空 5 分钟（02:42-02:48 实测）。
     * 车机对重复 hotspot_done 幂等（GO 复用快速路径实证）。
     */
    private void clearJumpStateOnResident() {
        if (fsmMode && fsm != null) {
            // 【M2 2026-12-08】FSM 模式：固化通知/扫描重启由五步卸载链负责（旧 notify 路径弃用）
            Diag.bp("JUMP.旧清场跳过", "clearJumpStateOnResident fsmMode（五步卸载接管）");
            hotspotJumpPending = false;
            return;
        }
        if (!hotspotJumpPending) {
            return;
        }
        Diag.event("jump", "5555 已驻留 → 清跳板态：hotspot_done + setJumpMode(false) + 重启扫描（F5）");
        log("✓ 5555 已固化 → 通知车机关闭跳板热点");
        if (bleClient != null) {
            bleClient.writeCtrl("hotspot_ready"); // P11（2026-12-06）：车机处理器只认 close/ready，
            // hotspot_done 被静默忽略导致热点悬空 300s（14:56-14:59 实测）
            bleClient.setJumpMode(false);
            bleClient.start(); // 重启扫描：命中恢复的 GO 广播 → 正式入网
        }
        hotspotJumpPending = false;
    }

    /**
     * 【doc/29 2026-12-09 本机 TLS 端口发现与固化】无线调试开关开着时，adbd 的动态
     * TLS connect 端口正在本机监听（ss 实证 *:41851，含环回）——L2 /proc 读 uid=2000
     * 监听端口（ms 级）→ 候选逐个 127.0.0.1 TLS 试连（12-07 配对建立的密钥信任持久）
     * → 命中即 ensureTcpipResident 切 tcpip:5555 固化 → 重连验证。
     * 这是 B-2 跳板的前置快路径：无线调试开着时跳过 LOH 全流程（GO 守卫拒也无所谓）。
     *
     * @return true=已固化（5555 驻留或等效 shell 通道建立）；false=未命中（走跳板）
     */
    /**
     * 【doc/29 轻量版 2026-12-09】端口发现 + TLS 自连 + 固化：
     * L0 NsdManager（19ms 实测命中）-> L1 mDNS 自查询（31ms 实测命中）-> 候选去重
     * -> TLS 试连（目标=wlan0 IP，127.0.0.1 被 E4 隔离挂 2.4s/个 已剔除）
     * -> ensureTcpipResident 切 5555 -> reconnect 验证。
     * L2 /proc（app 域被拦）与 L3 环回嗅探（E4 隔离）已实证无贡献，移除。
     */
    /**
     * 【doc/34-P1 2026-12-09 三态分类版】轻量发现（L0 NSD + L1 mDNS，跳过 L2/L3——
     * app 域被拦/E4 隔离已实证无贡献）+ TLS 试连（wlan0 目标）+ 三态判定：
     * TLS_TRUSTED（握手成功+固化）/ NEED_PAIRING（AdbPairingRequiredException——首装信号）/
     * WIRELESS_OFF（L0/L1 空=wifi 未连或无线调试关）。全程蓝图埋点，**零行为变化**
     *（失败仍 return false 走跳板——P1 仅观测）。
     */
    /** 跳板灰度调试开关接收器（doc/56 指令 1；仅 debug 构建响应，生产构建忽略） */
    private android.content.BroadcastReceiver jumpToggleReceiver;

    private void registerJumpToggleReceiver() {
        if (jumpToggleReceiver != null) {
            return;
        }
        jumpToggleReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                boolean debuggable = (getApplicationInfo().flags
                        & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
                if (!debuggable) {
                    Diag.bp("JUMP.灰度", "TOGGLE_JUMP 收到但非 debug 构建 → 忽略");
                    return;
                }
                boolean disable = !"on".equals(intent.getStringExtra("state"));
                jumpDisabled = disable;
                prefs.edit().putBoolean("jumpDisabled", disable).apply();
                Diag.bp("JUMP.灰度", "TOGGLE_JUMP state=" + intent.getStringExtra("state")
                        + " → jumpDisabled=" + disable + "（prefs 持久化，下轮 FSM 分支生效）");
            }
        };
        android.content.IntentFilter toggleFilter =
                new android.content.IntentFilter("com.hchenpan.carplay.host.TOGGLE_JUMP");
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            // targetSdk 37：Android 14+ 设备上非受保护广播必须显式声明导出性，
            // 否则 registerReceiver 直接 SecurityException（小米17 必炸，DT50 Android 11 不触发）
            // RECEIVER_EXPORTED = 允许 adb shell am broadcast 到达（灰度调试通道语义）
            getApplicationContext().registerReceiver(jumpToggleReceiver, toggleFilter,
                    Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(jumpToggleReceiver, toggleFilter);
        }
    }

    /** 【doc/55 H7/0xE1】车机 Wi-Fi 离线用户提示（与 notifyPairingNeeded 同构） */
    private void notifyCarWifiDisabled() {
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            String ch = "car_wifi_hint";
            nm.createNotificationChannel(new NotificationChannel(ch, "车机 Wi-Fi 状态",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT));
            android.app.Notification notif = new Notification.Builder(this, ch)
                    .setContentTitle("车机 Wi-Fi 模组离线")
                    .setContentText("请在车机下拉栏【关闭再打开 Wi-Fi】，系统将自动恢复互联")
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setAutoCancel(true)
                    .build();
            nm.notify(2003, notif);
            Diag.bp("APP.车机Wi-Fi提醒", "0xE1 提示通知已发");
        } catch (Throwable t) {
            Diag.bp("APP.车机Wi-Fi提醒", "通知异常（忽略）: " + t);
        }
    }

    private void notifyPairingNeeded() {
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            String pairChannel = "host_pairing";
            nm.createNotificationChannel(new NotificationChannel(pairChannel, "首装配对引导",
                    android.app.NotificationManager.IMPORTANCE_HIGH));
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 2002,
                    new Intent(this, MainActivity.class),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            android.app.Notification notif = new Notification.Builder(this, pairChannel)
                    .setContentTitle("需要完成无线调试配对")
                    .setContentText("设置→开发者选项→无线调试→使用配对码配对设备，然后在 App 中输入 6 位配对码")
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            nm.notify(2002, notif);
            Diag.bp("APP.配对提醒", "系统通知已发（引导用户完成首装配对）");
        } catch (Throwable t) {
            Diag.bp("APP.配对提醒", "通知异常（忽略）: " + t);
        }
    }

    /**
     * 【doc/56 指令 3】三态返回：1=TLS_TRUSTED（固化成功）/ 2=NEED_PAIRING（已投递
     * FSM 锁定态，调用方严禁再投 LINK_LOST）/ 0=WIRELESS_OFF 或试连失败。
     * 原 boolean 版把 NEED_PAIRING 与普通失败混为一谈 → 上层拆网打断配对（doc/55 H5）。
     */
    private int tryLocalTlsDiscovery(AdbKeyManager.AdbCredentials cred) {
        try {
            if (p2pClient == null) {
                p2pClient = new PhoneP2pClient(this);
            }
            int nsdPort = discoverPortViaNsd(2_500);
            java.util.List<Integer> ports = new java.util.ArrayList<>();
            if (nsdPort > 0) {
                ports.add(nsdPort);
            }
            try {
                ports.addAll(RawMdnsProbe.queryAdbPorts(AdbPortHunter.SERVICE_CONNECT, 300));
            } catch (Throwable t) {
                Diag.bp("PROBE.本地发现", "L1 mDNS 异常: " + t);
            }
            // 去重（L0/L1 双通道可能同端口重复——doc/31 §四.1 瑕疵修正）
            java.util.List<Integer> dedup = ports.stream().distinct()
                    .collect(java.util.stream.Collectors.toList());
            Diag.bp("PROBE.本地发现", "候选端口=" + dedup + "（L0 NSD + L1 mDNS，去重后）");
            String wlanIp = readWlan0Ipv4Safe();
            if ("?".equals(wlanIp) || dedup.isEmpty()) {
                // 【三态】WIRELESS_OFF——wifi 未连或无线调试关（L0/L1 均无发现）
                Diag.bp("PAIR.状态判定", "WIRELESS_OFF（wlan0Ip=" + wlanIp
                        + " 候选=" + dedup + "）——无线调试关或 wifi 未连");
                return 0;
            }
            for (int port : dedup) {
                if (port == 5555 || port == 5037 || port == 27184 || port == 27185
                        || port == 27186 || port == 27200 || port == 27183 || port == 8080) {
                    continue;
                }
                try {
                    LocalAdbClient probe = LocalAdbClient.connect(wlanIp, port, cred);
                    Diag.bp("PROBE.本地发现", "wlan0:" + port + " TLS 握手 OK（TLS_TRUSTED）");
                    boolean resident = ensureTcpipResident(probe, wlanIp, port);
                    probe.close();
                    if (resident) {
                        LocalAdbClient c2 = reconnectAfterTcpip(cred);
                        if (c2 != null) {
                            if (adbClient != null) {
                                adbClient.close();
                            }
                            adbClient = c2;
                        }
                        Diag.bp("PROBE.本地发现", "固化成功（tcpip:5555 驻留）-> 本机发现快路径闭环");
                        return 1;
                    }
                } catch (io.github.muntashirakon.adb.AdbPairingRequiredException pre) {
                    // 【doc/56 指令 3】NEED_PAIRING——libadb 内置未配对语义（精确，比手写
                    // SSLSocket 探针直接）。立即接管：投 FSM 锁定态 + return 2（调用方
                    // 严禁再投 LINK_LOST 拆网——原 doc/55 H5 死循环根源）
                    Diag.bp("PAIR.状态判定", "NEED_PAIRING wlan0:" + port
                            + "（AdbPairingRequired msg=" + (pre.getMessage() == null ? ""
                            : pre.getMessage().substring(0, Math.min(pre.getMessage().length(), 60)))
                            + "）→ 投递 FSM 锁定态（保持 GO 网络不拆）");
                    notifyPairingNeeded();
                    if (fsmMode && fsm != null) {
                        fsm.postEvent(HostStateMachine.EventType.NEED_PAIRING, null);
                    }
                    return 2;
                } catch (Exception pe) {
                    Diag.bp("PROBE.本地发现", "wlan0:" + port + " 排除（"
                            + pe.getClass().getSimpleName() + "——配对端口/未信任/非 adbd）");
                }
            }
            Diag.bp("PROBE.本地发现", "候选全部试连失败（NEED_PAIRING 或网络态）-> 走跳板");
            return 0;
        } catch (Throwable t) {
            Diag.bp("PROBE.本地发现", "异常（走跳板）: " + t);
            return 0;
        }
    }


    /**
     * 【doc/28-范例4 L0 通道 2026-12-09】系统 NsdManager 发现本机 adbd 的
     * `_adb-tls-connect._tcp` 注册——由系统 mdnsd 处理，**绕过 app 域组播权限与
     * /proc SELinux 视野限制**（专家方案：Android 14+ 厂商限制 TLS 反向开 5555 后，
     * 该通道是随机端口无限调试的前置）。
     *
     * @return TLS 端口（>0）或 -1（超时/异常/未注册）
     */
    private int discoverPortViaNsd(long timeoutMs) {
        NsdManager nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        if (nsd == null) {
            Diag.bp("PROBE.L0-NSD", "NsdManager null → 未发现");
            return -1;
        }
        final java.util.concurrent.CompletableFuture<Integer> future =
                new java.util.concurrent.CompletableFuture<>();
        long t0 = android.os.SystemClock.elapsedRealtime();
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String regType) {
            }

            @Override public void onStartDiscoveryFailed(String regType, int errorCode) {
                future.complete(-1);
            }

            @Override public void onServiceFound(NsdServiceInfo info) {
                if (info.getServiceType() == null
                        || !info.getServiceType().contains("_adb-tls-connect")) {
                    return;
                }
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo si, int errorCode) {
                        Diag.bp("PROBE.L0-NSD", "resolve 失败 errorCode=" + errorCode);
                    }

                    @Override public void onServiceResolved(NsdServiceInfo si) {
                        future.complete(si.getPort());
                    }
                });
            }

            @Override public void onServiceLost(NsdServiceInfo info) {
            }

            @Override public void onDiscoveryStopped(String regType) {
            }

            @Override public void onStopDiscoveryFailed(String regType, int errorCode) {
            }
        };
        try {
            nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener);
            Integer port = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            Diag.bp("PROBE.L0-NSD", "命中 port=" + port + " 耗时="
                    + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
            return port == null ? -1 : port;
        } catch (java.util.concurrent.TimeoutException e) {
            Diag.bp("PROBE.L0-NSD", "超时（" + timeoutMs + "ms）未发现");
            return -1;
        } catch (Throwable t) {
            Diag.bp("PROBE.L0-NSD", "异常: " + t);
            return -1;
        } finally {
            try {
                nsd.stopServiceDiscovery(listener);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 【doc/31 主链重构 2026-12-09】未固化直连链（全 app 层，无 shell/PC/LOH 依赖）：
     * ①wifi 检查/连接（GO suggestion，凭证 BLE 直携）→ 等 wlan0 拿 IP（15s 预算）
     * ②toggle 点亮无线调试（wifi IP 就绪态才生效——步骤 1 实测定案）
     * ③轻量发现（L0 NSD + L1 mDNS，跳过 L2/L3——app 域被拦/E4 隔离已实证无贡献）
     *   → TLS 自连（wlan0 IP 目标）→ tcpip:5555 固化 → reconnect → 5555 驻留
     *
     * @return true=5555 已驻留（后续走 SHELL 通道）；false=失败（LINK_LOST → 跳板救援）
     */
    /**
     * 【doc/56 指令 3】直连链三态返回：1=固化成功 / 2=NEED_PAIRING 已接管（调用方
     * 严禁投 LINK_LOST）/ 0=失败。原 boolean 版在配对异常时也会 false → LINK_LOST
     * 拆网踢出 H_NEED_PAIRING 锁定态（HostService.java:715 竞态实锤）。
     */
    private int goDirectConnectChain() {
        try {
            AdbKeyManager.AdbCredentials cred = AdbKeyManager.ensure(HostService.this);
            // ① wifi 检查/连接（GO suggestion）
            String wlanIp = readWlan0Ipv4Safe();
            if ("?".equals(wlanIp)) {
                // 【doc/34 步骤2 凭证持久化 2026-12-09】重启后 prefs 有上次凭证时直接用
                //（BLE 命中前也能连 wifi——破"扫描死→无凭证→不连"环）
                String ssid = fsmLastSsid != null ? fsmLastSsid
                        : prefs.getString("lastGoSsid", null);
                String pwd = fsmLastPwd != null ? fsmLastPwd
                        : prefs.getString("lastGoPwd", null);
                if (ssid == null || pwd == null) {
                    Diag.bp("DIRECT.wifi连接", "wlan0 无 IP 且无持久化凭证 → 直连链失败");
                    return 0;
                }
                Diag.bp("DIRECT.wifi连接", "wlan0 无 IP → 提交 GO suggestion（凭证来源="
                        + (fsmLastSsid != null ? "BLE命中" : "prefs持久化") + "）");
                if (!submitGoSuggestion(ssid, pwd)) {
                    Diag.bp("DIRECT.wifi连接", "suggestion 提交失败 → 直连链失败");
                    return 0;
                }
                boolean got = false;
                for (int i = 0; i < 15 && !got; i++) {
                    Thread.sleep(1000);
                    wlanIp = readWlan0Ipv4Safe();
                    if (!"?".equals(wlanIp)) {
                        got = true;
                        Diag.bp("DIRECT.wifi连接", "wlan0 IP=" + wlanIp + "（等待 " + (i + 1) + "s）");
                    }
                }
                if (!got) {
                    Diag.bp("DIRECT.wifi连接", "15s 未拿 IP → 直连链失败（走跳板）");
                    return 0;
                }
            } else {
                Diag.bp("DIRECT.wifi连接", "wlan0 已有 IP=" + wlanIp + "（autojoin/supplicant 保连）");
            }
            // ② toggle 点亮无线调试（wifi IP 就绪态生效——步骤 1 实测定案）
            appToggleWirelessAdb();
            // ③ 轻量发现 + TLS 自连 + 固化（三态直通：1 成功 / 2 NEED_PAIRING 接管 / 0 失败）
            return tryLocalTlsDiscovery(cred);
        } catch (Throwable t) {
            Diag.bp("DIRECT.链", "异常: " + t);
            return 0;
        }
    }

    /**
     * 【doc/31 2026-12-09】GO suggestion 提交（系统自动扫描关联，app 层不依赖 shell）。
     * 不清旧 suggestion 列表（与 LOH 跳板的 suggestion 共存，避免互删）。
     */
    private boolean submitGoSuggestion(String ssid, String pwd) {
        try {
            android.net.wifi.WifiManager wm =
                    (android.net.wifi.WifiManager) getSystemService(Context.WIFI_SERVICE);
            if (wm == null) {
                Diag.bp("DIRECT.suggestion", "WifiManager null → 提交失败");
                return false;
            }
            android.net.wifi.WifiNetworkSuggestion sug =
                    new android.net.wifi.WifiNetworkSuggestion.Builder()
                            .setSsid(ssid)
                            .setWpa2Passphrase(pwd)
                            .build();
            int res = wm.addNetworkSuggestions(java.util.List.of(sug));
            Diag.bp("DIRECT.suggestion", "addNetworkSuggestions 结果=" + res
                    + "（0=成功；系统扫描到 GO 即自动关联）");
            return res == 0;
        } catch (Throwable t) {
            Diag.bp("DIRECT.suggestion", "提交异常: " + t);
            return false;
        }
    }

    private boolean ensureTcpipResident(LocalAdbClient client, String host, int port) {
        Diag.bp("A-17b/JUMP.固化", "ensureTcpipResident host=" + host + " port=" + port);
        Diag.event("host", "ensureTcpipResident(host=" + host + ", port=" + port
                + ", secSettingsGranted=" + prefs.getBoolean("secSettingsGranted", false) + ")");
        if (!prefs.getBoolean("secSettingsGranted", false)) {
            try {
                client.shellSync("pm grant " + getPackageName()
                        + " android.permission.WRITE_SECURE_SETTINGS");
                prefs.edit().putBoolean("secSettingsGranted", true).apply();
                log("✓ WRITE_SECURE_SETTINGS 已自授予（重启自愈链就绪）");
            } catch (Exception e) {
                log("⚠ WRITE_SECURE_SETTINGS 自授权失败: " + e);
            }
        }
        if (port == 5555) {
            tcpipResidentThisBoot = true;
            clearJumpStateOnResident(); // F5：手动固化路径同样清跳板态
            return false; // 已驻留（本开机周期）
        }
        try {
            log("adbd 切 tcpip:5555 驻留（连接将随 adbd 重启断开，自动重连）…");
            client.switchToTcpip(5555);
            tcpipResidentThisBoot = true;
            clearJumpStateOnResident(); // F5：切换成功即清跳板态
            return true;
        } catch (Exception e) {
            log("⚠ tcpip 切换失败（不影响本次会话）: " + e);
            return false;
        }
    }

    /** 5555 重连（切换后 adbd 重启窗口 ~1.5s；3 轮退避） */
    private LocalAdbClient reconnectAfterTcpip(AdbKeyManager.AdbCredentials cred) throws InterruptedException {
        Diag.event("host", "reconnectAfterTcpip() 开始 3 轮退避");
        for (int i = 0; i < 3; i++) {
            Thread.sleep(1500);
            try {
                LocalAdbClient c = connectSelf5555(cred);
                log("✓ 5555 重连成功（第 " + (i + 1) + " 次尝试）");
                return c;
            } catch (Exception e) {
                log("5555 重连第 " + (i + 1) + " 次失败: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
        return null;
    }

    /**
     * 自连全失败的自愈（重启后 5555 失效 + 无线调试关闭，doc/15 重启自愈链）：
     * 写 adb_wifi_enabled=1 → mDNS 发现本机 adbd 动态端口。
     * 2026-12-03 实测：写 1 触发 AdbService Observer，TLS 监听在当前 wlan0 IP（含 P2P 网段）重新绑定。
     *
     * @return [host, port] 或 null（未授权/激活失败/发现失败）
     */
    private String[] tryActivateWirelessDebugging() {
        Diag.event("host", "tryActivateWirelessDebugging() 入口");
        // 快捷：5555 已驻留（USB tcpip 或上轮固化）→ 直连即通，跳过无线调试激活（mDNS 10s 免等）
        try {
            AdbKeyManager.AdbCredentials cred0 = AdbKeyManager.ensure(this);
            Diag.event("host", "激活步骤1: 探测 127.0.0.1:5555（AdbConnection 全握手）");
            LocalAdbClient c0 = connectSelf5555(cred0);
            c0.close();
            Diag.event("host", "激活步骤1: 5555 握手成功（TCP+TLS/AUTH 全通）→ 已驻留");
            log("✓ 5555 直连即通（已驻留），跳过无线调试激活");
            return new String[]{"127.0.0.1", "5555"};
        } catch (Exception e) {
            // 2026-12-05 文案修正：此 catch 是"5555 不可用"，旧文案"直连即通"是误导
            Diag.event("host", "激活步骤1: 5555 直连失败 → " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
        boolean hasSec = checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        Diag.event("host", "激活步骤2: WRITE_SECURE_SETTINGS 检查 → "
                + (hasSec ? "已持有" : "未持有（走无权限跳板）"));
        if (!hasSec) {
            log("⚠ 未持有 WRITE_SECURE_SETTINGS——进入蓝牙热点跳板（车机将开临时热点）");
            hotspotJumpPending = true; // 下一 BLE 命中时 write CTRL 请求车机开热点
            bleClient.setJumpMode(true);
            return null;
        }
        try {
            int before = android.provider.Settings.Global.getInt(getContentResolver(),
                    "adb_wifi_enabled", -1);
            Diag.event("host", "激活步骤3: 翻转前 adb_wifi_enabled=" + before);
            if (before == 1) {
                // 端口churn 修复（2026-12-06）：已开启不重写（写同值也可能触发 observer
                // 重启监听换端口），保端口稳定
                Diag.event("host", "激活步骤3: 已为 1 → 跳过写入（保端口稳定）");
                log("✓ 无线调试已开启（保持现状，保端口稳定）");
            } else {
                log("自愈：写 adb_wifi_enabled=1 激活无线调试…");
                android.provider.Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 1);
                int after = android.provider.Settings.Global.getInt(getContentResolver(),
                        "adb_wifi_enabled", -1);
                Diag.event("host", "激活步骤3: 翻转后 adb_wifi_enabled=" + after
                        + (after == 0 ? "（⚠ 被系统立即回写 0——AdbService 判定无有效 Wi-Fi）" : ""));
            }
            // Q-A（2026-12-06）：SystemProperties 轮询 → SELinux 拒读（Urovo ROM 无
            // get_prop(untrusted_app, adbd_prop)，avc 实锤）→ 降级链：属性轮询 2s →
            // 环回扫描+TLS 握手分类（LocalAdbPortScanner，无权限依赖，ROM 无关）
            Diag.event("host", "激活步骤4: Q-A 轮询 service.adb.tls.port（2s）→ 失败转环回扫描");
            int tlsPort = SysProps.pollTlsPort(2_000);
            String[] r;
            if (tlsPort > 0) {
                Diag.event("host", "激活步骤4: Q-A 命中 tlsPort=" + tlsPort);
                r = new String[]{"127.0.0.1", String.valueOf(tlsPort)};
            } else {
                String[] scan = LocalAdbPortScanner.scanAndClassify(
                        this, AdbKeyManager.ensure(this), 6_000);
                if (!scan[LocalAdbPortScanner.TLS].isEmpty()) {
                    String[] hp = scan[LocalAdbPortScanner.TLS].split(":");
                    Diag.event("host", "激活步骤4: 环回扫描命中 " + scan[LocalAdbPortScanner.TLS]);
                    r = new String[]{hp[0], hp[1]};
                } else {
                    Diag.event("host", "激活步骤4: 属性+扫描均未命中（监听未起或扫描窗口内端口漂移）");
                    r = null;
                }
            }
            if (r == null) {
                // P13（2026-12-06 16:37 实测）：接管前重探 5555——并行路径（PC 注入/
                // 手动自连）可能已恰好完成固化，本路径的失败回滚会把真实驻留标记打掉
                //（16:37:21 注入固化 true → 16:37:22.5 回滚 false → F4a 短路失效 →
                // jump 复活热点 churn）
                try {
                    AdbKeyManager.AdbCredentials cred0 = AdbKeyManager.ensure(this);
                    LocalAdbClient c0 = connectSelf5555(cred0);
                    c0.close();
                    Diag.event("host", "激活步骤4失败 → 5555 重探存活（并行路径已固化）→ 返回 5555 候选，跳板不接管");
                    log("✓ 5555 已驻留（并行自连成功）——跳过跳板");
                    return new String[]{"127.0.0.1", "5555"};
                } catch (Exception ignored) {
                    // 5555 确实不可达 → 正常进入跳板接管
                }
                log("⚠ 激活后未发现本机 adbd 端口（监听未起或发现失败）");
                // 专家漏洞四落地（2026-12-05）：有 WRITE_SECURE 但无有效 Wi-Fi 时激活链
                // 必败（写 1 被 AdbDebuggingManager 回写 0 且无补偿）——跳板接管（借热点
                // 翻转激活）。此前仅"无 WRITE_SECURE"分支置位，导致重启+有权限场景
                // 卡死在 specifier"假开"状态（用户实测 12:3x）。
                hotspotJumpPending = true;
                if (bleClient != null) {
                    bleClient.setJumpMode(true);
                }
                Diag.event("host", "激活步骤5: 激活失败 → 跳板接管置位完成"
                        + "（hotspotJumpPending=true, jumpMode=true）");
            } else {
                Diag.event("host", "激活步骤5: 激活成功 Q-A 命中 " + r[0] + ":" + r[1]);
                log("✓ 无线调试已激活，Q-A 命中本机 " + r[0] + ":" + r[1]);
            }
            return r;
        } catch (Exception e) {
            Diag.event("host", "激活步骤异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            log("⚠ 自愈激活异常: " + e);
            return null;
        }
    }

    /** P16（2026-12-06 专家方案 A）：5555 自连双目标——127.0.0.1 被 netd 隔离时（E4）
     *  改绑定 Wi-Fi Network 连真实局域网 IP（fw_INPUT 放行规则）。 */
    private LocalAdbClient connectSelf5555(AdbKeyManager.AdbCredentials cred) throws Exception {
        try {
            return LocalAdbClient.connect("127.0.0.1", 5555, cred);
        } catch (Exception e1) {
            String ip = NetUtil.localSiteIpv4();
            if (ip.isEmpty()) {
                throw e1;
            }
            android.net.Network n = NetUtil.networkForIp(this, ip);
            Diag.event("host", "127.0.0.1:5555 隔离（E4）→ 改连绑定网络 " + ip + ":5555");
            return LocalAdbClient.connect(ip, 5555, cred, n);
        }
    }

    /**
     * 【doc/27 §六-2 2026-12-08】ShellWifiConnector 主路径：5555 shell
     * `cmd wifi connect-network <ssid> wpa2 <pwd>` STA 直连车机 GO。
     * 前置：5555 自连可用（probeSelf5555 已过 / adbClient 活着）+ 凭证四元组在手。
     * BSSID 零缓存：仅透传 BLE adv ownerMac（车机端多源全堵时为 null → SSID 直连），
     * ShellWifiConnector 内部会话内动态刷新，不持久化。
     *
     * @return true=已接管连接流程（结果走 P2P_READY/LINK_LOST 事件）；false=退原生 P2P
     */
    private boolean connectViaShellWifi() {
        if (fsmLastSsid == null || fsmLastPwd == null || fsmLastGoIp == null) {
            Diag.event("fsm", "ShellWifi: 凭证不全（ssid/pwd/goIp null）→ 退原生 P2P");
            return false;
        }
        final LocalAdbClient adb;
        try {
            if (adbClient != null) {
                // 通道活性自检（死连接 shellSync 会抛）
                adbClient.shellSync("true");
                adb = adbClient;
                Diag.bp("SHELL.通道", "复用活连接（self-probe true ✓）");
            } else {
                adb = connectSelf5555(AdbKeyManager.ensure(this));
                adbClient = adb;
                Diag.bp("SHELL.通道", "新建自连 127.0.0.1:5555 ✓");
            }
        } catch (Exception e) {
            Diag.bp("SHELL.通道", "不可用（" + e.getClass().getSimpleName()
                    + "）→ 退原生 P2P");
            return false;
        }
        if (shellWifiConnector == null) {
            shellWifiConnector = new ShellWifiConnector(this, cmd -> adb.shellSync(cmd),
                    fsm.getFsmHandler());
        } else {
            shellWifiConnector.cancel();
        }
        p2pJoining = true;
        // 【doc/28 冷启动修复 2026-12-08 关键补丁】P2P discovery 是 STA 关联杀手——
        // 23:02 实测：DISCOVERY STARTED（框架 P2P enable 后自动 find）贯穿 SHELL 全程，
        // 单射频下 supplicant 恒 SCANNING 饿死（4+4 轮 23s 全败）；P2P 残留清理（removeGroup）
        // 拆群后依然 SCANNING。connect-network 前强制停 P2P 发现，为 STA 关联让路。
        try {
            if (p2pClient == null) {
                p2pClient = new PhoneP2pClient(this);
            }
            p2pClient.managerAccessor().stopPeerDiscovery(p2pClient.channelAccessor(),
                    new WifiP2pManager.ActionListener() {
                        @Override public void onSuccess() {
                            Diag.bp("SHELL.发现停止", "stopPeerDiscovery ✓（P2P 扫描让路 STA 关联）");
                        }
                        @Override public void onFailure(int r) {
                            Diag.bp("SHELL.发现停止", "reason=" + r + "（可能本无 discovery 在跑）");
                        }
                    });
        } catch (Exception e) {
            Diag.bp("SHELL.发现停止", "调用异常（忽略）: " + e);
        }
        Diag.bp("SHELL.直连", "cmd wifi connect-network ssid=" + fsmLastSsid
                + " goIp=" + fsmLastGoIp + "（窗口自适应 3.5s×2 + 8s×2）");
        shellWifiConnector.connect(fsmLastSsid, fsmLastPwd, fsmLastGoIp, fsmLastOwnerMac,
                new ShellWifiConnector.ConnectCallback() {
                    @Override
                    public void onConnected(String localIp, String goIp) {
                        p2pJoining = false;
                        Diag.bp("SHELL.就绪", "wlan0=" + localIp + " → GO=" + goIp
                                + " → P2P_READY（5G STA 直连）");
                        fsmLastGoIp = goIp; // 以群实际值为准（覆盖 BLE adv 旧值）
                        fsm.postEvent(HostStateMachine.EventType.P2P_READY, goIp);
                    }

                    @Override
                    public void onFailed(String reason) {
                        p2pJoining = false;
                        Diag.bp("SHELL.失败", reason + " → P2P 残留清理后二次 SHELL 尝试");
                        // 【doc/28 冷启动修复 2026-12-08】SHELL 失败不再直接退兜底——
                        // 22:42/22:54 两次实测：杀进程后 P2P GC 群残留阻塞 STA 关联
                        //（supplicant 恒 SCANNING，8s 窗口也无效），而兜底 NativeP2p 成功
                        // 恰因 connectToGoNative 内置残留清理。编排：清理残留 → SHELL 二次
                        // 尝试（残留已清 STA 关联应秒成）→ 仍失败才退兜底（兜底逻辑未动）。
                        executor.execute(() -> {
                            try {
                                if (p2pClient == null) {
                                    p2pClient = new PhoneP2pClient(HostService.this);
                                }
                                Diag.bp("SHELL.残留清理", "removeGroup + deletePersistentGroup"
                                        + "（GC 残留阻塞 STA 关联，22:42/22:54 实测 supplicant 恒 SCANNING）");
                                // 【22:58 实测修正】cleanDirectPersistentGroupsSafely 只清持久记录，
                                // 阻塞源是 supplicant 层的【活跃 GC 群】（NativeP2p 兜底成功恰因
                                // connectToGoNative 先 removeGroup 拆活跃群）——必须先拆群再清记录
                                p2pClient.managerAccessor().requestGroupInfo(p2pClient.channelAccessor(), grp -> {
                                    boolean hasLiveGroup = grp != null && grp.getNetworkName() != null;
                                    Diag.bp("SHELL.残留清理", "活跃群=" + hasLiveGroup
                                            + (hasLiveGroup ? " ssid=" + grp.getNetworkName()
                                            + " goIp=" + (grp.getOwner() != null ? "群活" : "") : ""));
                                    if (hasLiveGroup) {
                                        p2pClient.managerAccessor().removeGroup(p2pClient.channelAccessor(),
                                                new WifiP2pManager.ActionListener() {
                                                    @Override public void onSuccess() {
                                                        Diag.bp("SHELL.残留清理", "removeGroup 受理（活跃 GC 群已拆）");
                                                    }
                                                    @Override public void onFailure(int r) {
                                                        Diag.bp("SHELL.残留清理", "removeGroup 失败 reason=" + r + "（继续清持久记录）");
                                                    }
                                                });
                                    }
                                    // 800ms 让 removeGroup 在 supplicant 层落地（MTK 拆群归位 800-1500ms 下限）
                                    fsm.getFsmHandler().postDelayed(() ->
                                            P2pGroupCleaner.cleanDirectPersistentGroupsSafely(
                                                    p2pClient.managerAccessor(), p2pClient.channelAccessor(),
                                                    fsm.getFsmHandler(), () -> {
                                                        Diag.bp("SHELL.清理完成", "活跃群已拆+持久记录已清 → SHELL 二次尝试（窗口自适应）");
                                                        p2pJoining = true;
                                                        shellWifiConnector.connect(fsmLastSsid, fsmLastPwd, fsmLastGoIp,
                                                                fsmLastOwnerMac, shellConnectCallback());
                                                    }), 800);
                                });
                            } catch (Exception e) {
                                Diag.bp("SHELL.清理异常", String.valueOf(e) + " → 直接退兜底");
                                connectP2pGoNativeFallback();
                            }
                        });
                    }
                });
        return true;
    }

    /** SHELL 直连回调（首次与残留清理后二次尝试共用：成功 → P2P_READY；失败 → 原生兜底） */
    private ShellWifiConnector.ConnectCallback shellConnectCallback() {
        return new ShellWifiConnector.ConnectCallback() {
            @Override
            public void onConnected(String localIp, String goIp) {
                p2pJoining = false;
                Diag.bp("SHELL.就绪", "wlan0=" + localIp + " → GO=" + goIp
                        + " → P2P_READY（5G STA 直连）");
                fsmLastGoIp = goIp; // 以群实际值为准（覆盖 BLE adv 旧值）
                fsm.postEvent(HostStateMachine.EventType.P2P_READY, goIp);
            }

            @Override
            public void onFailed(String reason) {
                p2pJoining = false;
                Diag.bp("SHELL.二次失败", reason + " → 退原生 P2P 兜底");
                connectP2pGoNativeFallback();
            }
        };
    }

    /** shell 直连失败后的原生 P2P 兜底（不重复走 shell 优先判断，防递归） */
    private void connectP2pGoNativeFallback() {
        executor.execute(() -> {
            try {
                // 【蓝图节点】入口：入参（ssid/ownerMac——退化匹配路径记录）
                Diag.bp("SHELL.兜底", "退 NativeP2pConnector ssid=" + fsmLastSsid
                        + " ownerMac=" + fsmLastOwnerMac);
                if (p2pClient == null) {
                    p2pClient = new PhoneP2pClient(HostService.this);
                }
                Diag.event("fsm", "connectP2pGoNative: NativeP2pConnector ssid=" + fsmLastSsid
                        + " ownerMac=" + fsmLastOwnerMac);
                p2pJoining = true;
                NativeP2pConnector.connectToGoNative(
                        p2pClient.managerAccessor(), p2pClient.channelAccessor(),
                        fsm.getFsmHandler(), fsmLastSsid, fsmLastPwd, fsmLastOwnerMac,
                        new NativeP2pConnector.ConnectCallback() {
                            @Override
                            public void onP2pConnected(String groupOwnerIp) {
                                p2pJoining = false;
                                Diag.event("fsm", "P2P_READY（v3, goIp=" + groupOwnerIp + "）→ H_STREAMING");
                                fsmLastGoIp = groupOwnerIp;
                                fsm.postEvent(HostStateMachine.EventType.P2P_READY, groupOwnerIp);
                            }

                            @Override
                            public void onP2pFailed(String reason) {
                                p2pJoining = false;
                                Diag.event("fsm", "P2P 失败: " + reason + " → LINK_LOST");
                                fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
                            }
                        });
            } catch (Exception e) {
                p2pJoining = false;
                Diag.event("fsm", "connectP2pGoNative 异常: " + e);
                fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
            }
        });
    }

    /**
     * P19（专家 T12 方案 1）：静态 ARP 绑定 GO 网关——NUD 永久化，根治 27s 周期断流。
     * 流程：keepalive 首连触发 ARP 解析 → shell 通道读 ip neigh show 提取 GO MAC/接口
     * → ip neigh replace ... nud permanent（shell uid 2000 豁免 netd 隔离）。
     * 失败（SELinux/无 MAC）静默降级：保持原动态 NUD 行为。
     */
    /** 【doc/27】shell 直连路径的本机 IP 日志增强（wlan0 IPv4；失败返回 "?" 不影响主流程） */
    private static String readWlan0Ipv4Safe() {
        try {
            java.net.NetworkInterface nif = java.net.NetworkInterface.getByName("wlan0");
            if (nif != null) {
                java.util.Enumeration<java.net.InetAddress> it = nif.getInetAddresses();
                while (it.hasMoreElements()) {
                    java.net.InetAddress a = it.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "?";
    }

    private void applyStaticArp(String goIp) {
        try {
            if (adbClient == null) {
                Diag.event("host", "P19: adbClient 未就绪 → 跳过静态 ARP");
                return;
            }
            String neigh = adbClient.shellSync("ip neigh show");
            String mac = null;
            String dev = null;
            for (String line : neigh.split("\n")) {
                if (line.startsWith(goIp + " ")) {
                    java.util.regex.Matcher mm = java.util.regex.Pattern
                            .compile("lladdr\\s+([0-9a-fA-F:]{17})").matcher(line);
                    if (mm.find()) {
                        mac = mm.group(1);
                    }
                    java.util.regex.Matcher md = java.util.regex.Pattern
                            .compile("dev\\s+(\\S+)").matcher(line);
                    if (md.find()) {
                        dev = md.group(1);
                    }
                }
            }
            if (mac == null || dev == null) {
                Diag.event("host", "P19: ip neigh 未解析到 " + goIp + " 的 MAC/接口 → 跳过静态绑定");
                return;
            }
            String resp = adbClient.shellSync("ip neigh replace " + goIp
                    + " lladdr " + mac + " nud permanent dev " + dev);
            Diag.event("host", "P19 静态ARP: " + goIp + " → " + mac + " dev " + dev
                    + " PERMANENT" + (resp == null || resp.isEmpty() ? " ✓" : " resp=" + resp.trim()));
            log("✓ 静态 ARP 绑定 GO 网关（NUD 永久化，防周期断流）");
            // 校验：回读确认 PERMANENT
            String verify = adbClient.shellSync("ip neigh show");
            for (String line : verify.split("\n")) {
                if (line.startsWith(goIp + " ")) {
                    Diag.event("host", "P19 校验: " + line.trim());
                }
            }
        } catch (Exception e) {
            Diag.event("host", "P19 静态ARP 异常: " + e);
        }
    }

    /** 外壳：无激活候选（监控循环入口） */
    private void selfConnectAndLaunch() {
        Diag.event("host", "selfConnectAndLaunch() 监控循环触发");
        selfConnectAndLaunchInner(null);
    }

    /** P2P 数据面自连 + 回环拉起（由监控循环在 p2pRelay 就绪后调用）。
     *  activatedRetry：自愈链激活后携新候选重走（仅递归一次，防循环） */
    private void selfConnectAndLaunchInner(String[] activatedRetry) {
        Diag.event("host", "selfConnectAndLaunchInner(activatedRetry="
                + (activatedRetry == null ? "null" : activatedRetry[0] + ":" + activatedRetry[1]) + ")");
        try {
            int selfPort;
            try {
                selfPort = Integer.parseInt(prefConnPort());
            } catch (NumberFormatException e) {
                selfPort = 34627;
            }
            setState(State.CONNECTING);
            long t0 = System.currentTimeMillis();
            AdbKeyManager.AdbCredentials cred = AdbKeyManager.ensure(this);
            LocalAdbClient client = null;
            String p2pIp = p2pClient == null ? null : p2pClient.myIpv4();
            String[][] cands = {
                    activatedRetry != null ? new String[]{"127.0.0.1", activatedRetry[1]} : null,
                    activatedRetry != null ? new String[]{activatedRetry[0], activatedRetry[1]} : null,
                    {"127.0.0.1", "5555"}, {p2pIp, "5555"},
                    {"127.0.0.1", String.valueOf(selfPort)}, {p2pIp, String.valueOf(selfPort)},
                    {prefIp(), prefConnPort()},
            };
            String host0 = null, port0 = null;
            // 首次经典 5555 自连触发 RSA 授权框（一次性）→ 3 轮 × 4s 覆盖人工确认窗口
            for (int round = 0; round < 3 && client == null; round++) {
                if (round > 0) {
                    log("自连重试 round " + round + "（等待 RSA 授权确认）");
                    Thread.sleep(4000);
                }
                for (String[] c : cands) {
                    if (c == null) continue; // 激活候选占位（前置 2 元素在无激活时为 null）
                    String host = c[0], port = c[1];
                    if (host == null || port == null || port.isEmpty()) continue;
                    try {
                        client = LocalAdbClient.connect(host, Integer.parseInt(port), cred);
                        host0 = host;
                        port0 = port;
                        log("✓ 自连成功（" + host + ":" + port + "） " + (System.currentTimeMillis() - t0) + "ms");
                        Diag.bp("STREAM.5555自连", "候选=" + host + ":" + port
                                + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
                        break;
                    } catch (Exception e) {
                        log("自连 " + host + ":" + port + " 失败: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                    }
                }
            }
            if (client == null) {
                if (fsmMode) {
                    // 【E7 + AXIOM-0】server 拉起失败 = 5555 失效实锤。AXIOM-0 禁止在
                    // p2p0/DIRECT 上下文原地激活（tryActivateWirelessDebugging），
                    // 转投 FSM 拆链退扫描，重走 LOH 跳板闭环
                    Diag.event("fsm", "5555 自连全候选失败 → RUNTIME_5555_LOST（AXIOM-0：不原地激活）");
                    fsm.postEvent(HostStateMachine.EventType.RUNTIME_5555_LOST, null);
                    return;
                }
                // 自愈链（一次）：写 adb_wifi_enabled=1 → mDNS 找端口 → 携新候选重走
                if (activatedRetry == null) {
                    String[] r = tryActivateWirelessDebugging();
                    if (r != null) {
                        selfConnectAndLaunchInner(r);
                        return;
                    }
                }
                setState(State.ERROR);
                log("✗ 自连全部候选失败 → 跳板正式接管（拆 GO 走热点借网激活）");
                // 专家漏洞四落地：5555 未固化 + 激活链失败 → 跳板必须拆 GO 网络
                //（GO 网络无法激活无线调试—— specifier 假开，且热点连接需要干净环境）
                // p2pLostInternal：拆 GO+Relay → BLE 重启 → jumpMode 命中走 GATT 跳板
                if (p2pActive || p2pRelay != null) {
                    p2pLostInternal();
                } else if (bleClient != null) {
                    bleClient.start(); // 未入网状态：确保扫描活着
                }
                return;
            }
            // 5555 驻留 + 授权（切换后重连 5555，驻留链闭环）
            if (ensureTcpipResident(client, host0, Integer.parseInt(port0))) {
                final LocalAdbClient old = client;
                client = null;
                try {
                    old.close();
                } catch (Exception ignored) {
                }
                client = reconnectAfterTcpip(cred);
                if (client == null) {
                    log("✗ 5555 重连失败——交还监控循环重拉");
                    setState(State.ERROR);
                    return;
                }
                connectCostMs = System.currentTimeMillis() - t0;
            }
            connectCostMs = System.currentTimeMillis() - t0;
            if (adbClient != null) {
                adbClient.close();
            }
            adbClient = client;
            setState(State.CONNECTED);
            if (launcher != null) {
                Diag.event("server", "复用现有连接 → 关旧launcher");
                launcher.close();
                launcher = null;
            }
            setState(State.LAUNCHING);
            userStopped = false;
            killZombieServers();
            ServerLauncher sl = new ServerLauncher(adbClient);
            final ServerLauncher slFinal = sl;
            boolean audioEnabled = prefs.getBoolean("audioEnabled", false); // 【4A-1】默认关——零回归
            sl.launch("127.0.0.1", RELAY_PORT, audioEnabled, this::onServerLine, () -> {
                if (launcher == slFinal) {
                    onServerExit();
                }
            });
            launcher = sl;
            Diag.bp("STREAM.server拉起", "127.0.0.1:" + RELAY_PORT + " (P2P 回环) → Relay → "
                    + fsmLastGoIp + ":27183" + (audioEnabled ? " +audio" : ""));
            Diag.event("server", "拉起下发 127.0.0.1:" + RELAY_PORT + " (P2P模式)");
            log("✓ P2P 模式拉起下发（server → 127.0.0.1:" + RELAY_PORT + " → 中继 → GO:27183）");
        } catch (Exception e) {
            log("✗ P2P 自连/拉起异常: " + e);
            if (fsmMode) {
                fsm.postEvent(HostStateMachine.EventType.RUNTIME_5555_LOST, null);
                return;
            }
            p2pLostInternal();
        }
    }


    /** 首配场景：把 MainActivity 带到前台 + 亮屏（系统确认框需要前台上下文） */
    private void bringAppToFront() {
        Diag.event("host", "bringAppToFront() 首配带前台");
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            android.os.PowerManager.WakeLock wk = pm.newWakeLock(
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "host:firstpair");
            wk.acquire(15000);
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT);
            startActivity(i);
            log("应用已带前台（首配确认框将在此弹出）");
        } catch (Exception e) {
            log("带前台失败: " + e.getMessage());
        }
    }

    /** P2P 全量拆除：中继 + specifier 回调 + BLE 重发现（自动模式挂起恢复） */
    private void p2pLostInternal() {
        StackTraceElement caller = new Throwable().getStackTrace().length > 1
                ? new Throwable().getStackTrace()[1] : null;
        Diag.event("p2p", "p2pLostInternal 调用 ← "
                + (caller != null ? caller.getClassName() + "." + caller.getMethodName()
                        + "(): " + caller.getLineNumber() : "unknown"));
        if (fsmMode && fsm != null) {
            // 【doc/22 对齐 2026-12-07】FSM 模式兜底：任何旧路拆除入口统一转 LINK_LOST 事件，
            // 由状态机统一处置（拆链/退扫描/重走闭环）——杜绝绕过状态机拆数据面导致
            // "FSM 卡 H_STREAMING + 数据面已死"的失同步态（22:31 实测 10 分钟断联根因）
            Diag.bp("旧路拆除→FSM", "p2pLostInternal fsmMode → LINK_LOST");
            fsm.postEvent(HostStateMachine.EventType.LINK_LOST, null);
            return;
        }
        p2pActive = false;
        p2pJoining = false;
        heartbeatDst = null;
        tcpKeepAlive.stop(); // 保活 TCP 随 specifier 网络一并释放（低延迟锁同步释放）
        mainHandler().removeCallbacks(heartbeatTask);
        if (heartbeatSocket != null) {
            try {
                heartbeatSocket.close();
            } catch (Exception ignored) {
            }
            heartbeatSocket = null;
        }
        if (p2pRelay != null) {
            p2pRelay.stop();
            p2pRelay = null;
        }
        if (p2pClient != null) {
            p2pClient.release();
            p2pClient = null;
        }
        if (bleClient != null && !userStopped) {
            bleClient.start(); // 重启 BLE 发现（车机回到广播范围即自动重连）
        }
    }

    // ── 停止（关流即停）──

    private void stepStop() {
        Diag.event("host", "stepStop() 入口");
        userStopped = true;
        boolean had = launcher != null;
        if (launcher != null) {
            launcher.close();
            launcher = null;
        }
        killZombieServers(); // 兜底：确保进程真正退出
        releaseWifiLocks();
        if (p2pActive) {
            p2pLostInternal(); // P2P 全量拆除（中继+specifier+BLE 停止）
        }
        setState(State.STOPPED);
        log(had ? "✓ 已停止（关流 + pkill 兜底）" : "✓ 已停止（pkill 清理残留）");
    }

    // ── 自动模式（1.8 断链自动恢复）：监控循环，断开自动重连+重拉 ──

    private void stepAuto() {
        if (autoMode) {
            log("自动模式已在运行");
            return;
        }
        autoMode = true;
        userStopped = false;
        setState(State.CONNECTING);
        log("自动模式启动：每 3s 检查，断开自动重连+重拉（独立线程，不占共享 executor）");
        Diag.event("host", "stepAuto() 监控循环启动");
        Thread monitor = new Thread(() -> {
            while (autoMode) {
                try {
                    if (!p2pJoining) { // 单点发射决策：中继优先
                        if (p2pRelay != null) {
                            // P2P 数据面就绪：自连（回环候选链）→ 回环拉起
                            if (launcher == null) {
                                selfConnectAndLaunch();
                            } else if (launchTarget != null
                                    && !launchTarget.equals("127.0.0.1:" + RELAY_PORT)) {
                                // F3（2026-12-06）：哨兵改为 Relay 真实回环目标 27200。
                                // 原值 "127.0.0.1:"+DATA_PORT(27183) 与用户手填 IP 撞车——
                                // 死目标被当正确回环目标永不切换（02:44-02:45 实测）；
                                // 且 P2P 模式正确目标本就是 127.0.0.1:27200。
                                Diag.event("host", "旧目标 server（" + launchTarget
                                        + "）占位 → 切换 P2P 回环拉起");
                                launcher.close();
                                launcher = null;
                                killZombieServers();
                                selfConnectAndLaunch();
                            }
                        } else if (launcher == null) {
                            // F1（2026-12-06）：常规路径（热点/局域网）——接收端 IP 为空/回环
                            // 时跳过直连发射。回环目标只有 P2P Relay（127.0.0.1:27200）才有
                            // 意义，Relay 未起时发射=server 连手机自身 27183 → ECONNREFUSED
                            // 空转（02:42-02:45 连败 20 轮 / 02:46:47 三连败实测）。
                            String rip = prefReceiverIp();
                            if (rip.isEmpty() || "127.0.0.1".equals(rip)) {
                                if (System.currentTimeMillis() - lastSkipLaunchLogTs > 30_000) {
                                    lastSkipLaunchLogTs = System.currentTimeMillis();
                                    Diag.event("host", "监控循环: receiverIp=" + (rip.isEmpty() ? "空" : rip)
                                            + " 且 Relay 未就绪 → 跳过直连发射（等待 P2P 入网）");
                                }
                            } else {
                                if (adbClient == null) {
                                    stepConnect();
                                }
                                if (adbClient != null && launcher == null) {
                                    stepLaunch();
                                }
                            }
                        }
                    } else if (p2pJoining
                            && System.currentTimeMillis() - p2pJoiningTs > 90_000) {
                        // F6 配套看门狗：p2pJoining 卡死（回调全丢）会冻结监控循环全部发射
                        Diag.event("host", "p2pJoining 超时 90s（回调全丢？）→ 强制复位");
                        p2pJoining = false;
                    }
                    Thread.sleep(3000);
                } catch (Exception e) {
                    log("自动模式重试: " + e.getMessage());
                    // 连接失效（shellSync/openShellStream 抛错）：关旧连接强制下轮重连自愈
                    if (adbClient != null) {
                        try {
                            adbClient.close();
                        } catch (Exception ignored) {
                        }
                        adbClient = null;
                    }
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        }, "auto-monitor");
        monitor.setDaemon(true);
        monitor.start();
    }

    private void stepStopAuto() {
        autoMode = false;
        log("自动模式已停止");
    }
}
