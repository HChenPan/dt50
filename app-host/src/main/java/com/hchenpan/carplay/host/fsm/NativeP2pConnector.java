package com.hchenpan.carplay.host.fsm;

import android.annotation.SuppressLint;
import android.net.MacAddress;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiInfo;
import android.os.Handler;
import android.util.Log;

import com.hchenpan.carplay.host.adb.Diag;

/**
 * 原生 p2p0 WLAN 直连器（doc/22 §7.2，含 BUG-A / MINOR-D 修正 + E1-E3 落实）。
 * 凭证（SSID/PWD/ownerMac）经 GATT 0002 下发，主动轮询 + Builder 免弹窗直连，
 * 手机强制 GC（groupOwnerIntent=0）。
 */
public class NativeP2pConnector {
    private static final String TAG = "NativeP2p";
    private static final int POLL_PEERS_MAX = 10;   // 【E3】500ms × 10
    private static final int POLL_GROUP_MAX = 12;   // 【BUG-A】1s × 12（12s 对齐 FSM 看门狗）
    private static Context appCtx;                  // 【诊断埋点】wifi 状态采样用

    /** 【诊断埋点】FSM 启动时注入 Context（wifi STA 状态采样用） */
    public static void init(Context ctx) {
        appCtx = ctx.getApplicationContext();
    }

    public interface ConnectCallback {
        void onP2pConnected(String groupOwnerIp);
        void onP2pFailed(String reason);
    }

    private static final WifiP2pManager.ActionListener NO_OP = new WifiP2pManager.ActionListener() {
        @Override public void onSuccess() {}
        @Override public void onFailure(int reason) {}
    };

    /**
     * 【E1 变体兜底】建群失败（超时拿不到 IP）的 GO MAC 黑名单——FSM 重试轮转时跳过，
     * 实现"逐候选收敛"（打印机 → 车机）。成功建群即清空。
     */
    private static final java.util.Set<String> failedMacs =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** 【改造 1+2 2026-12-09】M2 join 重构（doc/24 专家方案）：
     *  ①requestGroupInfo 查群存在性：无群 → 仅 cancelConnect（严禁 removeGroup——
     *    MTK 拆群后驱动归位需 800-1500ms，200ms 内 connect 必入过渡态被吞，02:27 实测）
     *  ②有群 → removeGroup + deletePersistentGroup → 2000ms 强制驱动归位
     *  ③discoverPeers → 轮询匹配（只连 isGroupOwner 的 peer，打印机等非 GO 天然过滤）
     *  ④Builder(SSID+PWD+MAC) 显式 MAC 连接（废除无 MAC 凭证式盲连——MTK p2p 缓存
     *    脏数据致快速循环后 0% 成功，doc/24 Q-C 专家确诊）
     *  ⑤连续 3 次失败 → 上层 svc wifi 驱动级冷复位（HostService 编排） */
    @SuppressLint("MissingPermission")
    public static void connectToGoNative(WifiP2pManager manager, WifiP2pManager.Channel channel,
                                         Handler fsmHandler, String goSsid, String goPwd, String ownerMac,
                                         ConnectCallback callback) {
        if (goSsid == null || goSsid.isEmpty()) {
            callback.onP2pFailed("goSsid 缺失，无法匹配 GO");
            return;
        }
        WifiP2pManager.ActionListener noOp = new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {}
            @Override public void onFailure(int reason) {}
        };
        // ①群存在性检查（改造 2-1：无群严禁 removeGroup）
        manager.requestGroupInfo(channel, grp -> {
            boolean hasResidualGroup = grp != null && grp.getNetworkName() != null;
            if (hasResidualGroup) {
                Diag.bp("P2P.清理", "残留群 → removeGroup + deletePersistentGroup + 2000ms 驱动归位");
                manager.removeGroup(channel, noOp);
                fsmHandler.postDelayed(() -> {
                    P2pGroupCleaner.cleanDirectPersistentGroupsSafely(manager, channel, fsmHandler, () -> {
                        Diag.bp("P2P.清理", "清理完成 → 2000ms 驱动归位 → discoverPeers");
                        fsmHandler.postDelayed(() ->
                                discoverAndConnect(manager, channel, fsmHandler, goSsid, goPwd, ownerMac, callback), 2000);
                    });
                }, 100);
            } else {
                Diag.bp("P2P.清理", "无残留群 → 直接 discoverPeers");
                discoverAndConnect(manager, channel, fsmHandler, goSsid, goPwd, ownerMac, callback);
            }
        });
    }

    /** 发现 peer → 轮询匹配 → 显式 MAC 连接（改造 1：废除无 MAC 盲连——
     *  无 ownerMac 时凭 isGroupOwner 过滤 + 黑名单轮转逐候选收敛） */
    @SuppressLint("MissingPermission")
    private static void discoverAndConnect(WifiP2pManager manager, WifiP2pManager.Channel channel,
                                           Handler fsmHandler, String goSsid, String goPwd, String ownerMac,
                                           ConnectCallback callback) {
        manager.discoverPeers(channel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                pollPeersAndConnect(manager, channel, fsmHandler, goSsid, goPwd, ownerMac, 0, callback);
            }
            @Override public void onFailure(int reason) {
                callback.onP2pFailed("discoverPeers 失败: " + reason);
            }
        });
    }

    /** 【E3】requestPeers 主动轮询（MTK PEERS_AVAILABLE 回调丢失教训），500ms × 10 */
    @SuppressLint("MissingPermission")
    private static void pollPeersAndConnect(WifiP2pManager manager, WifiP2pManager.Channel channel,
                                            Handler fsmHandler, String goSsid, String goPwd, String ownerMac,
                                            int attempt, ConnectCallback callback) {
        if (attempt >= POLL_PEERS_MAX) {
            manager.stopPeerDiscovery(channel, NO_OP);   // 【MINOR-D】no-op 防 null-listener NPE
            callback.onP2pFailed("轮询 10 次未发现 GO: " + ownerMac);
            return;
        }
        manager.requestPeers(channel, peers -> {
            WifiP2pDevice matched = null;
            if (peers != null && peers.getDeviceList() != null) {
                for (WifiP2pDevice dev : peers.getDeviceList()) {
                    if (dev.deviceAddress == null || isDummyMac(dev.deviceAddress)) {
                        continue;
                    }
                    if (failedMacs.contains(dev.deviceAddress)) {
                        continue; // 【兜底】建群失败过（拿不到 IP）的候选跳过
                    }
                    // 【改造 1 2026-12-09】只连 isGroupOwner 的 peer（打印机等非 GO 天然过滤）
                    // + ownerMac 精准匹配（生产路径）+ 黑名单轮转（失败候选跳过）
                    if (!dev.isGroupOwner()) {
                        continue;
                    }
                    boolean macMatch = ownerMac != null && ownerMac.equalsIgnoreCase(dev.deviceAddress);
                    if (ownerMac == null || ownerMac.isEmpty() || macMatch) {
                        matched = dev;
                        break;
                    }
                }
            }
            if (matched != null) {
                manager.stopPeerDiscovery(channel, NO_OP);
                executeDirectConnect(manager, channel, fsmHandler, matched.deviceAddress, goSsid, goPwd, callback);
            } else {
                fsmHandler.postDelayed(() ->
                        pollPeersAndConnect(manager, channel, fsmHandler, goSsid, goPwd, ownerMac, attempt + 1, callback), 500);
            }
        });
    }

    /** 【E2】Builder 传已知 SSID/PWD/MAC（免弹窗决定性入组）；< Q 退化 legacy 形态 */
    @SuppressLint("MissingPermission")
    private static void executeDirectConnect(WifiP2pManager manager, WifiP2pManager.Channel channel,
                                             Handler fsmHandler, String targetMac,
                                             String goSsid, String goPwd, ConnectCallback callback) {
        WifiP2pConfig config;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && goSsid != null && goPwd != null) {
            WifiP2pConfig.Builder b = new WifiP2pConfig.Builder()
                    .setNetworkName(goSsid)
                    .setPassphrase(goPwd);
            if (targetMac != null) {
                b.setDeviceAddress(MacAddress.fromString(targetMac)); // 无 MAC = 凭证式 join（框架自定向）
            }
            config = b.build();
        } else {
            config = new WifiP2pConfig();
            config.deviceAddress = targetMac;
        }
        config.groupOwnerIntent = 0; // 铁律：强制手机为 GC

        manager.connect(channel, config, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                Diag.bp("P2P.connect受理", "目标=" + (targetMac == null ? "SSID定向" : targetMac)
                        + " ssid=" + goSsid + " → 轮询群成形（1s×12）");
                pollGroupFormed(manager, channel, fsmHandler, goSsid, targetMac, 0, callback);
            }
            @Override public void onFailure(int reason) {
                String r = reason == 0 ? "ERROR(0)" : reason == 1 ? "P2P_UNSUPPORTED(1)"
                        : reason == 2 ? "BUSY(2)" : reason == 3 ? "NO_SERVICE_REQUESTS(3)" : String.valueOf(reason);
                Diag.bp("P2P.connect失败", "reason=" + r + "（框架拒绝——状态机残留或射频忙）");
                callback.onP2pFailed("connect 失败, reason=" + reason);
            }
        });
    }

    /**
     * 【BUG-A 修正】connect 受理后一次性 requestConnectionInfo 必然 groupFormed=false
     * （关联需数秒），成功连接会被误报失败。改为 1s × 12 轮询直至群成形
     * （与 P26 已验证的 requestGroupInfo 轮询同形态）。
     * 超时 = 该候选 MAC 进黑名单（【兜底】轮转下一候选）。
     */
    private static void pollGroupFormed(WifiP2pManager manager, WifiP2pManager.Channel channel,
                                        Handler fsmHandler, String goSsid, String targetMac, int attempt, ConnectCallback callback) {
        if (attempt >= POLL_GROUP_MAX) {
            Diag.bp("P2P.群成形超时", "候选进黑名单轮转: " + targetMac + "（历经 " + POLL_GROUP_MAX + "s）");
            failedMacs.add(targetMac);
            callback.onP2pFailed("群未成形（候选进黑名单轮转）: " + targetMac);
            return;
        }
        if (attempt == 0) {
            Diag.bp("P2P.群成形轮询", "开始（1s×12，关联+DHCP 实测 ~12s）");
        }
        manager.requestConnectionInfo(channel, info -> {
            // 【诊断埋点】每轮全状态：群成形 + wifi STA 关联态（LOH 占用射频假说验证）
            String wifiSta = "?";
            if (appCtx != null) {
                WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
                android.net.wifi.WifiInfo wi = wm == null ? null : wm.getConnectionInfo();
                wifiSta = wi == null ? "null" : wi.getSupplicantState() + "/" + wi.getSSID();
            }
            Diag.bp("P2P.群成形轮询", "round " + (attempt + 1) + "/" + POLL_GROUP_MAX
                    + " groupFormed=" + (info != null && info.groupFormed)
                    + " wifiSTA=" + wifiSta);
            if (info != null && info.groupFormed && info.groupOwnerAddress != null) {
                // 【SSID 校验 2026-12-07】群成形 ≠ 连对了目标（办公室打印机也能建群）。
                // requestGroupInfo 取群 SSID 与凭证比对：不符 → removeGroup + 黑名单 + 轮转。
                manager.requestGroupInfo(channel, grp -> {
                    String joinedSsid = grp == null ? null : grp.getNetworkName();
                    if (goSsid != null && goSsid.equals(joinedSsid)) {
                        Diag.bp("P2P.SSID校验", "通过（joined=" + joinedSsid + "）→ 就绪");
                        failedMacs.clear(); // 成功建群：黑名单清空（环境可变，不记仇）
                        callback.onP2pConnected(info.groupOwnerAddress.getHostAddress());
                    } else {
                        Diag.bp("P2P.SSID校验", "不符 joined=" + joinedSsid + " 期望=" + goSsid
                                + " → 拆群黑名单轮转");
                        failedMacs.add(targetMac);
                        manager.removeGroup(channel, NO_OP);
                        callback.onP2pFailed("连错 GO（SSID 不符）: " + joinedSsid);
                    }
                });
            } else {
                fsmHandler.postDelayed(() ->
                        pollGroupFormed(manager, channel, fsmHandler, goSsid, targetMac, attempt + 1, callback), 1000);
            }
        });
    }

    private static boolean isDummyMac(String mac) {
        return "02:00:00:00:00:00".equals(mac) || "00:00:00:00:00:00".equals(mac);
    }
}
