package com.hchenpan.carplay.host.adb;
// ⚠ 弃用（doc/00 v6 #31）：Android 14+ NsdManager 发现 _adb-tls-* 特权服务强制走 NsdPickerActivity
// 且本机 adbd 服务被排除在 picker 外（空列表转圈，真机实证）——改用 MdnsAdbDiscovery（原生 DNS-SD 组播）。
// 保留本类仅作 NsdManager 行为对照参考。

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.util.Log;

import java.util.concurrent.Executor;

/**
 * NsdManager 发现本机 adbd（doc/13 1.4b）：
 * - _adb-tls-connect._tcp  无线调试常驻端口（每次开关/重启后变化 → 实时发现，不缓存）
 * - _adb-tls-pairing._tcp  配对端口（仅在系统"使用配对码配对设备"对话框打开期间注册）
 * 串行化：NsdManager 拒绝同类型并发发现（ScrcpyForAndroid 实证），busy 标志防重入。
 * 实测项 T2：解析出的 IP 是 127.0.0.1 还是 wlan0 地址（结果回填 doc/13 1.4b）。
 */
public final class NsdAdbDiscovery {

    public static final String TYPE_CONNECT = "_adb-tls-connect._tcp";
    public static final String TYPE_PAIRING = "_adb-tls-pairing._tcp";

    private static final String TAG = "NsdAdbDiscovery";

    public interface Callback {
        void onResolved(String host, int port);

        void onFailed(String reason);
    }

    private final NsdManager nsd;
    private volatile boolean busy;
    private volatile NsdManager.DiscoveryListener activeListener;

    public NsdAdbDiscovery(Context context) {
        this.nsd = (NsdManager) context.getApplicationContext().getSystemService(Context.NSD_SERVICE);
    }

    /** 单次发现并 resolve → 回调 host:port（回调在 NSD 线程，调用方自行切主线程） */
    public synchronized void discover(String serviceType, Callback callback) {
        if (busy) {
            callback.onFailed("已有发现任务进行中（NsdManager 不允许同类型并发）");
            return;
        }
        busy = true;

        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String type) {
                Log.d(TAG, "发现启动: " + type);
            }

            @Override
            public void onDiscoveryStopped(String type) {
            }

            @Override
            public void onStartDiscoveryFailed(String type, int errorCode) {
                busy = false;
                callback.onFailed("发现启动失败 code=" + errorCode);
            }

            @Override
            public void onStopDiscoveryFailed(String type, int errorCode) {
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                Log.d(TAG, "发现服务: " + info.getServiceName());
                resolve(info, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo i, int errorCode) {
                        releaseAndFail("resolve 失败 code=" + errorCode, callback);
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo i) {
                        release();
                        callback.onResolved(i.getHost().getHostAddress(), i.getPort());
                    }
                });
            }
        };
        try {
            activeListener = listener;
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (Exception e) {
            releaseAndFail("discoverServices 异常: " + e.getMessage(), callback);
        }
    }

    private void release() {
        busy = false;
        // 尽力停止发现，防句柄泄漏（失败不影响主流程）
        NsdManager.DiscoveryListener listener = activeListener;
        if (listener != null) {
            try {
                nsd.stopServiceDiscovery(listener);
            } catch (Exception ignored) {
            }
            activeListener = null;
        }
    }

    private void releaseAndFail(String reason, Callback callback) {
        release();
        callback.onFailed(reason);
    }

    private void resolve(NsdServiceInfo info, NsdManager.ResolveListener listener) {
        if (Build.VERSION.SDK_INT >= 34) {
            // Android 14+ 新重载（带 Executor）；app-host minSdk 34，直接走新版
            Executor executor = Runnable::run; // NSD 内部已有自己的线程域，直接复用
            nsd.resolveService(info, executor, listener);
        } else {
            nsd.resolveService(info, listener);
        }
    }
}
