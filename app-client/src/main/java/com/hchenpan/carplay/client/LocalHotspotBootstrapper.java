package com.hchenpan.carplay.client;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 局部热点射频预热器——专家兜底方案（2026-12-03，联调基建）：
 * Android 11+ 纯应用层静默拉起 LocalOnlyHotspot（零弹窗、无需系统签名、不耗流量），
 * 用于无外部路由器时唤醒 MTK 射频基带/激活国家码（固件 HAL 硬限制的兜底），
 * 热点关闭后立即重试正式 P2P 建群（此时驱动已激活）。
 * 前置权限：CHANGE_WIFI_STATE + ACCESS_FINE_LOCATION（车机 Manifest 均已有）+ 前台服务。
 */
public final class LocalHotspotBootstrapper {
    private static final String TAG = "HotspotBootstrap";

    public interface Callback {
        void onHotspotReady(String ssid, String passphrase);

        void onFailed(int reason);
    }

    private final WifiManager wifiManager;
    private volatile WifiManager.LocalOnlyHotspotReservation currentReservation;

    public LocalHotspotBootstrapper(Context context) {
        this.wifiManager = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
    }

    @SuppressLint("MissingPermission")
    public void startBootstrapHotspot(Callback callback) {
        Diag.event("hotspot", "startBootstrapHotspot() 发起 LocalOnlyHotspot 拉起");
        stopBootstrapHotspot();
        try {
            // 2026-12-04 终版：随机凭证 + GO 网络 TCP 回推（SoftApConfiguration.Builder 为
            // SystemApi 编译不可见；凭证传输通道已改 TCP，随机凭证无碍，蓝牙只传标志位）
            wifiManager.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                    currentReservation = reservation;
                    String ssid = "";
                    String password = "";
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            SoftApConfiguration config = reservation.getSoftApConfiguration();
                            if (config != null) {
                                ssid = config.getSsid();
                                password = config.getPassphrase();
                            }
                        } else if (reservation.getWifiConfiguration() != null) {
                            ssid = reservation.getWifiConfiguration().SSID;
                            password = reservation.getWifiConfiguration().preSharedKey;
                        }
                    } catch (Exception ignored) {
                    }
                    Log.i(TAG, "局部预热热点已静默拉起: SSID=" + ssid);
                    Diag.event("hotspot", "LocalOnlyHotspot 就绪 ssid=" + ssid);
                    if (callback != null) {
                        callback.onHotspotReady(ssid, password);
                    }
                }

                @Override
                public void onStopped() {
                    Log.i(TAG, "局部预热热点已关闭");
                    currentReservation = null;
                }

                @Override
                public void onFailed(int reason) {
                    Log.e(TAG, "局部预热热点启动失败, reason=" + reason);
                    Diag.event("hotspot", "LocalOnlyHotspot 失败 reason=" + reason);
                    if (callback != null) {
                        callback.onFailed(reason);
                    }
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (Exception e) {
            Log.e(TAG, "调用 startLocalOnlyHotspot 异常", e);
            Diag.event("hotspot", "调用异常: " + e);
            if (callback != null) {
                callback.onFailed(-1);
            }
        }
    }

    public void stopBootstrapHotspot() {
        Diag.event("hotspot", "stopBootstrapHotspot() had="
                + (currentReservation != null));
        WifiManager.LocalOnlyHotspotReservation res = currentReservation;
        if (res != null) {
            try {
                res.close();
                Diag.event("hotspot", "Reservation closed（射频已激活）");
            } catch (Exception ignored) {
            }
            currentReservation = null;
        }
    }
}
