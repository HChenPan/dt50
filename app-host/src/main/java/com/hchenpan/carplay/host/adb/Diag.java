package com.hchenpan.carplay.host.adb;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

/**
 * 诊断埋点（联调基建，交付时整文件移除；doc/15 调试策略）：
 *  - 毫秒级时间戳环形缓冲（logcat chatty 折叠/环形覆盖会丢关键行，2026-12-03 实测教训）
 *  - event(): 链路生命周期打点（BLE/specifier/Relay/自连/驻留）
 *  - netSnapshot(): 网络全景快照（全部 Network 的能力/地址——拆网定位专用）
 *  - PC 命令 `diag` 触发 dump() 全量导出经 27184 日志流
 * 线程模型：synchronized ArrayDeque（BLE 回调/主线程/executor 多线程打点，纯观测无业务耦合）。
 */
public final class Diag {

    private static final String TAG = "Diag";
    private static final int CAPACITY = 600;
    private static final ArrayDeque<String> RING = new ArrayDeque<>(CAPACITY);
    /** 本地日志文件（USB 直连环境主通道：adb shell cat 读取，零网络依赖） */
    private static volatile java.io.FileOutputStream fileOut;
    private static volatile Context appCtx;
    private static final SimpleDateFormat FMT =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private Diag() {
    }

    /** 初始化本地日志文件（HostService/FloatService onCreate 调用；路径 getExternalFilesDir/diag.log） */
    public static void init(Context ctx) {
        appCtx = ctx.getApplicationContext();
        openFile();
    }

    private static void openFile() {
        try {
            if (appCtx == null) {
                return;
            }
            java.io.File dir = appCtx.getExternalFilesDir(null);
            if (dir == null) {
                return;
            }
            if (!dir.exists()) {
                dir.mkdirs();
            }
            java.io.File f = new java.io.File(dir, "diag.log");
            // 5MB 轮转：diag.log → diag.1.log
            if (f.length() > 5L * 1024 * 1024) {
                java.io.File old = new java.io.File(dir, "diag.1.log");
                if (old.exists()) {
                    old.delete();
                }
                f.renameTo(old);
            }
            fileOut = new java.io.FileOutputStream(f, true); // append
        } catch (Exception e) {
            Log.w(TAG, "日志文件打开失败: " + e);
            fileOut = null;
        }
    }

    private static void writeToFile(String line) {
        try {
            if (fileOut == null) {
                openFile();
            }
            if (fileOut != null) {
                fileOut.write((line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                fileOut.flush();
            }
        } catch (Exception e) {
            fileOut = null; // 下次 event 重建
        }
    }

    /** 链路事件打点（任何线程） */
    /** 【蓝图埋点漏斗】doc/22 流程节点追踪：bp("节点ID", "说明")。
     *  节点 ID 与《22-最终动工蓝图》§4 状态图/时序图/规则编号一一对应，
     *  全部落盘 diag.log，拉取后可直接与流程图逐节点对照。 */
    public static void bp(String node, String msg) {
        event("bp", node + " | " + msg);
    }

    public static void event(String tag, String msg) {
        String line = FMT.format(new Date()) + " [" + tag + "] " + msg;
        synchronized (RING) {
            if (RING.size() >= CAPACITY) {
                RING.pollFirst();
            }
            RING.addLast(line);
        }
        Log.i(TAG, line);
        writeToFile(line);
    }

    /** 网络全景快照：设备上每个 Network 的传输/能力/地址（拆网/切网定位专用） */
    public static void netSnapshot(Context ctx) {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                event("net", "ConnectivityManager null");
                return;
            }
            event("net", "── 快照开始 ──");
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                LinkProperties lp = cm.getLinkProperties(n);
                if (nc == null) {
                    event("net", "net#" + n.getNetworkHandle() + " （能力不可读/已拆）");
                    continue;
                }
                String ip = "无";
                if (lp != null) {
                    StringBuilder sb = new StringBuilder();
                    for (android.net.LinkAddress a : lp.getLinkAddresses()) {
                        sb.append(a.getAddress().getHostAddress()).append(' ');
                    }
                    ip = sb.toString().trim();
                }
                event("net", "net#" + n.getNetworkHandle()
                        + " transport=" + trans(nc)
                        + " cap=" + caps(nc)
                        + " ip=[" + ip + "]"
                        + (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        ? "" : " 无INTERNET"));
            }
            event("net", "── 快照结束（Build " + Build.VERSION.SDK_INT + "）──");
        } catch (Exception e) {
            event("net", "快照异常: " + e);
        }
    }

    private static String trans(NetworkCapabilities nc) {
        StringBuilder sb = new StringBuilder();
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            sb.append("WIFI ");
        }
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            sb.append("CELL ");
        }
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            sb.append("VPN ");
        }
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) {
            sb.append("BT ");
        }
        return sb.toString().trim();
    }

    private static String caps(NetworkCapabilities nc) {
        StringBuilder sb = new StringBuilder();
        if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            sb.append("INTERNET ");
        }
        if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            sb.append("VALIDATED ");
        }
        if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)) {
            sb.append("TRUSTED ");
        }
        return sb.toString().trim();
    }

    /** 全量导出到 LogServer（PC 命令 `diag` 触发） */
    public static void dump() {
        LogServer.broadcast("===== 诊断快照（被控端）=====");
        writeToFile("===== dump " + FMT.format(new Date()) + " =====");
        synchronized (RING) {
            int i = 0;
            for (Iterator<String> it = RING.iterator(); it.hasNext(); i++) {
                String l = String.format(Locale.US, "%03d %s", i, it.next());
                LogServer.broadcast(l);
                writeToFile(l);
            }
        }
        LogServer.broadcast("===== 快照结束，共 " + RING.size() + " 条 =====");
    }
}
