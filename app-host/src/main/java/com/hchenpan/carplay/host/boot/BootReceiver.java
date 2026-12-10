package com.hchenpan.carplay.host.boot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.util.Log;

import com.hchenpan.carplay.host.HostService;
import com.hchenpan.carplay.host.adb.Diag;

/**
 * 对策 A（doc/13 1.5b）：开机写 adb_wifi_enabled=1 静默重开无线调试
 * （WRITE_SECURE_SETTINGS 已 pm grant 一次性授权）。
 * 小米澎湃 OS 有效性为实测项 T3：无效时 MainActivity 检测后走对策 B（通知一键跳转）。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        // 【doc/28 范例4 2026-12-09】MY_PACKAGE_REPLACED：install -r 重装后自动拉起
        //（解决重装后 stopped-state 拦 BOOT_COMPLETED 的自启缺口——是否真投递待实测）
        boolean replaced = Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !replaced) {
            return;
        }
        if (replaced) {
            Diag.bp("BOOT.重装拉起", "ACTION_MY_PACKAGE_REPLACED → 重装后自动恢复（stopped-state 实测项）");
        }
        // 【doc/28 审计 2026-12-08】开机链埋点（原仅 Log.i 不进 diag.log——重启恢复
        // 实测时 adb_wifi_enabled 现值/写入结果全部不可追溯）。Diag 未 init 时 bp
        // 仍入内存环 + logcat（writeToFile 静默跳过），HostService.start 后恢复落盘。
        try {
            Diag.bp("BOOT.进入", "ACTION_BOOT_COMPLETED → 自启链开始");
            int cur = Settings.Global.getInt(context.getContentResolver(), "adb_wifi_enabled", -1);
            Diag.bp("BOOT.无线调试", "adb_wifi_enabled 现值=" + cur
                    + "（注意：实测系统会在 wifi 断开/服务同步时清零，写入≠点亮）");
            if (cur != 1) {
                Settings.Global.putInt(context.getContentResolver(), "adb_wifi_enabled", 1);
                int after = Settings.Global.getInt(context.getContentResolver(), "adb_wifi_enabled", -1);
                Diag.bp("BOOT.无线调试", "写入 1 → 回读=" + after
                        + (after == 1 ? "（写入保持，是否真点亮开关以 T3 实测为准）"
                        : "（**写入被系统即刻清零**——程序化开启无效实锤，走跳板/端口发现路径）"));
                Log.i("BootReceiver", "adb_wifi_enabled 已写入（回读=" + after + "）");
            }
        } catch (SecurityException e) {
            Diag.bp("BOOT.无线调试", "WRITE_SECURE_SETTINGS 未授权 → 写入跳过");
            Log.e("BootReceiver", "WRITE_SECURE_SETTINGS 未授权", e);
        } catch (Throwable t) {
            Diag.bp("BOOT.无线调试", "写入异常（忽略）: " + t);
        }
        // 阶段三 3.6 自启链：HostService 前台服务（自动模式恢复投屏；adbd 未就绪由自动模式重试循环兜底）
        Diag.bp("BOOT.自启", "HostService.start()（前台服务，FSM 接管后续链）");
        HostService.start(context);
    }
}
