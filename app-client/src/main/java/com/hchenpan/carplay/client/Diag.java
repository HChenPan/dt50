package com.hchenpan.carplay.client;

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
 * 诊断埋点（联调基建，交付时整文件移除；doc/15 调试策略——与 app-host/adb/Diag.java 同款）：
 *  - 毫秒级环形缓冲 + event() 打点 + netSnapshot() 网络全景 + dump() 全量导出
 *  - 车机侧 dump 经 FloatService.plog（27185 日志流）
 */
public final class Diag {

    private static final String TAG = "Diag";
    private static final int CAPACITY = 600;
    private static final ArrayDeque<String> RING = new ArrayDeque<>(CAPACITY);
    private static final SimpleDateFormat FMT =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    /** 本地日志文件（USB 直连环境主通道：adb shell cat 读取，零网络依赖） */
    private static volatile java.io.FileOutputStream fileOut;
    private static volatile Context appCtx;

    private Diag() {
    }

    /** 初始化本地日志文件（FloatService onCreate 调用） */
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
            if (f.length() > 5L * 1024 * 1024) {
                java.io.File old = new java.io.File(dir, "diag.1.log");
                if (old.exists()) {
                    old.delete();
                }
                f.renameTo(old);
            }
            fileOut = new java.io.FileOutputStream(f, true);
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
            fileOut = null;
        }
    }

    /** 【蓝图埋点漏斗】doc/22 流程节点追踪（与手机端同 ID 体系），落盘 diag.log */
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

    /** 全量导出（PC 命令 `diag` 触发），经 FloatService.plog → 27185 流 + 本地文件 */
    public static void dump() {
        FloatService.plog("===== 诊断快照（车机端）=====");
        writeToFile("===== dump " + FMT.format(new Date()) + " =====");
        synchronized (RING) {
            int i = 0;
            for (Iterator<String> it = RING.iterator(); it.hasNext(); i++) {
                FloatService.plog(String.format(Locale.US, "%03d %s", i, it.next()));
            }
        }
        FloatService.plog("===== 快照结束，共 " + RING.size() + " 条 =====");
    }
}
