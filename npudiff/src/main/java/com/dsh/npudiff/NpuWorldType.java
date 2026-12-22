package com.dsh.npudiff;

import net.minecraft.world.World;
import net.minecraft.world.WorldType;
import net.minecraft.world.gen.IChunkGenerator;

/** 世界类型 npudiff：主世界区块交给 NPU 高度图生成器。 */
public final class NpuWorldType extends WorldType {
    public static final String NAME = "npudiff";

    public NpuWorldType() {
        super(NAME);
    }

    public static void register() {
        if (WorldType.byName(NAME) == null) {
            new NpuWorldType();
        }
    }

    @Override
    public IChunkGenerator getChunkGenerator(World world, String generatorOptions) {
        return new NpuChunkGenerator(world);
    }
}
