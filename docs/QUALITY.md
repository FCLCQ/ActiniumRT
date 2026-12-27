# 代码质量清单

目标：让错误尽早暴露，而不是靠“写得小心”。分六层，越靠前越便宜。

## 1. 编译门禁

- `cargo check --workspace`（native/Cargo.toml），CI 已跑
- `./gradlew build`（JDK 25；26.4.1 分支不需要 JDK 8）
- 着色器：`glslangValidator -V --target-env vulkan1.2` 编译全部 `*.comp`、`*.vert`、`*.frag`，CI 已跑
- 改动涉及原生库 → CI 会先构建 Java/检查、再回写 `.so`；本地验证前先拉回 `.so` 重新 `./gradlew build`

## 2. 契约检查

- `python3 scripts/check-jni.py`：Java `native` 声明（`src/main/java/actrt/NativeBridge.java`）↔ `.so` 导出符号
  **注意：它只比对符号名，不比对参数个数与类型——新增/修改参数必须手动核对**
- `python3 scripts/check-shader-layout.py`：检查**全部**着色器（含 `world_effect.comp`、`debug_probe.comp`、`shadow_probe.comp`、`compose.frag`）的绑定与推送常量
- 改了 JNI 签名或着色器 → 两项都跑

## 3. 静态检查

- `cargo clippy --workspace -- -D warnings`
- 纯逻辑（矩阵/布局/解析）加 `cargo test`
- 提交前过一遍清单（见下）

## 4. 运行期断言

- `note_check()` / `checkLog()`：状态机违规计数，`/actrt fw` 输出 `checks=`
- 能力门禁（严格）：必须同时验证物理设备扩展/BDA/AS/RQ 特性与 Renderpearl 实际 `enabledFeatures`；不满足时 `init` 返回 9 并给出 `initError()`，禁止进入光追渲染状态，也禁止软件回退
- 帧状态机：`frame_open`、`pending`、`frame_passes` 边界都要考虑“0 通道”“上一帧未完成”等情况

## 5. 数值探针（必须有读数，不看“看起来对”）

- 26.4.1 线是自动探针：`actrt-game.txt`（initRc/rtReady/initError/设备自检）、`actrt-depth.txt`、`actrt-device.txt`，以及日志里的 `[actrt]` 行
- 1.12.2 旧分支仍是 `/actrt fw`、`/actrt shadow run`
- 每次安装新 build 前删除旧的结果文件，避免读到陈旧数据

## 6. 回归清单（每修一个根因就留一条）

| # | 根因 | 怎么防 |
|---|---|---|
| 1 | 加速结构描述符缺 `descriptor_count(1)`（`WriteDescriptorSet` 默认 0，ash 不为 `push_next` 自动设） | 描述符写入后逐字段核对；带 AS 的改动必须看这条 |
| 2 | 资源缓冲用 HOST_VISIBLE 作 AS 构建输入 | 构建输入用 DEVICE_LOCAL + 暂存拷贝 |
| 3 | `frame_pass` 上限查 `pass_us.len()`（读回后变短） | 用常量 `QUERY_POOL_COUNT=64` |
| 4 | `read_slot` 对 0 通道帧仍带 `WAIT` 读查询 → 死锁 | `passes == 0` 直接返回 |
| 5 | GLES 上调 `glGetFloat(GL_MODELVIEW_MATRIX)`（毒指针崩溃） | 别在 GLES 用固定管线查询 |
| 6 | `glGetTexImage(FloatBuffer)` 不存在（GLSM 只有 ByteBuffer/IntBuffer） | 用 GLSM 支持的重载 |
| 7 | 异步回读复用命令缓冲导致 GPU 挂起 | 每槽独立命令缓冲 + 每帧 reset |
| 8 | 时间戳查询池未重置 / 读回槽位取错 | 按槽重置查询池范围；槽位显式传入 |
| 9 | 借用游戏设备时把 `has_as/has_rq` 写死为 true，没有核对物理设备/已启用特性 | Java 校验 `VulkanDevice.enabledFeatures.contains(requiredSet)`，原生校验物理设备扩展/特性；不满足返回 RT 错误码 9，不进入光追 |
| 10 | FeatureSet 只注入了 AS/RQ 扩展，没启用 BDA 特性 | 通过 `VK12_FEATURES_STRUCT` 的 `bufferDeviceAddress` 与 `VK_KHR_buffer_device_address` 扩展一起注入；用 enabledFeatures 核对 |
| 11 | 顶点/索引缓冲缺 `ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_KHR`；索引用 HOST_VISIBLE 当输入；scratch 地址未对齐 | 两种缓冲都加 build input usage；索引也走设备本地 + 暂存；scratch 按 `minAccelerationStructureScratchOffsetAlignment` 对齐 |
| 12 | 替换 BLAS 时立即销毁，旧 TLAS 仍引用旧 BLAS | 旧 BLAS 进入 retired 队列，新 TLAS 构建成功后再 `flushRetired()`（内部等待 GPU 空闲）销毁 |
| 13 | 没有 TLAS 时回退体素 DDA（伪装成光追结果） | 删除体素 DDA/形状表与 VoxelWorld；TLAS 未就绪时 EffectRunner 停止效果并明确报告原因 |

## 提交前清单

```
[ ] 改了 JNI 签名 → check-jni.py + 手动核对参数
[ ] 改了着色器绑定 → check-shader-layout.py
[ ] 改了 Vulkan 调用 → 逐字段核对（descriptor_count / range / usage / layout / stage mask）
[ ] 改了帧状态机 → /actrt fw、探针都跑一遍
[ ] 改了设备借用/特性注入 → 核对 enabledFeatures 与扩展名单
[ ] 写下这次改动的性能预算（射线数 / 分辨率 / 内存 / 每帧提交次数）
[ ] 删掉旧诊断输出文件
```

## 工作方法

- **一次改动只回答一个问题**：同时改多处会让验证失去意义（此前阴影排查的教训就是一次改一处、反复重启测试）
- **不接受“环境/驱动问题”作为结论**：先排除代码；设备事实要能复述（扩展名、特性集、返回码）
- 关键改动（设备创建、描述符、同步）请第二视角复核，专找“参数漏写 / 生命周期 / 同步”

## 参考资料与许可证边界

- 动工前先收集公开参考资料（论文、开源实现、官方文档、同类模组）
- 本项目为 MIT：**不能复制 GPL / LGPL / 无许可证项目的代码**，可以学习思路并独立实现
- 参考清单与来源记录在 `docs/STATUS.md`
