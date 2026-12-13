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

0.1.0 只包含框架，不含任何效果。调试期的探针（阴影射线、附件读回）已全部移除，
命令面只剩 `/actrt`（状态）与 `/actrt fw`（自检）。

加速结构与 `ray_query` 在 Adreno 750 / 驱动 512.762.1 上**不可用**：
BLAS/TLAS 构建返回成功、尺寸与设备地址都正常，但查询恒不命中，重复运行会挂起 GPU。
七项假设（设备地址用法、内存类型、索引三角形、描述符写入、句柄生命周期、相机矩阵、
场景复杂度）逐一实测排除，设备又缺少 `VK_LAYER_KHRONOS_validation`，无法继续定位。
完整记录见 `docs/STATUS.md`。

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
