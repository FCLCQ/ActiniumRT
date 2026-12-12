# 更新记录

## 0.1.0

首个版本，只有框架，不含具体效果。

### 框架

- Vulkan 设备管理：按支持情况启用加速结构与 ray_query，缺能力时降级为纯 compute
- 通道：`registerPass` / `clearPasses` / `passCount`，支持运行时热注册
- 提交：每帧只提交一次、只等一个 fence；读回延迟一帧，帧首用 `vkGetFenceStatus` 非阻塞检查
- 资源：通用存储缓冲（创建/上传/绑定）、输入纹理（RGBA8 / RGBA16F）
- 加速结构：`buildBlas`（三角形汤）与 `buildTlas`（实例缓冲，每项 13 个 float）
- 输出：RGBA8 或 RGBA32F 浮点直出；`outBytes` 按格式算缓冲大小
- 诊断：`deviceInfo` 设备与扩展摘要、`lastTimings` 分段耗时、`liveHandles` 泄漏计数
- 帧 API：`beginFrame` / `framePass` / `endFrame`，N 个通道记录进同一次提交
- GPU 计时：每个通道前后写入 `vkCmdWriteTimestamp`，`passTimings` 读回上一帧的微秒
- 自检：`/actrt fw` 一次跑完缓冲、纹理、BLAS/TLAS、绑定、帧记录与泄漏检查

### 工程

- CI 三目标交叉编译（Android arm64 / Linux x86_64 / Windows x86_64）并回写原生库
- `check-jni.py` 校验 Java 声明与 `.so` 导出符号一致
- `check-shader-layout.py` 校验 shader binding 与推送常量契约
