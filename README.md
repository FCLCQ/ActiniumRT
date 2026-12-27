# ActiniumRT

Minecraft 1.12.2（Outlands + Actinium）上的 **Vulkan compute 效果框架**，含设备管理、加速结构、
多通道后处理与资源上传。具体效果（光追等）建立在此框架之上。

仓库缩写与包名均为 `actrt`。

## 框架能力

| 类别 | 接口 |
|---|---|
| 生命周期 | `init()` / `shutdown()` |
| 通道 | `registerPass(spv, size)` / `clearPasses()` / `passCount()` |
| 渲染 | `render(...)` / `setOutputFormat(0=RGBA8,1=RGBA32F)` / `outBytes(w,h,format)` |
| 缓冲 | `createBuffer(id,size)` / `uploadBuffer(id,buf,size)` / `bindBuffer(slot,id)` |
| 纹理 | `createTexture(id,w,h,format)` / `uploadTexture(...)` / `bindTexture(id)` |
| 加速结构 | `hasAccel()` / `hasRayQuery()` / `buildBlas(...)` / `buildTlas(...)` / `bindAccel(id)` |
| 诊断 | `deviceInfo()` / `lastTimings()` / `liveHandles()` |

提交语义：`render()` 每帧只提交一次、只等一个 fence，结果延迟一帧交付（帧首用
`vkGetFenceStatus` 非阻塞检查上一帧），后处理允许这种延迟，因此没有画质代价。

描述符布局：`0` 存储缓冲、`1` 纹理、`2` 加速结构、`3` 存储缓冲；推送常量 32 字节。

加速结构是可选项：设备缺相关扩展或特性时框架不启用它们，`hasAccel()` 返回 0，
纯 compute 路径不受影响。

## 实机自检

进游戏执行 `/actrt fw`：

```
框架: loaded=true initRc=0 passes=3 accel=1 rayQuery=1 live0=0 dev=device=Adreno (TM) 750 ...
自检: buffer=0 upload=0 bind=0 tex=0/0/0 tex2=0/0/0 blas=0 inst=0/0 tlas=0
      bindAs=0 frame=0/0/0/0 gpuUs=12 outSum=64 wait=0 val=0 checks=0 norm=95 slots=3 live=27
```

返回码全为 0 表示缓冲、纹理、BLAS、TLAS、绑定与泄漏检查都通过。

## 现状与已知限制

0.1.1 起，加速结构与 `ray_query` 已验证可用（官方 Qualcomm 驱动 / Adreno 750）：

| 环境 | 命中 | 平均距离 |
|---|---|---|
| 26.4 Fabric | 2304/2304 | 9.80（几何预期 10） |
| 1.12.2 Outlands | 2304/2304 | 6.7（几何预期 6.7） |
| 1.12.2 阴影 | 待真机验证 | 0.2.0 首次移植 |

此前的"驱动不支持 ray_query"结论是**误判**。真正原因是框架写入加速结构描述符时漏了
`descriptor_count(1)`：ash 只对 `buffer_info`/`image_info` 自动设置，`push_next` 不会，
默认值 0 时那次写入被驱动忽略，binding 2 从未真正写入。完整调查记录见 `docs/STATUS.md`。

**0.2.0 起包含硬件光追太阳阴影**（真实方块模型 BLAS/TLAS + `ray_query` + 纹理 alpha 裁剪）：

- 客户端 tick 从 `IBakedModel` 抽取真实渲染四边形，按 16³ 段建 BLAS、5×3×5 段建 TLAS；
- GUI 阶段用 Iris 深度重建世界坐标，向太阳发硬件光追阴影射线，结果以乘法混合叠到世界画面；
- 非不透明几何走 candidate 循环 + 32×32 alpha 掩码，树叶/植物/冰晶的阴影是实际轮廓；
- 不支持硬件光追（缺 accel/ray_query）时不启用效果，没有任何软件求交回退；
- 已知限制：染色玻璃目前按不透明处理（黑色阴影，后续材质阶段做 RGB 透射）；水/熔岩、实体、
  方块实体（箱子等）不进入 TLAS；远处（>64 格）不做阴影；单机/集成服方块变化靠 Break/Place
  事件刷新，联机服务器上的方块变化可能要等相机换段才刷新；本版本尚未在 1.12.2 真机验证。

命令面：`/actrt`（状态）、`/actrt fw`（自检）、`/actrt shadow run`（光追探针）。

## 构建

```
JAVA_HOME=<jdk25> JAVA8_HOME=<jdk8> ./scripts/build-mod.sh
```

产物：`build/libs/ActiniumRT-<version>.jar`（模组，含框架与原生库）。

原生库需交叉编译，脚本按平台选择工具链：

```
./scripts/build-native.sh aarch64-linux-android arm64-v8a
./scripts/build-native.sh x86_64-unknown-linux-gnu linux-x86_64
CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER=x86_64-w64-mingw32-gcc \
  ./scripts/build-native.sh x86_64-pc-windows-gnu windows-x86_64
```

## 校验

```
python3 scripts/check-jni.py            # Java 声明与 .so 导出符号一致
python3 scripts/check-shader-layout.py  # shader 与原生绑定契约一致
```

两条都由 CI 在原生库构建之后执行。

## 支持范围

Android arm64、Linux x86_64、Windows x86_64。Apple 平台因 MoltenVK 不提供 `ray_query` 排除；
Android x86 无可用硬件光追，同样排除。

## 文档

- [框架优先级与稳定面](docs/framework-priority.md)
- [架构说明](docs/framework-architecture.md)
- [常见问题](docs/framework-faq.md)
- [调试与取证](docs/debugging.md)
- [状态](docs/STATUS.md)
