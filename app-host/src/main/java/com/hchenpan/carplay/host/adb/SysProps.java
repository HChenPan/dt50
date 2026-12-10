package com.hchenpan.carplay.host.adb;

/**
 * Q-A（2026-12-06 专家终局方案）：SystemProperties 反射读取 adbd 端口属性——
 * 替代 mDNS 发现（specifier/热点网络组播实测全盲，Q4/Q-C 遗留）。
 *
 * 依据（doc/17 T1/T5 专家确认 + 本机 getprop -Z 实测）：
 *  - service.adb.tls.port / service.adb.tls.pairing.port 属 adbd_prop 上下文
 *    （本机 getprop -Z 实测 u:object_r:adbd_prop:s0，与 Android 11 AOSP 一致）；
 *    AOSP public/app.te 含 get_prop(appdomain, adbd_prop)——untrusted_app 可读（仅禁 set）。
 *  - 关闭无线调试时 adbd 置空字符串 ""（非 "0"）→ 判空须兼容两者。
 *  - pairing.port 仅在系统"配对码配对"弹窗打开期间存在（AdbPairingThread 退出即清）。
 */
public final class SysProps {

    private static volatile java.lang.reflect.Method getMethod;

    private SysProps() {
    }

    /** 反射读系统属性（hide 类）；任何异常返回 ""（与 SELinux 拒读行为一致，调用方按空处理） */
    public static String get(String name) {
        try {
            java.lang.reflect.Method m = getMethod;
            if (m == null) {
                synchronized (SysProps.class) {
                    if (getMethod == null) {
                        Class<?> c = Class.forName("android.os.SystemProperties");
                        getMethod = c.getMethod("get", String.class, String.class);
                    }
                    m = getMethod;
                }
            }
            return (String) m.invoke(null, name, "");
        } catch (Throwable t) {
            return "";
        }
    }

    /** 无线调试 TLS 连接端口（无线调试开启期间有效）；无效返回 -1 */
    public static int tlsPort() {
        return parsePort(get("service.adb.tls.port"));
    }

    /** 配对端口（仅系统配对码弹窗打开期间有效）；无效返回 -1 */
    public static int pairingPort() {
        return parsePort(get("service.adb.tls.pairing.port"));
    }

    /**
     * 轮询直到读到有效端口或超时（专家建议 200ms 采样间隔）。
     *
     * @return 有效端口（1024 < port <= 65535），超时返回 -1
     */
    public static int pollTlsPort(long timeoutMs) {
        return pollPort("service.adb.tls.port", timeoutMs);
    }

    public static int pollPairingPort(long timeoutMs) {
        return pollPort("service.adb.tls.pairing.port", timeoutMs);
    }

    private static int pollPort(String name, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        int samples = 0;
        while (System.currentTimeMillis() < deadline) {
            int p = parsePort(get(name));
            if (p > 0) {
                Diag.event("prop", "Q-A 轮询命中 " + name + "=" + p
                        + "（采样 " + samples + " 次）");
                return p;
            }
            samples++;
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                return -1;
            }
        }
        Diag.event("prop", "Q-A 轮询超时 " + name + "（采样 " + samples
                + " 次，值空/0=监听未起；持续空且已开启=疑 SELinux 拒读，抓 avc 定性）");
        return -1;
    }

    /** T1 专家判空规范：同时兼容 "" 与 "0"，1024 < port <= 65535 才有效 */
    private static int parsePort(String v) {
        try {
            int p = Integer.parseInt(v.trim());
            return (p > 1024 && p <= 65535) ? p : -1;
        } catch (Exception e) {
            return -1;
        }
    }
}
