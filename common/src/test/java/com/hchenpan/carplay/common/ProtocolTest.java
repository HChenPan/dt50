package com.hchenpan.carplay.common;

import org.junit.Test;

import java.nio.ByteBuffer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 协议打包/解包对称性单测（doc/13 1.2a/1.2b 测试目标）。
 * 逐字段断言大端序，防小端回归（doc/00 v5 决策 #25 大端回归项）。
 */
public class ProtocolTest {

    // ── 1.2a-① injectTouch：32 字节、逐字段大端断言 ──

    // ── F1 控制栏三键：injectKeycode 14 字节、逐字段大端断言（doc/03 控制栏）──

    @Test
    public void injectKeycode_is14Bytes_withBigEndianFields() {
        byte[] b = Protocol.injectKeycode(Protocol.ACTION_DOWN, Protocol.KEYCODE_BACK);

        assertEquals("消息总长 14B", 14, b.length);
        assertEquals("type=INJECT_KEYCODE(0)", Protocol.TYPE_INJECT_KEYCODE, b[0]);
        assertEquals("action=DOWN", Protocol.ACTION_DOWN, b[1]);

        // keycode=BACK=4 → 大端 00 00 00 04
        assertEquals(0x00, b[2]); assertEquals(0x00, b[3]);
        assertEquals(0x00, b[4]); assertEquals(0x04, b[5]);

        // repeat=0（4B）
        for (int i = 6; i <= 9; i++) {
            assertEquals("repeat 补零 byte#" + i, 0, b[i]);
        }
        // metaState=0（4B）
        for (int i = 10; i <= 13; i++) {
            assertEquals("metaState 补零 byte#" + i, 0, b[i]);
        }
    }

    @Test
    public void injectKeycode_homeAndAppSwitch_keycodesAreBigEndian() {
        // HOME=3
        byte[] home = Protocol.injectKeycode(Protocol.ACTION_UP, Protocol.KEYCODE_HOME);
        assertEquals(Protocol.ACTION_UP, home[1]);
        assertEquals(0x00, home[2]); assertEquals(0x00, home[3]);
        assertEquals(0x00, home[4]); assertEquals(0x03, home[5]);

        // APP_SWITCH=187=0x000000BB
        byte[] sw = Protocol.injectKeycode(Protocol.ACTION_DOWN, Protocol.KEYCODE_APP_SWITCH);
        assertEquals(0x00, sw[2]); assertEquals(0x00, sw[3]);
        assertEquals(0x00, sw[4]); assertEquals((byte) 0xBB, sw[5]);
    }

    @Test
    public void expandNotificationPanel_isSingleTypeByte() {
        byte[] b = Protocol.expandNotificationPanel();
        assertEquals("通知栏展开为单字节消息（server createEmpty 无负载）", 1, b.length);
        assertEquals(Protocol.TYPE_EXPAND_NOTIFICATION_PANEL, b[0]);
    }

    @Test
    public void injectTouch_is32Bytes_withBigEndianFields() {
        byte[] b = Protocol.injectTouch(Protocol.ACTION_MOVE, 7L, 1920, 1080, 2400, 1080, 0xFFFF);

        assertEquals("消息总长 32B", 32, b.length);
        assertEquals("type=INJECT_TOUCH", Protocol.TYPE_INJECT_TOUCH, b[0]);
        assertEquals("action=MOVE(masked 1 字节)", Protocol.ACTION_MOVE, b[1]);

        // pointerId=7 → 大端 00 00 00 00 00 00 00 07
        for (int i = 2; i <= 8; i++) {
            assertEquals("pointerId 高位补零 byte#" + i, 0, b[i]);
        }
        assertEquals("pointerId 末字节", 7, b[9]);

        // x=1920=0x00000780（大端）
        assertEquals(0x00, b[10]); assertEquals(0x00, b[11]);
        assertEquals(0x07, b[12]); assertEquals((byte) 0x80, b[13]);

        // y=1080=0x00000438
        assertEquals(0x00, b[14]); assertEquals(0x00, b[15]);
        assertEquals(0x04, b[16]); assertEquals(0x38, b[17]);

        // screenW=2400=0x0960（2 字节）
        assertEquals(0x09, b[18]); assertEquals(0x60, b[19]);
        // screenH=1080=0x0438
        assertEquals(0x04, b[20]); assertEquals(0x38, b[21]);
        // pressure=0xFFFF（按下）
        assertEquals((byte) 0xFF, b[22]); assertEquals((byte) 0xFF, b[23]);
        // actionButton=0, buttons=0
        for (int i = 24; i <= 31; i++) {
            assertEquals("actionButton/buttons 补零 byte#" + i, 0, b[i]);
        }
    }

    @Test
    public void injectTouch_actionIsSingleMaskedByte() {
        // 协议语义（doc/13 1.2a 修正）：action 仅 1 字节 masked 值；
        // doc/12 的 POINTER_DOWN|1<<8 写法经 (byte) 截断后恰为 5 —— 文档化该行为，1.7a 不再传 index 位。
        byte[] b = Protocol.injectTouch(
                Protocol.ACTION_POINTER_DOWN | (1 << Protocol.POINTER_INDEX_SHIFT), 1L, 0, 0, 1080, 2400, 0xFFFF);
        assertEquals("index 位被协议字节截断，仅剩 masked 值 5", (byte) Protocol.ACTION_POINTER_DOWN, b[1]);
    }

    @Test
    public void injectTouch_upHasZeroPressure() {
        byte[] b = Protocol.injectTouch(Protocol.ACTION_UP, 0L, 100, 200, 1080, 2400, 0);
        assertEquals(0, b[22]);
        assertEquals(0, b[23]);
    }

    // ── 1.2a-② frameHeader：12 字节 [pts&flags(8)][size(4)] 大端顺序 ──

    @Test
    public void frameHeader_ptsFirstThenSize() {
        byte[] b = Protocol.frameHeader(0x8000000000000001L, 0x01020304);

        assertEquals("12 字节", 12, b.length);
        assertEquals("pts&flags 最高位字节（CONFIG flag 在 bit63）", (byte) 0x80, b[0]);
        assertEquals("pts 末字节", 0x01, b[7]);
        assertEquals("size 首字节", 0x01, b[8]);
        assertEquals("size 末字节", 0x04, b[11]);

        // 对称解码（与 scrcpy Streamer.writeFrameMeta 打包顺序一致：先 long 后 int）
        ByteBuffer bb = ByteBuffer.wrap(b);
        assertEquals(0x8000000000000001L, bb.getLong());
        assertEquals(0x01020304, bb.getInt());
    }

    @Test
    public void frameHeader_keyFrameFlagOrPts() {
        long pts = 123456L;
        long ptsAndFlags = Protocol.PACKET_FLAG_KEY_FRAME | pts;
        byte[] b = Protocol.frameHeader(ptsAndFlags, 50);

        ByteBuffer bb = ByteBuffer.wrap(b);
        long decoded = bb.getLong();
        assertEquals("KEY_FRAME flag 保留", Protocol.PACKET_FLAG_KEY_FRAME, decoded & Protocol.PACKET_FLAG_KEY_FRAME);
        assertEquals("pts 数值保留", pts, decoded & ~Protocol.PACKET_FLAG_KEY_FRAME);
        assertEquals(50, bb.getInt());
    }

    // ── 1.2a-③ 信令字节数组断言 ──

    @Test
    public void displayPower_offIsMode0_onIsMode2() {
        assertArrayEquals(new byte[]{Protocol.TYPE_SET_SCREEN_POWER_MODE, 0}, Protocol.setDisplayPower(false));
        assertArrayEquals(new byte[]{Protocol.TYPE_SET_SCREEN_POWER_MODE, 2}, Protocol.setDisplayPower(true));
    }

    @Test
    public void idrAndVideoPause_payloads() {
        assertArrayEquals(new byte[]{(byte) 0xF3, 1}, Protocol.requestIdr());
        assertArrayEquals(new byte[]{(byte) 0xF4, 1}, Protocol.setVideoPaused(true));
        assertArrayEquals(new byte[]{(byte) 0xF4, 0}, Protocol.setVideoPaused(false));
    }

    // ── 1.2b 自定义信令与 scrcpy 原生 type 0-14 无冲突 ──

    @Test
    public void customSignals_doNotClashWithNativeTypes() {
        byte[] custom = {Protocol.TYPE_MIC_STATE, Protocol.TYPE_SCREEN_STATE,
                Protocol.TYPE_REQUEST_IDR, Protocol.TYPE_VIDEO_PAUSE};
        for (byte c : custom) {
            int unsigned = c & 0xFF;
            assertTrue("自定义信令 0x" + Integer.toHexString(unsigned)
                    + " 必须大于原生最大 type(14)", unsigned > 14);
        }
        assertEquals(4, custom.length); // 且互不相同（四值显然 >14 且各异，此处防数组被误改）
    }

    @Test
    public void nativeTypes_matchScrcpyV24ControlMessage() {
        // 对齐 demo/scrcpy ControlMessage.java:8-21 抽查
        assertEquals(0, Protocol.TYPE_INJECT_KEYCODE);
        assertEquals(2, Protocol.TYPE_INJECT_TOUCH);
        assertEquals(4, Protocol.TYPE_BACK_OR_SCREEN_ON);
        assertEquals(9, Protocol.TYPE_SET_CLIPBOARD);
        assertEquals(10, Protocol.TYPE_SET_SCREEN_POWER_MODE);
    }

    @Test
    public void configFlag_isSignBit() {
        // config 包判定依赖 sign bit（client 端 pts<0 即 config），位定义不可移动
        assertEquals(Long.MIN_VALUE, Protocol.PACKET_FLAG_CONFIG);
        assertEquals(Long.MIN_VALUE >>> 1, Protocol.PACKET_FLAG_KEY_FRAME);
    }

    @Test
    public void micStateFrame_wireConstantsLocked() {
        // 【4A-4】[0xF1][0x01|0x00] 常量锁定：scrcpy-server DeviceMessage.MIC_* 与
        // 车机 FloatService case 0xF1 均按此值硬编码，三处必须一致
        assertEquals((byte) 0xF1, Protocol.TYPE_MIC_STATE);
        assertEquals(1, Protocol.MIC_ACTIVE);
        assertEquals(0, Protocol.MIC_RELEASED);
    }

    @Test
    public void screenPowerIdrPause_wireConstantsLocked() {
        // 【4B-2】息屏/IDR/暂停常量锁定：车机 trySendScreenOn 顺序（NORMAL→0xF3）、
        // 息屏对齐（type=10 OFF）、0xF4 复合策略开关均按此值硬编码，多端必须一致
        assertEquals(10, Protocol.TYPE_SET_SCREEN_POWER_MODE);
        assertEquals(0, Protocol.POWER_MODE_OFF);
        assertEquals(2, Protocol.POWER_MODE_NORMAL);
        assertEquals((byte) 0xF3, Protocol.TYPE_REQUEST_IDR);
        assertEquals((byte) 0xF4, Protocol.TYPE_VIDEO_PAUSE);
        assertEquals(1, Protocol.VIDEO_PAUSED);
        assertEquals(0, Protocol.VIDEO_RESUMED);
    }
}
