package com.hchenpan.carplay.common.audio;

/**
 * SCO 会话纯 Java 状态机（4A-3，doc/41 3-x；专家预审红线三：能量门限与 8s 首声 deadline 解耦，
 * 零 Android 依赖可 JVM 单测）。双轨接入层见 app-host DualTrackScoManager。
 *
 * <p>状态流：IDLE → {@link #start()} → CONNECTING →（SCO 广播/设备回调 CONNECTED）→
 * {@link #onScoConnected} → WARMING（400ms 静音预热，专家红线二）→ {@link #onWarmupComplete} →
 * LISTENING（此刻才启动 8s 首声 deadline + 能量门控）→ 连续 {@link #CONSECUTIVE_HIGH_FRAMES} 帧
 * 峰值 ≥ 阈值 → READY（hasDetectedValidAudio）；8s 内始终低于阈值 → FALLBACK（回退手机内置麦）。
 * 活动态收到 SCO 断开 → IDLE（回退钩子）；{@link #release()} 幂等（专家红线五）。
 *
 * <p>时间来源：所有时间参数由调用方传入单调毫秒（SystemClock.elapsedRealtime()）——本类不持时钟，
 * 单测可确定性推演任意时序。
 *
 * <p>线程契约：所有方法必须由单一控制线程串行调用（DualTrackScoManager 的控制 Handler 线程）；
 * synchronized 仅为 getState/hasDetectedValidAudio 跨线程查询兜底，不构成并发写契约。
 *
 * <p>互扰防御（专家红线四）：onScoReady / onScoFallbackOrReleased 两钩子供 4A-4 挂 0xF1
 * ACTIVE/撤销——MODE_IN_COMMUNICATION + SCO 激活会引发媒体流路由切换（REMOTE_SUBMIX 并发语义），必须带内通知车机。
 */
public final class ScoSessionController {

    public enum State { IDLE, CONNECTING, WARMING, LISTENING, READY, FALLBACK }

    /** 回退/释放原因（上报 UI 与 0xF1 钩子） */
    public static final String REASON_FIRST_SOUND_TIMEOUT = "FIRST_SOUND_TIMEOUT";
    public static final String REASON_SCO_LOST = "SCO_LOST";
    public static final String REASON_RELEASED = "RELEASED";

    /** 静音预热时长（专家红线二：激活底层蓝牙 HAL 时钟） */
    public static final long WARMUP_MS = 400L;
    /** 首声 deadline：仅在 WARMING 完成后启动（专家红线三：与预热解耦） */
    public static final long FIRST_SOUND_DEADLINE_MS = 8000L;
    /** 能量阈值默认值（专家初值 150；3-5 在 BT 耳机实测校准后回填 doc/41 §五） */
    public static final int DEFAULT_ENERGY_THRESHOLD = 150;
    /** 连续超阈值帧数：3 帧 ≈ 60ms（20ms/帧） */
    public static final int CONSECUTIVE_HIGH_FRAMES = 3;
    /**
     * 路由切换瞬态跳过帧数：进入 LISTENING 后前 5 帧（≈100ms）为 AudioRecord 切入蓝牙 mSBC
     * 通道时 DSP 增控制（AGC）/直流偏置滤波未收敛的开关冲击脉冲（Pop Noise），强制静默跳过、
     * 不参与门限计数（2026-12-11 批次 1 实测：瞬态峰值 237~491，稳态底噪 ≤222——专家批次 2 拍板）。
     */
    public static final int ROUTE_SWITCH_SKIP_FRAMES = 5;

    /** 状态机回调（调用线程 = 控制线程） */
    public interface Listener {
        /** 首声命中（hasDetectedValidAudio 置位、deadline 取消语义）——每会话至多一次 */
        void onScoReady();

        /** 回退或释放（首声超时 / SCO 断链 / 主动释放）——每次会话终结至多一次 */
        void onScoFallbackOrReleased(String reason);
    }

    private final Listener listener;
    private State state = State.IDLE;
    private long firstSoundDeadlineMs;
    private int consecutiveHigh;
    private boolean hasDetectedValidAudio;
    private boolean readyFired;
    private int energyThreshold = DEFAULT_ENERGY_THRESHOLD;
    private int skipFramesRemaining; // LISTENING 入口的路由切换瞬态跳过余量（仅有效帧消耗）

    public ScoSessionController(Listener listener) {
        this.listener = listener;
    }

    /** 请求开启会话：IDLE/FALLBACK → CONNECTING。重复 start 或非空闲态返回 false。 */
    public synchronized boolean start() {
        if (state != State.IDLE && state != State.FALLBACK) {
            return false;
        }
        state = State.CONNECTING;
        consecutiveHigh = 0;
        hasDetectedValidAudio = false;
        readyFired = false;
        firstSoundDeadlineMs = 0L;
        return true;
    }

    /** SCO 已连接（广播/设备回调）：CONNECTING → WARMING。其他态忽略。 */
    public synchronized boolean onScoConnected(long nowMs) {
        if (state != State.CONNECTING) {
            return false;
        }
        state = State.WARMING;
        consecutiveHigh = 0;
        skipFramesRemaining = 0;
        return true;
    }

    /** 静音预热完成：WARMING → LISTENING，此刻启动 8s 首声 deadline。其他态忽略。 */
    public synchronized boolean onWarmupComplete(long nowMs) {
        if (state != State.WARMING) {
            return false;
        }
        state = State.LISTENING;
        consecutiveHigh = 0;
        skipFramesRemaining = ROUTE_SWITCH_SKIP_FRAMES; // 门控入口重置瞬态跳过（每会话独立）
        firstSoundDeadlineMs = nowMs + FIRST_SOUND_DEADLINE_MS;
        return true;
    }

    /** LISTENING 态的 deadline 绝对时刻（供接入层调度定时器）；非 LISTENING 返回 0。 */
    public synchronized long getFirstSoundDeadlineMs() {
        return state == State.LISTENING ? firstSoundDeadlineMs : 0L;
    }

    /**
     * 喂入一帧录音 PCM（20ms @16kHz 单声道预期）。仅 LISTENING 参与门控；
     * READY 恒 true（已命中）；其余态忽略恒 false。
     *
     * @param frame PCM 帧
     * @param len   有效样本数（≤ frame.length；0/negative 忽略）
     * @return 当前 hasDetectedValidAudio
     */
    public synchronized boolean onPcmFrame(short[] frame, int len) {
        if (state == State.READY) {
            return true;
        }
        if (state != State.LISTENING || frame == null || len <= 0) {
            return hasDetectedValidAudio;
        }
        if (skipFramesRemaining > 0) {
            // 路由切换瞬态（Pop Noise）：静默丢弃，不消耗连续计数、不触发命中；deadline 不受影响
            skipFramesRemaining--;
            return hasDetectedValidAudio;
        }
        int peak = 0;
        for (int i = 0; i < len; i++) {
            int v = frame[i];
            if (v < 0) {
                v = -v;
            }
            if (v > peak) {
                peak = v;
            }
        }
        if (peak >= energyThreshold) {
            consecutiveHigh++;
        } else {
            consecutiveHigh = 0;
        }
        if (consecutiveHigh >= CONSECUTIVE_HIGH_FRAMES && !readyFired) {
            state = State.READY;
            hasDetectedValidAudio = true;
            readyFired = true;
            if (listener != null) {
                listener.onScoReady();
            }
        }
        return hasDetectedValidAudio;
    }

    /**
     * 首声 deadline 到点（接入层定时器回调）。仅 LISTENING 且 now ≥ deadline 才触发回退；
     * READY（已命中）/ 提前 / 其他态一律忽略。触发后置 FALLBACK 并回调 onScoFallbackOrReleased。
     */
    public synchronized boolean onDeadlineElapsed(long nowMs) {
        if (state != State.LISTENING || nowMs < firstSoundDeadlineMs) {
            return false;
        }
        state = State.FALLBACK;
        if (listener != null) {
            listener.onScoFallbackOrReleased(REASON_FIRST_SOUND_TIMEOUT);
        }
        return true;
    }

    /** SCO 断链：活动态（CONNECTING/WARMING/LISTENING/READY）→ IDLE + 回退钩子（SCO_LOST）。 */
    public synchronized boolean onScoDisconnected() {
        if (state != State.CONNECTING && state != State.WARMING
                && state != State.LISTENING && state != State.READY) {
            return false;
        }
        state = State.IDLE;
        if (listener != null) {
            listener.onScoFallbackOrReleased(REASON_SCO_LOST);
        }
        return true;
    }

    /**
     * 幂等释放（专家红线五）：活动态 → IDLE + 回退钩子（RELEASED）；FALLBACK → IDLE（钩子已在
     * 转 FALLBACK 时发放，不重复）；IDLE → 无操作。重复调用无副作用。
     */
    public synchronized void release() {
        if (state == State.CONNECTING || state == State.WARMING
                || state == State.LISTENING || state == State.READY) {
            state = State.IDLE;
            if (listener != null) {
                listener.onScoFallbackOrReleased(REASON_RELEASED);
            }
        } else if (state == State.FALLBACK) {
            state = State.IDLE;
        }
    }

    /** 能量阈值在线可调（3-5 实测校准入口）。 */
    public synchronized void setEnergyThreshold(int threshold) {
        this.energyThreshold = threshold;
    }

    /** 当前生效的能量阈值（诊断日志用；定版 600=2026-12-11 批次 2 校准，4B 实车重标定）。 */
    public synchronized int getEnergyThreshold() {
        return energyThreshold;
    }

    public synchronized State getState() {
        return state;
    }

    public synchronized boolean hasDetectedValidAudio() {
        return hasDetectedValidAudio;
    }
}
