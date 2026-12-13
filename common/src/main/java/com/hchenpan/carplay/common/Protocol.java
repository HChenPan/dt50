package com.hchenpan.carplay.common;

import java.nio.ByteBuffer;

/**
 * 双端共享协议库：scrcpy v2.4 控制消息 + 自定义扩展信令（0xF1-F4）+ 配置常量。
 *
 * <p>字节序约定：scrcpy 协议统一<b>大端</b>（control 消息与视频帧头均为 network order）。
 * ByteBuffer 默认即 BIG_ENDIAN，禁止调用 order() 改写。
 * 依据：scrcpy v2.4 {@code Streamer.writeFrameMeta} 与 {@code ControlMessageReader}（本仓库 demo/scrcpy 已逐行核对）。
 *
 * <p>来源：doc/12 §2（v5），经源码核对修正 2 处：
 * ① 息屏消息采用官方名 {@link #TYPE_SET_SCREEN_POWER_MODE}（doc/12 曾名 SET_DISPLAY_POWER，type=10 值一致）；
 * ② 触控 action 语义注释修正（见 {@link #ACTION_POINTER_DOWN}）。
 */
public final class Protocol {

    private Protocol() {
        // not instantiable
    }

    // ── scrcpy v2.4 控制消息类型（client → server，值与 ControlMessage.java:8-21 对齐）──
    public static final byte TYPE_INJECT_KEYCODE = 0;
    public static final byte TYPE_INJECT_TEXT = 1;
    public static final byte TYPE_INJECT_TOUCH = 2;
    public static final byte TYPE_INJECT_SCROLL = 3;
    public static final byte TYPE_BACK_OR_SCREEN_ON = 4;
    public static final byte TYPE_EXPAND_NOTIFICATION_PANEL = 5;  // 展开通知栏（server 反射 StatusBarManager，免注入）
    public static final byte TYPE_SET_CLIPBOARD = 9;          // 双向剪贴板（阶段三）
    /** 官方真息屏（type=10；server 内反射 SurfaceControl.setDisplayPowerMode，doc/00 #26） */
    public static final byte TYPE_SET_SCREEN_POWER_MODE = 10;

    // ── 自定义扩展信令（doc/00 v5 决策 #24；server 补丁规格 doc/13 1.3b-d）──
    public static final byte TYPE_MIC_STATE = (byte) 0xF1;    // server→client：手机录音激活/释放
    public static final byte TYPE_SCREEN_STATE = (byte) 0xF2; // server→client：息屏执行结果
    public static final byte TYPE_REQUEST_IDR = (byte) 0xF3;  // client→server：强制请求 I 帧
    public static final byte TYPE_VIDEO_PAUSE = (byte) 0xF4;  // client→server：暂停/恢复编码
    public static final byte TYPE_EXT_HEARTBEAT = (byte) 0xF5; // client→server：P2P 链路保活心跳（Q7，payload 1B seq）

    // ── 信令载荷 ──
    public static final byte MIC_ACTIVE = 1, MIC_RELEASED = 0;
    public static final byte SCREEN_OFF_OK = 0, SCREEN_ON_OK = 1, SCREEN_OFF_FAIL = 2;
    public static final byte VIDEO_PAUSED = 1, VIDEO_RESUMED = 0;

    // ── 显示电源模式（SurfaceControl.setDisplayPowerMode 取值）──
    public static final int POWER_MODE_OFF = 0, POWER_MODE_NORMAL = 2;

    // ── 视频流标志位（帧头 pts 字段高位复用，与 Streamer.java:11-12 对齐）──
    public static final long PACKET_FLAG_CONFIG = 1L << 63;
    public static final long PACKET_FLAG_KEY_FRAME = 1L << 62;

    // ── 全局配置 ──
    public static final int DATA_PORT = 27183;

    // ── BLE 广播主包状态字节（Manufacturer ID 0x0059 首字节，doc/56 §四.2 双端同构建强对齐）──
    // wire 层与 FSM 层共用本套常量，消除两层映射转换（专家核准指令 2）
    public static final byte BLE_ADV_STATE_CREATING = 0x00;            // GO 建群中（手机静默等待，勿扰）
    public static final byte BLE_ADV_STATE_GO_READY = 0x01;            // GO 就绪（后跟 4B goIp + 2B port，响应段直携 SSID/PWD）
    public static final byte BLE_ADV_STATE_HOT_READY = 0x02;           // 跳板热点就绪（仅 jumpDisabled=false 灰度回滚；凭证在响应段 0x005A）
    public static final byte BLE_ADV_STATE_WIFI_DISABLED = (byte) 0xE1; // 车机 Wi-Fi 底层离线（假开启，引导用户开关一次 Wi-Fi）
    public static final String SRV_VER = "2.4";
    public static final String SERVER_CLASS = "com.genymobile.scrcpy.Server";

    // ── 蓝牙热点跳板（2026-12-04 用户协议：凭证两端内置，蓝牙只传信号标志位）──
    // 车机 LocalOnlyHotspot（API 30 固定凭证重载）；被控端 WifiNetworkSpecifier 直连。
    // 凭证不过蓝牙（MTK 热点开启期间 BLE 广播被共存抑制，实测 3 轮热点窗口均无法命中）
    public static final String JUMP_SSID = "CarPlay-Jump";
    public static final String JUMP_PWD = "carplay123";

    // ── MotionEvent 动作常量（common 为纯 JVM，不依赖 android.jar）──
    // 协议事实（Controller.injectTouch 全逻辑实证，doc/13 1.7a 修订）：
    //   injectTouch 的 action 有效值仅 0(DOWN)/1(UP)/2(MOVE)，1 字节传输；
    //   **多指第二指的按下/抬起也发 DOWN(0)/UP(1)**，由 pointerId 区分手指——
    //   server 端 pointerCount>1 时自动把 DOWN/UP 合成为 ACTION_POINTER_*|(index<<8) 再注入
    //   （Controller.java:295-301）；裸 POINTER_DOWN(5)/POINTER_UP(6) 不在合成分支，
    //   会以非法 action 注入且 pointer.setUp 永不抬起 → 手势退化为"长按"（DT50 实测复现）。
    public static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2;
    /** @deprecated 协议中不存在（Android 内部合成值），勿在 client 使用；仅作常量镜像 */
    @Deprecated
    public static final int ACTION_POINTER_DOWN = 5, ACTION_POINTER_UP = 6;
    public static final int POINTER_INDEX_SHIFT = 8; // 仅作 Android MotionEvent 常量镜像，协议中不使用

    /** 息屏/亮屏：2 字节 [type=10][mode]，官方 server 原生支持（反射 setDisplayPowerMode） */
    public static byte[] setDisplayPower(boolean on) {
        return new byte[]{TYPE_SET_SCREEN_POWER_MODE, (byte) (on ? POWER_MODE_NORMAL : POWER_MODE_OFF)};
    }

    /** P2P 链路心跳：2 字节 [0xF5][seq]，防 specifier 网络空闲拆除（Q7）+ RTT 测量 */
    public static byte[] setHeartbeat(int seq) {
        return new byte[]{TYPE_EXT_HEARTBEAT, (byte) (seq & 0xFF)};
    }

    /** 强制 I 帧：2 字节自定义信令 */
    public static byte[] requestIdr() {
        return new byte[]{TYPE_REQUEST_IDR, 1};
    }

    /** 暂停恢复编码：2 字节自定义信令（恢复后 server 侧自动补 IDR，doc/13 1.3c） */
    public static byte[] setVideoPaused(boolean paused) {
        return new byte[]{TYPE_VIDEO_PAUSE, paused ? VIDEO_PAUSED : VIDEO_RESUMED};
    }

    // ── 系统按键 keycode（doc/03 控制栏三键；Android KeyEvent 常量值）──
    public static final int KEYCODE_BACK = 4, KEYCODE_HOME = 3, KEYCODE_APP_SWITCH = 187;

    /**
     * 展开通知栏：单字节 type=5（server 端 {@code Controller} 反射 StatusBarManager 直接调用，
     * 不走输入注入——DT50 实测 APP_SWITCH 键码被固件裁剪（PC input keyevent 187 亦无效），故用此替代）。
     */
    public static byte[] expandNotificationPanel() {
        return new byte[]{TYPE_EXPAND_NOTIFICATION_PANEL};
    }

    /**
     * injectKeycode 消息：14B 大端，字段序与 scrcpy {@code ControlMessageReader.parseInjectKeycode}
     * （type(1)+action(1)+keycode(4)+repeat(4)+metaState(4)）逐字段一致。
     * action 复用 {@link #ACTION_DOWN}/{@link #ACTION_UP}（Android KeyEvent 同值 0/1）；
     * repeat/metaState 恒 0。按键单击 = DOWN+UP 成对发送（由调用方拆两次包）。
     */
    public static byte[] injectKeycode(int action, int keycode) {
        return ByteBuffer.allocate(14)
                .put(TYPE_INJECT_KEYCODE)
                .put((byte) action)
                .putInt(keycode)
                .putInt(0)                          // repeat
                .putInt(0)                          // metaState
                .array();
    }

    /**
     * injectTouch 消息：32B 大端，字段序与 scrcpy {@code ControlMessageReader.parseInjectTouchEvent}
     * （action(1)+pointerId(8)+Position(x4,y4,w2,h2)+pressure(2)+actionButton(4)+buttons(4)）逐字段一致。
     * buttons=0 → server 按手指工具类型注入；pressure 0xFFFF=按下/移动，0=抬起。
     */
    public static byte[] injectTouch(int action, long pointerId, int x, int y,
                                     int screenW, int screenH, int pressure) {
        return ByteBuffer.allocate(32)
                .put(TYPE_INJECT_TOUCH)
                .put((byte) action)                 // 1 字节 masked 值，见 ACTION_POINTER_DOWN 注释
                .putLong(pointerId)
                .putInt(x).putInt(y)
                .putShort((short) screenW).putShort((short) screenH)
                .putShort((short) pressure)
                .putInt(0).putInt(0)                // actionButton / buttons
                .array();
    }

    /**
     * 视频帧头 12B 大端：[pts&flags(8)][payloadSize(4)]。
     * 与 scrcpy {@code Streamer.writeFrameMeta}（putLong(ptsAndFlags) 后 putInt(packetSize)）一致；
     * config 包 ptsAndFlags = PACKET_FLAG_CONFIG（无 pts）。
     */
    public static byte[] frameHeader(long ptsAndFlags, int payloadSize) {
        return ByteBuffer.allocate(12)
                .putLong(ptsAndFlags)
                .putInt(payloadSize)
                .array();
    }
}
