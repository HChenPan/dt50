package com.hchenpan.carplay.common.video;

/**
 * 视频渲染延迟预算门（4B-2，doc/51"防积压丢帧"落地；纯 Java 可 JVM 单测）。
 *
 * <p><b>机理</b>：视频解码循环按到达顺序逐帧渲染——链路停顿（T13 突发/切换重建/暂停恢复）
 * 排队的帧会被逐帧补渲染，感知为"触摸实时、画面滞后"。本门以<b>帧到达→渲染</b>的年龄
 * （车机本地单调时钟，免跨机对表）判定：超预算的积压帧<b>解码不渲染</b>（release(false)，
 * P 帧链完整），只渲染新鲜帧——管线延迟<b>自封顶于 budget</b>，突发后一次追帧内自清。
 *
 * <p>时间来源：age 由调用方以单一单调时钟计算后传入（到达时戳 FIFO 与解码输出 1:1 配对），
 * 本类不持时钟。线程契约：解码线程单线程串行调用；synchronized 仅为跨线程调参兜底。
 */
public final class VideoLatencyGate {

    private int budgetMs;
    private long droppedCount;
    private long lastAgeMs;
    private long maxAgeMs;

    public VideoLatencyGate(int budgetMs) {
        this.budgetMs = budgetMs;
    }

    /**
     * 渲染判定（解码线程在 dequeueOutputBuffer 后、releaseOutputBuffer 前调用）。
     *
     * @param ageMs 帧到达→当前渲染时刻的年龄（≥0；同一单调时钟）
     * @return true=渲染；false=积压超龄帧（解码不渲染）
     */
    public synchronized boolean shouldRenderByAge(long ageMs) {
        lastAgeMs = ageMs;
        if (ageMs > maxAgeMs) {
            maxAgeMs = ageMs;
        }
        if (ageMs > budgetMs) {
            droppedCount++;
            return false;
        }
        return true;
    }

    /** 预算在线可调（CMD:vl=&lt;ms&gt;，3-x 校准入口）。 */
    public synchronized void setBudgetMs(int budgetMs) {
        this.budgetMs = budgetMs;
    }

    public synchronized int getBudgetMs() {
        return budgetMs;
    }

    public synchronized long getDroppedCount() {
        return droppedCount;
    }

    /** 最近一次判定的帧年龄（诊断快照用）。 */
    public synchronized long getLastAgeMs() {
        return lastAgeMs;
    }

    /** 会话内观测到的最大帧年龄（诊断快照用）。 */
    public synchronized long getMaxAgeMs() {
        return maxAgeMs;
    }
}
