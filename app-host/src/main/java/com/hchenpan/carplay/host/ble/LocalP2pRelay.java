package com.hchenpan.carplay.host.ble;

import android.net.Network;

import android.util.Log;

import com.hchenpan.carplay.host.adb.Diag;
import com.hchenpan.carplay.host.adb.LogServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 本地回环中继（doc/15 §0.5 R2 方案 A，已批）：
 *  scrcpy-server（shell 进程，策略路由黑洞）→ 127.0.0.1:<port>
 *    → 本类 accept → network.bindSocket(出站 socket) → 车机 GO:27183
 *  双向透明转发；本机回环转发 <0.1ms，与 scrcpy 官方 localabstract 架构同构。
 *  生命周期：specifier 入网成功后 start，网络丢失后 stop。
 */
public final class LocalP2pRelay {

    public interface StatusListener {
        void onClientConnected(int connId);

        void onClientDisconnected(int connId);

        /** 方案B（2026-12-04 已批）：转发建立前连续失败 N 次 = specifier 网络死亡兜底信号 */
        default void onFatalBindError(String lastReason) {
        }
    }

    private final java.util.function.Supplier<android.net.Network> networkSupplier;
    private final String dstHost;
    private final int dstPort;
    private final int listenPort;
    private final StatusListener listener;
    private ServerSocket listenSocket;
    private Thread acceptThread;
    private final CopyOnWriteArrayList<Thread> workers = new CopyOnWriteArrayList<>();
    /** 【DT50-30】出站 connect 串行锁：保证车机 accept 顺序 = server 开启顺序（video→control） */
    private final Object connectLock = new Object();
    /** 【F-A】全 relay 累计转发字节数（双向所有连接）——FSM 存活看门狗采样源 */
    private final java.util.concurrent.atomic.AtomicLong trafficBytes = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean running;
    private int connSeq;
    /** 方案B：转发建立前失败计数（成功建立/正常断开清零）；阈值与 SpecifierTcpKeepAlive.DEATH_THRESHOLD 一致 */
    private static final int BIND_DEATH_THRESHOLD = 3;
    private volatile int bindFailStreak;
    private volatile boolean bindDeathFired;

    public LocalP2pRelay(java.util.function.Supplier<android.net.Network> networkSupplier, String dstHost, int dstPort, int listenPort,
                         StatusListener listener) {
        this.networkSupplier = networkSupplier;
        this.dstHost = dstHost;
        this.dstPort = dstPort;
        this.listenPort = listenPort;
        this.listener = listener;
    }

    public void start() {
        Diag.event("relay", "LocalP2pRelay.start() listen=" + listenPort
                + " dst=" + dstHost + ":" + dstPort);
        stop();
        running = true;
        bindFailStreak = 0;
        bindDeathFired = false;
        acceptThread = new Thread(() -> {
            try {
                listenSocket = new ServerSocket();
                listenSocket.setReuseAddress(true);
                listenSocket.bind(new InetSocketAddress("127.0.0.1", listenPort));
                while (running) {
                    Socket from = listenSocket.accept();
                    int id = ++connSeq;
                    Thread w = new Thread(() -> relayOne(from, id));
                    workers.add(w);
                    w.start();
                }
            } catch (Exception e) {
                if (running) {
                    LogServer.broadcast("Relay accept 异常: " + e);
                }
            }
        }, "p2p-relay-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        Diag.event("relay", "LocalP2pRelay.stop() wasRunning=" + running);
        running = false;
        try {
            if (listenSocket != null) {
                listenSocket.close();
            }
        } catch (Exception ignored) {
        }
        listenSocket = null;
        for (Thread w : workers) {
            w.interrupt();
        }
        workers.clear();
    }

    /** 单连接中继：两条拷贝线程；任一端 EOF/异常 → 双端关闭 */
    /** 单连接中继：两条拷贝线程；任一方向 EOF → 级联关闭对端（防僵尸半开连接挂死对端解码会话） */
    private void relayOne(Socket from, int id) {
        Diag.event("relay", "relayOne(id=" + id + ") from=" + from.getRemoteSocketAddress());
        Socket to = new Socket();
        boolean established = false;
        try {
            // Q8 + 专项二绑定分流 ——【S2 实证修订（2026-12-07，doc/22 §5.2）】：
            // Network 对象存在（v2 specifier 模式）→ Network.bindSocket（mark 专属路由表）；
            // Network 为 null（v3 原生 p2p0）→【不再绑定】——Spike S2 实测 p2p0 子网路由
            // 在 main 表（192.168.198.0/24 dev p2p0 proto kernel），普通 socket 经主表
            // 直达 goIp；SO_BINDTODEVICE 在内核 4.19 + app uid 下必败（CAP_NET_RAW），
            // 旧"绑定失败 = p2p 接口不可用 → 方案B 自毁"判定作废（16:07:30 实测误杀）。
            Network n = networkSupplier.get();
            if (n != null) {
                n.bindSocket(to);
            }
            // P21 TOS=0xB8（AC_VO）——【T13 假设检验 2026-12-07 摘除】p2p0 实测会话 12s/51s
            // churn：AC_VO TCP 无 ACK 15s 被 TCP_USER_TIMEOUT 杀死，同窗 BE UDP 心跳无间断
            // → 假设"MTK p2p0 的 AC_VO TX 队列挂死（T13 TX Ring 家族）"。摘除 TOS 降回 BE
            // 队列对照：若会话转稳 = 坐实；若仍断 = TX stall 与队列无关，回 TX 差分采样。
            // to.setTrafficClass(0xB8);
            long c0 = System.currentTimeMillis();
            // 【DT50-30 修复 2026-12-07】出站 connect 串行化——server 先开 video 后开 control，
            // relay 按 accept 顺序转发；并发 connect 时完成顺序随机，车机按到达顺序假定
            // 第一个=video → control 先到即交叉配对（6s 流头超时死亡循环，渲染冻结）。
            // 串行化后车机 accept 顺序 = server 开启顺序，配对恒定。
            synchronized (connectLock) {
                Diag.bp("RELAY.出站.connect", "id=" + id + " dst=" + dstHost + ":" + dstPort + " 开始");
                to.connect(new InetSocketAddress(dstHost, dstPort), 5000);
            }
            Diag.bp("RELAY.出站.connect", "id=" + id + " 成功 耗时=" + (System.currentTimeMillis() - c0)
                    + "ms local=" + to.getLocalSocketAddress());
            // 【4A-2.5 2026-12-10 提前执行（专家拍板，doc/49 三、原计划 R6 后）】出站禁用 Nagle：
            // 音频小包（200~800B）在 MTK p2p0 RTT 尖峰（实测 2~3s，doc/22 P20）下被 Nagle
            // 扣停等 ACK，放大为 1.8~2.2s 超级突发（R2 冒烟实锤：视频满 MSS 不受 Nagle 约束
            // F-A=0 流畅；音频 backlog 20ms~2.2s 锯齿、dropped 13/s、underrun 连续）。
            // 禁用后小包直接入内核发送队列按窗口流水线发出。
            to.setTcpNoDelay(true);
            // T7（2026-12-06）：出站 socket 内核级兜底——出向包 2s 无 ACK 即 ETIMEDOUT，
            // 拷贝线程随之退出 → finally 级联关闭双端（杜绝 Q-D 路由销毁后 FIN-WAIT-1
            // 挂死 13-30 分钟、车机半开连接收不到 EOF）
            com.hchenpan.carplay.host.adb.SocketTuning.setTcpUserTimeout(to, 15_000); // P20：2s 在 MTK RTT 尖峰（实测 2-3s）下误杀健康连接
            LogServer.broadcast("Relay#" + id + " ↔ " + dstHost + ":" + dstPort + " 已建立");
            listener.onClientConnected(id);
            established = true;
            bindFailStreak = 0;
            InputStream inA = from.getInputStream();
            OutputStream outA = from.getOutputStream();
            InputStream inB = to.getInputStream();
            OutputStream outB = to.getOutputStream();
            Thread t1 = new Thread(() -> copy(inA, outB, to, "server→车机", id), "relay-a2b-" + id);
            Thread t2 = new Thread(() -> copy(inB, outA, from, "车机→server", id), "relay-b2a-" + id);
            t1.start();
            t2.start();
            t1.join();
            t2.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Diag.bp("RELAY.出站失败", "id=" + id + " established=" + established
                    + " " + e.getClass().getSimpleName() + ": " + e.getMessage());
            LogServer.broadcast("Relay#" + id + " 断开: " + e.getMessage());
            // 方案B：建立前失败（bind/connect/网络不可用）连续计数 → 兜底判定网络死亡
            if (running && !established) {
                bindFailStreak++;
                if (bindFailStreak >= BIND_DEATH_THRESHOLD && !bindDeathFired && listener != null) {
                    bindDeathFired = true;
                    listener.onFatalBindError(e.getMessage());
                }
            }
        } finally {
            if (established) {
                bindFailStreak = 0;
            }
            close(from);
            close(to);
            workers.remove(Thread.currentThread());
            listener.onClientDisconnected(id);
        }
    }

    /** 单向拷贝；EOF/异常 → 关闭对端 socket（级联传播关闭，另一拷贝线程随之退出）。
     *  【蓝图埋点】退出时携带方向/字节数/原因——判读"帧停"发生在哪一段。 */
    private void copy(InputStream in, OutputStream out, Socket peerToClose, String dir, int id) {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
                total += n;
                trafficBytes.addAndGet(n); // 【F-A】看门狗采样源（心跳也计入——存活即有流量）
            }
            Diag.bp("RELAY.拷贝结束", "id=" + id + " [" + dir + "] EOF 对端关闭 bytes=" + total);
            Diag.event("relay", "Relay#" + id + " copy EOF [" + dir + "]（对端关闭）");
        } catch (Exception e) {
            Diag.bp("RELAY.拷贝结束", "id=" + id + " [" + dir + "] 异常 bytes=" + total
                    + " " + e.getClass().getSimpleName() + ": " + e.getMessage());
            Diag.event("relay", "Relay#" + id + " copy 异常 [" + dir + "]: " + e.getMessage());
        } finally {
            close(peerToClose);
        }
    }

    private void close(Socket s) {
        try {
            s.close();
        } catch (Exception ignored) {
        }
    }

    /** 【F-A】累计转发字节快照（FSM 存活看门狗采样；心跳计入——连接活必有增量） */
    public long trafficSnapshot() {
        return trafficBytes.get();
    }
}
