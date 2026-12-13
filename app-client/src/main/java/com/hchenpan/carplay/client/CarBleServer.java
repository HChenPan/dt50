package com.hchenpan.carplay.client;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.content.Context;
import android.os.ParcelUuid;

import com.hchenpan.carplay.common.Protocol;

import java.util.Arrays;
import java.util.UUID;

/**
 * 车机端 BLE（doc/15 §3.1，doc/10 IviBleServer 的纯 Java 改写）：
 *  - GO 就绪后常驻广播（LOW_LATENCY）+ GATT Server
 *  - CREDS 特征（read）：手机 requestMtu(512) 后一次读取四元组 JSON {ssid,pwd,goIp,dataPort}
 *    （R1：白名单按 SSID+BSSID 精确匹配；GO 接口 MAC 被系统匿名化 → 不下发 BSSID，
 *    手机端从自身 getScanResults() 匹配 SSID 推导）
 *  - CTRL 特征（write）：预留（第二阶段扩展）
 *  - Android 11：BLUETOOTH_ADMIN 静态权限即可广播（Q5）；外设角色能力已在步骤 0 实测 ✓
 */
public final class CarBleServer {

    public static final UUID SVC = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0001");
    private static final UUID CH_CREDS = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0002");
    @SuppressWarnings("unused")
    private static final UUID CH_CTRL = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0003");
    /** 跳板热点凭证特征（2026-12-04 用户协议）：热点就绪后 setValue，手机 GATT read 拉取。
     *  独立特征绕开 notify 死路（MTK EATT）与单特征 MTU-20B 截断；热点期间 GATT 连接
     *  是唯一实证存活的双向通道（Wi-Fi 拆网不影响蓝牙） */
    public static final UUID CH_HOT_SSID = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0004");
    public static final UUID CH_HOT_PWD = UUID.fromString("8e7c1a10-1111-2222-3333-3d2f6a9c0005");
    private volatile byte[] hotSsidBytes;
    private volatile byte[] hotPwdBytes;
    /** CCCD（客户端通知订阅描述符，标准 UUID） */
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int MANUFACTURER_ID = 0x0059;

    /** 返回四元组 JSON；GO 未就绪返回 null（手机端收到 {} 会重读） */
    public interface CredsProvider {
        String jsonOrNull();
    }

    /** 手机→车机指令回调（CH_CTRL 写入，热点跳板等；JSON 格式 {"cmd":"..."}） */
    public interface CommandHandler {
        void onCommand(String json);
    }

    private final BluetoothManager bm;
    private final Context context;
    private final CredsProvider provider;
    private volatile CommandHandler commandHandler;

    public void setCommandHandler(CommandHandler h) {
        this.commandHandler = h;
    }
    private final android.os.Handler mainHandler = new android.os.Handler(
            android.os.Looper.getMainLooper());
    private BluetoothGattServer gattServer;
    private AdvertiseCallback advCallback;
    /** 广播状态字节（doc/56 §四.2）：CREATING/GO_READY/HOT_READY/WIFI_DISABLED，
     *  setAdvState 仅刷广播载荷——gattServer 终身一次构建，杜绝 Invalid Handle */
    private volatile byte currentAdvState = Protocol.BLE_ADV_STATE_CREATING;

    public CarBleServer(Context context, CredsProvider provider) {
        this.context = context;
        this.provider = provider;
        this.bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
    }

    /**
     * 【doc/55 C2 修复】更新广播状态并原地刷新载荷（GO 状态变化时调用）。
     * 只 stop/start Advertising，绝不销毁 gattServer——手机端 GATT 句柄保持有效。
     */
    public void setAdvState(byte state) {
        this.currentAdvState = state;
        refreshAdvertising();
    }

    /** 无销毁刷新广播包（防句柄失效；GATT 未就绪时兜底走 start()） */
    public void refreshAdvertising() {
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        if (adapter == null || !adapter.isEnabled()) {
            return;
        }
        stopAdvertisingOnly();
        if (gattServer != null) {
            startAdvertising(adapter);
        } else {
            start();
        }
    }

    /** 仅停广播（保留 GATT Server） */
    private void stopAdvertisingOnly() {
        if (advCallback != null) {
            try {
                BluetoothAdapter adapter = bm.getAdapter();
                if (adapter != null) {
                    android.bluetooth.le.BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
                    if (adv != null) {
                        adv.stopAdvertising(advCallback);
                    }
                }
            } catch (Exception ignored) {
            }
            advCallback = null;
        }
    }

    /** GO 就绪后调用：启动常驻广播 + GATT（重复调用安全，先 stop） */
    public void start() {
        Diag.event("gatt", "CarBleServer.start()");
        stop();
        BluetoothAdapter adapter = bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            FloatService.plog("BLE 广播: 蓝牙未开启");
            return;
        }
        FloatService.plog("BLE 广播: isMultipleAdvertisementSupported="
                + adapter.isMultipleAdvertisementSupported());
        gattServer = bm.openGattServer(context, new BluetoothGattServerCallback() {
            @Override
            public void onServiceAdded(int status, BluetoothGattService service) {
                // addService 是异步的：广播必须等服务真正注册完成，否则先到的连接
                // 会被栈以 "Call back not found" 拒绝并断链（干净系统上群秒就绪必触发）
                FloatService.plog("BLE 服务注册完成 status=" + status + " → 启动广播");
                startAdvertising(bm.getAdapter());
            }

            @Override
            public void onCharacteristicReadRequest(BluetoothDevice device, int requestId,
                                                    int offset, BluetoothGattCharacteristic characteristic) {
                Diag.event("gatt", "onReadRequest(uuid=" + characteristic.getUuid()
                        + " offset=" + offset + " device=" + device.getAddress() + ")");
                if (gattServer == null) {
                    return;
                }
                java.util.UUID u = characteristic.getUuid();
                if (CH_HOT_SSID.equals(u) || CH_HOT_PWD.equals(u)) {
                    // 跳板热点凭证 read（手机 MTU 23 → 单次 ≤20B；凭证超 20B 时手机会
                    // 读到截断值并连接失败重试——LocalOnlyHotspot 密码典型 16B 内）
                    byte[] payload = CH_HOT_SSID.equals(u) ? hotSsidBytes : hotPwdBytes;
                    byte[] chunk = (payload != null && offset < payload.length)
                            ? Arrays.copyOfRange(payload, offset,
                                    Math.min(payload.length, offset + 20))
                            : new byte[0];
                    gattServer.sendResponse(device, requestId,
                            payload == null ? BluetoothGatt.GATT_FAILURE
                                    : BluetoothGatt.GATT_SUCCESS, offset, chunk);
                    return;
                }
                if (!characteristic.getUuid().equals(CH_CREDS)) {
                    gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null);
                    return;
                }
                // 凭证未就绪（建群中）返回 {}，手机端会重读
                String json = provider.jsonOrNull();
                byte[] payload = (json == null ? "{}" : json).getBytes(
                        java.nio.charset.StandardCharsets.UTF_8);
                byte[] chunk = offset < payload.length
                        ? Arrays.copyOfRange(payload, offset, Math.min(payload.length, offset + 480))
                        : new byte[0];
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, chunk);
            }

            @Override
            public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                                                     BluetoothGattCharacteristic characteristic,
                                                     boolean preparedWrite, boolean responseNeeded,
                                                     int offset, byte[] value) {
                Diag.event("gatt", "onWriteRequest(uuid=" + characteristic.getUuid()
                        + " offset=" + offset + " len=" + (value == null ? -1 : value.length)
                        + " device=" + device.getAddress() + ")");
                if (responseNeeded && gattServer != null) {
                    gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
                }
                // CTRL 特征：手机→车机指令（热点跳板等）
                if (value != null && CH_CTRL.equals(characteristic.getUuid())
                        && commandHandler != null) {
                    String cmd = new String(value, java.nio.charset.StandardCharsets.UTF_8);
                    Diag.event("ble", "CTRL 指令: " + cmd);
                    try {
                        commandHandler.onCommand(cmd);
                    } catch (Exception e) {
                        Diag.event("ble", "CTRL 指令处理异常: " + e);
                    }
                }
            }

            @Override
            public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                                                 BluetoothGattDescriptor descriptor,
                                                 boolean preparedWrite, boolean responseNeeded,
                                                 int offset, byte[] value) {
                if (gattServer == null) {
                    return;
                }
                if (responseNeeded) {
                    gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS,
                            offset, value);
                }
                // 订阅即推送（notify 模式，2026-12-03）：绕开 MTU 协商——MTK EATT bearer 的
                // MTU 请求回调路由缺陷（"Call back not found"）使 requestMtu 永不完成。
                // MTU 23 默认包下 notify 20 字节/包，server 手动分包，客户端拼接。
                String json = provider.jsonOrNull();
                byte[] payload = (json == null ? "{}" : json).getBytes(
                        java.nio.charset.StandardCharsets.UTF_8);
                BluetoothGattService svc = gattServer.getService(SVC);
                if (svc == null) {
                    return;
                }
                BluetoothGattCharacteristic ch = svc.getCharacteristic(CH_CREDS);
                int chunk = 20;
                for (int off = 0; off < payload.length; off += chunk) {
                    ch.setValue(Arrays.copyOfRange(payload, off,
                            Math.min(payload.length, off + chunk)));
                    try {
                        gattServer.notifyCharacteristicChanged(device, ch, false);
                        Thread.sleep(15); // 包间间隔：MTK 栈缓冲小，背靠背 notify 有丢包风险
                    } catch (Exception ignored) {
                    }
                }
            }
        });
        if (gattServer == null) {
            FloatService.plog("BLE 广播: openGattServer 失败");
            return;
        }
        BluetoothGattService svc = new BluetoothGattService(SVC, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic creds = new BluetoothGattCharacteristic(CH_CREDS,
                BluetoothGattCharacteristic.PROPERTY_READ
                        | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ);
        creds.addDescriptor(new BluetoothGattDescriptor(CCCD,
                BluetoothGattDescriptor.PERMISSION_WRITE));
        svc.addCharacteristic(creds);
        // CTRL 特征（手机→车机指令通道，热点跳板用）
        svc.addCharacteristic(new BluetoothGattCharacteristic(CH_CTRL,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE));
        // 跳板热点凭证特征（read-only，热点就绪后 setValue，手机 GATT read 拉取）
        svc.addCharacteristic(new BluetoothGattCharacteristic(CH_HOT_SSID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ));
        svc.addCharacteristic(new BluetoothGattCharacteristic(CH_HOT_PWD,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ));
        gattServer.addService(svc);
        // startAdvertising 移至 onServiceAdded 回调（异步时序契约）
        // 兜底：栈不回调 onServiceAdded（罕见）时 2s 后强制广播
        mainHandler.postDelayed(() -> {
            if (advCallback == null && gattServer != null) {
                FloatService.plog("BLE 广播兜底：onServiceAdded 未回调，强制启动广播");
                startAdvertising(bm.getAdapter());
            }
        }, 2000);
    }

    /**
     * 广播直携凭证（2026-12-03，notify 模式仍被 MTK 蓝牙栈踢连接后的正解）：
     * 主包   [厂商ID 0x0059][goIp 4B][port 2B]
     * 响应段 [厂商ID 0x005A][ssidLen 1B][ssid][pwdLen 1B][pwd]
     * 手机端扫描结果直接解析，零 GATT 依赖（GATT 通道保留作 fallback）。
     * 用老 API 的 4 参 startAdvertising（自带 scanResponse 段，API 21+ 全版本稳定）。
     */
    private void startAdvertising(BluetoothAdapter adapter) {
        android.bluetooth.le.BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
        if (adv == null) {
            FloatService.plog("BLE 广播 ⚠ 无 Advertiser（外设角色缺失）");
            return;
        }
        String json = provider.jsonOrNull();
        AdvertiseData primary;
        AdvertiseData scanResp;
        try {
            org.json.JSONObject o = new org.json.JSONObject(json == null ? "{}" : json);
            if (currentAdvState == Protocol.BLE_ADV_STATE_WIFI_DISABLED) {
                // 0xE1：车机 Wi-Fi 底层离线（假开启）——手机端提示用户开关一次车机 Wi-Fi
                primary = new AdvertiseData.Builder()
                        .addManufacturerData(MANUFACTURER_ID,
                                new byte[]{Protocol.BLE_ADV_STATE_WIFI_DISABLED})
                        .setIncludeDeviceName(false).build();
                scanResp = new AdvertiseData.Builder()
                        .addManufacturerData(0x005A, new byte[0])
                        .setIncludeDeviceName(false).build();
                FloatService.plog("BLE 广播: 状态=0xE1（车机 Wi-Fi 模组离线）");
            } else if (o.optBoolean("hotMode")) {
                // 0x02：跳板热点就绪（仅 jumpDisabled=false 灰度回滚，专家核准指令 1）——
                // 广播直携 + GATT read 双通道下发凭证，规避 MTK EATT bearer MTU 缺陷史。
                // 主包不带 ServiceUuid（2026-12-04）：18B uuid 段会把 legacy 广播顶过 31B 硬限
                byte[] ssid = o.getString("ssid").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                byte[] pwd = o.getString("pwd").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                primary = new AdvertiseData.Builder()
                        .addManufacturerData(MANUFACTURER_ID,
                                new byte[]{Protocol.BLE_ADV_STATE_HOT_READY})
                        .setIncludeDeviceName(false).build();
                scanResp = new AdvertiseData.Builder()
                        .addManufacturerData(0x005A,
                                concat(concat(new byte[]{(byte) ssid.length}, ssid),
                                        concat(new byte[]{(byte) pwd.length}, pwd)))
                        .setIncludeDeviceName(false).build();
                FloatService.plog("BLE 广播: 状态=0x02（跳板热点就绪 ssid=" + o.getString("ssid") + "）");
            } else if (!o.has("ssid") || !o.has("goIp")) {
                // 0x00：GO 建群中/未就绪（勿扰——手机端静默等待，严禁盲发请求）
                primary = new AdvertiseData.Builder()
                        .addManufacturerData(MANUFACTURER_ID,
                                new byte[]{Protocol.BLE_ADV_STATE_CREATING})
                        .setIncludeDeviceName(false).build();
                scanResp = new AdvertiseData.Builder()
                        .addManufacturerData(0x005A, new byte[0])
                        .setIncludeDeviceName(false).build();
                FloatService.plog("BLE 广播: 状态=0x00（GO 建群中/未就绪）");
            } else {
                // 0x01：GO 就绪——主包 [0x01][goIp 4B][port 2B]，响应段直携 SSID/PWD。
                // GO 误连打印机由手机侧「群成形后 SSID 校验 + 黑名单轮转」根治
                byte[] goIp = inet4(o.getString("goIp"));
                byte[] port = shortBytes(o.getInt("dataPort"));
                byte[] ssid = o.getString("ssid").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                byte[] pwd = o.getString("pwd").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                primary = new AdvertiseData.Builder()
                        .addManufacturerData(MANUFACTURER_ID,
                                concat(new byte[]{Protocol.BLE_ADV_STATE_GO_READY}, concat(goIp, port)))
                        .setIncludeDeviceName(false).build();
                scanResp = new AdvertiseData.Builder()
                        .addManufacturerData(0x005A,
                                concat(concat(new byte[]{(byte) ssid.length}, ssid),
                                        concat(new byte[]{(byte) pwd.length}, pwd)))
                        .setIncludeDeviceName(false).build();
                FloatService.plog("BLE 广播: 状态=0x01（GO 就绪 ssid=" + o.getString("ssid") + "）");
            }
        } catch (Exception e) {
            FloatService.plog("BLE 广播: 凭证解析失败 " + e + "，退化为 0x00 建群中广播");
            primary = new AdvertiseData.Builder()
                    .addManufacturerData(MANUFACTURER_ID,
                            new byte[]{Protocol.BLE_ADV_STATE_CREATING})
                    .setIncludeDeviceName(false).build();
            scanResp = new AdvertiseData.Builder()
                    .addManufacturerData(0x005A, new byte[0])
                    .setIncludeDeviceName(false).build();
        }
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true).build();
        advCallback = new AdvertiseCallback() {
            @Override
            public void onStartSuccess(AdvertiseSettings settingsInEffect) {
                FloatService.plog("BLE 广播 ✓ 常驻广播启动（凭证直携，等待手机发现）");
            }

            @Override
            public void onStartFailure(int errorCode) {
                FloatService.plog("BLE 广播 ⚠ 启动失败 code=" + errorCode);
            }
        };
        adv.startAdvertising(settings, primary, scanResp, advCallback);
    }

    /** AD 结构组装：uuid 段（可选）+ 厂商段（id2B + 固定头 + 可变体），超 31 字节返回 null */
    private static byte[] advData(ParcelUuid uuid, int mfgId, byte[] fixed, byte[] variable) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try {
            if (uuid != null) {
                byte[] u = longToBytes(uuid.getUuid().getMostSignificantBits(),
                        uuid.getUuid().getLeastSignificantBits());
                out.write(u.length + 1);
                out.write(0x07); // 完整 128-bit Service UUID
                out.write(u);
            }
            byte[] body = variable == null ? fixed : concat(fixed, variable);
            byte[] mfg = concat(shortBytes(mfgId), body);
            out.write(mfg.length + 1);
            out.write(0xFF); // Manufacturer Specific Data
            out.write(mfg);
        } catch (Exception e) {
            return null;
        }
        byte[] r = out.toByteArray();
        return r.length > 31 ? null : r;
    }

    private static byte[] longToBytes(long hi, long lo) {
        byte[] r = new byte[16];
        for (int i = 0; i < 8; i++) {
            r[i] = (byte) (hi >>> (56 - i * 8));
            r[8 + i] = (byte) (lo >>> (56 - i * 8));
        }
        return r;
    }

    private static byte[] shortBytes(int v) {
        return new byte[]{(byte) (v & 0xFF), (byte) ((v >>> 8) & 0xFF)};
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static byte[] concat(byte[] a, byte[] b, byte[] c) {
        return concat(a, concat(b, c));
    }

    private static byte[] inet4(String host) throws Exception {
        for (java.net.InetAddress a : java.net.InetAddress.getAllByName(host)) {
            if (a.getAddress().length == 4) {
                return a.getAddress();
            }
        }
        throw new IllegalArgumentException("非 IPv4: " + host);
    }

    /** 热点凭证就绪 → 写入跳板特征（手机 GATT read 拉取；每次 read 响应 ≤20B） */
    public void setHotspotCreds(String ssid, String pwd) {
        Diag.event("gatt", "setHotspotCreds(ssid=" + ssid + ", pwdLen="
                + (pwd == null ? -1 : pwd.length()) + ")");
        this.hotSsidBytes = ssid.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        this.hotPwdBytes = pwd.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Diag.event("ble", "热点凭证已写入 GATT 特征 ssid=" + ssid);
    }

    public void stop() {
        Diag.event("gatt", "CarBleServer.stop() hadAdv=" + (advCallback != null)
                + " hadGatt=" + (gattServer != null));
        if (advCallback != null) {
            try {
                BluetoothAdapter adapter = bm.getAdapter();
                if (adapter != null) {
                    android.bluetooth.le.BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
                    if (adv != null) {
                        adv.stopAdvertising(advCallback);
                    }
                }
            } catch (Exception ignored) {
            }
            advCallback = null;
        }
        if (gattServer != null) {
            try {
                gattServer.close();
            } catch (Exception ignored) {
            }
            gattServer = null;
        }
    }
}
