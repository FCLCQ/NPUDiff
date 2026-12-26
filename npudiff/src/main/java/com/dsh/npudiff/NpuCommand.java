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
            byte[] cond = new byte[NpuClient.COND_BYTES * p];
            for (int i = 0; i < p; i++) {
                cond[i] = 2;                    // 平原类别
                cond[p + i] = (byte) 102;       // temperature / 2 = 0.4
                cond[2 * p + i] = (byte) 102;   // rainfall = 0.4
                cond[3 * p + i] = (byte) 143;   // (baseHeight + 1) / 2 = 0.5625
                cond[4 * p + i] = (byte) 26;    // heightVariation / 0.5 = 0.1
                cond[5 * p + i] = (byte) 255;   // canRain
            }
            float[] h = NpuClient.request(42L, 16, cond);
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
