package com.hchenpan.carplay.client.audio;

import android.content.Context;
import android.media.AudioRecordingConfiguration;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import com.hchenpan.carplay.common.audio.MicSessionGate;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 车机语音助手反向避让监听（4A-4，专家红线四/架构总纲第 6 条）。
 *
 * <p>车机自身录音（语音助手唤醒等）激活 → 投屏音频压低 10%（{@code setGain(0.1f)}）；
 * 全部录音结束 → 恢复 1.0f。与手机端 0xF1 的 setMuted 互不冲突（muted 优先级恒压过 gain）。
 *
 * <p>自滤（专家红线一同款）：本应用自身录音会话（clientPackageName == 本包名）不进状态机。
 * 复用 common {@link MicSessionGate}（引用计数 + 300ms 释放防抖，语义与手机端 MicMonitor 一致）。
 *
 * <p>线程模型：AudioRecordingCallback（binder 线程）→ "mic-duck" 控制线程串行处理，
 * gate 严格 confined。
 */
public final class MicDuckMonitor {

    /** 避让执行器（实现侧落 setGain(0.1f/1.0f)） */
    public interface Duck {
        void setDuck(boolean ducked);
    }

    private final Context context;
    private final Duck duck;
    private final MicSessionGate gate;
    private final HandlerThread thread;
    private final Handler control;
    private final Set<Object> known = new HashSet<>(); // gate 会话镜像（差分用）
    private AudioManagerHolder amHolder;                 // 惰性 AudioManager
    private android.media.AudioManager.AudioRecordingCallback callback;
    private Runnable pendingRelease;
    private int simSeq; // 模拟会话序号（CMD:duck=start|stop 验收钩子）

    private final class AudioManagerHolder {
        final android.media.AudioManager am;
        AudioManagerHolder(Context ctx) {
            am = (android.media.AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        }
    }

    public MicDuckMonitor(Context context, Duck duck) {
        this.context = context.getApplicationContext();
        this.duck = duck;
        this.gate = new MicSessionGate(new MicSessionGate.Listener() {
            @Override
            public void onMicActive() {
                com.hchenpan.carplay.client.Diag.bp("H-DUCK.避让", "车机侧录音激活 → setGain(0.1f)（投屏音压低 10%）");
                MicDuckMonitor.this.duck.setDuck(true);
            }

            @Override
            public void onMicReleased() {
                com.hchenpan.carplay.client.Diag.bp("H-DUCK.恢复", "车机侧录音结束（防抖耗尽）→ setGain(1.0f)");
                MicDuckMonitor.this.duck.setDuck(false);
            }
        });
        thread = new HandlerThread("mic-duck");
        thread.start();
        control = new Handler(thread.getLooper());
    }

    /** 注册系统录音回调（幂等；服务 onCreate 调用）。 */
    public synchronized void register() {
        if (callback != null) {
            return;
        }
        if (amHolder == null) {
            amHolder = new AudioManagerHolder(context);
        }
        if (amHolder.am == null) {
            com.hchenpan.carplay.client.Diag.bp("H-DUCK.注册失败", "AudioManager null");
            return;
        }
        callback = new android.media.AudioManager.AudioRecordingCallback() {
            @Override
            public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                control.post(() -> diff(configs));
            }
        };
        amHolder.am.registerAudioRecordingCallback(callback, control);
        com.hchenpan.carplay.client.Diag.bp("H-DUCK.注册", "AudioRecordingCallback 已注册（mic-duck 线程）");
    }

    /** 注销（幂等；服务 onDestroy 调用）。 */
    public synchronized void unregister() {
        if (callback != null && amHolder != null && amHolder.am != null) {
            try {
                amHolder.am.unregisterAudioRecordingCallback(callback);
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

    /** 配置差分 → gate 会话增删（mic-duck 线程）。 */
    private void diff(List<AudioRecordingConfiguration> configs) {
        // 车机侧无自身录音会话（仅播放），无需自滤；未来若加自身录音，按
        // AudioSessionId 排除（public SDK 无 getClientPackageName，手机端同款方案）
        Set<Object> current = new HashSet<>();
        for (AudioRecordingConfiguration c : configs) {
            current.add(c.getClientAudioSessionId());
        }
        boolean reactivated = false;
        for (Object sid : current) {
            if (!known.contains(sid) && gate.onRecordingStarted(sid)) {
                reactivated = true; // 防抖内复 activ：取消释放定时器
            }
        }
        for (Object sid : new HashSet<>(known)) {
            if (!current.contains(sid)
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

    /** 当前是否处于避让态（诊断用）。 */
    public synchronized boolean isDucking() {
        return gate.isOccupied();
    }

    /** 设备验收模拟钩子：合成车机侧外部录音会话（CMD:duck=start）。 */
    public void simulateStart() {
        control.post(() -> {
            Object sid = "sim-" + simSeq++;
            if (gate.onRecordingStarted(sid)) {
                known.add(sid);
            }
        });
    }

    /** 设备验收模拟钩子：结束合成会话（CMD:duck=stop）。 */
    public void simulateStop() {
        control.post(() -> {
            for (Object sid : new HashSet<>(known)) {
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
