package com.hchenpan.carplay.common.video;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * VideoLatencyGate 单测（4B-2 防积压丢帧）：预算内渲染 / 超龄丢弃（解码不渲染语义由调用方
 * 承担，本门只判定）/ 预算在线可调 / 计数器单调。
 */
public class VideoLatencyGateTest {

    @Test
    public void freshFrames_withinBudget_rendered() {
        VideoLatencyGate g = new VideoLatencyGate(200);
        assertTrue(g.shouldRenderByAge(0));
        assertTrue(g.shouldRenderByAge(50));
        assertTrue(g.shouldRenderByAge(200)); // 恰在预算上（> 严格比较）
        assertEquals(0, g.getDroppedCount());
    }

    @Test
    public void staleBurst_overBudget_droppedButCounted() {
        VideoLatencyGate g = new VideoLatencyGate(200);
        assertTrue(g.shouldRenderByAge(10));
        // 停顿突发：积压帧年龄超预算 → 丢弃（解码不渲染），新鲜尾帧恢复渲染
        assertFalse(g.shouldRenderByAge(1500));
        assertFalse(g.shouldRenderByAge(900));
        assertTrue(g.shouldRenderByAge(120));
        assertEquals(2, g.getDroppedCount());
        assertEquals("峰值年龄留档", 1500, g.getMaxAgeMs());
        assertEquals("lastAge 反映最近判定", 120, g.getLastAgeMs());
    }

    @Test
    public void budgetAdjustable_runtime() {
        VideoLatencyGate g = new VideoLatencyGate(200);
        assertFalse(g.shouldRenderByAge(300)); // 默认预算下超龄
        g.setBudgetMs(500);
        assertTrue("预算放宽后同年龄可渲染", g.shouldRenderByAge(300));
        g.setBudgetMs(100);
        assertFalse(g.shouldRenderByAge(150));
        assertEquals("峰值年龄跨调参保持", 300, g.getMaxAgeMs());
        assertEquals(2, g.getDroppedCount());
    }

    @Test
    public void zeroAge_boundarySemantics() {
        VideoLatencyGate g = new VideoLatencyGate(0); // 极端预算：仅 0ms 帧可渲染
        assertTrue(g.shouldRenderByAge(0));
        assertFalse(g.shouldRenderByAge(1));
        assertEquals(1, g.getDroppedCount());
    }
}
