# NPUDiff

Outlands 1.12.2 的本机 NPU 地形生成模组、伴生 Android 服务，以及模型训练/离屏数据生成脚本。

![模型样例](docs/model_sample.png)

## 当前实现

- 64×64、base 16 的 flow-matching TinyUNetV3，156,129 参数，10 群系类别 one-hot + temperature / rainfall / baseHeight / heightVariation / canRain 共 15 通道条件；群系类别直接由离线数据的群系 ID 推导，训练和生成使用同一套映射。
- 高度图 4 方块一像素、覆盖 256×256 方块；相邻区域 64 方块边带混合；每 256×256 方块只请求一次 NPU。
- 推理在手机端 QNN 2.53 HTP v75 上运行，训练在手机 CPU 上完成；ONNX 只含 Conv/ReLU/Concat/Resize。
- 地形方块、矿脉（按原版量级的随机游走簇，绿宝石只在山地）、植被、洞穴/峡谷、原版结构（村庄、神殿、女巫小屋、冰屋、矿井、要塞、海底神殿、府邸）都有实现。
- 采样器为 16 步 Heun 二阶（每步两次模型评估，总评估数与旧版 32 步 Euler 相同）；绿宝石每区块限 3 条×1。
- 装饰按要求限位在区块内，读取原版 `biome.decorator` 数量，避免跨区块装饰级联；原版结构生成器本身会加载相邻区块。
- F3 调试界面显示 NPU 型号和本服务占用；不常驻显示，默认无需 root/ADB。
- 训练/生成脚本改用相对路径和 `NPUD_OFFSCREEN_DIR` 环境变量；服务 HTP 架构默认 75，非 SM8650 可在应用 files 目录放 `htp_arch` 文件覆盖，`NPUD_HTP_ARCH` 环境变量也支持。

## 仓库结构

| 目录 | 内容 |
|---|---|
| `npudiff/` | Outlands 1.12.2 模组（Java 8 字节码，Gradle 9.8 + unimined + loader 0.14.0） |
| `npu-terrain-service/` | 伴生 Android 服务、Rust JNI worker、ONNX 权重、Android 源码和构建脚本 |
| `npudiff-training/` | 统一训练脚本、数据提取脚本、离屏 1.12.2 数据生成器和生物群系规则表 |

## 构建

### 模组

需要 JDK 25（构建工具链）和 Gradle wrapper。`npudiff/gradle.properties` 里 `unimined.mirror` 留空，直连官方源。

```bash
cd npudiff
./gradlew build
# 产物：build/libs/NPUDiff-0.1.0.jar
```

### 伴生服务

`npu-terrain-service/build.sh` 需要 Android SDK/NDK、Rust target `aarch64-linux-android`，以及以下**未随仓库分发**的第三方原生库：

- ONNX Runtime 1.29 及 Qualcomm QNN 2.53 HTP v75 的 `libQnnHtp*.so`、`libQnnSystem.so`、`libQnnHtpPrepare.so`、`libonnxruntime.so`；
- 脚本默认从 `/tmp/qnn_probe` 读取它们，需要按本机路径修改。

仓库内包含 `npu-terrain-service/app/assets/diff_terrain.onnx`，但**不包含 APK、签名 keystore、QNN/ORT 专有库**。请自行准备并确保有相应分发许可。

### 训练

```bash
python3 -m pip install torch numpy onnx
cd npudiff-training
# 先准备数据（训练集中的 Minecraft 地形数据未入库）
# 再运行 train64_cond.py 或 train64_offscreen.py
```

训练脚本中的 `/root/Documents/deepseek-harness/default-workspace` 和 `/tmp/offscreen_out*` 是本机路径，换机器时需修改。离屏生成器需要 Outlands 0.14.0 的 Forge/MCP 运行 classpath，详见 `npudiff-training/offline/README.md`。

## 已知限制

- 高度场由 NPU 模型生成，**不是原版生成器的复刻**；同种子只保证群系布局相同，地形不会逐块对上原版。
- 模型在离屏数据上训练，原始高度范围约 26..179，超过 97 的高度按当前 `base=72, amp=25` 裁剪，高山白顶偏多；`tanh` 可逆归一化方案尚未实施。
- 结构使用原版 `MapGenVillage` 等生成器，会写相邻区块，日志可能出现 Forge 的 cascading worldgen 提示。
- 训练数据（`.npy`、`.pt` 和完整训练集）以及游戏截图不包含在仓库中。
- 仅在本机 SM8650 / HTP v75 设备上验证了 QNN 推理；其它 SoC 需要调整 HTP 架构和 QNN 库。

## 许可

本仓库中的原创源码与随附的模型权重采用 MIT License，见 [LICENSE](LICENSE)。Minecraft、Forge、Outlands、QNN、ONNX Runtime、PyTorch 及任何第三方内容仍受各自许可约束。
