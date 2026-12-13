# 框架维护等级：最高

本仓库有两个产品面，维护优先级不同：

| 面 | 位置 | 等级 | 说明 |
|---|---|---|---|
| 框架 | `src/framework/java/fw/`、`native/fx/` | **P0，最高** | 可复用的 Vulkan 计算基础设施，长期资产 |
| 效果实现 | 待重写，将并入 `src/framework/java/actrt/` 与 `native/fx/` | P1 | 框架的使用者 |

判断依据：本体的价值绑在 Minecraft 1.12.2 这一个版本上，框架的价值与游戏版本无关，可迁移到任何
需要"JNI + Vulkan compute + 结果合成"的场合。因此框架的接口、文档与回归测试优先于本体功能。

## 框架的稳定面（改动需谨慎）

框架对外只有两层约定，二者都由自动化守住：

1. **JNI 符号**：`fw.NativeBridge` 的六个 native 方法，符号名形如
   `Java_fw_NativeBridge_<方法名>`。`scripts/check-jni.py` 在 CI 里逐次比对，改名会立刻失败。
2. **原生绑定布局**：compute 管线的描述符与推送常量，见下表。改这里等于改框架的对外 ABI。

| API | 作用 |
|---|---|---|
| `init()` / `shutdown()` | 建设备 / 销毁全部 Vulkan 对象 |
| `registerPass(ByteBuffer spv, int size)` | 注册一个 compute 通道，返回通道号 |
| `clearPasses()` | 清空注册表并销毁对应管线与模块 |
| `render(pass, w, h, time, sceneW, sceneH, scene, depth, depthW, depthH, out)` | 跑一帧，结果写入 `out` |
| `passCount()` | 通道数量 |
| `liveHandles()` | 创建与销毁的 Vulkan 句柄差，泄漏自检 |
| `deviceInfo()` | 设备名、厂商、API 版本、类型、驱动版本、特性 |
| `lastTimings()` | 高 32 位 dispatch 微秒，低 32 位提交与检查微秒 |
| `validationEnabled()` / `validationLog()` | 是否启用 validation layer 与最近的消息 |
| `readbackDebug()` | 读回链路内部状态（排障用） |
| `createBuffer(id, size)` | 创建通用存储缓冲，可读写、可从 CPU 上传 |
| `uploadBuffer(id, ByteBuffer, size)` | 覆盖写入缓冲内容 |
| `bindBuffer(slot, id)` | 把缓冲接到通道的 binding 0 或 binding 3；0 恢复默认 |
| `createTexture(id, w, h, format, filter, wrap)` | 创建输入纹理；format 0 = RGBA8、1 = RGBA16F；filter 0 = 最近邻、1 = 线性；wrap 0 = clamp、1 = repeat |
| `uploadTexture(id, ByteBuffer, size)` | 上传纹理内容，内部走 staging + 屏障 |
| `bindTexture(id)` | 把纹理接到 binding 1；0 恢复场景色 |
| `setOutputFormat(format)` | 0 = RGBA8（每像素 4 字节），1 = RGBA32F（每像素 16 字节原始浮点） |
| `outBytes(w, h, format)` | 按格式算出调用方应分配的 out 字节数 |
| `hasAccel()` / `hasRayQuery()` | 设备是否启用了加速结构与 ray_query |
| `buildBlas(id, vertexBufferId, vertexCount)` | 用缓冲里的三角形汤构建底层加速结构 |
| `buildTlas(id, instanceBufferId, instanceCount)` | 构建顶层加速结构；实例缓冲每项 13 个 float：`[blasId, 3x4 变换]` |
| `bindAccel(id)` | 把加速结构接到 binding 2；0 解绑 |

加速结构是可选项：设备缺 `VK_KHR_acceleration_structure`、`buffer_device_address`、
`deferred_host_operations` 任一，或特性查询不通过时，框架不启用这些扩展、`as_loader`
为 None，`hasAccel()` 返回 0，纯 compute 路径完全不受影响。

`render()` 只提交一次、只等一个 fence；结果延迟一帧交付（帧首用 `vkGetFenceStatus`
非阻塞检查上一帧），后处理允许这种延迟，因此没有画质代价。

描述符数组：`binding 0` 与 `binding 1` 各有 4 个槽位，`bindBuffer(slot, id)` /
`bindTexture(slot, id)` 按槽位绑定；未绑定的槽回落到输出缓冲与场景图，着色器里任何槽位都
有合法对象。推送常量范围 128 字节（当前只写前 32 字节）。

| binding | 用途 |
|---|---|
| 0 | 输出存储缓冲区（每像素 `vec4`，16 字节） |
| 1 | 场景颜色（组合图像采样器） |
| 3 | 深度存储缓冲区（`float`，可选） |

推送常量 32 字节：`{ivec4 size; float time; int depthValid; int depthW; int depthH; int pad;}`。

## 新增效果的步骤

1. 写 shader 到 `native/fx/shaders/<name>.comp`，编译目标 `vulkan1.2`；
2. 在 `NativeBridge` 侧不改任何签名，通过 `registerPass(spirv, size)` 注册；
3. Java 侧调用 `FrameworkMod.install()` 才会注册渲染事件，否则只加载库不绘制；
4. 改了 binding 或推送常量，必须同步更新本文件与 `scripts/check-jni.py` 的预期。

## 当前状态与优化方向

- `FrameworkMod` 目前没有任何调用点，被加载但不绘制：这是刻意保留的休眠状态，避免影响光追本体。
  `/actrt fw` 命令会加载库、初始化设备并打印内置 pass 数量，用来确认框架在真实设备上可用。
- 已知的性能边界：读回为同步 `glReadPixels`（深度）与双缓冲 PBO（颜色），每帧仍有一次 CPU 拷贝。
  优化顺序：共享纹理（需要 GL/Vulkan 互操作）→ 异步两帧延迟回读 → 降低效果分辨率。
- 未实现：多队列并行、专用传输队列、管线缓存预生成（已有持久化缓存，但首帧仍会编译）。

## 回归要求

框架的每次改动必须同时满足：

1. `cargo check --workspace`；
2. `./scripts/build-mod.sh` 通过；
3. `python3 scripts/check-jni.py` 输出 `JNI boundary intact.`；
4. 在真实设备上执行一次 `/actrt fw`，`initRc=0` 且 `passes` 与内置 shader 数量一致。
