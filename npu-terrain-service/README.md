# NPU 地形服务（FCL / Outlands 1.12.2 的无需 root 伴生 APK）

FCL 进程没有声明 `libcdsprpc.so`，模组无法直接加载 QNN/HTP。这个伴生 APK 是唯一接触 QNN 的进程：它在自己的
manifest 里声明 `uses-native-library`，只打开一个 HTP 会话，在 `127.0.0.1:18473` 上提供高度图推理服务。
Outlands 1.12.2 模组通过本机 TCP 调用它，所以 FCL 保持原版，用户不需要 root，也不需要重装启动器。

## 真机结果（Redmi K70 Pro / SM8650 / Android 16 / HTP v75）

App 自测（应用内通过同一个 localhost 协议请求）：

- `init OK session_ms=299.5 warmup_ms=1.2 backend=htp-v75`
- 16 步 Heun、softknee 反解已融合进一个 ONNX 图，NPU 一次 `session.run` 完成整段采样：服务端计算 7 ms，客户端往返 10 ms；输出为方块高度，约 35.7..76.1（海洋/沙滩/平原自测），均值 61.3
- 预览：`preview.png`

服务端日志（`/sdcard/Android/data/com.dsh.npud/files/service.log`）：

```
16:12:40.971 init OK session_ms=289.1 warmup_ms=1.0 model=diff_terrain.onnx backend=htp-v75 steps_max=128
16:12:40.973 listening 127.0.0.1:18473
16:12:41.194 request seed=42 steps=32 ms=4 ok
```

## NPU 监控

默认路径不需要 root，也不需要 ADB。F3 打开时才查询，监控不会常驻：

- `NPU: Qualcomm Hexagon NPU (SM8650, HTP v75)`：SoC 型号来自 `Build.SOC_MODEL`，HTP 架构来自 QNN 初始化
  返回的 `backend=htp-v75`；
- `NPU: 本服务占用 X% (10s) | 请求 N | 最近 X ms | 平均 Y ms`：统计本服务最近 10 秒实际在 HTP 上做推理的
  时间占比、请求数与耗时。这是本服务自己的 NPU 负载，不依赖系统统计接口。

系统级频率/CDSP 活跃率来自 debugfs 的 sysmon（本机实际挂载在 `/dev/ratq_hmi/jcmeyvqp`），需要 root。
应用内的“读取系统 NPU 频率/活跃（可选，需要 root）”默认不勾选；勾选后才请求 su，并且只有 F3 或应用内
监控正在轮询时才会读取。没有 root 时这两项不显示，其余监控照常工作。`/sys/class/remoteproc` 的 CDSP
状态在应用 SELinux 域下读不到，所以不作为默认显示项。

F3 文本只由模组的 `RenderGameOverlayEvent.Text` 处理器添加，并检查 `showDebugInfo`，所以不开 F3 不会显示；
它放在 F3 的 CPU/GPU 硬件信息块之后，避开 Actinium 等其他模组的调试信息。`NPS1` 查询按需生成监控文本，
服务端没有后台监控线程。应用内监控只在应用前台打开时每秒查询一次。

本机无 root 路径实测：

```
NPU: Qualcomm Hexagon NPU (SM8650, HTP v75)
NPU: 本服务占用 0.1% (10s) | 请求 1 | 最近 5 ms | 平均 5.0 ms
```

## 协议

服务监听 `127.0.0.1:18473`，一次连接请求一张高度图，小端序。

除地形请求外，还有监控查询：请求 16 字节，前 4 字节为 `NPS1`，其余 12 字节可为 0；响应仍为
int32 状态、int32 长度、UTF-8 文本（成功时状态为 0，文本为无 root 的型号/本服务统计，必要时附加 root 硬件行）。

请求 `4 + 4 + 8 + 6*4096 = 24592` 字节：

| 偏移 | 类型 | 内容 |
|---|---|---|
| 0 | 4 字节 ASCII | `NPD3` |
| 4 | int32 | 采样步数，服务端限制 4..128 |
| 8 | int64 | 随机种子；噪声由服务端由种子生成 |
| 16 | 24576 字节 | 每像素 6 字节压缩条件，服务端展开成 15 通道 |

成功响应 `8 + 64*64*4 = 16392` 字节：

| 偏移 | 类型 | 内容 |
|---|---|---|
| 0 | int32 | 0 |
| 4 | int32 | 64 |
| 8 | 4096 个 float32 | 高度图，约在 [-1, 1]，数值越大越高 |

压缩条件（模组发送）：每像素 6 字节：类别、temp/2 量化、rainfall 量化、baseHeight 量化、heightVariation 量化、canRain。服务端展开为 15 通道（训练和生成共用）：0..9 是群系类别 one-hot（海洋/河流、沙滩、平原、森林、针叶林/雪地、
沙漠/热带草原、丛林、恶地、山地、沼泽）；10 = temperature/2；11 = rainfall；12 = baseHeight；
13 = heightVariation/0.5；14 = canRain（0/1）。

失败响应：int32 1，int32 消息长度，UTF-8 错误消息。同一时间只处理一个请求，单会话复用，不会每次重建 HTP。

## 使用

1. 安装 `npu-terrain-service.apk`，打开应用。应用立即启动前台服务并保持通知；可以点“启动服务”/“停止服务”。
2. 保持该应用的通知存活，再去 FCL 启动 Outlands。
3. 应用内自测会生成 `terrain_preview.png`、`result.txt`、`service.log`，位于 `/sdcard/Android/data/com.dsh.npud/files/`。

## 文件

- `npu-terrain-service.apk`：伴生 APK（包名 `com.dsh.npud`，53 MB，已装到手机）
- `rust/`：Rust JNI worker（ORT 1.29 load-dynamic + QNN 2.53 HTP v75，单会话缓存；64×64 输入与 15 通道条件；采样器为 Heun 二阶）；HTP 架构默认 75，非 SM8650 可在应用 files 目录放 `htp_arch` 文件（如 73）覆盖
- `app/`：Android 前台服务、TCP 协议、自测与预览（Java）
- `preview.png`、`app_result.txt`、`service.log`：本次真机验证输出
- `build.sh`：一次构建（cargo + javac + d8 + aapt2 + zipalign + 签名）

## 限制

- 仅 Android；PC 端 Outlands 可直接用 ONNX Runtime 的 CPU/GPU 后端，不需要这个 APK。
- 服务保持运行依赖前台服务通知。HyperOS 的后台策略可能杀掉进程；服务返回 `START_STICKY`，被杀后会尝试重启，但模组连不上时要把错误显示给玩家。
- 目前没有开机自启；也没有模组侧的“服务未启动”自动拉起。下一步的 Outlands 模组会补上连接失败提示与重试。
- 默认监控不依赖 root；系统级频率/CDSP 活跃率仍是可选项，需要 root 与 debugfs。没有 root 时只能看到本服务自己的 NPU 推理统计。
- 模型是 64×64、base 16、15 通道群系/气候条件的 tiny flow-matching UNet（156,129 参数），当前权重是离屏 3072 张数据训练的 `cond4_v3_ckpt_2000.pt` raw（softknee、amp=18、群系标签已修正）；`diff_terrain.onnx` 是展开 16 步 Heun 并包含 softknee 反解的采样图（6.8 MB，输入 `noise`/`cond`，输出 `height`），Rust 侧不再做逐步 Euler/Heun 循环ONNX 输入 cond 形状为 `[1,15,64,64]`。
