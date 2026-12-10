package com.hchenpan.carplay.client.access;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import com.hchenpan.carplay.client.Diag;

/**
 * 通知监听服务（预留空壳，2026-12-04 专家权限清单整合）：
 * 零 ADB 下读取系统通知流，用于后台剪贴板同步与媒体状态感知。
 * 需用户在 系统设置→通知访问 中授权后系统才会绑定；未授权期间本类不实例化。
 */
public class CarLinkNotificationListener extends NotificationListenerService {

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        Diag.event("access", "通知监听服务已连接（系统授权成功）");
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        // 预留：通知捕获/剪贴板同步逻辑按需实现
    }
}
