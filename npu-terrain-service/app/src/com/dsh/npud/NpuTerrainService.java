package com.dsh.npud;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.system.Os;
import android.os.IBinder;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 给 FCL 中的 Minecraft 模组使用的本机桥接服务。
 * QNN 会话由原生 worker 持有，一次连接只请求一张 64x64 高度图。
 */
public final class NpuTerrainService extends Service {
    static final String ACTION_STOP = "com.dsh.npud.STOP";
    static final int PORT = 18473;
    static final int SZ = 64;
    static final int COND_CHANNELS = 15;
    static final int COND_BYTES = 6;
    private static final String TAG = "NPUD";
    private static final String CHANNEL = "npud";
    private static final byte[] MAGIC = {'N', 'P', 'D', '4'};
    private static final byte[] STATS_MAGIC = {'N', 'P', 'S', '1'};

    // 给应用内 NPU 监控读取的推理统计，跨 Activity 与 Service 同进程共享。
    static final AtomicLong requestCount = new AtomicLong();
    static final AtomicLong totalComputeMs = new AtomicLong();
    static final AtomicLong lastComputeMs = new AtomicLong();
    static final AtomicLong lastRequestWallMs = new AtomicLong();

    // 默认走无 root 路径；monitorHardware 只是可选增强，只有 F3/应用内监控打开时才会触发读取。
    static volatile boolean monitorHardware = false;
    static volatile boolean rootFirstAttempt = true;
    static volatile String npuBackend = "HTP";
    static volatile long serviceStartWallMs = System.currentTimeMillis();
    private static final ArrayDeque<long[]> recentRequests = new ArrayDeque<>();
    private static final NpuMonitor.Sampler sampler = new NpuMonitor.Sampler();

    private volatile boolean running;
    private volatile ServerSocket serverSocket;
    private Thread serverThread;

    @Override
    public void onCreate() {
        super.onCreate();
        serviceStartWallMs = System.currentTimeMillis();
        requestCount.set(0);
        totalComputeMs.set(0);
        lastComputeMs.set(0);
        lastRequestWallMs.set(0);
        synchronized (recentRequests) {
            recentRequests.clear();
        }
        NotificationChannel ch = new NotificationChannel(CHANNEL, "NPU 地形服务",
                NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(1, notification("正在初始化 NPU 会话"));
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (serverThread == null) {
            serverThread = new Thread(this::serve, "npud-server");
            serverThread.start();
        }
        return START_STICKY;
    }

    /**
     * 生成监控文本。默认只读本服务可无 root 获取的数据；monitorHardware 开启时
     * 才额外用 su 读一次 sysmon，而且只有 F3 或应用内监控在轮询时才调用这里。
     */
    static synchronized String statsText() {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        sb.append("NPU: ").append(npuModelLabel());
        String cs = cdspState();
        if (!"未知".equals(cs)) sb.append(" | CDSP ").append(cs);
        if (monitorHardware) {
            try {
                String raw = NpuMonitor.readSysmon(rootFirstAttempt ? 4000 : 2000);
                NpuMonitor.Snapshot snap = NpuMonitor.parse(raw);
                if (snap == null) throw new IllegalStateException("sysmon 输出格式无法识别");
                sampler.update(snap, now);
                rootFirstAttempt = false;
                sb.append('\n').append(String.format(Locale.US, "NPU 硬件: %s GHz | 活跃 %.1f%%",
                        NpuMonitor.formatGhz(snap.clockKHz), sampler.duty));
            } catch (Exception e) {
                monitorHardware = false;
                rootFirstAttempt = true;
                sb.append("\nNPU 硬件: 不可用（").append(String.valueOf(e.getMessage())).append("）");
            }
        }
        long req = requestCount.get();
        long last = lastComputeMs.get();
        long total = totalComputeMs.get();
        String avg = req > 0 ? String.format(Locale.US, "%.1f", (double) total / req) : "-";
        String lastStr = req > 0 ? String.valueOf(last) : "-";
        long sum = 0;
        synchronized (recentRequests) {
            while (!recentRequests.isEmpty() && now - recentRequests.peekFirst()[0] > 10000L) {
                recentRequests.removeFirst();
            }
            for (long[] r : recentRequests) sum += r[1];
        }
        long window = Math.min(10000L, Math.max(1000L, now - serviceStartWallMs));
        double usage = 100.0 * (double) sum / (double) window;
        sb.append('\n').append(String.format(Locale.US,
                "NPU: 本服务占用 %.1f%% (10s) | 请求 %d | 最近 %s ms | 平均 %s ms",
                usage, req, lastStr, avg));
        return sb.toString();
    }

    static void recordRequest(long ms) {
        long now = System.currentTimeMillis();
        synchronized (recentRequests) {
            recentRequests.addLast(new long[]{now, ms});
        }
    }

    private static String cdspState() {
        File base = new File("/sys/class/remoteproc");
        File[] list = base.listFiles();
        if (list != null) {
            for (File d : list) {
                try {
                    String name = readSmall(new File(d, "name"));
                    if (name.contains("cdsp")) {
                        String state = readSmall(new File(d, "state"));
                        if ("running".equals(state)) return "运行中";
                        if ("offline".equals(state)) return "未运行";
                        return state.isEmpty() ? "未知" : state;
                    }
                } catch (IOException ignored) {
                }
            }
        }
        return "未知";
    }

    private static String readSmall(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[64];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8).trim() : "";
        }
    }

    /** NPU 的品牌、SoC 型号与 QNN 报告的 HTP 架构，例如 Qualcomm Hexagon NPU (SM8650, HTP v75)。 */
    private static String npuModelLabel() {
        String soc = null;
        if (Build.VERSION.SDK_INT >= 31) soc = Build.SOC_MODEL;
        if (soc == null || soc.trim().isEmpty()) soc = Build.HARDWARE;
        if (soc == null) soc = "";
        String arch = npuBackend == null ? "HTP" : npuBackend;
        String archLabel = arch.toLowerCase(Locale.US).startsWith("htp-")
                ? "HTP " + arch.substring(4) : arch.toUpperCase(Locale.US);
        StringBuilder sb = new StringBuilder("Qualcomm Hexagon NPU");
        if (!soc.trim().isEmpty() || !archLabel.isEmpty()) {
            sb.append(" (");
            if (!soc.trim().isEmpty()) sb.append(soc.trim());
            if (!soc.trim().isEmpty() && !archLabel.isEmpty()) sb.append(", ");
            if (!archLabel.isEmpty()) sb.append(archLabel);
            sb.append(')');
        }
        return sb.toString();
    }

    private void serve() {
        File logFile = logFile();
        try {
            File model = new File(getFilesDir(), "diff_terrain.onnx");
            try (InputStream in = getAssets().open("diff_terrain.onnx");
                 OutputStream out = new FileOutputStream(model)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            // 非 SM8650 设备可在应用 files 目录放 htp_arch 文件（如 73），
            // NativeDiffusion 初始化前写入环境变量；默认仍是 75。
            try {
                File archFile = new File(getFilesDir(), "htp_arch");
                if (archFile.isFile()) {
                    String arch = readSmall(archFile).trim();
                    if (!arch.isEmpty()) {
                        Os.setenv("NPUD_HTP_ARCH", arch, false);
                        log(logFile, "htp_arch override=" + arch);
                    }
                }
            } catch (Throwable t) {
                log(logFile, "htp_arch config " + t);
            }
            String info = NativeDiffusion.init(getApplicationInfo().nativeLibraryDir,
                    model.getAbsolutePath());
            log(logFile, "init " + info);
            Matcher bm = Pattern.compile("backend=([A-Za-z0-9_.-]+)").matcher(info);
            if (bm.find()) npuBackend = bm.group(1);
            if (info.startsWith("ERR")) {
                notify("初始化失败: " + info);
                return;
            }
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 8);
            serverSocket = ss;
            running = true;
            notify("运行中 127.0.0.1:" + PORT);
            log(logFile, "listening 127.0.0.1:" + PORT);
            while (running) {
                Socket socket;
                try {
                    socket = ss.accept();
                } catch (IOException e) {
                    if (!running) break;
                    log(logFile, "accept " + e);
                    continue;
                }
                try {
                    handle(socket, logFile);
                } catch (Throwable t) {
                    log(logFile, "handle " + t);
                } finally {
                    try {
                        socket.close();
                    } catch (IOException e) {
                        Log.w(TAG, "close socket: " + e);
                    }
                }
            }
        } catch (Throwable t) {
            log(logFile, "server fail " + t);
            notify("启动失败: " + t);
        }
    }

    private void handle(Socket socket, File logFile) throws IOException {
        socket.setSoTimeout(30000);
        DataInputStream in = new DataInputStream(socket.getInputStream());
        byte[] magic = new byte[4];
        in.readFully(magic);
        if (magic[0] == STATS_MAGIC[0] && magic[1] == STATS_MAGIC[1]
                && magic[2] == STATS_MAGIC[2] && magic[3] == STATS_MAGIC[3]) {
            in.readFully(new byte[12]);
            sendText(socket, statsText());
            return;
        }
        if (magic[0] != MAGIC[0] || magic[1] != MAGIC[1] || magic[2] != MAGIC[2] || magic[3] != MAGIC[3]) {
            sendError(socket, "bad magic");
            return;
        }
        byte[] body = new byte[12];
        in.readFully(body);
        ByteBuffer bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        int steps = bb.getInt();
        long seed = bb.getLong();
        steps = Math.max(4, Math.min(128, steps));
        int p = SZ * SZ;
        byte[] packed = new byte[COND_BYTES * p];
        in.readFully(packed);
        float[] cond = new float[COND_CHANNELS * p];
        for (int i = 0; i < p; i++) {
            int g = packed[i] & 0xff;
            if (g > 9) g = 2;
            cond[g * p + i] = 1f;
            cond[10 * p + i] = (packed[p + i] & 0xff) / 255f * 2f;
            cond[11 * p + i] = (packed[2 * p + i] & 0xff) / 255f;
            cond[12 * p + i] = (packed[3 * p + i] & 0xff) / 255f * 2f - 1f;
            cond[13 * p + i] = (packed[4 * p + i] & 0xff) / 255f * 0.5f;
            cond[14 * p + i] = (packed[5 * p + i] & 0xff) != 0 ? 1f : 0f;
        }
        long t0 = System.nanoTime();
        try {
            float[] x = NativeDiffusion.diffuse(seed, steps, cond);
            if (x == null || x.length != SZ * SZ) {
                sendError(socket, "bad heightmap length");
                return;
            }
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            requestCount.incrementAndGet();
            totalComputeMs.addAndGet(ms);
            lastComputeMs.set(ms);
            lastRequestWallMs.set(System.currentTimeMillis());
            recordRequest(ms);
            ByteBuffer rb = ByteBuffer.allocate(8 + x.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            rb.putInt(0);
            rb.putInt(SZ);
            for (float f : x) rb.putFloat(f);
            BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream());
            out.write(rb.array());
            out.flush();
            log(logFile, String.format(Locale.US, "request seed=%d steps=%d ms=%d ok", seed, steps, ms));
        } catch (Throwable t) {
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            log(logFile, String.format(Locale.US, "request seed=%d steps=%d ms=%d err=%s", seed, steps, ms, t));
            sendError(socket, String.valueOf(t));
        }
    }

    private static void sendText(Socket socket, String text) throws IOException {
        byte[] m = text.getBytes(StandardCharsets.UTF_8);
        ByteBuffer rb = ByteBuffer.allocate(8 + m.length).order(ByteOrder.LITTLE_ENDIAN);
        rb.putInt(0);
        rb.putInt(m.length);
        rb.put(m);
        OutputStream out = new BufferedOutputStream(socket.getOutputStream());
        out.write(rb.array());
        out.flush();
    }

    private static void sendError(Socket socket, String msg) {
        try {
            byte[] m = msg.getBytes(StandardCharsets.UTF_8);
            ByteBuffer rb = ByteBuffer.allocate(8 + m.length).order(ByteOrder.LITTLE_ENDIAN);
            rb.putInt(1);
            rb.putInt(m.length);
            rb.put(m);
            OutputStream out = socket.getOutputStream();
            out.write(rb.array());
            out.flush();
        } catch (IOException e) {
            Log.w(TAG, "send error response: " + e);
        }
    }

    private void notify(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(1, notification(text));
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("NPU 地形服务")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private File logFile() {
        File dir = getExternalFilesDir(null);
        if (dir == null) dir = getFilesDir();
        return new File(dir, "service.log");
    }

    private synchronized void log(File f, String line) {
        Log.i(TAG, line);
        SimpleDateFormat df = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        try (FileOutputStream fos = new FileOutputStream(f, true)) {
            fos.write((df.format(new Date()) + " " + line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "write service log: " + e);
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        ServerSocket ss = serverSocket;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException e) {
                Log.w(TAG, "close server socket: " + e);
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
