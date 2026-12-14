package com.hchenpan.carplay.host.ble;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import com.hchenpan.carplay.common.Protocol;
import com.hchenpan.carplay.host.adb.Diag;
import com.hchenpan.carplay.host.adb.LogServer;
import org.json.JSONObject;

import java.net.Socket;
import java.util.Collections;
import java.util.UUID;

/**
 * 手机端 BLE（doc/15 §3.1，doc/10 PhoneBleClient 的纯 Java 改写）：
 *  - **单次长扫描 + 常驻 ScanCallback**（Q6/R7：5次/30s 节流 → 严禁重启循环；处理标志位控制）
 *  - 命中广播 → connectGatt(TRANSPORT_LE) → MTU 512 → 读 CREDS
 *  - **新旧 onCharacteristicRead 双 override**（R1 补充：API ≤32 回调旧重载，33+ 回调新重载）
 *  - FINE_LOCATION + 定位服务门禁自检（Q4：缺一扫描静默失败，必须显式提示）
 *  - 5s 未发现 → 提示一次（doc/13 3.1"车端蓝牙关闭 5s 超时提示"），扫描继续
 *  - 四元组为 {}（车机 GO 未就绪）→ 断开 2s 后重读（doc/10：凭证未就绪手机端重读）
 */
@SuppressLint("MissingPermission")
public final class PhoneBleClient {

    public interface CredsCallback {
        /**
         * 五元组到达（主线程）。ownerMac = 车机真实 P2P MAC（GATT 0002 JSON 下发，【E1】）；
         * 广播直携路径（无 ownerMac）传 null——调用方凭 ownerMac 精准匹配 GO，
         * null 时不得盲连（办公室 DIRECT-* 干扰源误连事故 2026-12-07）。
         */
        void onCreds(String ssid, String pwd, String goIp, int dataPort, String ownerMac);
    }

    /** 【doc/55 H7/0xE1】车机状态广播回调（0x00 建群中勿扰 / 0xE1 Wi-Fi 离线提示；HostService 注入） */
    public interface CarStateCallback {
        void onCarStateAdv(byte state);
    }

    /** 热点跳板回调（凭证经 GATT read 特征到手后触发；HostService 注入） */
    public interface HotspotCallback {
        void onHotspotCreds(String ssid, String pwd);
    }

    private volatile HotspotCallback hotspotCb;
    private volatile CarStateCallback carStateCb;

    public void setHotspotCallback(HotspotCallback cb) {
        this.hotspotCb = cb;
    }

    public void setCarStateCallback(CarStateCallback cb) {
        this.carStateCb = cb;
    }

    /** 热点跳板模式（2026-12-04 用户方案）：无 WRITE_SECURE/5555 时，命中走 GATT 请求车机开热点 */
    private volatile boolean jumpMode;

    /** 【2026-12-09】FSM 持续扫描模式：命中不停扫（状态机拥有扫描生命周期，
     *  冷却节流由 FSM 控制）——修复"冷却忽略→重启扫描→节流耗尽→静默死亡"循环 */
    private volatile boolean fsmContinuous;
    /** 【2026-12-09】GATT 句柄刷新节流：Invalid Handle → re-discoverServices 一次/会话 */
    private volatile boolean handleRefreshDone;

    public void setFsmContinuous(boolean b) {
        this.fsmContinuous = b;
    }

    public void setJumpMode(boolean b) {
        this.jumpMode = b;
        if (b) {
            Diag.event("ble", "跳板模式启用：后续命中走 GATT 请求热点");
        }
    }

    /**
     * 【doc/28-范例4 2026-12-08】强制退出跳板轮询独占态（B5 死锁修复核心）。
     * 背景：GO 守卫拒绝开热点时 0004/0005 恒空，hotCredsPoll 以 2s 周期无限空转
     * （hotPolling=true 期间 read 失败仍 postDelayed 续命），jumpMode 下扫描不恢复，
     * FSM 弹回 H_BLE_SCANNING 后 BLE_ADV_HIT 永不到来 → 冻结死锁（21:23/21:44 两度实测）。
     * 本方法幂等：无跳板残留时快速返回不打日志；有残留时逐项清理并输出蓝图节点。
     * 调用点：HostService.startBleScan() 钩子（H_BLE_SCANNING onEnter，FSM 弹回必经）。
     *
     * @return true=执行了实际清理（曾处跳板残留态）；false=无残留（幂等快速路径）
     */
    public boolean abortJumpPolling() {
        boolean hadJumpState = jumpMode || hotPolling || gatt != null;
        if (!hadJumpState) {
            return false; // 幂等快速路径（常规回扫描无跳板残留，不刷屏）
        }
        Diag.bp("SCAN.jump复位", "jumpMode=" + jumpMode + " hotPolling=" + hotPolling
                + " gatt=" + (gatt != null ? "在连" : "无")
                + " → 强制退出跳板独占态（B5 死锁修复）");
        jumpMode = false;
        if (hotPolling) {
            // 注意：hotCredsPoll 定义在 GATT 回调内部类作用域（:551），外层无法直接
            // removeCallbacks——改为 hotPolling=false + closeGatt() 双重拦截：轮询 run()
            // 的前置检查（g==null || !hotPolling → return）保证最多再空跑一次 2s 触发即停
            hotPolling = false;
            Diag.bp("SCAN.jump复位", "hotPolling=false（hotCredsPoll 下一跳前置检查拦截，≤2s 自然停止）");
        }
        BluetoothGatt g = gatt;
        if (g != null) {
            try {
                g.disconnect();
            } catch (Exception ignored) {
            }
            closeGatt();
            Diag.bp("SCAN.jump复位", "残留 GATT 会话已断开（独占释放，恢复常规 0x0059 扫描）");
        }
        // 【doc/34 R-b 2026-12-09 修正】scheduleRestart 移出 if(g!=null)——**gatt==null 时
        // 也要恢复扫描**（实测：双机重启后 GATT 会话未建立，closeGatt 不触发，但 hotPolling/
        // jumpMode 的残留状态同样导致扫描死——21:36-21:47 死锁实证）。无条件恢复扫描。
        Diag.bp("SCAN.恢复扫描", "abortJumpPolling 收尾 → scheduleRestart 强制恢复常规扫描"
                + "（hadJumpState=" + hadJumpState + "）");
        scheduleRestart();
        hotSsid = null;
        hotPwd = null;
        hotReadFailStreak = 0;
        return true;
    }

    /** 蓝牙开关状态监听（专家矩阵 6-②）：蓝牙重启后旧 scannerId 句柄失效但调用不抛异常，
     *  开关 ON 时重建扫描实例，OFF 时暂停——防止"句柄失效但无异常"的静默扫描失效 */
    private final android.content.BroadcastReceiver btStateReceiver =
            new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(Context c, android.content.Intent i) {
                    int state = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                    if (state == BluetoothAdapter.STATE_ON) {
                        Diag.event("ble", "蓝牙开启 → 重建扫描实例");
                        if (running) {
                            main.post(() -> {
                                closeGatt();
                                start();
                            });
                        }
                    } else if (state == BluetoothAdapter.STATE_TURNING_OFF
                            || state == BluetoothAdapter.STATE_OFF) {
                        Diag.event("ble", "蓝牙关闭 → 扫描挂起");
                    }
                }
            };

    /** 5555 存活快速探测（300ms 超时；jumpMode 退出跳板的判定） */
    private static boolean isLocal5555Alive() {
        try (Socket s = new Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", 5555), 300);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 手机→车机指令（CH_CTRL 写）：GATT 通道保留作冗余（MTK server 回调不可靠，主通道=广播） */
    public void writeCtrl(String json) {
        Diag.event("ble", "writeCtrl(json=" + json + ") gatt=" + (gatt != null));
        BluetoothGatt g = gatt;
        if (g == null) {
            plog("CTRL write 失败：无 GATT 连接");
            return;
        }
        BluetoothGattCharacteristic ch = g.getService(SVC) == null ? null
                : g.getService(SVC).getCharacteristic(
                        UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0003"));
        if (ch == null || !ch.setValue(json.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                || !g.writeCharacteristic(ch)) {
            plog("CTRL write 发起失败");
        }
    }

    /** 手机→车机跳板指令广播（2026-12-04 用户协议上行通道，对称设计）：
     *  mfg 0x0060=[cmd 1B]，1=hotspot_open 2=hotspot_close/ready。
     *  GATT write 的 server 侧回调在 MTK 上不触发（实测），广播直携是双向唯一可靠通道。 */
    public void advertiseJumpCmd(int cmd) {
        if (jumpAdvertiser != null && jumpAdvCmd == cmd) {
            return; // 【2026-12-08】同指令常驻广播中（自动重复发送），勿反复重启
        }
        Diag.bp("BLE.adv发送", "cmd=" + cmd + "（0x0060 常驻，自动重发）");
        Diag.event("ble", "advertiseJumpCmd(cmd=" + cmd + ")");
        stopJumpAdvertise();
        BluetoothAdapter adapter = bm.getAdapter();
        android.bluetooth.le.BluetoothLeAdvertiser adv = adapter == null ? null
                : adapter.getBluetoothLeAdvertiser();
        if (adv == null) {
            plog("跳板指令广播：无 Advertiser");
            return;
        }
        jumpAdvertiser = adv;
        jumpAdvCmd = cmd;
        jumpAdvCallback = new android.bluetooth.le.AdvertiseCallback() {
            @Override
            public void onStartSuccess(android.bluetooth.le.AdvertiseSettings s) {
                plog("跳板指令广播 ✓ cmd=" + cmd + "（LOW_LATENCY 常驻）");
                Diag.event("ble", "跳板指令广播启动 cmd=" + cmd);
            }

            @Override
            public void onStartFailure(int e) {
                plog("跳板指令广播失败 code=" + e);
            }
        };
        android.bluetooth.le.AdvertiseSettings settings =
                new android.bluetooth.le.AdvertiseSettings.Builder()
                        .setAdvertiseMode(android.bluetooth.le.AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                        .setTxPowerLevel(android.bluetooth.le.AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                        .setConnectable(false).build();
        android.bluetooth.le.AdvertiseData data =
                new android.bluetooth.le.AdvertiseData.Builder()
                        .addManufacturerData(0x0060, new byte[]{(byte) cmd})
                        .setIncludeDeviceName(false).build();
        adv.startAdvertising(settings, data, jumpAdvCallback);
    }

    /** 停止跳板指令广播（跳板完成/退出） */
    public void stopJumpAdvertise() {
        if (jumpAdvertiser != null) {
            Diag.bp("BLE.adv停止", "jumpAdvCmd=" + jumpAdvCmd);
        }
        jumpAdvCmd = -1;
        if (jumpAdvertiser != null && jumpAdvCallback != null) {
            try {
                jumpAdvertiser.stopAdvertising(jumpAdvCallback);
            } catch (Exception ignored) {
            }
        }
        jumpAdvertiser = null;
        jumpAdvCallback = null;
    }

    private android.bluetooth.le.BluetoothLeAdvertiser jumpAdvertiser;
    private android.bluetooth.le.AdvertiseCallback jumpAdvCallback;
    private int jumpAdvCmd = -1; // 【2026-12-08】当前广播中的指令（幂等判断用）

    public static final UUID SVC = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0001");
    private static final UUID CH_CREDS = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0002");
    /** CTRL 特征（手机→车机指令，与 CarBleServer 侧一致） */
    private static final UUID CH_CTRL = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0003");
    /** 跳板热点凭证特征（read；车机热点就绪后 setValue，单次响应 ≤20B） */
    private static final UUID CH_HOT_SSID = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0004");
    private static final UUID CH_HOT_PWD = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0005");
    /** 跳板凭证收集（read 轮询填充；都非空即完成） */
    private volatile String hotSsid;
    private volatile String hotPwd;
    private volatile boolean hotPolling;
    /** 【doc/28 审计 2026-12-08】跳板凭证 read 连续失败计数——空转死锁聚合告警用（GATT.空转告警） */
    private int hotReadFailStreak = 0;
    /** CCCD（客户端通知订阅描述符，标准 UUID）——与 CarBleServer 侧一致 */
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final long HINT_TIMEOUT_MS = 5000;
    private static final long RETRY_DELAY_MS = 2000;
    /** GATT 会话总超时（连接/发现/MTU/读取全程）：MTK EATT bearer 路由缺陷时 requestMtu 回调
     *  永不到达（"Call back not found"，2026-12-03 实测）→ 超时断开重连自愈 */
    private static final long GATT_TIMEOUT_MS = 8000;
    /** 长扫描句柄老化周期：MTK LOW_LATENCY 扫描数分钟后失效（2026-12-03 实测：新句柄 0.3s 命中
     *  而旧句柄永不命中）→ 周期重建；4min 远大于 5次/30s 节流窗口，Q6/R7 安全 */
    private static final long SCAN_REFRESH_MS = 4 * 60_000L;

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CredsCallback cb;
    private final BluetoothManager bm;

    private volatile boolean running;
    private boolean hintShown;
    private ScanCallback scanCallback;
    private BluetoothLeScannerCompat activeScanner;
    private BluetoothGatt gatt;
    private final Runnable gattTimeout = this::onGattTimeout;
    private final Runnable scanRefresh = this::onScanRefresh;

    public PhoneBleClient(Context context, CredsCallback cb) {
        this.context = context;
        this.cb = cb;
        this.bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
    }

    /** GATT 会话超时：断开 + 重试（回调丢失的半死连接也一并清理，幂等） */
    private void onGattTimeout() {
        if (gatt == null) {
            return;
        }
        plog("GATT 超时（MTU/发现无响应）→ 断开重试"); Diag.event("ble", "GATT超时→重试");
        try {
            gatt.disconnect();
        } catch (Exception ignored) {
        }
        closeGatt();
        scheduleRestart();
    }

    /** 长扫描句柄老化对抗：周期 stop/start 换新句柄（GATT 会话中跳过但保持循环） */
    private void onScanRefresh() {
        if (!running) {
            return;
        }
        if (gatt != null || scanCallback == null) {
            main.postDelayed(scanRefresh, SCAN_REFRESH_MS); // 会话中跳过本轮，循环保持
            return;
        }
        plog("长扫描刷新（防句柄老化）"); Diag.event("ble", "扫描刷新");
        try {
            if (activeScanner != null) {
                activeScanner.stopScan(scanCallback);
            }
        } catch (Exception ignored) {
        }
        startScan(new BluetoothLeScannerCompat(bm.getAdapter()));
        main.postDelayed(scanRefresh, SCAN_REFRESH_MS); // 循环续期（否则刷新一次即断链）
    }

    private void plog(String s) {
        android.util.Log.i("PhoneBle", s);
        LogServer.broadcast("BLE: " + s);
    }

    /** 门禁自检：FINE_LOCATION 运行时授权 + 定位服务开启（Q4：缺一则扫描静默失败） */
    public boolean gatesOk() {
        if (context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            plog("⚠ ACCESS_FINE_LOCATION 未授权——BLE 扫描静默失败，请回主界面授权");
            return false;
        }
        android.location.LocationManager lm =
                (android.location.LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        boolean on = lm != null && lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
                || lm != null && lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER);
        if (!on) {
            plog("⚠ 系统定位服务未开启——BLE 扫描静默失败，请开启定位");
            return false;
        }
        return true;
    }

    /** 启动发现循环（单次长扫描；重复调用先停旧） */
    public void start() {
        Diag.event("ble", "PhoneBleClient.start() jumpMode=" + jumpMode);
        stop();
        running = true;
        hintShown = false;
        if (!gatesOk()) {
            running = false;
            return;
        }
        BluetoothAdapter adapter = bm.getAdapter();
        BluetoothLeScannerCompat scanner = adapter == null ? null
                : new BluetoothLeScannerCompat(adapter);
        if (scanner == null || adapter.getBluetoothLeScanner() == null) {
            plog("⚠ 无 BluetoothLeScanner（蓝牙未开/不支持）");
            running = false;
            return;
        }
        startScan(scanner);
        // 蓝牙开关状态监听（专家矩阵 6-②）：开关 ON 重建扫描实例（防句柄静默失效）
        try {
            android.content.IntentFilter btFilter =
                    new android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(btStateReceiver, btFilter,
                        Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(btStateReceiver, btFilter);
            }
        } catch (Exception ignored) {
        }
        // 5s 未命中提示一次（doc/13 3.1：车端蓝牙关闭/GO 未就绪引导）
        main.postDelayed(() -> {
            if (running && gatt == null && !hintShown) {
                hintShown = true;
                plog("5s 未发现车机广播（车机蓝牙/GO 就绪？）——扫描继续");
            }
        }, HINT_TIMEOUT_MS);
        // 长扫描句柄老化对抗（4min 周期换新句柄）
        main.removeCallbacks(scanRefresh);
        main.postDelayed(scanRefresh, SCAN_REFRESH_MS);
    }

    private void startScan(BluetoothLeScannerCompat scanner) {
        // filter 匹配 mfg 0x0059（2026-12-04）：车机主包砍掉 ServiceUuid 段后（31B 硬限），
        // 唯一稳定识别符就是厂商 ID；凭证内容校验由 parseAdvCreds 承担
        ScanFilter filter = new ScanFilter.Builder()
                .setManufacturerData(0x0059, new byte[0]).build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        activeScanner = scanner;
        scanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                if (!running) {
                    return;
                }
                // ⓪ 先解析广播：热点连接由 HostService 内置凭证发起（flag=1 广播已废弃——
                // MTK 热点开启期间 BLE 广播被共存抑制，凭证/标志均不可靠）
                String[] creds = parseAdvCreds(result);
                // ⓪'【doc/55 H7/0xE1】状态字节前置处理（doc/56 指令 2 统一常量）：
                // 0x00=车机建群中（勿扰，严禁盲发/GATT 连接）；0xE1=车机 Wi-Fi 离线（提示用户）
                byte[] adv0 = result.getScanRecord() == null ? null
                        : result.getScanRecord().getManufacturerSpecificData(0x0059);
                if (adv0 != null && adv0.length >= 1 && creds == null) {
                    byte st = adv0[0];
                    if (st == Protocol.BLE_ADV_STATE_CREATING
                            || st == Protocol.BLE_ADV_STATE_WIFI_DISABLED) {
                        CarStateCallback scb = carStateCb;
                        if (scb != null) {
                            scb.onCarStateAdv(st);
                        }
                        return; // 车机未就绪或 Wi-Fi 假开启：绝不触发无效 GATT 连接或跳板
                    }
                }
                // ① 跳板模式：GATT 是热点期间唯一实证存活的通道（specifier 300ms 被拆、
                // 广播被抑制、notify 死路）——write hotspot_open 指令 → read 凭证特征。
                // 退出跳板唯一由"跳板完成分支 setJumpMode(false)"管理（00:5x 教训：
                // TCP 探测 5555 通≠AdbConnection 握手可用，误判会中断跳板循环）
                if (jumpMode) {
                    running = false;
                    main.removeCallbacks(scanRefresh);
                    main.removeCallbacks(gattTimeout);
                    scanner.stopScan(this);
                    plog("命中车机广播（跳板模式）→ GATT 请求热点");
                    Diag.bp("A-6/JUMP.GATT命中", "jumpMode 命中 → connectGatt（写 hotspot_open → 读 0004/0005）");
                    main.removeCallbacks(gattTimeout);
                    main.postDelayed(gattTimeout, GATT_TIMEOUT_MS);
                    gatt = result.getDevice().connectGatt(context, false, gattCallback,
                            BluetoothDevice.TRANSPORT_LE);
                    return;
                }
                // ② 优先：广播直携凭证解析（2026-12-03，零 GATT——MTK 蓝牙栈踢 GATT 连接的根治）
                if (creds != null) {
                    int flag = Integer.parseInt(creds[4]);
                    if (flag == (Protocol.BLE_ADV_STATE_HOT_READY & 0xFF)) {
                        // 非跳板模式收到热点广播（0x02）：忽略（车机关热点后恢复 GO 广播）
                        return;
                    }
                    if (!fsmContinuous) {
                        running = false;
                        main.removeCallbacks(scanRefresh);
                        main.removeCallbacks(gattTimeout);
                        scanner.stopScan(this);
                    }
                    // 【2026-12-09】FSM 持续扫描模式：命中不停扫（状态机拥有扫描生命周期，
                    // 冷却节流由 FSM 控制）——修复"冷却忽略→重启扫描→节流耗尽→静默死亡"循环
                    plog("命中车机广播（凭证直携）→ goIp=" + creds[2] + ":" + creds[3]);
                    Diag.event("ble", "命中·凭证直携 ssid=" + creds[0] + " goIp=" + creds[2]
                            + ":" + creds[3] + " rssi=" + result.getRssi());
                    closeGatt();
                    cb.onCreds(creds[0], creds[1], creds[2], Integer.parseInt(creds[3]), null); // 广播直携路径无 ownerMac【E1】
                    return;
                }
                // ② fallback：GATT notify 通道（广播无凭证 = 车机 GO 未就绪的退化广播）
                running = false; // 命中即停止处理（防重复连接）；扫描保持常驻避免节流
                main.removeCallbacks(scanRefresh);
                scanner.stopScan(this);
                plog("命中车机广播（无凭证）→ GATT notify 通道");
                main.removeCallbacks(gattTimeout);
                main.postDelayed(gattTimeout, GATT_TIMEOUT_MS); // 连接→发现→订阅→推送全程窗口
                gatt = result.getDevice().connectGatt(context, false, gattCallback,
                        BluetoothDevice.TRANSPORT_LE);
            }

            @Override
            public void onScanFailed(int errorCode) {
                plog("扫描失败 code=" + errorCode + "（5/30s 节流触发则等待窗口）");
                if (running) {
                    main.postDelayed(() -> {
                        if (running) {
                            startScan(new BluetoothLeScannerCompat(bm.getAdapter()));
                        }
                    }, RETRY_DELAY_MS * 3); // 节流窗口 30s 内最多 5 次 → 重试间隔拉长
                }
            }
        };
        scanner.startScan(Collections.singletonList(filter), settings, scanCallback);
        plog("BLE 扫描启动（单次长扫描模式）");
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                plog("GATT 已连接 → 发现服务");
                Diag.bp("A-7/JUMP.GATT连接", "GATT 连接成功 → 发现服务");
                g.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                main.removeCallbacks(gattTimeout);
                plog("GATT 断开");
                closeGatt();
                scheduleRestart();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            handleRefreshDone = false; // 【2026-12-09】句柄刷新完成/新会话 → 节流复位
            if (status != BluetoothGatt.GATT_SUCCESS) {
                plog("服务发现失败 status=" + status);
                g.disconnect();
                return;
            }
            BluetoothGattCharacteristic ch = g.getService(SVC) == null ? null
                    : g.getService(SVC).getCharacteristic(CH_CREDS);
            BluetoothGattDescriptor cccd = ch == null ? null : ch.getDescriptor(CCCD);
            BluetoothGattCharacteristic ctrl = g.getService(SVC) == null ? null
                    : g.getService(SVC).getCharacteristic(CH_CTRL);
            // 跳板模式（2026-12-04 用户协议终版）：write CTRL "hotspot_open" 请求车机开热点
            //（裸串，默认 MTU 下 JSON 超限）→ 车机拉起 LocalOnlyHotspot 并把凭证 setValue 到
            // CH_HOT_SSID/PWD 特征 → 本端**轮询 read** 拉取（notify 死路/广播被抑制/read 是
            // 唯一下行）。gattTimeout 放宽 60s（车机开热点 5-10s + read 轮询窗口）。
            if (jumpMode && ctrl != null) {
                // 专家 Q6 抗丢包改造（2026-12-04 v2.1）：显式 WRITE_TYPE_DEFAULT（带 ACK）+
                // 停等协议。实测修正（00:20）：车机 1s 内就处理了 CTRL（热点就绪），但手机侧
                // onCharacteristicWrite 回调 800ms 未回（MTK 回调丢失）——ACK 超时不阻塞流程：
                // read 轮询拉到凭证本身就是"车机收到了"的证明。仅栈拒绝（write 返回 false）才放弃。
                ctrl.setValue("hotspot_open".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                ctrl.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                boolean issued = false;
                boolean acked = false;
                for (int attempt = 1; attempt <= 3 && !issued && !acked; attempt++) {
                    final BluetoothGattCharacteristic fCtrl = ctrl;
                    final java.util.concurrent.SynchronousQueue<Integer> ackQ =
                            new java.util.concurrent.SynchronousQueue<>();
                    pendingWriteAck = ackQ;
                    if (!g.writeCharacteristic(fCtrl)) {
                        pendingWriteAck = null;
                        break; // 栈拒绝：重发无意义，走断开重试
                    }
                    issued = true; // 栈已受理（实际到达性由 read 轮询证实）
                    try {
                        Integer st = ackQ.poll(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
                        pendingWriteAck = null;
                        if (st != null && st == BluetoothGatt.GATT_SUCCESS) {
                            acked = true;
                            plog("CTRL hotspot_open ACK 确认（第 " + attempt + " 次写入）");
                            Diag.event("ble", "CTRL hotspot_open ACK 确认");
                            Diag.bp("A-7/JUMP.hotspot_open写入", "ACK 确认（第 " + attempt + " 次写入）");
                        } else {
                            plog("CTRL write 第 " + attempt + " 次回调未回（MTK 回调丢失？）"
                                    + "——继续（read 轮询将证实到达性）");
                        }
                    } catch (InterruptedException e) {
                        pendingWriteAck = null;
                        break;
                    }
                }
                if (issued) {
                    main.removeCallbacks(gattTimeout);
                    main.postDelayed(gattTimeout, 60_000);
                    hotSsid = null;
                    hotPwd = null;
                    hotPolling = true;
                    main.postDelayed(hotCredsPoll, 3000); // 3s 后首拉（车机开热点中）
                } else {
                    plog("CTRL write 发起失败 → 断开重试");
                }
                // 订阅照旧尝试（成功则 notify 通道也可用；失败不影响跳板）
            }
            // notify 模式（2026-12-03）：绕开 MTU 协商——MTK EATT bearer 路由缺陷使
            // requestMtu 回调永不到达（"Call back not found"），订阅 CCCD 仅需 2 字节写
            if (ch == null || cccd == null
                    || !g.setCharacteristicNotification(ch, true)
                    || !g.writeDescriptor(cccd)) {
                // 跳板模式不断链（凭证走广播直携，notify 只是增强通道）；正常模式断开重试
                if (jumpMode) {
                    plog("notify 订阅发起失败（跳板模式不断链，等跳板广播）");
                } else {
                    plog("notify 订阅发起失败 → 断开重试");
                    g.disconnect();
                    return;
                }
            }
        }

        /** 跳板凭证轮询：每 2s read 两特征，直到 ssid/pwd 都到手（车机开热点 5-10s） */
        private final Runnable hotCredsPoll = new Runnable() {
            @Override
            public void run() {
                BluetoothGatt g = gatt;
                if (g == null || !hotPolling) {
                    return;
                }
                if (hotSsid == null || hotPwd == null) {
                    try {
                        BluetoothGattService svc = g.getService(SVC);
                        BluetoothGattCharacteristic c1 = svc == null ? null
                                : svc.getCharacteristic(CH_HOT_SSID);
                        BluetoothGattCharacteristic c2 = svc == null ? null
                                : svc.getCharacteristic(CH_HOT_PWD);
                        if (hotSsid == null && c1 != null) {
                            g.readCharacteristic(c1); // 响应在 onCharacteristicRead
                        } else if (hotPwd == null && c2 != null) {
                            g.readCharacteristic(c2);
                        }
                    } catch (Exception ignored) {
                    }
                    main.postDelayed(this, 2000);
                }
            }
        };

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch,
                                         int status) {
            // API ≤32 旧重载（DT50/Android 11 走这里）；33+ 新重载见下
            handleHotCredsRead(g, ch, status, ch == null ? null : ch.getValue());
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch,
                                         byte[] value, int status) {
            handleHotCredsRead(g, ch, status, value);
        }

        private void handleHotCredsRead(BluetoothGatt g, BluetoothGattCharacteristic ch,
                                        int status, byte[] value) {
            // 【2026-12-09 诊断】读响应全景埋点：388 次读请求的响应死活不再静默
            Diag.bp("GATT.read响应", "uuid尾=" + (ch == null ? "null"
                    : ch.getUuid().toString().substring(ch.getUuid().toString().length() - 4))
                    + " status=" + status + " len=" + (value == null ? -1 : value.length));
            // 【doc/28 审计 2026-12-08】连续失败聚合告警——重启恢复实测中 read 0004 空转
            // （车机 GO 守卫拒 LOH → 特征恒空）单条日志淹没在流里，靠人工翻日志才发现。
            // 每 5 连败一条聚合告警（轮次/末次 status），空转死锁可从 bp 轨迹直读
            if (!hotPolling) {
                hotReadFailStreak = 0;
            } else if (status != BluetoothGatt.GATT_SUCCESS || ch == null || value == null) {
                hotReadFailStreak++;
                if (hotReadFailStreak % 5 == 0) {
                    Diag.bp("GATT.空转告警", "连续 " + hotReadFailStreak + " 次 read 失败"
                            + "（末次 status=" + status + " uuid尾=" + (ch == null ? "null"
                            : ch.getUuid().toString().substring(ch.getUuid().toString().length() - 4))
                            + "）——车机侧无热点凭证可读（GO 守卫拒 LOH 嫌疑）");
                }
            } else {
                if (hotReadFailStreak >= 5) {
                    Diag.bp("GATT.空转解除", "此前连续 " + hotReadFailStreak + " 次失败 → read 成功");
                }
                hotReadFailStreak = 0;
            }
            if (!hotPolling || status != BluetoothGatt.GATT_SUCCESS || ch == null || value == null) {
                // 【2026-12-09 修复】status=1（ATT Invalid Handle）= 车机 GATT 服务数据库
                // 重建导致手机缓存句柄失效（广播周期重建/服务重建）→ re-discoverServices
                // 刷新句柄（节流：每次会话一次，onServicesDiscovered 后复位）
                if (hotPolling && status != BluetoothGatt.GATT_SUCCESS && !handleRefreshDone) {
                    handleRefreshDone = true;
                    Diag.bp("GATT.句柄刷新", "读响应 status=" + status + " → re-discoverServices 刷新句柄");
                    g.discoverServices();
                }
                return;
            }
            String v = new String(value, java.nio.charset.StandardCharsets.UTF_8).trim();
            java.util.UUID u = ch.getUuid();
            if (CH_HOT_SSID.equals(u) && hotSsid == null) {
                hotSsid = v;
                plog("热点 ssid 到手: " + v + (hotPwd == null ? "（等 pwd）" : ""));
                Diag.bp("A-11/JUMP.热点凭证", "ssid read 到手（等 pwd=" + (hotPwd == null) + "）");
            } else if (CH_HOT_PWD.equals(u) && hotPwd == null) {
                hotPwd = v;
            }
            if (hotSsid != null && hotPwd != null && !hotSsid.isEmpty() && !hotPwd.isEmpty()) {
                hotPolling = false;
                main.removeCallbacks(hotCredsPoll);
                main.removeCallbacks(gattTimeout);
                plog("跳板凭证齐备 → 通知连接热点 " + hotSsid);
                Diag.bp("A-12/JUMP.凭证齐备", "0004/0005 双读到齐 → onHotspotCreds");
                Diag.event("ble", "跳板凭证 read 齐 ssid=" + hotSsid);
                if (hotspotCb != null) {
                    hotspotCb.onHotspotCreds(hotSsid, hotPwd);
                }
            }
        }

        /** 跳板停等协议的 ACK 通道（onServicesDiscovered 的 CTRL write 等待此回调） */
        private volatile java.util.concurrent.SynchronousQueue<Integer> pendingWriteAck;

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch,
                                          int status) {
            java.util.concurrent.SynchronousQueue<Integer> q = pendingWriteAck;
            if (q != null) {
                try {
                    q.offer(status);
                } catch (Exception ignored) {
                }
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if (jumpMode) {
                    plog("notify 订阅失败 status=" + status + "（跳板模式不断链）");
                    return;
                }
                plog("notify 订阅失败 status=" + status);
                g.disconnect();
                return;
            }
            plog("notify 订阅完成 → 等待凭证推送"); Diag.event("ble", "notify订阅完成");
            main.removeCallbacks(gattTimeout); // 订阅段完成；凭证未就绪由 {} 重订阅循环自管理
            resubscribeDelay = 2000;
        }

        // notify 数据到达（API ≤32 旧重载，DT50/Android 11 走这里）
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            feedNotify(g, ch.getValue());
        }

        // notify 数据到达（API 33+ 新重载，compileSdk 37 必须双 override）
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch,
                                            byte[] value) {
            feedNotify(g, value);
        }
    };

    private final java.io.ByteArrayOutputStream notifyBuf = new java.io.ByteArrayOutputStream();
    private int resubscribeDelay = 2000;
    private BluetoothGattCharacteristic notifyChRef;
    private BluetoothGatt notifyGattRef;

    /** notify 分包拼接：以 JSON 可解析为完整判定；{} = 凭证未就绪 → 重订阅触发再推 */
    private void feedNotify(BluetoothGatt g, byte[] value) {
        if (value == null || value.length == 0 || !running) {
            return;
        }
        try {
            notifyBuf.write(value);
        } catch (Exception ignored) {
        }
        String json = notifyBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
        if (!json.endsWith("}")) {
            return; // 未到包尾
        }
        try {
            new org.json.JSONObject(json); // 完整性校验（中间包边界也可能以 } 结尾）
        } catch (Exception e) {
            return; // 不完整，继续拼
        }
        String complete = json;
        notifyBuf.reset();
        handleCredsJson(g, complete);
    }

    private void handleCredsJson(BluetoothGatt g, String json) {
        try {
            JSONObject o = new JSONObject(json);
            if (!o.has("ssid")) {
                plog("车机 GO 未就绪（空凭证）→ " + (resubscribeDelay / 1000) + "s 后重订阅");
                notifyChRef = g.getService(SVC) == null ? null
                        : g.getService(SVC).getCharacteristic(CH_CREDS);
                notifyGattRef = g;
                main.removeCallbacks(resubscribeTask);
                main.postDelayed(resubscribeTask, resubscribeDelay);
                resubscribeDelay = Math.min(resubscribeDelay * 2, 10_000); // 指数退避封顶 10s
                return;
            }
            running = false;
            main.removeCallbacks(resubscribeTask);
            main.removeCallbacks(gattTimeout);
            closeGatt();
            Diag.event("ble", "凭证JSON解析成功 ssid=" + o.getString("ssid")); cb.onCreds(o.getString("ssid"), o.getString("pwd"),
                    o.getString("goIp"), o.getInt("dataPort"),
                    o.has("ownerMac") && !o.isNull("ownerMac") ? o.optString("ownerMac") : null);
        } catch (Exception e) {
            plog("凭证解析失败: " + e);
            g.disconnect();
            scheduleRestart();
        }
    }

    /** 广播凭证解析（与 CarBleServer 的分段协议对应）：
     *  主包 mfg 0x0059 = [flag 1B][goIp 4B][port 2B]，flag: 0=GO 凭证, 1=热点跳板凭证；
     *  响应段 mfg 0x005A = [ssidLen 1B][ssid][pwdLen 1B][pwd]（热点模式=热点凭证）
     *  @return [ssid, pwd, goIp, portStr, flagStr] 或 null（无凭证/解析失败 → 走 GATT fallback） */
    private static String[] parseAdvCreds(ScanResult r) {
        try {
            if (r.getScanRecord() == null) {
                return null;
            }
            byte[] p = r.getScanRecord().getManufacturerSpecificData(0x0059);
            byte[] s = r.getScanRecord().getManufacturerSpecificData(0x005A);
            if (p == null || p.length < 1 || s == null || s.length < 2) {
                return null;
            }
            // 【doc/56 指令 2】flag 语义统一 Protocol.BLE_ADV_STATE_*：
            // 0x01 GO_READY = 主包直携 goIp+port；0x02 HOT_READY = 凭证仅在响应段（灰度回滚）
            int flag = p[0] & 0xFF;
            String goIp;
            int port;
            if (flag == (Protocol.BLE_ADV_STATE_GO_READY & 0xFF)) {
                if (p.length < 7) {
                    return null;
                }
                goIp = (p[1] & 0xFF) + "." + (p[2] & 0xFF) + "." + (p[3] & 0xFF) + "."
                        + (p[4] & 0xFF);
                port = (p[5] & 0xFF) | ((p[6] & 0xFF) << 8);
            } else if (flag == (Protocol.BLE_ADV_STATE_HOT_READY & 0xFF)) {
                goIp = "0.0.0.0"; // 跳板凭证无 goIp（手机连热点后由 DHCP 分配）
                port = 0;
            } else {
                return null; // 未知 flag（防御）→ 调用方走 GATT fallback
            }
            int ssidLen = s[0] & 0xFF;
            if (s.length < 1 + ssidLen + 1) {
                return null;
            }
            String ssid = new String(s, 1, ssidLen, java.nio.charset.StandardCharsets.UTF_8);
            int pwdLen = s[1 + ssidLen] & 0xFF;
            if (s.length < 1 + ssidLen + 1 + pwdLen) {
                return null;
            }
            String pwd = new String(s, 1 + ssidLen + 1, pwdLen,
                    java.nio.charset.StandardCharsets.UTF_8);
            return new String[]{ssid, pwd, goIp, String.valueOf(port), String.valueOf(flag)};
        } catch (Exception e) {
            return null;
        }
    }

    /** 重订阅：notifyBuf 复位 + 再写 CCCD 触发 server 重推当前凭证 */
    private final Runnable resubscribeTask = () -> {
        try {
            BluetoothGatt g = notifyGattRef;
            BluetoothGattCharacteristic ch = notifyChRef;
            if (g == null || ch == null || !running) {
                return;
            }
            BluetoothGattDescriptor cccd = ch.getDescriptor(CCCD);
            if (cccd != null && g.writeDescriptor(cccd)) {
                plog("重订阅已发起");
            } else {
                plog("重订阅失败 → 断开重试");
                g.disconnect();
            }
        } catch (Exception e) {
            plog("重订阅异常: " + e);
            scheduleRestart();
        }
    };

    // （旧 read 路径已移除：MTK EATT bearer 使 requestMtu 永不完成，统一走 notify 模式）

    private void scheduleRestart() {
        Diag.event("ble", "scheduleRestart() 延迟 " + RETRY_DELAY_MS + "ms 重启扫描");
        if (!running) {
            running = true;
            main.postDelayed(() -> {
                if (running) {
                    start();
                }
            }, RETRY_DELAY_MS);
        }
    }

    private void closeGatt() {
        Diag.event("ble", "closeGatt() had=" + (gatt != null));
        if (gatt != null) {
            try {
                gatt.close();
            } catch (Exception ignored) {
            }
            gatt = null;
        }
    }

    public void stop() {
        running = false;
        main.removeCallbacksAndMessages(null);
        try {
            BluetoothAdapter adapter = bm.getAdapter();
            if (adapter != null && scanCallback != null && adapter.getBluetoothLeScanner() != null) {
                adapter.getBluetoothLeScanner().stopScan(scanCallback);
            }
        } catch (Exception ignored) {
        }
        scanCallback = null;
        try {
            context.unregisterReceiver(btStateReceiver);
        } catch (Exception ignored) {
        }
        closeGatt();
    }

    /** 兼容封装：BluetoothLeScanner 的空判 + 日志（内部类避免 null 链） */
    private static final class BluetoothLeScannerCompat {
        private final android.bluetooth.le.BluetoothLeScanner real;

        BluetoothLeScannerCompat(BluetoothAdapter adapter) {
            this.real = adapter == null ? null : adapter.getBluetoothLeScanner();
        }

        void startScan(java.util.List<ScanFilter> filters, ScanSettings settings, ScanCallback cb) {
            real.startScan(filters, settings, cb);
        }

        void stopScan(ScanCallback cb) {
            real.stopScan(cb);
        }
    }
}
