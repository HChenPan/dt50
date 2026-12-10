package com.hchenpan.carplay.host.fsm;

import android.annotation.SuppressLint;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collection;

/**
 * 安全精准清理 DIRECT- 持久群（doc/22 §7.4，E6 勘误已落实）。
 * 防 v3 connect reason=0（同名持久群冲突，Step B ② 实锤），且不误删用户其他车联配置。
 * Android 14+ 反射受限时 try-catch 优雅降级放行。
 *
 * 注意：common 为纯 Java 模块（无 Android SDK），本类随 Android 端各自持有副本
 * （app-host / app-client 同款，与 Diag 同模式）；改动需双端同步。
 */
public final class P2pGroupCleaner {
    private static final String TAG = "P2pGroupCleaner";

    private P2pGroupCleaner() {}

    /**
     * 安全清理历史 DIRECT- 开头的持久群组。
     * @param handler 用于异步删除后的落盘缓冲延时（可传 null，此时立即回调）
     * @param onDone  清理完成回调（无论是否实际删除）
     */
    @SuppressLint("MissingPermission")
    public static void cleanDirectPersistentGroupsSafely(WifiP2pManager manager, WifiP2pManager.Channel channel,
                                                         Handler handler, Runnable onDone) {
        if (manager == null || channel == null) {
            if (onDone != null) onDone.run();
            return;
        }
        // 【E6】no-op ActionListener 防 AOSP 内部 null-listener NPE
        WifiP2pManager.ActionListener noOpListener = new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {}
            @Override public void onFailure(int reason) {}
        };
        try {
            Class<?> listenerClass = Class.forName("android.net.wifi.p2p.WifiP2pManager$PersistentGroupInfoListener");
            Method requestMethod = WifiP2pManager.class.getMethod("requestPersistentGroupInfo",
                    WifiP2pManager.Channel.class, listenerClass);
            Method deleteMethod = WifiP2pManager.class.getMethod("deletePersistentGroup",
                    WifiP2pManager.Channel.class, int.class, WifiP2pManager.ActionListener.class);
            Method getNetworkIdMethod = WifiP2pGroup.class.getMethod("getNetworkId");

            Object listenerProxy = Proxy.newProxyInstance(listenerClass.getClassLoader(),
                    new Class<?>[]{listenerClass}, (proxy, method, args) -> {
                        boolean deletedAny = false;
                        if ("onPersistentGroupInfoAvailable".equals(method.getName())
                                && args != null && args.length > 0 && args[0] != null) {
                            Method getGroupList = args[0].getClass().getMethod("getGroupList");
                            @SuppressWarnings("unchecked")
                            Collection<WifiP2pGroup> groups = (Collection<WifiP2pGroup>) getGroupList.invoke(args[0]);
                            if (groups != null) {
                                for (WifiP2pGroup group : groups) {
                                    String ssid = group.getNetworkName();
                                    // 精准过滤：仅清理 Wi-Fi Direct 标准前缀群组（防误删用户其他车联配置）
                                    if (ssid != null && ssid.startsWith("DIRECT-")) {
                                        int netId = (int) getNetworkIdMethod.invoke(group);
                                        Log.i(TAG, "清理残留 DIRECT 持久群: ssid=" + ssid + ", netId=" + netId);
                                        deleteMethod.invoke(manager, channel, netId, noOpListener);
                                        deletedAny = true;
                                    }
                                }
                            }
                        }
                        if (onDone != null) {
                            // 【E6】异步删除已下发时延迟 300ms，等 wpa_supplicant 落盘，
                            // 防与后续 discoverPeers/createGroup 竞态
                            if (deletedAny && handler != null) handler.postDelayed(onDone, 300);
                            else onDone.run();
                        }
                        return null;
                    });
            requestMethod.invoke(manager, channel, listenerProxy);
        } catch (Throwable t) {
            // Android 14~17 普通进程调用隐藏 API 抛 SecurityException —— 优雅降级放行
            Log.w(TAG, "持久群清理跳过（系统版本限制或无需清理）: " + t.getClass().getSimpleName());
            if (onDone != null) onDone.run();
        }
    }
}
