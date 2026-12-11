package com.hchenpan.carplay.client;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.hchenpan.carplay.common.Protocol;

/**
 * 纯 UI 壳（doc/13 阶段二方案 A 收尾）：全屏 SurfaceView（letterbox 居中）+ HUD + 按钮。
 * 零网络/解码代码——accept/decode/触控出站全部由 FloatService 独占持有：
 *   surfaceCreated   → FloatService.setRenderTarget(surface)（setOutputSurface 无缝换面）
 *   surfaceDestroyed → FloatService.setRenderTarget(null)（服务自动回落悬浮窗面板）
 *   onTouchEvent     → FloatService.sendTouchPacket（服务端出站队列单点发送）
 *   息屏/亮屏按钮    → FloatService.sendDisplayPowerSignal
 * 触控坐标：屏幕绝对坐标 - SurfaceView 偏移，clamp 后线性映射 video 域（letterbox 修正）。
 */
public class SimpleReceiverActivity extends Activity {

    private static final String TAG = "MirrorClient";

    private TextView hud;
    private Button btnOff, btnOn;
    private AspectRatioSurfaceView surfaceView;
    private volatile int videoW, videoH;
    private long lastMoveAt, lastDbgAt;

    private static volatile SimpleReceiverActivity live;

    /** 【4B-2 交互】服务侧固定拖手切换：全屏退后台（悬浮窗模式，渲染面无缝落回面板）。 */
    public static void moveBackIfUp() {
        SimpleReceiverActivity a = live;
        if (a != null) {
            a.moveTaskToBack(true);
        }
    }

    /**
     * 定位权限两步递进申请（2026-12-04 专家铁律）：
     * Android 11+ 把 ACCESS_FINE_LOCATION 与 ACCESS_BACKGROUND_LOCATION 放同一数组
     * requestPermissions → 系统静默拒绝整个请求（连弹窗都不出）。
     * 第一步：只申请 FINE（拿"仅在使用中允许"）；
     * 第二步：结果回调后单独申请 BACKGROUND → 系统跳转应用专属定位权限页，
     * 页面上此时才会渲染"始终允许"供用户手动勾选。
     */
    private void requestLocationTwoStep() {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.ACCESS_FINE_LOCATION}, 100);
        } else if (checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // FINE 已有（历史版本授权）：直接补第二步
            requestPermissions(new String[]{
                    android.Manifest.permission.ACCESS_BACKGROUND_LOCATION}, 101);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 100) {
            boolean fineOk = grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (fineOk && checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                // 两步递进第二步：单独申请，系统跳设置页出现"始终允许"
                requestPermissions(new String[]{
                        android.Manifest.permission.ACCESS_BACKGROUND_LOCATION}, 101);
            }
        } else if (requestCode == 101) {
            boolean bgOk = grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            Diag.event("perm", "后台定位第二步结果 granted=" + bgOk
                    + (bgOk ? "（始终允许 ✓ 息屏后台广播就绪）" : "（用户未勾选始终允许）"));
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        requestLocationTwoStep();

        // 服务是唯一网络/解码持有者：确保它已启动（Activity 只是渲染/触控外壳）
        startForegroundService(new Intent(this, FloatService.class));

        live = this;
        // 【4B-2 交互】竖向布局：视频区(weight 1) + 控件条——画面按比例 letterbox 于视频区内，
        // 不再被底部按钮遮挡（用户裁定：画面避让按钮，比例不变）
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        FrameLayout videoArea = new FrameLayout(this);
        surfaceView = new AspectRatioSurfaceView(this);
        surfaceView.getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(android.view.SurfaceHolder holder) {
                FloatService.setRenderTarget(holder.getSurface());
            }

            @Override
            public void surfaceChanged(android.view.SurfaceHolder h, int f, int w, int ht) {
            }

            @Override
            public void surfaceDestroyed(android.view.SurfaceHolder holder) {
                // 服务自动回落到悬浮窗面板 surface（面板不可用时延迟亮出面板）
                FloatService.setRenderTarget(null);
            }
        });
        videoArea.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        // 【4B-2 交互】全屏模式边缘条（固定拖手）：overlay 把手在多屏车机上不保证覆盖本
        // Activity 显示器——Activity 内自绘把手保真可见；点击回悬浮窗
        View edgeHandle = new View(this);
        android.graphics.drawable.GradientDrawable handleBg = new android.graphics.drawable.GradientDrawable();
        handleBg.setCornerRadius(10 * getResources().getDisplayMetrics().density);
        handleBg.setColor(0xCC2E7D32);
        edgeHandle.setBackground(handleBg);
        edgeHandle.setOnClickListener(v -> {
            FloatService.exitFullscreenToPanel();
            SimpleReceiverActivity.moveBackIfUp();
        });
        videoArea.addView(edgeHandle, new FrameLayout.LayoutParams(
                (int) (14 * getResources().getDisplayMetrics().density),
                (int) (96 * getResources().getDisplayMetrics().density),
                Gravity.END | Gravity.CENTER_VERTICAL));
        root.addView(videoArea, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        // 【4B-2 交互】"悬浮窗"按钮移除：屏幕边缘固定拖手为唯一模式切换点
        btnOff = mkBtn("息屏", v -> FloatService.sendDisplayPowerSignal(false));
        btnOn = mkBtn("亮屏", v -> FloatService.sendDisplayPowerSignal(true));
        controls.addView(btnOff, bp);
        controls.addView(btnOn, bp);
        root.addView(controls, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView overlayInfo = new TextView(this);
        overlayInfo.setTextColor(Color.rgb(0, 200, 0));
        overlayInfo.setTextSize(12f);
        overlayInfo.setText("等待被控端连接（27183）…");
        videoArea.addView(overlayInfo, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        hud = overlayInfo;

        setContentView(root);

        // cmd 联调通道：float（显示面板并让位）/ dock / expand（收展压测触发，见 onNewIntent）
        relayDebugCmd(getIntent());

        // auto=screenoff/screenon：联调基建（am start extras 触发，等连接后自动发一次信令）
        String auto = getIntent() != null ? getIntent().getStringExtra("auto") : null;
        if ("screenoff".equals(auto) || "screenon".equals(auto)) {
            final boolean on = "screenon".equals(auto);
            new Thread(() -> {
                try {
                    for (int i = 0; i < 60 && !FloatService.isConnected(); i++) {
                        Thread.sleep(500);
                    }
                    if (!FloatService.isConnected()) {
                        return;
                    }
                    FloatService.sendDisplayPowerSignal(on);
                    Thread.sleep(6000);
                    FloatService.sendDisplayPowerSignal(!on);
                } catch (Exception ignored) {
                }
            }, "auto-t7").start();
        }
    }

    /** cmd 联调通道中继：dock/expand 走 single-top onNewIntent（Activity 已在前台时零 surface churn） */
    private void relayDebugCmd(Intent it) {
        if (it == null) {
            return;
        }
        String cmd = it.getStringExtra("cmd");
        if ("dock".equals(cmd) || "expand".equals(cmd) || "float".equals(cmd)
                || "go".equals(cmd) || "stopgo".equals(cmd)) {
            startService(new Intent(this, FloatService.class).putExtra("cmd", cmd));
            if ("float".equals(cmd)) {
                finish(); // 仅 float 让位；dock/expand 保持前台（压测期间 single-top 零重建）
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        relayDebugCmd(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        FloatService.setStatusListener(this, (msg, connected) -> {
            hud.setText(msg);
            btnOff.setEnabled(connected);
            btnOn.setEnabled(connected);
            if (connected) {
                syncVideoRatio();
            }
        });
        // 服务可能早已连接（悬浮窗在先）：立即同步状态，不等下一次事件
        boolean conn = FloatService.isConnected();
        btnOff.setEnabled(conn);
        btnOn.setEnabled(conn);
        if (conn) {
            syncVideoRatio();
        }
    }

    @Override
    protected void onDestroy() {
        FloatService.clearStatusListener(this);
        live = null;
        super.onDestroy();
    }

    private void syncVideoRatio() {
        int[] vs = FloatService.videoSize();
        if (vs != null && vs[0] > 0) {
            videoW = vs[0];
            videoH = vs[1];
            surfaceView.setRatio((double) videoW / videoH);
        }
    }

    // ────── 触控转发（letterbox 修正：屏幕绝对坐标 - SurfaceView 偏移，clamp 后线性映射）──────

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (FloatService.interceptMirrorTap(e)) {
            return true; // 息屏态双击唤醒手势：不注入
        }
        if (!FloatService.isConnected() || videoW == 0 || surfaceView == null) {
            return false;
        }
        int[] loc = new int[2];
        surfaceView.getLocationOnScreen(loc);
        int sw = surfaceView.getWidth();
        int sh = surfaceView.getHeight();
        if (sw == 0 || sh == 0) {
            return false;
        }

        // 触控诊断（联调对照用，节流 200ms）
        if (e.getActionMasked() != MotionEvent.ACTION_MOVE
                || System.currentTimeMillis() - lastDbgAt > 200) {
            lastDbgAt = System.currentTimeMillis();
            StringBuilder ids = new StringBuilder();
            for (int i = 0; i < e.getPointerCount(); i++) {
                float vx = clamp(e.getRawX(i) - loc[0], 0, sw - 1);
                float vy = clamp(e.getRawY(i) - loc[1], 0, sh - 1);
                ids.append(e.getPointerId(i)).append('(').append((int) vx).append(',').append((int) vy).append(") ");
            }
            Log.i("TouchDbg", "action=" + e.getActionMasked() + " idx=" + e.getActionIndex()
                    + " ptrs=" + ids + " view=" + sw + "x" + sh);
        }

        try {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    sendTouch(e, 0, loc, sw, sh, 0xFFFF);
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    sendTouch(e, e.getActionIndex(), loc, sw, sh, 0xFFFF);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (System.currentTimeMillis() - lastMoveAt > 8) { // MOVE 节流 8ms
                        lastMoveAt = System.currentTimeMillis();
                        for (int i = 0; i < e.getPointerCount(); i++) {
                            sendTouch(e, i, loc, sw, sh, 0xFFFF);
                        }
                    }
                    break;
                case MotionEvent.ACTION_POINTER_UP:
                    sendTouch(e, e.getActionIndex(), loc, sw, sh, 0);
                    break;
                case MotionEvent.ACTION_UP:
                    sendTouch(e, 0, loc, sw, sh, 0);
                    break;
                case MotionEvent.ACTION_CANCEL:
                    for (int i = 0; i < e.getPointerCount(); i++) {
                        sendTouch(e, i, loc, sw, sh, 0);
                    }
                    break;
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    private void sendTouch(MotionEvent e, int i, int[] loc, int sw, int sh, int pressure) {
        float rx = e.getRawX(i) - loc[0], ry = e.getRawY(i) - loc[1];
        // letterbox 过滤（doc/03）：黑边区指针跳过注入
        float scale = Math.min((float) sw / videoW, (float) sh / videoH);
        int cw = (int) (videoW * scale), ch = (int) (videoH * scale);
        int ox = (sw - cw) / 2, oy = (sh - ch) / 2;
        if (rx < ox || rx > ox + cw || ry < oy || ry > oy + ch) {
            return;
        }
        float vx = clamp(rx, 0, sw - 1);
        float vy = clamp(ry, 0, sh - 1);
        int action;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                action = Protocol.ACTION_MOVE;
                break;
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                action = Protocol.ACTION_DOWN;
                break;
            default: // UP / POINTER_UP / CANCEL
                action = Protocol.ACTION_UP;
                break;
        }
        FloatService.sendTouchPacket(Protocol.injectTouch(action, e.getPointerId(i),
                (int) (vx / sw * videoW), (int) (vy / sh * videoH), videoW, videoH, pressure));
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : Math.min(v, max);
    }

    private Button mkBtn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }
}
