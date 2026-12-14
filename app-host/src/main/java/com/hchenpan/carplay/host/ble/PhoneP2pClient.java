package com.hchenpan.carplay.host.ble;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.MacAddress;
import android.util.Log;

import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Handler;
import android.os.Looper;

import com.hchenpan.carplay.host.adb.LogServer;
import com.hchenpan.carplay.host.adb.Diag;

import java.util.List;

/**
 * 手机端 specifier 静默入网（doc/15 §3.3，doc/10 PhoneP2pClient 的纯 Java 改写）：
 *  - **精确 setSsid + setBssid**（R1：白名单按 包名+SSID+BSSID 匹配——BSSID 由手机端
 *    getScanResults() 匹配 SSID 推导，GO 接口 MAC 被系统匿名化不可直接取）
 *  - removeCapability(INTERNET)：网络不参与默认路由竞争，蜂窝上网不受影响（Q8）
 *  - NetworkCallback 由前台服务持有（R4：进程死亡系统即拆除网络）
 *  - 首上车一次系统弹窗，白名单持久化后终身静默（R1：mUserApprovedAccessPoints，
 *    覆盖安装保留/卸载清除，Android 11 源码实证）
 */
public final class PhoneP2pClient {

    private static final long JOIN_TIMEOUT_MS = 60_000; // 首配需人工点系统弹窗（人手速度），12s 会拆掉已连接的网络（实测教训）

    private final ConnectivityManager cm;
    private final WifiManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Network network;
    private volatile android.net.ConnectivityManager.NetworkCallback callback;
    private final Context context;
    /** WifiP2pManager/Channel 单例（专家：每次 connect 重复 initialize 且未等
     *  CMD_CHANNEL_HALF_CONNECTED 是 reason=0 的元凶之一——构造时初始化一次，终身复用） */
    private volatile android.net.wifi.p2p.WifiP2pManager p2pManager;
    private volatile android.net.wifi.p2p.WifiP2pManager.Channel v3Channel;
    /** AOSP WifiP2pManager.WIFI_P2P_CONNECTION_STATE_CHANGED_ACTION 的字面量
     *  （compileSdk 符号解析异常时直接用字面量，值稳定） */
    private static final String P2P_CONN_STATE_ACTION = "android.net.wifi.p2p.CONNECTION_STATE_CHANGE";

    public PhoneP2pClient(Context context) {
        this.context = context.getApplicationContext();
        cm = context.getSystemService(ConnectivityManager.class);
        wm = context.getSystemService(WifiManager.class);
    }

    private android.net.wifi.p2p.WifiP2pManager p2pManager() {
        if (p2pManager == null) {
            p2pManager = (android.net.wifi.p2p.WifiP2pManager)
                    context.getSystemService(Context.WIFI_P2P_SERVICE);
        }
        return p2pManager;
    }

    private synchronized android.net.wifi.p2p.WifiP2pManager.Channel p2pChannel() {
        if (v3Channel == null) {
            v3Channel = p2pManager().initialize(context, Looper.getMainLooper(), null);
        }
        return v3Channel;
    }

    /** 【doc/22 M1】FSM NativeP2pConnector 专用：复用本客户端的单例 manager/channel（勿另行 initialize） */
    public synchronized android.net.wifi.p2p.WifiP2pManager managerAccessor() {
        return p2pManager();
    }

    /** 【doc/22 M1】同上：单例 Channel */
    public synchronized android.net.wifi.p2p.WifiP2pManager.Channel channelAccessor() {
        return p2pChannel();
    }

    /**
     * 数据面双保险绑定（专家 Q2 途径一，专项二终局）：
     * ①枚举 p2p 接口（名称 p2p 开头、UP、持 IPv4）②bind(p2p0Ip) 锁源地址
     * ③SO_BINDTODEVICE 强制路由出接口=p2p0——绕过 netd fwmark 策略路由（无
     * NetworkAgent 时 ConnectivityManager 不分配 netId，纯 bind 源 IP 会
     * ENETUNREACH——Step A 实测）。Linux 5.7+ 内核已移除 CAP_NET_RAW 要求，
     * 普通 app 直接调用合法。setsockoptIfreq 经反射（compileSdk 符号裁剪规避），
     * SOL_SOCKET=1、SO_BINDTODEVICE=25 为 Linux 标准常量值。
     *
     * @return true = 双模绑定成功；false = p2p 接口不可用（调用方回退 Network.bindSocket）
     */
    public static boolean bindToP2pDevice(java.net.Socket socket) {
        try {
            java.net.NetworkInterface nif = findP2pInterface();
            if (nif == null) {
                return false;
            }
            java.net.Inet4Address v4 = firstIPv4(nif);
            if (v4 == null) {
                return false;
            }
            socket.bind(new java.net.InetSocketAddress(v4, 0));
            android.os.ParcelFileDescriptor pfd = android.os.ParcelFileDescriptor.fromSocket(socket);
            invokeBindToDevice(pfd.getFileDescriptor(), nif.getName());
            Diag.event("p2p", "SO_BINDTODEVICE 双保险绑定 " + nif.getName()
                    + " ip=" + v4.getHostAddress());
            return true;
        } catch (Exception e) {
            Diag.event("p2p", "SO_BINDTODEVICE 绑定失败（回退 Network.bindSocket）: " + e);
            return false;
        }
    }

    /** DatagramSocket 版（心跳/UDP 通道） */
    public static boolean bindToP2pDevice(java.net.DatagramSocket socket) {
        try {
            java.net.NetworkInterface nif = findP2pInterface();
            if (nif == null) {
                return false;
            }
            java.net.Inet4Address v4 = firstIPv4(nif);
            if (v4 == null) {
                return false;
            }
            socket.bind(new java.net.InetSocketAddress(v4, 0));
            android.os.ParcelFileDescriptor pfd =
                    android.os.ParcelFileDescriptor.fromDatagramSocket(socket);
            invokeBindToDevice(pfd.getFileDescriptor(), nif.getName());
            Diag.event("p2p", "SO_BINDTODEVICE(UDP) 绑定 " + nif.getName());
            return true;
        } catch (Exception e) {
            Diag.event("p2p", "SO_BINDTODEVICE(UDP) 失败: " + e);
            return false;
        }
    }

    /** 反射调用 android.system.Os.setsockoptIfreq（Linux SOL_SOCKET=1、SO_BINDTODEVICE=25） */
    private static void invokeBindToDevice(java.io.FileDescriptor fd, String ifName) throws Exception {
        Class<?> osCls = Class.forName("android.system.Os");
        java.lang.reflect.Method m = osCls.getMethod("setsockoptIfreq",
                java.io.FileDescriptor.class, int.class, int.class, String.class);
        m.invoke(null, fd, 1 /* SOL_SOCKET */, 25 /* SO_BINDTODEVICE */, ifName);
    }

    private static java.net.NetworkInterface findP2pInterface() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (ni.isUp() && !ni.isLoopback() && ni.getName().startsWith("p2p")
                        && firstIPv4(ni) != null) {
                    return ni;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static java.net.Inet4Address firstIPv4(java.net.NetworkInterface ni) {
        java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
        while (addrs.hasMoreElements()) {
            java.net.InetAddress a = addrs.nextElement();
            if (a instanceof java.net.Inet4Address) {
                return (java.net.Inet4Address) a;
            }
        }
        return null;
    }

    public interface Listener {
        /** 入网成功（主线程，Network 可用于 bindSocket） */
        void onReady(Network network);

        /** 链路丢失（主线程） */
        void onLost();

        /** 12s 入网超时（主线程） */
        void onUnavailable();
    }

    /**
     * 专项二 v3（2026-12-04 专家终局方案）：WifiP2pManager.connect 直连——
     * 无 NetworkAgent 注册（MtkWifiService 无从回收伴生网络），群由 WifiP2pService
     * 直管；数据面走 p2p 接口源地址绑定（resolveP2pLocalIp，socket.bind）。
     * listener.onReady(null)——Network 为 null 表示 v3 模式（调用方 bindIp 优先）。
     * 需要 API 30+（WifiP2pConfig.Builder.setNetworkName，DT50 Android 11 ✓）。
     */
    public void connectViaP2pManager(String ssid, String passphrase, Listener l) {
        Diag.event("p2p", "connectViaP2pManager(ssid=" + ssid + ", pwdLen="
                + (passphrase == null ? -1 : passphrase.length()) + ") v3 模式");
        android.net.wifi.p2p.WifiP2pManager manager = p2pManager();
        if (manager == null) {
            Diag.event("p2p", "v3 失败：WifiP2pManager 不可用");
            main.post(l::onUnavailable);
            return;
        }
        final android.net.wifi.p2p.WifiP2pManager.Channel channel = p2pChannel();
        if (channel == null) {
            Diag.event("p2p", "v3 失败：channel 初始化失败");
            main.post(l::onUnavailable);
            return;
        }
        // 5 步原子清理序列（专家定稿，connect 前必须执行，否则状态机锁定 reason=0）：
        // GroupCreatedState 残留 + 同名持久群 + 未取消的协商——全部清干净再 connect。
        // 独立线程逐步执行（每步间隔 150ms），完成后进入 connect。
        new Thread(() -> {
            try {
                // 步骤 1：注销 specifier 网络回调（若在途）——释放 p2p0 占用
                release();
                Thread.sleep(150);
                // 步骤 2：取消残留连接协商（退出 GroupNegotiationState）
                try {
                    manager.cancelConnect(channel, new android.net.wifi.p2p.WifiP2pManager.ActionListener() {
                        @Override
                        public void onSuccess() {
                            Diag.event("p2p", "清理序列 cancelConnect ✓");
                        }

                        @Override
                        public void onFailure(int reason) {
                            Diag.event("p2p", "清理序列 cancelConnect 忽略 reason=" + reason);
                        }
                    });
                } catch (Exception ignored) {
                }
                Thread.sleep(150);
                // 步骤 3：退出残留群组（GroupCreatedState → InactiveState）
                try {
                    manager.removeGroup(channel, new android.net.wifi.p2p.WifiP2pManager.ActionListener() {
                        @Override
                        public void onSuccess() {
                            Diag.event("p2p", "清理序列 removeGroup ✓");
                        }

                        @Override
                        public void onFailure(int reason) {
                            Diag.event("p2p", "清理序列 removeGroup 忽略 reason=" + reason);
                        }
                    });
                } catch (Exception ignored) {
                }
                Thread.sleep(150);
                // 步骤 4：反射删除同名持久群（deletePersistentGroup 为 @hide——盲删 netId 0..31，
                // 空 netId 删除失败无副作用；车机固定 SSID DIRECT-AC-8155 的历史记录全部清掉）
                java.lang.reflect.Method delM = manager.getClass().getMethod(
                        "deletePersistentGroup",
                        android.net.wifi.p2p.WifiP2pManager.Channel.class,
                        int.class,
                        android.net.wifi.p2p.WifiP2pManager.ActionListener.class);
                for (int netId = 0; netId < 32; netId++) {
                    try {
                        delM.invoke(manager, channel, netId, new android.net.wifi.p2p.WifiP2pManager.ActionListener() {
                            @Override
                            public void onSuccess() {
                            }

                            @Override
                            public void onFailure(int reason) {
                            }
                        });
                    } catch (Exception ignored) {
                    }
                }
                Diag.event("p2p", "清理序列 deletePersistentGroup 盲删 0..31 完成");
                Thread.sleep(300);
                // 步骤 5：轻扫刷新信道状态（可选但推荐）
                try {
                    manager.discoverPeers(channel, new android.net.wifi.p2p.WifiP2pManager.ActionListener() {
                        @Override
                        public void onSuccess() {
                            Diag.event("p2p", "清理序列 discoverPeers ✓");
                        }

                        @Override
                        public void onFailure(int reason) {
                            Diag.event("p2p", "清理序列 discoverPeers 忽略 reason=" + reason);
                        }
                    });
                } catch (Exception ignored) {
                }
                Thread.sleep(300);
                // 清理完成 → 正式 connect（channel 已就绪）
                main.post(() -> doConnectV3(manager, channel, ssid, passphrase, l));
            } catch (Exception e) {
                Diag.event("p2p", "清理序列异常: " + e);
                main.post(l::onUnavailable);
            }
        }, "p2p-cleanup").start();
    }

    private void doConnectV3(android.net.wifi.p2p.WifiP2pManager manager,
                             android.net.wifi.p2p.WifiP2pManager.Channel channel,
                             String ssid, String passphrase, Listener l) {
        // R1-T11：peer 轮询——discoverPeers 后 mPeers 填充需要时间（扫描 1-3s），
        // 每 500ms 轮询一次（最多 10 轮），找到 GO（非伪 MAC）即 connect
        pollPeersAndConnect(manager, channel, ssid, passphrase, l, 10);
    }

    private void pollPeersAndConnect(android.net.wifi.p2p.WifiP2pManager manager,
                                     android.net.wifi.p2p.WifiP2pManager.Channel channel,
                                     String ssid, String passphrase, Listener l, int triesLeft) {
        try {
            manager.requestPeers(channel, peerList -> {
                android.net.wifi.p2p.WifiP2pDevice go = null;
                int peers = 0;
                if (peerList != null) {
                    for (android.net.wifi.p2p.WifiP2pDevice d : peerList.getDeviceList()) {
                        peers++;
                        Diag.event("p2p", "peer: name=" + d.deviceName + " addr="
                                + d.deviceAddress + " status=" + d.status);
                        if (go == null && d.deviceAddress != null
                                && !d.deviceAddress.isEmpty()
                                && !"02:00:00:00:00:00".equals(d.deviceAddress)) {
                            go = d; // 伪 MAC 过滤（专家 T11 根因 #1/#2）
                        }
                    }
                }
                if (go == null && triesLeft > 1) {
                    Diag.event("p2p", "peer 轮询未找到 GO（peers=" + peers + "）→ 500ms 后重试（剩 "
                            + (triesLeft - 1) + "）");
                    main.postDelayed(() -> pollPeersAndConnect(
                            manager, channel, ssid, passphrase, l, triesLeft - 1), 500);
                    return;
                }
                android.net.wifi.p2p.WifiP2pConfig.Builder b =
                        new android.net.wifi.p2p.WifiP2pConfig.Builder()
                                .setNetworkName(ssid)
                                .setPassphrase(passphrase);
                if (go != null) {
                    // 专家 T11：deviceAddress 必须为 GO 的真实 P2P MAC（缺失/伪 MAC=reason=0）
                    try {
                        b.setDeviceAddress(android.net.MacAddress.fromString(go.deviceAddress));
                        Diag.event("p2p", "connect 目标 GO MAC=" + go.deviceAddress);
                    } catch (Exception e) {
                        Diag.event("p2p", "MAC 解析失败: " + e + " → 无地址 connect（兜底）");
                    }
                } else {
                    Diag.event("p2p", "peer 轮询耗尽仍无有效 GO → 无地址 connect（兜底）");
                }
                android.net.wifi.p2p.WifiP2pConfig config = b.build();
                config.groupOwnerIntent = 0; // 强制手机做 GC（专家 T11）
                manager.connect(channel, config, new android.net.wifi.p2p.WifiP2pManager.ActionListener() {
                    @Override
                    public void onSuccess() {
                        Diag.event("p2p", "v3 connect 受理成功 → 等待群连接与 IP 分配");
                        registerV3ConnectionWatch(ssid, passphrase, l);
                    }

                    @Override
                    public void onFailure(int reason) {
                        Diag.event("p2p", "v3 connect 失败 reason=" + reason);
                        main.post(l::onUnavailable);
                    }
                });
            });
        } catch (Exception e) {
            Diag.event("p2p", "peer 轮询异常: " + e);
            main.post(l::onUnavailable);
        }
    }

    /** v3 连接监视：CONNECTION_STATE_CHANGED 广播 → 群连接确认 → 轮询本机 IP 分配 → onReady */
    private void registerV3ConnectionWatch(String ssid, String passphrase, Listener l) {
        try {
            android.content.IntentFilter vf = new android.content.IntentFilter(
                    P2P_CONN_STATE_ACTION);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(v3ConnReceiver, vf, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(v3ConnReceiver, vf);
            }
        } catch (Exception e) {
            Diag.event("p2p", "v3 广播注册失败: " + e);
            main.post(l::onUnavailable);
            return;
        }
        v3IpPoll = new Runnable() {
            int rounds;

            @Override
            public void run() {
                String ip = resolveP2pLocalIp();
                rounds++;
                if (ip != null) {
                    Diag.event("p2p", "v3 本机 IP 分配 " + ip + "（第 " + rounds + " 轮）→ onReady(null)");
                    main.post(() -> l.onReady(null)); // Network=null = v3 模式标记
                    return;
                }
                if (rounds >= 30) { // 15s IP 分配窗口
                    Diag.event("p2p", "v3 IP 分配超时（15s）");
                    main.post(l::onUnavailable);
                    return;
                }
                main.postDelayed(this, 500);
            }
        };
        main.postDelayed(v3IpPoll, 500);
    }

    private android.content.BroadcastReceiver v3ConnReceiver;
    private Runnable v3IpPoll;

    /** v3 模式资源清理（断群 + 注销广播 + 停轮询） */
    public void releaseV3() {
        try {
            if (v3ConnReceiver != null) {
                context.unregisterReceiver(v3ConnReceiver);
            }
        } catch (Exception ignored) {
        }
        if (v3IpPoll != null) {
            main.removeCallbacks(v3IpPoll);
        }
        v3ConnReceiver = null;
        v3IpPoll = null;
        if (v3Channel != null) {
            try {
                android.net.wifi.p2p.WifiP2pManager manager =
                        (android.net.wifi.p2p.WifiP2pManager)
                                context.getSystemService(Context.WIFI_P2P_SERVICE);
                if (manager != null) {
                    manager.removeGroup(v3Channel, new android.net.wifi.p2p.WifiP2pManager.ActionListener() {
                        @Override
                        public void onSuccess() {
                            Diag.event("p2p", "v3 removeGroup 成功（断群）");
                        }

                        @Override
                        public void onFailure(int reason) {
                            Diag.event("p2p", "v3 removeGroup 失败 reason=" + reason);
                        }
                    });
                }
            } catch (Exception ignored) {
            }
            v3Channel = null;
        }
    }

    /**
     * 静默入网（主线程调用）。bssid 可为 null（退化为仅 SSID 匹配——可能触发一次弹窗）。
     */
    public void connect(String ssid, String passphrase, String bssid, Listener l) {
        Diag.event("p2p", "connect(ssid=" + ssid + ", pwdLen="
                + (passphrase == null ? -1 : passphrase.length())
                + ", bssid=" + bssid + ")");
        // 防循环风暴（2026-12-03 实测）：BLE 每 2-3s 重复命中 → 重复 connect → 开头的
        // release() 会注销当前 callback → 系统把「还活着的 specifier 网络」拆掉 → 死循环。
        // 已有活跃请求时直接复用/忽略，绝不 release。
        if (callback != null) {
            if (network != null) {
                Diag.event("p2p", "复用现有 specifier 网络（防 release 拆活连接）");
                l.onReady(network);
            } else {
                Diag.event("p2p", "已有请求在途（网络未就绪），忽略重复 connect");
            }
            return;
        }
        release();
        WifiNetworkSpecifier.Builder sb = new WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(passphrase);
        if (bssid != null) {
            try {
                sb.setBssid(MacAddress.fromString(bssid));
            } catch (Exception e) {
                LogServer.broadcast("BSSID 解析失败（退 SSID 匹配）: " + bssid);
            }
        }
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(sb.build()).build();
        android.net.ConnectivityManager.NetworkCallback cb = new android.net.ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                Diag.event("p2p", "onAvailable handle=" + n.getNetworkHandle());
                main.post(() -> {
                    network = n;
                    l.onReady(n);
                });
            }

            @Override
            public void onLost(Network n) {
                Diag.event("p2p", "onLost handle=" + (n == null ? -1 : n.getNetworkHandle()) + " ←拆网定位点");
                main.post(() -> {
                    if (n == network) {
                        network = null;
                        l.onLost();
                    }
                });
            }

            @Override
            public void onUnavailable() {
                Diag.event("p2p", "onUnavailable（请求超时未入网）");
                main.post(l::onUnavailable);
            }
        };
        Diag.event("p2p", "requestNetwork 发起 ssid-matcher（60s 窗口起算）");
        callback = cb;
        cm.requestNetwork(request, cb, (int) JOIN_TIMEOUT_MS);
    }

    /** server 出站 socket 必须绑定 P2P 网络（Q8：否则走蜂窝默认路由超时） */
    public void bindTo(java.net.Socket socket) {
        Network n = network;
        if (n != null) {
            try {
                n.bindSocket(socket);
            } catch (java.io.IOException e) {
                Log.w("PhoneP2p", "bindSocket 失败: " + e);
            }
        }
    }

    /** 本机在 P2P 网段的 IPv4（调试用） */
    public String myIpv4() {
        Network n = network;
        if (n == null) {
            return null;
        }
        try {
            android.net.LinkProperties lp = cm.getLinkProperties(n);
            if (lp != null) {
                for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                    if (la.getAddress() instanceof java.net.Inet4Address) {
                        return la.getAddress().getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 当前 specifier Network（中继每次连接时取用，防跨重建的过期对象） */
    public Network currentNetwork() {
        return network;
    }

    /**
     * p2p 接口源 IP 枚举（专项二，2026-12-04 专家终局方案）：
     * 独立于 ConnectivityManager 伴生网络生命周期——伴生网络被 MtkWifiService 回收后
     * getLinkProperties(network) 失效，但 WifiP2pService 管理的群/接口仍在。
     * p2p 接口优先（p2p0/p2p-wlan0-*），退 wlan0（部分平台 STA+P2P 共用接口）。
     */
    public static String resolveP2pLocalIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            java.net.NetworkInterface wlan0 = null;
            while (nis != null && nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String name = ni.getName();
                java.net.Inet4Address v4 = null;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address) {
                        v4 = (java.net.Inet4Address) a;
                        break;
                    }
                }
                if (v4 == null) {
                    continue;
                }
                if (name.startsWith("p2p")) {
                    return v4.getHostAddress(); // p2p0/p2p-wlan0-* 优先
                }
                if ("wlan0".equals(name) && wlan0 == null) {
                    wlan0 = ni; // 退路：STA+P2P 共用接口
                }
            }
            if (wlan0 != null) {
                java.util.Enumeration<java.net.InetAddress> addrs = wlan0.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public void release() {
        Diag.event("p2p", "release() hadCallback=" + (callback != null)
                + " network=" + (network != null));
        if (callback != null) {
            try {
                cm.unregisterNetworkCallback(callback);
            } catch (Exception ignored) {
            }
        }
        callback = null;
        network = null;
    }

    /**
     * 从系统扫描结果推导 GO 群的真实 BSSID（GO 接口 MAC 被匿名化，不可从
     * WifiP2pGroup.getOwner() 获取——R1 发现）。找不到返回 null（退 SSID 匹配）。
     * 需要一次 startScan 触发刷新（前台应用不受节流限制）。
     */
    public String deriveBssid(String ssid) {
        try {
            wm.startScan();
        } catch (Exception ignored) {
        }
        try {
            Thread.sleep(600); // 等扫描结果落地
        } catch (InterruptedException ignored) {
        }
        List<android.net.wifi.ScanResult> results = wm.getScanResults();
        android.net.wifi.ScanResult best = null;
        if (results != null) {
            // 取 timestamp 最新的条目：GO 重建后 BSSID 会轮换（MTK p2p0 MAC 随机化），
            // 旧缓存条目的 timestamp 停在历史值，新群信标持续刷新——最新即当前群
            for (android.net.wifi.ScanResult r : results) {
                if (ssid.equals(r.SSID)
                        && (best == null || r.timestamp > best.timestamp)) {
                    best = r;
                }
            }
        }
        return best == null ? null : best.BSSID;
    }
}
