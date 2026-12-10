package com.hchenpan.carplay.client;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 阶段三 3.6 自启链：开机 → FloatService。
 * FloatService.onCreate 统一自动启动 CarLinkService（GO 建群 + BLE 广播），
 * 任何启动源（开机/手动/START_STICKY 重启）行为一致。
 * 2026-12-04 修复：manifest 声明了本类但类文件缺失，BOOT_COMPLETED 到达时
 * ClassNotFoundException 被系统静默吞掉——车机重启后投屏无法恢复的直接根因。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Diag.event("boot", "BootReceiver.onReceive(action=" + intent.getAction() + ")");
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            Diag.event("boot", "BOOT_COMPLETED → startForegroundService(FloatService)");
            context.startForegroundService(new Intent(context, FloatService.class));
        }
    }
}
