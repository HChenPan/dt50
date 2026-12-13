package com.hchenpan.carplay.client;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * 桌面"悬浮窗"入口（Manifest 中 activity-alias 指向此 Activity）：
 * Theme.NoDisplay —— 启动 FloatService 显示面板后立即 finish，不闪全屏。
 * 面板最小化（−）后可从桌面图标直接恢复，无需先开全屏再切换。
 * 注意：本 Activity 从桌面启动瞬间应用处于前台，startService 合法。
 */
public class FloatingPanelEntryActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            Diag.bp("APP.入口", "launcher→float cmd（闪退诊断锚点）"); // 【4B-0】
        } catch (Exception ignored) {
        }
        startForegroundService(new Intent(this, FloatService.class).putExtra("cmd", "float"));
        finish();
    }
}
