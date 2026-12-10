package com.hchenpan.carplay.host.adb;

// import android.os.Build;  // api 参数弃用（协议版本≠SDK_INT）
import android.util.Log;

import com.hchenpan.carplay.host.adb.Diag;

import io.github.muntashirakon.adb.AdbConnection;
import io.github.muntashirakon.adb.AdbPairingRequiredException;
import io.github.muntashirakon.adb.AdbStream;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 本机 adbd TLS 客户端（doc/13 1.4c，封装 vendor libadb）。
 * connect() 未配对时抛 AdbPairingRequiredException（checked）→ 上层引导 1.4d 配对。
 * 生命周期约定：openShellStream 的长驻流保持打开 = server 进程存活；关流 → server 因 EOF 退出。
 */
public final class LocalAdbClient implements AutoCloseable {

    private static final String TAG = "LocalAdbClient";

    private final AdbConnection connection;

    private LocalAdbClient(AdbConnection connection) {
        this.connection = connection;
    }

    /** TLS 自连（未配对抛 AdbPairingRequiredException）；身份校验由调用方分步执行（分段日志） */
    public static LocalAdbClient connect(String host, int port, AdbKeyManager.AdbCredentials credentials)
            throws Exception {
        return connect(host, port, credentials, null, 30);
    }

    /**
     * 【doc/34 R-a 2026-12-09】带握手超时重载——探活场景用短超时（5s）快失败，
     * 避免"撤销授权后 TLS 握手挂 30s"阻塞共享 executor（实测 AdbConnection 握手超时 30s）。
     * 其余调用方保持 30s 默认（长连接场景不受影响）。
     */
    public static LocalAdbClient connect(String host, int port, AdbKeyManager.AdbCredentials credentials,
                                         android.net.Network network, int handshakeTimeoutSeconds)
            throws Exception {
        Diag.event("adb", "LocalAdbClient.connect(host=" + host + ", port=" + port
                + ", network=" + (network == null ? "null" : "bound")
                + ", handshakeTimeout=" + handshakeTimeoutSeconds + "s)");
        // TCP 可达性预检（1.5s 超时）：防目标端口不可达时 AdbConnection.connect() 无限期阻塞
        // （2026-12-04 实测：5555 失效时 p2p-flow 线程永久卡死，后续流程全部堵死）
        java.net.Socket probe;
        if (network != null) {
            probe = network.getSocketFactory().createSocket();
        } else {
            probe = new java.net.Socket();
        }
        try {
            probe.connect(new java.net.InetSocketAddress(host, port), 1500);
        } catch (Exception e) {
            try {
                probe.close();
            } catch (Exception ignored) {
            }
            Diag.event("adb", "connect 预检失败 " + host + ":" + port);
            throw new java.io.IOException("TCP 不可达 " + host + ":" + port + " (" + e.getMessage() + ")");
        }
        try {
            probe.close();
        } catch (Exception ignored) {
        }
        // P16：AdbConnection 直接受【已连接】socket（libadb 已扩展 create(Socket,...)）——
        // 正式 ADB 会话与预检走同一绑定路径
        java.net.Socket session;
        if (network != null) {
            session = network.getSocketFactory().createSocket();
        } else {
            session = new java.net.Socket();
        }
        session.setSoLinger(true, 0);
        session.connect(new java.net.InetSocketAddress(host, port), 1500);
        // create(Socket) → A_CNXN 协议版本=1（api=BASE，与原 4 参语义一致）。
        AdbConnection conn = AdbConnection.create(session,
                credentials.privateKey, credentials.certificate,
                android.os.Build.VERSION_CODES.BASE);
        try {
            // 【R-a】握手超时参数化（默认 30s；探活场景传短超时快失败）
            boolean established = conn.connect(handshakeTimeoutSeconds,
                    java.util.concurrent.TimeUnit.SECONDS, false);
            if (!established) {
                try {
                    conn.close();
                } catch (IOException ignored) {
                }
                throw new java.io.IOException("AdbConnection 握手超时 " + handshakeTimeoutSeconds
                        + "s（adbd 无响应）");
            }
        } catch (AdbPairingRequiredException e) {
            throw new AdbPairingRequiredException("本机 adbd 未信任本应用证书（需先完成 6 位码配对）: " + e.getMessage());
        }
        Log.i(TAG, "本机 adbd 自连成功（" + host + ":" + port + "），TLS+AUTH 就绪");
        return new LocalAdbClient(conn);
    }

    /** P16（2026-12-06 专家方案 A）：绑定 Network 的自连——E4（无默认网络时 netd 隔离
     *  untrusted_app 对 127.0.0.1 的 connect）的绕过正解：socket 经
     *  Network.getSocketFactory() 创建 + 目标用真实局域网 IP，命中该网络 fw_INPUT 放行规则。
     *  network 为 null 时回退普通路径。 */
    public static LocalAdbClient connect(String host, int port, AdbKeyManager.AdbCredentials credentials,
                                         android.net.Network network)
            throws Exception {
        Diag.event("adb", "LocalAdbClient.connect(host=" + host + ", port=" + port
                + ", network=" + (network == null ? "null" : "bound") + ")");
        // TCP 可达性预检（1.5s 超时）：防目标端口不可达时 AdbConnection.connect() 无限期阻塞
        // （2026-12-04 实测：5555 失效时 p2p-flow 线程永久卡死，后续流程全部堵死）
        java.net.Socket probe;
        if (network != null) {
            probe = network.getSocketFactory().createSocket();
        } else {
            probe = new java.net.Socket();
        }
        try {
            probe.connect(new java.net.InetSocketAddress(host, port), 1500);
        } catch (Exception e) {
            try {
                probe.close();
            } catch (Exception ignored) {
            }
            Diag.event("adb", "connect 预检失败 " + host + ":" + port);
            throw new java.io.IOException("TCP 不可达 " + host + ":" + port + " (" + e.getMessage() + ")");
        }
        try {
            probe.close();
        } catch (Exception ignored) {
        }
        // P16：AdbConnection 直接受【已连接】socket（libadb 已扩展 create(Socket,...)）——
        // 正式 ADB 会话与预检走同一绑定路径
        java.net.Socket session;
        if (network != null) {
            session = network.getSocketFactory().createSocket();
        } else {
            session = new java.net.Socket();
        }
        session.setSoLinger(true, 0);
        session.connect(new java.net.InetSocketAddress(host, port), 1500);
        // create(Socket) → A_CNXN 协议版本=1（api=BASE，与原 4 参语义一致）。
        AdbConnection conn = AdbConnection.create(session,
                credentials.privateKey, credentials.certificate,
                android.os.Build.VERSION_CODES.BASE);
        try {
            // 30s 握手超时（2026-12-04 实测）：无参 connect() 是 Long.MAX_VALUE 阻塞——
            // adbd 无响应时监控线程被吊死 17 分钟（02:08-02:25 实测）。超时 false → 主动放弃。
            boolean established = conn.connect(30, java.util.concurrent.TimeUnit.SECONDS, false);
            if (!established) {
                try {
                    conn.close();
                } catch (IOException ignored) {
                }
                throw new java.io.IOException("AdbConnection 握手超时 30s（adbd 无响应）");
            }
        } catch (AdbPairingRequiredException e) {
            throw new AdbPairingRequiredException("本机 adbd 未信任本应用证书（需先完成 6 位码配对）: " + e.getMessage());
        }
        Log.i(TAG, "本机 adbd 自连成功（" + host + ":" + port + "），TLS+AUTH 就绪");
        return new LocalAdbClient(conn);
    }

    /** 一次性命令（pm path / id 等短查询），exec: 语义 = 命令结束流关闭 */
    public String shellSync(String cmd) throws Exception {
        // 标准排空循环：即使 adbd 先发 CLSE（瞬时命令），openInputStream 仍会先读完
        // 已缓冲的 WRTE 数据再返回 -1（直接 stream.read 会在 CLSE 竞态下误抛 Stream closed）
        AdbStream stream = connection.open("exec:" + cmd);
        try {
            InputStream in = stream.openInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int bytesRead;
            while ((bytesRead = in.read(buffer)) != -1) {
                out.write(buffer, 0, bytesRead);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } finally {
            try {
                stream.close();
            } catch (IOException ignored) {
                // adbd 抢先关流（exec 正常结束）时 our close 的 flush 会抛 Stream closed——无害
            }
        }
    }

    /** shell: 语义（带 CRLF 尾），exec: 失败时的降级路径 */
    public String shellViaShell(String cmd) throws Exception {
        AdbStream stream = connection.open("shell:" + cmd);
        try {
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[4096];
            int r;
            while ((r = stream.read(buf, 0, buf.length)) >= 0) {
                sb.append(new String(buf, 0, r, StandardCharsets.UTF_8));
            }
            return sb.toString();
        } finally {
            stream.close();
        }
    }

    /** adb tcpip 协议等价（`adb tcpip 5555`）：adbd 切 tcp 模式并自身重启，本连接随之中断。
     *  切换后监听 :::5555 全接口存活至下次重启（2026-12-03 实测：断网/切网/无线调试开关状态均不影响）。
     *  调用方须在切换后等待 ~1.5s 重连 127.0.0.1:5555。 */
    public void switchToTcpip(int port) throws Exception {
        Diag.event("adb", "switchToTcpip(port=" + port + ") 发 tcpip: 指令");
        AdbStream stream = connection.open("tcpip:" + port);
        try {
            // adbd 受理（A_OKAY）后立即重启自身：流可能随时被对端关闭，读响应时忽略一切
            byte[] buf = new byte[128];
            try {
                stream.read(buf, 0, buf.length);
            } catch (Exception ignored) {
            }
        } finally {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 长驻 shell 流：逐行回调 stdout（server 日志 + HUD 指标 + 0xF2 结果日志）。返回句柄，close() 即停止 */
    public AdbStream openShellStream(String cmd, LineConsumer onLine, Runnable onExit) throws Exception {
        AdbStream stream = connection.open("shell:" + cmd);
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(stream.openInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (onLine != null) {
                        onLine.accept(line);
                    }
                }
            } catch (Exception e) {
                Log.d(TAG, "shell 流读取结束: " + e.getMessage());
            } finally {
                try {
                    stream.close();
                } catch (IOException ignored) {
                }
                if (onExit != null) {
                    onExit.run();
                }
            }
        }, "adb-shell-reader");
        reader.setDaemon(true);
        reader.start();
        return stream;
    }

    public interface LineConsumer {
        void accept(String line);
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (IOException ignored) {
        }
    }
}
