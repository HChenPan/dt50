package com.hchenpan.carplay.host.fsm;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.hchenpan.carplay.common.Protocol;
import com.hchenpan.carplay.host.adb.Diag;

/**
 * 手机端单线程串行状态机（doc/22 §7.1，含 REG-C / MINOR-E 修正）。
 *
 * 与 doc/22 范例的落码差异：空钩子方法改为 {@link Hooks} 接口注入，
 * 由 HostService 胶图层实现（行为语义不变，便于包裹既有已验证逻辑）。
 *
 * 【AXIOM-0】控制面（LOH/wlan0）与数据面（原生 p2p0）物理隔离：
 * 无线调试激活仅允许在 H_JUMP_SOLIDIFYING / H_PROVISIONING 状态且已连 LOH 时执行；
 * 调试构建经 allowStaActivation 开关放开 STA 前置激活，生产构建强制禁用。
 */
public class HostStateMachine {
    private static final String TAG = "HostFSM";

    public enum State {
        H_INIT_PROBE,
        H_BLE_SCANNING,
        H_JUMP_REQ_HOTSPOT,
        H_PROVISIONING,
        H_JUMP_SOLIDIFYING,  // AXIOM-0: 唯一允许在 LOH 普通热点内激活 adbwifi 的状态（仅灰度回滚可达）
        H_P2P_CONNECTING,    // AXIOM-0: 纯净 WLAN 直连 (p2p0) 数据面建立，严禁激活 adbwifi
        H_NEED_PAIRING,      // 【doc/56 指令 3】锁定态：已连 GO 但 adbd 未信任证书——保持网络不断开，
                             // 引导 6 位码配对（绝不 disconnectP2pSafely）
        H_STREAMING          // AXIOM-0: 纯净数据面推流，严禁激活 adbwifi
    }

    public enum EventType {
        START,
        PROBE_RESULT,          // payload=Boolean（CNXN 全握手结果）
        BLE_ADV_HIT,           // payload=Byte（Protocol.BLE_ADV_STATE_*：0x01 GO / 0x02 热点 / 0x00 勿扰；0xE1 由 onCarStateAdv 通道处理不经此）
        HOTSPOT_CREDS_READY,
        NEED_PROVISIONING,
        PROVISIONING_DONE,
        NEED_PAIRING,          // 【doc/55 H5 修复】AdbPairingRequiredException → 锁定配对（不拆网）
        PAIRING_DONE,          // 6 位码配对完成 → 回 H_P2P_CONNECTING 完成固化
        SOLIDIFY_SUCCESS,
        OFFLOAD_COMPLETED,     // 卸载五步时序完成（HotspotOffloadHelper 回投）
        P2P_READY,             // payload=String（goIp）
        LINK_LOST,
        RUNTIME_5555_LOST,     // 仅 server 拉起失败触发（E7：推流中不探测）
        WATCHDOG_TIMEOUT
    }

    public static class Event {
        public final EventType type;
        public final Object payload;
        public Event(EventType type, Object payload) {
            this.type = type;
            this.payload = payload;
        }
    }

    /** 业务钩子：由 HostService 实现并注入（包裹既有已验证逻辑） */
    public interface Hooks {
        void probeSelf5555Async();              // 真实 CNXN 全握手，完成后 postEvent(PROBE_RESULT, Boolean)
        void startBleScan();
        void stopBleScan();
        void requestJumpHotspotViaGatt();       // 双层判定选 :prov → GATT 写 → read 轮询 0002
        void connectHotspotAndSolidify();       // suggestion 连入 + adbwifi 翻转 + 端口发现 + 固化
        void unregisterHotspotCallbackSafely();
        void disconnectP2pSafely();             // cancelConnect + 兜底 removeGroup（幂等）
        void connectP2pGoNative();              // NativeP2pConnector（清持久群→轮询→Builder 直连）
        void launchCarLinkServerAndHeartbeat(); // CLI 契约拉起 + 三级心跳（失败→RUNTIME_5555_LOST）
        void killServerProcessSafely();         // pkill -f com.carlink.server.Main
        void resetWifiStack();                  // 【改造 2-3】svc wifi disable/enable 驱动级冷复位（经 5555 shell）
        boolean isJumpDisabled();               // 【doc/56 指令 1】跳板灰度开关（true=纯直连，永不降级跳板）
        void onNeedPairing();                   // 【doc/55 H5】进入 H_NEED_PAIRING 时引导配对 UI（通知/弹框）
    }

    private final Context context;
    private final Hooks hooks;
    private final HandlerThread fsmThread;
    private final Handler fsmHandler;
    private State currentState = State.H_INIT_PROBE;
    private boolean is5555Solidified = false;
    private volatile long lastP2pFailTs; // 【DT50-13】P2P 失败时刻：H_BLE_SCANNING 冷却 3s 内忽略新命中
    private int p2pFailStreak; // 【改造 2-3】连续 join 失败计数：3 次 → svc wifi 驱动级冷复位
    private volatile boolean isRemoteMicActive = false; // 【4A-4/Q-J】0xF1 影子布尔：仅记录不迁移，H_STREAMING 退出即复位
    private final Runnable watchdogTask = () -> postEvent(EventType.WATCHDOG_TIMEOUT, null);

    public HostStateMachine(Context context, Hooks hooks) {
        this.context = context.getApplicationContext();
        this.hooks = hooks;
        this.fsmThread = new HandlerThread("HostStateMachineThread");
        this.fsmThread.start();
        this.fsmHandler = new Handler(fsmThread.getLooper());
    }

    public Handler getFsmHandler() { return fsmHandler; }
    public State getCurrentState() { return currentState; }
    public boolean is5555Solidified() { return is5555Solidified; }

    /** 【4A-4/Q-J】0xF1 影子布尔：仅记录（绝不调用 postEvent——4-4 FSM 隔离验收）。 */
    public void setRemoteMicActive(boolean v) {
        isRemoteMicActive = v;
    }

    public boolean isRemoteMicActive() {
        return isRemoteMicActive;
    }

    /** 【AXIOM-0 + Q9 守卫】任何执行 adb_wifi_enabled 写入/端口扫描的方法入口必须先过此校验 */
    public boolean assertCanActivateAdbWifi(boolean isConnectedToCarLinkLoh) {
        if (currentState == State.H_P2P_CONNECTING || currentState == State.H_STREAMING) {
            Log.e(TAG, "【AXIOM-0 拦截】禁止在 DIRECT/GO 数据面上下文中激活 adbwifi");
            return false;
        }
        if (isConnectedToCarLinkLoh
                && (currentState == State.H_JUMP_SOLIDIFYING || currentState == State.H_PROVISIONING)) {
            return true;
        }
        if ((context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) { // 仅调试构建允许 STA 前置激活快捷路径（Q9）
            SharedPreferences sp = context.getSharedPreferences("carlink_prefs", Context.MODE_PRIVATE);
            return sp.getBoolean("allowStaActivation", false);
        }
        return false;
    }

    public void postEvent(EventType type, Object payload) {
        fsmHandler.post(() -> handleEvent(new Event(type, payload)));
    }

    private void handleEvent(Event event) {
        Log.d(TAG, "State=" + currentState + " <- Event=" + event.type);
        Diag.bp("FSM.EVT", event.type + " @" + currentState + (event.payload != null ? " payload=" + event.payload : ""));
        switch (currentState) {
            case H_INIT_PROBE:
                if (event.type == EventType.START) {
                    armWatchdog(3000);              // 【DT50-12】3s 视为 false
                    hooks.probeSelf5555Async();
                } else if (event.type == EventType.PROBE_RESULT || event.type == EventType.WATCHDOG_TIMEOUT) {
                    is5555Solidified = Boolean.TRUE.equals(event.payload);
                    transitionTo(State.H_BLE_SCANNING);
                }
                break;

            case H_BLE_SCANNING:
                if (event.type == EventType.PROBE_RESULT) {      // 【E7】重入探测刷新标志
                    is5555Solidified = Boolean.TRUE.equals(event.payload);
                } else if (event.type == EventType.HOTSPOT_CREDS_READY) {
                    // 【2026-12-09 修复】看门狗竞态：GATT 链 16s > 旧看门狗 10s，bounce 回
                    // 扫描后凭证才到手（21:12 实测）——凭证本身有效，直接进固化，不得丢弃
                    Diag.bp("竞态修复", "晚到热点凭证 @H_BLE_SCANNING → H_JUMP_SOLIDIFYING");
                    transitionTo(State.H_JUMP_SOLIDIFYING);
                } else if (event.type == EventType.BLE_ADV_HIT) {
                    byte advState = (byte) event.payload;
                    if (advState == Protocol.BLE_ADV_STATE_CREATING) {
                        Diag.bp("R2.勿扰", "adv State=0x00（车机建群中）静默等待");
                        return;                // 射频切频勿扰期严格丢弃
                    }
                    if (System.currentTimeMillis() - lastP2pFailTs < 3000) {
                        // 【2026-12-09 修正】fsmContinuous 模式下命中不停扫——扫描持续运行，
                        // 冷却期无需重启（重启会造成 BLE 节流耗尽→扫描静默死亡，02:48 实测）
                        Diag.bp("R9-DT50-13.冷却", "P2P 失败后 <3s，忽略紧邻命中（扫描持续运行）");
                        return;
                    }
                    if (!is5555Solidified) {
                        // 【doc/31 主链重构 2026-12-09】未固化 → **直连优先**（H_P2P_CONNECTING
                        // 的直连链：wifi suggestion + toggle + 发现 + TLS 固化）；
                        // 连续 2 次直连失败（p2pFailStreak≥2）才降级跳板（B-2 救援）。
                        // 【doc/56 指令 1】jumpDisabled=true（默认灰度）→ 永不降级跳板
                        if (hooks.isJumpDisabled() || p2pFailStreak < 2) {
                            Diag.bp("B-2R", "未固化 → 直连优先（H_P2P_CONNECTING：wifi suggestion+toggle+固化），"
                                    + "streak=" + p2pFailStreak + (hooks.isJumpDisabled() ? "（jumpDisabled 灰度）" : ""));
                            transitionTo(State.H_P2P_CONNECTING);
                        } else {
                            Diag.bp("B-2", "直连失败×" + p2pFailStreak + " → 降级跳板 H_JUMP_REQ_HOTSPOT（救援）");
                            transitionTo(State.H_JUMP_REQ_HOTSPOT);
                        }
                    } else if (advState == Protocol.BLE_ADV_STATE_GO_READY) {
                        Diag.bp("B-3", "5555 已固化 → H_P2P_CONNECTING（场景B 步3，原生直连）");
                        transitionTo(State.H_P2P_CONNECTING);
                    }
                    // advState==0x02（热点残态）：走 JUMP_REQ 重发 hotspot_open，车机幂等
                }
                break;

            case H_JUMP_REQ_HOTSPOT:
                if (event.type == EventType.HOTSPOT_CREDS_READY) {
                    transitionTo(State.H_JUMP_SOLIDIFYING);
                } else if (event.type == EventType.WATCHDOG_TIMEOUT) {
                    // 【doc/31 主链重构 2026-12-09】跳板失败（守卫拒/凭证空）→ p2pFailStreak
                    // 归零——跳板救援失败后给直连新机会（交替节拍：直连×2 → 跳板×1 → …），
                    // 防止"跳板失败后永远跳板"的路径锁死（12:07-12:12 实测）
                    Diag.bp("B-2.超时", "跳板窗口失败 → 回扫描（streak 归零，下一命中回直连）");
                    p2pFailStreak = 0;
                    transitionTo(State.H_BLE_SCANNING);
                }
                break;

            case H_JUMP_SOLIDIFYING:
                if (event.type == EventType.NEED_PROVISIONING) {
                    transitionTo(State.H_PROVISIONING);
                } else if (event.type == EventType.SOLIDIFY_SUCCESS) {
                    is5555Solidified = true;
                    armWatchdog(10_000); // 【MINOR-E】固化成功重挂卸载窗口看门狗（防 105s 残余打断五步）
                } else if (event.type == EventType.OFFLOAD_COMPLETED) {
                    transitionTo(State.H_BLE_SCANNING);
                } else if (event.type == EventType.WATCHDOG_TIMEOUT) {
                    hooks.unregisterHotspotCallbackSafely();
                    transitionTo(State.H_BLE_SCANNING);
                }
                break;

            case H_PROVISIONING:
                if (event.type == EventType.PROVISIONING_DONE) {
                    transitionTo(State.H_JUMP_SOLIDIFYING);
                } else if (event.type == EventType.WATCHDOG_TIMEOUT) { // 【E5】630s 软超时
                    Log.w(TAG, "H_PROVISIONING 630s 软超时，退回扫描");
                    hooks.unregisterHotspotCallbackSafely();
                    transitionTo(State.H_BLE_SCANNING);
                }
                break;

            case H_P2P_CONNECTING:
                if (event.type == EventType.P2P_READY) {
                    p2pFailStreak = 0; // 成功归零
                    transitionTo(State.H_STREAMING);
                } else if (event.type == EventType.NEED_PAIRING) {
                    // 【doc/55 H5 修复 / doc/56 指令 3】已连上 GO 但 adbd 未信任证书 →
                    // 锁定 H_NEED_PAIRING：保持 GO 网络在线供用户输入 6 位配对码，
                    // 严禁 disconnectP2pSafely（原缺陷：异常走 return false → LINK_LOST
                    // 拆网 → 配对窗口被打断的死循环根源）
                    Diag.bp("FSM.配对锁定", "NEED_PAIRING @H_P2P_CONNECTING → 保持 GO 网络，引导 6 位码配对");
                    transitionTo(State.H_NEED_PAIRING);
                } else if (event.type == EventType.WATCHDOG_TIMEOUT || event.type == EventType.LINK_LOST) {
                    lastP2pFailTs = System.currentTimeMillis(); // 【DT50-13】3s 冷却锚点
                    p2pFailStreak++;
                    hooks.disconnectP2pSafely(); // 【REG-C 修正】防在途 connect 迟到建群与扫描态碰撞
                    if (p2pFailStreak >= 4) {
                        // 【改造 2-3】持续失败 → 5555 shell 驱动级冷复位（阈值 3→4：跳板降级占用 2~3）
                        Diag.bp("改造2-3.驱动复位", "连续 " + p2pFailStreak + " 次 join 失败 → svc wifi 冷复位");
                        hooks.resetWifiStack();
                        p2pFailStreak = 0;
                    }
                    transitionTo(State.H_BLE_SCANNING);
                }
                break;

            case H_NEED_PAIRING:
                if (event.type == EventType.PAIRING_DONE) {
                    // 【doc/56 指令 3】6 位码配对成功 → 重走直连固化（GO 网络全程在线，
                    // 秒级完成 tcpip:5555 固化 → SHELL → P2P_READY）
                    Diag.bp("FSM.配对完成", "PAIRING_DONE → H_P2P_CONNECTING（继续固化与入网）");
                    transitionTo(State.H_P2P_CONNECTING);
                } else if (event.type == EventType.LINK_LOST || event.type == EventType.WATCHDOG_TIMEOUT) {
                    // 仅 GO 真正断开（LINK_LOST）或 300s 兜底超时才退扫描；
                    // 配对期间的链路失败事件已由 goDirectConnectChain 三态返回拦截（不上抛）
                    Diag.bp("FSM.配对退出", event.type + " @H_NEED_PAIRING → 回扫描");
                    hooks.disconnectP2pSafely();
                    transitionTo(State.H_BLE_SCANNING);
                }
                break;

            case H_STREAMING:
                if (event.type == EventType.RUNTIME_5555_LOST) {  // 【E7】仅入口拉起失败触发
                    Diag.bp("E7.5555失效", "server 拉起失败 → 拆链退扫描（5555 固化标志保留）");
                    // 【doc/27 2026-12-08】不再清 is5555Solidified——server 拉起失败 ≠ 5555 未固化
                    //（清标志会让回扫描后 BLE_ADV_HIT 全走 B-2 跳板请求，而车机 GO 守卫拒绝
                    //  LOH → A-4b 跳板请求死锁循环，16:10-16:13 实测）。5555 真失效时
                    //  H_BLE_SCANNING 的 PROBE_RESULT 重入探测会刷新标志为 false 自然降级。
                    lastP2pFailTs = System.currentTimeMillis();
                    hooks.killServerProcessSafely();
                    hooks.disconnectP2pSafely();
                    transitionTo(State.H_BLE_SCANNING);
                } else if (event.type == EventType.LINK_LOST || event.type == EventType.WATCHDOG_TIMEOUT) {
                    Diag.bp("STREAM.断链", event.type + " → killServer + 拆链退扫描");
                    lastP2pFailTs = System.currentTimeMillis();
                    hooks.killServerProcessSafely();
                    hooks.disconnectP2pSafely();                  // 幂等保护
                    transitionTo(State.H_BLE_SCANNING);
                }
                break;
        }
    }

    private void transitionTo(State next) {
        cancelWatchdog();
        // 【4A-4/Q-J】影子复位单点收口：H_STREAMING 任何出口（LINK_LOST/RUNTIME_5555_LOST/
        // WATCHDOG_TIMEOUT 及未来新增）必经此处——断链重拉后 isRemoteMicActive 自动复位
        // false（doc/41 验收 4-3，FSM 日志锚点）。0xF1 本身不走事件、不触发迁移（4-4）。
        if (currentState == State.H_STREAMING && isRemoteMicActive) {
            isRemoteMicActive = false;
            Diag.bp("4A-4.影子复位", "H_STREAMING 退出 → isRemoteMicActive=false（断链兜底）");
        }
        Log.i(TAG, "Transition: " + currentState + " -> " + next);
        Diag.bp("FSM.T", currentState + " -> " + next);
        currentState = next;
        onEnter(next);
    }

    private void onEnter(State state) {
        switch (state) {
            case H_BLE_SCANNING:
                hooks.probeSelf5555Async();  // 【E7】每次重入廉价重探测
                hooks.startBleScan();
                break;
            case H_JUMP_REQ_HOTSPOT:
                hooks.stopBleScan();
                // 【2026-12-09 修订】10s 实测不足（MTK GATT 链 16s）→ 30s
                armWatchdog(30_000);
                hooks.requestJumpHotspotViaGatt();
                break;
            case H_PROVISIONING:
                armWatchdog(630_000);        // 【E5】600s 窗口 + 30s 余量
                break;
            case H_JUMP_SOLIDIFYING:
                armWatchdog(200_000);        // 【M2 二版】8 轮 × ~22.5s ≈ 180s + 余量（扫描预算加大后）
                hooks.connectHotspotAndSolidify();
                break;
            case H_P2P_CONNECTING:
                hooks.stopBleScan();
                // 【实测修订 2026-12-07】v3 关联全链 ~12s + SSID 校验/黑名单轮转预算
                //（办公室打印机等干扰源：每候选 connect+IP 超时 ~18s，收敛 ≤3 轮）
                armWatchdog(90_000);
                hooks.connectP2pGoNative();
                break;
            case H_NEED_PAIRING:
                // 【doc/55 H5】保持 GO Wi-Fi 连接，引导用户配对（5 分钟充裕窗口；
                // 链路失败事件由 goDirectConnectChain 三态返回拦截，不会误踢出本态）
                armWatchdog(300_000);
                hooks.onNeedPairing();
                break;
            case H_STREAMING:
                if (isRemoteMicActive) { // 【4A-4/Q-J】断链重拉防御性复位（与 transitionTo 出口收口双保险）
                    isRemoteMicActive = false;
                    Diag.bp("4A-4.影子复位", "H_STREAMING 进入防御性复位 isRemoteMicActive=false");
                }
                hooks.launchCarLinkServerAndHeartbeat();
                break;
            default:
                break;
        }
    }

    private void armWatchdog(long delayMs) {
        cancelWatchdog();
        Diag.bp("WD.ARM", currentState + " " + delayMs + "ms");
        fsmHandler.postDelayed(watchdogTask, delayMs);
    }

    private void cancelWatchdog() {
        fsmHandler.removeCallbacks(watchdogTask);
    }

    public void start() {
        postEvent(EventType.START, null);
    }
}
