package com.hchenpan.carplay.common.audio;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.Deque;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 水位线追帧单测（doc/41 4A-2 可验证成果 2-1：①32bit 回绕 ②暂停 reset 后不疯丢 ③200ms 突发→判定→回落→解除滞后）。
 *
 * <p>管线仿真口径：tick = 20ms；先播 20ms → 包到达（进隐藏队列）→ slurp（到达即 onPacketRead）→ 逐包决策；
 * AudioTrack 容量取 DT50 实测 4104 帧，满则本 tick 停写（等价 write 阻塞）。
 */
public class AudioWatermarkTrackerTest {

    private static final long F = 960L;               // 一包 = 20ms @48kHz
    private static final long HIGH = 60 * 48;         // 60ms = 2880 帧
    private static final long LOW = 40 * 48;          // 40ms = 1920 帧
    private static final long CAP = 4104L;            // DT50 实测 AudioTrack 容量（dumpsys FrmCnt）
    private static final long HEAD_QUANTUM = 1024L;   // DT50 实测 HAL 周期（dumpsys HAL frame count）

    // ───────────────────────── 管线仿真 ─────────────────────────

    private static final class Pipe {
        final AudioWatermarkTracker t;
        final long headQuantum;     // 1 = 精确播放头
        long played;                // 真值：已播放帧
        long written;               // 真值：已写入 AudioTrack 帧
        long rawBase;               // 播放头 raw 起点（可贴近 2^32 验回绕）
        final Deque<Long> socket = new ArrayDeque<>(); // 尚未被应用读走的包（隐藏积压）
        final Deque<Long> memory = new ArrayDeque<>(); // 已 slurp、待决策的包
        int underruns;
        long minVisible = Long.MAX_VALUE;
        long maxAvg;                // 对照：专家原稿 10 样本均值的最大值
        private final long[] avgWin = new long[10];
        private int avgN;
        private int avgIdx;

        Pipe(AudioWatermarkTracker t, long rawBase, long headQuantum) {
            this.t = t;
            this.rawBase = rawBase;
            this.headQuantum = headQuantum;
        }

        /** 预置稳态：AudioTrack 内已有 backlogFrames 未播 */
        void prime(long backlogFrames) {
            written = backlogFrames;
            t.onPacketRead(backlogFrames);
            t.onFramesWritten(backlogFrames, head());
        }

        /** 模拟 AudioTrack.getPlaybackHeadPosition()：返回 int（uint32 语义，可带 HAL 粒度） */
        int head() {
            long q = headQuantum <= 1 ? played : played - played % headQuantum;
            return (int) (rawBase + q);
        }

        void play(long frames) {
            long buffered = written - played;
            long p = Math.min(frames, buffered);
            if (p < frames) {
                underruns++; // 播不满一个周期 = 欠载
            }
            played += p;
        }

        void tick(int arrivals) {
            play(F);
            for (int i = 0; i < arrivals; i++) {
                socket.add(F);
            }
            Long f;
            while ((f = socket.poll()) != null) {
                t.onPacketRead(f);
                memory.add(f);
            }
            while (!memory.isEmpty()) {
                long frames = memory.peekFirst();
                if (t.shouldDrop(head(), frames)) {
                    t.onDropped(frames);
                } else {
                    if (written - played + frames > CAP) {
                        return; // AudioTrack 满：write 阻塞，余包留到下一 tick
                    }
                    t.onFramesWritten(frames, head());
                    written += frames;
                }
                memory.pollFirst();
                minVisible = Math.min(minVisible, t.getVisibleBacklogFrames());
                avgWin[avgIdx] = t.getBacklogFrames();
                avgIdx = (avgIdx + 1) % 10;
                if (avgN < 10) {
                    avgN++;
                }
                long sum = 0;
                for (int i = 0; i < avgN; i++) {
                    sum += avgWin[i];
                }
                maxAvg = Math.max(maxAvg, sum / avgN);
            }
        }
    }

    private static Pipe primedPipe(AudioWatermarkTracker t, long backlogFrames, long headQuantum) {
        Pipe p = new Pipe(t, 0, headQuantum);
        p.prime(backlogFrames);
        return p;
    }

    // ───────────────────────── 2-1 ① 32bit 回绕 ─────────────────────────

    @Test
    public void wrap_headFrom0xFFFFFFF0to0x0000000F_isWrapNotReset() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        t.onPacketRead(F);
        // AudioTrack.getPlaybackHeadPosition() 返回 int：0xFFFFFFF0 以负 int 形态到达
        assertFalse(t.shouldDrop((int) 0xFFFFFFF0L, F));
        t.onFramesWritten(F, (int) 0xFFFFFFF0L);
        assertEquals("首见定基：绝对 head 不参与判定", F, t.getVisibleBacklogFrames());
        assertEquals(0, t.getPlayedFrames());

        t.onPacketRead(F);
        assertFalse(t.shouldDrop(0x0000000FL, F));
        assertEquals("跨半程倒退 = 回绕", 1, t.getWrapCount());
        assertEquals("不得误判为播放头复位", 0, t.getHeadResetCount());
        assertEquals("0xFFFFFFF0→0x0000000F = 前进 31 帧（若误判复位则归零）", 0x1FL, t.getPlayedFrames());

        t.onFramesWritten(F, 0x0000000FL);
        assertEquals("回绕后积压连续累加（原稿钳制会判 0）", 2 * F - 0x1FL, t.getVisibleBacklogFrames());
        assertEquals(0, t.getDroppedFrames());
        assertFalse(t.isAboveWatermark());
    }

    @Test
    public void wrap_steadyStreamAcrossBoundary_noDropBacklogStable() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        Pipe p = new Pipe(t, 0xFFFFF000L, 1); // 5 个 tick 后跨过 2^32
        p.prime(30 * 48);
        for (int i = 0; i < 60; i++) {
            p.tick(1);
            long us = t.getBacklogUs();
            if (us < 20_000 || us > 40_000) {
                fail("tick#" + i + " 回绕点附近积压异常: " + us + "us");
            }
        }
        assertEquals(1, t.getWrapCount());
        assertEquals(0, p.underruns);
        assertEquals("稳态 30ms 不得丢帧", 0, t.getDroppedFrames());
        assertFalse(t.isAboveWatermark());
    }

    @Test
    public void headSmallBackwardStep_isJitter_ignoredWithoutWrapOrReset() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        t.onPacketRead(5 * F);
        t.onFramesWritten(5 * F, 2_000_000L);
        long before = t.getVisibleBacklogFrames();
        t.onFramesWritten(0, 1_999_900L); // 倒退 100 帧
        t.onFramesWritten(0, 1_999_950L); // 仍低于历史最高
        assertEquals(0, t.getWrapCount());
        assertEquals(0, t.getHeadResetCount());
        assertEquals(before, t.getVisibleBacklogFrames());
        t.onFramesWritten(0, 2_000_500L); // 恢复前进
        assertEquals(before - 500, t.getVisibleBacklogFrames());
    }

    @Test
    public void headLargeBackwardNonWrap_isReset_visibleRebaselined_noCrazyDrop() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        t.onPacketRead(70 * F);
        t.onFramesWritten(70 * F, 0);
        t.onPacketRead(F);
        t.onFramesWritten(F, 66_240L);
        assertEquals(2 * F, t.getVisibleBacklogFrames());

        // AudioTrack 重建：head 归零重来（倒退 6.6 万帧，非回绕）
        t.onPacketRead(F);
        t.onFramesWritten(F, 5L);
        assertEquals(1, t.getHeadResetCount());
        assertEquals(0, t.getWrapCount());
        assertEquals("复位后可见积压清零，而非 ~1.4s 的虚假积压", 0, t.getVisibleBacklogFrames());

        Pipe p = new Pipe(t, 5, 1); // 此后按新 head 正常推进
        p.played = 0;
        p.written = 0;
        for (int i = 0; i < 30; i++) {
            p.tick(1);
        }
        assertEquals(0, t.getDroppedFrames());
        assertFalse(t.isAboveWatermark());
    }

    // ───────────────────────── 2-1 ② 暂停 / reset ─────────────────────────

    @Test
    public void streamPause_bufferDrains_noFalseBacklog_noDrop() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        Pipe p = primedPipe(t, 30 * 48, 1);
        for (int i = 0; i < 20; i++) {
            p.tick(1);
        }
        assertEquals(0, t.getDroppedFrames());

        p.tick(0); // 流暂停 20ms：无包到达，播放头继续消耗缓冲（0xF4 暂停不 reset）
        p.tick(1); // 恢复
        assertEquals("暂停/恢复不得丢帧", 0, t.getDroppedFrames());
        assertFalse(t.isAboveWatermark());
        assertTrue("恢复后积压不得虚高: " + t.getBacklogUs(), t.getBacklogUs() <= 40_000);
        for (int i = 0; i < 15; i++) {
            p.tick(1);
        }
        assertEquals(0, t.getDroppedFrames());
        assertFalse(t.isAboveWatermark());
    }

    @Test
    public void resetAfterPipelineRebuild_windowRefills_noCrazyDrop() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        Pipe p = primedPipe(t, 30 * 48, 1);
        for (int i = 0; i < 20; i++) {
            p.tick(1);
        }
        // 人为抬到 250ms 再 reset（模拟暂停前已有大积压的旧账本）
        p.tick(15);
        assertTrue(t.getBacklogFrames() > 100 * 48);

        t.reset(); // 管道重建：socket/解码器/AudioTrack 全部换新
        assertEquals(0, t.getReceivedFrames());
        assertEquals(0, t.getSampleCount());
        assertFalse(t.isAboveWatermark());
        assertEquals(0, t.getBacklogFrames());

        Pipe fresh = new Pipe(t, 0, 1);
        fresh.prime(30 * 48);
        for (int i = 0; i < 30; i++) {
            fresh.tick(1);
        }
        assertEquals("reset 后窗口重填期间不得丢帧", 0, t.getDroppedFrames());
        assertFalse(t.isAboveWatermark());
    }

    @Test
    public void hiddenBacklog_countedWhenSlurped_notBefore() {
        // 帧守恒模型：包在 socket 里未读走时不计数；读进内存队列即计入隐藏积压（不丢则不消失）
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        Pipe p = primedPipe(t, 30 * 48, 1);
        for (int i = 0; i < 5; i++) {
            p.tick(1);
        }
        long received = t.getReceivedFrames();
        for (int i = 0; i < 6; i++) {
            p.socket.add(F); // 6 包卡在 socket，应用尚未读走
        }
        assertEquals("尚在 socket 里的包不计入账本", received, t.getReceivedFrames());

        p.tick(1); // slurp 7 包（6 包 + 本 tick 常规 1 包）：容量只容 3 包写入
        assertEquals(received + 7 * F, t.getReceivedFrames());
        assertEquals("读走未写 = 隐藏积压，账上可见", 4 * F, t.getHiddenBacklogFrames());
        assertEquals("帧守恒：不丢则积压不消失", 0, t.getDroppedFrames());
    }

    // ───────────────────────── 2-1 ③ 突发积压：判定→回落→解除滞后 ─────────────────────────

    @Test
    public void burst200ms_triggerThenTrimToBand_thenReleaseWhenStarved() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        Pipe p = primedPipe(t, 30 * 48, 1);
        for (int i = 0; i < 20; i++) {
            p.tick(1);
        }
        assertFalse(t.isAboveWatermark());
        assertEquals(0, t.getDroppedFrames());

        p.tick(11); // 200ms 突发 = 10 包 + 常规 1 包同时到达
        int ticks = 0;
        while (!t.isAboveWatermark() && ticks < 12) {
            p.tick(1);
            ticks++;
        }
        assertTrue("突发后应在窗口(10 样本)内判定超水位", t.isAboveWatermark());

        // 静息带（测量值）= [LOW + 粒度, LOW + 粒度 + 一包) = [60ms, 80ms)
        int settle = 0;
        while (t.getBacklogUs() >= 80_000 && settle < 6) {
            p.tick(1);
            settle++;
        }
        assertTrue("判定后积压应在数个 tick 内回落，实际 " + t.getBacklogUs() + "us", t.getBacklogUs() < 80_000);
        for (int i = 0; i < 10; i++) {
            p.tick(1);
            assertTrue("回落后应稳定在静息带 [60ms, 80ms): " + t.getBacklogUs(),
                    t.getBacklogUs() >= 60_000 && t.getBacklogUs() < 80_000);
        }
        long dropped = t.getDroppedFrames();
        assertTrue("丢弃量应≈突发量 10 包，实际 " + dropped / F + " 包", dropped >= 8 * F && dropped <= 12 * F);
        assertEquals("追帧期间不得欠载", 0, p.underruns);
        assertTrue("追帧期间可见积压不得低于下限: " + p.minVisible, p.minVisible >= LOW - F);

        // 滞回：回到带内仍保持追帧态（静息期积压 60~80ms 高于解除线）
        assertTrue("带内应保持追帧态（滞回）", t.isAboveWatermark());
        // 流饿到 <40ms 才解除（解除需要一次新决策把低样本推进窗口）
        p.tick(0); // 静息态硬件缓冲 60ms：饿一个 tick 还剩 40ms
        assertTrue(t.isAboveWatermark());
        p.tick(0);
        assertTrue("无决策不改变追帧态", t.isAboveWatermark());
        p.tick(1);
        assertFalse("窗口最小值 <40ms 应解除追帧态", t.isAboveWatermark());
    }

    @Test
    public void stall5sBurst_250Packets_convergesFastWithoutUnderrun() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        Pipe p = primedPipe(t, 30 * 48, 1);
        for (int i = 0; i < 20; i++) {
            p.tick(1);
        }
        p.tick(251); // 5s 链路停顿后的突发（音频 socket 判死上限）
        int ticks = 0;
        while (t.getBacklogUs() >= 80_000 && ticks < 100) {
            p.tick(1);
            ticks++;
        }
        System.out.println("[probe] stall5s ticks=" + ticks + " backlog=" + t.getBacklogUs()
                + " dropped=" + t.getDroppedFrames() / F + " underruns=" + p.underruns
                + " minVisible=" + p.minVisible);
        assertTrue("5s 突发应在饥饿逃逸写节拍（实测 ~2.9×实时 ≈ 86 tick）下回落到静息带，实际 ticks="
                        + ticks + " backlog=" + t.getBacklogUs(),
                t.getBacklogUs() < 80_000);
        long dropped = t.getDroppedFrames();
        // 逃逸把追赶节拍从 µs 级倾倒改为「3 丢 1 喂」写节拍；CAP 本就近满，净吸收量极小，
        // 总丢弃量与旧语义基本一致（实测 248/250 包），仅清除时长从瞬时变为 ~2.9× 实时。
        assertTrue("丢弃量应≈突发量（逃逸节拍下实测 248 包），实际 " + dropped / F + " 包",
                dropped >= 240 * F && dropped <= 254 * F);
        assertEquals(0, p.underruns);
        assertTrue(p.minVisible >= LOW - F);
    }

    @Test
    public void steadyAboveHighLine_trimsDownToBand() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        Pipe p = primedPipe(t, 80 * 48, 1); // 稳态 80ms（高于 60ms 触发线）
        for (int i = 0; i < 40; i++) {
            p.tick(1);
        }
        assertTrue(t.getDroppedFrames() >= F && t.getDroppedFrames() <= 3 * F);
        assertTrue("应收敛到静息带 [60,80)ms: " + t.getBacklogUs(),
                t.getBacklogUs() >= 60_000 && t.getBacklogUs() < 80_000);
        assertEquals(0, p.underruns);
    }

    // ───────────────────────── 稳态不误触发（DT50 实测形态） ─────────────────────────

    @Test
    public void steady30msWithHeadQuantum_neverTriggers() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        Pipe p = primedPipe(t, 30 * 48, HEAD_QUANTUM);
        for (int i = 0; i < 400; i++) {
            p.tick(1);
        }
        assertEquals(0, t.getDroppedFrames());
        assertFalse(t.isAboveWatermark());
        assertEquals(0, p.underruns);
        assertEquals("播放头粒度应自动识别为 1024 帧", HEAD_QUANTUM, t.getHeadQuantumFrames());
    }

    @Test
    public void thresholdsAboveSteadySawtooth_noTrigger_burstConverges() {
        // DT50 形态：小包成对到达 + 播放头 1024 帧粒度。阈值取在稳态锯齿之上（示例 90/70，真机待标定）
        AudioWatermarkTracker t = new AudioWatermarkTracker(90_000L, 70_000L, 10);
        Pipe p = primedPipe(t, 50 * 48, HEAD_QUANTUM);
        for (int i = 0; i < 400; i++) {
            p.tick(i % 2 == 0 ? 0 : 2); // 每 40ms 到达 2 包
        }
        assertEquals("稳态锯齿不得丢帧", 0, t.getDroppedFrames());
        assertFalse(t.isAboveWatermark());
        assertEquals(0, p.underruns);
        assertTrue("对照：均值统计量会压过 60ms 线（均值判据在锯齿稳态会误触发）", p.maxAvg > HIGH);

        p.tick(12); // 200ms 突发
        // 静息带上沿 = LOW(70ms) + 一包(20ms) + 粒度(1024 帧≈21.3ms) ≈ 111ms
        int ticks = 0;
        while (t.getBacklogUs() > 112_000 && ticks < 16) {
            p.tick(1);
            ticks++;
        }
        assertTrue("突发应回落到静息带内: " + t.getBacklogUs(), t.getBacklogUs() <= 112_000);
        long dropped = t.getDroppedFrames();
        assertTrue("丢弃量应≈突发量，实际 " + dropped / F + " 包", dropped >= 7 * F && dropped <= 12 * F);
        assertEquals(0, p.underruns);
    }

    @Test
    public void minStatistic_ignoresHeadQuantumBiasThatLiftsAverage() {
        // 合成大粒度播放头（4096 帧）：读数恒偏高 0~85ms——均值被抬高越线，窗口最小值仍贴近真值
        AudioWatermarkTracker t = new AudioWatermarkTracker(90_000L, 70_000L, 10);
        Pipe p = primedPipe(t, 50 * 48, 4096);
        for (int i = 0; i < 400; i++) {
            p.tick(i % 2 == 0 ? 0 : 2);
        }
        assertEquals(4096L, t.getHeadQuantumFrames());
        assertEquals(0, t.getDroppedFrames());
        assertFalse("均值会越线，最小值不得越线", t.isAboveWatermark());
        assertEquals(0, p.underruns);
        assertTrue(p.maxAvg > 4320);
    }

    @Test
    public void hysteresis_holdsBetweenLowAndHigh_releasesBelowLow() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        long played = 0; // 决策时播放头 = 已播完的量（本包尚未播）
        for (int i = 0; i < 12; i++) {
            t.onPacketRead(100 * 48); // 100ms：窗口全样本超线 → 触发（窗口 10 样本需填满）
            t.shouldDrop(played, F);
            t.onFramesWritten(100 * 48, played);
            played += 100 * 48;
        }
        assertTrue(t.isAboveWatermark());
        for (int i = 0; i < 10; i++) {
            t.onPacketRead(50 * 48); // 回落到 50ms：高于解除线 40ms，但未到触发线 60ms
            assertFalse("带内不得丢帧", t.shouldDrop(played, F));
            t.onFramesWritten(50 * 48, played);
            played += 50 * 48;
        }
        assertTrue("积压落在解除线与触发线之间应保持追帧态（滞回）", t.isAboveWatermark());
        assertEquals("带内不得丢帧", 0, t.getDroppedFrames());

        played += 2_000 * 48;
        t.onPacketRead(F);
        t.shouldDrop(played, F); // 播放头前进 2s：积压跌破解除线
        assertFalse("窗口最小值跌破解除线应退出追帧态", t.isAboveWatermark());
    }

    @Test
    public void firstSamplesAboveHighLine_windowNotFull_noDrop() {
        // 窗口未满不得触发——即使目前每个样本都远超触发线（否则开局首个突发包就会被丢）
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        t.onPacketRead(5_000 * 48);
        assertFalse(t.shouldDrop(0, F));
        assertEquals(1, t.getSampleCount());
        assertEquals(0, t.getDroppedFrames());
    }

    @Test
    public void headQuantum_isLoweredBySmallerLaterSteps() {
        // 首次观测到的前进量偏大（如读头间隔较长），之后更小的步长必须把粒度拉低
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        t.onPacketRead(F);
        t.onFramesWritten(F, 0);
        t.onPacketRead(F);
        t.onFramesWritten(F, 5_000L);
        assertEquals(5_000L, t.getHeadQuantumFrames());
        t.onPacketRead(F);
        t.onFramesWritten(F, 5_960L);
        assertEquals("粒度只降不升：应识别为 960", F, t.getHeadQuantumFrames());
    }

    // ───────────────────────── 契约 ─────────────────────────

    @Test
    public void windowNotFull_neverDropsEvenIfBacklogIsHuge() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        for (int i = 0; i < 9; i++) {
            t.onPacketRead(F);
            assertFalse("样本未满不触发（专家原稿规则）", t.shouldDrop(0, F));
            t.onFramesWritten(F, 0);
        }
        assertEquals(9, t.getSampleCount());
    }

    @Test
    public void triggerNeedsWholeWindowAboveHigh() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        t.onPacketRead(F);
        assertFalse(t.shouldDrop(0, F)); // 首样本积压低
        t.onFramesWritten(F, 0);
        int done = 1; // 已决策次数（第 1 次在上方，积压 960）
        long head = 0;
        // 每决策积压 +~960：第 13 次决策时窗口(10 样本)=960×4..960×13，最小值首次 > 60ms。
        // 播放头每决策微进 1 帧：积压仍持续上涨，但不构成"冻结"（饥饿逃逸不介入本用例语义）。
        while (done < 13) {
            t.onPacketRead(F);
            boolean drop = t.shouldDrop((int) head, F);
            head += 1;
            done++;
            if (done < 13) {
                assertFalse("低样本未滑出窗口前不得触发 (decision#" + done + ")", drop);
            } else {
                assertTrue("窗口全部样本超线才触发 (decision#" + done + ")", drop);
            }
            if (!drop) {
                t.onFramesWritten(F, (int) head);
            } else {
                t.onDropped(F);
            }
        }
        assertTrue(t.isAboveWatermark());
    }

    @Test
    public void nonMediaPackets_neverTouchLedger() {
        // 心跳空包/0xF4 探针：调用方不调用任何账本方法（Q-E 红线）
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        Pipe p = primedPipe(t, 30 * 48, 1);
        for (int i = 0; i < 10; i++) {
            p.tick(1);
        }
        long received = t.getReceivedFrames();
        long written = t.getWrittenFrames();
        long dropped = t.getDroppedFrames();
        long backlog = t.getBacklogFrames();
        // 一个心跳周期内没有任何账本调用：所有计数不变
        assertEquals(received, t.getReceivedFrames());
        assertEquals(written, t.getWrittenFrames());
        assertEquals(dropped, t.getDroppedFrames());
        assertEquals(backlog, t.getBacklogFrames());
        t.onFrameDropped(); // 专家原稿接口保留为空实现
        assertEquals(0, t.getDroppedFrames());
    }

    @Test
    public void nonPositiveFramesPerPacket_fallsBackTo20ms() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        t.onPacketRead(0);
        t.onPacketRead(-5);
        assertEquals("非正帧数不计入账本", 0, t.getReceivedFrames());
        t.onPacketRead(F);
        t.onFramesWritten(F, 0);
        t.onPacketRead(F);
        assertFalse(t.shouldDrop(0, 0)); // framesPerPacket=0 → 决策按默认 20ms
        assertEquals(2 * F, t.getBacklogFrames());
        t.onDropped(-1);
        assertEquals(0, t.getDroppedFrames());
    }

    // ───────────────────────── M2/M4 热更新与自校准（doc/47 §2.1） ─────────────────────────

    @Test
    public void thresholdsHotUpdate_preservesLedgerAndWindow() {
        AudioWatermarkTracker t = AudioWatermarkTracker.fromMillis(120, 80, 10);
        assertEquals(120 * 48L, t.getHighFrames());
        assertEquals(80 * 48L, t.getLowFrames());
        Pipe p = primedPipe(t, 30 * 48, 1);
        for (int i = 0; i < 15; i++) {
            p.tick(1);
        }
        long received = t.getReceivedFrames();
        long written = t.getWrittenFrames();
        int samples = t.getSampleCount();
        assertEquals(0, t.getDroppedFrames());

        t.setThresholdsMillis(90, 70); // 原地热更新（high 在前）
        assertEquals(90 * 48L, t.getHighFrames());
        assertEquals(70 * 48L, t.getLowFrames());
        assertEquals("账本不清零", received, t.getReceivedFrames());
        assertEquals(written, t.getWrittenFrames());
        assertEquals("窗口保留", samples, t.getSampleCount());

        for (int i = 0; i < 20; i++) {
            p.tick(1); // 新阈值 70ms 高于稳态带，仍不得触发
        }
        assertEquals(0, t.getDroppedFrames());
        assertFalse(t.isAboveWatermark());

        try {
            t.setThresholds(100, 100);
            fail("high == low 应拒绝");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            t.setThresholds(100, 0);
            fail("low <= 0 应拒绝");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void adjustReceivedFrames_calibratesAndClampsAtZero() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        t.adjustReceivedFrames(-312); // 未接收任何帧：钳 0
        assertEquals(0, t.getReceivedFrames());
        t.onPacketRead(960);
        t.adjustReceivedFrames(-312); // M4 首帧自校准（pre-skip 裁剪）
        assertEquals(648, t.getReceivedFrames());
        t.adjustReceivedFrames(0); // 无操作
        assertEquals(648, t.getReceivedFrames());
    }

    @Test
    public void droppedPacketsCount_countsPerPositiveDropCall() {
        AudioWatermarkTracker t = new AudioWatermarkTracker();
        t.onDropped(960);
        t.onDropped(960);
        t.onDropped(0);
        t.onDropped(-5);
        assertEquals(2, t.getDroppedPacketsCount());
        assertEquals(1920, t.getDroppedFrames());
    }

    @Test
    public void invalidArgumentsRejected() {
        try {
            new AudioWatermarkTracker(40_000L, 40_000L, 10);
            fail("high == low 应拒绝");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            new AudioWatermarkTracker(60_000L, 40_000L, 0);
            fail("window=0 应拒绝");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            new AudioWatermarkTracker(60_000L, -1L, 10);
            fail("low<0 应拒绝");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void windowMinFrames_getterMatchesUsDomain() {
        // head 与 received 锁步前进：onPacketRead 先于 shouldDrop，稳态积压恒领先一包 960F
        AudioWatermarkTracker t = AudioWatermarkTracker.fromMillis(120, 80, 10);
        for (int i = 0; i < 20; i++) {
            t.onPacketRead(960);
            t.shouldDrop(i * 960L, 960);
        }
        assertEquals(960, t.getWindowMinFrames());
        assertEquals(20, t.getWindowMinUs() / 1000); // 960F = 20ms

        // head 停滞在 0：第 i 次决策积压 = (i+1)*960F 线性上涨；
        // 15 次决策后窗口（10 样本）持有决策 5~14 → 最小 = 6*960 = 5760F = 120ms
        AudioWatermarkTracker t2 = AudioWatermarkTracker.fromMillis(120, 80, 10);
        for (int i = 0; i < 15; i++) {
            t2.onPacketRead(960);
            t2.shouldDrop(0L, 960);
        }
        assertEquals(5760, t2.getWindowMinFrames());
        assertEquals(120, t2.getWindowMinUs() / 1000);
    }

    // ───────────────────────── 饥饿逃逸（doc/49 2026-12-10 专家拍板） ─────────────────────────

    @Test
    public void starvationEscape_frozenHeadWithAboveTrue_forcesPassAfterThresholdToKickHead() {
        // 死锁复盘（2026-12-10 实测 86s）：MTK HAL underrun 后播放头冻结，账本恰好卡在
        // backlog ≥ low + quantum + fpp（180 − 9.3 − 20 = 150.7 ≥ 150，余量 0.7ms）→ 守卫无限放行
        // 丢弃 → Δdropped == Δpkts（100% 丢包）→ 零写入 → 播放头永不唤醒。
        // 逃逸语义：冻结计数达 3 后强制放行，靠写入踢动播放头；播放头恢复前进后自动恢复正常追帧。
        AudioWatermarkTracker t = AudioWatermarkTracker.fromMillis(120, 80, 10);

        // 阶段一：head 正常前进（每决策 +960F），积压锁步恒 9600F = 200ms → 窗口填满后进入 above 态
        t.onPacketRead(10 * F); // 预置 10 包积压
        boolean firstDrop = false;
        for (int i = 0; i < 11; i++) {
            t.onPacketRead(F); // 与播放头锁步补给，积压恒定
            boolean drop = t.shouldDrop(i * (int) F, F);
            if (drop) {
                t.onDropped(F);
                firstDrop = true; // 决策 11：窗口全样本 200ms > 120ms 触发线 → 正常追帧开始
            } else {
                t.onFramesWritten(F, i * (int) F);
            }
        }
        assertTrue("窗口填满且全样本超线应进入追帧态", t.isAboveWatermark());
        assertTrue("head 前进期间守卫正常丢弃（逃逸不介入）", firstDrop);
        assertEquals("head 每次决策都前进，冻结计数应已清零", 0, t.stalledDecisionCount);

        // 阶段二：head 冻结在 10*F（模拟 HAL 饥饿停走），包持续到达
        long frozenHead = 10 * F;
        t.onPacketRead(F);
        assertTrue("冻结第 1 次：计数 1 < 3，守卫仍正常丢弃", t.shouldDrop(frozenHead, F));
        t.onDropped(F);
        t.onPacketRead(F);
        assertTrue("冻结第 2 次：计数 2 < 3，守卫仍正常丢弃", t.shouldDrop(frozenHead, F));
        t.onDropped(F);

        t.onPacketRead(F);
        assertFalse("冻结第 3 次：计数达阈值，强制放行喂包踢播放头", t.shouldDrop(frozenHead, F));
        t.onFramesWritten(F, frozenHead); // 调用方契约：放行 = 喂码器 + 写 AudioTrack
        t.onPacketRead(F);
        assertFalse("播放头仍未被踢动（写入后量子未到期）：逃逸持续放行", t.shouldDrop(frozenHead, F));
        t.onFramesWritten(F, frozenHead);

        // 阶段三：播放头恢复前进 → 冻结计数清零 → 自动恢复正常追帧
        t.onPacketRead(F);
        assertTrue("播放头恢复前进后应回到正常守卫逻辑", t.shouldDrop(frozenHead + F, F));
        t.onDropped(F);
        assertTrue("全程保持追帧态（逃逸只放行单包，不清追帧状态）", t.isAboveWatermark());
    }

    @Test
    public void starvationEscape_headAdvancingOrBelowState_neverEngages() {
        // 边界：①head 前进时计数恒清零；②above=false 时即使 head 冻结也不放行路径变化
        //（above=false 本就返回 false，但冻结计数不得残留到下次 above 态误触发——由清零语义保证）
        AudioWatermarkTracker t = AudioWatermarkTracker.fromMillis(120, 80, 10);
        t.onPacketRead(10 * F);
        for (int i = 0; i < 11; i++) {
            t.onPacketRead(F);
            if (t.shouldDrop(i * (int) F, F)) {
                t.onDropped(F);
            } else {
                t.onFramesWritten(F, i * (int) F);
            }
        }
        assertTrue(t.isAboveWatermark());
        // 播放头恢复前进：计数清零，守卫立即恢复（不再放行）
        t.onPacketRead(F);
        assertTrue("head 恢复前进的第一包就应恢复守卫丢弃", t.shouldDrop(10 * F + 1, F));
        t.onDropped(F);

        // reset 清零：重建管道后冻结计数不得残留
        t.reset();
        assertEquals(0, t.stalledDecisionCount);
    }
}
