package com.hchenpan.carplay.host.fsm;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.util.Log;

import com.hchenpan.carplay.host.adb.Diag;

import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 跳板固化后的带内确认与卸载五步时序（doc/22 §7.3，E4 已落实）。
 *
 * 五步铁律：①热点仍连通时带内发 hotspot_ready → ②移除 suggestion（严禁先注销回调）
 * → ③保持回调等 onLost（收到即撤销 3s 兜底）→ ④+500ms 射频冷却 → 注销回调
 * → ⑤3s 兜底（执行前校验 FSM 仍在 H_JUMP_SOLIDIFYING，防双触发二次迁移）。
 *
 * 接线点：胶图层的 NetworkCallback.onLost 必须调用 {@link OffloadHandle#notifyOnLostReceived()}。
 */
public class HotspotOffloadHelper {
    private static final String TAG = "HotspotOffload";

    public static class OffloadHandle {
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final Runnable fallbackTask;
        private final HostStateMachine fsm;
        private final ConnectivityManager cm;
        private final ConnectivityManager.NetworkCallback callback;

        OffloadHandle(HostStateMachine fsm, ConnectivityManager cm, ConnectivityManager.NetworkCallback callback) {
            this.fsm = fsm;
            this.cm = cm;
            this.callback = callback;
            this.fallbackTask = () -> {
                if (completed.compareAndSet(false, true)) {
                    // 【E4】兜底执行前校验状态机仍处于 H_JUMP_SOLIDIFYING（防正常路径迟到双触发）
                    if (fsm.getCurrentState() == HostStateMachine.State.H_JUMP_SOLIDIFYING) {
                        Diag.bp("R3.卸载⑤兜底", "3s 超时未收到 onLost → 强制释放（异常路径记录）");
                        Log.w(TAG, "3s 内未收到 onLost，触发兜底卸载释放");
                        try { cm.unregisterNetworkCallback(callback); } catch (Exception ignored) {}
                        fsm.postEvent(HostStateMachine.EventType.OFFLOAD_COMPLETED, null);
                    }
                }
            };
        }

        /**
         * 当 activeCallback 收到 onLost(Network) 时调用：立即撤销兜底 + 500ms 冷却 + 注销 + 完成事件。
         */
        public void notifyOnLostReceived() {
            if (completed.compareAndSet(false, true)) {
                Diag.bp("R3.卸载③onLost", "热点丢失确认 → 撤销兜底 + 500ms 冷却");
                fsm.getFsmHandler().removeCallbacks(fallbackTask); // 【E4】严格撤销兜底任务防双触发
                fsm.getFsmHandler().postDelayed(() -> {
                    try { cm.unregisterNetworkCallback(callback); } catch (Exception ignored) {}
                    fsm.postEvent(HostStateMachine.EventType.OFFLOAD_COMPLETED, null);
                }, 500);
            }
        }
    }

    public static OffloadHandle sendReadyAndOffload(Context context, Network hotspotNetwork,
                                                    List<WifiNetworkSuggestion> activeSuggestions,
                                                    ConnectivityManager.NetworkCallback activeCallback,
                                                    HostStateMachine fsm) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        WifiManager wifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);

        // 1. 热点仍连通时，经局域网网关 TCP 27186 带内通知（Socket 绑 Network 过 netd 隔离【DT50】）
        String gatewayIp = resolveGatewayIpv4(cm, hotspotNetwork);
        if (gatewayIp != null) {
            try (Socket socket = new Socket()) {
                hotspotNetwork.bindSocket(socket);
                socket.connect(new InetSocketAddress(gatewayIp, 27186), 1500);
                OutputStream os = socket.getOutputStream();
                // 【doc/28-O1 修复 2026-12-08】大写 HOTSPOT_DONE 对齐车机 GoKeepAliveEchoServer
                // 指令帧协议（首字节 'H' 0x48；原小写 "hotspot_ready\n" 被当普通字节回显，
                // 带内通道自此打通——车机 onHotspotDone → closeJumpHotspotAndGo 关热点重建 GO）
                os.write("HOTSPOT_DONE\n".getBytes(StandardCharsets.UTF_8)); // \n 必须转义【MINOR-F】
                os.flush();
                Diag.bp("R3.卸载①带内", "HOTSPOT_DONE → 网关 " + gatewayIp + ":27186"
                        + "（O1 修复后带内生效；0x0060 cmd=2 广播仍保留为双保险）");
                Log.i(HotspotOffloadHelper.class.getSimpleName(), "带内 HOTSPOT_DONE 已发送至网关: " + gatewayIp);
            } catch (Exception e) {
                Diag.bp("R3.卸载①带内", "发送异常（依赖 BLE 兜底）: " + e.getMessage());
                Log.w(TAG, "带内发送异常（依赖 BLE 兜底）: " + e.getMessage());
            }
        }

        // 2. 移除 suggestion，但保持 activeCallback 注册以接收 onLost
        if (wifiManager != null && activeSuggestions != null && !activeSuggestions.isEmpty()) {
            wifiManager.removeNetworkSuggestions(activeSuggestions);
        }

        // 3. 注册 3000ms 兜底定时器
        OffloadHandle handle = new OffloadHandle(fsm, cm, activeCallback);
        Diag.bp("R3.卸载②移除suggestion", "已移除跳板建议（保持回调等 onLost）+ 3s 兜底挂载");
        fsm.getFsmHandler().postDelayed(handle.fallbackTask, 3000);
        return handle;
    }

    private static String resolveGatewayIpv4(ConnectivityManager cm, Network network) {
        LinkProperties lp = cm.getLinkProperties(network);
        if (lp == null) return "192.168.43.1";
        for (RouteInfo route : lp.getRoutes()) {
            if (route.isDefaultRoute() && route.getGateway() instanceof Inet4Address) {
                return route.getGateway().getHostAddress();
            }
        }
        return "192.168.43.1";
    }
}
