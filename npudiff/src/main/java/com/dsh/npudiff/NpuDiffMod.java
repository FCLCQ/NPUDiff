package com.dsh.npudiff;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod(modid = NpuDiffMod.MODID, name = "NPU Diffusion", version = "0.1.0",
        acceptedMinecraftVersions = "[1.12.2]")
public final class NpuDiffMod {
    public static final String MODID = "npudiff";
    public static final Logger LOG = LogManager.getLogger(MODID);

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        NpuWorldType.register();
        LOG.info("world type '{}' registered", NpuWorldType.NAME);
        if (FMLCommonHandler.instance().getEffectiveSide().isClient()) {
            MinecraftForge.EVENT_BUS.register(new NpuF3Handler());
            LOG.info("F3 NPU monitor registered");
        }
    }

    @Mod.EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new NpuCommand());
        LOG.info("command /npudiff test registered");
    }
}
