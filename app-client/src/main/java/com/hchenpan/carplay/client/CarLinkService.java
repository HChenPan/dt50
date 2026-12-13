package com.hchenpan.carplay.client;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.ParcelUuid;

import com.hchenpan.carplay.common.Protocol;

import java.net.Socket;
import java.util.UUID;

/**
 * 车机侧无感建连编排（doc/15 §3.2/§3.1，阶段三步骤 0+2 首片）：
 *  - 前台服务（connectedDevice）：进程不死则 BLE 广播持续（R9）
 *  - 启动即执行步骤 0 预检：①权限/定位门禁（缺一引导不静默）②BLE advertise 能力实测
 *    （isMultipleAdvertisementSupported + 真实广播一次，Q5）③GO 建群冒烟（频率阶梯 + 固定凭证）
 *  - 触发方式：调试期 PC hub `client go` / `adb shell am start-foreground-service`；
 *    正式触发链（BootReceiver / BLE 场景）在后续步骤接入
 */
public class CarLinkService extends Service {

    private static final String CHANNEL_ID = "carlink";
    private static final int NOTIF_ID = 2;
    private P2pGroupOwner owner;
    private final Handler main = new Handler();
    private boolean p2pStarted;
    private volatile boolean isCreatingGroup; // 阶梯在跑标志：watchdog 巡检仅群就绪后判死
    /** 【doc/56 专家核准指令 1】跳板灰度开关（默认 true=关跳板走纯直连）：
     *  CMD:jump=off|on 切换并持久化，jumpDisabled=false 秒级回滚跳板救援链 */
    private volatile boolean jumpDisabled = true;
    private int goRetryTicks;    // 独立计数器 1：建群失败慢速重试（3 轮 × 10s = 30s）
    private int bleRefreshTicks; // 独立计数器 2：BLE 广播防静默死亡刷新（30 轮 × 10s = 5min）
    private android.content.BroadcastReceiver wifiStateReceiver;
    private android.content.BroadcastReceiver btStateReceiver;
    private String credsJson; // GO 四元组 JSON（null=未就绪）
    /** 【E1】本机真实 P2P MAC（THIS_DEVICE_CHANGED 捕获；requestGroupInfo.getOwner() 在 Android 11 被掩码为 02:00:00:00:00:00） */
    private volatile String thisDeviceMac;

    /**
     * 【E1 兜底】读取 P2P 接口的真实 MAC（GO 建群后接口存在）。
     * THIS_DEVICE_CHANGED 在本 ROM 上早于注册/可能掩码（02:00...），ip link 是确定性来源，
     * 与手机侧 discovery 所见 MAC 同源。
     */
    private static String readP2pInterfaceMac(String ifName) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c",
                    "ip link show " + ifName + " 2>/dev/null"});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            String line;
            int guard = 0;
            while ((line = r.readLine()) != null && guard++ < 30) {
                int idx = line.indexOf("link/ether");
                if (idx >= 0) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) {
                        r.close();
                        p.waitFor();
                        return parts[1];
                    }
                }
            }
            r.close();
            p.waitFor();
        } catch (Throwable t) {
            FloatService.plog("readP2pInterfaceMac 失败: " + t);
        }
        return null;
    }

    /** 【E1】注册 THIS_DEVICE_CHANGED 接收器捕获本机真实 P2P MAC（幂等：重复注册仅覆盖字段） */
    private void registerThisDeviceMacReceiver() {
        if (thisDeviceMacReceiver != null) {
            return;
        }
        thisDeviceMacReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context context, android.content.Intent intent) {
                try {
                    android.net.wifi.p2p.WifiP2pDevice dev = intent.getParcelableExtra(
                            android.net.wifi.p2p.WifiP2pManager.EXTRA_WIFI_P2P_DEVICE);
                    if (dev != null && dev.deviceAddress != null
                            && !dev.deviceAddress.startsWith("02:00:00:00:00:00")) {
                        boolean first = thisDeviceMac == null;
                        thisDeviceMac = dev.deviceAddress;
                        if (first) {
                            Diag.event("carlink", "本机真实 P2P MAC（THIS_DEVICE_CHANGED）=" + thisDeviceMac);
                        }
                    }
                } catch (Exception e) {
                    Diag.event("carlink", "THIS_DEVICE_CHANGED 解析失败: " + e);
                }
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(
                android.net.wifi.p2p.WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        registerReceiver(thisDeviceMacReceiver, f);
    }

    private android.content.BroadcastReceiver thisDeviceMacReceiver;
    private CarBleServer bleServer;
    /** 专家方案一（2026-12-03）：TCP 保活回显服务（27186），防手机侧 NUD_FAILED 拆网 */
    private final GoKeepAliveEchoServer keepAliveServer = new GoKeepAliveEchoServer();
    /** 专家兜底方案（2026-12-03 第三轮）：无 STA 建群失败时 LocalOnlyHotspot 预热射频（仅一次）
     *  在 onCreate 内创建（字段初始化器会在 Service context attach 前执行 → NPE） */
    private LocalHotspotBootstrapper hotspotBootstrapper;
    private volatile boolean radioWarmAttempted;
    /** 蓝牙热点跳板（2026-12-04 用户方案）：无 WRITE_SECURE 的手机经热点开启无线调试 */
    private volatile boolean hotspotJumpActive;
    /** goIp 未就绪重查计数（指数退避 500ms~8s ×5；成功归零） */
    private int goIpRetry;
    private final Runnable hotspotJumpClose = this::closeJumpHotspotAndGo;
    private volatile long lastStartGoTs; // P12：最近一次 startGo 时刻（watchdog 10s 宽限用）
    // 【doc/28-范例2 E2】goWifiLock 字段已随 HIGH_PERF 锁移除（射频保活统一 P2pGroupOwner LOW_LATENCY）
    private volatile long lastHotspotOpenTs; // P14b：最近一次热点开启请求时刻（reason=2 重试窗口）
    /** LocalOnlyHotspot 回调超时（30s 无 onStarted/onFailed → 复位标记防卡死） */
    private final Runnable hotspotCallbackTimeout = () -> {
        if (hotspotJumpActive) {
            Diag.event("hotspot", "LocalOnlyHotspot 回调 30s 未到 → 复位标记（下次请求重拉）");
            FloatService.plog("热点跳板：回调超时，复位待下次请求重拉");
            hotspotJumpActive = false;
        }
    };
    /** GO 群看门狗：10s 轮询，群丢失（client 离群/驱动拆除）自动重建（doc/13 3.2 群组常驻） */
    private static volatile boolean goWatchdogSuspended;

    /** 【方案B 对照实验 2026-12-10】goWatchdog 整轮暂停开关（CMD recycle=off|on，FloatService 分发）。
     *  checkGroupAlive + stopBootstrapHotspot 均为 app 侧 WifiManager 调用，疑每 10s 震颤 MTK HAL
     *  造成 p2p0 周期丢包（TCP RTO 退避 → 音频 ~10s 周期 1.5~2.5s 停顿+突发排空）。
     *  暂停期间整轮跳过（群死亡不自动重建）——仅供 5 分钟对照实验窗使用。 */
    static void setGoWatchdogSuspended(boolean suspended) {
        if (goWatchdogSuspended != suspended) {
            goWatchdogSuspended = suspended;
            Diag.bp("C-LOH.实验开关", "goWatchdog "
                    + (suspended ? "整轮暂停（方案B 实验窗，群死亡不自动重建）" : "恢复轮询"));
        }
    }

    private final Runnable goWatchdog = new Runnable() {
        @Override
        public void run() {
            if (goWatchdogSuspended) {
                main.postDelayed(this, 10_000);
                return;
            }
            // 跳板期间暂停群管理（仅灰度回滚模式 jumpDisabled=false 可达）：
            // watchdog 误判重建会轮换 GO IP 并闪断 GO 网络
            // 【2026-12-09 死锁修复】15s 未收到 hotspot_open → 关 LOH 重建 GO（打破双端死锁）
            if (!jumpDisabled && hotspotJumpActive) {
                if (System.currentTimeMillis() - lastHotspotOpenTs > 15_000) {
                    Diag.bp("CAR.JUMP.看门狗修复", "15s 未收到 hotspot_open（手机已离开/固化）"
                            + " → 关 LOH 重建 GO（打破双端死锁）");
                    hotspotJumpActive = false;
                    main.post(CarLinkService.this::closeJumpHotspotAndGo);
                }
                main.postDelayed(this, 10_000);
                return;
            }
            if (!p2pStarted) {
                // 【doc/54 P-B 修复】建群失败后的慢速自愈——原缺陷：p2pStarted=false 后本
                // watchdog 永久空转，车机丧失全部建群能力（冷启动 wifi_on=0 死锁元凶之一）。
                // Wi-Fi 在线且每 30s（3 轮）重试一次；Wi-Fi 离线交 registerWifiStateRecovery 自愈
                if (isCarWifiReady() && ++goRetryTicks % 3 == 0) {
                    Diag.bp("C-GO.慢速自愈", "p2pStarted=false 且 Wi-Fi 在线 → 30s 周期重试 startGo()");
                    startGo();
                }
                main.postDelayed(this, 10_000);
                return;
            }
            if (owner != null && !isCreatingGroup) {
                // 群就绪后的存活巡检（isCreatingGroup=true = 阶梯在跑，严禁判死——
                // 阶梯全程 ~40-60s，旧 10s 宽限不够，曾致阶梯中途被误判重建）
                goRetryTicks = 0;
                owner.checkGroupAlive(new P2pGroupOwner.Listener() {
                    @Override
                    public void onGroupReady(String ssid, String passphrase, String goIp, String ownerMac) {
                        // 【doc/30 启动竞态回收】GO 就绪瞬间回收竞态期 LOH（防双热点射频撕扯；
                        // 本进程 reservation 可关，跨进程系统残留仍需重启清）
                        if (hotspotBootstrapper != null) {
                            hotspotBootstrapper.stopBootstrapHotspot();
                        }
                        // 群健在：每 5 分钟仅刷新广播载荷防 MTK 蓝牙栈静默死亡——
                        // 【doc/55 C3】绝不 stop()/start() 重建 GATT（手机端句柄失效根因，
                        // doc/35 ㉔ Invalid Handle status=1 实锤）
                        if (++bleRefreshTicks % 30 == 0 && bleServer != null) {
                            if (hotspotJumpActive) {
                                Diag.bp("CAR.JUMP.跳过刷新", "跳板会话中 → 广播保持稳定");
                                bleRefreshTicks = 29;
                            } else {
                                FloatService.plog("BLE 广播周期刷新（GATT 常驻不重建）");
                                bleServer.refreshAdvertising();
                            }
                        }
                    }

                    @Override
                    public void onFailure(String msg) {
                        // P12（2026-12-06）：startGo 后 10s 内不判死（重建窗口竞态）
                        if (System.currentTimeMillis() - lastStartGoTs < 10_000) {
                            Diag.event("carlink", "watchdog 判群丢失但 startGo 后 <10s（重建中）→ 跳过本轮");
                            return;
                        }
                        FloatService.plog("GO 群丢失 → 自动重建（watchdog）");
                        Diag.event("carlink", "watchdog判定群丢失→重建");
                        credsJson = null;
                        if (bleServer != null) {
                            bleServer.setAdvState(isCarWifiReady()
                                    ? Protocol.BLE_ADV_STATE_CREATING : Protocol.BLE_ADV_STATE_WIFI_DISABLED);
                        }
                        p2pStarted = false;
                        startGo();
                    }
                });
            }
            main.postDelayed(this, 10_000);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        // 【doc/28-范例2 E2 收敛 2026-12-08】原 P19 HIGH_PERF 锁（goWifiLock）已删除，
        // 射频保活统一由 P2pGroupOwner.acquireLowLatencyLock()（LOW_LATENCY，节点
        // C-GO.射频锁）管理。历史备注：P19 时代 HIGH_PERF 保障的是 2.4G P2P 链路
        // ARP 应答率；5G STA 直连（doc/27）后 LOW_LATENCY 锁下 3 分钟压测 decode
        // 零新增——删除后若出现 ARP/NUD 退化，回滚依据：HIGH_PERF tag "CarLink:GO"。
        Diag.bp("C-LS.射频锁收敛", "E2：HIGH_PERF 内联锁已移除，射频保活统一 LOW_LATENCY（P2pGroupOwner 持有）");
        hotspotBootstrapper = new LocalHotspotBootstrapper(this);
        jumpDisabled = getSharedPreferences("carlink", MODE_PRIVATE)
                .getBoolean("jumpDisabled", true);
        startAsForeground();
        FloatService.plog("CarLinkService 启动（纯直连模式 jumpDisabled=" + jumpDisabled + "）");
        initBleServerEarly();        // 【doc/55 C2】BLE 常驻解耦：onCreate 即启动，不依赖 GO 就绪
        registerWifiStateRecovery(); // 【doc/54 P-D】Wi-Fi 假开启门禁 + WIFI_STATE_ENABLED 监听自愈
        registerBtStateRecovery();   // 【专家拍板 12-14】蓝牙冷启动时序自愈（对称闭环）
        runGates();
        startGo();
        if (!jumpDisabled) {
            startJumpCmdScan(); // 手机→车机跳板指令广播监听（仅灰度回滚模式，2026-12-04）
        } else {
            Diag.bp("CAR.JUMP.灰度", "jumpDisabled=true → 跳板指令扫描不启动（纯直连模式）");
        }
        main.postDelayed(goWatchdog, 10_000);
        // GO 存在期间开放 27186 保活回显（防手机 NUD_FAILED）+ 跳板指令帧（用户协议）
        keepAliveServer.setHotspotListener(new GoKeepAliveEchoServer.HotspotListener() {
            @Override
            public void onHotspotRequested(Socket conn) {
                Diag.event("hotspot", "收到 GO 网络热点请求 → 开热点并回推凭证");
                main.post(CarLinkService.this::openJumpHotspot);
            }

            @Override
            public void onHotspotDone() {
                Diag.event("hotspot", "收到 HOTSPOT_DONE（5555 已固化）→ 关热点恢复 GO");
                main.post(CarLinkService.this::closeJumpHotspotAndGo);
            }
        });
        keepAliveServer.start();
    }

    /** 手机→车机跳板指令扫描（2026-12-04 用户协议上行通道）：
     *  mfg 0x0060=[cmd 1B]，1=hotspot_open 2=hotspot_close/ready。
     *  GATT write 的 server 回调在 MTK 上不触发（实测），改广播直携对称通道。 */
    private void startJumpCmdScan() {
        Diag.event("ble", "startJumpCmdScan() 启动 0x0060 指令监听");
        try {
            BluetoothAdapter adapter = ((BluetoothManager) getSystemService(BLUETOOTH_SERVICE))
                    .getAdapter();
            if (adapter == null || !adapter.isEnabled() || adapter.getBluetoothLeScanner() == null) {
                FloatService.plog("跳板指令扫描：蓝牙不可用");
                return;
            }
            jumpScanCallback = new android.bluetooth.le.ScanCallback() {
                @Override
                public void onScanResult(int callbackType, android.bluetooth.le.ScanResult r) {
                    if (r.getScanRecord() == null) {
                        return;
                    }
                    byte[] d = r.getScanRecord().getManufacturerSpecificData(0x0060);
                    if (d == null || d.length < 1) {
                        return;
                    }
                    int cmd = d[0] & 0xFF;
                    if (cmd == 1) {
                        Diag.bp("CAR.JUMP.adv收到", "hotspot_open 广播（0x0060）→ openJumpHotspot（幂等+顺延计时）");
                        Diag.event("ble", "收到手机 hotspot_open 广播");
                        main.post(CarLinkService.this::openJumpHotspot);
                    } else if (cmd == 2) {
                        Diag.bp("CAR.JUMP.adv收到", "hotspot_ready 广播（0x0060）→ 关热点恢复 GO");
                        Diag.event("ble", "收到手机 hotspot_ready 广播 → 关热点恢复 GO");
                        main.post(CarLinkService.this::closeJumpHotspotAndGo);
                    }
                }
            };
            java.util.List<android.bluetooth.le.ScanFilter> filters =
                    java.util.Collections.singletonList(
                            new android.bluetooth.le.ScanFilter.Builder()
                                    .setManufacturerData(0x0060, new byte[0]).build());
            android.bluetooth.le.ScanSettings settings =
                    new android.bluetooth.le.ScanSettings.Builder()
                            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .build();
            jumpScanner = adapter.getBluetoothLeScanner();
            jumpScanner.startScan(filters, settings, jumpScanCallback);
            FloatService.plog("跳板指令扫描启动（监听手机 0x0060 广播）");
        } catch (Exception e) {
            FloatService.plog("跳板指令扫描失败: " + e);
        }
    }

    private void stopJumpCmdScan() {
        try {
            if (jumpScanner != null && jumpScanCallback != null) {
                jumpScanner.stopScan(jumpScanCallback);
            }
        } catch (Exception ignored) {
        }
        jumpScanner = null;
        jumpScanCallback = null;
    }

    private android.bluetooth.le.BluetoothLeScanner jumpScanner;
    private android.bluetooth.le.ScanCallback jumpScanCallback;

    /**
     * 【专家拍板 12-14】蓝牙状态自愈（与 wifiStateReceiver 对称，闭环 doc/56 探测项 #4）：
     * 车机冷启动蓝牙栈常晚于 CarLinkService 就绪——initBleServerEarly→start() 因
     * !isEnabled() 早退后无任何重试，BLE 广播永久静默死亡。STATE_ON 时按 Wi-Fi/凭证
     * 状态重算载荷并重建广播通道；STATE_OFF/TURNING_OFF 清理失效 GATT 句柄
     *（蓝牙关闭后旧 BluetoothGattServer 句柄必失效，必须置 null）。
     */
    private void registerBtStateRecovery() {
        if (btStateReceiver != null) {
            return;
        }
        btStateReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int state = intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1);
                if (state == android.bluetooth.BluetoothAdapter.STATE_ON) {
                    Diag.bp("C-BLE.自愈", "Bluetooth STATE_ON → 重算载荷并重建 BLE 广播通道");
                    FloatService.plog("车机蓝牙已就绪，自动恢复互联发现通道");
                    if (bleServer != null) {
                        byte targetState = !isCarWifiReady()
                                ? Protocol.BLE_ADV_STATE_WIFI_DISABLED
                                : (credsJson != null ? Protocol.BLE_ADV_STATE_GO_READY
                                                     : Protocol.BLE_ADV_STATE_CREATING);
                        // setAdvState 内部 refreshAdvertising 已含 gattServer==null → start()
                        // 语义（STATE_OFF 时句柄已清理），不再显式 start()——避免 GATT 双重建
                        bleServer.setAdvState(targetState);
                    }
                } else if (state == android.bluetooth.BluetoothAdapter.STATE_OFF
                        || state == android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF) {
                    Diag.bp("C-BLE.离线", "Bluetooth STATE_OFF → 清理失效 GATT/advCallback 句柄");
                    if (bleServer != null) {
                        bleServer.stop(); // 幂等（stop 自查 null）
                    }
                }
            }
        };
        // ACTION_STATE_CHANGED 是受保护系统广播——targetSdk 37 下无需 RECEIVER_EXPORTED
        registerReceiver(btStateReceiver,
                new android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED));
    }

    /** 【doc/54 P-D】车机 Wi-Fi 底层就绪判定（假开启拦截的第一道门） */
    private boolean isCarWifiReady() {
        android.net.wifi.WifiManager wm =
                (android.net.wifi.WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
        return wm != null && wm.isWifiEnabled();
    }

    /**
     * 【doc/55 C2 修复】BLE 服务前置常驻启动：无论 GO 是否就绪，手机端都能立即感知车机状态。
     * 原缺陷：bleServer 的创建与 start() 被写在 onGroupReady 内——GO 建群失败期间车机零广播，
     * 手机端盲发跳板广播死循环（doc/54 实测 540 次 cmd=1 / 零命中）。
     */
    private void initBleServerEarly() {
        if (bleServer != null) {
            return;
        }
        bleServer = new CarBleServer(this, () -> credsJson); // GO 未就绪由 credsJson=null 表达
        // 手机→车机指令通道（热点跳板，灰度回滚模式专用）：兼容裸串与 JSON 两种格式
        bleServer.setCommandHandler(cmd -> {
            if (jumpDisabled) {
                Diag.bp("CAR.JUMP.拦截", "jumpDisabled=true，忽略指令: " + cmd);
                return;
            }
            String c = cmd == null ? "" : cmd.trim();
            if (c.startsWith("{")) {
                try {
                    c = new org.json.JSONObject(c).optString("cmd");
                } catch (Exception ignored) {
                    c = "";
                }
            }
            if ("hotspot_open".equals(c) || "hotspot_open:prov".equals(c)) {
                Diag.bp("CAR.JUMP.gatt收到", c + "（GATT CTRL）→ openJumpHotspot（幂等+顺延计时）");
                main.post(CarLinkService.this::openJumpHotspot);
            } else if ("hotspot_close".equals(c) || "hotspot_ready".equals(c)
                    || "hotspot_done".equals(c)) {
                // hotspot_ready = 手机 5555 已固化（用户协议终态）；P11 兼容 hotspot_done
                main.post(CarLinkService.this::closeJumpHotspotAndGo);
            }
        });
        bleServer.setAdvState(isCarWifiReady()
                ? Protocol.BLE_ADV_STATE_CREATING : Protocol.BLE_ADV_STATE_WIFI_DISABLED);
        bleServer.start();
        Diag.bp("C-BLE.常驻启动", "onCreate 前置启动（GATT 终身一次构建，状态字节随建群流转）");
    }

    /**
     * 【doc/54 P-D】监听车机 Wi-Fi 底层状态：冷重启后 UI 显示开启、底层 wifi_on=0 的
     * "假开启"态秒级自愈——WIFI_STATE_ENABLED 广播到达即自动重建；DISABLED 广播 0xE1 引导用户。
     */
    private void registerWifiStateRecovery() {
        if (wifiStateReceiver != null) {
            return;
        }
        wifiStateReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int state = intent.getIntExtra(android.net.wifi.WifiManager.EXTRA_WIFI_STATE, -1);
                if (state == android.net.wifi.WifiManager.WIFI_STATE_ENABLED) {
                    Diag.bp("C-WIFI.自愈", "WIFI_STATE_ENABLED → 底层已唤醒，立即重置状态并建群");
                    FloatService.plog("✓ 车机 Wi-Fi 已唤醒，正在自动建立投屏网络");
                    goRetryTicks = 0;
                    if (bleServer != null) {
                        bleServer.setAdvState(Protocol.BLE_ADV_STATE_CREATING);
                    }
                    p2pStarted = false;
                    isCreatingGroup = false;
                    startGo();
                } else if (state == android.net.wifi.WifiManager.WIFI_STATE_DISABLED) {
                    Diag.bp("C-WIFI.离线", "WIFI_STATE_DISABLED → 广播 0xE1 引导用户开关 Wi-Fi");
                    FloatService.plog("⚠ 车机 Wi-Fi 模组离线，请在车机下拉栏关闭再打开 Wi-Fi");
                    credsJson = null;
                    p2pStarted = false;
                    isCreatingGroup = false;
                    if (bleServer != null) {
                        bleServer.setAdvState(Protocol.BLE_ADV_STATE_WIFI_DISABLED);
                    }
                }
            }
        };
        registerReceiver(wifiStateReceiver,
                new android.content.IntentFilter(android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION));
    }

    /** 运行实例（CMD:jump= 静态入口用；沿用 setGoWatchdogSuspended 静态模式） */
    private static volatile CarLinkService instance;

    /**
     * 【doc/56 专家核准指令 1】CMD:jump= 静态入口：服务未运行时仅持久化（下次启动生效）
     */
    static void setJumpDisabledPersistent(Context ctx, boolean disabled) {
        CarLinkService s = instance;
        if (s != null) {
            s.setJumpDisabled(disabled);
        } else {
            ctx.getSharedPreferences("carlink", Context.MODE_PRIVATE)
                    .edit().putBoolean("jumpDisabled", disabled).apply();
            Diag.bp("CAR.JUMP.开关", "服务未运行 → 仅持久化 jumpDisabled=" + disabled
                    + "（下次启动生效）");
        }
    }

    /**
     * 【doc/56 专家核准指令 1】跳板灰度开关（CMD:jump=off|on 调试通道）：
     * off=关跳板走纯直连（默认）；on=恢复跳板救援链（秒级回滚）。持久化到 prefs。
     */
    void setJumpDisabled(boolean disabled) {
        jumpDisabled = disabled;
        getSharedPreferences("carlink", MODE_PRIVATE)
                .edit().putBoolean("jumpDisabled", disabled).apply();
        Diag.bp("CAR.JUMP.开关", "jumpDisabled=" + disabled + "（prefs 持久化）");
        if (disabled && hotspotJumpActive) {
            main.post(this::closeJumpHotspotAndGo); // 中途关闭 → 关热点恢复 GO
        }
        if (bleServer != null) {
            bleServer.setAdvState(isCarWifiReady()
                    ? Protocol.BLE_ADV_STATE_CREATING : Protocol.BLE_ADV_STATE_WIFI_DISABLED);
        }
    }

    /** 权限/定位门禁（doc/15 §3：缺一引导，不静默失败） */
    private void runGates() {
        Diag.event("carlink", "runGates() 权限/定位门禁检查");
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            FloatService.plog("门禁 ⚠ ACCESS_FINE_LOCATION 未授权——P2P/BLE 将静默失败，请回主界面授权");
        }
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        boolean locOn = lm != null && (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
        if (!locOn) {
            FloatService.plog("门禁 ⚠ 系统定位服务未开启——P2P createGroup 会被拒绝（doc/06 #12）");
        } else {
            FloatService.plog("门禁 ✓ 定位服务开启 + 权限就绪");
        }
        if (!isCarWifiReady()) {
            FloatService.plog("门禁 ⚠ 车机 Wi-Fi 底层未就绪（假开启态）——已广播 0xE1 引导开关 Wi-Fi");
        }
        // 【专家收尾建议 2】蓝牙门禁提示：BT 关闭时 0xE1/0x01 广播均无法发出（发现通道
        // 整体失效），车主无感知——此处打日志兜底（doc/56 探测项 #4 的最小闭环）
        try {
            android.bluetooth.BluetoothManager btm =
                    (android.bluetooth.BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            android.bluetooth.BluetoothAdapter bt = btm != null ? btm.getAdapter() : null;
            if (bt == null || !bt.isEnabled()) {
                Diag.bp("C-BLE.门禁告警", "蓝牙关闭 → BLE 广播/0xE1 不可达（发现通道失效），请开启车机蓝牙");
                FloatService.plog("门禁 ⚠ 车机蓝牙未开启——手机端无法发现本车，请开启车机蓝牙");
            }
        } catch (Throwable t) {
            // API 31+ 无 BLUETOOTH_CONNECT 时 isEnabled() 会抛 SecurityException——
            // 门禁检查失败不阻塞建群主流程（车机生产目标 Android 11 无此问题）
            Diag.bp("C-BLE.门禁告警", "蓝牙状态检查异常（忽略）: " + t);
        }
    }

    /** 步骤 2：GO 建群（频率阶梯 + 固定凭证 + 持久化复用）→ 就绪即启动 BLE 广播下发四元组 */
    private void startGo() {
        Diag.event("carlink", "startGo() p2pStarted=" + p2pStarted);
        // 【doc/54 P-D 前置硬门禁】Wi-Fi 底层未就绪（假开启/离线）严禁执行建群阶梯——
        // 原缺陷：wifi_on=0 时 5 步阶梯全部"受理但 passphrase 永不出现"（startScan 空操作，
        // 国家码未激活），白耗 2 分钟后永久躺平（doc/54 破案结论）
        if (!isCarWifiReady()) {
            Diag.bp("C-GO.门禁拦截", "isWifiEnabled=false（假开启/离线）→ 中止建群，广播 0xE1");
            FloatService.plog("⚠ 车机 Wi-Fi 模组未唤醒，请在车机下拉栏关闭再打开 Wi-Fi");
            credsJson = null;
            p2pStarted = false;
            isCreatingGroup = false;
            if (bleServer != null) {
                bleServer.setAdvState(Protocol.BLE_ADV_STATE_WIFI_DISABLED);
            }
            return;
        }
        if (p2pStarted) {
            return;
        }
        p2pStarted = true;
        isCreatingGroup = true;
        lastStartGoTs = System.currentTimeMillis(); // P12：watchdog 判死宽限锚点
        registerThisDeviceMacReceiver(); // 【E1】本机真实 P2P MAC（requestGroupInfo 的 owner 已被 Android 11 掩码为 02:00...）
        owner = new P2pGroupOwner(this);
        owner.ensureGroup(new P2pGroupOwner.Listener() {
            @Override
            public void onGroupReady(String ssid, String passphrase, String goIp, String ownerMac) {
                FloatService.plog("GO 就绪: ssid=" + ssid + " goIp=" + goIp
                        + " ownerMac=" + ownerMac);
                Diag.event("carlink", "GO就绪 ssid=" + ssid + " goIp=" + goIp);
                Diag.bp("C-GO.就绪", "ssid=" + ssid + " goIp=" + goIp + " → 广播 0x01 + 0002 凭证就绪");
                if (goIp == null) {
                    // 00:5x 实测（stopgo+go 快速重建）：onGroupReady 早于 GO 接口 IP 分配
                    //（DhcpServer 需几百 ms~2s），goIp=null → JSONObject.put(name,null) 会
                    // 移除键 → 凭证 JSON 残缺 → 无凭证广播。指数退避重查 5 次（500ms~8s）
                    if (goIpRetry < 5) {
                        long delay = 500L * (1L << goIpRetry);
                        goIpRetry++;
                        Diag.event("carlink", "goIp 未就绪（第 " + goIpRetry
                                + " 次重查，" + delay + "ms 后）");
                        main.postDelayed(() -> {
                            if (p2pStarted && owner != null) {
                                owner.checkGroupAlive(new P2pGroupOwner.Listener() {
                                    @Override
                                    public void onGroupReady(String ssid2, String passphrase2,
                                                             String goIp2, String ownerMac2) {
                                        // goIp 已分配则走正常发广播；仍 null 则继续退避
                                        onGroupReady(ssid2, passphrase2, goIp2, ownerMac2);
                                    }

                                    @Override
                                    public void onFailure(String msg) {
                                        FloatService.plog("goIp 重查群状态: " + msg);
                                    }
                                });
                            }
                        }, delay);
                    } else {
                        Diag.event("carlink", "goIp 重查 5 次耗尽 → 交 watchdog 30s 慢速重试");
                        goIpRetry = 0;
                        isCreatingGroup = false;
                        p2pStarted = false;
                        credsJson = null;
                        // 【doc/54 P-B】不再立即 startGo()——原实现耗尽后立即重建会形成紧密循环，
                        // 交 goWatchdog 30s 慢速自愈接管
                    }
                    return;
                }
                goIpRetry = 0;
                isCreatingGroup = false; // 群就绪：退出阶梯在跑态，watchdog 巡检自此生效
                try {
                    // 【E1】ownerMac = 本机真实 P2P MAC——来源优先级：
                    // ① THIS_DEVICE_CHANGED（专家 R1 指定；实测本 ROM 广播早于注册/可能掩码）
                    // ② ip link show p2p0（GO 建群后接口必在，与手机 discovery 所见同源——确定性兜底）
                    String mac = thisDeviceMac;
                    if (mac == null || mac.isEmpty()) {
                        mac = readP2pInterfaceMac("p2p0");
                        if (mac != null) {
                            thisDeviceMac = mac;
                            Diag.event("carlink", "本机真实 P2P MAC（ip link 兜底）=" + mac);
                        }
                    }
                    credsJson = new org.json.JSONObject()
                            .put("ssid", ssid)
                            .put("pwd", passphrase)
                            .put("goIp", goIp)
                            .put("dataPort", 27183)
                            .put("ownerMac", mac == null ? org.json.JSONObject.NULL : mac)
                            .toString();
                    if (mac == null) {
                        FloatService.plog("⚠ ownerMac 未捕获——匹配退化为 deviceName==SSID（setDeviceName 已下发）");
                    }
                    owner.setGoDeviceName(ssid); // 手机 discovery 按 deviceName==goSsid 精准匹配
                } catch (org.json.JSONException e) {
                    credsJson = null;
                    FloatService.plog("四元组 JSON 构造失败: " + e);
                }
                // 【doc/55 C2 解耦】bleServer 已在 onCreate 前置常驻（initBleServerEarly），
                // 此处仅刷新广播载荷为 GO 就绪——绝不重建 GATT（手机端句柄保持有效，
                // 原"5 分钟 stop()/start() 周期重建 → Invalid Handle"根因随之消除）
                if (bleServer != null) {
                    bleServer.setAdvState(Protocol.BLE_ADV_STATE_GO_READY);
                }
            }

            @Override
            public void onFailure(String msg) {
                FloatService.plog("GO 失败: " + msg);
                Diag.bp("C-GO.失败", msg + "（等待 watchdog 30s 慢速重试）");
                isCreatingGroup = false;
                p2pStarted = false;
                credsJson = null;
                if (bleServer != null) {
                    // 广播常驻不停止——按 Wi-Fi 状态刷新载荷（doc/55 C2 解耦）
                    bleServer.setAdvState(isCarWifiReady()
                            ? Protocol.BLE_ADV_STATE_CREATING : Protocol.BLE_ADV_STATE_WIFI_DISABLED);
                }
                // 预热兜底仅灰度回滚模式保留（doc/54 实证：wifi 栈关闭时预热救不了
                // createGroup；纯直连模式交 goWatchdog 30s 慢速重试 + 0xE1 门禁）
                if (!jumpDisabled && !radioWarmAttempted) {
                    radioWarmAttempted = true;
                    warmRadioThenRestart();
                }
            }
        });
    }

    /**
     * 【doc/27 GO守卫 2026-12-08】GO 群存活轻量判定：p2p0 接口存在且持有 IPv4。
     * 群拆除（watchdog/异常）时接口随之消失或 IP 清零 → false 放行 LOH 兜底。
     * 接口枚举/IP 读取为普通 app API（无权限依赖；与 P2pGroupOwner.resolveGoIp 同源）。
     */
    private static boolean isGoIfaceAlive() {
        try {
            java.net.NetworkInterface nif = java.net.NetworkInterface.getByName("p2p0");
            if (nif == null || !nif.isUp()) {
                return false;
            }
            java.util.Enumeration<java.net.InetAddress> it = nif.getInetAddresses();
            while (it.hasMoreElements()) {
                java.net.InetAddress a = it.nextElement();
                if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 蓝牙热点跳板·开（2026-12-04 用户方案）：无 WRITE_SECURE 的手机经 BLE 请求热点。
     * 拉起 LocalOnlyHotspot → CREDS 切热点凭证（手机 GATT 读到）→ 手机连入并开启无线调试
     * → 60s 内自动关闭并恢复 GO 建群（收到 hotspot_close 指令则立即）。
     */
    private void openJumpHotspot() {
        if (jumpDisabled) {
            Diag.bp("CAR.JUMP.拦截", "jumpDisabled=true → 忽略跳板请求（纯直连模式）");
            return;
        }
        Diag.event("hotspot", "openJumpHotspot() active=" + hotspotJumpActive);
        lastHotspotOpenTs = System.currentTimeMillis(); // P14b 重试窗口锚点
        // P14（2026-12-06 17:14 实测）：热点已在运行时收到重复 hotspot_open——原逻辑
        // 关闭+立即重启 → reason=2（射频忙）→ 热点全灭。运行中（凭证已发布）→ 幂等跳过，
        // 手机 GATT 重读即得凭证。仅"active 但凭证未发布"（卡死态）才走重启恢复
        if (hotspotJumpActive && credsJson != null) {
            // 【2026-12-08 用户指令 3】重复收到 hotspot_open → 顺延关闭倒计时：
            // 手机持续请求中 = 跳板流程仍在进行，LOH 不得被兜底计时误关
            main.removeCallbacks(hotspotJumpClose);
            main.postDelayed(hotspotJumpClose, 600_000);
            Diag.bp("CAR.JUMP.顺延", "重复 hotspot_open → LOH 关闭倒计时顺延 +600s");
            Diag.event("hotspot", "热点已在运行 → 幂等跳过重启，凭证已可读（P14）+ 计时顺延");
            FloatService.plog("热点已在运行 → 凭证保持可读（幂等）+ 计时顺延");
            return;
        }
        // 【doc/27 GO守卫 2026-12-08】GO 群存活期间严禁拉 LOH——doc/26 §6.3 实证：
        // LOH(reason=2 射频忙) 2.5s 无限重试循环与 GO 群 + election 扫描三方撕扯射频，
        // 手机侧丢包 36%→83% 连 DHCP 都完不成。GO 活 = 拒 LOH（手机继续走 shell 直连路径），
        // 手机侧 GATT read 拿不到 hotspot 凭证自然超时回退。GO 真死（p2p0 接口消失/IP 清零）
        // 时 LOH 兜底才放行。
        if (p2pStarted && isGoIfaceAlive()) {
            Diag.bp("CAR.JUMP.GO守卫", "GO 群存活（p2p0 有 IPv4）→ 拒绝 LOH 跳板（防射频撕扯）");
            return;
        }
        // 幂等重拉（2026-12-04 修复）：MTK 上 LocalOnlyHotspot 的 onStarted/onFailed 可能
        // 双双不回调 → hotspotJumpActive 卡死挡掉后续请求。先释放旧 reservation 再拉起，
        // 30s 无回调则复位标记（下一次 HOTSPOT_REQ 可重进）
        hotspotJumpActive = true;
        FloatService.plog("热点跳板：收到手机请求，拉起临时热点（300s 兜底）");
        Diag.bp("A-5/CAR.LOH拉起", "startJumpHotspot（拆 GO → LocalOnlyHotspot）");
        Diag.event("hotspot", "跳板开启请求");
        hotspotBootstrapper.stopBootstrapHotspot();
        main.removeCallbacks(hotspotCallbackTimeout);
        main.postDelayed(hotspotCallbackTimeout, 30_000);
        hotspotBootstrapper.startBootstrapHotspot(new LocalHotspotBootstrapper.Callback() {
            @Override
            public void onHotspotReady(String ssid, String passphrase) {
                try {
                    credsJson = new org.json.JSONObject()
                            .put("hotMode", true)
                            .put("ssid", ssid)
                            .put("pwd", passphrase).toString();
                } catch (org.json.JSONException e) {
                    credsJson = null;
                }
                if (bleServer != null) {
                    // 凭证入 GATT 特征（手机 read 拉取）——**不重启广播**！
                    // 2026-12-04 实测：hotMode 凭证响应段（AndroidShare_5044+15B pwd=36B）
                    // 超 31B 硬限 → startAdvertising 整体失败 code=1 → 连 GO 广播也死了
                    // → 被控端永久零命中。广播保持 GO 凭证持续发射，凭证只走 GATT。
                    bleServer.setHotspotCreds(ssid, passphrase);
                }
                // 凭证下行通道：GATT read 特征（热点期间唯一可靠下行）
                // 联调明文（用户手动连热点对照实验需要；正式版移除）
                FloatService.plog("热点凭证（联调明文）: SSID=" + ssid + " 密码=" + passphrase);
                keepAliveServer.sendHotspotCreds(ssid, passphrase); // TCP 通道保留（若连接仍活）
                main.removeCallbacks(hotspotCallbackTimeout); // 回调已到，取消超时复位
                Diag.event("hotspot", "跳板热点就绪 ssid=" + ssid + " → 300s 兜底窗口");
                main.removeCallbacks(hotspotJumpClose);
                // 2026-12-04：60s 窗口 < BLE 命中延迟（duty cycle 1-9 分钟实测）→ 热点总在
                // 命中前过期。正常关闭靠手机 hotspot_ready 指令（5555 固化后），此为兜底。
                // 2026-12-06：300s→600s——端口发现失败拖过 300s 时热点自毁=手机 wifi 断
                //（用户实测"超时wifi重连了"），配对+固化窗口翻倍。
                main.postDelayed(hotspotJumpClose, 600_000);
            }

            @Override
            public void onFailed(int reason) {
                Diag.event("hotspot", "跳板热点失败 reason=" + reason);
                main.removeCallbacks(hotspotCallbackTimeout);
                hotspotJumpActive = false;
                // P14b（2026-12-06 17:14 实测）：reason=2 = 射频忙（关闭后立即重启）——
                // 2.5s 后自动重试一次（radio 状态机归位窗口），否则热点全灭、跳板死锁。
                // 重试窗口：最近一次 hotspot_open 请求 10 分钟内（与 600s 兜底对齐）
                if (reason == 2
                        && System.currentTimeMillis() - lastHotspotOpenTs < 600_000) {
                    Diag.event("hotspot", "reason=2 射频忙 → 2.5s 后自动重试拉起（P14b）");
                    main.postDelayed(CarLinkService.this::openJumpHotspot, 2_500);
                }
            }
        });
    }

    /** 蓝牙热点跳板·关：关闭热点并恢复正式 GO 建群（射频已由热点激活） */
    private void closeJumpHotspotAndGo() {
        Diag.bp("A-20/CAR.关热点重建GO", "closeJumpHotspotAndGo → startGo（新凭证广播）");
        Diag.event("hotspot", "closeJumpHotspotAndGo() active=" + hotspotJumpActive);
        if (!hotspotJumpActive) {
            return;
        }
        hotspotJumpActive = false;
        main.removeCallbacks(hotspotJumpClose);
        hotspotBootstrapper.stopBootstrapHotspot();
        credsJson = null;
        if (bleServer != null) {
            // 【doc/55 C3】GATT 常驻不重建——仅刷回建群中广播（credsJson=null → 0x00 载荷）
            bleServer.setAdvState(Protocol.BLE_ADV_STATE_CREATING);
        }
        Diag.event("hotspot", "跳板热点关闭 → 恢复 GO 建群");
        FloatService.plog("热点跳板结束 → 恢复 GO 建群");
        p2pStarted = false;
        startGo();
    }

    /** 射频预热兜底：拉起 LocalOnlyHotspot 保持 1.5s（唤醒基带/国家码）→ 关闭 → 重试建群 */
    private void warmRadioThenRestart() {
        Diag.event("hotspot", "建群失败 → 射频预热兜底启动");
        new Thread(() -> {
            java.util.concurrent.CountDownLatch latch =
                    new java.util.concurrent.CountDownLatch(1);
            hotspotBootstrapper.startBootstrapHotspot(new LocalHotspotBootstrapper.Callback() {
                @Override
                public void onHotspotReady(String ssid, String passphrase) {
                    latch.countDown();
                }

                @Override
                public void onFailed(int reason) {
                    latch.countDown();
                }
            });
            try {
                latch.await(6, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            try {
                Thread.sleep(1500); // 保持热点 1.5s：真实 Beacon 交互唤醒射频基带
            } catch (InterruptedException ignored) {
            }
            hotspotBootstrapper.stopBootstrapHotspot();
            Diag.event("hotspot", "预热完成 → 重试正式建群");
            main.post(() -> {
                p2pStarted = false;
                startGo();
            });
        }, "radio-warm").start();
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "车机无感建连",
                NotificationManager.IMPORTANCE_LOW));
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("车机无感建连服务运行中")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true).build();
        startForeground(NOTIF_ID, notif);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (wifiStateReceiver != null) {
            try {
                unregisterReceiver(wifiStateReceiver);
            } catch (Exception ignored) {
            }
            wifiStateReceiver = null;
        }
        if (btStateReceiver != null) {
            try {
                unregisterReceiver(btStateReceiver);
            } catch (Exception ignored) {
            }
            btStateReceiver = null;
        }
        stopJumpCmdScan();
        // 热点 reservation 泄漏防护（01:1x 实测）：跳板热点开着时 force-stop/重建，
        // reservation 若不显式释放 → SoftAp 残留 → GO 接口（p2p0）IP 分配失败
        if (hotspotBootstrapper != null) {
            hotspotBootstrapper.stopBootstrapHotspot();
        }
        keepAliveServer.stop();
        if (owner != null) {
            owner.removeGroupSync();
        }
        main.removeCallbacksAndMessages(null);
        instance = null;
        super.onDestroy();
    }
}
