# 原版地形数据与训练

这里把 Minecraft 1.12.2 原版主世界的地形变成训练样本，供流匹配模型学习原版的高度分布。数据生成、训练
和推理都在手机上完成。当前主线是 **64×64 / 4 方块一像素 / base 16 / 生物群系类别条件** 的
`TinyUNetV3`；更早的 32×32 / base 12 模型仍保留文件，但已不在游戏里使用。

## 当前 64×64 模型

- 当前服务模型：离屏生成器产出的 3072 张训练、128 张验证 64×64 高度图（192 个种子 × 4×4 区域，
  验证 8 个种子 × 4×4 区域），带群系/气候条件，训练 2000 步，检查点 `cond4_v3_ckpt_2000.pt`；这一版修正了 160..169 的群系标签（旧版训练数据把它们统一标成恶地 7，新训练直接由离线数据的群系 ID 重新推导类别），生成端也使用同一套修正后的 `biomeGroup()`。
- 条件：15 通道 = 10 类群系 one-hot + temperature/2 + rainfall + baseHeight + heightVariation/0.5 +
  canRain（0/1）。群系类别由离线数据的群系 ID 用 `dataset_cond.GROUP` 重新推导，不再读旧 `groups`；CSV 缺 id 时 `load_split()` 直接抛错，不静默退化。群系类别为海洋/河流、沙滩、平原、森林、针叶林/雪地、沙漠/热带草原、丛林、恶地、
  山地、沼泽；未覆盖的群系按平原处理。环境特征的训练表来自 `offline/rules/biomes_1.12.2.csv`，
  生成端用 `Biome` 的同名方法在同一参考点取相同值。
- 预处理：高度图做一次 3×3 二项式平滑，再按 `clip((h - 72) / 25, -1, 1)` 归一化；生成器同样做
  1 次平滑并把归一化高度映射回 `72 + 25*x`。
- 模型：`model_v3.py` 的 `TinyUNetV3`，base 16、条件通道 15、64/32/16/8 四级 UNet，156,129 参数；
  输入 `inp`、`cond`、`t0..t3`，输出 `vel`。ONNX 只含 Conv/ReLU/Concat/Resize，HTP v75 可执行。
- 训练：手机 CPU，batch 16，余弦学习率 1.5e-3 到 1e-4，EMA 0.995，2000 步约 39 分钟；
  最后 50 步平均 loss 约 0.106，验证集 loss：raw 0.0807、EMA 0.1179；导出使用 **raw** 权重。
- 导出：`diff_terrain_v3.onnx`（631 KB，`cond [1,15,64,64]`），已复制为伴生 APK 的
  `assets/diff_terrain.onnx`。旧的服务端数据模型 `v3_ckpt_1600.pt` 和离屏 cond10 模型保留。
- 离屏数据原始高度约 26..179、均值约 60；超过 97 的高度按现有 `base=72, amp=25` 裁剪，离屏模型
  比服务端数据模型更容易出现高山白顶。
- 高度归一化已改为 `softknee`（`base=72, amp=25, knee=1, tail_slope=0.35`），目标由 `dataset64.norm_heights` 调用 `heightmap.forward`；生成端不再额外平滑（`smooth_output=0`）。
- 没有把原版高度场作为条件：那需要在游戏运行时再跑一遍原版生成器，CPU 开销会重新回到原版水平，
  本质变成“原版基底 + NPU 细化”。当前只补了群系/气候条件和随机种子。

真机 NPU 自测（64×64，32 步，生物群系条件为左侧海洋/窄沙滩/右侧平原）：

```
init OK session_ms=291.3 warmup_ms=1.0 backend=htp-v75
self-test ok: seed=42 steps=32 64x64 roundTripMs=12 range=[-1.093, 0.064] mean=-0.421
```

## 文件

- `extract64.py` / `extract64_all.py`：从原版服务端区块提取 64×64 高度与生物群系类别；
- `dataset64.py`：平滑、归一化、one-hot 群系条件；
- `model_v3.py`：`TinyUNetV3`；
- `train64.py`：训练、验证与样例生成；
- `export_v3.py`：导出 ONNX；`eval_v3.py`：raw/EMA 测试与样例；
- `vanilla_data/vanilla64_*`：64×64 训练/测试高度与类别；
- `v3_ckpt_1600.pt` / `off_v3_ckpt_2400.pt`：服务端数据与旧离屏实验检查点；
- `cond4_v3_ckpt_2000.pt`：当前服务检查点（softknee amp=18 + 修正群系标签）；`cond3_v3_ckpt_2000.pt`：amp=25 softknee 检查点；`cond2_v3_ckpt_2000.pt`：上一版线性归一化检查点；`cond_v3_ckpt_2000.pt`：上一版条件模型；
- 旧的 32×32 脚本与数据（`train_vanilla.py`、`vanilla_train.npy` 等）保留用于对比。

## 离屏数据生成器

`offline/` 是一套不启动 Minecraft 的 1.12.2 数据生成器：直接调用
`ChunkGeneratorOverworld.setBlocksInChunk` 和 `BiomeProvider.getBiomesForGeneration`，生成 64×64 高度、10 类群系字节和群系 ID，速度约 0.6–1.0 秒/256×256 区域。它还导出 `Biome` 的运行时规则表：

- `offline/run_offscreen.sh`：取 npudiff 的 Forge/MCP classpath 并运行；
- `offline/OfflineVanillaGen.java`：离屏生成 + CSV 规则导出；
- `offline/offline_to_npy.py`：`NPG2` 二进制转 npy（高度、群系类别、群系 ID）；
- `offline/rules/biomes_1.12.2.csv`、`offline/rules/worldgen_rules_1.12.2.md`：群系参数与生成规则参考。

当前 64×64 服务模型是带 15 通道群系/气候条件的 `cond4_v3_ckpt_2000.pt` raw，生成端与训练端共用 `heightmap.properties` 的 softknee 归一化（amp=18）。

8 方块/像素、512 方块区域的尺度测试已经撤回；生成器回到 4 方块/像素、256 方块区域和 1 次平滑，与当前模型训练尺度一致。

注意：回退模型只影响新生成的区块，旧世界里由离屏模型生成的区块仍保留，必须新建世界或去未生成区域。

## 数据生成细节

`extract64.py` 用 `anvil` 读取原版 1.12.2 服务端区块：高度取每列最大地面方块（石头、泥土、草、沙、
沙砾、粘土、砂岩、雪、硬化粘土、灰化土等，排除水、冰、树叶、原木与建筑方块），在 4 方块网格上
采样；生物群系取区块 `Biomes` 数组。窗口为 16×16 区块、步长 2 区块，要求窗口内区块全部存在。

原版世界由 JDK 8 启动 `minecraft-1.12.2-server.jar` 生成出生点区域后退出；脚本和端口参数在
`collect_vanilla.py` 中，每个并行任务要设置不同的 `SERVER_PORT`。

## 高度归一化：白顶的修法

`base=72 / amp=25` 的线性映射带 `clip`，原版离屏高度 26..179 里超过 97 的部分全被压到同一个
归一化值，模型于是学出一片平台，山顶就变成"白顶"。参数现在放在
`../npudiff/src/main/resources/assets/npudiff/heightmap.properties`，训练端（`heightmap.py`）和
生成端（模组里的 `HeightMap`）读的是同一份文件，改参数不用再同步改 Java。

| transform | 公式 | 特点 |
|---|---|---|
| `linear` | `v = clip((h-base)/amp, ±clip)` | 旧行为；高于 `base+amp` 全压平成平台（白顶） |
| `tanh` | `v = tanh((h-base)/amp)` | 无平台，但主体分辨率下降约 25%，130 方块以上几乎不可分辨 |
| `softknee` | 主体线性、尾部按 `tail_slope` 压缩 | **主体分辨率与旧行为完全一致，尾部单调不压平**（默认） |

`softknee` 的主体段（`base±amp`）与旧行为逐点相同，平原/海岸的地形不会变；只有山体不再被压平。
`tail_slope` 越小尾巴越粗、极端群系在 MSE 里的话语权越小（`max|v|` 越小）；`tail_slope=1.0`
等于完全不压缩，`max|v|` 会涨到 4.7 左右，极端群系会主导 loss。

在真实离屏数据上对比各方案：

```bash
NPUD_OFFSCREEN_DIR=/tmp/offscreen_out2 python3 check_heightmap.py
```

输出里的 `plateau%` 是高度信息被压没的像素比例，`res@60` 是主体分辨率（`linear` = 25 方块/v 单位），
`rt_err` 是 forward→inverse 丢掉的高度（`linear` 会丢掉整段山）。

改完参数必须**重新训练并重新导出**，否则生成端和训练端的映射对不上：

```bash
# 1) 训练（手机上约 39 分钟）
NPUD_OFFSCREEN_DIR=/tmp/offscreen_out2 python3 train64_cond_fix.py
# 2) 导出 ONNX
python3 export_v3.py cond2_v3_ckpt_2000.pt model
# 3) 覆盖伴生服务的 assets
cp diff_terrain_v3.onnx ../npu-terrain-service/app/assets/diff_terrain.onnx
# 4) 重建模组 jar（heightmap.properties 会打进 assets）
cd ../npudiff && ./gradlew build
```

跨语言对拍（Java 生成端 vs Python 训练端）：

```bash
javac -d /tmp/hm -cp npudiff/src/main/resources \
    npudiff/src/main/java/com/dsh/npudiff/HeightMap.java npudiff-training/HeightMapSelfTest.java
java -cp /tmp/hm:npudiff/src/main/resources com.dsh.npudiff.HeightMapSelfTest > /tmp/hm.txt
cd npudiff-training && python3 check_heightmap.py --java-out /tmp/hm.txt
```

生成端是否再平滑一次模型输出由 `smooth_output` 控制（0 = 与训练目标一致，推荐；1 = 旧行为，更糊）。

