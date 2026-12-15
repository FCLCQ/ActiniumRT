# 更新记录

## 0.1.1-beta.1

修复光追加速结构的根因，`/actrt shadow` 探针在两个版本上验证通过。

### 修复

- **加速结构描述符缺 `descriptor_count(1)`**：`WriteDescriptorSet` 默认值为 0，
  ash 只对 `buffer_info`/`image_info` 自动设置，`push_next` 不会——那次写入被驱动忽略，
  binding 2 从未真正写入，`ray_query` 静默不命中。这是之前七项排查都没找到的根因
- 资源缓冲改 `DEVICE_LOCAL` + 暂存缓冲拷贝上传（与旧实现一致）
- 探针着色器 ray flags 对齐旧实现（flags=0 / `TerminateOnFirstHitEXT`，循环不调 confirm）
- 恢复 `/actrt shadow` 探针与第 4 个内置通道

### 验证

| 环境 | 命中 | 平均距离 |
|---|---|---|
| 26.4 Fabric / 官方 Qualcomm 驱动 | 2304/2304 | 9.80 |
| 1.12.2 Outlands / 官方 Qualcomm 驱动 | 2304/2304 | 6.7 |

两者都与几何预期一致。**官方驱动 `ray_query` 可用**，此前"驱动不支持"的判断是错的。

### 兼容性

- 已在 Actinium `beta-0.2.0` 上验证，反射接口全部存在
- 探针命令恢复：`/actrt shadow`

## 0.1.0

首个版本，只有框架，不含具体效果。

### 框架

- Vulkan 设备管理：按支持情况启用加速结构与 ray_query，缺能力时降级为纯 compute
- 通道：`registerPass` / `clearPasses` / `passCount`，支持运行时热注册
- 提交：每帧只提交一次、只等一个 fence；读回延迟一帧，帧首用 `vkGetFenceStatus` 非阻塞检查
- 资源：通用存储缓冲与输入纹理各 4 个槽位，按槽位绑定；纹理可选过滤与环绕模式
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
