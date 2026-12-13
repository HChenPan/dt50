package com.hchenpan.carplay.client.audio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;

import com.hchenpan.carplay.client.Diag;
import com.hchenpan.carplay.common.audio.AudioWatermarkTracker;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

/**
 * 【4A-2 2026-12-10】车机端 Opus 解码 + 帧守恒水位线追帧播放器（doc/47 封版 §2.2 + doc/48 适配）。
 *
 * <p>单线程无锁模型：slurp（抽干 BufferedInputStream/内核 Recv-Q 已到达的完整包入内存队列）→
 * 取包 → 水位线决策（解码前）→ MediaCodec 解码 → AudioTrack 零拷贝阻塞写。
 * 账本口径 = 帧守恒：backlog = 已接收 − 已丢弃 − 已播放（计数点 = 包进入内存队列，W-1）。
 *
 * <p>4A-1 契约保留（doc/48 A1/A5/A7）：
 * ①构造 (Socket, preReadCodecId)——classifyAudio peek 移交（-1 自读）；codecId 三态降级
 * 　（0=writeDisableStream 静默降级 / 非 'opus' 异常降级，Q-I 隔离）
 * ②SoTimeout(5000) 独立判死，严禁并入视频 F-A（Q-H）
 * ③日志全走 Diag.bp（C-AUDIO.* 锚点族，diag.log + 27185 日志流）
 * ④stopPlayer() 置位 + socket.close() 零拖尾打断
 * ⑤setMuted() 为 4A-4（0xF1）接线点（硬件音量，不动 PCM）
 *
 * <p>封版要点（doc/45/47）：M1 三件套 CSD 前置初始化（消除会话头 ~200ms 轨道空转欠载）；
 * M3 远端 config 包消费不喂解码器（杜绝二次 pre-skip 裁剪）；M4 首个解码输出按实际帧数自校准
 * （648/-312 或 960 无裁剪两分支留痕）；Y-1 生产默认 ENFORCE（80/120ms）。
 */
public final class OpusAudioPlayer {

    private static final String TAG = "C-AUDIO";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNEL_COUNT = 2;
    private static final int BYTES_PER_FRAME = 4; // 16bit 立体声
    private static final int DEFAULT_FRAME_SAMPLES = 960; // 20ms @ 48kHz
    private static final int CODEC_ID_OPUS = 0x6f707573; // 'opus'
    private static final int CODEC_ID_RAW = 0x00726177;  // 'raw'（首字节 0x00，scrcpy AudioCodec.RAW）
    private static final int SO_TIMEOUT_MS = 5000;       // Q-H：音频独立判死

    // ──【DT50 平台适配参数（专家定版 2026-12-10，doc/49 §三方案B 后续）】──
    // DT50（MTK MT6765，非 FAST 混音路径）：minBuf×4 ≈ 171ms 缓冲 + 200/150ms 阈值——
    // 下限守卫底线 low(150)+quantum(~1.3)+fpp(20) ≈ 171.3ms ≈ 缓冲容量，追帧削峰期间硬件缓冲
    // 始终 100% 饱满，物理上保证稳态及追帧期 underrunΔ==0（MTK p2p0 固件 ~10s 周期丢包/RTO
    // 退避所致的 200~420ms 突发由追帧器 1~2s 削平，dropped 记链路的账）。
    // 【4B 实车 8155 高通】免疫 MTK 固件缺陷 → 切回 PERFORMANCE 低延迟档 + 60/40ms（届时改此二常量）。
    public static final int BUFFER_MULTIPLIER = 4;
    public static final int DEFAULT_HIGH_MS = 200;
    public static final int DEFAULT_LOW_MS = 150;

    // 标准 19 字节 OpusHead（与 server 实发逐字节一致——doc/40 已核对）
    private static final byte[] OPUS_HEAD = {
            'O', 'p', 'u', 's', 'H', 'e', 'a', 'd',
            1,          // version
            2,          // channel count
            0x38, 0x01, // pre-skip = 312 samples（6.5ms @ 48kHz）
            (byte) 0x80, (byte) 0xbb, 0, 0, // sample rate = 48000
            0, 0,       // output gain
            0           // channel mapping family
    };
    // csd-1/csd-2 必带（doc/13 §4.1：C2SoftOpusDec 只有读到 csd-1 才设 pre-skip 裁剪）
    private static final long OPUS_PRE_SKIP_NS = 6_500_000L;       // 312 samples
    private static final long OPUS_SEEK_PRE_ROLL_NS = 80_000_000L; // 80ms

    private static final class AudioPacket {
        final long pts;
        final byte[] payload;
        final int expectedFrames;

        AudioPacket(long pts, byte[] payload, int expectedFrames) {
            this.pts = pts;
            this.payload = payload;
            this.expectedFrames = expectedFrames;
        }
    }

    private final Socket socket;
    private final int preReadCodecId;
    private final ArrayDeque<AudioPacket> packetQueue = new ArrayDeque<>(256);
    private final AudioWatermarkTracker tracker; // M2：终身唯一实例，严禁替换

    // 运行时控制（CMD 线程写 volatile，音频线程包边界读）
    private volatile boolean running = true;
    private volatile boolean enforceMode; // Y-1：生产默认 true（ENFORCE），标定 observe 传 false
    private volatile long pendingStallMs = 0L;
    private volatile float targetGain = 1.0f;
    private volatile boolean muted = false;

    private Thread thread;
    private MediaCodec codec;
    private AudioTrack audioTrack;
    private boolean firstOutputCalibrated = false; // M4
    private boolean rawPcm; // 【4B-3】RAW PCM 直传模式（音频线程单写单读；null 时记账按 opus 960 估计）

    // 诊断计数
    private long lastLogMs = 0L;
    private long mediaPkts = 0L;
    private long hbSeen = 0L;
    private long configSeen = 0L;
    private int lastUnderrunCount = 0;
    private long lastPtsUs = -1L; // pts 跳变探针（-1 = 未初始化）
    private int nonZeroDeltaLogs = 0; // 逐包校准留痕限流（前 10 条）
    private final MediaCodec.BufferInfo drainInfo = new MediaCodec.BufferInfo(); // 复用，免热路径分配
    private int feedFailStreak = 0; // 连续喂入失败轮数（防空转 + codec 死亡熔断）
    private long firstPtsUs = -1L;    // pts 速率基线（server 采集钟）
    private long ptsRateWallStartMs = 0L; // pts 速率的墙钟起点

    /**
     * @param socket         已连接的音频 Socket
     * @param preReadCodecId classifyAudio 已 peek 的 4B codec id（未预读传 -1 自读）
     * @param highMs         高水位触发阈值（DT50 定版 120）
     * @param lowMs          低水位解除阈值（DT50 定版 80）
     * @param enforceDefault true=ENFORCE 常驻（Y-1 生产默认）；标定传 false
     */
    public OpusAudioPlayer(Socket socket, int preReadCodecId, int highMs, int lowMs,
            boolean enforceDefault) {
        this.socket = socket;
        this.preReadCodecId = preReadCodecId;
        this.enforceMode = enforceDefault;
        this.tracker = AudioWatermarkTracker.fromMillis(highMs, lowMs, 10);
    }

    /** 4A-4 接线点：0xF1 ACTIVE/RELEASED → 静音/恢复（硬件音量，PCM 流不动） */
    public void setMuted(boolean m) {
        muted = m;
        applyVolume();
    }

    /** 增益调节（0.0~1.0）。 */
    public void setGain(float gain) {
        targetGain = gain;
        applyVolume();
    }

    private void applyVolume() {
        AudioTrack track = audioTrack;
        if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
            try {
                track.setVolume(muted ? 0.0f : targetGain);
            } catch (Exception ignored) {
            }
        }
    }

    /** Y-1：追帧模式切换（observe=仅观测 / enforce=执行丢帧）。 */
    public void setEnforceMode(boolean enforce) {
        enforceMode = enforce;
        Diag.bp(TAG + ".模式切换", "mode=" + (enforce ? "ENFORCE" : "OBSERVE"));
    }

    /** M2：阈值在线热更新（high 在前、low 在后，毫秒），账本与窗口保留。 */
    public void updateThresholds(int highMs, int lowMs) {
        tracker.setThresholdsMillis(highMs, lowMs);
        Diag.bp(TAG + ".阈值更新", "high=" + highMs + "ms low=" + lowMs + "ms");
    }

    /** W-12：注入一次模拟链路停顿（音频线程在包边界 sleep，数据在内核 Recv-Q 真实堆积）。 */
    public void injectStallMs(long stallMs) {
        if (stallMs > 0) {
            pendingStallMs = stallMs;
        }
    }

    /** CMD wm? 快照（CMD 线程跨线程读 volatile 字段，doc/48 A4）。 */
    public String queryWatermarkSnapshot() {
        return "mode=" + (enforceMode ? "ENFORCE" : "OBSERVE")
                + " backlog=" + framesToMs(tracker.getBacklogFrames())
                + "ms(vis=" + framesToMs(tracker.getVisibleBacklogFrames())
                + ",hid=" + framesToMs(tracker.getHiddenBacklogFrames()) + ")"
                + " winMin=" + framesToMs(tracker.getWindowMinFrames()) + "ms"
                + " above=" + tracker.isAboveWatermark()
                + " range=[" + framesToMs(tracker.getLowFrames()) + "," + framesToMs(tracker.getHighFrames()) + "]ms"
                + " dropped=" + tracker.getDroppedPacketsCount()
                + " quantum=" + tracker.getHeadQuantumFrames() + "F";
    }

    /** 会话收尾/调试断链（cmd=audiodrop）——置位 + 关 socket 立即解除阻塞读（F6）。 */
    public void stopPlayer() {
        running = false;
        try {
            socket.close();
        } catch (Exception ignored) {
        }
    }

    public void start() {
        thread = new Thread(this::runLoop, "opus-audio-player");
        thread.setDaemon(true);
        thread.start();
    }

    private void runLoop() {
        try {
            // 【2026-12-10 专家批】音频线程最高调度优先级——视频解码/网络线程不得抢占时间片
            android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
            socket.setSoTimeout(SO_TIMEOUT_MS);
            DataInputStream dis = new DataInputStream(
                    new BufferedInputStream(socket.getInputStream(), 16 * 1024));

            // F1：三态 codec id 校验（支持 classifyAudio peek 移交）
            int codecId = (preReadCodecId != -1) ? preReadCodecId : dis.readInt();
            if (codecId == 0) {
                Diag.bp(TAG + ".降级", "server 音频禁用（writeDisableStream code 0）→ 纯视频");
                return;
            }
            if (codecId != CODEC_ID_OPUS && codecId != CODEC_ID_RAW) {
                Diag.bp(TAG + ".降级", "未知 codec id 0x" + Integer.toHexString(codecId) + " → 降级");
                return;
            }
            boolean rawPcm = codecId == CODEC_ID_RAW;
            this.rawPcm = rawPcm;
            Diag.bp(TAG + ".连接", "音频流确认 " + (rawPcm ? "raw PCM 直传" : "opus")
                    + "（判死=" + SO_TIMEOUT_MS + "ms mode="
                    + (enforceMode ? "ENFORCE" : "OBSERVE") + "）");

            if (rawPcm) {
                // 【4B-3】ECARX G636 裁剪 Opus 解码器 → RAW PCM 直传（无解码器，AudioTrack 直喂；
                // 水位线账本语义不变：到达帧数 = payload/4 精确记账）
                initRawTrack();
                runRawLoop(dis);
                return;
            }

            // F5/M1：校验通过立即用自有三件套 CSD 初始化（不等 config 包），消除会话头空转欠载
            initDecoderAndTrack();
            lastLogMs = System.currentTimeMillis();
            lastUnderrunCount = audioTrack.getUnderrunCount();

            while (running) {
                // 调试钩子：包边界注入停顿（W-12 与真实弱网停顿物理等效）
                long stall = pendingStallMs;
                if (stall > 0) {
                    pendingStallMs = 0;
                    Diag.bp(TAG + ".注入停顿", "stall=" + stall + "ms");
                    Thread.sleep(stall);
                }

                // 【2026-12-10 非阻塞背压管线（W-11 修订，专家批）】步骤 0：先排空已就绪
                // 输出帧腾出解码器输入槽——喂入不再被"先塞输入再等 10ms 输出"的回合制
                // 空等卡住吞吐（实测该模式吞吐仅 46.9 pkt/s < 到包 49.88 pkt/s）。
                drainOutput(0);

                // 步骤 1：slurp——抽干用户态缓冲 + 内核 Recv-Q 中已到达的完整包（隐藏积压入账）
                slurpAvailablePackets(dis);

                // 步骤 2：取包——队列非空 poll；空则阻塞读 1 包（SoTimeout 判死语义不变）
                AudioPacket pkt = packetQueue.pollFirst();
                if (pkt == null) {
                    pkt = readOnePacket(dis, rawPcm);
                    if (pkt == null) {
                        continue; // 心跳空包（size=0），跳过
                    }
                }

                // M3/F5：远端 config 包（pts<0）仅诊断计数，绝不喂解码器（configure 已持有 CSD）
                if (pkt.pts < 0) {
                    configSeen++;
                    if (configSeen == 1) {
                        Diag.bp(TAG + ".config", "OpusHead config " + pkt.payload.length + "B 到达（已由前置 CSD 覆盖）");
                    }
                    continue;
                }

                if (codec == null) {
                    continue;
                }

                // 步骤 3：水位线决策（解码前；命中且 ENFORCE → 跳过解码与写入）
                boolean drop = tracker.shouldDrop(audioTrack.getPlaybackHeadPosition(),
                        pkt.expectedFrames);
                if (drop && enforceMode) {
                    tracker.onDropped(pkt.expectedFrames);
                    maybeLogStats();
                    continue;
                }

                // 步骤 4：非阻塞喂入（W-11 修订 2026-12-10 专家批）：输入槽满 ≠ 丢包——
                // 包仍在 packetQueue 未丢失，回队头重试；账本已在 onPacketRead 记过，
                // 不重复记也不记 onDropped（原 W-11 直接丢包造成 17% 人为内容空洞）。
                int inIndex;
                try {
                    inIndex = codec.dequeueInputBuffer(1000);
                } catch (Exception e) {
                    Diag.bp(TAG + ".异常", "dequeueInputBuffer: " + e);
                    packetQueue.addFirst(pkt);
                    drainOutput(2000);
                    continue;
                }
                if (inIndex < 0) {
                    packetQueue.addFirst(pkt);
                    // 防空转（专家提示）：2ms 短阻塞等解码器吐帧——既不 100% 忙等，
                    // 又在解码器一吐出数据瞬间立刻唤醒推进管线，零额外延迟。
                    drainOutput(2000);
                    if (++feedFailStreak > 250) {
                        throw new IllegalStateException("解码器输入槽持续 " + feedFailStreak
                                + " 轮无空闲且无输出（疑似 codec 死亡）");
                    }
                    continue;
                }
                feedFailStreak = 0;
                ByteBuffer inBuf = codec.getInputBuffer(inIndex);
                if (inBuf == null) {
                    packetQueue.addFirst(pkt);
                    continue;
                }
                inBuf.clear();
                inBuf.put(pkt.payload);
                codec.queueInputBuffer(inIndex, 0, pkt.payload.length, pkt.pts, 0);
                maybeLogStats();
            }
        } catch (EOFException e) {
            Diag.bp(TAG + ".断开", "音频流 EOF（server 侧音频链关闭）→ 降级纯视频");
        } catch (SocketTimeoutException e) {
            Diag.bp(TAG + ".判死", "音频 " + SO_TIMEOUT_MS + "ms 静默 → 降级纯视频（Q-I 降级隔离）");
        } catch (Exception e) {
            Diag.bp(TAG + ".异常", "音频播放异常降级: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        } finally {
            releaseResources();
            Diag.bp(TAG + ".结束", "音频线程退出（mediaPkts=" + mediaPkts + " 心跳=" + hbSeen
                    + " dropped=" + tracker.getDroppedPacketsCount() + "）");
        }
    }

    /** 批量抽干 BufferedInputStream（含 FIONREAD 内核余量）中已到达的完整包入内存队列。 */
    private void slurpAvailablePackets(DataInputStream dis) throws IOException {
        while (dis.available() >= 12) {
            AudioPacket pkt = readOnePacket(dis, rawPcm);
            if (pkt != null) {
                packetQueue.addLast(pkt);
            }
        }
    }

    /**
     * 读单个 scrcpy 音频帧 [pts8][size4][payload]。
     *
     * @return 心跳空包返回 null；媒体包在入队前完成 onPacketRead 记账（W-1 计数点）
     */
    private AudioPacket readOnePacket(DataInputStream dis, boolean rawFrames) throws IOException {
        long ptsAndFlags = dis.readLong();
        int size = dis.readInt();

        if (size == 0) {
            hbSeen++; // Q-E：心跳空包不计水位线不喂 codec
            return null;
        }
        if (size < 0 || size > 512 * 1024) {
            throw new IOException("非法音频包长 " + size);
        }
        byte[] payload = new byte[size];
        dis.readFully(payload);

        if (ptsAndFlags < 0) { // bit63=1：config 包，不计入帧守恒账本
            return new AudioPacket(ptsAndFlags, payload, 0);
        }

        // 【4B-3】记账帧数：opus 按 W-1 统一 960 估计（解码前不可知）；raw PCM 精确 = 字节/4
        //（48k 立体声 s16），账本零漂移
        int frames = rawFrames ? payload.length / 4 : DEFAULT_FRAME_SAMPLES;
        mediaPkts++;
        if (mediaPkts == 50) {
            Diag.bp(TAG + ".流确认", "前 50 媒体包正常（含心跳 " + hbSeen + "）");
        }
        // 【R2-5 根因定位 2026-12-10】pts 跳变探针：pts 为 server 采集侧时间戳（µs）。
        // pts 冻结后跳变 >100ms = server 编码线程停顿（停顿期无人产数据，内核队列恒空）；
        // pts 平滑而到达突发 = 网络层吃包。二者二选一定位瓶颈段。
        if (lastPtsUs >= 0) {
            long jumpUs = ptsAndFlags - lastPtsUs;
            if (jumpUs > 100_000L) {
                Diag.bp(TAG + ".pts跳变", "+" + (jumpUs / 1000L) + "ms 于第 " + mediaPkts
                        + " 包（wallArrival=" + System.currentTimeMillis() + "）");
            }
        }
        lastPtsUs = ptsAndFlags;
        if (firstPtsUs < 0) {
            firstPtsUs = ptsAndFlags;
            ptsRateWallStartMs = System.currentTimeMillis();
        }
        tracker.onPacketRead(frames); // W-1/M4：opus 按 960 估计记账，raw 按精确帧数（首输出自校准）
        return new AudioPacket(ptsAndFlags, payload, frames);
    }

    /**
     * 排空解码器输出并零拷贝写入 AudioTrack（HAL 节拍器）。
     * 首次按调用方超时等待，后续一律 0 超时纯排空；含 M4 首帧留痕与逐包校准。
     */
    private void drainOutput(long timeoutUs) {
        MediaCodec.BufferInfo info = drainInfo;
        long wait = timeoutUs;
        while (true) {
            int outIndex;
            try {
                outIndex = codec.dequeueOutputBuffer(info, wait);
            } catch (Exception e) {
                Diag.bp(TAG + ".异常", "dequeueOutputBuffer: " + e);
                return;
            }
            wait = 0;
            if (outIndex < 0) {
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    continue;
                }
                return; // INFO_TRY_AGAIN_LATER：暂无更多输出
            }
            ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
            if (outBuf != null && info.size > 0) {
                outBuf.position(info.offset);
                outBuf.limit(info.offset + info.size);
                int pcmFrames = info.size / BYTES_PER_FRAME;

                // M4/Y-3：首输出无条件留痕；逐包校准（实测 MTK 每包输出恰 960F 除首包 648，
                // 校准通常为 0 动作；若未来出现非 960 输出自动入账，防幻影累积重演）
                if (!firstOutputCalibrated) {
                    firstOutputCalibrated = true;
                    Diag.bp(TAG + ".首帧自校准", "actualFrames=" + pcmFrames + " delta="
                            + (pcmFrames - DEFAULT_FRAME_SAMPLES));
                }
                int delta = pcmFrames - DEFAULT_FRAME_SAMPLES;
                if (delta != 0) {
                    tracker.adjustReceivedFrames(delta);
                    if (nonZeroDeltaLogs < 10) {
                        nonZeroDeltaLogs++;
                        Diag.bp(TAG + ".逐包校准", "第" + mediaPkts + "包输出 " + pcmFrames
                                + "F（delta=" + delta + "）累计校准中");
                    }
                }

                // 零拷贝阻塞写（HAL 节拍器：缓冲满时自然阻塞，为整条管线定速）
                int writtenBytes = audioTrack.write(outBuf, info.size, AudioTrack.WRITE_BLOCKING);
                if (writtenBytes > 0) {
                    tracker.onFramesWritten(writtenBytes / BYTES_PER_FRAME,
                            audioTrack.getPlaybackHeadPosition());
                }
            }
            codec.releaseOutputBuffer(outIndex, false);
        }
    }

    /** F5/M1：完整 csd-0+csd-1+csd-2 前置初始化（解码器与 AudioTrack 同步就绪）。 */
    /** 【4B-3】RAW PCM 直传：无解码器，AudioTrack 直喂（采集格式 48kHz 立体声 s16，与 Opus 解码输出一致）。 */
    private void initRawTrack() throws Exception {
        int minBufSize = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bufferSize = Math.max(minBufSize * BUFFER_MULTIPLIER, 4096);
        AudioAttributes attrs = new AudioAttributes.Builder()
                // 【4B-3 路由修正 2026-12-11 用户裁定】USAGE_MEDIA → AAUTO_MEDIA → bus0_media_out（娱乐音箱立体声）；原 NAVIGATION_GUIDANCE → bus1_navigation_out（单声道导航总线=头枕音箱，G636 路由表实测）；焦点由 0xF1 流程显式管理
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat audioFormat = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        audioTrack = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        applyVolume();
        audioTrack.play();
        Diag.bp(TAG + ".就绪", "RAW PCM AudioTrack 就绪（48kHz 立体声 16bit bufBytes=" + bufferSize + "）");
    }

    private void initDecoderAndTrack() throws Exception {
        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS,
                SAMPLE_RATE, CHANNEL_COUNT);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(OPUS_HEAD));
        ByteBuffer csd1 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(OPUS_PRE_SKIP_NS);
        csd1.flip();
        format.setByteBuffer("csd-1", csd1);
        ByteBuffer csd2 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(OPUS_SEEK_PRE_ROLL_NS);
        csd2.flip();
        format.setByteBuffer("csd-2", csd2);

        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        codec.configure(format, null, null, 0);
        codec.start();

        int minBufSize = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bufferSize = Math.max(minBufSize * BUFFER_MULTIPLIER, 4096);
        AudioAttributes attrs = new AudioAttributes.Builder()
                // 【4B-3 路由修正 2026-12-11 用户裁定】USAGE_MEDIA → AAUTO_MEDIA → bus0_media_out（娱乐音箱立体声）；原 NAVIGATION_GUIDANCE → bus1_navigation_out（单声道导航总线=头枕音箱，G636 路由表实测）；焦点由 0xF1 流程显式管理
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat audioFormat = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        audioTrack = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        applyVolume();
        audioTrack.play();
        Diag.bp(TAG + ".就绪", "Opus 解码器 + AudioTrack 就绪（48kHz 立体声 16bit bufBytes="
                + bufferSize + "）");
    }

    /**
     * 【4B-3】RAW PCM 主循环：无解码器——包（PCM chunk）经水位线判定后直喂 AudioTrack。
     * 账本语义与 Opus 路径一致：到达帧数精确记账（payload/4），drop→onDropped，
     * write→onFramesWritten(written/4, head)。心跳/config 防御分支与 Opus 路径相同。
     */
    private void runRawLoop(DataInputStream dis) throws IOException, InterruptedException {
        while (running) {
            long stall = pendingStallMs;
            if (stall > 0) {
                pendingStallMs = 0;
                Diag.bp(TAG + ".注入停顿", "stall=" + stall + "ms");
                Thread.sleep(stall);
            }
            AudioPacket pkt = readOnePacket(dis, true);
            if (pkt == null) {
                continue; // 心跳空包
            }
            if (pkt.pts < 0) {
                continue; // raw 无 config 包，防御
            }
            int frames = pkt.expectedFrames; // = payload.length/4 精确
            boolean drop = tracker.shouldDrop(audioTrack.getPlaybackHeadPosition(), frames);
            if (drop && enforceMode) {
                tracker.onDropped(frames);
                maybeLogStats();
                continue;
            }
            int written = audioTrack.write(pkt.payload, 0, pkt.payload.length,
                    AudioTrack.WRITE_BLOCKING);
            if (written > 0) {
                tracker.onFramesWritten(written / 4, audioTrack.getPlaybackHeadPosition());
            }
            maybeLogStats();
        }
    }

    /** 每 5s 一行积压曲线（2-2/2-3/2-4 验收证据）。 */
    private void maybeLogStats() {
        long now = System.currentTimeMillis();
        if (now - lastLogMs < 5000) {
            return;
        }
        lastLogMs = now;
        int currentUnderruns = audioTrack.getUnderrunCount();
        int underrunDelta = currentUnderruns - lastUnderrunCount;
        lastUnderrunCount = currentUnderruns;
        Diag.bp(TAG + ".水位", "mode=" + (enforceMode ? "ENFORCE" : "OBSERVE")
                + " backlog=" + framesToMs(tracker.getBacklogFrames())
                + "ms(vis=" + framesToMs(tracker.getVisibleBacklogFrames())
                + ",hid=" + framesToMs(tracker.getHiddenBacklogFrames()) + ")"
                + " winMin=" + framesToMs(tracker.getWindowMinFrames())
                + " above=" + tracker.isAboveWatermark()
                + " q=" + packetQueue.size()
                + " dropped=" + tracker.getDroppedPacketsCount()
                + " underrunΔ=" + underrunDelta
                + " quantum=" + tracker.getHeadQuantumFrames() + "F"
                + " pkts=" + mediaPkts + " ptsRate=" + ptsRatePerSec());
    }

    private static String framesToMs(long frames) {
        return String.valueOf(frames * 1000L / SAMPLE_RATE);
    }

    /** server 采集钟速率（pts 增量 / 墙钟增量，1.000=实时）。>1.02 = 手机侧超产，<0.98 = 欠产。 */
    private String ptsRatePerSec() {
        if (firstPtsUs < 0 || lastPtsUs <= firstPtsUs) {
            return "n/a";
        }
        long wall = System.currentTimeMillis() - ptsRateWallStartMs;
        if (wall < 1000) {
            return "n/a";
        }
        long ptsSpanMs = (lastPtsUs - firstPtsUs) / 1000L;
        return String.format(java.util.Locale.US, "%.3f", (double) ptsSpanMs / wall);
    }

    private void releaseResources() {
        try {
            if (codec != null) {
                codec.stop();
                codec.release();
            }
        } catch (Exception ignored) {
        }
        try {
            if (audioTrack != null) {
                audioTrack.stop();
                audioTrack.release();
            }
        } catch (Exception ignored) {
        }
        try {
            socket.close(); // A5：线程自主判死/EOF 退出时立即释放
        } catch (Exception ignored) {
        }
    }
}
