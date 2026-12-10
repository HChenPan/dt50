package com.hchenpan.carplay.host.adb;

import android.util.Log;

import com.hchenpan.carplay.host.adb.Diag;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 原生 Java mDNS 探针（doc/23 §3.2，L1 首选穿透层）：
 * 绕过 Android 系统 NsdManager 限制。
 * 核心技巧：DNS Question Class 置位 0x8000（QU - Unicast Response），
 * 迫使 adbd 内部 mDNS 服务直接以单播 UDP 回复端口，无视 LOH 组播隔离。
 * 发送顺序：lo 优先（本地 adbd 响应最快）→ wlan0 → 其余活跃网卡兜底。
 */
public final class RawMdnsProbe {
    private static final String TAG = "RawMdnsProbe";
    private static final String MDNS_GROUP_V4 = "224.0.0.251";
    private static final int MDNS_PORT = 5353;

    private RawMdnsProbe() {}

    public static List<Integer> queryAdbPorts(String serviceType, int timeoutMs) {
        Set<Integer> foundPorts = new LinkedHashSet<>();
        String fullDomain = serviceType.endsWith(".local") ? serviceType : (serviceType + ".local");
        byte[] queryPacket = buildDnsPtrQueryWithQu(fullDomain);
        long t0 = System.currentTimeMillis();
        // 【蓝图埋点】查询包自检：QU 标志位（QCLASS 0x8001）是否在包内——L1 穿透前提
        String quHex = String.format("0x%02X%02X",
                queryPacket[queryPacket.length - 2] & 0xFF, queryPacket[queryPacket.length - 1] & 0xFF);
        Diag.bp("L1.查询构造", "domain=" + fullDomain + " 包长=" + queryPacket.length
                + " QCLASS=" + quHex + (quHex.equals("0x8001") ? "（QU ✓）" : "（⚠ QU 缺失）"));

        try (MulticastSocket socket = new MulticastSocket()) {
            socket.setReuseAddress(true);
            socket.setTimeToLive(1);
            socket.setSoTimeout(Math.max(80, timeoutMs / 2));
            Diag.bp("L1.Socket", "本机端口=" + socket.getLocalPort() + "（QU 单播响应回此端口）");

            InetAddress group = InetAddress.getByName(MDNS_GROUP_V4);

            // 1. 优先向 lo 回环接口发送（本地 adbd 响应最快）
            sendOnInterface(socket, "lo", queryPacket, group);
            // 2. 向 wlan0 发送（兼容部分仅绑定 wlan0 监听的 ROM）
            sendOnInterface(socket, "wlan0", queryPacket, group);
            // 3. 遍历其他活跃非虚拟网卡兜底
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = nif.getName();
                if (nif.isUp() && !name.equals("lo") && !name.equals("wlan0") && !name.startsWith("rmnet")) {
                    try {
                        socket.setNetworkInterface(nif);
                        socket.send(new DatagramPacket(queryPacket, queryPacket.length, group, MDNS_PORT));
                        Diag.bp("L1.发送", "if=" + name + " ✓");
                    } catch (Exception e) {
                        Diag.bp("L1.发送", "if=" + name + " 失败: " + e.getMessage());
                    }
                }
            }

            // 接收并解析单播/组播回包
            byte[] recvBuf = new byte[2048];
            DatagramPacket respPacket = new DatagramPacket(recvBuf, recvBuf.length);
            long deadline = System.currentTimeMillis() + timeoutMs;
            int respCount = 0;

            while (System.currentTimeMillis() < deadline) {
                try {
                    socket.receive(respPacket);
                    respCount++;
                    InetAddress src = respPacket.getAddress();
                    List<Integer> ports = parseAllSrvPorts(respPacket.getData(), respPacket.getLength());
                    Diag.bp("L1.响应", "来源=" + src.getHostAddress() + ":" + respPacket.getPort()
                            + " len=" + respPacket.getLength() + " SRV端口=" + ports);
                    foundPorts.addAll(ports);
                    if (!foundPorts.isEmpty()) {
                        break; // 已捕获目标端口，提前结束等待
                    }
                } catch (SocketTimeoutException ste) {
                    Diag.bp("L1.收包超时", "补发 lo 问询（剩余 "
                            + (deadline - System.currentTimeMillis()) + "ms）");
                    // 单次超时后若仍有剩余时间，补发一次 lo 问询
                    if (System.currentTimeMillis() < deadline - 50) {
                        sendOnInterface(socket, "lo", queryPacket, group);
                    }
                }
            }
            Diag.bp("L1.结果", "响应包=" + respCount + " 总端口=" + foundPorts
                    + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
        } catch (Exception e) {
            Diag.bp("L1.异常", e.getClass().getSimpleName() + ": " + e.getMessage());
            Log.d(TAG, "mDNS 探针异常: " + e.getMessage());
        }
        return new ArrayList<>(foundPorts);
    }

    private static boolean sendOnInterface(MulticastSocket socket, String ifName, byte[] packet, InetAddress group) {
        try {
            NetworkInterface nif = NetworkInterface.getByName(ifName);
            if (nif != null && nif.isUp()) {
                socket.setNetworkInterface(nif);
                socket.send(new DatagramPacket(packet, packet.length, group, MDNS_PORT));
                Diag.bp("L1.发送", "if=" + ifName + " ✓ " + packet.length + "B → 224.0.0.251:5353");
                return true;
            }
            Diag.bp("L1.发送", "if=" + ifName + " 不存在或未启用");
        } catch (Exception e) {
            Diag.bp("L1.发送", "if=" + ifName + " 失败: " + e.getMessage());
        }
        return false;
    }

    /** 构造标准 DNS PTR 查询报文，启用 QU (Unicast Response = 0x8001) */
    private static byte[] buildDnsPtrQueryWithQu(String domain) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        try {
            dos.writeShort(0x1337); // Transaction ID
            dos.writeShort(0x0000); // Flags: Standard Query
            dos.writeShort(0x0001); // Questions: 1
            dos.writeShort(0x0000); // Answer RRs: 0
            dos.writeShort(0x0000); // Authority RRs: 0
            dos.writeShort(0x0000); // Additional RRs: 0

            for (String label : domain.split("\\.")) {
                if (label.isEmpty()) continue;
                byte[] labelBytes = label.getBytes(StandardCharsets.UTF_8);
                dos.writeByte(labelBytes.length);
                dos.write(labelBytes);
            }
            dos.writeByte(0x00);    // 域名结束符
            dos.writeShort(0x000C); // QTYPE: PTR (12)
            dos.writeShort(0x8001); // QCLASS: IN (1) | QU bit (0x8000) -> 关键单播标志
            dos.flush();
        } catch (Exception ignored) {}
        return baos.toByteArray();
    }

    /** 从 DNS 响应报文的 Additional / Answer 段提取所有 SRV (Type 0x0021) 记录的端口号 */
    private static List<Integer> parseAllSrvPorts(byte[] data, int len) {
        List<Integer> ports = new ArrayList<>();
        // DNS 头部固定 12 字节，SRV RDATA 至少 6 字节 (Priority 2B + Weight 2B + Port 2B)
        for (int i = 12; i <= len - 16; i++) {
            // 匹配 SRV Type (0x0021) 与 Class IN (0x0001 或带 Cache-Flush 位的 0x8001)
            if (data[i] == 0x00 && data[i + 1] == 0x21
                    && (data[i + 2] == 0x00 || data[i + 2] == (byte) 0x80)
                    && data[i + 3] == 0x01) {
                int rdLength = ((data[i + 8] & 0xFF) << 8) | (data[i + 9] & 0xFF);
                if (rdLength >= 6 && i + 16 <= len) {
                    int port = ((data[i + 14] & 0xFF) << 8) | (data[i + 15] & 0xFF);
                    if (port > 1024 && port <= 65535 && port != 5555) {
                        ports.add(port);
                    }
                }
            }
        }
        return ports;
    }
}
