package com.dsh.npud;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 读取高通 sysmon 的 CDSP 统计。sysmon 在 debugfs 里，普通应用无法遍历，
 * 所以由应用内的 su 读取，失败时调用方退回只显示本服务的推理统计。
 */
final class NpuMonitor {
    private static final String CMD =
            "for d in /sys/kernel/debug /dev/ratq_hmi/jcmeyvqp; do " +
            "if [ -f \"$d/sysmon_subsystem_stats/master_cdsp_stats\" ]; then " +
            "cat \"$d/sysmon_subsystem_stats/master_cdsp_stats\"; exit 0; fi; done; " +
            "mp=$(grep ' debugfs ' /proc/mounts | head -n 1 | cut -d' ' -f2); " +
            "if [ -n \"$mp\" ] && [ -f \"$mp/sysmon_subsystem_stats/master_cdsp_stats\" ]; then " +
            "cat \"$mp/sysmon_subsystem_stats/master_cdsp_stats\"; exit 0; fi; " +
            "echo __NPUD_NOSYSMON__";

    private static final Pattern P_CLOCK = Pattern.compile("Core clock\\(KHz\\):\\s*(\\d+)");
    private static final Pattern P_CLIENTS = Pattern.compile("Num active clients:\\s*(\\d+)");
    private static final Pattern P_HMX = Pattern.compile("HMX utilization in percentage\\s*=\\s*(\\d+)");
    private static final Pattern P_HVX = Pattern.compile("HVX utilization in percentage\\s*=\\s*(\\d+)");
    private static final Pattern P_Q6 = Pattern.compile("Average Q6 load in KCPS\\s*=\\s*(\\d+)");
    private static final Pattern P_COLLAPSE = Pattern.compile("Power collapse time\\(sec\\)\\s*=\\s*(\\d+)");
    private static final Pattern P_ACTIVE = Pattern.compile(
            "Core Clock\\(KHz\\)\\s*:\\s*(\\d+)\\s+Active Time\\(sec\\)\\s*:\\s*(\\d+)");

    private NpuMonitor() {
    }

    static final class Snapshot {
        int clockKHz = -1;
        int clients;
        int hmx = -1;
        int hvx = -1;
        int q6 = -1;
        long collapseSec = -1;
        final Map<Integer, Long> active = new HashMap<>();
    }

    static Snapshot parse(String text) {
        if (text == null || !text.contains("sysMon stats")) return null;
        Snapshot s = new Snapshot();
        Matcher m = P_CLOCK.matcher(text);
        if (m.find()) s.clockKHz = Integer.parseInt(m.group(1));
        m = P_CLIENTS.matcher(text);
        while (m.find()) s.clients += Integer.parseInt(m.group(1));
        m = P_HMX.matcher(text);
        if (m.find()) s.hmx = Integer.parseInt(m.group(1));
        m = P_HVX.matcher(text);
        if (m.find()) s.hvx = Integer.parseInt(m.group(1));
        m = P_Q6.matcher(text);
        if (m.find()) s.q6 = Integer.parseInt(m.group(1));
        m = P_COLLAPSE.matcher(text);
        if (m.find()) s.collapseSec = Long.parseLong(m.group(1));
        m = P_ACTIVE.matcher(text);
        while (m.find()) {
            s.active.put(Integer.parseInt(m.group(1)), Long.parseLong(m.group(2)));
        }
        return s;
    }

    /**
     * su 读取一次 sysmon。首次会触发 root 授权弹窗；超时则关闭这次读取，
     * 下次由用户重新勾选监控开关再试。
     */
    static String readSysmon(int timeoutMs) throws IOException {
        final Process p;
        try {
            p = new ProcessBuilder("su", "-c", CMD).redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new IOException("su 不可用: " + e.getMessage());
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0) {
                    synchronized (buf) {
                        buf.write(b, 0, n);
                    }
                }
            } catch (IOException ignored) {
            }
        }, "npud-sysmon-read");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroy();
                throw new IOException("root 授权超时");
            }
            reader.join(800);
        } catch (InterruptedException e) {
            p.destroy();
            Thread.currentThread().interrupt();
            throw new IOException("读取被中断");
        }
        String out;
        synchronized (buf) {
            out = buf.toString(StandardCharsets.UTF_8.name());
        }
        if (out.contains("__NPUD_NOSYSMON__")) {
            throw new IOException("未找到 sysmon CDSP 统计");
        }
        if (p.exitValue() != 0) {
            String first = out.trim();
            int nl = first.indexOf('\n');
            if (nl > 0) first = first.substring(0, nl);
            if (first.isEmpty()) first = "su exit " + p.exitValue();
            throw new IOException(first.length() > 80 ? first.substring(0, 80) : first);
        }
        if (out.trim().isEmpty()) {
            throw new IOException("su 无输出");
        }
        return out;
    }

    /** 用相邻两次 sysmon 采样计算 CDSP 活跃占比，指数平滑，避免 1 秒粒度跳动。 */
    static final class Sampler {
        private Map<Integer, Long> prev;
        private long prevMs;
        double duty;
        double avgKHz;

        void update(Snapshot s, long nowMs) {
            if (prev != null) {
                double dt = (nowMs - prevMs) / 1000.0;
                if (dt >= 0.5 && dt <= 8.0) {
                    long delta = 0;
                    double weighted = 0;
                    for (Map.Entry<Integer, Long> e : s.active.entrySet()) {
                        long d = Math.max(0, e.getValue() - prev.getOrDefault(e.getKey(), 0L));
                        delta += d;
                        weighted += (double) d * e.getKey();
                    }
                    double inst = Math.min(100.0, 100.0 * delta / dt);
                    duty = 0.7 * duty + 0.3 * inst;
                    if (delta > 0) {
                        avgKHz = 0.7 * avgKHz + 0.3 * (weighted / delta);
                    } else if (s.clockKHz > 0) {
                        avgKHz = 0.7 * avgKHz + 0.3 * s.clockKHz;
                    }
                }
            }
            prev = new HashMap<>(s.active);
            prevMs = nowMs;
        }
    }

    static String formatGhz(int kHz) {
        if (kHz < 0) return "-";
        return String.format(java.util.Locale.US, "%.2f", kHz / 1000000.0);
    }
}
