package com.hchenpan.carplay.host.ble;

import android.content.Context;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;

import com.hchenpan.carplay.host.adb.Diag;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 手机侧 P2P 链路保活器——专家方案一补丁（2026-12-03）：
 * 1. 申请 WIFI_MODE_FULL_LOW_LATENCY 锁阻止 MTK 芯片休眠丢 ARP 包
 * 2. onAvailable 后毫秒级建立绑定 specifier Network 的 TCP 长连接到 GO:27186，
 *    每秒双向 Ping/Pong 持续刷新内核 NUD_REACHABLE（TCP ACK 才刷新邻居表，UDP 不行——
 *    IpReachabilityMonitor 的 NUD_FAILED→LOST_PROVISIONING 是 3-6 秒拆网的根因之一）。
 * 生命周期：HostService.onReady（ specifier 入网）→ start()；p2pLostInternal → stop()。
 * 增强于专家原版：断线自动重连（ specifier 网络抖动时保活自愈），Diag 埋点全程可观测。
 */
public final class SpecifierTcpKeepAlive {
    private static final String TAG = "SpecifierTcpKeepAlive";
    private static final int KEEPALIVE_PORT = 27186;
    /** 方案A（2026-12-04 已批）：曾连通后连续失败 N 次 = specifier 网络死亡信号 */
    public static final int DEATH_THRESHOLD = 3;

    /** specifier 网络死亡回调（工作线程触发；HostService 侧自行切线程） */
    public interface DeathListener {
        void onKeepAliveDead();

        /** R3（2026-12-06）：连接存活但连续 3 周期（~1.5s）无 PONG = 策略路由表被
         *  静默销毁（doc/17 Q-D，NetworkCallback 不触发）→ socket 级重建（T6），不拆网 */
        default void onRouteStale() {
        }
    }

    private final WifiManager.WifiLock wifiLock;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Thread workerThread;
    private volatile Socket activeSocket;
    private volatile DeathListener deathListener;
    private volatile boolean everConnected; // 武装标记：首次握手成功后才开始计数（防建群窗口误杀）
    private volatile int failStreak;
    private volatile long lastRouteStaleTs; // R3：路由判死时刻（5s 内重连用快速退避）

    public SpecifierTcpKeepAlive(Context context) {
        WifiManager wm = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        // P19（专家 T12 方案 2）：LOW_LATENCY 在 MTK 上致 ARP 探测丢包 → NUD_FAILED
        // 周期断流——统一 HIGH_PERF（CAM 模式）
        int lockMode = WifiManager.WIFI_MODE_FULL_HIGH_PERF;
        this.wifiLock = wm.createWifiLock(lockMode, "CarLink:P2pLowLatency");
        this.wifiLock.setReferenceCounted(false);
    }

    public void setDeathListener(DeathListener l) {
        this.deathListener = l;
    }

    public void start(Network specifierNetwork, String goIp) {
        Diag.event("keepalive", "SpecifierTcpKeepAlive.start(goIp=" + goIp
                + ", network=" + (specifierNetwork == null ? "null" : specifierNetwork) + ")");
        stop();
        running.set(true);
        everConnected = false;
        failStreak = 0;
        if (!wifiLock.isHeld()) {
            wifiLock.acquire();
        }

        workerThread = new Thread(() -> {
            int retry = 0;
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                try (Socket socket = new Socket()) {
                    this.activeSocket = socket;
                    // 专项二绑定分流 ——【S2 实证修订（2026-12-07）】v3（network==null）
                    // 不再绑定：p2p0 子网路由在 main 表（Spike S2 实测），普通 socket
                    // 经主表直达 goIp；SO_BINDTODEVICE 内核 4.19 + app uid 必败（CAP_NET_RAW），
                    // 旧失败判定作废。
                    if (specifierNetwork != null) {
                        specifierNetwork.bindSocket(socket);
                    }
                    socket.setTcpNoDelay(true);
                    socket.setSoTimeout(2000); // R3-tune（2026-12-06）：回显 RTT 在视频负载下飙到秒级
                    // P21 TOS=0xB8 ——【T13 假设检验 2026-12-07 摘除】与 Relay 同批（见 LocalP2pRelay）
                    // socket.setTrafficClass(0xB8);
                    socket.connect(new InetSocketAddress(goIp, KEEPALIVE_PORT), 2500);
                    // T7（2026-12-06）：内核级兜底——本 socket 出向包 2s 无 ACK 即 ETIMEDOUT
                    com.hchenpan.carplay.host.adb.SocketTuning.setTcpUserTimeout(socket, 15_000); // P20
                    Log.i(TAG, "保活 TCP 握手成功，NUD_REACHABLE 已刷新");
                    Diag.event("keepalive", "TCP握手成功 → " + goIp + ":" + KEEPALIVE_PORT);
                    everConnected = true;
                    failStreak = 0;
                    retry = 0;

                    OutputStream out = socket.getOutputStream();
                    InputStream in = socket.getInputStream();
                    int pongMiss = 0;
                    boolean everPong = false; // R3-tune：首 PONG 前不计 miss（车机回显线程
                    // 切换到新连接可延迟数秒——15:00 实测新连接饿死 ~10s 的根因之一）
                    while (running.get() && !Thread.currentThread().isInterrupted()) {
                        out.write(0x55);
                        out.flush();
                        int ack;
                        try {
                            ack = in.read();
                        } catch (java.net.SocketTimeoutException te) {
                            if (!everPong) {
                                Diag.event("keepalive", "首 PONG 未达（回显预热期）→ 不计 miss");
                                continue;
                            }
                            pongMiss++;
                            Diag.event("keepalive", "PONG 超时 " + pongMiss + "/3（2s 窗口/1s 周期）");
                            if (pongMiss >= 3) {
                                // R3：连续 3 周期（≈6s+）无 PONG = 路由表被静默销毁（Q-D，
                                // NetworkCallback 不触发）→ 通知 socket 级重建（T6），不拆网
                                Diag.event("keepalive", "连续 3 周期无 PONG → 判定路由静默销毁 → onRouteStale");
                                lastRouteStaleTs = System.currentTimeMillis();
                                if (deathListener != null) {
                                    deathListener.onRouteStale();
                                }
                                break; // 关闭本连接 → 快速重连（新 socket 新路由查找）
                            }
                            continue;
                        }
                        if (ack == -1) {
                            break; // 对端正常关闭（车机回显服务重启）→ 走重连
                        }
                        everPong = true;
                        pongMiss = 0;
                        Thread.sleep(1000L); // R3-tune：1s/周期（500ms 在 MTK 视频负载下必然误判）
                    }
                } catch (Exception e) {
                    if (running.get()) {
                        Log.w(TAG, "保活 TCP 中断: " + e.getMessage());
                    }
                    // 方案A：曾连通（网络活着）后连续失败 = 网络死亡信号（车机重启/GO 网段轮换场景）
                    if (running.get() && everConnected) {
                        failStreak++;
                        if (failStreak >= DEATH_THRESHOLD && deathListener != null) {
                            Diag.event("keepalive", "连续失败 " + failStreak
                                    + " 次（曾连通）→ 判定 specifier 网络死亡");
                            everConnected = false; // 一次性触发（HostService 侧 stop 收尾）
                            deathListener.onKeepAliveDead();
                        }
                    }
                }
                if (!running.get()) {
                    break;
                }
                retry++;
                // R3：路由判死后 5s 内快速重连（500ms）——路由表重建窗口内即恢复保活；
                // 其余（网络死亡重连）保持原退避
                long backoff = (System.currentTimeMillis() - lastRouteStaleTs < 5_000)
                        ? 500L : Math.min(retry * 2, 10) * 1000L;
                Diag.event("keepalive", "TCP断开 → " + backoff + "ms 后重连");
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }, "CarLink-TcpKeepAlive");
        workerThread.start();
    }

    public void stop() {
        Diag.event("keepalive", "SpecifierTcpKeepAlive.stop()");
        running.set(false);
        try {
            if (activeSocket != null) {
                activeSocket.close();
            }
        } catch (IOException ignored) {
        }
        if (workerThread != null) {
            workerThread.interrupt();
            workerThread = null;
        }
        if (wifiLock.isHeld()) {
            wifiLock.release();
        }
    }
}
