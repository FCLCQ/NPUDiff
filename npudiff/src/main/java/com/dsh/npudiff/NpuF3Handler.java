package com.dsh.npudiff;

import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * F3 调试界面右侧附加 NPU 监控。数据由伴生服务读取 sysmon，
 * 模组只做网络请求和显示，避免要求 Minecraft 进程获得 root。
 */
@SideOnly(Side.CLIENT)
public final class NpuF3Handler {
    private static final AtomicBoolean FETCHING = new AtomicBoolean(false);
    private static volatile String[] lines = {"NPU: 正在读取伴生服务..."};
    private static volatile long lastFetch;

    @SubscribeEvent
    public void onDebugText(RenderGameOverlayEvent.Text event) {
        // 只在 F3 打开时显示；避免没有 F3 时也在屏幕上常驻。
        if (!Minecraft.getMinecraft().gameSettings.showDebugInfo) return;
        long now = System.currentTimeMillis();
        if (now - lastFetch >= 1000L && FETCHING.compareAndSet(false, true)) {
            lastFetch = now;
            Thread t = new Thread(() -> {
                try {
                    lines = NpuClient.stats().split("\\r?\\n");
                } catch (Throwable e) {
                    lines = new String[]{"NPU: 服务未连接（先打开 NPU 地形服务）"};
                } finally {
                    FETCHING.set(false);
                }
            }, "npud-f3-stats");
            t.setDaemon(true);
            t.start();
        }
        // 放到 CPU/GPU 硬件信息块后面；先找左栏，再把两行按顺序插进去。
        List<String> left = event.getLeft();
        List<String> right = event.getRight();
        String[] current = lines;
        int insertAt = lastHardwareLine(left);
        List<String> target = left;
        if (insertAt < 0) {
            insertAt = lastHardwareLine(right);
            target = right;
        }
        if (insertAt >= 0) {
            int pos = insertAt + 1;
            target.add(pos++, "");
            for (String line : current) {
                if (line != null && !line.isEmpty()) target.add(pos++, line);
            }
        } else {
            // 找不到 GPU 行时退回右侧栏顶部，至少保证可见。
            for (int i = current.length - 1; i >= 0; i--) {
                String line = current[i];
                if (line != null && !line.isEmpty()) right.add(0, line);
            }
        }
    }

    private static int lastHardwareLine(List<String> list) {
        int last = -1;
        for (int i = 0; i < list.size(); i++) {
            String text = list.get(i);
            if (text == null) continue;
            if (text.contains("GPU") || text.contains("Adreno")) last = i;
        }
        return last;
    }
}
