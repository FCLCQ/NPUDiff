import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.init.Bootstrap;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.GameType;
import net.minecraft.world.World;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.chunk.ChunkPrimer;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.gen.ChunkGeneratorOverworld;
import net.minecraft.world.storage.WorldInfo;
import sun.misc.Unsafe;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.lang.reflect.Field;

/**
 * 离屏调用原版 1.12.2 世界生成，不启动服务端、不写区块存档。
 * 生成 64x64 高度图（4 方块一像素）+ 10 类生物群系 one-hot 输入所需的类别字节。
 */
public final class OfflineVanillaGen {
    private static final int SIZE = 64;
    private static final int PIXEL_BLOCKS = 4;
    private static final int CELL_BLOCKS = 256;
    private static final int CHUNKS = 16;

    private static final class FakeWorld extends World {
        private WorldInfo info;
        private BiomeProvider biomeProvider;
        private long seed;
        private int seaLevel = 63;

        FakeWorld(WorldInfo info, BiomeProvider bp, long seed) {
            super(null, info, null, null, false);
        }

        @Override public WorldInfo getWorldInfo() { return info; }
        @Override public BiomeProvider getBiomeProvider() { return biomeProvider; }
        @Override public long getSeed() { return seed; }
        @Override public int getSeaLevel() { return seaLevel; }
        @Override public void setSeaLevel(int value) { seaLevel = value; }
        @Override public Biome getBiome(BlockPos pos) { return biomeProvider.getBiome(pos); }
        @Override public boolean isChunkLoaded(int x, int z, boolean allowEmpty) { return true; }
        @Override protected IChunkProvider createChunkProvider() { return null; }
        @Override public boolean setBlockState(BlockPos pos, IBlockState state, int flags) { return false; }
        @Override public boolean setBlockState(BlockPos pos, IBlockState state) { return false; }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static FakeWorld makeWorld(long seed) throws Exception {
        WorldSettings settings = new WorldSettings(seed, GameType.SURVIVAL, false, false, WorldType.DEFAULT);
        WorldInfo info = new WorldInfo(settings, "offline");
        BiomeProvider bp = new BiomeProvider(info);
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        Unsafe unsafe = (Unsafe) uf.get(null);
        FakeWorld world = (FakeWorld) unsafe.allocateInstance(FakeWorld.class);
        setField(world, "info", info);
        setField(world, "biomeProvider", bp);
        setField(world, "seed", seed);
        setField(world, "seaLevel", 63);
        return world;
    }

    private static int groupOf(int id) {
        switch (id) {
            case 0: case 7: case 10: case 11: case 24: return 0;
            case 16: case 25: case 26: return 1;
            case 1: case 129: return 2;
            case 4: case 18: case 27: case 28: case 29: case 132: case 151: case 152: case 153: return 3;
            case 5: case 12: case 13: case 19: case 30: case 31: case 32: case 33:
            case 133: case 140: case 154: case 155: case 156: case 157: return 4;
            case 2: case 17: case 35: case 36: case 130: case 158: case 159: return 5;
            case 21: case 22: case 23: case 149: case 150: return 6;
            case 160: case 161: return 4;
            case 162: return 8;
            case 163: case 164: return 5;
            case 37: case 38: case 39: case 165: case 166: case 167: case 168: case 169: return 7;
            case 3: case 20: case 34: case 131: return 8;
            case 6: case 134: return 9;
            default: return 2;
        }
    }

    private static int topGround(ChunkPrimer primer, int x, int z) {
        for (int y = 255; y >= 0; y--) {
            IBlockState state = primer.getBlockState(x, y, z);
            if (state.getBlock() != Blocks.AIR && state.getBlock() != Blocks.WATER
                    && state.getBlock() != Blocks.FLOWING_WATER) {
                return y;
            }
        }
        return 0;
    }

    private static void writeRules(String path) throws Exception {
        try (PrintWriter out = new PrintWriter(new FileWriter(path))) {
            out.println("id,name,temperature,rainfall,base_height,height_variation,can_rain,group");
            BlockPos pos = new BlockPos(0, 64, 0);
            for (int id = 0; id < 256; id++) {
                Biome b = Biome.getBiome(id);
                if (b == null) continue;
                if (Biome.getIdForBiome(b) != id) continue;
                out.printf(java.util.Locale.US, "%d,%s,%.3f,%.3f,%.3f,%.3f,%s,%d%n",
                        id, b.getBiomeName(), b.getTemperature(pos), b.getRainfall(),
                        b.getBaseHeight(), b.getHeightVariation(), b.canRain(), groupOf(id));
            }
        }
    }

    private static void writeCell(DataOutputStream out, ChunkGeneratorOverworld gen,
                                  BiomeProvider bp, int cellX, int cellZ) throws Exception {
        byte[] heights = new byte[SIZE * SIZE];
        int baseChunkX = cellX * CHUNKS;
        int baseChunkZ = cellZ * CHUNKS;
        for (int cz = 0; cz < CHUNKS; cz++) {
            for (int cx = 0; cx < CHUNKS; cx++) {
                ChunkPrimer primer = new ChunkPrimer();
                gen.setBlocksInChunk(baseChunkX + cx, baseChunkZ + cz, primer);
                for (int sz = 0; sz < 4; sz++) {
                    for (int sx = 0; sx < 4; sx++) {
                        int h = topGround(primer, sx * PIXEL_BLOCKS, sz * PIXEL_BLOCKS);
                        heights[(cz * 4 + sz) * SIZE + (cx * 4 + sx)] = (byte) Math.min(255, h);
                    }
                }
            }
        }
        // 群系层本身是 4 方块分辨率，cellX*64 对应 baseChunkX*4 的层坐标。
        Biome[] biomeArr = bp.getBiomesForGeneration(new Biome[SIZE * SIZE],
                cellX * (CELL_BLOCKS / 4), cellZ * (CELL_BLOCKS / 4), SIZE, SIZE);
        byte[] groups = new byte[SIZE * SIZE];
        byte[] ids = new byte[SIZE * SIZE];
        for (int i = 0; i < groups.length; i++) {
            int id = Biome.getIdForBiome(biomeArr[i]);
            ids[i] = (byte) id;
            groups[i] = (byte) groupOf(id);
        }
        out.write(heights);
        out.write(groups);
        out.write(ids);
    }

    public static void main(String[] args) throws Exception {
        long seed = 0;
        long seedStart = 0;
        int seedCount = 0;
        int cellsX = 1;
        int cellsZ = 1;
        int startX = 0;
        int startZ = 0;
        String outPath = "offline_data.bin";
        String rulesPath = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--seed": seed = Long.parseLong(args[++i]); break;
                case "--seedStart": seedStart = Long.parseLong(args[++i]); break;
                case "--seedCount": seedCount = Integer.parseInt(args[++i]); break;
                case "--cellsX": cellsX = Integer.parseInt(args[++i]); break;
                case "--cellsZ": cellsZ = Integer.parseInt(args[++i]); break;
                case "--startX": startX = Integer.parseInt(args[++i]); break;
                case "--startZ": startZ = Integer.parseInt(args[++i]); break;
                case "--out": outPath = args[++i]; break;
                case "--rules": rulesPath = args[++i]; break;
                default: throw new IllegalArgumentException("unknown arg " + args[i]);
            }
        }
        Bootstrap.register();
        if (rulesPath != null) writeRules(rulesPath);
        if (seedCount <= 0) seedCount = 1;
        long t0 = System.currentTimeMillis();
        int n = seedCount * cellsX * cellsZ;
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(outPath)))) {
            out.writeBytes("NPG2");
            out.writeInt(n);
            for (int si = 0; si < seedCount; si++) {
                long currentSeed = seedCount > 1 ? seedStart + si : seed;
                FakeWorld world = makeWorld(currentSeed);
                ChunkGeneratorOverworld gen = new ChunkGeneratorOverworld(world, currentSeed, false, "");
                BiomeProvider bp = world.getBiomeProvider();
                for (int cz = 0; cz < cellsZ; cz++) {
                    for (int cx = 0; cx < cellsX; cx++) {
                        writeCell(out, gen, bp, startX + cx, startZ + cz);
                        System.out.printf(java.util.Locale.US, "seed %d cell %d,%d done (%.1fs)%n",
                                currentSeed, startX + cx, startZ + cz,
                                (System.currentTimeMillis() - t0) / 1000.0);
                    }
                }
            }
        }
        System.out.printf(java.util.Locale.US, "wrote %d patches to %s in %.1fs%n",
                n, outPath, (System.currentTimeMillis() - t0) / 1000.0);
    }
}
