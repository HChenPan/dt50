package com.hchenpan.carplay.host.adb;

import com.hchenpan.carplay.host.adb.Diag;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 读取 /proc/net/tcp6 与 /proc/net/tcp，过滤 UID=2000 (shell/adbd) 的 LISTEN 套接字
 * （doc/23 §3.3，L2 快路径）。
 * DT50 实测 bp：app 域 /proc/net/tcp FileNotFoundException（SELinux 拦截）→ 空列表
 * 滑落 L3；生产 ROM（/proc 可读 ROM）直接秒杀获取端口。
 */
public final class ProcTcpReader {
    private ProcTcpReader() {}

    public static List<Integer> readAdbdListenPorts() {
        Set<Integer> ports = new LinkedHashSet<>();
        parseProcFile("/proc/net/tcp6", ports);
        parseProcFile("/proc/net/tcp", ports);
        return new ArrayList<>(ports);
    }

    private static void parseProcFile(String path, Set<Integer> outPorts) {
        File file = new File(path);
        if (!file.exists() || !file.canRead()) {
            Diag.bp("ADB.HUNT_L2", path + " 不可读（exists=" + file.exists()
                    + " canRead=" + file.canRead() + "）");
            return;
        }
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            String line = br.readLine(); // 跳过表头
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                // 列索引: 0=sl, 1=local_address, 2=rem_address, 3=st, 7=uid
                String[] parts = line.split("\\s+");
                if (parts.length > 7) {
                    String state = parts[3];
                    String uid = parts[7];
                    // 0A = TCP_LISTEN, 2000 = AID_SHELL (adbd 运行身份)
                    if ("0A".equalsIgnoreCase(state) && "2000".equals(uid)) {
                        int colonIdx = parts[1].lastIndexOf(':');
                        if (colonIdx > 0 && colonIdx + 1 < parts[1].length()) {
                            String hexPort = parts[1].substring(colonIdx + 1);
                            int port = Integer.parseInt(hexPort, 16);
                            if (port > 1024 && port <= 65535 && port != 5555) {
                                outPorts.add(port);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Diag.bp("ADB.HUNT_L2", path + " 读取异常: " + e.getClass().getSimpleName());
        }
    }
}
