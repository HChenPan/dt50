package com.hchenpan.carplay.client;

import com.hchenpan.carplay.client.Diag;
import com.hchenpan.carplay.common.Protocol;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * scrcpy v2.4 video 流解析（全大端；帧头 [pts&flags(8)][size(4)]，Streamer.writeFrameMeta 顺序）。
 * 从 SimpleReceiverActivity 提出为独立类（阶段二悬浮窗与全屏调试模式共用）。
 */
public final class VideoParser {

    public static final class Frame {
        public final byte[] payload;
        public final boolean isConfig;

        Frame(byte[] p, boolean c) {
            payload = p;
            isConfig = c;
        }
    }

    public int videoW, videoH;
    private final DataInputStream din;
    private static final byte[] START_CODE = {0, 0, 0, 1};

    public VideoParser(InputStream ins) {
        din = new DataInputStream(new BufferedInputStream(ins, 256 * 1024));
    }

    /** 流头 12B：codecId(4, "h264" 的大端 int) + width(4) + height(4) */
    public void readStreamMeta() throws IOException {
        Diag.event("float", "readStreamMeta 开始（等待 12B 流头，SoTimeout 窗口内）");
        byte[] codec = new byte[4];
        din.readFully(codec);
        if (codec[0] != 0x68 || codec[1] != 0x32 || codec[2] != 0x36 || codec[3] != 0x34) {
            Diag.event("float", "readStreamMeta 失败: 非 H.264 流头 " + new String(codec));
            throw new IOException("非 H.264 流: " + new String(codec));
        }
        videoW = din.readInt();
        videoH = din.readInt();
        Diag.event("float", "readStreamMeta 成功: " + videoW + "x" + videoH);
    }

    public Frame readFrame() throws IOException {
        long lastPacketTs = 0;
        while (true) {
            long now = android.os.SystemClock.uptimeMillis();
            if (lastPacketTs > 0) {
                long gap = now - lastPacketTs;
                if (gap > 1000) {
                    // P22（2026-12-06）：包间隔轮廓——死亡前的间隔演变（稳定 500ms→渐增
                    // =缓冲堆积；骤变=链路硬断；心跳消失但帧继续=心跳线程死亡）直接定性
                    Diag.event("float", "包间隔 " + gap + "ms（>1s 告警）");
                }
            }
            long ptsAndFlags = din.readLong(); // 先 8B pts&flags
            int size = din.readInt();          // 后 4B size
            lastPacketTs = android.os.SystemClock.uptimeMillis();
            if (size == 0) {
                // R4（2026-12-06）：server 500ms 空闲心跳空包（pts=0,size=0）——跳过，
                // 继续读下一帧。作用：活连接上 SoTimeout 永不触发，连接死亡 5s 内实锤
                continue;
            }
            byte[] payload = new byte[size];
            din.readFully(payload);
            return new Frame(payload, ptsAndFlags == Protocol.PACKET_FLAG_CONFIG);
        }
    }

    public List<byte[]> splitConfig(byte[] config) {
        List<byte[]> nals = new ArrayList<>();
        int idx = indexOf(config, START_CODE, 0);
        while (idx >= 0) {
            int next = indexOf(config, START_CODE, idx + 4);
            nals.add(java.util.Arrays.copyOfRange(config, idx, next > 0 ? next : config.length));
            idx = next;
        }
        return nals;
    }

    private static int indexOf(byte[] data, byte[] pattern, int from) {
        outer:
        for (int i = from; i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
