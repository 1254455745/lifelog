package com.zhenan.lifelog;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 手表 ↔ 手机 蓝牙 RFCOMM 的极简帧协议：
 *   4 字节大端长度 + UTF-8 JSON 头 + 可选二进制负载（上传录音/定位时使用）
 * 一次请求对应一次响应，同一连接可连续收发多帧。
 */
final class BtWire {
    static final UUID UUID_SPP = UUID.fromString("6f1a7c2e-3b8d-4f0a-9c5e-2d7b1a4c8e90");
    static final int MAX_HEADER = 1024 * 1024;

    private BtWire() { }

    static void writeHeader(OutputStream rawOut, JSONObject header) throws IOException {
        byte[] hb = header.toString().getBytes(StandardCharsets.UTF_8);
        DataOutputStream out = new DataOutputStream(rawOut);
        out.writeInt(hb.length);
        out.write(hb);
    }

    static void writeFrame(OutputStream rawOut, JSONObject header, byte[] payload) throws IOException {
        writeHeader(rawOut, header);
        if (payload != null && payload.length > 0) rawOut.write(payload);
        rawOut.flush();
    }

    static JSONObject readFrame(InputStream rawIn) throws IOException {
        DataInputStream in = new DataInputStream(rawIn);
        int len;
        try {
            len = in.readInt();
        } catch (EOFException e) {
            return null;
        }
        if (len <= 0 || len > MAX_HEADER) throw new IOException("bad frame length " + len);
        byte[] b = new byte[len];
        in.readFully(b);
        try {
            return new JSONObject(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IOException("bad json frame");
        }
    }

    static JSONObject request(InputStream in, OutputStream out, JSONObject header, byte[] payload) throws IOException {
        writeFrame(out, header, payload);
        return readFrame(in);
    }
}
