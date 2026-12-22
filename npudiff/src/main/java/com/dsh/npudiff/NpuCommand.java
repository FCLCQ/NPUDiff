package com.dsh.npudiff;

import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.TextComponentString;

/** /npudiff test：检查本机 NPU 地形服务并输出一次请求的往返时间。 */
public final class NpuCommand extends CommandBase {
    @Override
    public String getName() {
        return "npudiff";
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "/npudiff test";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        if (args.length == 0 || !"test".equalsIgnoreCase(args[0])) {
            sender.sendMessage(new TextComponentString("§e用法: /npudiff test"));
            return;
        }
        long t0 = System.nanoTime();
        try {
            int p = NpuClient.SIZE * NpuClient.SIZE;
            float[] cond = new float[NpuClient.COND_CHANNELS * p];
            java.util.Arrays.fill(cond, 0, p, 0f);
            for (int i = 0; i < p; i++) {
                cond[2 * p + i] = 1f;      // 平原类别
                cond[10 * p + i] = 0.4f;   // temperature / 2
                cond[11 * p + i] = 0.4f;   // rainfall
                cond[12 * p + i] = 0.125f; // baseHeight
                cond[13 * p + i] = 0.1f;   // heightVariation / 0.5
                cond[14 * p + i] = 1f;     // canRain
            }
            float[] h = NpuClient.request(42L, 32, cond);
            long ms = (System.nanoTime() - t0) / 1000000L;
            float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
            for (float v : h) {
                min = Math.min(min, v);
                max = Math.max(max, v);
            }
            String msg = String.format("§a[npudiff] 服务正常: %d ms, 64x64, 范围 [%.3f, %.3f]",
                    ms, min, max);
            NpuDiffMod.LOG.info("service test ok: {} ms, range [{}, {}]", ms, min, max);
            sender.sendMessage(new TextComponentString(msg));
        } catch (Throwable t) {
            NpuDiffMod.LOG.error("service test failed", t);
            sender.sendMessage(new TextComponentString("§c[npudiff] 连接失败: " + t
                    + "。请先打开 NPU 地形服务应用并保持通知存活。"));
        }
    }
}
