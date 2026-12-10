package com.genymobile.scrcpy;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * doc/13 补丁 1：双模式连接。
 * <ul>
 *   <li>原生模式（tunnelHost == null）：LocalSocket 隧道，逻辑与上游 v2.4 一致；</li>
 *   <li>TCP 出站直连模式（tunnelHost != null）：server 主动 connect 接收端 tunnel_host:tunnel_port，
 *       video→audio→control 顺序（与 tunnelForward 分支的 accept 顺序镜像）。</li>
 * </ul>
 * 消费端统一走流抽象：Streamer(OutputStream) / ControlChannel(InputStream, OutputStream)。
 */
public final class DesktopConnection implements Closeable {

    private static final int DEVICE_NAME_FIELD_LENGTH = 64;

    private static final String SOCKET_NAME_PREFIX = "scrcpy";
    private static final int TCP_CONNECT_TIMEOUT_MS = 5000;

    // 原生模式（TCP 模式下为 null）
    private final LocalSocket videoSocket;
    private final LocalSocket audioSocket;
    private final LocalSocket controlSocket;

    // TCP 出站直连模式（原生模式下为 null）
    private final Socket tcpVideo;
    private final Socket tcpAudio;
    private final Socket tcpControl;

    // 统一流抽象（双模式都填充）
    private final OutputStream videoOut;
    private final OutputStream audioOut;
    private final InputStream controlIn;
    private final OutputStream controlOut;

    private DesktopConnection(LocalSocket videoSocket, LocalSocket audioSocket, LocalSocket controlSocket,
            Socket tcpVideo, Socket tcpAudio, Socket tcpControl) throws IOException {
        this.videoSocket = videoSocket;
        this.audioSocket = audioSocket;
        this.controlSocket = controlSocket;
        this.tcpVideo = tcpVideo;
        this.tcpAudio = tcpAudio;
        this.tcpControl = tcpControl;

        videoOut = videoSocket != null ? videoSocket.getOutputStream() : tcpVideo.getOutputStream();
        audioOut = audioSocket != null ? audioSocket.getOutputStream() : (tcpAudio != null ? tcpAudio.getOutputStream() : null);
        if (controlSocket != null) {
            controlIn = controlSocket.getInputStream();
            controlOut = controlSocket.getOutputStream();
        } else if (tcpControl != null) {
            controlIn = tcpControl.getInputStream();
            controlOut = tcpControl.getOutputStream();
        } else {
            controlIn = null;
            controlOut = null;
        }
    }

    private static LocalSocket connect(String abstractName) throws IOException {
        LocalSocket localSocket = new LocalSocket();
        localSocket.connect(new LocalSocketAddress(abstractName));
        return localSocket;
    }

    private static Socket connectTcp(String host, int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), TCP_CONNECT_TIMEOUT_MS);
        socket.setTcpNoDelay(true); // 低延迟：控制信令与帧数据禁 Nagle
        return socket;
    }

    private static void writeDummyByte(OutputStream out, boolean[] sendDummyByte) throws IOException {
        if (sendDummyByte[0]) {
            // send one byte so the client may read() to detect a connection error
            out.write(0);
            sendDummyByte[0] = false;
        }
    }

    public static DesktopConnection open(int scid, boolean tunnelForward, boolean video, boolean audio, boolean control, boolean sendDummyByte,
            String tunnelHost, int tunnelPort) throws IOException {
        String socketName = getSocketName(scid);

        LocalSocket videoSocket = null;
        LocalSocket audioSocket = null;
        LocalSocket controlSocket = null;
        Socket tcpVideo = null;
        Socket tcpAudio = null;
        Socket tcpControl = null;
        boolean[] dummy = {sendDummyByte};

        try {
            if (tunnelHost != null) {
                // ── doc/13 补丁 1：TCP 出站直连（顺序 video→audio→control，与镜像 accept 顺序一致）──
                if (video) {
                    tcpVideo = connectTcp(tunnelHost, tunnelPort);
                    writeDummyByte(tcpVideo.getOutputStream(), dummy);
                }
                if (audio) {
                    tcpAudio = connectTcp(tunnelHost, tunnelPort);
                    writeDummyByte(tcpAudio.getOutputStream(), dummy);
                }
                if (control) {
                    tcpControl = connectTcp(tunnelHost, tunnelPort);
                    writeDummyByte(tcpControl.getOutputStream(), dummy);
                }
            } else if (tunnelForward) {
                try (LocalServerSocket localServerSocket = new LocalServerSocket(socketName)) {
                    if (video) {
                        videoSocket = localServerSocket.accept();
                        writeDummyByte(videoSocket.getOutputStream(), dummy);
                    }
                    if (audio) {
                        audioSocket = localServerSocket.accept();
                        writeDummyByte(audioSocket.getOutputStream(), dummy);
                    }
                    if (control) {
                        controlSocket = localServerSocket.accept();
                        writeDummyByte(controlSocket.getOutputStream(), dummy);
                    }
                }
            } else {
                if (video) {
                    videoSocket = connect(socketName);
                }
                if (audio) {
                    audioSocket = connect(socketName);
                }
                if (control) {
                    controlSocket = connect(socketName);
                }
            }
        } catch (IOException | RuntimeException e) {
            if (videoSocket != null) {
                videoSocket.close();
            }
            if (audioSocket != null) {
                audioSocket.close();
            }
            if (controlSocket != null) {
                controlSocket.close();
            }
            closeQuietly(tcpVideo);
            closeQuietly(tcpAudio);
            closeQuietly(tcpControl);
            throw e;
        }

        return new DesktopConnection(videoSocket, audioSocket, controlSocket, tcpVideo, tcpAudio, tcpControl);
    }

    private static String getSocketName(int scid) {
        if (scid == -1) {
            // If no SCID is set, use "scrcpy" to simplify using scrcpy-server alone
            return SOCKET_NAME_PREFIX;
        }

        return SOCKET_NAME_PREFIX + String.format("_%08x", scid);
    }

    private OutputStream getFirstOutputStream() {
        if (videoOut != null) {
            return videoOut;
        }
        if (audioOut != null) {
            return audioOut;
        }
        return controlOut;
    }

    public void shutdown() throws IOException {
        if (videoSocket != null) {
            videoSocket.shutdownInput();
            videoSocket.shutdownOutput();
        }
        if (audioSocket != null) {
            audioSocket.shutdownInput();
            audioSocket.shutdownOutput();
        }
        if (controlSocket != null) {
            controlSocket.shutdownInput();
            controlSocket.shutdownOutput();
        }
        // TCP sockets: no half-close; close() terminates the connection
    }

    public void close() throws IOException {
        if (videoSocket != null) {
            videoSocket.close();
        }
        if (audioSocket != null) {
            audioSocket.close();
        }
        if (controlSocket != null) {
            controlSocket.close();
        }
        closeQuietly(tcpVideo);
        closeQuietly(tcpAudio);
        closeQuietly(tcpControl);
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    public void sendDeviceMeta(String deviceName) throws IOException {
        byte[] buffer = new byte[DEVICE_NAME_FIELD_LENGTH];

        byte[] deviceNameBytes = deviceName.getBytes(StandardCharsets.UTF_8);
        int len = StringUtils.getUtf8TruncationIndex(deviceNameBytes, DEVICE_NAME_FIELD_LENGTH - 1);
        System.arraycopy(deviceNameBytes, 0, buffer, 0, len);
        // byte[] are always 0-initialized in java, no need to set '\0' explicitly

        OutputStream out = getFirstOutputStream();
        IO.writeFully(out, buffer, 0, buffer.length);
    }

    /** doc/13 补丁 1：视频流输出（替代 getVideoFd()） */
    public OutputStream getVideoOutputStream() {
        return videoOut;
    }

    /** doc/13 补丁 1：音频流输出（audio=false 时为 null，不消费） */
    public OutputStream getAudioOutputStream() {
        return audioOut;
    }

    public ControlChannel getControlChannel() {
        return new ControlChannel(controlIn, controlOut);
    }
}
