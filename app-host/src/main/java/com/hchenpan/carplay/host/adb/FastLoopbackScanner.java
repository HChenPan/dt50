package com.hchenpan.carplay.host.adb;

import com.hchenpan.carplay.host.adb.Diag;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 127.0.0.1 并发端口嗅探（doc/23 §3.4，L3 兜底）。
 * 内核本地回环拒绝连接仅需 ~0.05ms，20000 端口全扫 ≈350ms（64 线程）。
 */
public final class FastLoopbackScanner {
    private FastLoopbackScanner() {}

    public static List<Integer> scanOpenPorts(int startPort, int endPort, int threadCount, int connectTimeoutMs) {
        return scanOpenPorts(startPort, endPort, threadCount, connectTimeoutMs, 0);
    }

    /**
     * 【doc/28 范例4 增强 2026-12-09】带预算重载——budgetMs 到时 shutdownNow 并返回
     * 已扫到的部分（防低并发全段扫描拖死 FSM 90s 看门狗）。budgetMs=0 表示无限制（原行为）。
     */
    public static List<Integer> scanOpenPorts(int startPort, int endPort, int threadCount,
                                              int connectTimeoutMs, long budgetMs) {
        List<Integer> openPorts = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger cursor = new AtomicInteger(startPort);
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            pool.execute(() -> {
                try {
                    while (true) {
                        int port = cursor.getAndIncrement();
                        if (port > endPort) break;
                        if (port == 5555) continue;

                        try (Socket s = new Socket()) {
                            s.connect(new InetSocketAddress("127.0.0.1", port), connectTimeoutMs);
                            openPorts.add(port);
                        } catch (Exception ignored) {
                            // ECONNREFUSED 立即返回，极快推进游标
                        }
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        try {
            if (budgetMs > 0) {
                latch.await(budgetMs, TimeUnit.MILLISECONDS);
            } else {
                latch.await();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }

        Collections.sort(openPorts);
        return new ArrayList<>(openPorts);
    }
}
