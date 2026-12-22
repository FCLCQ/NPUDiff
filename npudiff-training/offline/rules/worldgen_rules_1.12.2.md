# Minecraft 1.12.2 地形规则参考

## 生成链路

- 离屏工具调用 `ChunkGeneratorOverworld.setBlocksInChunk(x,z,ChunkPrimer)` 得到基础地形；
- 群系来自 `BiomeProvider.getBiomesForGeneration(arr, x/4, z/4, w, h)` 的 4 方块分辨率层；
- 没有调用 `replaceBiomeBlocks`、`Biome.decorate`、矿洞或结构生成器，因此地形是“基础高度场”，
  不含树、村庄、洞穴和群系顶块替换；
- 当前训练数据（服务端区块 NBT 扫描）与离屏数据在高度含义上一致：每列最高非空气、非水地面方块。

## 高度与尺度

| 规则 | 值 |
|---|---|
| 海平面 | 63 |
| 当前训练/推理高度范围 | 约 41..103（归一化裁剪后）；原始数据 1%/99% 约 30..98 |
| 归一化 | `v = clip((h - 72) / 25, -1, 1)`，推理 `h = 72 + 25*v` |
| 高度图 | 64×64，4 方块一像素，覆盖 256×256 方块 |
| 相邻区域 | 64 方块宽边带按权重混合 |
| 生成模型 | TinyUNetV3，base 16，15 通道群系/气候条件，156,129 参数 |

## 群系类别（训练与生成共用）

| 类别 | 代表 ID | 说明 |
|---|---|---|
| 0 | 0,7,10,11,24 | 海洋、河流、冻洋 |
| 1 | 16,25,26 | 沙滩、石滩、冷滩 |
| 2 | 1,129 | 平原 |
| 3 | 4,18,27,28,29,132,151,152,153 | 森林、白桦林、黑森林 |
| 4 | 5,12,13,19,30,31,32,33,133,140,154..157 | 针叶林、雪地、冷针叶林 |
| 5 | 2,17,35,36,130,158,159 | 沙漠、热带草原 |
| 6 | 21,22,23,149,150 | 丛林 |
| 7 | 37,38,39,160..169 | 恶地 |
| 8 | 3,20,34,131 | 山地 |
| 9 | 6,134 | 沼泽 |
| 未覆盖 | 其他 | 运行时按平原（2）处理 |

完整 ID、名称、温度、降雨、baseHeight、heightVariation、canRain 见
[biomes_1.12.2.csv](biomes_1.12.2.csv)。该文件由运行时 `Biome` 表导出，不是反编译源码；
训练和生成都把这 5 个特征与 10 类 one-hot 一起作为模型条件，共 15 通道。

## 模组侧的地表与装饰规则

- 高度 `top < 63` 为水，海面填水；海岸 `top <= 64` 用沙；
- `top >= 86` 或相邻高差 >=3 时用石头，避免陡坡露出泥土；
- 其余按群系 `topBlock`/`fillerBlock`；
- 装饰全部限制在当前区块：手工小橡树（原木+树叶，树根 3..12）、高草、花、南瓜、仙人掌、
  枯木、甘蔗、睡莲；不调用 `Biome.decorate` 或 `WorldGen*`，避免跨区块级联加载；
- 不生成村庄、要塞等结构；结构与装饰已解耦。

## 参考来源

- `net.minecraft.world.gen.ChunkGeneratorOverworld`
- `net.minecraft.world.biome.BiomeProvider`
- `net.minecraft.world.biome.Biome` / `Biomes`
- `net.minecraft.world.gen.ChunkGeneratorSettings` 与 `WorldType.DEFAULT`

本文件只做参数和行为的参考；运行时类来自 Outlands 0.14.0 的 MCP 映射，不包含/分发反编译源码。
