package com.hchenpan.carplay.client;

import android.app.Application;
import android.os.Build;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 全局 Application（4B-0 实车预检新增，2026-12-11）：
 * ①Diag 最前置初始化（diag.log 从进程启动即可写，覆盖"闪退发生在 Service.onCreate 之前"的窗口）
 * ②全局未捕获异常兜底：崩溃栈 + 设备指纹（厂商/型号/API/版本）写 diag.log + filesDir/crash.log
 *   双落盘——8155/Flyme Auto 无 USB logcat 环境下仅凭 adb pull 即可拿到闪退现场（用户裁定需求）。
 * 捕获后交还原 handler（保留系统"应用已停止"语义），不吞崩溃。
 */
public class CarLinkClientApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            Diag.init(this);
        } catch (Exception ignored) {
        }
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            String report = buildReport(t, e);
            try {
                Diag.bp("CRASH", report);
            } catch (Exception ignored) {
            }
            try (FileWriter fw = new FileWriter(new File(getFilesDir(), "crash.log"), true)) {
                fw.write(report);
            } catch (Exception ignored) {
            }
            if (prev != null) {
                prev.uncaughtException(t, e); // 交还系统（崩溃对话框/进程终止语义不变）
            }
        });
        Diag.bp("APP.启动", "device=" + Build.MANUFACTURER + " " + Build.MODEL
                + " API=" + Build.VERSION.SDK_INT + " rel=" + Build.VERSION.RELEASE
                + " abi=" + Build.SUPPORTED_ABIS[0]);
    }

    private String buildReport(Thread t, Throwable e) {
        StringBuilder sb = new StringBuilder("===== CRASH ");
        sb.append(new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()));
        sb.append(" thread=").append(t.getName()).append('\n');
        sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" API=").append(Build.VERSION.SDK_INT)
                .append(" rel=").append(Build.VERSION.RELEASE).append('\n');
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        sb.append(sw);
        return sb.toString();
    }
}
