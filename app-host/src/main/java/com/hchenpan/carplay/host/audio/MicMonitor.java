package com.hchenpan.carplay.host.audio;

import android.content.Context;
import android.media.AudioRecordingConfiguration;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import com.hchenpan.carplay.common.audio.MicSessionGate;
import com.hchenpan.carplay.host.adb.Diag;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 全局麦克风监听器（4A-4，doc/41 4-x；专家红线一）：AudioRecordingCallback 毫秒级感知
 * 第三方应用（微信/输入法/语音助手）开始/结束录音 → common {@link MicSessionGate}
 * （引用计数 + 300ms 释放防抖）→ {@link Listener#onMicActive()}/{@link Listener#onMicReleased()}。
 *
 * <p><b>自激防线（专家红线一，最关键）</b>：本应用自身录音会话（{@link DualTrackScoManager}
 * 的 VOICE_COMMUNICATION 监控探针流 + 回退路由探针，专家点名的"晚释放 10ms 自激循环"场景）
 * 按AudioSessionId 在进入状态机前剔除（public SDK 无 getClientPackageName，会话 id 排除
 * 等价且更精准——探针会话 id 由 {@link SelfCaptureIds} 提供）；<b>第三方 VOICE_COMMUNICATION
 * （微信通话等）不过滤</b>——那是本功能的核心场景。
 *
 * <p>线程模型（仓库惯例）：HandlerThread "mic-monitor" 单控制线程持有全部状态与 gate；
 * AudioRecordingCallback 回调（binder 线程）一律 control.post。
 *
 * <p>模拟钩子：{@link #simulateExternalStart()}/{@link #simulateExternalStop()}（CMD:mic=
 * start|stop）直接驱动 gate，用于无第三方录音应用时的 4-1~4-4 验收。
 */
public final class MicMonitor {

    /** 本应用自身录音会话 id 提供器（DualTrackScoManager 探针会话，动态查询） */
    public interface SelfCaptureIds {
        int[] get();
    }

    public interface Listener {
        /** 首个外部录音会话激活（防抖内复 activ 不重发）——调用方发 0xF1[0x01]+startSco */
        void onMicActive();

        /** 全部外部会话结束且防抖耗尽——调用方发 0xF1[0x00]+releaseSco */
        void onMicReleased();
    }

    private final Context context;
    private final Listener listener;
    private final SelfCaptureIds selfCaptureIds;
    private final MicSessionGate gate;
    private final HandlerThread thread;
    private final Handler control;
    private final Set<Object> known = new HashSet<>(); // gate 会话镜像（差分用）
    private AudioManager audioManager;
    private AudioManager.AudioRecordingCallback callback;
    private Runnable pendingRelease;
    private int simSeq; // 模拟会话序号

    public MicMonitor(Context context, SelfCaptureIds selfCaptureIds, Listener listener) {
        this.context = context.getApplicationContext();
        this.selfCaptureIds = selfCaptureIds;
        this.listener = listener;
        this.gate = new MicSessionGate(new MicSessionGate.Listener() {
            @Override
            public void onMicActive() {
                Diag.bp("H-MIC.占用", "外部录音激活 → 0xF1[0x01] 秒发 + startSco 并行（不等 SCO 握手，专家时序联动）");
                MicMonitor.this.listener.onMicActive();
            }

            @Override
            public void onMicReleased() {
                Diag.bp("H-MIC.释放", "外部录音结束（300ms 防抖耗尽）→ 0xF1[0x00] + releaseSco");
                MicMonitor.this.listener.onMicReleased();
            }
        });
        thread = new HandlerThread("mic-monitor");
        thread.start();
        control = new Handler(thread.getLooper());
    }

    /** 注册系统录音回调（幂等）。 */
    public synchronized void register() {
        if (callback != null) {
            return;
        }
        audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            Diag.bp("H-MIC.注册失败", "AudioManager null");
            return;
        }
        callback = new AudioManager.AudioRecordingCallback() {
            @Override
            public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                control.post(() -> diff(configs));
            }
        };
        audioManager.registerAudioRecordingCallback(callback, control);
        Diag.bp("H-MIC.注册", "AudioRecordingCallback 已注册（mic-monitor 线程）");
    }

    /** 注销（幂等）。 */
    public synchronized void unregister() {
        if (callback != null && audioManager != null) {
            try {
                audioManager.unregisterAudioRecordingCallback(callback);
            } catch (Exception ignored) {
            }
        }
        callback = null;
        control.post(() -> {
            gate.reset();
            cancelPendingRelease();
            known.clear();
        });
    }

    /** 配置差分 → gate 会话增删（mic-monitor 线程）。 */
    private void diff(List<AudioRecordingConfiguration> configs) {
        int[] selfIds = selfCaptureIds != null ? selfCaptureIds.get() : new int[0];
        Set<Object> current = new HashSet<>();
        for (AudioRecordingConfiguration c : configs) {
            int sid = c.getClientAudioSessionId();
            boolean isSelf = false;
            for (int self : selfIds) {
                if (self == sid) {
                    isSelf = true; // 自激防线（专家红线一）：本应用探针会话按 AudioSessionId 剔除
                    break;
                }
            }
            if (!isSelf) {
                current.add(sid);
            }
        }
        boolean reactivated = false;
        for (Object sid : current) {
            if (!known.contains(sid) && gate.onRecordingStarted(sid)) {
                reactivated = true; // 防抖内复 activ：取消释放定时器
            }
        }
        for (Object sid : new ArrayList<>(known)) {
            // sim-* 会话由模拟钩子独家管理（系统 config 列表里没有它们，不能被真实
            // 差分误杀——2026-12-11 4-3 复测实证：对账时刻占用被真实事件清空）
            if (!current.contains(sid) && !String.valueOf(sid).startsWith("sim-")
                    && gate.onRecordingStopped(sid, SystemClock.elapsedRealtime())) {
                armPendingRelease();
            }
        }
        if (reactivated) {
            cancelPendingRelease();
        }
        known.clear();
        known.addAll(current);
    }

    private void armPendingRelease() {
        cancelPendingRelease();
        pendingRelease = () -> {
            pendingRelease = null;
            gate.onDebounceElapsed(SystemClock.elapsedRealtime());
        };
        control.postDelayed(pendingRelease, MicSessionGate.RELEASE_DEBOUNCE_MS);
    }

    private void cancelPendingRelease() {
        if (pendingRelease != null) {
            control.removeCallbacks(pendingRelease);
            pendingRelease = null;
        }
    }

    /** 当前是否处于占用期（诊断快照用）。 */
    public synchronized boolean isOccupied() {
        return gate.isOccupied();
    }

    /** 设备验收模拟钩子：合成外部录音会话（CMD:mic=start）。 */
    public void simulateExternalStart() {
        control.post(() -> {
            Object sid = "sim-" + simSeq++;
            if (gate.onRecordingStarted(sid)) {
                known.add(sid);
            }
        });
    }

    /** 设备验收模拟钩子：结束全部合成会话（CMD:mic=stop）。 */
    public void simulateExternalStop() {
        control.post(() -> {
            for (Object sid : new ArrayList<>(known)) {
                if (String.valueOf(sid).startsWith("sim-")) {
                    known.remove(sid);
                    if (gate.onRecordingStopped(sid, SystemClock.elapsedRealtime())) {
                        armPendingRelease();
                    }
                }
            }
        });
    }
}
