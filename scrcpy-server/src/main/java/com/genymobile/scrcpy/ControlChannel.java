package com.genymobile.scrcpy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public final class ControlChannel {
    private final InputStream inputStream;
    private final OutputStream outputStream;

    private final ControlMessageReader reader = new ControlMessageReader();
    private final DeviceMessageWriter writer = new DeviceMessageWriter();

    // doc/13 补丁 1：构造改收流（LocalSocket 与 TCP Socket 统一走流抽象）
    public ControlChannel(InputStream inputStream, OutputStream outputStream) {
        this.inputStream = inputStream;
        this.outputStream = outputStream;
    }

    public ControlMessage recv() throws IOException {
        ControlMessage msg = reader.next();
        while (msg == null) {
            reader.readFrom(inputStream);
            msg = reader.next();
        }
        return msg;
    }

    public void send(DeviceMessage msg) throws IOException {
        writer.writeTo(msg, outputStream);
    }
}
