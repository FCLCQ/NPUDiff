# 1.12.2 离屏地形数据生成器

`OfflineVanillaGen` 用 1.12.2 的 `ChunkGeneratorOverworld.setBlocksInChunk` 和
`BiomeProvider.getBiomesForGeneration` 直接生成高度与群系数据，不启动 Minecraft 客户端、服务端和
区块存档。规则来自解混淆后的 1.12.2 Forge/MCP 运行时类；不读取、也不分发反编译源码文本。

## 运行

需要 npudiff 工程的 Forge/MCP classpath 和 JDK 25（Outlands 0.14.0 运行时是 Java 25 字节码）。

```bash
cd npudiff-training/offline
# 单种子，1 个 256x256 区域
./run_offscreen.sh --seed 12345 --cellsX 1 --cellsZ 1 --out /tmp/offline.bin

# 多种子：种子 2000..2063，每个种子 4x4 个区域，共 1024 张 64x64 样本
./run_offscreen.sh --seedStart 2000 --seedCount 64 --cellsX 4 --cellsZ 4 --out /tmp/offscreen_1024.bin

# 导出群系规则表（CSV）
./run_offscreen.sh --seed 0 --cellsX 0 --cellsZ 0 --out /tmp/empty.bin \
  --rules rules/biomes_1.12.2.csv
```

输出 `NPG2` 二进制：4 字节 magic、大端 int 样本数、每个样本先 4096 字节高度（uint8，0..255）、
再 4096 字节群系类别（uint8，0..9）、再 4096 字节群系 ID（uint8）。用 `offline_to_npy.py` 转成 NumPy：

```bash
python3 offline_to_npy.py /tmp/offscreen_1024.bin /tmp/offscreen_1024
# -> /tmp/offscreen_1024_heights.npy shape (N,64,64) uint8
#    /tmp/offscreen_1024_groups.npy  shape (N,64,64) uint8
#    /tmp/offscreen_1024_ids.npy     shape (N,64,64) uint8
```

## 采样规则

- 每个区域 256×256 方块，16×16 个区块；每个区块调用一次 `setBlocksInChunk`；
- 每 4 方块取一列，共 64×64 高度：每列最高的非空气、非水方块 Y；
- 群系在 4 方块分辨率的 `getBiomesForGeneration` 层上取 64×64 网格，映射为 10 类，并保存原始群系 ID；
- 只生成基础地形，不调用 `replaceBiomeBlocks`、`Biome.decorate`、洞穴、结构或树；
  高度与当前训练用的原版地表高度基本一致，装饰/结构造成的差异不在数据里；
- 默认会经过 `WorldSettings(... false ...)` 关闭 mapFeatures，但离屏工具不调用 populate，
  mapFeatures 对它没有影响；
- 同一 seed 下相邻区域是连续的；多种子时每个种子重新建立 `BiomeProvider` 和生成器。

## 性能与现状

在本机（SM8650 / 8 Gen 3）上，1 个区域约 0.6–1.0 秒（含 256 次 setBlocksInChunk）；
2 个种子各 1 个区域约 1.6 秒。这个速度比启动原版服务端逐种子生成快两个数量级。

当前 64×64/base16 训练集仍来自 44 个原版服务端世界（1025 张）；这个工具已经可以替代服务端做
批量数据生成，下一次训练建议用它把数据扩到几千上万张。

## 文件

- `OfflineVanillaGen.java`：离屏生成 + CSV 规则表；
- `run_offscreen.sh`：取 npudiff 的 runtime classpath，编译并用 JDK 25 运行；
- `offline_to_npy.py`：`NPG2` 转 npy（高度、类别、群系 ID）；
- `rules/biomes_1.12.2.csv`：从运行时 `Biome` 表导出的 1.12.2 群系规则（ID、名称、温度、降雨、
  baseHeight、heightVariation、canRain、10 类映射）。

## 限制

- 依赖 npudiff 工程的 Gradle 运行时 classpath 和 Outlands 0.14.0 运行时，不是独立 jar；
- 使用 `sun.misc.Unsafe` 构造假 `World`，并需要 `--add-opens`（脚本已带）；
- 只覆盖 1.12.2 主世界基础地形；下界、末地、洞穴、结构和完整表面群系替换未实现；
- 规则表来自运行时公开方法；私有来源参数没有逐项抽出，需要时再补源码级参考。
