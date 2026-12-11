package com.hchenpan.carplay.common.audio;

import java.util.ArrayList;
import java.util.List;

/**
 * 麦克风占用门控状态机（4A-4，doc/41 4-x；专家防坑红线一的可 JVM 化核心）。
 *
 * <p>语义：追踪<b>外部应用</b>录音会话的引用计数——首会话开始即 {@link Listener#onMicActive()}
 * （车机秒停音乐 + 投屏流静音 + 并行拉起 SCO，不等蓝牙握手）；全部会话结束后进入
 * {@link #RELEASE_DEBOUNCE_MS}=300ms 释放防抖窗口（微信/输入法切换说话态时 150~300ms 的
 * 注销-重建空档，专家红线一），窗口内新会话进来则取消释放且<b>不重复</b>触发 active；
 * 窗口耗尽才触发 {@link Listener#onMicReleased()}。
 *
 * <p><b>自激防线（专家红线一）</b>：本机（app-host 自身包名/uid，含 DualTrackScoManager 的
 * VOICE_COMMUNICATION 监控探针流）的过滤在调用方 MicMonitor 完成——外部会话进入本状态机前
 * 已剔除自身；本状态机只认外部会话。
 *
 * <p>时间来源：时间参数由调用方传入单调毫秒（SystemClock.elapsedRealtime()）——本类不持时钟，
 * 单测可确定性推演。线程契约：单一控制线程串行调用；synchronized 仅为跨线程查询兜底。
 */
public final class MicSessionGate {

    /** 释放防抖窗口：覆盖微信/输入法 150~300ms 的会话切换空档（专家红线一拍板值） */
    public static final long RELEASE_DEBOUNCE_MS = 300L;

    /** 麦会话回调（调用线程 = MicMonitor 控制线程） */
    public interface Listener {
        /** 首个外部录音会话激活（每次占用期恰一次；防抖内复 activ 不重发） */
        void onMicActive();

        /** 全部外部会话结束且防抖窗口耗尽（每次占用期终结恰一次） */
        void onMicReleased();
    }

    private enum State { IDLE, ACTIVE, DEBOUNCING }

    private final Listener listener;
    private final List<Object> sessions = new ArrayList<>();
    private State state = State.IDLE;
    private long releaseDeadlineMs;

    public MicSessionGate(Listener listener) {
        this.listener = listener;
    }

    /**
     * 外部录音会话开始。防抖窗口内到达：取消释放、回到 ACTIVE、不重复发 active。
     *
     * @param sessionId 录音会话标识（AudioRecordingCallback 的 session id，调用方保证非 null）
     * @return 是否为"新占用期"的首次激活（true=调用方应发 0xF1[0x01]+startSco）
     */
    public synchronized boolean onRecordingStarted(Object sessionId) {
        if (sessionId == null || sessions.contains(sessionId)) {
            return false; // 未知/重复会话忽略
        }
        sessions.add(sessionId);
        if (state == State.IDLE) {
            state = State.ACTIVE;
            if (listener != null) {
                listener.onMicActive();
            }
            return true;
        }
        if (state == State.DEBOUNCING) {
            state = State.ACTIVE; // 防抖内复 activ：取消释放，占用期延续，不重发
            releaseDeadlineMs = 0L;
        }
        return false;
    }

    /**
     * 外部录音会话结束。最后一个会话结束时进入防抖（此刻不发 released）。
     *
     * @param sessionId 录音会话标识
     * @param nowMs     当前单调毫秒（内部换算防抖 deadline）
     * @return 是否触发进入防抖窗口（true=调用方应 postDelayed(RELEASE_DEBOUNCE_MS) 后调
     *         {@link #onDebounceElapsed}）
     */
    public synchronized boolean onRecordingStopped(Object sessionId, long nowMs) {
        if (sessionId == null || !sessions.remove(sessionId)) {
            return false; // 未知会话忽略
        }
        if (!sessions.isEmpty() || state != State.ACTIVE) {
            return false; // 还有余量会话 / 非 ACTIVE 态不触发
        }
        state = State.DEBOUNCING;
        releaseDeadlineMs = nowMs + RELEASE_DEBOUNCE_MS;
        return true;
    }

    /**
     * 防抖窗口到点（调用方定时器回调）。仅 DEBOUNCING 且 now ≥ deadline 才释放；
     * 窗口内已复 activ（现 ACTIVE 态）则返回 false（调用方应取消该定时器）。
     *
     * @param nowMs 当前单调毫秒
     * @return 是否真正释放（true=调用方应发 0xF1[0x00]+releaseSco）
     */
    public synchronized boolean onDebounceElapsed(long nowMs) {
        if (state != State.DEBOUNCING || nowMs < releaseDeadlineMs) {
            return false; // 提前到点 / 已复 activ 忽略
        }
        state = State.IDLE;
        releaseDeadlineMs = 0L;
        if (listener != null) {
            listener.onMicReleased();
        }
        return true;
    }

    /** 防抖窗口是否仍在计时（诊断/定时器管理用）。 */
    public synchronized boolean isDebouncing() {
        return state == State.DEBOUNCING;
    }

    /** 当前是否处于占用期（ACTIVE 或防抖中——对外语义：麦仍被视为占用）。 */
    public synchronized boolean isOccupied() {
        return state != State.IDLE;
    }

    /** 活动外部会话数（诊断用）。 */
    public synchronized int sessionCount() {
        return sessions.size();
    }

    /**
     * 强制清空（FSM 断链重连复位 / 服务卸载）：回到 IDLE、清会话、<b>不发任何回调</b>——
     * 断链后的车机侧由其自身重连兜底恢复，勿在此重复发 0xF1。
     */
    public synchronized void reset() {
        sessions.clear();
        state = State.IDLE;
        releaseDeadlineMs = 0L;
    }
}
