package com.hchenpan.carplay.client;

import android.content.Context;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.hchenpan.carplay.client.Diag;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 车机端 P2P GO 管理器（doc/15 §3.2，doc/10 IviP2pGroupOwner 的纯 Java 改写）：
 *  - 固定凭证 DIRECT-AC-8155（R1：specifier 白名单按 包名+SSID+BSSID 精确匹配，
 *    密码轮换会让白名单永不命中 → 弹窗每次出现，故 SSID/密码均固定）
 *  - 频率阶梯：5180 → 5745 → BAND_5GHZ → AUTO（Q1：setGroupOperatingFrequency=API29
 *    在 DT50 合法；Q2：MTK 驱动 regdomain 未就绪仍可能落 DFS → 显式非 DFS 频率首选，
 *    NoSuchMethodError 防御兜底退 BAND_5GHZ）
 *  - 群组常驻：先查现有群（持久化组复用快速路径，R3）；非固定 SSID 的残留 owner 群先回收
 *  - 线程模型：调用方线程阻塞推进（CountDownLatch）；WifiP2pManager 回调落主 looper
 */
public final class P2pGroupOwner {

    public interface Listener {
        void onGroupReady(String ssid, String passphrase, String goIp, String ownerMac);

        void onFailure(String msg);
    }

    private static final String TAG = "P2pGroupOwner";
    public static final String FIXED_SSID = "DIRECT-AC-8155";
    public static final String FIXED_PASSPHRASE = "ac8155p2p";
    /** 5GHz 非 DFS：UNII-1（36）→ UNII-3（149），doc/06 #81 国内法规域优先级 */
    private static final int[] NON_DFS_FREQS = {5180, 5745};
    private static final long CREATE_TIMEOUT_MS = 6000;
    private static final long READY_TIMEOUT_MS = 8000;
    private static final long GROUPINFO_TIMEOUT_MS = 2000;
    private static final long REMOVE_TIMEOUT_MS = 3000;

    private final WifiP2pManager p2p;
    private final WifiP2pManager.Channel channel;
    private final Context context;
    private final Handler main = new Handler(android.os.Looper.getMainLooper());
    /** 【doc/27 实施 2026-12-08】GO 存续期射频低延迟锁——压制本机 STA 空闲 election
     *  扫描对 GO 信道的打断（doc/26 §二 27s 断连根因之一）。对纯 WifiLock MTK 响应弱
     *  的教训（HostService.java:888）同样适用，此锁是"减害"而非"根治"，叠加 LOWER 层。 */
    private android.net.wifi.WifiManager.WifiLock lowLatencyLock;

    public P2pGroupOwner(Context context) {
        this.context = context;
        p2p = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
        channel = p2p.initialize(context, context.getMainLooper(), null);
        acquireLowLatencyLock();
    }

    /** 【doc/27 实施 2026-12-08】LOW_LATENCY 锁（API29+，旧系统退 HIGH_PERF） */
    private void acquireLowLatencyLock() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    context.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) {
                Diag.bp("C-GO.射频锁", "WifiManager null → 未持有");
                return;
            }
            int mode = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                    ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            lowLatencyLock = wm.createWifiLock(mode, "CarLink:GoLowLatency");
            lowLatencyLock.setReferenceCounted(false);
            lowLatencyLock.acquire();
            // 【蓝图节点】出口：返回值=锁模式与持有状态
            Diag.bp("C-GO.射频锁", "mode=" + mode + " held=" + lowLatencyLock.isHeld()
                    + "（LOW_LATENCY 压制 election 扫描对 GO 的打断）");
        } catch (Throwable t) {
            Diag.bp("C-GO.射频锁", "获取失败（降级运行）: " + t);
            lowLatencyLock = null;
        }
    }

    private static void plog(String s) {
        FloatService.plog(TAG + ": " + s);
    }

    /**
     * 【doc/22 E1 变体 2026-12-07】把本机 P2P 设备名设为 GO SSID——手机 discovery 侧
     * 以 deviceName == goSsid 精准匹配（办公室打印机等 DIRECT-* 干扰源根治）。
     * 本 ROM 的 owner MAC 多源全堵（requestGroupInfo 掩码 02:00 / sysfs address 空 /
     * shell ip link 拒），设备名是唯一无权限依赖的确定性标识。
     */
    public void setGoDeviceName(String ssid) {
        try {
            // SDK 34 桩中 setDeviceName 不可见（隐藏 API）——反射调用，失败优雅降级
            //（手机侧另有失败黑名单轮转兜底，见 NativeP2pConnector）
            java.lang.reflect.Method m = WifiP2pManager.class.getMethod("setDeviceName",
                    WifiP2pManager.Channel.class, String.class, WifiP2pManager.ActionListener.class);
            m.invoke(p2p, channel, ssid, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    plog("P2P 设备名已设为 GO SSID: " + ssid);
                }
                @Override public void onFailure(int reason) {
                    plog("setDeviceName 失败 reason=" + reason + "（匹配退化为黑名单轮转）");
                }
            });
        } catch (Throwable t) {
            plog("setDeviceName 反射异常: " + t);
        }
    }

    /** 入口：复用持久化组（快速路径）→ 残留回收 → 频率阶梯 → AUTO 兜底 */
    public void ensureGroup(Listener listener) {
        new Thread(() -> {
            try {
                WifiP2pGroup g = awaitGroupInfo();
                if (isOurs(g) && resolveGoIp(g.getInterface()) != null) {
                    plog("复用活跃持久化组（快速路径）");
                    emit(g, listener);
                    return;
                }
                if (isOurs(g)) {
                    // 持久化组数据存在但群不活跃（MTK 空闲拆除）→ 走阶梯重建
                    plog("持久化组数据在但群不活跃 → 重建");
                    removeGroupSync();
                }
                if (g != null && g.isGroupOwner()) {
                    plog("回收残留 owner 群: " + g.getNetworkName());
                    removeGroupSync();
                    g = awaitGroupInfo();
                }
                // 阶梯：STA 同频优先（SCC，Q9：MCC 在 MTK 上会驱动级拆群）→ 非 DFS → 5G BAND → AUTO
                // 国家码激活（2026-12-03 专家解法）：无 STA 时 MTK 驱动缺国家码会导致
                // createGroup 受理但 passphrase 永不出现（wpa_supplicant 卡信道合法性校验）。
                // startScan 扫到邻居 Beacon 的 802.11d 国家码即激活射频（无需连接任何 AP）。
                try {
                    android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                            context.getSystemService(Context.WIFI_SERVICE);
                    wm.startScan();
                    Thread.sleep(1500); // 等扫描落地并加载国家码
                    FloatService.plog(TAG + ": 国家码激活扫描完成（邻居 Beacon 802.11d）");
                } catch (Exception ignored) {
                }
                for (Integer step : buildLadder()) {
                    if (tryCreateGroup(step)) {
                        emit(awaitGroupInfo(), listener);
                        return;
                    }
                }
                listener.onFailure("频率阶梯与自动选频均失败");
            } catch (Exception e) {
                listener.onFailure("建群异常: " + e);
            }
        }, "p2p-ensure").start();
    }

    /**
     * 频率阶梯（doc/15 终版）：STA 5GHz 非 DFS 同频优先（SCC 吞吐最优且 MTK 不拆群）
     * → 固定非 DFS（5180/5745）→ BAND_5GHZ → AUTO。
     * 编码：step>0 = 精确频率；-1 = BAND_5GHZ；-2 = AUTO。
     * STA 在 2.4GHz 时跳过同频步（2.4G GO 吞吐差，交给 AUTO 自行落点）。
     */
    private java.util.List<Integer> buildLadder() {
        java.util.List<Integer> ladder = new java.util.ArrayList<>();
        Integer sta = staFrequency();
        if (sta != null) {
            ladder.add(sta);
        }
        // 【doc/27 固化 2026-12-08】5G 优先（原"验证临时改动"转正）：国家码实测 CN 已激活，
        // createGroup(5180) 受理=true 且 1s 群就绪（doc/27 实测）；2026-12-03"5G 卡死
        // wpa_supplicant"前科的前提（国家码未激活）已不存在。BAND_2GHZ 保留为兜底步。
        for (int f : NON_DFS_FREQS) {
            if (!ladder.contains(f)) {
                ladder.add(f);
            }
        }
        ladder.add(-3); // BAND_2GHZ 兜底（编码 -3，tryCreateGroup 处理）
        ladder.add(-1); // BAND_5GHZ
        ladder.add(-2); // AUTO
        // 【蓝图节点】返回值：阶梯序列（5G 优先固化后实证轨迹）
        Diag.bp("C-GO.阶梯", "ladder=" + ladder + "（STA同频:" + sta + " → 5G非DFS → 2.4G兜底 → AUTO）");
        return ladder;
    }

    /** 当前 STA 频率（5GHz 非 DFS 才返回；DFS 段/2.4G/未连接返回 null） */
    private Integer staFrequency() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    context.getSystemService(Context.WIFI_SERVICE);
            android.net.wifi.WifiInfo info = wm.getConnectionInfo();
            if (info == null || info.getBSSID() == null) {
                return null;
            }
            int f = info.getFrequency();
            // 非 DFS 5GHz：UNII-1（5150-5250，ch36-48）与 UNII-3（5735-5835，ch149-165）
            if ((f >= 5150 && f <= 5250) || (f >= 5735 && f <= 5835)) {
                return f;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * 看门狗专用：异步检查（回调在主 looper 直接判定——主线程调用时 latch.await 会自死锁，
     * requestGroupInfo 回调同排队主 looper 永不触发 → 每次误判群丢失 → 无谓重建循环）。
     * 群在→onGroupReady，丢失/不活跃→onFailure。
     */
    public void checkGroupAlive(Listener listener) {
        p2p.requestGroupInfo(channel, g -> {
            if (isOurs(g) && resolveGoIp(g.getInterface()) != null) {
                listener.onGroupReady(g.getNetworkName(), g.getPassphrase(),
                        resolveGoIp(g.getInterface()),
                        g.getOwner() != null ? g.getOwner().deviceAddress : null);
            } else {
                listener.onFailure("群丢失或不活跃");
            }
        });
    }

    /** 残留组回收（doc/13 3.2：removeGroup 直至消失） */
    public void removeGroupSync() {
        // 【改造 3 2026-12-09】拆群触发点堆栈追踪——定位 10:44:32 车机自拆群元凶
        Diag.bp("C-GO.拆群触发", "removeGroupSync 调用堆栈: "
                + Log.getStackTraceString(new Throwable()));
        CountDownLatch latch = new CountDownLatch(1);
        p2p.removeGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                latch.countDown();
            }

            @Override
            public void onFailure(int reason) {
                latch.countDown();
            }
        });
        try {
            latch.await(REMOVE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
    }

    /** 固定凭证判断：owner 态 + SSID 匹配 + passphrase 就绪 */
    private boolean isOurs(WifiP2pGroup g) {
        return g != null && g.isGroupOwner()
                && FIXED_SSID.equals(g.getNetworkName())
                && g.getPassphrase() != null && !g.getPassphrase().isEmpty();
    }

    /** 单次建群：step 编码见 buildLadder。受理（6s 超时）→ 轮询群信息直至 passphrase 出现（8s 超时） */
    private boolean tryCreateGroup(Integer step) {
        WifiP2pConfig.Builder b = new WifiP2pConfig.Builder()
                .setNetworkName(FIXED_SSID)
                .setPassphrase(FIXED_PASSPHRASE);
        String desc;
        try {
            if (step != null && step > 0) {
                b.setGroupOperatingFrequency(step); // 研究结论 Q1：API 29
                desc = String.valueOf(step);
            } else if (step != null && step == -3) {
                b.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ);
                desc = "BAND_2GHZ"; // 无 STA 时国家码未激活：2.4GHz ch1/6/11 全球通用（专家解法）
            } else if (step != null && step == -1) {
                b.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ);
                desc = "BAND_5GHZ";
            } else {
                b.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO);
                desc = "AUTO";
            }
        } catch (NoSuchMethodError e) {
            // 防御兜底：频率 API 不可用时退 5GHz BAND（Q2：系统默认避 DFS 为主）
            FloatService.plog(TAG + ": setGroupOperatingFrequency 不可用，退 BAND_5GHZ");
            b.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ);
            desc = "BAND_5GHZ(兜底)";
        }
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] ok = {false};
        p2p.createGroup(channel, b.build(), new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                ok[0] = true;
                latch.countDown();
            }

            @Override
            public void onFailure(int reason) {
                ok[0] = false;
                latch.countDown();
            }
        });
        boolean accepted;
        try {
            accepted = latch.await(CREATE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return false;
        }
        plog("createGroup(" + desc + ") 受理=" + accepted);
        if (!accepted) {
            return false;
        }
        // 受理 ≠ 群就绪：轮询至 passphrase 出现
        long deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            WifiP2pGroup g = awaitGroupInfo();
            if (g != null && g.isGroupOwner()
                    && g.getPassphrase() != null && !g.getPassphrase().isEmpty()) {
                plog("群就绪 ssid=" + g.getNetworkName());
                return true;
            }
            sleepQuiet(300);
        }
        plog("群就绪超时（passphrase 未出现）");
        return false;
    }

    private WifiP2pGroup awaitGroupInfo() {
        CountDownLatch latch = new CountDownLatch(1);
        WifiP2pGroup[] out = {null};
        p2p.requestGroupInfo(channel, g -> {
            out[0] = g;
            latch.countDown();
        });
        try {
            latch.await(GROUPINFO_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        return out[0];
    }

    private void emit(WifiP2pGroup g, Listener listener) {
        if (g == null || g.getPassphrase() == null || g.getPassphrase().isEmpty()) {
            listener.onFailure("群信息不完整");
            return;
        }
        String goIp = resolveGoIp(g.getInterface());
        String ownerMac = g.getOwner() != null ? g.getOwner().deviceAddress : null;
        listener.onGroupReady(g.getNetworkName(), g.getPassphrase(), goIp, ownerMac);
    }

    /**
     * GO 群活跃性三重校验 + IPv4 解析（S2：持久化组假阳性防护——doc/15 第三批）：
     * ①网卡名匹配 p2p-/p2p0 ②isUp()=true ③绑定 IPv4——任一不满足返回 null（群不活跃信号）。
     * 接口名缺失时按 p2p 前缀兜底搜索（MTK 用 p2p0，QCOM 用 p2p-wlan0-0）。
     */
    private String resolveGoIp(String ifName) {
        try {
            java.net.NetworkInterface ni = ifName != null && !ifName.isEmpty()
                    ? java.net.NetworkInterface.getByName(ifName) : null;
            if (ni == null) {
                Enumeration<java.net.NetworkInterface> all = java.net.NetworkInterface.getNetworkInterfaces();
                while (all != null && all.hasMoreElements()) {
                    java.net.NetworkInterface n = all.nextElement();
                    if (n.getName().startsWith("p2p") || n.getName().equals("wlan0")) {
                        ni = n;
                        break;
                    }
                }
            }
            if (ni != null && ni.isUp()) {
                Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address) {
                        return a.getHostAddress(); // 三重校验全过：群真实活跃
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null; // 任一校验失败：群不活跃（假阳性防护）
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
