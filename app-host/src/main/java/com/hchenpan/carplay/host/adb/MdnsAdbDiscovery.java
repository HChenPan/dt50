package com.hchenpan.carplay.host.adb;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 原生 mDNS(DNS-SD) 发现本机 adbd（doc/13 1.4b 修订版，doc/00 v6 #31）。
 *
 * 为什么不用 NsdManager：Android 14+ 对 _adb-tls-* 特权服务强制走 NsdPickerActivity 同意流，
 * 且本机 adbd 服务被系统排除在 picker 之外（空列表无限转圈，真机实证）——NsdManager 路线死路。
 * 本类直接组播 DNS-SD 查询 224.0.0.251:5353 并解析 PTR/SRV/A 记录，不经系统 NsdService，零弹框。
 * 协议与 scrcpy PC 端 `adb mdns` 同源（adbd 经 openscreen 注册标准 DNS-SD）。
 */
public final class MdnsAdbDiscovery {

    private static final String TAG = "MdnsAdbDiscovery";
    private static final InetAddress MDNS_GROUP;
    private static final int MDNS_PORT = 5353;
    private static final long TIMEOUT_MS = 6000;

    public static final String TYPE_CONNECT = "_adb-tls-connect._tcp";
    public static final String TYPE_PAIRING = "_adb-tls-pairing._tcp";

    static {
        InetAddress addr;
        try {
            addr = InetAddress.getByName("224.0.0.251");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
        MDNS_GROUP = addr;
    }

    public interface Callback {
        void onResolved(String host, int port);

        void onFailed(String reason);
    }

    private final Context context;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public MdnsAdbDiscovery(Context context) {
        this.context = context.getApplicationContext();
    }

    /** 单次查询（阻塞 ~TIMEOUT_MS，内部起线程）。取首个命中的 host:port。 */
    public synchronized void discover(String serviceType, Callback callback) {
        discover(serviceType, null, callback);
    }

    /**
     * 带网络绑定的单次查询（2026-12-04 专家 Q4 修正版）：
     * mdnsd 绑 0.0.0.0:5353 但排除 lo——loopback 单播大概率被丢弃（实测三路中 loopback
     * 从未命中）。手机存在多网络（蜂窝默认+热点次级）时，组播包默认走蜂窝网卡根本到不了
     * wlan0 —— bindNetwork 强制走热点网络 + setNetworkInterface(wlan0) 双保险。
     *
     * @param bindNet 绑定网络（连热点后的 Network；null = 不绑定，兼容旧调用）
     */
    public synchronized void discover(String serviceType, android.net.Network bindNet, Callback callback) {
        if (!running.compareAndSet(false, true)) {
            callback.onFailed("已有发现任务进行中");
            return;
        }
        new Thread(() -> {
            WifiManager.MulticastLock lock = null;
            try {
                // 组播接收在某些 ROM 需持锁（QM 单播响应则不依赖）；CHANGE_WIFI_MULTICAST_STATE 已声明
                WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    lock = wm.createMulticastLock(TAG);
                    lock.setReferenceCounted(false);
                    lock.acquire();
                }
                try (MulticastSocket socket = new MulticastSocket()) {
                    // 专家 Q4：绑定热点网络——否则组播默认走蜂窝/默认网络，wlan0 发不出去
                    if (bindNet != null) {
                        try {
                            bindNet.bindSocket(socket);
                            Diag.event("mdns", "查询 socket 已绑热点网络 " + bindNet);
                        } catch (Exception e) {
                            Diag.event("mdns", "bindSocket 失败（继续无绑定探测）: " + e);
                        }
                    }
                    socket.setSoTimeout(500);
                    try {
                        socket.joinGroup(MDNS_GROUP);
                    } catch (Exception ignored) {
                    }
                    // Q4：组播出口固定 wlan0（热点网络接口），防多网卡选错出口
                    try {
                        java.util.Enumeration<java.net.NetworkInterface> nis =
                                java.net.NetworkInterface.getNetworkInterfaces();
                        while (nis.hasMoreElements()) {
                            java.net.NetworkInterface ni = nis.nextElement();
                            if (ni.isUp() && !ni.isLoopback() && ni.getName().startsWith("wlan")) {
                                socket.setNetworkInterface(ni);
                                break;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    byte[] query = buildQuery(serviceType);
                    // 双路探测（Q4 修正：loopback 单播被 mdnsd 丢弃，废）：
                    // 组播（绑网络+wlan0 出口）+ wlan0 IP 单播（绕 SELinux 组播 EPERM 的路径）
                    java.util.List<InetSocketAddress> targets = new java.util.ArrayList<>();
                    targets.add(new InetSocketAddress(MDNS_GROUP, MDNS_PORT));
                    String wlanIp = discoverLocalIp();
                    if (wlanIp != null) {
                        targets.add(new InetSocketAddress(wlanIp, MDNS_PORT));
                    }
                    for (InetSocketAddress t : targets) {
                        try {
                            socket.send(new DatagramPacket(query, query.length, t));
                        } catch (Exception e) {
                            Log.d(TAG, "send " + t + " -> " + e.getMessage());
                        }
                    }
                    Thread.sleep(300);
                    for (InetSocketAddress t : targets) {
                        try {
                            socket.send(new DatagramPacket(query, query.length, t));
                        } catch (Exception ignored) {
                        }
                    }

                    long deadline = System.currentTimeMillis() + TIMEOUT_MS;
                    byte[] buf = new byte[4096];
                    while (System.currentTimeMillis() < deadline) {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        try {
                            socket.receive(pkt);
                        } catch (SocketTimeoutException e) {
                            continue;
                        }
                        String[] resolved = parseResponse(pkt.getData(), pkt.getLength(), serviceType);
                        if (resolved != null) {
                            Log.i(TAG, "mDNS 命中: " + resolved[0] + ":" + resolved[1] + " (" + serviceType + ")");
                            callback.onResolved(resolved[0], Integer.parseInt(resolved[1]));
                            return;
                        }
                    }
                    callback.onFailed("超时未发现 " + serviceType + "（无线调试/配对对话框是否开启？）");
                }
            } catch (Exception e) {
                Log.e(TAG, "mDNS 查询失败", e);
                callback.onFailed("mDNS 查询异常: " + e.getMessage());
            } finally {
                if (lock != null) {
                    try {
                        lock.release();
                    } catch (Exception ignored) {
                    }
                }
                running.set(false);
            }
        }, "mdns-discovery").start();
    }

    // ── DNS-SD 报文 ──

    /** 取 wlan0 等非回环 IPv4 地址（单播查询目标） */
    private static String discoverLocalIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis = java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                java.util.Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a.getAddress().length == 4) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 构造标准 DNS query：PTR _adb-tls-connect._tcp.local IN */
    private static byte[] buildQuery(String serviceType) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeU16(out, 0x1a2b);   // id（任意）
        writeU16(out, 0x0000);   // flags: 标准查询
        writeU16(out, 1);        // qdcount
        writeU16(out, 0);        // ancount
        writeU16(out, 0);        // nscount
        writeU16(out, 0);        // arcount
        // question: _adb-tls-connect._tcp.local
        writeName(out, serviceType + ".local");
        writeU16(out, 12);       // PTR
        writeU16(out, 1);        // IN
        return out.toByteArray();
    }

    /**
     * 解析 mDNS 响应：在 answers 中找该 serviceType 的 PTR/SRV + A 记录。
     * @return [host, port] 或 null
     */
    private static String[] parseResponse(byte[] data, int len, String serviceType) {
        try {
            int off = 0;
            int flags = u16(data, off + 2);
            if ((flags & 0x8000) == 0) {
                return null; // 非 response
            }
            int qd = u16(data, off + 4);
            int an = u16(data, off + 6);
            off = 12;
            for (int i = 0; i < qd; i++) {
                off = skipName(data, off);
                off += 4;
            }
            String srvTarget = null;
            int srvPort = -1;
            String srvOwner = null;
            String ip = null;

            for (int i = 0; i < an && off < len; i++) {
                int[] nameEnd = new int[1];
                String name = readName(data, off, nameEnd);
                off = nameEnd[0];
                int type = u16(data, off);
                // int clazz = u16(data, off + 2);
                int rdLen = u16(data, off + 8);
                int rd = off + 10;

                if (type == 12 && name.toLowerCase().endsWith(serviceType.toLowerCase() + ".local")) {
                    int[] ptrEnd = new int[1];
                    String instance = readName(data, rd, ptrEnd);
                    srvOwner = instance; // instance._adb-tls-connect._tcp.local
                    // PTR 通常是同包 SRV 的预告，记录 instance 名供 SRV 匹配
                } else if (type == 33 && name.toLowerCase().endsWith(serviceType.toLowerCase() + ".local")) {
                    srvPort = u16(data, rd + 4);
                    int[] tEnd = new int[1];
                    srvTarget = readName(data, rd + 6, tEnd);
                    srvOwner = name;
                } else if (type == 1 && rdLen == 4 && srvTarget != null
                        && name.equalsIgnoreCase(srvTarget)) {
                    ip = (data[rd] & 0xFF) + "." + (data[rd + 1] & 0xFF) + "."
                            + (data[rd + 2] & 0xFF) + "." + (data[rd + 3] & 0xFF);
                }
                off = rd + rdLen;
            }

            if (srvPort > 0 && ip != null) {
                return new String[]{ip, String.valueOf(srvPort)};
            }
            // A 记录与 SRV 不在同一包（常见）：先返回 target 解析由下一包补全 —— 简化：缓存于重试
            if (srvPort > 0 && srvTarget != null) {
                // target 通常是 REDMI-XXXX.local 形式；A 记录往往同包或紧随。此处交由上层超时兜底
                Log.d(TAG, "SRV 命中(缺A): " + srvOwner + " port=" + srvPort + " target=" + srvTarget);
            }
            return null;
        } catch (Exception e) {
            Log.d(TAG, "解析异常（忽略本包）: " + e.getMessage());
            return null;
        }
    }

    private static String baseHost(String fqdn) {
        int dot = fqdn.indexOf('.');
        return dot < 0 ? fqdn : fqdn.substring(0, dot);
    }

    private static void writeName(ByteArrayOutputStream out, String fqdn) {
        for (String label : fqdn.split("\\.")) {
            byte[] b = label.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        out.write(0);
    }

    /** 跳过 question 区的一个 name（含压缩指针），返回结束位置 */
    private static int skipName(byte[] data, int off) {
        return skipTo(data, off);
    }

    /** 跳过一个 name（含压缩指针），返回结束位置 */
    private static int skipTo(byte[] data, int off) {
        while (true) {
            int len = data[off] & 0xFF;
            if (len == 0) {
                return off + 1;
            }
            if ((len & 0xC0) == 0xC0) {
                return off + 2;
            }
            off += len + 1;
        }
    }

    /** 读取 name（处理压缩指针），nameEnd[0] 返回该 name 的结束偏移（相对本包） */
    private static String readName(byte[] data, int off, int[] nameEnd) {
        StringBuilder sb = new StringBuilder();
        int cur = off;
        boolean jumped = false;
        int end = off;
        int guard = 0;
        while (guard++ < 64) {
            int len = data[cur] & 0xFF;
            if (len == 0) {
                if (!jumped) {
                    end = cur + 1;
                }
                break;
            }
            if ((len & 0xC0) == 0xC0) {
                int ptr = ((len & 0x3F) << 8) | (data[cur + 1] & 0xFF);
                if (!jumped) {
                    end = cur + 2;
                    jumped = true;
                }
                cur = ptr;
                continue;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            sb.append(new String(data, cur + 1, len, java.nio.charset.StandardCharsets.UTF_8));
            cur += len + 1;
        }
        nameEnd[0] = end;
        return sb.toString();
    }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }
}
