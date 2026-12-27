package com.zhenan.lifelogphone;

import org.json.JSONObject;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;

/**
 * 一次只接收一个分块文件。应用私有缓存最多留一段待续传的录音，定位只使用内存。
 * 仅在长度、摘要、正式文件全部确认后回复 saved。未完成的录音不会出现在录音库。
 */
final class BtTransfer {
    static final int CHUNK = 48 * 1024, LIMIT = 24 * 1024 * 1024;
    private final LocalServer server;
    private final File folder;
    private String name, expected;
    private int total, next;
    private File staged;
    private byte[] location;

    BtTransfer(File cache, LocalServer server) {
        this.server = server;
        folder = new File(cache, "watch-transfer");
    }
    private static JSONObject result(boolean ok) throws Exception {
        return new JSONObject().put("t", "res").put("ok", ok);
    }

    JSONObject begin(JSONObject h) throws Exception {
        stop();
        name = h.optString("name", "");
        expected = h.optString("sha", "");
        long size = h.optLong("total", 0);
        boolean loc = "loc.jsonl".equals(name);
        if (size <= 0 || size > (loc ? 5 * 1024 * 1024 : LIMIT) ||
                !server.btNameAllowed(name) || !expected.matches("[0-9a-f]{64}")) {
            return result(false);
        }
        total = (int)size;
        if (loc) {
            location = new byte[total];
        } else {
            if (!folder.isDirectory() && !folder.mkdirs()) return result(false);
            staged = new File(folder, expected + ".part");
            File[] files = folder.listFiles();
            if (files != null) for (File f : files) {
                if (!f.equals(staged) && f.getName().matches("[0-9a-f]{64}[.]part")) f.delete();
            }
            long len = staged.length();
            if (len >= total) {
                if (!staged.delete()) return result(false);
                len = 0;
            }
            next = (int)len;
            server.progress((int)(next * 100L / total));
        }
        return result(true).put("next", next);
    }

    JSONObject chunk(JSONObject h, InputStream in) throws Exception {
        long n = h.optLong("size", -1);
        if (n < 1 || n > CHUNK || h.optLong("offset", -1) != next || n > total - next
                || (staged == null && location == null)) throw new IOException("bad chunk");
        int length = (int)n;
        DataInputStream stream = new DataInputStream(in);
        if (location != null) {
            stream.readFully(location, next, length);
        } else {
            byte[] data = new byte[length];
            stream.readFully(data);
            if (staged.length() != next) throw new IOException("staged length changed");
            try (FileOutputStream f = new FileOutputStream(staged, true)) { f.write(data); }
        }
        next += length;
        if (next < total) {
            if (staged != null) server.progress((int)(next * 100L / total));
            return result(true).put("next", next);
        }
        byte[] data = location;
        if (data == null) {
            if (staged.length() != total) throw new IOException("incomplete");
            data = new byte[total];
            try (DataInputStream file = new DataInputStream(new FileInputStream(staged))) { file.readFully(data); }
        }
        StringBuilder digest = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) {
            digest.append(Integer.toHexString((b & 255) | 256).substring(1));
        }
        boolean matches = expected.contentEquals(digest);
        if (!matches) server.transferError("传输校验未通过，手表将自动重试。");
        boolean ok = matches && server.ingestBtFile(name, data);
        if (staged != null) staged.delete();
        JSONObject ack = result(ok).put("next", next).put("saved", ok);
        stop();
        return ack;
    }
    void stop() {
        location = null;
        staged = null;
        total = next = 0;
        server.progress(-1);
    }
}
