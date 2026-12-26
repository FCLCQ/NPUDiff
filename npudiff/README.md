# NPU Diffusion：Outlands 1.12.2 的 NPU 地形模组

模组本体是 Java（Forge 1.12.2 API），通过 `top.outlands.unimined` 构建；NPU 推理放在伴生 APK
`NPU 地形服务` 的 Rust JNI worker 里。这样 FCL 的进程不加载 QNN/HTP 原生库，也不需要 root。

当前构建使用最新的 Outlands loader `0.14.0`、unimined `1.4.50`，MCP `stable-39-1.12`，编译目标 Java 8。

## 玩法

选择新建世界，把世界类型切到 `NPU Diffusion`（中文界面显示为 `NPU 扩散地形`）。主世界区块由本机 NPU 服务生成的
64×64 高度图驱动：

- 一张高度图覆盖 256×256 方块，4 方块一个像素，像素之间做平滑双线性插值；
- 相邻两张高度图在 64 方块宽的边带内按权重混合，避免 256 方块网格处出现两套地形硬拼接的断层；
- 高度图归一化参数由 `assets/npudiff/heightmap.properties` 提供，训练端 `heightmap.py` 共用；当前 `softknee`（base=72, amp=25, knee=1, tail_slope=0.35），生成器不再额外 3×3 平滑；
- 请求同时发送 15 通道条件：10 类生物群系 one-hot，加上 temperature、rainfall、baseHeight、heightVariation、canRain（用 `getBiomesForGeneration` 批量读取 4 方块分辨率的群系层，不再逐点调用 4096 次 `world.getBiome`），模型按群系和气候生成高度；
- 地表按群系的 `topBlock`/`fillerBlock` 选择：沙滩群系用沙+砂岩，恶地用红沙+陶瓦，只有山地群系按高度/陡坡露石头，森林/平原海岸保留草地/泥土；深部加花岗岩/闪长岩/安山岩变种；
- 灰化土按原版 `BiomeTaiga.genTerrainBlocks` 只在 Mega Taiga / Mega Spruce Taiga 生成，用 32 方块尺度平滑值噪声模拟“粗泥/灰化土/草方块”的整片深度带，普通针叶林不再出灰化土点；寒冷群系有雪层和冰；
- 结构使用原版 `MapGenVillage`、`MapGenScatteredFeature`、`MapGenMineshaft`、`MapGenStronghold`、`StructureOceanMonument`、`WoodlandMansion`：`generateChunk` 阶段建立本区块 structureMap，`populate` 阶段调用 `generateStructure` 写方块，村庄/神殿/女巫小屋/冰屋/矿井/要塞/海底神殿/府邸的间距、组件和跨区块拼装都交给原版；原版结构可能加载相邻区块，日志会出现 cascading 提示；
- 不再调用 `Biome.decorate`，避免装饰写入相邻区块导致级联加载；装饰改为全部限位在区块内的手工树，按群系选择橡树/白桦/云杉/丛林/金合欢/深色橡树变种（原木与树叶 meta 变化，树冠 2/2/1/1 半径层，不使用 WorldGenTrees）、高草、蕨、花、蘑菇、南瓜、仙人掌、枯木、甘蔗和睡莲；树木、草、花、蘑菇、仙人掌、枯木、睡莲、甘蔗的数量直接读取原版 `biome.decorator` 的 `treesPerChunk`/`grassPerChunk` 等字段；仙人掌数量额外按 1/4 缩放并限每区块最多 2 棵，避免过密；树木之间检查 3 格内是否已有原木/树叶，避免紧贴成簇；每区块装饰随机数用 `mix64` 重新混合，避免相邻区块出现规则矩阵；装饰不再依赖“生成建筑”开关；
- 已移除旧版 `populate` 里的跨区块装饰；如果日志仍出现 `cascading worldgen lag`，先确认游戏已重启并加载了新 jar。
- 推理采样器是 Heun 二阶，步数 16；模型是 64×64、base 16、15 条件通道、156,129 参数的 `TinyUNetV3`，当前用离屏 3072 张数据 + 群系/气候条件训练的 `cond4_v3_ckpt_2000.pt` raw 权重，详见
  `../npudiff-training/README.md`；
- 高度归一化参数在 `assets/npudiff/heightmap.properties`，与训练端共用同一份文件（`HeightMap` 读取）；
  换 `transform` 或 `base/amp` 必须重新训练并重新导出模型，否则生成端和训练端映射对不上；
- 每个 256×256 区域只请求一次（服务端约 7 ms，16 步 Heun 与 softknee 反解已展开进一个 NPU 图，条件输入压缩为 6 字节/像素；初始化 1.7 秒是一次性的）；结果缓存在生成器内；洞穴、峡谷和原版结构由模组侧生成，不向服务发送额外请求。

服务未启动时，区块使用本地备用高度（小幅起伏），日志记录错误，并在游戏内聊天栏提示一次。请先打开手机上的
`NPU 地形服务` 应用并保持通知存活，再进入世界。

## 命令

`/npudiff test`：向 `127.0.0.1:18473` 请求一张高度图，在聊天栏输出往返毫秒数与高度范围，同时写入日志。

## F3 里的 NPU 监控

只有 F3 打开时才显示，关闭 F3 后不会常驻；文本放在 F3 的 CPU/GPU 硬件信息块之后，跟随 GPU 行，不会被 Actinium 的调试信息挤到屏幕外。
每秒从伴生服务刷新，默认不依赖 root：

```
NPU: Qualcomm Hexagon NPU (SM8650, HTP v75)
NPU: 本服务占用 1.2% (10s) | 请求 16 | 最近 19 ms | 平均 9.9 ms
```

第一行是硬件型号；第二行是伴生服务最近 10 秒在 HTP 上做推理的时间占比和请求统计。系统级频率、CDSP
活跃率属于可选增强，需要在伴生应用内勾选“读取系统 NPU 频率/活跃”并授权 root，F3 会多出一行
`NPU 硬件: ...`；没有 root 时监控主体仍然正常工作。伴生服务在应用内也有同样的监控文本。

F3 的文本由模组的 `RenderGameOverlayEvent.Text` 处理器添加，模组只通过本机 `NPS1` 获取文本，不要求
Minecraft 进程有 root；服务未启动时 F3 显示“服务未连接”。

## 构建与安装

```bash
cd npudiff
./gradlew build --no-daemon
# 产物 build/libs/NPUDiff-0.1.0.jar
cp build/libs/NPUDiff-0.1.0.jar /sdcard/FCL/.minecraft/versions/Outlands/mods/
```

也可以使用 Outlands 开发工具：

```text
outlands_mod_verify { projectDir: "/root/Documents/deepseek-harness/default-workspace/npudiff" }
outlands_mod_inspect { jar: ".../build/libs/NPUDiff-0.1.0.jar" }
```

当前环境没有安装 `outlands-moddev` 工具链，所以 `outlands_mod_scaffold` 与 `outlandsDoctor` 不可用；
`outlands_mod_verify` 只跑构建并返回 doctor 跳过。`outlands_mod_build`、`outlands_mod_inspect`、
`outlands_loader_versions` 可用。最新 loader 版本由 `outlands_loader_versions` 确认是 `0.14.0`。

构建要点：`gradle.properties` 的 `outlands_loader_version = 0.14.0`；另外设置了空的 `unimined.mirror`，避免
Outlands 插件把 MCP/Forge 仓库重写到 `nexus.jsdu.cn` 后遇到 502。

## 文件

- `src/main/java/com/dsh/npudiff/NpuDiffMod.java`：`@Mod` 入口，注册世界类型与命令；
- `NpuWorldType.java`：世界类型 `npudiff`，返回自建区块生成器；
- `NpuChunkGenerator.java`：64×64 高度图请求、群系类别采样、单元边带混合、缓存、备用高度、方块填充与装饰；
- `NpuClient.java`：本机 `NPD3` 地形请求客户端（64×64 + 15 通道 float32 条件），以及 `NPS1` 监控文本查询；
- `NpuF3Handler.java`：只在 F3 打开的客户端调试文字 NPU 监控行，插在右侧栏顶部；
- `NpuCommand.java`：`/npudiff test`；
- `src/main/resources/`：`mcmod.info`、`pack.mcmeta`、中英文 lang。

## 已验证

- `outlands_mod_verify` 构建通过，产物 `NPUDiff-0.1.0.jar`；
- `outlands_mod_inspect`：`npudiff 0.1.0`，class 52，`mcmod.info` 可读；
- 已装入 `/sdcard/FCL/.minecraft/versions/Outlands/mods/`，并复制一份到 `/sdcard/Download/DSHA/`；
- 伴生服务一侧：`init` 289 ms，32 步单次请求服务端 4 ms，客户端往返 5 ms。

FCL + Outlands `0.14.0` 游戏内验证（2026-12-21 16:39 至 16:42）：

- 日志显示 `NPUDiff-0.1.0 | npudiff | 0.1.0 | FORGE` 与 `world type 'npudiff' registered`；
- 旧 32×32 版本在游戏内 `/npudiff test` 返回过 `服务正常: 17 ms, 32x32, 范围 [-1.030, 1.066]`；64×64 版本的服务端自测为 13 ms（客户端往返 14 ms），游戏内 `/npudiff test` 待新版世界实测；
- `saves/新的世界` 与 `saves/新的世界-` 的 `level.dat` 里 `generatorName` 均为 `npudiff`；
- 服务端日志有 6 次成功请求（`ms=6..20`），对应开局区块生成；`Preparing spawn area` 正常完成；
- 日志里没有 `npudiff` 的错误或异常；
- F3 监控在本次改动后重新构建并安装，等待游戏内实测（F3 文本与 `NPS1` 查询已在服务端验证）。
