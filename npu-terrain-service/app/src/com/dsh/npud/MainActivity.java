package com.dsh.npud;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Starts the foreground NPU service, requests one heightmap over the same localhost
 * protocol the Minecraft mod uses, and renders the result.
 */
public final class MainActivity extends Activity {
    private static final String TAG = "NPUD";
    private static final int SZ = 64;
    private static final int DISP = 512;
    private static final int PORT = NpuTerrainService.PORT;
    private static final byte[] MAGIC = {'N', 'P', 'D', '4'};
    private static final int COND_CHANNELS = 15;
    private static final int COND_BYTES = 6;

    private TextView status;
    private TextView monitor;
    private CheckBox hwSwitch;
    private ImageView preview;
    private final StringBuilder text = new StringBuilder();
    private volatile boolean monitorRunning = true;
    private Thread monitorThread;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(24, 36, 24, 24);

        status = new TextView(this);
        status.setTextSize(13);
        status.setText("打开应用即启动 NPU 地形服务，端口 127.0.0.1:" + PORT
                + "。保持通知存活，然后在 FCL 的 Outlands 实例里使用模组。");
        box.addView(status);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button start = new Button(this);
        start.setText("启动服务");
        start.setOnClickListener(v -> startService());
        Button stop = new Button(this);
        stop.setText("停止服务");
        stop.setOnClickListener(v -> stopService(new Intent(this, NpuTerrainService.class)));
        row.addView(start);
        row.addView(stop);
        box.addView(row);

        hwSwitch = new CheckBox(this);
        hwSwitch.setText("读取系统 NPU 频率/活跃（可选，需要 root）");
        hwSwitch.setChecked(NpuTerrainService.monitorHardware);
        hwSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (NpuTerrainService.monitorHardware != isChecked) {
                NpuTerrainService.monitorHardware = isChecked;
                if (isChecked) NpuTerrainService.rootFirstAttempt = true;
            }
        });
        box.addView(hwSwitch);

        monitor = new TextView(this);
        monitor.setTextSize(12);
        monitor.setTypeface(Typeface.MONOSPACE);
        monitor.setBackgroundColor(0xFFEEEEEE);
        monitor.setPadding(16, 12, 16, 12);
        monitor.setText("NPU 监控（1 秒刷新）\nNPU 硬件: 等待 root 授权...\n本服务: 等待数据");
        box.addView(monitor);

        preview = new ImageView(this);
        preview.setAdjustViewBounds(true);
        box.addView(preview);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        setContentView(sv);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        startService();
        Thread t = new Thread(this::selfTest, "npud-selftest");
        t.start();
        monitorThread = new Thread(this::monitorLoop, "npud-monitor");
        monitorThread.start();
    }

    private void monitorLoop() {
        while (monitorRunning) {
            final boolean want = NpuTerrainService.monitorHardware;
            if (hwSwitch.isChecked() != want) {
                runOnUiThread(() -> {
                    if (hwSwitch.isChecked() != want) hwSwitch.setChecked(want);
                });
            }
            final String shown = "NPU 监控（1 秒刷新）\n" + NpuTerrainService.statsText();
            runOnUiThread(() -> monitor.setText(shown));
            File dir = getExternalFilesDir(null);
            if (dir == null) dir = getFilesDir();
            try (FileOutputStream fos = new FileOutputStream(new File(dir, "monitor.log"))) {
                fos.write(shown.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                Log.w(TAG, "write monitor log: " + e);
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    @Override
    protected void onDestroy() {
        monitorRunning = false;
        if (monitorThread != null) monitorThread.interrupt();
        super.onDestroy();
    }

    private void startService() {
        Intent i = new Intent(this, NpuTerrainService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        append("已请求启动服务");
    }

    private void append(String line) {
        synchronized (text) {
            text.append(line).append('\n');
            runOnUiThread(() -> status.setText(text.toString()));
        }
        Log.i(TAG, line);
        File dir = getExternalFilesDir(null);
        if (dir == null) dir = getFilesDir();
        try (FileOutputStream fos = new FileOutputStream(new File(dir, "result.txt"))) {
            fos.write(text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "write result: " + e);
        }
    }

    private void selfTest() {
        Exception last = null;
        for (int attempt = 0; attempt < 60; attempt++) {
            try {
                long t0 = System.nanoTime();
                float[] h = request(42L, 16, selfTestConditions());
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                float mn = Float.MAX_VALUE, mx = -Float.MAX_VALUE;
                double sum = 0;
                for (float f : h) {
                    mn = Math.min(mn, f);
                    mx = Math.max(mx, f);
                    sum += f;
                }
                Bitmap bmp = renderTerrain(h);
                File dir = getExternalFilesDir(null);
                if (dir == null) dir = getFilesDir();
                try (FileOutputStream fos = new FileOutputStream(new File(dir, "terrain_preview.png"))) {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
                }
                append(String.format(Locale.US,
                        "self-test ok: seed=42 steps=16 64x64 roundTripMs=%d range=[%.3f, %.3f] mean=%.3f",
                        ms, mn, mx, sum / h.length));
                append("preview saved: terrain_preview.png");
                runOnUiThread(() -> preview.setImageBitmap(bmp));
                return;
            } catch (Exception e) {
                last = e;
                try { Thread.sleep(300); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        append("self-test failed: " + last);
    }

    private static byte[] selfTestConditions() {
        // 64x64 采样：左侧海洋、窄沙滩、右侧平原；6 字节压缩条件。
        int p = SZ * SZ;
        byte[] c = new byte[COND_BYTES * p];
        for (int z = 0; z < SZ; z++) {
            for (int x = 0; x < SZ; x++) {
                int i = z * SZ + x;
                int g = x < 16 ? 0 : (x < 22 ? 1 : 2);
                c[i] = (byte) g;
                c[p + i] = (byte) Math.round((g == 0 ? 0.25f : 0.4f) * 255f);
                c[2 * p + i] = (byte) Math.round((g == 0 ? 0.5f : 0.4f) * 255f);
                c[3 * p + i] = (byte) Math.round(((g == 0 ? -1f : 0.125f) + 1f) / 2f * 255f);
                c[4 * p + i] = (byte) Math.round((g == 0 ? 0.2f : 0.1f) / 0.5f * 255f);
                c[5 * p + i] = (byte) 255;
            }
        }
        return c;
    }

    private static float[] request(long seed, int steps, byte[] cond) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
            s.setSoTimeout(30000);
            ByteBuffer req = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            req.put(MAGIC);
            req.putInt(steps);
            req.putLong(seed);
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            out.write(req.array());
            out.write(cond);
            out.flush();
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            ByteBuffer head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            in.readFully(head.array());
            head.rewind();
            int rc = head.getInt();
            int len = head.getInt();
            if (rc != 0) {
                byte[] m = new byte[len];
                in.readFully(m);
                throw new IllegalStateException(new String(m, StandardCharsets.UTF_8));
            }
            if (len != SZ) throw new IllegalStateException("bad width " + len);
            byte[] raw = new byte[SZ * SZ * 4];
            in.readFully(raw);
            ByteBuffer fb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            float[] h = new float[SZ * SZ];
            for (int i = 0; i < h.length; i++) h[i] = fb.getFloat();
            return h;
        }
    }

    private static float[] bilinear(float[] lo, int n, int m) {
        float[] out = new float[m * m];
        for (int y = 0; y < m; y++) {
            float sy = (float) y * (n - 1) / (m - 1);
            int y0 = (int) sy, y1 = Math.min(n - 1, y0 + 1);
            float ty = sy - y0;
            for (int x = 0; x < m; x++) {
                float sx = (float) x * (n - 1) / (m - 1);
                int x0 = (int) sx, x1 = Math.min(n - 1, x0 + 1);
                float tx = sx - x0;
                out[y * m + x] = lo[y0 * n + x0] * (1 - tx) * (1 - ty) + lo[y0 * n + x1] * tx * (1 - ty)
                        + lo[y1 * n + x0] * (1 - tx) * ty + lo[y1 * n + x1] * tx * ty;
            }
        }
        return out;
    }

    private static Bitmap renderTerrain(float[] raw) {
        float[] h = bilinear(raw, SZ, DISP);
        float[] stops = {0f, 0.18f, 0.32f, 0.55f, 0.75f, 0.9f, 1f};
        int[][] cols = {{30, 80, 130}, {60, 120, 150}, {70, 140, 80}, {110, 140, 70},
                {140, 110, 70}, {170, 160, 150}, {245, 250, 255}};
        int[] px = new int[DISP * DISP];
        float lx = -0.5299f, ly = 0.5299f, lz = 0.6622f;
        for (int y = 0; y < DISP; y++) {
            int ym = Math.max(0, y - 1), yp = Math.min(DISP - 1, y + 1);
            for (int x = 0; x < DISP; x++) {
                int xm = Math.max(0, x - 1), xp = Math.min(DISP - 1, x + 1);
                int idx = y * DISP + x;
                float hh = Math.max(0f, Math.min(1f, (h[idx] + 1f) * 0.5f));
                int seg = 0;
                while (seg < stops.length - 2 && hh > stops[seg + 1]) seg++;
                float t = (hh - stops[seg]) / (stops[seg + 1] - stops[seg]);
                float r = cols[seg][0] + (cols[seg + 1][0] - cols[seg][0]) * t;
                float g = cols[seg][1] + (cols[seg + 1][1] - cols[seg][1]) * t;
                float bl = cols[seg][2] + (cols[seg + 1][2] - cols[seg][2]) * t;
                float gx = (h[y * DISP + xp] - h[y * DISP + xm]) * 3f;
                float gy = (h[yp * DISP + x] - h[ym * DISP + x]) * 3f;
                float nx = -gx, ny = -gy;
                float inv = 1f / (float) Math.sqrt(nx * nx + ny * ny + 1f);
                float dot = (nx * lx + ny * ly + lz) * inv;
                float shade = 0.45f + 0.75f * Math.max(0f, Math.min(1f, dot));
                int rr = Math.max(0, Math.min(255, (int) (r * shade)));
                int gg = Math.max(0, Math.min(255, (int) (g * shade)));
                int bb = Math.max(0, Math.min(255, (int) (bl * shade)));
                px[idx] = 0xFF000000 | (rr << 16) | (gg << 8) | bb;
            }
        }
        return Bitmap.createBitmap(px, DISP, DISP, Bitmap.Config.ARGB_8888);
    }
}
