package com.genymobile.scrcpy;

public final class DeviceMessage {

    public static final int TYPE_CLIPBOARD = 0;
    public static final int TYPE_ACK_CLIPBOARD = 1;
    public static final int TYPE_UHID_OUTPUT = 2;

    private int type;
    private String text;
    private long sequence;
    private int id;
    private byte[] data;

    private DeviceMessage() {
    }

    public static DeviceMessage createClipboard(String text) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_CLIPBOARD;
        event.text = text;
        return event;
    }

    public static DeviceMessage createAckClipboard(long sequence) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_ACK_CLIPBOARD;
        event.sequence = sequence;
        return event;
    }

    public static DeviceMessage createUhidOutput(int id, byte[] data) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_UHID_OUTPUT;
        event.id = id;
        event.data = data;
        return event;
    }

    // ── doc/13 补丁 3：0xF2 息屏结果上报（server→client，wire 格式 [0xF2][result]）──
    public static final int TYPE_SCREEN_STATE = 0xF2;
    // result 常量值与 common 模块 Protocol.SCREEN_* 保持一致
    public static final int SCREEN_OFF_OK = 0, SCREEN_ON_OK = 1, SCREEN_OFF_FAIL = 2;

    public static DeviceMessage createScreenState(int result) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_SCREEN_STATE;
        event.id = result; // 复用 id 字段承载 1 字节 result
        return event;
    }

    // ── 【4A-4】0xF1 麦克风联动（server→client，wire 格式 [0xF1][state 1B]；Q-J 带内直通）──
    // state 常量值与 common 模块 Protocol.MIC_ACTIVE/MIC_RELEASED 保持一致
    public static final int TYPE_MIC_STATE = 0xF1;
    public static final int MIC_ACTIVE = 1, MIC_RELEASED = 0;

    public static DeviceMessage createMicState(int state) {
        DeviceMessage event = new DeviceMessage();
        event.type = TYPE_MIC_STATE;
        event.id = state; // 复用 id 字段承载 1 字节 state
        return event;
    }

    public int getId() {
        return id;
    }

    public int getType() {
        return type;
    }

    public String getText() {
        return text;
    }

    public long getSequence() {
        return sequence;
    }

    public byte[] getData() {
        return data;
    }
}
