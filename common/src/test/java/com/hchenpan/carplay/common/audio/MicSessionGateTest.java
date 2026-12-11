package com.hchenpan.carplay.common.audio;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * MicSessionGate 状态机单测（4A-4，专家防坑红线一：引用计数 + 300ms 释放防抖 +
 * 防抖内复 activ 不重发 + reset 静默）。时间全由测试推演。
 */
public class MicSessionGateTest {

    private static final class Rec implements MicSessionGate.Listener {
        int activeCount;
        int releasedCount;

        @Override
        public void onMicActive() {
            activeCount++;
        }

        @Override
        public void onMicReleased() {
            releasedCount++;
        }
    }

    private static final long T0 = 10_000L;

    @Test
    public void happyPath_startFiresActive_stopDebounce300ms_firesReleasedOnce() {
        Rec rec = new Rec();
        MicSessionGate g = new MicSessionGate(rec);

        assertTrue(g.onRecordingStarted("s1"));
        assertEquals(1, rec.activeCount);
        assertTrue(g.isOccupied());

        assertTrue("最后会话结束进入防抖", g.onRecordingStopped("s1", T0));
        assertTrue(g.isDebouncing());
        assertTrue("占用语义覆盖防抖期", g.isOccupied());

        assertFalse("防抖未满必须忽略", g.onDebounceElapsed(T0 + MicSessionGate.RELEASE_DEBOUNCE_MS - 1));
        assertTrue("恰在 deadline 释放（>= 语义）", g.onDebounceElapsed(T0 + MicSessionGate.RELEASE_DEBOUNCE_MS));
        assertEquals(1, rec.releasedCount);
        assertFalse(g.isOccupied());
        assertEquals(0, g.sessionCount());
    }

    @Test
    public void debounceReactivation_cancelsRelease_noDuplicateActive() {
        Rec rec = new MicSessionGateTest.Rec();
        MicSessionGate g = new MicSessionGate(rec);
        g.onRecordingStarted("s1");
        g.onRecordingStopped("s1", T0);

        // 300ms 空档内新会话（微信切换说话态形态）：取消释放、占用期延续
        assertFalse("防抖内复 activ 不得重发", g.onRecordingStarted("s2"));
        assertEquals("active 恰 1 次", 1, rec.activeCount);
        assertFalse(g.isDebouncing());
        assertTrue(g.isOccupied());

        // 复 activ 后再结束：重新进入防抖，释放恰一次
        assertTrue(g.onRecordingStopped("s2", T0 + 100));
        assertTrue(g.onDebounceElapsed(T0 + 100 + MicSessionGate.RELEASE_DEBOUNCE_MS));
        assertEquals(1, rec.releasedCount);
        assertFalse(g.isOccupied());
    }

    @Test
    public void multipleSessions_refcounted_releaseOnlyWhenAllGone() {
        Rec rec = new Rec();
        MicSessionGate g = new MicSessionGate(rec);
        g.onRecordingStarted("s1");
        assertFalse(g.onRecordingStarted("s2")); // 第二会话不重发
        assertEquals(1, rec.activeCount);

        assertFalse("仍有余量会话不进防抖", g.onRecordingStopped("s1", T0));
        assertTrue(g.isOccupied());
        assertFalse(g.isDebouncing());

        assertTrue(g.onRecordingStopped("s2", T0 + 50));
        assertTrue(g.onDebounceElapsed(T0 + 50 + MicSessionGate.RELEASE_DEBOUNCE_MS));
        assertEquals(1, rec.releasedCount);
    }

    @Test
    public void unknownAndDuplicateSessions_ignoredSafely() {
        Rec rec = new Rec();
        MicSessionGate g = new MicSessionGate(rec);
        assertFalse(g.onRecordingStopped("ghost", T0));
        assertFalse(g.onRecordingStarted(null));
        assertFalse(g.onRecordingStopped(null, T0));

        assertTrue(g.onRecordingStarted("s1"));
        assertFalse("重复 started 幂等", g.onRecordingStarted("s1"));
        assertEquals(1, rec.activeCount);
        assertEquals(1, g.sessionCount());
    }

    @Test
    public void reset_clearsSilently_andAllowsFreshOccupancy() {
        Rec rec = new Rec();
        MicSessionGate g = new MicSessionGate(rec);
        g.onRecordingStarted("s1");
        int activeBefore = rec.activeCount;
        int releasedBefore = rec.releasedCount;
        g.reset();
        assertEquals("reset 不新增 active 回调", activeBefore, rec.activeCount);
        assertEquals("reset 不发 released 回调", releasedBefore, rec.releasedCount);
        assertFalse(g.isOccupied());

        assertTrue("reset 后可重新武装", g.onRecordingStarted("s2"));
        assertEquals("新占用期恰再发一次", activeBefore + 1, rec.activeCount);
    }

    @Test
    public void twoFullCycles_eachFiresExactlyOnce() {
        Rec rec = new Rec();
        MicSessionGate g = new MicSessionGate(rec);
        for (int i = 0; i < 2; i++) {
            String s = "s" + i;
            assertTrue(g.onRecordingStarted(s));
            assertTrue(g.onRecordingStopped(s, T0 + i * 1000));
            assertTrue(g.onDebounceElapsed(T0 + i * 1000 + MicSessionGate.RELEASE_DEBOUNCE_MS));
        }
        assertEquals(2, rec.activeCount);
        assertEquals(2, rec.releasedCount);
    }

    @Test
    public void releasedWithoutStopTimer_neverFiresSpuriously() {
        Rec rec = new Rec();
        MicSessionGate g = new MicSessionGate(rec);
        // 从未 start/stop：elapsed 不得误触发（state=IDLE 守卫）
        assertFalse(g.onDebounceElapsed(T0 + 999_999));
        assertEquals(0, rec.releasedCount);
        g.onRecordingStarted("s1");
        assertFalse("ACTIVE 态 elapsed 忽略", g.onDebounceElapsed(T0 + 999_999));
        assertEquals(0, rec.releasedCount);
    }
}
