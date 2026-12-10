package com.hchenpan.carplay.client;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 车机 GO 侧专用 TCP 保活回显端口（27186）——专家方案一补丁（2026-12-03）：
 * 响应手机端 1 字节心跳产生双向 TCP ACK，持续刷新手机端内核 ARP NUD_REACHABLE，
 * 阻止 IpReachabilityMonitor 的 NUD_FAILED → LOST_PROVISIONING 强制拆网；
 * 独立于 27183 视频通道，绝不干扰单解码 accept() 架构。
 * 生命周期：CarLinkService.onGroupReady → start()；onFailure/onDestroy → stop()。
 */
public final class GoKeepAliveEchoServer {
    private static final String TAG = "GoKeepAliveEcho";
    public static final int KEEPALIVE_PORT = 27186;
    /** 跳板指令（2026-12-04 用户协议）：手机经 GO 网络请求热点凭证（蓝牙广播在 MTK
     *  热点开启期间被共存抑制，凭证走 GO 网络 TCP 无带宽限制） */
    public static final String CMD_HOTSPOT_REQ = "HOTSPOT_REQ";
    public static final String CMD_HOTSPOT_DONE = "HOTSPOT_DONE";
    public static final String RSP_HOTSPOT_PREFIX = "HOTSPOT:";

    /** 热点请求回调：conn 为请求连接（凭证就绪后经 sendHotspotCreds 回推） */
    public interface HotspotListener {
        void onHotspotRequested(Socket conn);

        void onHotspotDone();
    }

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    private volatile HotspotListener hotspotListener;
    /** 等待凭证推送的跳板连接（单连接语义；凭证就绪后回推并关闭） */
    private volatile Socket hotspotPendingConn;
    /** 【doc/28-O1 埋点】非协议字节累计（0x55/'H' 之外）——采样防刷屏 */
    private long echoAnomalyCount = 0;

    public void setHotspotListener(HotspotListener l) {
        this.hotspotListener = l;
    }

    /** 热点凭证就绪 → 经请求连接回推手机（用户协议下行） */
    public void sendHotspotCreds(String ssid, String pwd) {
        Socket conn = hotspotPendingConn;
        Diag.event("keepalive", "sendHotspotCreds(ssid=" + ssid + ", pwdLen="
                + (pwd == null ? -1 : pwd.length()) + ", pendingConn=" + (conn != null) + ")");
        if (conn == null) {
            Diag.event("keepalive", "凭证回推失败：无等待中的跳板连接");
            return;
        }
        try {
            String json = new org.json.JSONObject().put("ssid", ssid)
                    .put("pwd", pwd).toString();
            conn.getOutputStream().write((RSP_HOTSPOT_PREFIX + json + "\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            conn.getOutputStream().flush();
            Diag.event("keepalive", "热点凭证已回推 " + ssid);
        } catch (Exception e) {
            Diag.event("keepalive", "凭证回推异常: " + e);
        }
    }

    public void start() {
        if (running) {
            return;
        }
        running = true;
        pool.execute(() -> {
            try (ServerSocket ss = new ServerSocket(KEEPALIVE_PORT)) {
                ss.setReuseAddress(true);
                this.serverSocket = ss;
                Log.i(TAG, "GO 保活回显服务已监听端口: " + KEEPALIVE_PORT);
                Diag.event("keepalive", "GO回显服务就绪 :" + KEEPALIVE_PORT);
                while (running) {
                    Socket client = ss.accept();
                    client.setTcpNoDelay(true);
                    client.setSoTimeout(10_000); // 10 秒无心跳自动清理僵尸连接
                    pool.execute(() -> handleClient(client));
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "GO 保活服务异常: " + e.getMessage());
                }
            }
        });
        // P24（2026-12-06）：UDP 心跳吸收器——手机的 50ms 微心跳是 UDP→GO:27183/udp
        //（本服务此前只听 TCP → 每个 UDP 包触发 ICMP 端口不可达 → 手机 UDP socket 被
        // "毒化"：PortUnreachableException 连续 1 万+ 次，P23 埋点实锤）→ 50ms 心跳
        // 永久停发 → 车机 NUD STALE 化。本监听接收并丢弃（收到即刷新车机侧 NUD for
        // 手机——心跳包的本来的目的），使手机侧 socket 不再被 ICMP 毒化。
        pool.execute(() -> {
            try (java.net.DatagramSocket us = new java.net.DatagramSocket(KEEPALIVE_PORT)) {
                us.setReuseAddress(true);
                Diag.event("keepalive", "UDP 心跳吸收器就绪 :27186/udp（P24）");
                byte[] buf = new byte[64];
                java.net.DatagramPacket pkt = new java.net.DatagramPacket(buf, buf.length);
                long count = 0;
                while (running) {
                    us.receive(pkt);
                    count++;
                    if (count % 1200 == 0) { // 50ms×1200=60s 一条统计（防刷屏）
                        Diag.event("keepalive", "UDP 心跳吸收 " + count + " 包（累计）");
                    }
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "UDP 心跳吸收器异常: " + e.getMessage());
                }
            }
        });
    }

    private void handleClient(Socket socket) {
        // 不用 try-with-resources：跳板连接在 return 后保持开放（凭证回推走同一连接）
        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            Diag.event("keepalive", "手机保活连接接入 " + socket.getInetAddress());
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while (running && (b = in.read()) != -1) {
                if (b == 'H') { // 指令帧入口（0x48 ≠ keepalive 0x55）——缓冲整行
                    line.reset();
                    line.write(b);
                    b = in.read();
                    while (b != -1 && b != '\n') {
                        line.write(b);
                        b = in.read();
                    }
                    String cmd = line.toString("UTF-8").trim();
                    Diag.event("keepalive", "收到指令帧: " + cmd);
                    if (CMD_HOTSPOT_REQ.equals(cmd)) {
                        hotspotPendingConn = socket;
                        socket.setSoTimeout(60_000); // 等车机开热点+回推（延长超时）
                        HotspotListener l = hotspotListener;
                        if (l != null) {
                            l.onHotspotRequested(socket);
                        }
                        return; // 连接保持开放，等 onHotspotReady 回推凭证
                    } else if (CMD_HOTSPOT_DONE.equals(cmd)) {
                        HotspotListener l = hotspotListener;
                        if (l != null) {
                            l.onHotspotDone();
                        }
                        out.write('K'); // ACK
                        out.flush();
                        continue;
                    }
                    // 未知指令：回显 'H' 继续兼容
                    // 【doc/28-O1 埋点 2026-12-08】未知 'H' 行——小写 hotspot_ready 会落到
                    // 这里被当普通回显（对端等不到指令语义），观测对齐协议大小写
                    Diag.bp("ECHO.未知指令", "cmd=" + cmd + "（车机只认 HOTSPOT_REQ/HOTSPOT_DONE）");
                    out.write('H');
                    out.flush();
                    continue;
                }
                // 【doc/28-O1 埋点 2026-12-08】非 'H' 非 0x55 字节走静默回显——O1 大小写
                // bug 长期隐身的根因（小写 'h'=0x68 到此无任何日志）。首次出现即记录，
                // 之后每 50 次采样一条防刷屏（0x55 回显流正常高频，勿逐字节记录）
                if (b != 0x55) {
                    echoAnomalyCount++;
                    if (echoAnomalyCount == 1 || echoAnomalyCount % 50 == 0) {
                        Diag.bp("ECHO.非协议字节", "byte=0x" + String.format("%02X", b)
                                + "（'H'=0x48 指令帧 / 0x55 保活之外）累计=" + echoAnomalyCount);
                    }
                }
                out.write(b);
                out.flush();
            }
        } catch (IOException ignored) {
            // 超时或对端断开，静默释放
        } finally {
            // 跳板连接由 sendHotspotCreds 回推后由手机端关闭，此处不关
            if (hotspotPendingConn != socket) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
            Diag.event("keepalive", "手机保活连接处理结束");
        }
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }
}
