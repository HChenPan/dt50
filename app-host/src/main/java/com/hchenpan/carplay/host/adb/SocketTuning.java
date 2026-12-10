package com.hchenpan.carplay.host.adb;

import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.FileDescriptor;
import java.lang.reflect.Method;
import java.net.Socket;

/**
 * T7（2026-12-06 专家方案）：内核级 TCP_USER_TIMEOUT——发出的 TCP 包若在 timeoutMs 内
 * 未收到对端 ACK，内核立即断开连接并抛 ETIMEDOUT，杜绝 FIN-WAIT-1 / 发送队列死锁
 * 13-30 分钟（doc/17 Q-D：伴生网络策略路由表被静默销毁后旧 fwmark 包全部黑洞）。
 *
 * 与 R3 应用层 PING/PONG（SpecifierTcpKeepAlive 500ms×3）形成双保险：
 * 内核 2s 自杀释放 socket → relay 拷贝线程 ETIMEDOUT 退出 → 级联关闭（T6 socket 级重建）。
 *
 * 反射 Socket.getFileDescriptor$ 属 greylist：失败仅损失内核级兜底（应用层 watchdog 仍在），
 * 优雅降级不打断业务。
 */
public final class SocketTuning {

    private static final String TAG = "SocketTuning";
    /** Linux netinet/tcp.h: TCP_USER_TIMEOUT = 18（Android 11 OsConstants 未公开该常量，用字面量） */
    private static final int TCP_USER_TIMEOUT = 18;
    private static volatile Method getFdMethod;

    private SocketTuning() {
    }

    public static void setTcpUserTimeout(Socket socket, int timeoutMs) {
        try {
            Method m = getFdMethod;
            if (m == null) {
                synchronized (SocketTuning.class) {
                    if (getFdMethod == null) {
                        getFdMethod = Socket.class.getDeclaredMethod("getFileDescriptor$");
                        getFdMethod.setAccessible(true);
                    }
                    m = getFdMethod;
                }
            }
            FileDescriptor fd = (FileDescriptor) m.invoke(socket);
            if (fd != null && fd.valid()) {
                Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_USER_TIMEOUT, timeoutMs);
                Diag.event("net", "TCP_USER_TIMEOUT=" + timeoutMs + "ms 设置成功");
            }
        } catch (Throwable t) {
            // greylist 拦截/ROM 差异：降级为无内核兜底（R3 应用层 watchdog 仍在）
            Log.w(TAG, "设置 TCP_USER_TIMEOUT 失败（降级应用层 watchdog）: " + t);
            Diag.event("net", "TCP_USER_TIMEOUT 设置失败（降级）: " + t);
        }
    }
}
