package com.hchenpan.carplay.host.fsm;

import android.os.Handler;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ShellWifiConnector（doc/27 §六-2，2026-12-08 全量合入）：
 * 5555 shell `cmd wifi connect-network` 直连车机 GO（STA 身份）——
 * 绕开 MTK WifiP2pManager 发现盲区与持久群状态机死锁（doc/25 现象 B 根治）。
 *
 * 实测基线（doc/26/27）：
 *  - 5G GO (ch36/5180) 802.11ac 390Mbps，27s NUD 周期断连消失（shell 态 60s+ 零断连）
 *  - 首连 DHCP 失败率 1/2（PS 广播丢包）→ 内置 3.5s 快速重连循环（用户拍板参数）
 *  - GO 换频段 BSSID 变化（56:01→6a:95）→ BSSID 零缓存：不持久化，仅会话内
 *    从 cmd wifi status 动态读取用于断线重连加速（对象重建即清零）
 *
 * 线程模型：内部单线程 executor 串行执行 shell 与轮询；回调投递 fsmHandler。
 */
public class ShellWifiConnector {

    public interface ShellRunner {
        String execSync(String cmd) throws Exception;
    }

    public interface ConnectCallback {
        void onConnected(String localIp, String goIp);

        void onFailed(String reason);
    }

    private static final String TAG = "ShellWifi";
    private static final int DHCP_POLL_INTERVAL_MS = 500;
    private static final int DHCP_WINDOW_MS = 3500;      // 用户拍板：3.5s 快速窗口（round 1-2 热重连）
    private static final int DHCP_WINDOW_COLD_MS = 8000; // 【doc/28 冷启动修复】round 3-4 放宽 8s（杀进程冷启动实测 14s 总预算不够，STA 关联被 P2P 群残留阻塞）
    private static final int DHCP_RETRY_ROUNDS = 4;      // 总预算 3.5+3.5+8+8 = 23s
    private static final String DUMMY_MAC = "02:00:00:00:00:00";

    private final ShellRunner shell;
    private final Handler callbackHandler;
    /** 【doc/28 冷启动修复 2026-12-08】Context——supplicant 状态采样用（区分"关联未完成"vs"DHCP 慢"） */
    private final android.content.Context appCtx;
    private final Object lock = new Object();
    /** 会话内 BSSID（零缓存：仅内存、仅本连接器生命周期、每次成功后刷新） */
    private volatile String sessionBssid;
    private volatile boolean cancelled = false;

    public ShellWifiConnector(android.content.Context ctx, ShellRunner shell, Handler callbackHandler) {
        this.appCtx = ctx.getApplicationContext();
        this.shell = shell;
        this.callbackHandler = callbackHandler;
    }

    /**
     * 【doc/28 冷启动修复 2026-12-08】按轮次取 DHCP 观察窗口：
     * round 1-2 = 3.5s（热重连快路径，wifi 已连时 664ms 即命中）；
     * round 3-4 = 8s（杀进程冷启动：STA 需先拆 P2P 群残留再关联+DHCP，实测 14s 总预算不够）。
     * 总预算 23s；仍失败走 NativeP2pConnector 兜底（该路径未改动，最坏不退化）。
     */
    private static long windowForRound(int round) {
        return round <= 2 ? DHCP_WINDOW_MS : DHCP_WINDOW_COLD_MS;
    }

    /** supplicant 状态采样（无 shell 开销；null 安全）——SHELL.round 归因关键：SCANNING=关联未完成，COMPLETED=等 DHCP */
    private String readSupplicantStateSafe() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    appCtx.getSystemService(android.content.Context.WIFI_SERVICE);
            android.net.wifi.WifiInfo wi = wm == null ? null : wm.getConnectionInfo();
            return wi == null ? "null" : wi.getSupplicantState().toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 取消进行中的连接尝试（FSM 离开 H_P2P_CONNECTING 时调用） */
    public void cancel() {
        cancelled = true;
    }

    /**
     * 发起 STA 直连。bssidHint 允许 null（SSID 直连；BSSID 零缓存原则下由调用方
     * 传最近一次动态读到的值或 null，本类不持久化任何 MAC）。
     */
    public void connect(String ssid, String pwd, String goIp, String bssidHint,
                        ConnectCallback callback) {
        cancelled = false;
        // 【蓝图节点】入参：ssid/pwdLen/goIp/bssidHint（零缓存：bssidHint 仅透传不持久）
        bp("SHELL.connect入口", "ssid=" + ssid + " pwdLen=" + (pwd == null ? -1 : pwd.length())
                + " goIp=" + goIp + " bssidHint=" + (bssidHint == null ? "null(SSID直连)" : bssidHint));
        // 【doc/28 死锁根治 2026-12-08 关键补丁】connect 前强制 supplicant 回 DISCONNECTED——
        // 真凶（dumpsys 实锤 level2FailureCode=REDUNDANT_CONNECTION_ATTEMPT）：断开后 MTK
        // supplicant 自动回 SCANNING 且不再回 DISCONNECTED，AOSP 冗余判定
        //（mLastNetworkId==config.networkId && supplicantState != DISCONNECTED）恒成立
        // → 每次 connect-network 被判冗余静默丢弃 → supplicant 永远 SCANNING → 死锁。
        // app 层 disconnect() 让 supplicant 显式离开 SCANNING，connect 才会被放行。
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    appCtx.getSystemService(android.content.Context.WIFI_SERVICE);
            if (wm != null) {
                String before = readSupplicantStateSafe();
                wm.disconnect();
                Thread.sleep(300);
                // 【supplicant 层直改】reconnect() 直接命令 supplicant 重关联 last SSID
                //（恰为目标 DIRECT-AC-8155）——绕过框架层 REDUNDANT_CONNECTION_ATTEMPT 冗余
                // 判定（该判定在 ClientModeImpl 丢弃 connect-network，supplicant 层不受影响）。
                // reconnect 后 supplicant 自行 assoc → COMPLETED → DHCP → wlan0 IP 出现。
                wm.reconnect();
                Thread.sleep(500);
                bp("SHELL.断开解锁", "disconnect+reconnect 前 supplicant=" + before
                        + " → 后=" + readSupplicantStateSafe()
                        + "（冗余判定死锁解锁：supplicant 层直改，绕过 ClientModeImpl）");
            }
        } catch (Throwable t) {
            bp("SHELL.断开解锁", "调用异常（继续）: " + t);
        }
        // 【doc/28 死锁根治 2026-12-08 确定性补丁】forget 旧保存记录——破坏 REDUNDANT 判定的
        // networkId 相等条件（mTargetNetworkId==mLastNetworkId）：forget 后 connect-network
        // 自动 add 产生新 networkId，与 mLastNetworkId（旧 id）必然不等 → 冗余判定不成立，
        // connect 必然放行。纯 framework 层解锁，不依赖 supplicant/DetailedState 状态
        //（disconnect()/reconnect() 实测均被框架"无活动连接"认知挡成空操作）。
        try {
            String list = shell.execSync("cmd wifi list-networks");
            if (list != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("^\\s*(\\d+)\\s+" + java.util.regex.Pattern.quote(ssid) + "\\b",
                                java.util.regex.Pattern.MULTILINE).matcher(list);
                while (m.find()) {
                    String netId = m.group(1);
                    shell.execSync("cmd wifi forget-network " + netId);
                    bp("SHELL.forget解锁", "forget 旧记录 netId=" + netId
                            + "（新 connect 产生新 networkId，破冗余判定 networkId 相等条件）");
                }
            }
        } catch (Throwable t) {
            bp("SHELL.forget解锁", "执行异常（继续）: " + t);
        }
        if (bssidHint != null && !bssidHint.isEmpty() && !DUMMY_MAC.equals(bssidHint)) {
            sessionBssid = bssidHint; // 仅本次会话使用
        }
        final Thread t = new Thread(() -> {
            String err = null;
            for (int round = 1; round <= DHCP_RETRY_ROUNDS && !cancelled; round++) {
                try {
                    String resp = shell.execSync(buildConnectCmd(ssid, pwd, sessionBssid));
                    if (resp == null || !resp.contains("Connection initiated")) {
                        err = "cmd wifi 受理异常: " + (resp == null ? "null" : resp.trim());
                        // 受理失败 → 短暂退避后重试（autojoin 竞态/瞬时 BUSY）
                        sleepQuiet(1500);
                        continue;
                    }
                    // 【doc/28 冷启动修复】观察窗口按轮次自适应（3.5s 热重连 / 8s 冷启动）
                    long windowMs = windowForRound(round);
                    String prefix = goIp.substring(0, goIp.lastIndexOf('.') + 1);
                    long deadline = System.currentTimeMillis() + windowMs;
                    String localIp = null;
                    long roundStart = System.currentTimeMillis();
                    while (System.currentTimeMillis() < deadline && !cancelled) {
                        sleepQuiet(DHCP_POLL_INTERVAL_MS);
                        localIp = readWlan0Ipv4ByPrefix(prefix);
                        if (localIp != null) {
                            break;
                        }
                    }
                    // 【蓝图节点】每轮出口：轮次/窗口/受理响应/IP 结果/耗时/supplicant 归因
                    //（SCANNING=关联未完成——驱动层被 P2P 残留阻塞；COMPLETED=关联完成等 DHCP）
                    bp("SHELL.round", "round=" + round + "/" + DHCP_RETRY_ROUNDS
                            + " window=" + windowMs + "ms"
                            + " 受理=" + (resp != null && resp.contains("Connection initiated"))
                            + " wlan0Ip=" + (localIp == null ? "未就绪" : localIp)
                            + " supplicant=" + readSupplicantStateSafe()
                            + " 耗时=" + (System.currentTimeMillis() - roundStart) + "ms");
                    if (localIp != null) {
                        sessionBssid = readCurrentBssid(); // 零缓存刷新（会话内）
                        // 【蓝图节点】返回值：localIp + 会话 BSSID（零缓存刷新结果）
                        bp("SHELL.bssid刷新", "sessionBssid=" + sessionBssid + "（会话内存，不持久化）");
                        notifyOk(callback, localIp, goIp);
                        return;
                    }
                    err = "第 " + round + " 轮 wlan0 IP 未就绪（窗口 " + windowMs + "ms，supplicant="
                            + readSupplicantStateSafe() + "）";
                    log(err + " → 快速重连（重发 connect-network 覆盖）");
                    // 快速重连：doc/26 实测 PS 广播丢包致首连 DHCP 偶败，重发连接即成
                    //（该版本 cmd wifi 无 disconnect 子命令——重新受理覆盖当前连接流程）
                } catch (Exception e) {
                    err = "ShellWifiConnector 异常: " + e;
                    sleepQuiet(1500);
                }
            }
            if (!cancelled) {
                // 【蓝图节点】失败出口：总失败原因（含全部轮次摘要）
                bp("SHELL.connect失败", "reason=" + (err == null ? "未知失败" : err)
                        + " 已尝试轮数=" + DHCP_RETRY_ROUNDS);
                notifyFail(callback, err == null ? "未知失败" : err);
            }
        }, "shell-wifi-connect");
        t.setDaemon(true);
        t.start();
    }

    /** 清除保存网络记录（FSM 拆数据面时调用；forget 防跨会话旧记录/BSSID 漂移残留） */
    public void disconnectAndForget(String ssid) {
        cancelled = true;
        // 【蓝图节点】入口：入参 ssid
        bp("SHELL.forget入口", "ssid=" + ssid);
        new Thread(() -> {
            String list = tryShell("cmd wifi list-networks");
            if (list == null) {
                bp("SHELL.forget出口", "list-networks 读取失败 → 无清除");
                return;
            }
            Matcher m = Pattern.compile("^\\s*(\\d+)\\s+" + Pattern.quote(ssid) + "\\b",
                    Pattern.MULTILINE).matcher(list);
            StringBuilder removed = new StringBuilder();
            while (m.find()) {
                String netId = m.group(1);
                tryShell("cmd wifi forget-network " + netId);
                removed.append(netId).append(",");
            }
            sessionBssid = null; // 零缓存清零
            // 【蓝图节点】出口：返回值=清除的 netId 列表
            bp("SHELL.forget出口", "已清除 netId=[" + (removed.length() == 0 ? "无匹配"
                    : removed.substring(0, removed.length() - 1)) + "] sessionBssid 已清零");
        }, "shell-wifi-forget").start();
    }

    // ── 内部 ──

    private String buildConnectCmd(String ssid, String pwd, String bssid) {
        StringBuilder sb = new StringBuilder("cmd wifi connect-network ")
                .append(escapeArg(ssid)).append(" wpa2 ").append(escapeArg(pwd));
        if (bssid != null && !bssid.isEmpty() && !DUMMY_MAC.equals(bssid)) {
            sb.append(" -b ").append(bssid);
        }
        return sb.toString();
    }

    /** 从 cmd wifi status 读当前 BSSID（连接成功后；失败返回 null 不影响主流程） */
    private String readCurrentBssid() {
        try {
            String st = shell.execSync("cmd wifi status");
            if (st == null) {
                return null;
            }
            Matcher m = Pattern.compile("BSSID: ([0-9a-fA-F:]{17})").matcher(st);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** wlan0 的 goIp 网段 IPv4（Java 枚举，无 shell 开销；与 P2pGroupOwner.resolveGoIp 同源） */
    private static String readWlan0Ipv4ByPrefix(String prefix) {
        try {
            NetworkInterface nif = NetworkInterface.getByName("wlan0");
            if (nif == null || !nif.isUp()) {
                return null;
            }
            Enumeration<InetAddress> addrs = nif.getInetAddresses();
            while (addrs.hasMoreElements()) {
                InetAddress a = addrs.nextElement();
                if (a instanceof Inet4Address && !a.isLoopbackAddress()
                        && a.getHostAddress() != null && a.getHostAddress().startsWith(prefix)) {
                    return a.getHostAddress();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private String tryShell(String cmd) {
        try {
            return shell.execSync(cmd);
        } catch (Exception e) {
            return null;
        }
    }

    private static String escapeArg(String v) {
        return "\"" + v.replace("\"", "") + "\"";
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void notifyOk(ConnectCallback cb, String localIp, String goIp) {
        callbackHandler.post(() -> cb.onConnected(localIp, goIp));
    }

    private void notifyFail(ConnectCallback cb, String reason) {
        callbackHandler.post(() -> cb.onFailed(reason));
    }

    private static void log(String s) {
        com.hchenpan.carplay.host.adb.Diag.event(TAG, s);
    }

    /** 【蓝图节点】统一 bp 输出（doc/22 §11.2 对照表格式：node | msg） */
    private static void bp(String node, String msg) {
        com.hchenpan.carplay.host.adb.Diag.bp(node, msg);
    }
}
