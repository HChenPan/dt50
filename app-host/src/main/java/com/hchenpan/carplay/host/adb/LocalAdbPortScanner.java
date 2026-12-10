package com.hchenpan.carplay.host.adb;

import android.content.Context;
import android.net.Network;

import java.io.BufferedReader;
import java.io.FileReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Q-A 兜底（2026-12-06）：环回端口扫描 + ADB TLS 握手分类。
 *
 * 依据（14:54-14:56 实测 + avc 实锤）：Urovo MTK Android 11 的 sepolicy 无
 * get_prop(untrusted_app, adbd_prop)——SystemProperties 读 service.adb.tls.port
 * 全部被拒（420 条 avc denied），专家引用的 AOSP public/app.te 规则在本 ROM 不存在。
 *
 * 原理（2026-12-06 15:2x-15:3x 实测修正）：无线调试 TLS/配对监听**只绑当前 Wi-Fi 接口
 * IP，不绑环回**（跳板窗口内监听活着、配对成功，环回扫描 15 轮全零；用户手动自连全部
 * 走手机自身 IP 41443/42089 成功）→ 扫描目标 = 环回 + 本机站点内 IPv4 双地址。
 * connect 对关闭端口瞬时 ECONNREFUSED，对监听端口成功——全范围扫描（每 IP 1024-65535，
 * 16 并发，实测 ~2-4s）得到候选集，逐个 LocalAdbClient TLS 握手验证：成功 = TLS 调试
 * 端口；开放但握手失败 = 配对端口候选（仅配对弹窗期间存在），失败候选 1.5s 后重试一次
 * （监听预热期握手可能未就绪，15:29 的 53542 疑似此况）。
 *
 * 自身已知监听端口排除：5555(adbd) 5037(adb server) 27183(FloatService)
 * 27184/27185(Diag/LogServer) 27186(GO回显) 27200(LocalP2pRelay)。
 */
public final class LocalAdbPortScanner {

    /** 结果：[0]=TLS 调试端口（0=未找到） [1]=配对端口候选（0=未找到） */
    public static final int TLS = 0;
    public static final int PAIRING = 1;

    private static final int SCAN_LO = 30000; // 【2026-12-08】无线调试 TLS 端口实测 37659/45523/43911 均 ≥30000
    private static final int SCAN_HI = 65535;
    private static final int THREADS = 64; // 【2026-12-08】16 线程 × wifi 省电 ~10-25ms/connect 扫不完 35.5K → 64 线程（I/O 密集无压力）
    private static final int CONNECT_TIMEOUT_MS = 150;
    private static final List<Integer> KNOWN_PORTS = Arrays.asList(
            5555, 5037, 27183, 27184, 27185, 27186, 27200);

    private LocalAdbPortScanner() {
    }

    /**
     * 扫描并分类（无网络上下文重载——回退普通 socket）。
     */
    public static String[] scanAndClassify(AdbKeyManager.AdbCredentials cred, long budgetMs) {
        return scanAndClassify(null, cred, budgetMs);
    }

    /**
     * 专家方案 A 的 /proc/net/tcp 直读：st==0A(LISTEN) 的 30000-65535 端口候选。
     * ROM 拦截（SELinux/hidepid）时返回空表 → 走绑定网络的扫描兜底。
     */
    public static List<Integer> listeningPortsFromProc() {
        List<Integer> ports = new ArrayList<>();
        String[] paths = {"/proc/net/tcp", "/proc/net/tcp6"};
        for (String path : paths) {
            try (BufferedReader br = new BufferedReader(new FileReader(path))) {
                String line = br.readLine(); // 表头
                int lines = 0;
                while ((line = br.readLine()) != null) {
                    lines++;
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length > 3 && "0A".equalsIgnoreCase(parts[3])) {
                        String[] addrPort = parts[1].split(":");
                        if (addrPort.length == 2) {
                            try {
                                int port = Integer.parseInt(addrPort[1], 16);
                                if (port >= 30000 && port <= 65535
                                        && !ports.contains(port)) {
                                    ports.add(port);
                                }
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                }
                // 【2026-12-08 诊断】可见性取证：读到的总行数与 LISTEN 候选数落 bp——
                // app 域 vs shell 域的 /proc 可见性差异一锤定音（0 行 = ROM 拦截实锤）
                Diag.bp("SCAN./proc", path + " 可读 lines=" + lines
                        + " LISTEN候选=" + ports.size());
            } catch (Exception e) {
                Diag.bp("SCAN./proc", path + " 不可读: " + e.getClass().getSimpleName()
                        + "（SELinux/hidepid 拦截实锤）");
                // SELinux/hidepid 拦截 → 静默走扫描兜底
            }
        }
        return ports;
    }

    /**
     * 扫描并分类（v3，2026-12-06 专家方案 A 落地）：
     * ① /proc/net/tcp 直读（零发包，若 SELinux 不拦则瞬时拿到 LISTEN 候选）
     * ② 绑定网络的 LAN IP 扫描（E4：untrusted_app 对 127.0.0.1 被 netd 隔离——
     *    专家 Q3 定论；正解 = Network.getSocketFactory() + 真实局域网 IP）
     * ③ 环回目标已移除（E4 证实对本 ROM app 域不可达）
     *
     * @return result[TLS] / result[PAIRING] = "host:port"，未找到为 ""
     */
    public static String[] scanAndClassify(Context ctx, AdbKeyManager.AdbCredentials cred, long budgetMs) {
        long t0 = System.currentTimeMillis();
        // 【doc/35-P2 2026-12-10 mDNS 优先】零发包精确发现：配对弹窗打开时 adbd 经
        // _adb-tls-pairing._tcp 单播应答端口（QU 技巧，L1 探针本机已实证）；TLS 端口
        // 同源（_adb-tls-connect._tcp 恒在）。TCP connect 扫描在 wifi 省电丢包下
        // 漏扫实锤（diag 08:55-08:58 五轮 sweep 开放恒 0，配对端口 43737 从未命中），
        // /proc 与 ss -tln 在 app 域又被拦——mDNS 是唯一可靠发现层。
        // 任一槽位命中即返回（跳过 4-15s sweep）；mDNS 全空才走 sweep 兜底。
        String[] mdns = mdnsClassify();
        if (!mdns[TLS].isEmpty() || !mdns[PAIRING].isEmpty()) {
            Diag.bp("SCAN.mDNS命中", "tls=" + mdns[TLS] + " pairing=" + mdns[PAIRING]
                    + " 耗时=" + (System.currentTimeMillis() - t0) + "ms（跳过 TCP sweep）");
            Diag.event("scan", "mDNS 分类：tls=" + mdns[TLS] + " pairing=" + mdns[PAIRING]);
            return mdns;
        }
        Diag.bp("SCAN.mDNS落空", "两服务均无应答（弹窗未开或 mdnsd 异常）→ TCP sweep 兜底");
        List<String> targets = new ArrayList<>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()
                            && !targets.contains(a.getHostAddress())) {
                        targets.add(a.getHostAddress()); // 站点内 IPv4（监听绑 Wi-Fi 接口 IP）
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // 【2026-12-08 关键修复】恒加环回目标：TLS 监听绑 *:端口（含环回），且 127.0.0.1
        // 【doc/30 §6.4 E4 隔离定案 2026-12-09】127.0.0.1 **严禁加入扫描面**——
        // wifi 无外网（无默认网络）时 netd 隔离 untrusted_app 对 127.0.0.1 的 connect
        //（挂 2.4s 不拒绝，SCAN.线程统计 timeout=551(2425ms均) 实锤），每线程段的
        // 127.0.0.1 部分吃光预算，wifi IP 段（41851 真正监听处）永远扫不到。
        // 只扫本机 wifi 接口 IP（E4 隔离不拦非环回地址，shell nc TCP-OK 实证）。
        if (targets.isEmpty()) {
            Diag.bp("SCAN.目标空", "无 wifi 接口 IP（wifi 未连接）→ 扫描无意义，直接返回");
            return new String[]{"", ""};
        }
        long effBudget = Math.max(budgetMs, targets.size() * 3500L);
        Diag.event("scan", "扫描目标: " + targets + " budget=" + effBudget + "ms");

        // ★ 零发包预检：/proc/net/tcp 直读 LISTEN(0A) 候选（E1 场景 ROM 不可读则跳过）
        List<Integer> procPorts = listeningPortsFromProc();
        if (!procPorts.isEmpty()) {
            Diag.event("scan", "/proc/net/tcp 命中 LISTEN 候选 " + procPorts.size() + " 个: " + procPorts);
            Diag.bp("SCAN./proc命中", "候选 " + procPorts.size() + " 个: " + procPorts);
        }
        // 【2026-12-08 用户提议 2】app 域模拟无提权 shell：Runtime.exec("ss -tln")
        // uid/SELinux 域 = app 域（与 /proc 直读同视野）——双向印证可见性真相
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "ss -tln 2>/dev/null"});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            String l;
            int lines = 0;
            List<Integer> execPorts = new ArrayList<>();
            while ((l = r.readLine()) != null) {
                lines++;
                String[] parts = l.trim().split("\\s+");
                if (parts.length > 3 && "LISTEN".equals(parts[0])) {
                    String[] ap = parts[3].split(":");
                    try {
                        int port = Integer.parseInt(ap[ap.length - 1]);
                        if (port >= 30000 && port <= 65535 && !execPorts.contains(port)) {
                            execPorts.add(port);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            p.waitFor();
            Diag.bp("SCAN.exec", "ss -tln: lines=" + lines + " LISTEN30000+ = " + execPorts
                    + "（app 域可见性实证）");
            if (procPorts.isEmpty() && !execPorts.isEmpty()) {
                procPorts.addAll(execPorts); // exec 视野更广时补上（理论同域应一致，实证为准）
            }
        } catch (Exception e) {
            Diag.bp("SCAN.exec", "exec 失败: " + e.getClass().getSimpleName());
        }

        ConcurrentLinkedQueue<String> open = new ConcurrentLinkedQueue<>();
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        int chunk = (SCAN_HI - SCAN_LO + 1) / THREADS + 1;
        AtomicInteger addrNotAvail = new AtomicInteger();
        for (int t = 0; t < THREADS; t++) {
            final int lo = SCAN_LO + t * chunk;
            final int hi = Math.min(SCAN_HI, lo + chunk - 1);
            pool.execute(() -> {
                // 交叉 sweep：每个线程把自己的端口段对全部目标 IP 各扫一遍
                // 【2026-12-08 诊断】逐线程统计连接结果分布（refused/timeout/ok/延迟）——
                // 定位"全零开放"的失败模式（快速拒绝=正常 / 150ms 超时=丢包黑洞 / 混合=省电抖动）
                long refusedMs = 0, timeoutMs = 0, okMs = 0;
                int refusedN = 0, timeoutN = 0, okN = 0, otherN = 0;
                String lastErr = "";
                for (String fip : targets) {
                    if (!open.isEmpty()) {
                        return; // 已有候选 → 后续 IP 无需再扫（快速收尾）
                    }
                    // 【doc/29 §6.4 2026-12-09 关键修正】targets 全部是【本机接口 IP】——
                    // connect 本机地址走主表 local 路由即可；原 NetUtil.networkForIp 绑定
                    // Network（per-network 路由表无本机 local 路由）导致 connect 本机 IP
                    // 系统性失败（09:52 三轮 sweep 开放恒 0 的根因，埋点 SCAN.sweep完成 实锤）
                    Network n = null;
                    for (int p = lo; p <= hi; p++) {
                        if (KNOWN_PORTS.contains(p)) {
                            continue;
                        }
                        if (!procPorts.isEmpty() && !procPorts.contains(p)) {
                            continue; // /proc 读到候选集时只试候选（零浪费）
                        }
                        Socket s = null;
                        long c0 = System.currentTimeMillis();
                        try {
                            if (n != null) {
                                s = n.getSocketFactory().createSocket(); // E4 绕过正解
                            } else {
                                s = new Socket();
                            }
                            // SO_LINGER(0)：close 发 RST 不留 TIME_WAIT（防源端口池耗尽）
                            s.setSoLinger(true, 0);
                            s.connect(new InetSocketAddress(fip, p), CONNECT_TIMEOUT_MS);
                            open.add(fip + ":" + p);
                            okN++;
                            okMs += System.currentTimeMillis() - c0;
                        } catch (Exception e) {
                            long lat = System.currentTimeMillis() - c0;
                            String msg = e.getMessage() == null ? "" : e.getMessage();
                            if (msg.contains("timeout") || lat >= CONNECT_TIMEOUT_MS) {
                                timeoutN++;
                                timeoutMs += lat;
                            } else {
                                refusedN++;
                                refusedMs += lat;
                            }
                            lastErr = e.getClass().getSimpleName() + ": " + msg;
                            if (msg.contains("EADDRNOTAVAIL")
                                    && addrNotAvail.incrementAndGet() == 1) {
                                Diag.event("scan", "⚠ 源端口耗尽（EADDRNOTAVAIL）——扫描结果不可信");
                            }
                        } finally {
                            if (s != null) {
                                try {
                                    s.close();
                                } catch (Exception ignored) {
                                }
                            }
                        }
                    }
                }
                Diag.bp("SCAN.线程统计", "range=[" + lo + "," + hi + "] refused=" + refusedN
                        + "(" + (refusedN > 0 ? refusedMs / refusedN : 0) + "ms均) timeout=" + timeoutN
                        + "(" + (timeoutN > 0 ? timeoutMs / timeoutN : 0) + "ms均) ok=" + okN
                        + " lastErr=" + lastErr);
            });
        }
        pool.shutdown();
        try {
            pool.awaitTermination(budgetMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            pool.shutdownNow();
            return new String[]{"", ""};
        }
        pool.shutdownNow();

        String[] result = new String[]{"", ""};
        List<String> candidates = new ArrayList<>(open);
        Diag.bp("SCAN.sweep完成", "开放候选 " + candidates.size() + " 个 耗时="
                + (System.currentTimeMillis() - t0) + "ms addrNotAvail=" + addrNotAvail.get()
                + " " + candidates);
        Diag.event("scan", "扫描完成：开放候选 " + candidates.size() + " 个"
                + "（耗时 " + (System.currentTimeMillis() - t0) + "ms）" + candidates);
        // 分类：TLS 握手验证（失败候选记入 pairing，预热期 1.5s 后重试一轮）
        List<String> failed = new ArrayList<>();
        for (String c : candidates) {
            classifyOne(c, cred, result, failed);
            if (!result[TLS].isEmpty()) {
                break;
            }
        }
        if (result[TLS].isEmpty() && !failed.isEmpty()) {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
            }
            for (String c : failed) {
                classifyOne(c, cred, result, new ArrayList<>());
                if (!result[TLS].isEmpty()) {
                    break;
                }
            }
        }
        Diag.event("scan", "分类结果：tls=" + result[TLS] + " pairing候选=" + result[PAIRING]);
        return result;
    }

    /**
     * mDNS 精确分类（doc/35-P2 2026-12-10）：_adb-tls-pairing / _adb-tls-connect
     * 两服务各查一次（共 ~1.4s）。服务类型即语义验证——pairing 服务应答的端口必是
     * 配对端口（弹窗存活期才广播），无需也无法用 TLS connect 握手二次确认
     *（pairing 端口说 SPAKE2+ 配对协议，adbd connect 握手只会失败）。
     */
    private static String[] mdnsClassify() {
        String[] result = new String[]{"", ""};
        String ip = wifiSiteLocalIpv4();
        if (ip.isEmpty()) {
            Diag.bp("SCAN.mDNS", "无 wifi 接口 IP（wifi 未连）——mDNS 命中也无法构造可达端点");
            return result;
        }
        try {
            List<Integer> pair = RawMdnsProbe.queryAdbPorts(AdbPortHunter.SERVICE_PAIRING, 800);
            if (!pair.isEmpty()) {
                result[PAIRING] = ip + ":" + pair.get(0);
                Diag.bp("SCAN.mDNS", "pairing 服务命中 " + pair + "（弹窗存活期语义实锤）");
            }
        } catch (Throwable t) {
            Diag.bp("SCAN.mDNS", "pairing 查询异常: " + t);
        }
        try {
            List<Integer> tls = RawMdnsProbe.queryAdbPorts(AdbPortHunter.SERVICE_CONNECT, 600);
            if (!tls.isEmpty()) {
                result[TLS] = ip + ":" + tls.get(0);
                Diag.bp("SCAN.mDNS", "connect 服务命中 " + tls);
            }
        } catch (Throwable t) {
            Diag.bp("SCAN.mDNS", "connect 查询异常: " + t);
        }
        return result;
    }

    /** 本机站点内 IPv4（wifi 接口 IP——TLS/配对监听绑定点，与 sweep 目标同源）。 */
    private static String wifiSiteLocalIpv4() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static void classifyOne(String ipPort, AdbKeyManager.AdbCredentials cred,
                                    String[] result, List<String> failed) {
        int idx = ipPort.lastIndexOf(':');
        String host = ipPort.substring(0, idx);
        int port;
        try {
            port = Integer.parseInt(ipPort.substring(idx + 1));
        } catch (Exception e) {
            return;
        }
        if (port <= 0) {
            return;
        }
        try {
            LocalAdbClient c = LocalAdbClient.connect(host, port, cred);
            c.close();
            result[TLS] = ipPort;
            Diag.event("scan", "TLS 握手成功 " + ipPort + "（扫描兜底命中）");
        } catch (io.github.muntashirakon.adb.AdbPairingRequiredException pre) {
            // 【2026-12-10 误分类修复】AdbPairingRequired = adbd TLS connect 端口的
            // 明确语义（证书未信任）——它是 connect 端口而非配对端口；pairing 端口
            // 说 SPAKE2+ 配对协议，握手异常类型不同。此前误标曾致 pairSync 打向
            // connect 端口白耗一轮（diag 08:55:34 → 42235 误配对实锤）。
            Diag.bp("SCAN.分类", ipPort + " 为 connect 端口（AdbPairingRequired）——非配对端口，不记入");
            failed.add(ipPort);
        } catch (Exception e) {
            if (result[PAIRING].isEmpty()) {
                result[PAIRING] = ipPort; // 开放但非 ADB TLS = 配对端口候选（弹窗期间存在）
            }
            failed.add(ipPort);
        }
    }
}
