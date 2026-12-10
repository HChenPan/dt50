package com.hchenpan.carplay.host.adb;

import android.util.Log;

import io.github.muntashirakon.adb.PairingConnectionCtx;

import java.nio.charset.StandardCharsets;

/**
 * 无线调试 6 位码配对（doc/13 1.4d，封装 vendor libadb PairingConnectionCtx = SPAKE2+）。
 * 前提：手机"使用配对码配对设备"对话框打开期间（_adb-tls-pairing._tcp 才注册）。
 * 配对成功后 adbd 永久信任本应用证书，此后 LocalAdbClient 静默自连（无需再次配对）。
 */
public final class PairingFlow {

    private static final String TAG = "PairingFlow";
    private static final String DEVICE_LABEL = "ivi-mirror-host";

    public interface Callback {
        void onSuccess();

        void onFailure(String friendlyReason);
    }

    private PairingFlow() {
        // static-only
    }

    /** 后台线程执行配对（阻塞秒级）；回调可能来自工作线程，调用方自行切主线程 */
    public static void pair(String host, int port, String pairingCode, AdbKeyManager.AdbCredentials credentials,
                            Callback callback) {
        new Thread(() -> {
            try {
                pairSync(host, port, pairingCode, credentials);
                callback.onSuccess();
            } catch (Exception e) {
                Log.e(TAG, "配对失败", e);
                callback.onFailure(friendly(e));
            }
        }, "adb-pairing").start();
    }

    /** P15（2026-12-06）：同步配对（供重试环直接调用）；失败抛异常（friendly 消息在 cause 链） */
    public static void pairSync(String host, int port, String pairingCode,
                                AdbKeyManager.AdbCredentials credentials) throws Exception {
        String code = pairingCode == null ? "" : pairingCode.trim();
        if (code.isEmpty()) {
            throw new IllegalArgumentException("配对码为空");
        }
        Log.i(TAG, "开始配对 " + host + ":" + port);
        PairingConnectionCtx ctx = new PairingConnectionCtx(
                host, port, code.getBytes(StandardCharsets.UTF_8),
                credentials.privateKey, credentials.certificate, DEVICE_LABEL);
        try {
            ctx.start();
        } finally {
            ctx.close();
        }
        Log.i(TAG, "配对成功 " + host + ":" + port);
    }

    /** 错误消息友好化（xlzhen AdbPairingHelper 同款映射） */
    private static String friendly(Exception e) {
        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        if (msg.contains("Connection refused") || msg.contains("ECONNREFUSED") || msg.contains("connect failed")) {
            return "连接被拒（端口 " + msg.replaceAll(".*:", "") + "）——请确认手机'使用配对码配对设备'对话框已打开且未超时";
        }
        if (msg.contains("bad_record_mac") || msg.contains("decryption failed") || msg.contains("closed with errors")) {
            return "配对码错误或已过期，请重新获取";
        }
        if (msg.contains("timeout") || msg.contains("ETIMEDOUT")) {
            return "连接超时——请确认对话框打开期间尽快输入配对码";
        }
        return "配对失败: " + msg;
    }
}
