package com.hchenpan.carplay.client;

import java.net.ServerSocket;
import java.net.Socket;

/**
 * 全局连接管理器：缓存所有活跃的 socket 引用，切换模式时统一关闭。
 * 关闭 socket 会让阻塞在 read() 上的线程立即抛 IOException 退出——所有线程干净终止。
 * SimpleReceiverActivity 和 FloatService 共用（同一进程内的 static 字段）。
 */
public final class ConnMgr {
    private static ServerSocket serverSocket;
    private static Socket videoSocket, controlSocket;

    public static void setServerSocket(ServerSocket s) { serverSocket = s; }
    public static void setVideoSocket(Socket s) { videoSocket = s; }
    public static void setControlSocket(Socket s) { controlSocket = s; }

    /** 杀死所有连接和线程（关闭 socket → 阻塞的 read 全部抛异常退出） */
    public static void killAll() {
        try { if (videoSocket != null) videoSocket.close(); } catch (Exception ignored) {}
        try { if (controlSocket != null) controlSocket.close(); } catch (Exception ignored) {}
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        videoSocket = null;
        controlSocket = null;
        serverSocket = null;
    }
}
