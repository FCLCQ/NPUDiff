package com.dsh.npudiff;

import net.minecraft.block.BlockColored;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.EnumCreatureType;
import net.minecraft.init.Blocks;
import net.minecraft.item.EnumDyeColor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeDecorator;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkPrimer;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.gen.ChunkGeneratorOverworld;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraft.world.gen.MapGenCaves;
import net.minecraft.world.gen.MapGenRavine;
import net.minecraft.world.gen.structure.MapGenMineshaft;
import net.minecraft.world.gen.structure.MapGenScatteredFeature;
import net.minecraft.world.gen.structure.MapGenStronghold;
import net.minecraft.world.gen.structure.MapGenVillage;
import net.minecraft.world.gen.structure.StructureOceanMonument;
import net.minecraft.world.gen.structure.WoodlandMansion;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 以 NPU 高度图驱动的区块生成器。
 *
 * 一张 64x64 高度图覆盖 256x256 方块（4 方块一像素），像素之间做平滑双线性
 * 插值；高度映射到 41..103，海平面 63。请求同时附带 15 通道条件：10 类群系
 * one-hot，加上 temperature、rainfall、baseHeight、heightVariation、canRain。相邻高度图在 64 方块宽的边带内按权重
 * 混合，避免 256 方块网格处出现两套地形硬拼接的断层。地表按群系的
 * topBlock/fillerBlock 选择，海岸用沙，陡坡与高山用石头；除群系装饰外再补种
 * 橡树与高草。无法连接服务时使用本地备用高度，日志记录错误，并在游戏内聊天栏
 * 提示一次。
 */
public final class NpuChunkGenerator implements IChunkGenerator {
    private static final int PIXELS = NpuClient.SIZE;
    private static final int PIXEL_BLOCKS = 4;
    private static final int CELL_BLOCKS = PIXELS * PIXEL_BLOCKS;
    private static final int SEA_LEVEL = 63;
    // 归一化参数在 assets/npudiff/heightmap.properties，与训练端共用（见 HeightMap）。
    private static final int STEPS = 16;
    private static final int STONE_LIMIT = 86;
    private static final int TREE_LIMIT = 84;
    private static final int CLIFF_DELTA = 3;
    private static final long CACHE_TIME = 15000L;
    private static final int EDGE_BLEND = 64;
    private static final int SMOOTH_PASSES = 1;
    private static final int TREE_OAK = 0;
    private static final int TREE_BIRCH = 1;
    private static final int TREE_SPRUCE = 2;
    private static final int TREE_JUNGLE = 3;
    private static final int TREE_ACACIA = 4;
    private static final int TREE_DARK_OAK = 5;

    private final World world;
    private final long worldSeed;
    private final Map<Long, float[]> cache = new LinkedHashMap<Long, float[]>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, float[]> eldest) {
            return size() > 512;
        }
    };
    private final MapGenCaves caveGenerator = new MapGenCaves();
    private final MapGenRavine ravineGenerator = new MapGenRavine();
    private final MapGenMineshaft mineshaftGenerator = new MapGenMineshaft();
    private final MapGenVillage villageGenerator = new MapGenVillage();
    private final MapGenStronghold strongholdGenerator = new MapGenStronghold();
    private final MapGenScatteredFeature scatteredFeatureGenerator = new MapGenScatteredFeature();
    private final StructureOceanMonument oceanMonumentGenerator = new StructureOceanMonument();
    private final WoodlandMansion woodlandMansionGenerator;
    private long retryAfter;
    private long lastWarn;
    private long lastChat;

    public NpuChunkGenerator(World world) {
        this.world = world;
        this.worldSeed = world.getSeed();
        // WoodlandMansion 的构造器要求一个 ChunkGeneratorOverworld；只用它做府邸选址。
        this.woodlandMansionGenerator = new WoodlandMansion(
                new ChunkGeneratorOverworld(world, worldSeed, true, ""));
    }

    @Override
    public Chunk generateChunk(int chunkX, int chunkZ) {
        ChunkPrimer primer = new ChunkPrimer();
        int baseX = chunkX * 16;
        int baseZ = chunkZ * 16;
        Biome[] biomes = world.getBiomeProvider().getBiomes(new Biome[256], baseX, baseZ, 16, 16);
        fill(primer, baseX, baseZ, biomes);
        // 原版洞穴和峡谷只改当前 ChunkPrimer，不写相邻区块，不会触发级联加载。
        caveGenerator.generate(world, chunkX, chunkZ, primer);
        ravineGenerator.generate(world, chunkX, chunkZ, primer);
        boolean mountains = false;
        for (Biome b : biomes) {
            if (biomeGroup(Biome.getIdForBiome(b)) == 8) {
                mountains = true;
                break;
            }
        }
        Random oreRand = new Random(mix64(worldSeed ^ ((long) chunkX * 341873128712L)
                ^ ((long) chunkZ * 132897987541L) ^ 0x5DEECE66DL));
        placeOres(primer, baseX, baseZ, mountains, oreRand);
        // 原版结构生成器先在 primer 阶段建立本区块的 structureMap。
        mineshaftGenerator.generate(world, chunkX, chunkZ, primer);
        villageGenerator.generate(world, chunkX, chunkZ, primer);
        strongholdGenerator.generate(world, chunkX, chunkZ, primer);
        scatteredFeatureGenerator.generate(world, chunkX, chunkZ, primer);
        oceanMonumentGenerator.generate(world, chunkX, chunkZ, primer);
        woodlandMansionGenerator.generate(world, chunkX, chunkZ, primer);

        Chunk chunk = new Chunk(world, primer, chunkX, chunkZ);
        byte[] ids = new byte[256];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = (byte) Biome.getIdForBiome(biomes[i]);
        }
        chunk.setBiomeArray(ids);
        chunk.generateSkylightMap();
        return chunk;
    }

    private void fill(ChunkPrimer primer, int baseX, int baseZ, Biome[] biomes) {
        IBlockState bedrock = Blocks.BEDROCK.getDefaultState();
        IBlockState stone = Blocks.STONE.getDefaultState();
        IBlockState dirt = Blocks.DIRT.getDefaultState();
        IBlockState grass = Blocks.GRASS.getDefaultState();
        IBlockState sand = Blocks.SAND.getDefaultState();
        IBlockState gravel = Blocks.GRAVEL.getDefaultState();
        IBlockState water = Blocks.WATER.getDefaultState();
        BlockPos reference = new BlockPos(0, 64, 0);

        int[] tops = new int[18 * 18];
        for (int z = -1; z <= 16; z++) {
            for (int x = -1; x <= 16; x++) {
                tops[(z + 1) * 18 + (x + 1)] = heightAtWorld(baseX + x, baseZ + z);
            }
        }

        for (int lx = 0; lx < 16; lx++) {
            for (int lz = 0; lz < 16; lz++) {
                int bx = baseX + lx;
                int bz = baseZ + lz;
                int top = tops[(lz + 1) * 18 + (lx + 1)];
                int delta = 0;
                delta = Math.max(delta, Math.abs(top - tops[(lz + 1) * 18 + lx]));
                delta = Math.max(delta, Math.abs(top - tops[(lz + 1) * 18 + (lx + 2)]));
                delta = Math.max(delta, Math.abs(top - tops[lz * 18 + (lx + 1)]));
                delta = Math.max(delta, Math.abs(top - tops[(lz + 2) * 18 + (lx + 1)]));

                Biome biome = biomes[lz * 16 + lx];
                int id = Biome.getIdForBiome(biome);
                int group = biomeGroup(id);
                float temp = biome.getTemperature(reference);
                boolean cold = temp < 0.15f;
                boolean wet = top < SEA_LEVEL;
                // 原版沙滩是独立群系；森林/平原海岸按自己的 topBlock/fillerBlock 走。
                boolean beach = group == 1;
                // 只有山地群系才按高度/陡坡露石头，其它群系保留原版顶块。
                boolean rock = group == 8 && (top >= STONE_LIMIT || delta >= CLIFF_DELTA);
                boolean mesa = group == 7;
                boolean desert = group == 5 && temp > 1.5f;
                boolean megaTaiga = id == 32 || id == 33 || id == 160 || id == 161
                        || biome.getBiomeName().contains("Mega") || biome.getBiomeName().contains("Redwood");

                IBlockState topState;
                IBlockState fillState;
                if (wet) {
                    topState = biome.topBlock == null ? sand : biome.topBlock;
                    fillState = biome.fillerBlock == null ? gravel : biome.fillerBlock;
                } else if (beach) {
                    topState = sand;
                    fillState = sand;
                } else if (rock) {
                    topState = stone;
                    fillState = stone;
                } else if (mesa) {
                    topState = Blocks.SAND.getStateFromMeta(1);
                    fillState = Blocks.HARDENED_CLAY.getDefaultState();
                } else if (id == 14) {
                    topState = Blocks.MYCELIUM.getDefaultState();
                    fillState = dirt;
                } else if (megaTaiga) {
                    // 原版 BiomeTaiga 的 genTerrainBlocks：MEGA/MEGA_SPRUCE 类型按深度噪声
                    // 整片切换草方块/灰化土/粗泥，不是逐格随机点。这里用 32 方块尺度的
                    // 平滑值噪声近似那条深度带。
                    float depth = surfaceNoise(bx, bz);
                    if (depth > 0.78f) {
                        topState = Blocks.DIRT.getStateFromMeta(1); // coarse dirt
                    } else if (depth > 0.45f) {
                        topState = Blocks.DIRT.getStateFromMeta(2); // podzol
                    } else {
                        topState = Blocks.GRASS.getDefaultState();
                    }
                    fillState = dirt;
                } else {
                    topState = biome.topBlock == null ? grass : biome.topBlock;
                    fillState = biome.fillerBlock == null ? dirt : biome.fillerBlock;
                }

                int surface = Math.max(top, SEA_LEVEL);
                for (int y = 0; y <= surface; y++) {
                    IBlockState state;
                    if (y == 0) {
                        state = bedrock;
                    } else if (y > top) {
                        state = (cold && y == SEA_LEVEL) ? Blocks.ICE.getDefaultState() : water;
                    } else if (y == top) {
                        state = topState;
                    } else if (mesa && y >= top - 12) {
                        state = mesaBand(bx, y, bz);
                    } else if ((beach || desert) && y >= top - 6 && y < top - 3) {
                        state = Blocks.SANDSTONE.getDefaultState();
                    } else if (y >= top - 3) {
                        state = fillState;
                    } else {
                        state = stoneVariant(bx, y, bz, group);
                    }
                    primer.setBlockState(lx, y, lz, state);
                }
                if (!wet && cold && top + 1 < 256) {
                    primer.setBlockState(lx, top + 1, lz, Blocks.SNOW_LAYER.getDefaultState());
                }
            }
        }
    }

    private static float unitNoise(int x, int z) {
        long h = mix64(((long) x << 32) ^ (z & 0xffffffffL));
        return ((h >>> 40) & 0xffffffL) / 16777216f;
    }

    private static float surfaceNoise(int bx, int bz) {
        final int scale = 32;
        int x0 = Math.floorDiv(bx, scale);
        int z0 = Math.floorDiv(bz, scale);
        float fx = (bx - x0 * scale) / (float) scale;
        float fz = (bz - z0 * scale) / (float) scale;
        fx = fx * fx * (3f - 2f * fx);
        fz = fz * fz * (3f - 2f * fz);
        float a = unitNoise(x0, z0) * (1f - fx) + unitNoise(x0 + 1, z0) * fx;
        float b = unitNoise(x0, z0 + 1) * (1f - fx) + unitNoise(x0 + 1, z0 + 1) * fx;
        return a * (1f - fz) + b * fz;
    }

    private static int hash(int x, int y, int z) {
        int h = x * 73856093 ^ y * 19349663 ^ z * 83492791;
        h ^= h >>> 13;
        h *= 0x5bd1e995;
        h ^= h >>> 15;
        return h;
    }

    private static IBlockState mesaBand(int bx, int y, int bz) {
        int h = hash(bx >> 3, y / 3, bz >> 3);
        if ((h & 1) == 0) {
            return Blocks.HARDENED_CLAY.getDefaultState();
        }
        int color = (h >>> 1) & 15;
        return Blocks.STAINED_HARDENED_CLAY.getDefaultState()
                .withProperty(BlockColored.COLOR, EnumDyeColor.byMetadata(color));
    }

    private static IBlockState stoneVariant(int bx, int y, int bz, int group) {
        int h = hash(bx >> 1, y >> 1, bz >> 1) & 0x7fffffff;
        int v = (h >>> 8) % 20;
        if (v < 2) return Blocks.STONE.getStateFromMeta(1);
        if (v < 4) return Blocks.STONE.getStateFromMeta(3);
        if (v < 6) return Blocks.STONE.getStateFromMeta(5);
        return Blocks.STONE.getDefaultState();
    }

    /**
     * 矿石放在洞穴/峡谷之后，用矿脉而不是逐格随机点。
     * 每个区块大致按原版量级：煤 12 条×14、铁 15×9、金 2×9、红石 8×8、
     * 钻石 1×8、青金石 1×7；绿宝石只在山地群系出现。矿脉中至少 3 个面接触
     * 空气的矿块会跳过，洞穴壁可以保留 1~2 面接触空气的矿块。
     */
    private static void placeOres(ChunkPrimer primer, int baseX, int baseZ, boolean mountains, Random rand) {
        int[][] specs = {
                {0, 12, 14, 0, 128, 0},   // coal
                {1, 15, 9, 0, 64, 0},     // iron
                {2, 2, 9, 0, 32, 0},      // gold
                {3, 8, 8, 0, 16, 0},      // redstone
                {4, 1, 8, 0, 16, 0},      // diamond
                {5, 1, 7, 0, 32, 0}       // lapis
        };
        for (int[] spec : specs) {
            IBlockState ore = oreState(spec[0]);
            for (int i = 0; i < spec[1]; i++) {
                int x = rand.nextInt(16);
                int z = rand.nextInt(16);
                int y = spec[3] + rand.nextInt(Math.max(1, spec[4] - spec[3]));
                placeVein(primer, rand, ore, x, y, z, spec[2], spec[3], spec[4]);
            }
        }
        if (mountains) {
            for (int i = 0; i < 3; i++) {
                int x = rand.nextInt(16);
                int z = rand.nextInt(16);
                int y = 4 + rand.nextInt(28);
                placeVein(primer, rand, Blocks.EMERALD_ORE.getDefaultState(), x, y, z, 1, 4, 32);
            }
        }
    }

    private static IBlockState oreState(int kind) {
        switch (kind) {
            case 0: return Blocks.COAL_ORE.getDefaultState();
            case 1: return Blocks.IRON_ORE.getDefaultState();
            case 2: return Blocks.GOLD_ORE.getDefaultState();
            case 3: return Blocks.REDSTONE_ORE.getDefaultState();
            case 4: return Blocks.DIAMOND_ORE.getDefaultState();
            case 5: return Blocks.LAPIS_ORE.getDefaultState();
            default: return Blocks.COAL_ORE.getDefaultState();
        }
    }

    private static void placeVein(ChunkPrimer primer, Random rand, IBlockState ore,
                                  int x, int y, int z, int size, int minY, int maxY) {
        int px = x, py = y, pz = z;
        for (int i = 0; i < size; i++) {
            if (px >= 0 && px < 16 && pz >= 0 && pz < 16 && py >= minY && py < maxY) {
                if (primer.getBlockState(px, py, pz).getBlock() == Blocks.STONE
                        && airFaces(primer, px, py, pz) < 3) {
                    primer.setBlockState(px, py, pz, ore);
                }
            }
            px += rand.nextInt(3) - 1;
            py += rand.nextInt(3) - 1;
            pz += rand.nextInt(3) - 1;
        }
    }

    private static int airFaces(ChunkPrimer primer, int x, int y, int z) {
        int n = 0;
        if (x > 0 && primer.getBlockState(x - 1, y, z).getBlock() == Blocks.AIR) n++;
        if (x < 15 && primer.getBlockState(x + 1, y, z).getBlock() == Blocks.AIR) n++;
        if (z > 0 && primer.getBlockState(x, y, z - 1).getBlock() == Blocks.AIR) n++;
        if (z < 15 && primer.getBlockState(x, y, z + 1).getBlock() == Blocks.AIR) n++;
        if (y > 0 && primer.getBlockState(x, y - 1, z).getBlock() == Blocks.AIR) n++;
        if (y < 255 && primer.getBlockState(x, y + 1, z).getBlock() == Blocks.AIR) n++;
        return n;
    }

    /**
     * 256 方块边界处的权重。0 表示在两个 cell 的接缝上，两侧各占一半；向 cell 内部
     * 64 方块线性过渡到 1，避免突然跳到另一张高度图。
     */
    private static float edgeWeight(int local) {
        if (local < EDGE_BLEND) {
            return 0.5f + 0.5f * local / (EDGE_BLEND - 1f);
        }
        if (local > CELL_BLOCKS - 1 - EDGE_BLEND) {
            return 0.5f + 0.5f * (CELL_BLOCKS - 1 - local) / (EDGE_BLEND - 1f);
        }
        return 1f;
    }

    private int heightAtWorld(int blockX, int blockZ) {
        int cellX = Math.floorDiv(blockX, CELL_BLOCKS);
        int cellZ = Math.floorDiv(blockZ, CELL_BLOCKS);
        int lx = blockX - cellX * CELL_BLOCKS;
        int lz = blockZ - cellZ * CELL_BLOCKS;
        float wx = edgeWeight(lx);
        float wz = edgeWeight(lz);
        int nx = wx < 1f ? cellX + (lx < EDGE_BLEND ? -1 : 1) : cellX;
        int nz = wz < 1f ? cellZ + (lz < EDGE_BLEND ? -1 : 1) : cellZ;
        float total = wx * wz * rawAtCell(cellX, cellZ, blockX, blockZ);
        if (nx != cellX) total += (1f - wx) * wz * rawAtCell(nx, cellZ, blockX, blockZ);
        if (nz != cellZ) total += wx * (1f - wz) * rawAtCell(cellX, nz, blockX, blockZ);
        if (nx != cellX && nz != cellZ) {
            total += (1f - wx) * (1f - wz) * rawAtCell(nx, nz, blockX, blockZ);
        }
        int y = Math.round(total);
        return Math.max(4, Math.min(240, y));
    }

    private float rawAtCell(int cellX, int cellZ, int blockX, int blockZ) {
        return rawHeight(heights(cellX, cellZ),
                blockX - cellX * CELL_BLOCKS, blockZ - cellZ * CELL_BLOCKS);
    }

    private float rawHeight(float[] heights, int blockX, int blockZ) {
        float u = blockX / (float) PIXEL_BLOCKS;
        float v = blockZ / (float) PIXEL_BLOCKS;
        int x0 = Math.min(PIXELS - 1, Math.max(0, (int) u));
        int z0 = Math.min(PIXELS - 1, Math.max(0, (int) v));
        int x1 = Math.min(PIXELS - 1, x0 + 1);
        int z1 = Math.min(PIXELS - 1, z0 + 1);
        float tx = Math.min(1f, Math.max(0f, u - x0));
        float tz = Math.min(1f, Math.max(0f, v - z0));
        tx = tx * tx * (3f - 2f * tx);
        tz = tz * tz * (3f - 2f * tz);
        float a = heights[z0 * PIXELS + x0] * (1 - tx) + heights[z0 * PIXELS + x1] * tx;
        float b = heights[z1 * PIXELS + x0] * (1 - tx) + heights[z1 * PIXELS + x1] * tx;
        float h = a * (1 - tz) + b * tz;
        // 服务端已经在采样图里完成 softknee 反解，这里拿到的是方块高度。
        return h;
    }

    private static float[] smooth(float[] src) {
        float[] a = src.clone();
        for (int pass = 0; pass < SMOOTH_PASSES; pass++) {
            float[] out = new float[PIXELS * PIXELS];
            for (int z = 0; z < PIXELS; z++) {
                for (int x = 0; x < PIXELS; x++) {
                    float sum = 0f;
                    float wsum = 0f;
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            int xx = Math.min(PIXELS - 1, Math.max(0, x + dx));
                            int zz = Math.min(PIXELS - 1, Math.max(0, z + dz));
                            float w = (dx == 0 ? 2f : 1f) * (dz == 0 ? 2f : 1f);
                            sum += a[zz * PIXELS + xx] * w;
                            wsum += w;
                        }
                    }
                    out[z * PIXELS + x] = sum / wsum;
                }
            }
            a = out;
        }
        return a;
    }

    private float[] heights(int cellX, int cellZ) {
        long key = ((long) cellX << 32) ^ (cellZ & 0xffffffffL);
        synchronized (cache) {
            float[] cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        long now = System.currentTimeMillis();
        float[] result = null;
        if (now >= retryAfter) {
            try {
                float[] raw = NpuClient.request(seedFor(cellX, cellZ), STEPS, conditionsFor(cellX, cellZ));
                // 训练目标本身已经平滑过（dataset64.norm_heights），再平滑一次会多糊一层。
                result = HeightMap.SMOOTH_OUTPUT > 0 ? smooth(raw) : raw;
            } catch (Throwable t) {
                retryAfter = now + CACHE_TIME;
                warn(t, now);
            }
        }
        if (result == null) {
            return fallback();
        }
        synchronized (cache) {
            cache.put(key, result);
        }
        return result;
    }

    /**
     * 15 通道条件，和训练数据一致：
     * 0..9 群系类别 one-hot；10 temperature/2；11 rainfall；12 baseHeight；
     * 13 heightVariation/0.5；14 canRain。温度取固定参考点，训练表也按同一点导出。
     */
    private byte[] conditionsFor(int cellX, int cellZ) {
        int p = PIXELS * PIXELS;
        byte[] out = new byte[NpuClient.COND_BYTES * p];
        // 4 方块分辨率的群系层，直接对应 64x64 像素。
        Biome[] biomes = world.getBiomeProvider().getBiomesForGeneration(
                new Biome[p], cellX * (CELL_BLOCKS / 4), cellZ * (CELL_BLOCKS / 4),
                PIXELS, PIXELS);
        BlockPos reference = new BlockPos(0, 64, 0);
        for (int i = 0; i < p; i++) {
            Biome biome = biomes[i];
            out[i] = (byte) biomeGroup(Biome.getIdForBiome(biome));
            out[p + i] = q01(biome.getTemperature(reference) / 2f);
            out[2 * p + i] = q01(biome.getRainfall());
            out[3 * p + i] = q01((biome.getBaseHeight() + 1f) / 2f);
            out[4 * p + i] = q01(biome.getHeightVariation() / 0.5f);
            out[5 * p + i] = (byte) (biome.canRain() ? 255 : 0);
        }
        return out;
    }

    private static byte q01(float v) {
        if (v <= 0f) return 0;
        if (v >= 1f) return (byte) 255;
        return (byte) Math.round(v * 255f);
    }

    private static int biomeGroup(int id) {
        switch (id) {
            case 0: case 7: case 10: case 11: case 24:
                return 0; // 海洋、河流
            case 16: case 25: case 26:
                return 1; // 沙滩
            case 1: case 129:
                return 2; // 平原
            case 4: case 18: case 27: case 28: case 29: case 132: case 151: case 152: case 153:
                return 3; // 森林
            case 5: case 12: case 13: case 19: case 30: case 31: case 32: case 33:
            case 133: case 140: case 154: case 155: case 156: case 157:
                return 4; // 针叶林、雪地
            case 2: case 17: case 35: case 36: case 130: case 158: case 159:
                return 5; // 沙漠、热带草原
            case 21: case 22: case 23: case 149: case 150:
                return 6; // 丛林
            case 160: case 161:
                return 4; // Mega Spruce Taiga / Redwood Taiga Hills M
            case 162:
                return 8; // Extreme Hills+ M
            case 163: case 164:
                return 5; // Savanna M / Savanna Plateau M
            case 37: case 38: case 39: case 165: case 166: case 167: case 168: case 169:
                return 7; // 恶地
            case 3: case 20: case 34: case 131:
                return 8; // 山地
            case 6: case 134:
                return 9; // 沼泽
            default:
                return 2; // 未覆盖/模组群系按平原处理
        }
    }

    private static long mix64(long z) {
        z ^= 0x2545F4914F6CDD1DL;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private long seedFor(int cellX, int cellZ) {
        return mix64(worldSeed ^ (0x9E3779B97F4A7C15L * cellX) ^ (0xC2B2AE3D27D4EB4FL * cellZ));
    }

    private float[] fallback() {
        float[] h = new float[PIXELS * PIXELS];
        for (int z = 0; z < PIXELS; z++) {
            for (int x = 0; x < PIXELS; x++) {
                h[z * PIXELS + x] = 0.05f * (float) Math.sin(x * 0.42 + z * 0.37);
            }
        }
        return h;
    }

    private void warn(Throwable t, long now) {
        if (now - lastWarn >= 60000L) {
            lastWarn = now;
            NpuDiffMod.LOG.error("无法连接 NPU 地形服务 127.0.0.1:" + NpuClient.PORT
                    + "，使用本地备用高度。请先打开手机上的 NPU 地形服务应用。", t);
        }
        if (now - lastChat >= 60000L) {
            lastChat = now;
            MinecraftServer server = world.getMinecraftServer();
            if (server != null) {
                server.addScheduledTask(() -> server.getPlayerList().sendMessage(
                        new TextComponentString("§c[npudiff] 无法连接 NPU 地形服务 127.0.0.1:"
                                + NpuClient.PORT + "，当前区块使用备用高度。请先启动 NPU 地形服务应用。")));
            }
        }
    }

    @Override
    public void populate(int x, int z) {
        // 结构与装饰解耦：不生成村庄等结构，但装饰不依赖“生成建筑”开关。
        Random rand = new Random(mix64(worldSeed ^ ((long) x * 341873128712L) ^ ((long) z * 132897987541L)));
        BlockPos center = new BlockPos(x * 16 + 8, 0, z * 16 + 8);
        Biome biome = world.getBiome(center);
        int group = biomeGroup(Biome.getIdForBiome(biome));

        float temp = biome.getTemperature(center);
        // 用原版结构生成器：村庄、神殿/女巫小屋/冰屋、废弃矿井、要塞、海底神殿、府邸。
        generateVanillaStructures(x, z, rand);
        BiomeDecorator dec = biome.decorator;
        int trees = dec != null ? dec.treesPerChunk : treeCount(biome, group, temp);
        for (int i = 0; i < trees; i++) {
            growTree(x, z, rand, biome, group, temp);
        }
        boolean grassy = biome.topBlock != null && biome.topBlock.getBlock() == Blocks.GRASS;
        if (grassy) {
            boolean ferns = group == 4 || group == 6 || (group == 3 && rand.nextInt(3) == 0);
            int tufts = dec != null ? dec.grassPerChunk : (biome.getRainfall() > 0.5f ? 8 : 4);
            for (int i = 0; i < tufts; i++) {
                growTuft(x, z, rand, ferns);
            }
            int flowers = dec != null ? dec.flowersPerChunk : (biome.getRainfall() > 0.5f ? 4 : 2);
            for (int i = 0; i < flowers; i++) {
                growFlower(x, z, rand);
            }
            if (rand.nextInt(5) == 0) {
                growBlock(x, z, rand, Blocks.PUMPKIN, Blocks.GRASS);
            }
        }
        int mushrooms = dec != null ? dec.mushroomsPerChunk : 0;
        for (int i = 0; i < mushrooms; i++) {
            growMushroom(x, z, rand);
        }
        int cacti = dec != null ? Math.min(2, dec.cactiPerChunk / 4) : 0;
        for (int i = 0; i < cacti; i++) {
            growCactus(x, z, rand);
        }
        int deadBushes = dec != null ? dec.deadBushPerChunk : 0;
        for (int i = 0; i < deadBushes; i++) {
            growBlock(x, z, rand, Blocks.DEADBUSH, Blocks.SAND);
        }
        int lilies = dec != null ? dec.waterlilyPerChunk : 0;
        for (int i = 0; i < lilies; i++) {
            growLily(x, z, rand);
        }
        int reeds = dec != null ? dec.reedsPerChunk : 0;
        for (int i = 0; i < reeds; i++) {
            growReed(x, z, rand);
        }
    }

    private void generateVanillaStructures(int x, int z, Random rand) {
        ChunkPos pos = new ChunkPos(x, z);
        mineshaftGenerator.generateStructure(world, rand, pos);
        villageGenerator.generateStructure(world, rand, pos);
        strongholdGenerator.generateStructure(world, rand, pos);
        scatteredFeatureGenerator.generateStructure(world, rand, pos);
        oceanMonumentGenerator.generateStructure(world, rand, pos);
        woodlandMansionGenerator.generateStructure(world, rand, pos);
    }

    private void growFlower(int chunkX, int chunkZ, Random rand) {
        int bx = chunkX * 16 + 1 + rand.nextInt(14);
        int bz = chunkZ * 16 + 1 + rand.nextInt(14);
        BlockPos surface = new BlockPos(bx, surfaceAt(bx, bz), bz);
        if (world.getBlockState(surface).getBlock() != Blocks.GRASS || !world.isAirBlock(surface.up())) {
            return;
        }
        IBlockState flower = rand.nextBoolean()
                ? Blocks.YELLOW_FLOWER.getDefaultState()
                : Blocks.RED_FLOWER.getStateFromMeta(rand.nextInt(9));
        world.setBlockState(surface.up(), flower, 2);
    }

    private void growBlock(int chunkX, int chunkZ, Random rand, net.minecraft.block.Block block, net.minecraft.block.Block below) {
        int bx = chunkX * 16 + 2 + rand.nextInt(12);
        int bz = chunkZ * 16 + 2 + rand.nextInt(12);
        BlockPos surface = new BlockPos(bx, surfaceAt(bx, bz), bz);
        if (world.getBlockState(surface).getBlock() != below || !world.isAirBlock(surface.up())) {
            return;
        }
        world.setBlockState(surface.up(), block.getDefaultState(), 2);
    }

    private void growCactus(int chunkX, int chunkZ, Random rand) {
        int bx = chunkX * 16 + 2 + rand.nextInt(12);
        int bz = chunkZ * 16 + 2 + rand.nextInt(12);
        BlockPos surface = new BlockPos(bx, surfaceAt(bx, bz), bz);
        if (world.getBlockState(surface).getBlock() != Blocks.SAND) {
            return;
        }
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (world.getBlockState(new BlockPos(bx + dx, surface.getY() + 1, bz + dz)).getBlock() == Blocks.CACTUS) {
                    return;
                }
            }
        }
        int height = 1 + rand.nextInt(3);
        for (int i = 1; i <= height; i++) {
            if (!world.isAirBlock(surface.up(i))) {
                break;
            }
            world.setBlockState(surface.up(i), Blocks.CACTUS.getDefaultState(), 2);
        }
    }

    private void growReed(int chunkX, int chunkZ, Random rand) {
        int bx = chunkX * 16 + 2 + rand.nextInt(12);
        int bz = chunkZ * 16 + 2 + rand.nextInt(12);
        BlockPos surface = new BlockPos(bx, surfaceAt(bx, bz), bz);
        net.minecraft.block.Block below = world.getBlockState(surface).getBlock();
        if (below != Blocks.SAND && below != Blocks.DIRT && below != Blocks.GRASS) {
            return;
        }
        boolean water = false;
        for (int dx = -1; dx <= 1 && !water; dx++) {
            for (int dz = -1; dz <= 1 && !water; dz++) {
                if ((dx != 0 || dz != 0)
                        && world.getBlockState(new BlockPos(bx + dx, surface.getY(), bz + dz)).getBlock() == Blocks.WATER) {
                    water = true;
                }
            }
        }
        if (!water) {
            return;
        }
        int height = 1 + rand.nextInt(3);
        for (int i = 1; i <= height; i++) {
            if (!world.isAirBlock(surface.up(i))) {
                break;
            }
            world.setBlockState(surface.up(i), Blocks.REEDS.getDefaultState(), 2);
        }
    }

    private void growLily(int chunkX, int chunkZ, Random rand) {
        int bx = chunkX * 16 + 2 + rand.nextInt(12);
        int bz = chunkZ * 16 + 2 + rand.nextInt(12);
        if (surfaceAt(bx, bz) >= SEA_LEVEL) {
            return;
        }
        BlockPos pos = new BlockPos(bx, SEA_LEVEL, bz);
        if (world.getBlockState(pos).getBlock() != Blocks.WATER || !world.isAirBlock(pos.up())) {
            return;
        }
        world.setBlockState(pos, Blocks.WATERLILY.getDefaultState(), 2);
    }

    private int surfaceAt(int blockX, int blockZ) {
        return heightAtWorld(blockX, blockZ);
    }

    private int treeCount(Biome biome, int group, float temp) {
        String name = biome.getBiomeName();
        switch (group) {
            case 3: return 9;   // 森林
            case 4:             // 针叶林/雪地
                if (name.contains("Ice") || name.contains("Snow") || name.contains("Frozen")) {
                    return name.contains("Taiga") ? 4 : 0;
                }
                return 8;
            case 6: return 12;  // 丛林
            case 2: return 1;   // 平原
            case 5: return temp > 1.5f ? 0 : 2; // 沙漠/热带草原
            case 8: return temp < 0.3f ? 0 : 2; // 山地
            case 9: return 2;   // 沼泽
            default: return 0;
        }
    }

    private int treeKind(Biome biome, int group, float temp, Random rand) {
        String name = biome.getBiomeName();
        if (group == 6) return TREE_JUNGLE;
        if (group == 4) return TREE_SPRUCE;
        if (group == 5) return temp >= 1.0f && temp < 1.6f ? TREE_ACACIA : TREE_OAK;
        if (group == 8) return temp < 0.3f ? TREE_SPRUCE : TREE_OAK;
        if (name.contains("Roofed")) return TREE_DARK_OAK;
        if (name.contains("Birch")) return TREE_BIRCH;
        if (group == 3 && rand.nextInt(5) == 0) return TREE_BIRCH;
        return TREE_OAK;
    }

    private void growTree(int chunkX, int chunkZ, Random rand, Biome biome, int group, float temp) {
        // 手工放原木和树叶，不调用 WorldGenTrees；树根 3..12，树冠半径 2，不出当前区块。
        int bx = chunkX * 16 + 3 + rand.nextInt(10);
        int bz = chunkZ * 16 + 3 + rand.nextInt(10);
        BlockPos surface = new BlockPos(bx, surfaceAt(bx, bz), bz);
        if (surface.getY() <= SEA_LEVEL + 1 || surface.getY() >= TREE_LIMIT) {
            return;
        }
        if (world.getBlockState(surface).getBlock() != Blocks.GRASS || !world.isAirBlock(surface.up())) {
            return;
        }
        // 避免两棵树的树干/树冠紧贴：已有树 3 格范围内不再放新树。
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                for (int dy = 1; dy <= 8; dy++) {
                    net.minecraft.block.Block b = world.getBlockState(
                            new BlockPos(bx + dx, surface.getY() + dy, bz + dz)).getBlock();
                    if (b == Blocks.LOG || b == Blocks.LOG2 || b == Blocks.LEAVES || b == Blocks.LEAVES2) {
                        return;
                    }
                }
            }
        }
        int kind = treeKind(biome, group, temp, rand);
        int height;
        IBlockState log;
        IBlockState leaves;
        switch (kind) {
            case TREE_BIRCH:
                height = 5 + rand.nextInt(3);
                log = Blocks.LOG.getStateFromMeta(2);
                leaves = Blocks.LEAVES.getStateFromMeta(2);
                break;
            case TREE_SPRUCE:
                height = 5 + rand.nextInt(4);
                log = Blocks.LOG.getStateFromMeta(1);
                leaves = Blocks.LEAVES.getStateFromMeta(1);
                break;
            case TREE_JUNGLE:
                height = 6 + rand.nextInt(4);
                log = Blocks.LOG.getStateFromMeta(3);
                leaves = Blocks.LEAVES.getStateFromMeta(3);
                break;
            case TREE_ACACIA:
                height = 4 + rand.nextInt(3);
                log = Blocks.LOG2.getStateFromMeta(0);
                leaves = Blocks.LEAVES2.getStateFromMeta(0);
                break;
            case TREE_DARK_OAK:
                height = 5 + rand.nextInt(3);
                log = Blocks.LOG2.getStateFromMeta(1);
                leaves = Blocks.LEAVES2.getStateFromMeta(1);
                break;
            default:
                height = 4 + rand.nextInt(4);
                log = Blocks.LOG.getDefaultState();
                leaves = Blocks.LEAVES.getDefaultState();
                break;
        }
        leaves = leaves.withProperty(BlockLeaves.CHECK_DECAY, Boolean.FALSE)
                .withProperty(BlockLeaves.DECAYABLE, Boolean.FALSE);
        for (int i = 1; i <= height; i++) {
            world.setBlockState(surface.up(i), log, 2);
        }
        // 原版橡树式树冠：高度-2、高度-1 两层半径 2，高度、高度+1 两层半径 1；
        // 不同树种共用这个轮廓，靠原木/树叶变种和高度区分。
        for (int dy = height - 2; dy <= height + 1; dy++) {
            int radius = dy <= height - 1 ? 2 : 1;
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.abs(dx) == radius && Math.abs(dz) == radius
                            && (dy == height + 1 || rand.nextInt(2) == 0)) continue;
                    BlockPos leaf = new BlockPos(bx + dx, surface.getY() + dy, bz + dz);
                    if (world.isAirBlock(leaf)) {
                        world.setBlockState(leaf, leaves, 2);
                    }
                }
            }
        }
    }

    private void growMushroom(int chunkX, int chunkZ, Random rand) {
        int bx = chunkX * 16 + 2 + rand.nextInt(12);
        int bz = chunkZ * 16 + 2 + rand.nextInt(12);
        BlockPos surface = new BlockPos(bx, surfaceAt(bx, bz), bz);
        if (world.getBlockState(surface).getBlock() != Blocks.GRASS
                && world.getBlockState(surface).getBlock() != Blocks.DIRT) {
            return;
        }
        if (world.isAirBlock(surface.up())) {
            world.setBlockState(surface.up(), rand.nextBoolean()
                    ? Blocks.RED_MUSHROOM.getDefaultState()
                    : Blocks.BROWN_MUSHROOM.getDefaultState(), 2);
        }
    }

    private void growTuft(int chunkX, int chunkZ, Random rand, boolean ferns) {
        int bx = chunkX * 16 + 1 + rand.nextInt(14);
        int bz = chunkZ * 16 + 1 + rand.nextInt(14);
        BlockPos surface = new BlockPos(bx, surfaceAt(bx, bz), bz);
        if (surface.getY() <= SEA_LEVEL + 1 || surface.getY() >= TREE_LIMIT) {
            return;
        }
        if (world.getBlockState(surface).getBlock() != Blocks.GRASS) {
            return;
        }
        if (world.isAirBlock(surface.up())) {
            int meta = (ferns && rand.nextInt(3) == 0) ? 2 : 1;
            world.setBlockState(surface.up(), Blocks.TALLGRASS.getStateFromMeta(meta), 2);
        }
    }

    @Override
    public boolean generateStructures(Chunk chunk, int x, int z) {
        return false;
    }

    @Override
    public List<Biome.SpawnListEntry> getPossibleCreatures(EnumCreatureType type, BlockPos pos) {
        return world.getBiome(pos).getSpawnableList(type);
    }

    @Override
    public BlockPos getNearestStructurePos(World world, String name, BlockPos pos, boolean findUnexplored) {
        return null;
    }

    @Override
    public void recreateStructures(Chunk chunk, int x, int z) {
    }

    @Override
    public boolean isInsideStructure(World world, String name, BlockPos pos) {
        return false;
    }
}
