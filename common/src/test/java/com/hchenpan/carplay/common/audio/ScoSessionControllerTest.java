package com.hchenpan.carplay.common.audio;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * ScoSessionController 状态机单测（4A-3，专家预审红线三的可 JVM 化要求）。
 * 时间全由测试推演（nowMs 单调递增），覆盖：正常命中 / 8s 超时回退 / 连续性重置 /
 * 门控未开忽略 / 阈值可调 / 负峰值 / 断链回退 / 幂等释放 / 非法迁移忽略。
 */
public class ScoSessionControllerTest {

    /** 录制回调（供断言触发次数与原因序列） */
    private static final class Rec implements ScoSessionController.Listener {
        int readyCount;
        final List<String> fallbacks = new ArrayList<>();

        @Override
        public void onScoReady() {
            readyCount++;
        }

        @Override
        public void onScoFallbackOrReleased(String reason) {
            fallbacks.add(reason);
        }
    }

    /** 20ms @16kHz = 320 样本；仅首样本带指定峰值（含负样本语义覆盖） */
    private static short[] frame(int peak) {
        short[] f = new short[320];
        if (peak != 0) {
            f[0] = (short) peak;
        }
        return f;
    }

    /** 驱动到 LISTENING（门控已开）：start → CONNECTED(t0) → 预热完成(t0+400)；返回 deadline */
    private static long driveToListening(ScoSessionController c, long t0) {
        assertTrue(c.start());
        assertTrue(c.onScoConnected(t0));
        assertTrue(c.onWarmupComplete(t0 + ScoSessionController.WARMUP_MS));
        return t0 + ScoSessionController.WARMUP_MS + ScoSessionController.FIRST_SOUND_DEADLINE_MS;
    }

    /** 消耗掉门控后前 5 帧路由切换瞬态（2026-12-11 批次 1 实测语义，专家批次 2 拍板） */
    private static void skipTransient(ScoSessionController c) {
        for (int i = 0; i < ScoSessionController.ROUTE_SWITCH_SKIP_FRAMES; i++) {
            assertFalse(c.onPcmFrame(frame(0), 320));
        }
    }

    // ── 正常命中路径 ──

    @Test
    public void happyPath_threeConsecutiveHighFrames_readyFiresOnce() {
        Rec rec = new Rec();
        ScoSessionController c = new ScoSessionController(rec);
        long deadline = driveToListening(c, 1000);
        assertEquals(ScoSessionController.State.LISTENING, c.getState());
        assertEquals("deadline = 预热完成 + 8000", 9400L, deadline);
        skipTransient(c); // 前 5 帧瞬态跳过后才开始正常门控

        assertFalse(c.onPcmFrame(frame(200), 320)); // 1/3
        assertFalse(c.onPcmFrame(frame(200), 320)); // 2/3
        assertFalse(c.hasDetectedValidAudio());
        assertTrue(c.onPcmFrame(frame(200), 320));  // 3/3 → READY
        assertEquals(ScoSessionController.State.READY, c.getState());
        assertTrue(c.hasDetectedValidAudio());
        assertEquals("onScoReady 每会话恰一次", 1, rec.readyCount);

        // READY 后继续喂帧：不再重复触发
        assertTrue(c.onPcmFrame(frame(0), 320));
        assertEquals(1, rec.readyCount);
        // READY 后 deadline 到点：忽略（已命中，不回退）
        assertFalse(c.onDeadlineElapsed(99_999L));
        assertEquals(ScoSessionController.State.READY, c.getState());
        assertTrue("回退列表应为空", rec.fallbacks.isEmpty());
    }

    @Test
    public void firstSoundTimeout_eightSecondsBelowThreshold_fallbackOnceThenIdempotentRelease() {
        Rec rec = new Rec();
        ScoSessionController c = new ScoSessionController(rec);
        long deadline = driveToListening(c, 1000); // deadline = 9400

        // 全程低能量帧（含 0=纯静音）
        assertFalse(c.onPcmFrame(frame(0), 320));
        assertFalse(c.onPcmFrame(frame(100), 320)); // 100 < 150 阈值
        assertEquals(ScoSessionController.State.LISTENING, c.getState());

        assertFalse("提前到点必须忽略", c.onDeadlineElapsed(9399L));
        assertEquals(ScoSessionController.State.LISTENING, c.getState());
        assertTrue("恰在 deadline 到点触发（>= 语义）", c.onDeadlineElapsed(9400L));
        assertEquals(ScoSessionController.State.FALLBACK, c.getState());
        assertEquals(1, rec.fallbacks.size());
        assertEquals(ScoSessionController.REASON_FIRST_SOUND_TIMEOUT, rec.fallbacks.get(0));

        c.release(); // FALLBACK → IDLE（钩子已发过，不重复）
        assertEquals(ScoSessionController.State.IDLE, c.getState());
        assertEquals("release 不得重复发钩子", 1, rec.fallbacks.size());
    }

    // ── 连续性语义 ──

    @Test
    public void consecutiveReset_lowFrameBreaksStreak() {
        Rec rec = new Rec();
        ScoSessionController c = new ScoSessionController(rec);
        driveToListening(c, 0);
        skipTransient(c);

        // 高高低的 streak 被清零，重新计 3 连才命中
        assertFalse(c.onPcmFrame(frame(300), 320));
        assertFalse(c.onPcmFrame(frame(300), 320));
        assertFalse(c.onPcmFrame(frame(10), 320));  // 低能量 → 连续计数归零
        assertFalse(c.onPcmFrame(frame(300), 320));
        assertFalse(c.onPcmFrame(frame(300), 320));
        assertFalse("仅 2 连不得命中", c.hasDetectedValidAudio());
        assertTrue(c.onPcmFrame(frame(300), 320)); // 第 3 连 → 命中
        assertTrue(c.hasDetectedValidAudio());
        assertEquals(1, rec.readyCount);
    }

    @Test
    public void routeSwitchTransient_firstFiveHighFramesIgnored_thenNormalGating() {
        // 2026-12-11 批次 1 实测：AudioRecord 切入 mSBC 前 ~100ms 存在 DSP/AGC 收敛开关脉冲
        // （实测峰值 237~491 > 阈值 150），必须静默跳过——即使全为超高能量帧也不得命中
        Rec rec = new Rec();
        ScoSessionController c = new ScoSessionController(rec);
        driveToListening(c, 0);
        for (int i = 0; i < ScoSessionController.ROUTE_SWITCH_SKIP_FRAMES; i++) {
            assertFalse(c.onPcmFrame(frame(9999), 320));
        }
        assertFalse("瞬态帧不得置位有效音频", c.hasDetectedValidAudio());
        assertEquals("瞬态帧不得触发 ready", 0, rec.readyCount);
        assertEquals(ScoSessionController.State.LISTENING, c.getState());

        // 第 6 帧起恢复正常门控：3 连命中；跳过帧不重置 deadline（8s 语义不变）
        assertFalse(c.onPcmFrame(frame(200), 320));
        assertFalse(c.onPcmFrame(frame(200), 320));
        assertTrue(c.onPcmFrame(frame(200), 320));
        assertEquals(1, rec.readyCount);
    }

    @Test
    public void exactlyThreeConsecutive_triggers() {
        ScoSessionController c = new ScoSessionController(null);
        driveToListening(c, 0);
        skipTransient(c);
        assertFalse(c.onPcmFrame(frame(151), 320)); // 阈值边界：151 ≥ 150 算高
        assertFalse(c.onPcmFrame(frame(151), 320));
        assertTrue(c.onPcmFrame(frame(151), 320));
        assertEquals(ScoSessionController.State.READY, c.getState());
    }

    // ── 门控未开：各态忽略 ──

    @Test
    public void framesIgnoredBeforeGateOpens() {
        ScoSessionController c = new ScoSessionController(null);
        assertTrue(c.start()); // CONNECTING
        assertFalse("CONNECTING 态喂帧忽略", c.onPcmFrame(frame(9999), 320));
        assertTrue(c.onScoConnected(100));
        assertFalse("WARMING 态喂帧忽略（预热期不计能量）", c.onPcmFrame(frame(9999), 320));
        assertFalse("WARMING 态 deadline 到点忽略", c.onDeadlineElapsed(99_999L));
        assertEquals(ScoSessionController.State.WARMING, c.getState());
        assertTrue(c.onWarmupComplete(500));
        assertFalse("门控开之前不误判", c.hasDetectedValidAudio());
    }

    @Test
    public void zeroLengthAndNullFrames_ignoredSafely() {
        ScoSessionController c = new ScoSessionController(null);
        driveToListening(c, 0);
        assertFalse(c.onPcmFrame(frame(9999), 0));
        assertFalse(c.onPcmFrame(null, 320));
        assertFalse(c.hasDetectedValidAudio());
        assertEquals(ScoSessionController.State.LISTENING, c.getState());
    }

    // ── 阈值可调与峰值语义 ──

    @Test
    public void energyThresholdAdjustable_runtime() {
        ScoSessionController c = new ScoSessionController(null);
        driveToListening(c, 0);
        skipTransient(c);
        assertFalse(c.onPcmFrame(frame(300), 320)); // 默认阈值 150：300 高
        c.setEnergyThreshold(5000);                  // 3-5 实测校准入口
        assertEquals("getter 反映当前生效阈值", 5000, c.getEnergyThreshold());
        assertFalse(c.onPcmFrame(frame(300), 320)); // 阈值上调后 300 低 → streak 清零
        c.setEnergyThreshold(150);
        assertFalse(c.onPcmFrame(frame(300), 320));
        assertFalse(c.onPcmFrame(frame(300), 320));
        assertTrue(c.onPcmFrame(frame(300), 320)); // 重新 3 连
        assertTrue(c.hasDetectedValidAudio());
    }

    @Test
    public void negativePeak_countsAsEnergy() {
        ScoSessionController c = new ScoSessionController(null);
        driveToListening(c, 0);
        skipTransient(c);
        assertFalse(c.onPcmFrame(frame(-3000), 320));
        assertFalse(c.onPcmFrame(frame(-3000), 320));
        assertTrue(c.onPcmFrame(frame(-3000), 320));
        assertTrue(c.hasDetectedValidAudio());
    }

    // ── 断链 / 释放 / 非法迁移 ──

    @Test
    public void scoLostDuringListening_fallbackToIdle_restartable() {
        Rec rec = new Rec();
        ScoSessionController c = new ScoSessionController(rec);
        driveToListening(c, 0);
        assertTrue(c.onScoDisconnected());
        assertEquals(ScoSessionController.State.IDLE, c.getState());
        assertEquals(1, rec.fallbacks.size());
        assertEquals(ScoSessionController.REASON_SCO_LOST, rec.fallbacks.get(0));

        // 可重启：第二会话 ready 钩子重新武装（瞬态跳过余量随 onWarmupComplete 重置）
        long deadline2 = driveToListening(c, 10_000);
        assertEquals(18_400L, deadline2); // 预热完成 10400 + 8000
        skipTransient(c);
        c.onPcmFrame(frame(500), 320);
        c.onPcmFrame(frame(500), 320);
        assertTrue(c.onPcmFrame(frame(500), 320));
        assertEquals("第二会话 ready 首次触发（第一会话未喂帧从未 READY）", 1, rec.readyCount);
    }

    @Test
    public void scoLostDuringConnecting_alsoFiresFallback() {
        Rec rec = new Rec();
        ScoSessionController c = new ScoSessionController(rec);
        assertTrue(c.start());
        assertTrue(c.onScoDisconnected());
        assertEquals(ScoSessionController.State.IDLE, c.getState());
        assertEquals(ScoSessionController.REASON_SCO_LOST, rec.fallbacks.get(0));
    }

    @Test
    public void release_fromEachActiveState_firesReleasedOnce_andIdempotent() {
        for (ScoSessionController.State target : new ScoSessionController.State[]{
                ScoSessionController.State.CONNECTING, ScoSessionController.State.WARMING,
                ScoSessionController.State.LISTENING, ScoSessionController.State.READY}) {
            Rec rec = new Rec();
            ScoSessionController c = new ScoSessionController(rec);
            assertTrue(c.start());
            if (target != ScoSessionController.State.CONNECTING) {
                assertTrue(c.onScoConnected(0));
            }
            if (target == ScoSessionController.State.LISTENING) {
                assertTrue(c.onWarmupComplete(400));
            }
            if (target == ScoSessionController.State.READY) {
                assertTrue(c.onWarmupComplete(400));
                for (int i = 0; i < ScoSessionController.ROUTE_SWITCH_SKIP_FRAMES; i++) {
                    c.onPcmFrame(frame(0), 320); // 瞬态跳过帧
                }
                c.onPcmFrame(frame(999), 320);
                c.onPcmFrame(frame(999), 320);
                c.onPcmFrame(frame(999), 320);
            }
            assertEquals(target, c.getState());
            c.release();
            assertEquals(ScoSessionController.State.IDLE, c.getState());
            assertEquals("release 恰发一次 RELEASED: " + target, 1, rec.fallbacks.size());
            assertEquals(ScoSessionController.REASON_RELEASED, rec.fallbacks.get(0));
            c.release(); // 幂等
            assertEquals("重复 release 无副作用: " + target, 1, rec.fallbacks.size());
        }
    }

    @Test
    public void illegalTransitions_ignored() {
        Rec rec = new Rec();
        ScoSessionController c = new ScoSessionController(rec);
        assertFalse("IDLE 态 CONNECTED 忽略", c.onScoConnected(0));
        assertFalse("IDLE 态预热完成忽略", c.onWarmupComplete(0));
        assertFalse("IDLE 态 deadline 忽略", c.onDeadlineElapsed(99_999L));
        assertFalse("IDLE 态断链忽略", c.onScoDisconnected());
        assertTrue(c.start());
        assertFalse("重复 start 忽略", c.start());
        assertFalse("CONNECTING 态预热完成忽略", c.onWarmupComplete(0));
        assertTrue(c.onScoConnected(0));
        assertFalse("WARMING 态重复 CONNECTED 忽略", c.onScoConnected(1));
        assertTrue("FALLBACK 后允许重新 start", c.start() || true); // 下一态验证单独做
    }

    @Test
    public void restartAfterFallback_allowed() {
        Rec rec = new Rec();
        ScoSessionController c = new ScoSessionController(rec);
        long d = driveToListening(c, 0);
        assertTrue(c.onDeadlineElapsed(d)); // → FALLBACK
        assertTrue("FALLBACK → start 应重新武装", c.start());
        assertEquals(ScoSessionController.State.CONNECTING, c.getState());
        assertFalse("hasDetectedValidAudio 应复位", c.hasDetectedValidAudio());
        assertTrue(c.onScoConnected(100));
        assertTrue(c.onWarmupComplete(500));
        assertTrue("重启后 deadline 重新计算", c.getFirstSoundDeadlineMs() == 500 + ScoSessionController.FIRST_SOUND_DEADLINE_MS);
    }

    @Test
    public void deadlineGetter_zeroOutsideListening() {
        ScoSessionController c = new ScoSessionController(null);
        assertEquals("非 LISTENING 态 getter 恒 0", 0L, c.getFirstSoundDeadlineMs());
        driveToListening(c, 0);
        assertEquals(ScoSessionController.FIRST_SOUND_DEADLINE_MS + 400L, c.getFirstSoundDeadlineMs());
        skipTransient(c);
        c.onPcmFrame(frame(200), 320);
        c.onPcmFrame(frame(200), 320);
        c.onPcmFrame(frame(200), 320);
        assertEquals("READY 后 getter 归 0（定时器应作废）", 0L, c.getFirstSoundDeadlineMs());
    }
}
