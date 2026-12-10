package com.hchenpan.carplay.host.access;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;

import com.hchenpan.carplay.host.adb.Diag;

/**
 * 全局无障碍服务（预留空壳，2026-12-04 专家权限清单整合）：
 * 零 ADB 下提供虚拟导航、模拟触控（dispatchGesture）、窗口内容捕获能力。
 * 需用户在 系统设置→无障碍 中手动启用后系统才会绑定；未启用期间本类不实例化。
 * 后续按需在此实现具体手势/捕获逻辑，manifest 声明已就位。
 */
public class CarLinkAccessibilityService extends AccessibilityService {

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Diag.event("access", "无障碍服务已连接（系统绑定成功）");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 预留：窗口状态变化/内容捕获逻辑按需实现
    }

    @Override
    public void onInterrupt() {
        // 预留：无障碍中断处理
    }
}
