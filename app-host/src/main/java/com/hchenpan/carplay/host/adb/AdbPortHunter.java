package com.hchenpan.carplay.host.adb;

import android.util.Log;

import com.hchenpan.carplay.host.adb.Diag;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 三层漏斗无线调试端口猎手（doc/23 §3.1，纯 Java 零外部依赖）。
 * 统一服务于 H_PROVISIONING（配对端口）与 H_JUMP_SOLIDIFYING（连接端口）。
 *
 * BP 节点：ADB.HUNT_L1（mDNS QU）/ ADB.HUNT_L2（/proc uid=2000）/ ADB.HUNT_L3（回环并发）
 */
public final class AdbPortHunter {
    private static final String TAG = "AdbPortHunter";

    public static final String SERVICE_PAIRING = "_adb-tls-pairing._tcp";
    public static final String SERVICE_CONNECT = "_adb-tls-connect._tcp";

    private AdbPortHunter() {}

    /**
     * 同步获取无线调试端口列表（按置信度排序）。
     * 建议在后台线程池调用，随后通过 fsm.postEvent() 回传状态机。
     *
     * @param serviceType SERVICE_PAIRING 或 SERVICE_CONNECT
     * @return 候选端口列表（首元素置信度最高），未找到返回空列表
     */
    public static List<Integer> huntPorts(String serviceType) {
        Set<Integer> candidates = new LinkedHashSet<>();

        // 第一层：原生 MulticastSocket + QU 单播标志穿透（精准区分 pairing 与 connect）
        long t0 = System.currentTimeMillis();
        List<Integer> mdnsPorts = RawMdnsProbe.queryAdbPorts(serviceType, 300);
        Diag.bp("ADB.HUNT_L1", "service=" + serviceType + " ports=" + mdnsPorts
                + " cost=" + (System.currentTimeMillis() - t0) + "ms");
        if (!mdnsPorts.isEmpty()) {
            candidates.addAll(mdnsPorts);
            return new ArrayList<>(candidates);
        }

        // 第二层：直读 /proc/net/tcp6 过滤 uid=2000 监听端口（Android 11 快路径）
        long t1 = System.currentTimeMillis();
        List<Integer> procPorts = ProcTcpReader.readAdbdListenPorts();
        Diag.bp("ADB.HUNT_L2", "uid=2000 ports=" + procPorts
                + " cost=" + (System.currentTimeMillis() - t1) + "ms");
        if (!procPorts.isEmpty()) {
            candidates.addAll(procPorts);
            return new ArrayList<>(candidates);
        }

        // 第三层：并发嗅探 127.0.0.1:30000~65535（终极兜底）
        // 【doc/28 范例4 校准 2026-12-09】64 线程降至 32（专家"低并发防 connect 干扰"折中——
        // 8 线程全段需 8-11 分钟不可接受）；段扩至 65535（实测 TLS 端口分布 34399~57712 超
        // 专家建议的 50000 上限）；预算 25s 防 FSM 看门狗拖死（FastLoopbackScanner 新增预算重载）
        long t2 = System.currentTimeMillis();
        List<Integer> scanPorts = FastLoopbackScanner.scanOpenPorts(30000, 65535, 32, 100, 25_000);
        Diag.bp("ADB.HUNT_L3", "open=" + scanPorts
                + " cost=" + (System.currentTimeMillis() - t2) + "ms");
        candidates.addAll(scanPorts);

        return new ArrayList<>(candidates);
    }

    /** 并行双探针模式：同时启动 L1(mDNS) 与 L2(/proc)，任一命中立即返回 */
    public static List<Integer> huntPortsFastParallel(String serviceType) {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<List<Integer>>> tasks = new ArrayList<>();
            tasks.add(() -> RawMdnsProbe.queryAdbPorts(serviceType, 350));
            tasks.add(ProcTcpReader::readAdbdListenPorts);

            List<Future<List<Integer>>> futures = pool.invokeAll(tasks);
            Set<Integer> merged = new LinkedHashSet<>();
            for (Future<List<Integer>> f : futures) {
                try {
                    List<Integer> res = f.get();
                    if (res != null) merged.addAll(res);
                } catch (Exception ignored) {}
            }
            if (!merged.isEmpty()) {
                return new ArrayList<>(merged);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        return FastLoopbackScanner.scanOpenPorts(30000, 49999, 64, 100);
    }
}
