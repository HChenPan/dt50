package com.genymobile.scrcpy;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * 【4A-4】app-host→server 麦克风指令桥（loopback 127.0.0.1:27202）。
 *
 * <p>Q-J 裁定：0xF1 经 ControlSocket 带内直通。但 control socket 归本 server 进程所有，
 * 触发源 MicMonitor 在 app-host 应用进程——本桥补上最后一跳：app-host 短连接写 1 字节
 * （0x01=ACTIVE / 0x00=RELEASED，值与 common Protocol.MIC_* 一致），本桥逐字节转成
 * {@link DeviceMessage#createMicState(int)} 交 {@link DeviceMessageSender} 写 control 流。
 *
 * <p>设计要点：①仅绑 127.0.0.1（不出设备）；②app-host 每条 0xF1 新建短连接即用即断，
 * server 重拉后天然免疫陈旧连接（连接失败由 app-host 侧记影子态兜底）；③转发是逐字节
 * 一对一，EOF 只关当前连接、accept 循环常驻；④低频信令（用户级语音会话开关），队列 16
 * 满丢弃概率可忽略。
 */
public final class MicCommandBridge {

    public static final int MIC_CMD_PORT = 27202;

    private final DeviceMessageSender sender;
    private ServerSocket serverSocket;
    private Thread thread;

    public MicCommandBridge(DeviceMessageSender sender) {
        this.sender = sender;
    }

    public void start() {
        thread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket(MIC_CMD_PORT, 2, InetAddress.getByName("127.0.0.1"));
                Ln.i("Mic command bridge listening on 127.0.0.1:" + MIC_CMD_PORT);
                while (!Thread.currentThread().isInterrupted()) {
                    Socket s;
                    try {
                        s = serverSocket.accept();
                    } catch (IOException e) {
                        break; // serverSocket 已关闭（teardown）或 fatal
                    }
                    handleConnection(s);
                }
            } catch (IOException e) {
                Ln.e("Mic command bridge stopped", e);
            } finally {
                Ln.d("Mic command bridge exited");
            }
        }, "mic-cmd-listen");
        thread.start();
    }

    /** 单连接：读至 EOF，逐字节转 0xF1（连接读写失败不致命，等下一个 accept）。 */
    private void handleConnection(Socket s) {
        try (Socket sock = s) {
            InputStream in = sock.getInputStream();
            int b;
            while ((b = in.read()) >= 0) {
                boolean active = b == 1;
                Ln.i("0xF1 recv from app-host: state=" + (active ? "ACTIVE" : "RELEASED")
                        + " → write control 流（Q-J 带内直通）");
                sender.send(DeviceMessage.createMicState(
                        active ? DeviceMessage.MIC_ACTIVE : DeviceMessage.MIC_RELEASED));
            }
        } catch (IOException ignored) {
            // 客户端断开/半写：不影响 accept 循环
        }
    }

    public void stop() {
        if (thread != null) {
            thread.interrupt();
        }
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
