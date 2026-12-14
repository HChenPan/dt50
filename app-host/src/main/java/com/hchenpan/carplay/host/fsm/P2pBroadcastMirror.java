package com.hchenpan.carplay.host.fsm;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.NetworkInfo;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;

import com.hchenpan.carplay.host.adb.Diag;

/**
 * 【蓝图埋点 2026-12-09】P2P 系统广播镜像：
 * 注册 WifiP2pManager 全部系统广播，每条 → Diag.bp("P2P.系统广播", ...) 落盘。
 * 专供专家分析框架 P2pStateMachine 内部流转（join 受理后群不成形的卡点定位）。
 * action 字符串直写（部分常量为 @hide，注册接收不受影响）。
 */
public final class P2pBroadcastMirror {
    private static final String A_STATE = "android.net.wifi.p2p.STATE_CHANGED";
    private static final String A_PEERS = "android.net.wifi.p2p.PEERS_CHANGED";
    private static final String A_CONNECTION = "android.net.wifi.p2p.CONNECTION_STATE_CHANGE"; // AOSP 真名（原 CONNECTION_CHANGED 为自造串，永远收不到+连累 filter 失去系统广播豁免）
    private static final String A_THIS_DEVICE = "android.net.wifi.p2p.THIS_DEVICE_CHANGED";
    private static final String A_DISCOVERY = "android.net.wifi.p2p.DISCOVERY_STATE_CHANGED"; // AOSP 真名（原 DISCOVERY_STATE_CHANGE 少 D）

    private P2pBroadcastMirror() {}

    public static void register(Context ctx) {
        IntentFilter f = new IntentFilter();
        f.addAction(A_STATE);
        f.addAction(A_PEERS);
        f.addAction(A_CONNECTION);
        f.addAction(A_THIS_DEVICE);
        f.addAction(A_DISCOVERY);
        // 【小米17 实测 2026-12-14】Android 14+ 非"纯受保护系统广播"的 filter 必须
        // 显式声明导出性，否则 registerReceiver 直接 SecurityException（无法创建服务）
        BroadcastReceiver mirror = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                String a = i.getAction();
                if (a == null) {
                    return;
                }
                switch (a) {
                    case A_CONNECTION: {
                        // 【核心埋点】框架连接状态变化：join 受理后此广播的序列 = 框架内部流转
                        NetworkInfo ni = i.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO);
                        WifiP2pInfo info = i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO);
                        WifiP2pGroup grp = i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_GROUP);
                        Diag.bp("P2P.系统广播", "CONNECTION netInfo="
                                + (ni == null ? "null" : ni.isConnected() + "/" + ni.getDetailedState())
                                + " groupFormed=" + (info != null && info.groupFormed)
                                + " owner=" + (info != null && info.groupOwnerAddress != null
                                        ? info.groupOwnerAddress.getHostAddress() : "?")
                                + " groupName=" + (grp == null ? "null" : grp.getNetworkName()));
                        break;
                    }
                    case A_STATE: {
                        int st = i.getIntExtra("wifi_p2p_state", -1);
                        Diag.bp("P2P.系统广播", "STATE " + (st == 2 ? "ENABLED" : "DISABLED"));
                        break;
                    }
                    case A_DISCOVERY: {
                        int st = i.getIntExtra("discoveryState", -1);
                        Diag.bp("P2P.系统广播", "DISCOVERY " + (st == 1 ? "STARTED" : "STOPPED"));
                        break;
                    }
                    case A_THIS_DEVICE: {
                        WifiP2pDevice dev = i.getParcelableExtra("wifiP2pDevice");
                        Diag.bp("P2P.系统广播", "THIS_DEVICE " + (dev == null ? "null"
                                : dev.deviceName + " " + dev.deviceAddress + " status=" + dev.status));
                        break;
                    }
                    case A_PEERS:
                        Diag.bp("P2P.系统广播", "PEERS_CHANGED");
                        break;
                }
            }
        };
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            // 只收系统广播，不接收其他应用 → NOT_EXPORTED
            ctx.getApplicationContext().registerReceiver(mirror, f,
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            ctx.getApplicationContext().registerReceiver(mirror, f);
        }
    }
}
