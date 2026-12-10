package com.hchenpan.carplay.client.access;

import android.app.admin.DeviceAdminReceiver;

import com.hchenpan.carplay.client.Diag;

/**
 * 设备管理器（预留空壳，2026-12-04 专家权限清单整合）：
 * 零 ADB 下提供标准一键锁屏（force-lock）能力。
 * 需用户在 系统设置→设备管理器 中手动激活；未激活期间仅 manifest 声明生效。
 */
public class CarLinkDeviceAdminReceiver extends DeviceAdminReceiver {

    @Override
    public void onEnabled(android.content.Context context, android.content.Intent intent) {
        super.onEnabled(context, intent);
        Diag.event("access", "设备管理器已激活（一键锁屏能力就绪）");
    }
}
