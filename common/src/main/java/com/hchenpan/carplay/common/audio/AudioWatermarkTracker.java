package com.hchenpan.carplay.common.audio;

import java.util.Arrays;

/**
 * 音频水位线追帧控制器（纯 Java，无 Android 依赖，JVM 单测；doc/41 4A-2）。
 *
 * <p>蓝本：doc/39 §2.2 专家实例代码（32bit 回绕合成 / 交叉钳制 / 样本窗口），
 * 按 DT50 实测补 6 处适配（逐条供专家评审）：
 * <ol>
 * <li><b>帧守恒账本</b>：积压 = 已接收帧 − 已丢弃帧 − 已播放帧。专家原稿用「已写入 AudioTrack 帧 − 已播放帧」，
 *     只看得见硬件缓冲；实测车机 socket/输入流缓冲/解码器里的隐藏积压以秒计且只会粘滞增长
 *     （每次链路停顿都永久叠加）。故计数点前移到「包进入内存队列」时（{@link #onPacketRead}）。</li>
 * <li><b>播放头首见定基</b>：首样本记 0 点，之后只看相对位移——绝对 head 值不参与判定，
 *     回绕测试可直接用 0xFFFFFFF0 起步（原稿此时交叉钳制会把积压判 0）。</li>
 * <li><b>播放头倒退三分支</b>：跨半程 = 回绕；≤1s 的小幅倒退 = HAL 抖动（忽略，原稿一律当回绕）；
 *     &gt;1s 的非回绕倒退 = 播放头复位（重定基使可见积压=0，否则会误判海量积压疯狂丢帧）。</li>
 * <li><b>判定统计量取窗口最小值</b>（原稿取均值）：DT50 稳态硬件积压在 43~85ms 锯齿波动（HAL 周期 1024 帧
 *     + 小包成对到达），均值常态压线会持续丢帧逼近欠载；突发抖动只抬峰不抬最小值。</li>
 * <li><b>迟滞 + 丢帧下限守卫</b>（doc/13 R7：60ms 触发 / &lt;40ms 解除）：丢帧后积压不得低于 LOW，
 *     且每包决策都读新鲜播放头——否则窗口均值滞后会把缓冲一路丢空
 *     （推演：200ms 突发按「均值 ≤ 60ms 停」会丢到 0 欠载）。</li>
 * <li><b>播放头粒度守卫</b>：getPlaybackHeadPosition 按 HAL 周期（DT50 实测 1024 帧=21.3ms）台阶更新，
 *     读到的积压恒偏高 0~1 个台阶；下限守卫按「偏低一个台阶」取保守值，自动识别台阶宽度。</li>
 * <li><b>饥饿逃逸（doc/49 2026-12-10 专家拍板）</b>：MTK HAL underrun 后播放头指针冻结（直到新写入
 *     踢醒）。冻结期间「下限守卫放行 → 全部丢弃 → 零写入 → 播放头永不唤醒」会自锁成 100% 丢包
 *     死锁态（实测 86s，Δdropped=Δpkts）。above 态下连续 {@link #MAX_STALLED_DECISIONS} 次决策
 *     播放头未前进即强制放行喂包，靠写入重新踢动播放头。</li>
 * </ol>
 * 丢帧风暴时长上界：音频 socket 5s 判死 ⇒ 单次隐藏积压 ≤ ~5s（≈250 包），按微秒级/包丢弃，期间硬件缓冲下降 &lt;5ms。
 *
 * <p>调用契约（单线程，仅音频播放线程调用，<b>非线程安全</b>）：
 * <pre>
 *   包进入内存队列  → onPacketRead(frames)                 // 心跳/探针等非媒体包严禁调用（Q-E 红线）
 *   解码前          → if (shouldDrop(head, frames)) { onDropped(frames); 跳过解码 }
 *   AudioTrack.write 后 → onFramesWritten(writtenBytes/4, head)   // feed 解码器失败的包按 onDropped 记账
 *   管道重建        → reset()
 * </pre>
 * 视频 0xF4 暂停<b>不要</b>reset：本实现只计帧不计时，暂停期间不产生虚假积压；reset 会把既有积压清零致盲。
 */
public final class AudioWatermarkTracker {

    public static final int SAMPLE_RATE = 48000;
    /** 触发线：窗口最小积压 &gt; HIGH 进入追帧态（doc/13 R7：60ms 触发） */
    public static final long DEFAULT_HIGH_US = 60_000L;
    /** 解除线兼丢帧下限：窗口最小积压 &lt; LOW 退出追帧态；丢帧后积压不得低于 LOW（doc/13 R7：&lt;40ms 解除） */
    public static final long DEFAULT_LOW_US = 40_000L;
    /** 滑动窗口样本数（专家原稿 10） */
    public static final int DEFAULT_WINDOW = 10;
    /** 播放头非回绕倒退超过该帧数视为复位（flush/stop→start 后 getPlaybackHeadPosition 归零） */
    public static final long DEFAULT_HEAD_RESET_FRAMES = SAMPLE_RATE;
    /** Opus 20ms @48kHz */
    public static final long DEFAULT_FRAMES_PER_PACKET = 960L;
    /** 播放头粒度先验：尚未观测到前进样本时按此保守取值（见 {@link #getHeadQuantumFrames}） */
    public static final long DEFAULT_HEAD_QUANTUM_FRAMES = 1024L;
    /** 饥饿逃逸阈值：above 态下播放头连续 N 次决策未前进，判定 HAL 饥饿冻结（doc/49 2026-12-10 专家拍板） */
    public static final int MAX_STALLED_DECISIONS = 3;

    private static final long UINT32_MASK = 0xFFFFFFFFL;
    private static final long UINT32_RANGE = 0x1_0000_0000L;
    private static final long WRAP_HALF_RANGE = 0x8000_0000L;

    // 阈值（帧域）——volatile：支持运行期原地热更新（doc/47 M2，CMD 线程写、音频线程读）
    private volatile long highFrames;
    private volatile long lowFrames;
    private final int window;
    private final long headResetFrames;
    private final long[] samples;

    // ── 帧守恒账本（音频消费线程单写；volatile 供 CMD 快照线程跨线程读，doc/48 A4）──
    private volatile long receivedFrames; // 已进入管线（socket/输入流 → 内存队列）的媒体帧
    private volatile long droppedFrames;  // 追帧丢弃（或 feed 失败丢失）的媒体帧
    private volatile long writtenFrames;  // 已写入 AudioTrack 的帧
    private volatile long droppedPacketsCount; // 丢弃包数（含 feed 失败）

    // ── 播放头（uint32 回绕合成）──
    private volatile long lastRawHeadPos;
    private volatile long headWrapOffset;
    private boolean headSeen;
    private long headQuantum = -1; // 观测到的最小前进量；-1 = 尚未观测到

    private int sampleCount;
    private int sampleIndex;
    private volatile boolean above;
    int stalledDecisionCount; // 播放头连续未前进的账本调用计数（饥饿逃逸判据；音频线程单写，包级可见供单测断言）

    private volatile long lastBacklogFrames;
    private volatile long lastWindowMinFrames;
    private int wrapCount;
    private int headResetCount;

    public AudioWatermarkTracker() {
        this(DEFAULT_HIGH_US, DEFAULT_LOW_US, DEFAULT_WINDOW);
    }

    /** F2：统一 high 在前、low 在后的毫秒级工厂（doc/47 §2.1；DT50 定版入参 120/80） */
    public static AudioWatermarkTracker fromMillis(int highMs, int lowMs, int window) {
        return new AudioWatermarkTracker(highMs * 1000L, lowMs * 1000L, window);
    }

    /** 毫秒 → 帧（48kHz） */
    public static long msToFrames(long ms) {
        return ms * SAMPLE_RATE / 1000L;
    }

    public AudioWatermarkTracker(long highUs, long lowUs, int window) {
        this(highUs, lowUs, window, DEFAULT_HEAD_RESET_FRAMES);
    }

    public AudioWatermarkTracker(long highUs, long lowUs, int window, long headResetFrames) {
        if (highUs <= lowUs || lowUs < 0) {
            throw new IllegalArgumentException("阈值须满足 high > low >= 0: high=" + highUs + " low=" + lowUs);
        }
        if (window <= 0) {
            throw new IllegalArgumentException("window 必须 > 0: " + window);
        }
        if (headResetFrames < 0 || headResetFrames >= WRAP_HALF_RANGE) {
            throw new IllegalArgumentException("headResetFrames 须在 [0, 2^31): " + headResetFrames);
        }
        this.highFrames = usToFrames(highUs);
        this.lowFrames = usToFrames(lowUs);
        this.window = window;
        this.headResetFrames = headResetFrames;
        this.samples = new long[window];
    }

    /** 管道重建时调用：账本/播放头/窗口/追帧态全部清零。 */
    public void reset() {
        receivedFrames = 0;
        droppedFrames = 0;
        writtenFrames = 0;
        lastRawHeadPos = 0;
        headWrapOffset = 0;
        headSeen = false;
        headQuantum = -1;
        stalledDecisionCount = 0;
        Arrays.fill(samples, 0L);
        sampleCount = 0;
        sampleIndex = 0;
        above = false;
        lastBacklogFrames = 0;
        lastWindowMinFrames = 0;
        wrapCount = 0;
        headResetCount = 0;
    }

    /**
     * M2：原地热更新阈值（<b>high 在前、low 在后</b>，帧域），不清空账本与滑动窗口
     *（CMD 线程调用；volatile 字段音频线程包边界生效）。
     */
    public void setThresholds(long newHighFrames, long newLowFrames) {
        if (newLowFrames <= 0 || newHighFrames <= newLowFrames) {
            throw new IllegalArgumentException(
                    "非法水位阈值: high=" + newHighFrames + " low=" + newLowFrames);
        }
        this.highFrames = newHighFrames;
        this.lowFrames = newLowFrames;
    }

    /** M2 毫秒域入口（high 在前）。 */
    public void setThresholdsMillis(int newHighMs, int newLowMs) {
        setThresholds(msToFrames(newHighMs), msToFrames(newLowMs));
    }

    /** M4：首个非零解码输出按实际帧数校准账本（如 pre-skip 裁剪 960→648 ⇒ delta=-312），负向钳 0。 */
    public void adjustReceivedFrames(long deltaFrames) {
        if (deltaFrames == 0) {
            return;
        }
        receivedFrames = Math.max(0L, receivedFrames + deltaFrames);
    }

    /** 一个媒体包进入内存队列（已离开 socket/输入流缓冲）。每包恰好一次；心跳/探针包不调用。 */
    public void onPacketRead(long frames) {
        if (frames > 0) {
            receivedFrames += frames;
        }
    }

    /** 追帧丢弃一个包（跳过解码）。【W-11 修订 2026-12-10】喂码器输入槽满不再丢包（调用方回队重试，
     *  包未离开管线），本接口仅记真实追帧丢弃。 */
    public void onDropped(long frames) {
        if (frames > 0) {
            droppedFrames += frames;
            droppedPacketsCount++;
        }
    }

    /**
     * 解码前决策：本包是否应丢弃追帧。
     *
     * @param rawPlaybackHeadPosition 本次决策时新鲜读取的 AudioTrack.getPlaybackHeadPosition()（uint32 语义）
     * @param framesPerPacket         本包帧数（≤0 取 20ms 默认）
     * @return true = 丢弃（调用方随后必须 {@link #onDropped}）
     */
    public boolean shouldDrop(long rawPlaybackHeadPosition, long framesPerPacket) {
        long fpp = framesPerPacket > 0 ? framesPerPacket : DEFAULT_FRAMES_PER_PACKET;
        long played = updateHead(rawPlaybackHeadPosition);

        long backlog = acceptedFrames() - played;
        if (backlog < 0) {
            backlog = 0; // 交叉钳制：异常复位/帧数偏差下不得出现负积压
        }
        lastBacklogFrames = backlog;

        samples[sampleIndex] = backlog;
        sampleIndex = (sampleIndex + 1) % window;
        if (sampleCount < window) {
            sampleCount++;
        }
        long winMin = Long.MAX_VALUE;
        for (int i = 0; i < sampleCount; i++) {
            winMin = Math.min(winMin, samples[i]);
        }
        lastWindowMinFrames = winMin;

        if (above) {
            if (winMin < lowFrames) {
                above = false; // 解除（滞回下沿）
            }
        } else if (sampleCount >= window && winMin > highFrames) {
            above = true;  // 触发（滞回上沿；样本未满不触发）
        }
        // 饥饿逃逸（doc/49 2026-12-10 专家拍板）：above=true 且播放头连续 3 次决策未前进 = HAL 饥饿冻结
        //（MTK underrun 后播放头指针停走，直到新写入踢醒）。强制放行喂包重新踢动播放头，打破
        //「守卫放行 → 全部丢弃 → 零写入 → 播放头永不唤醒」的死锁循环（2026-12-10 实测 86s 100% 丢包态）。
        if (above && stalledDecisionCount >= MAX_STALLED_DECISIONS) {
            return false;
        }
        // 下限守卫：丢掉本包后积压仍须 ≥ LOW（按播放头粒度取保守值）
        return above && backlog - effectiveHeadQuantum() - fpp >= lowFrames;
    }

    /** 向 AudioTrack 成功写入 PCM 后调用，并顺带刷新播放头。 */
    public void onFramesWritten(long frames, long rawPlaybackHeadPosition) {
        if (frames > 0) {
            writtenFrames += frames;
        }
        updateHead(rawPlaybackHeadPosition);
    }

    /** 专家原稿接口保留：账本语义下丢弃无需额外动作（不增 written 即积压自然下降），见 {@link #onDropped}。 */
    public void onFrameDropped() {
        // intentionally empty
    }

    // ── 观测（积压曲线/日志）──

    public boolean isAboveWatermark() {
        return above;
    }

    /** 最近一次决策时的总积压 = 隐藏积压 + 硬件缓冲积压。 */
    public long getBacklogFrames() {
        return lastBacklogFrames;
    }

    public long getBacklogUs() {
        return framesToUs(lastBacklogFrames);
    }

    /** AudioTrack 内尚未播放的帧。 */
    public long getVisibleBacklogFrames() {
        long v = writtenFrames - playedFrames();
        return v < 0 ? 0 : v;
    }

    public long getVisibleBacklogUs() {
        return framesToUs(getVisibleBacklogFrames());
    }

    /** 输入流缓冲/解码器内已接收未写入的帧（硬件缓冲之外的部分）。 */
    public long getHiddenBacklogFrames() {
        long h = acceptedFrames() - writtenFrames;
        return h < 0 ? 0 : h;
    }

    public long getHiddenBacklogUs() {
        return framesToUs(getHiddenBacklogFrames());
    }

    /** 最近一次决策时的窗口最小积压（帧域，日志直读换算用，杜绝 µs→ms 二次换算口径错）。 */
    public long getWindowMinFrames() {
        return lastWindowMinFrames;
    }

    /** 最近一次决策时的窗口最小积压。 */
    public long getWindowMinUs() {
        return framesToUs(lastWindowMinFrames);
    }

    public long getReceivedFrames() {
        return receivedFrames;
    }

    public long getDroppedFrames() {
        return droppedFrames;
    }

    public long getWrittenFrames() {
        return writtenFrames;
    }

    public long getPlayedFrames() {
        return playedFrames();
    }

    /**
     * 播放头粒度（帧）：观测到的最小前进量。getPlaybackHeadPosition 按该粒度台阶更新，
     * 两次更新之间读到的积压偏高 0~1 个粒度；未见前进样本前取先验 {@link #DEFAULT_HEAD_QUANTUM_FRAMES}。
     */
    public long getHeadQuantumFrames() {
        return effectiveHeadQuantum();
    }

    public int getSampleCount() {
        return sampleCount;
    }

    public int getWrapCount() {
        return wrapCount;
    }

    public int getHeadResetCount() {
        return headResetCount;
    }

    public long getDroppedPacketsCount() {
        return droppedPacketsCount;
    }

    /** 当前触发线（帧域，热更新后为新值）。 */
    public long getHighFrames() {
        return highFrames;
    }

    /** 当前解除线（帧域，热更新后为新值）。 */
    public long getLowFrames() {
        return lowFrames;
    }

    public static long usToFrames(long us) {
        return us * SAMPLE_RATE / 1_000_000L;
    }

    public static long framesToUs(long frames) {
        return frames * 1_000_000L / SAMPLE_RATE;
    }

    // ── 内部 ──

    private long effectiveHeadQuantum() {
        return headQuantum > 0 ? headQuantum : DEFAULT_HEAD_QUANTUM_FRAMES;
    }

    private long acceptedFrames() {
        return receivedFrames - droppedFrames;
    }

    private long playedFrames() {
        return headWrapOffset + lastRawHeadPos;
    }

    /** 合成 64bit 单调已播放帧数；返回值与 {@link #writtenFrames} 同一坐标（首见点为 0）。 */
    private long updateHead(long rawPlaybackHeadPosition) {
        long unsigned = rawPlaybackHeadPosition & UINT32_MASK;
        if (!headSeen) {
            headSeen = true;
            lastRawHeadPos = unsigned;
            headWrapOffset = -unsigned; // 首见定基：绝对 head 值不参与判定
            return 0;
        }
        // 饥饿逃逸判据（doc/49 2026-12-10 专家拍板）：raw 播放头与上次账本调用相同 = 冻结计数 +1；
        // 任何前进/回绕/复位（raw 值变化）都视为 HAL 恢复，清零。首见定基点不计。
        if (unsigned == lastRawHeadPos) {
            stalledDecisionCount++;
        } else {
            stalledDecisionCount = 0;
        }
        if (unsigned < lastRawHeadPos) {
            long back = lastRawHeadPos - unsigned;
            if (back > WRAP_HALF_RANGE) {
                headWrapOffset += UINT32_RANGE; // 真回绕
                wrapCount++;
            } else if (back > headResetFrames) {
                headWrapOffset = writtenFrames - unsigned; // 复位：重定基使可见积压 = 0
                headResetCount++;
            } else {
                unsigned = lastRawHeadPos; // 小幅倒退 = HAL 抖动，忽略
            }
        } else if (unsigned > lastRawHeadPos) {
            long step = unsigned - lastRawHeadPos;
            // 粒度 = 观测到的最小前进量（首见不限幅，之后只降不升）
            if (headQuantum < 0 || step < headQuantum) {
                headQuantum = step;
            }
        }
        lastRawHeadPos = unsigned;
        return headWrapOffset + unsigned;
    }
}
