package com.dsh.npudiff;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** 本机 NPU 地形服务的客户端。一次请求返回一张 64x64 高度图。 */
public final class NpuClient {
    public static final int PORT = 18473;
    public static final int SIZE = 64;
    private static final byte[] MAGIC = {'N', 'P', 'D', '3'};
    public static final int COND_CHANNELS = 15;
    private static final byte[] STATS_MAGIC = {'N', 'P', 'S', '1'};

    private NpuClient() {
    }

    public static synchronized float[] request(long seed, int steps, float[] cond) throws IOException {
        steps = Math.max(4, Math.min(128, steps));
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
            socket.setSoTimeout(30000);
            ByteBuffer req = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            req.put(MAGIC);
            req.putInt(steps);
            req.putLong(seed);
            if (cond == null || cond.length != COND_CHANNELS * SIZE * SIZE) {
                throw new IOException("bad condition length");
            }
            ByteBuffer cb = ByteBuffer.allocate(cond.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            cb.asFloatBuffer().put(cond);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            out.write(req.array());
            out.write(cb.array());
            out.flush();

            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            byte[] head = new byte[8];
            in.readFully(head);
            ByteBuffer hb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
            int rc = hb.getInt();
            int width = hb.getInt();
            if (rc != 0) {
                byte[] msg = new byte[Math.min(Math.max(width, 0), 65536)];
                in.readFully(msg);
                throw new IOException("服务返回错误: " + new String(msg, StandardCharsets.UTF_8));
            }
            if (width != SIZE) {
                throw new IOException("服务返回宽度 " + width + "，需要 " + SIZE);
            }
            byte[] raw = new byte[SIZE * SIZE * 4];
            in.readFully(raw);
            ByteBuffer fb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            float[] heights = new float[SIZE * SIZE];
            for (int i = 0; i < heights.length; i++) {
                heights[i] = fb.getFloat();
            }
            return heights;
        }
    }

    /** 读取伴生服务缓存的 NPU 监控文本，供 F3 的调试信息使用。 */
    public static synchronized String stats() throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
            socket.setSoTimeout(6000);
            ByteBuffer req = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            req.put(STATS_MAGIC);
            req.putInt(0);
            req.putLong(0L);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            out.write(req.array());
            out.flush();

            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            byte[] head = new byte[8];
            in.readFully(head);
            ByteBuffer hb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
            int rc = hb.getInt();
            int len = hb.getInt();
            if (len < 0 || len > 65536) {
                throw new IOException("服务返回长度 " + len);
            }
            byte[] msg = new byte[len];
            in.readFully(msg);
            String text = new String(msg, StandardCharsets.UTF_8);
            if (rc != 0) {
                throw new IOException("服务返回错误: " + text);
            }
            return text;
        }
    }
}
