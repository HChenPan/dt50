package com.hchenpan.carplay.host.server;

import com.hchenpan.carplay.host.adb.Diag;
import com.hchenpan.carplay.host.adb.LocalAdbClient;

import io.github.muntashirakon.adb.AdbStream;
import java.io.IOException;

/**
 * 零残留拉起（doc/13 1.5a）：CLASSPATH 指向 app-host 自身 base.apk（补丁版 scrcpy-server 已内嵌 classes.dex）。
 * - pm path 现取路径，不缓存（App 更新后路径变化）
 * - shell 长驻流保持打开 = server 存活探针；关流 → server 因 EOF 退出（关流即停）
 * - 参数与 doc/12 §3.4 的差异：追加 tunnel_forward=true（配合补丁 1 出站直连）+
 *   send_device_meta=false + send_dummy_byte=false（接收端流头解析需要，已对 scrcpy v2.4 源码核对）
 */
public final class ServerLauncher implements AutoCloseable {

    private static final String TAG = "ServerLauncher";
    private static final String PKG = "com.hchenpan.carplay.host";

    private final LocalAdbClient adb;
    private AdbStream session;
    /** 最近一次拉起的分类与末尾输出（失败时供 monitor 上屏/记录） */
    private volatile String lastFailure;

    public ServerLauncher(LocalAdbClient adb) {
        this.adb = adb;
    }

    public String lastFailure() {
        return lastFailure;
    }

    /** 经自连 shell 拉起 server；onLine 承载 server stdout（HUD 指标）；返回句柄 stop() 即停止投屏 */
    public void launch(String receiverIp, LocalAdbClient.LineConsumer onLine, Runnable onExit) throws Exception {
        launch(receiverIp, com.hchenpan.carplay.common.Protocol.DATA_PORT, onLine, onExit);
    }

    public void launch(String tunnelHost, int tunnelPort, LocalAdbClient.LineConsumer onLine, Runnable onExit) throws Exception {
        launch(tunnelHost, tunnelPort, false, onLine, onExit);
    }

    /** P2P 模式：tunnel 指向 LocalP2pRelay（127.0.0.1:relay），中继再 bindSocket 转发车机（R2 方案 A）。
     *  异常分类（2026-12-04 专家方案）：EOF/SocketException = ADB_SHELL_STREAM_EOF（adbd tcp 模式断流），
     *  其余 = 启动失败——分类写入 lastFailure 供 monitor 上屏定位。
     *  【4A-1 2026-12-10】audio=true → server 三 socket（video→audio→control，Opus 128k）；
     *  车机端经自描述 peek 分类（doc/40 §二），默认 false 零回归。 */
    public void launch(String tunnelHost, int tunnelPort, boolean audio, LocalAdbClient.LineConsumer onLine, Runnable onExit) throws Exception {
        Diag.event("server", "ServerLauncher.launch(tunnelHost=" + tunnelHost
                + ", tunnelPort=" + tunnelPort + ", audio=" + audio + ")");
        String resolve = "$(pm path " + PKG + " | grep base | head -n 1 | cut -d: -f2)";
        String cmd = "CLASSPATH=" + resolve + " app_process / " + com.hchenpan.carplay.common.Protocol.SERVER_CLASS
                + " " + com.hchenpan.carplay.common.Protocol.SRV_VER
                + " log_level=info max_size=1280 max_fps=60 video_bit_rate=6000000"
                + " audio=" + (audio ? "true" : "false")
                + (audio ? " audio_codec=raw audio_bit_rate=1536000" : "")
                + " tunnel_host=" + tunnelHost + " tunnel_port=" + tunnelPort
                + " tunnel_forward=true"
                + " send_device_meta=false send_dummy_byte=false";
        try {
            session = adb.openShellStream(cmd, onLine, onExit);
            lastFailure = null;
        } catch (java.io.EOFException | java.net.SocketException e) {
            // adbd TCP 模式特性：网络拓扑变更/省电策略时 adbd 静默重启 → shell 流 FIN/RST（EOF）
            // 2026-12-04 实测：此为"拉起后立即断开"的主因之一，上层应触发 mDNS 端口重解析
            lastFailure = "ADB_SHELL_STREAM_EOF: " + e.getMessage();
            Diag.event("server", lastFailure);
            throw new IOException(lastFailure, e);
        } catch (Exception e) {
            lastFailure = "LAUNCH_ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            Diag.event("server", lastFailure);
            throw e;
        }
    }

    /** 关闭长驻流 → adbd 侧 EOF → server 进程退出（关流即停） */
    @Override
    public void close() {
        Diag.event("server", "ServerLauncher.close() had=" + (session != null));
        if (session != null) {
            try {
                session.close();
            } catch (IOException ignored) {
            }
            session = null;
        }
    }
}
