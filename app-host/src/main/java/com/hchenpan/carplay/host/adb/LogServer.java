package com.hchenpan.carplay.host.adb;

import android.util.Log;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 调试日志 TCP 服务（doc/13 1.4 联调工具）：监听 27184，PC 经 `adb forward tcp:27184 tcp:27184`
 * 订阅后实时接收 App 日志流。内置 200 行环形历史缓存——新订阅者接入先回放历史再接实时
 * （解决 am start -S 重启时"广播先于重连"的丢日志问题）。仅联调使用，阶段一收尾可关。
 */
public final class LogServer {

    public static final int PORT = 27184;
    private static final int HISTORY_MAX = 200;
    private static final ArrayDeque<String> HISTORY = new ArrayDeque<>();
    private static final CopyOnWriteArrayList<OutputStream> CLIENTS = new CopyOnWriteArrayList<>();
    private static volatile boolean started;
    private static volatile CommandHandler commandHandler;

    /** PC 命令通道（CMD: 行 → 模拟 APP 按钮事件，联调基建交付时移除） */
    public interface CommandHandler {
        void onCommand(String cmd);
    }

    public static void setCommandHandler(CommandHandler h) {
        commandHandler = h;
    }

    private LogServer() {
    }

    public static synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        new Thread(() -> {
            try (ServerSocket ss = new ServerSocket(PORT, 8, InetAddress.getByName("0.0.0.0"))) {
                Log.i("LogServer", "日志服务就绪 :" + PORT);
                while (true) {
                    Socket s = ss.accept();
                    s.setTcpNoDelay(true);
                    OutputStream out = s.getOutputStream();
                    boolean added = false;
                    synchronized (LogServer.class) {
                        // 回放历史（新订阅者不丢既有日志）；客户端瞬间断开不得拖垮 accept 线程
                        try {
                            for (String line : HISTORY) {
                                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                            }
                            CLIENTS.add(out);
                            added = true;
                        } catch (Exception e) {
                            Log.w("LogServer", "订阅者回放失败（客户端已断开）: " + e);
                        }
                    }
                    if (!added) {
                        continue;
                    }
                    Log.i("LogServer", "PC 订阅接入: " + s.getRemoteSocketAddress());
                    // PC 命令读取线程：CMD:<命令> → CommandHandler（模拟按钮事件）
                    final Socket cs = s;
                    final OutputStream cl = out;
                    Thread reader = new Thread(() -> {
                        try (java.io.BufferedReader br = new java.io.BufferedReader(
                                new java.io.InputStreamReader(cs.getInputStream(), StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                if (line.startsWith("CMD:")) {
                                    CommandHandler h = commandHandler;
                                    Log.i("LogServer", "CMD 接收: " + line + " handler=" + (h != null));
                                    if (h != null) {
                                        try {
                                            h.onCommand(line.substring(4).trim());
                                        } catch (Exception e) {
                                            Log.e("LogServer", "命令执行异常", e);
                                        }
                                    }
                                }
                            }
                        } catch (Exception ignored) {
                        } finally {
                            CLIENTS.remove(cl);
                        }
                    }, "log-cmd-reader");
                    reader.setDaemon(true);
                    reader.start();
                }
            } catch (Exception e) {
                Log.e("LogServer", "日志服务退出", e);
                started = false;
            }
        }, "log-server").start();
    }

    public static void broadcast(String line) {
        byte[] data = (line + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (LogServer.class) {
            HISTORY.addLast(line);
            if (HISTORY.size() > HISTORY_MAX) {
                HISTORY.removeFirst();
            }
            for (OutputStream out : CLIENTS) {
                try {
                    out.write(data);
                    out.flush();
                } catch (Exception e) {
                    CLIENTS.remove(out);
                }
            }
        }
    }
}
