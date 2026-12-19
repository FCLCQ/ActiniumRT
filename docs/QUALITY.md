# 代码质量清单

目标：让错误尽早暴露，而不是靠“写得小心”。分六层，越靠前越便宜。

## 1. 编译门禁

- `cargo check --workspace`（native/Cargo.toml），CI 已跑
- `./gradlew build`（JDK 25 + JDK 8 toolchain）
- 着色器：`glslangValidator -V --target-env vulkan1.2`，CI 已跑
- 改动涉及原生库 → 必须等 CI 回写 `.so`，再拉回重新 `gradlew build`

## 2. 契约检查

- `python3 scripts/check-jni.py`：Java `native` 声明 ↔ `.so` 导出符号
  **注意：它只比对符号名，不比对参数个数与类型——新增/修改参数必须手动核对**
- `python3 scripts/check-shader-layout.py`：着色器绑定布局与描述符约定
- 改了 JNI 签名或着色器 → 两项都跑

## 3. 静态检查

- `cargo clippy --workspace -- -D warnings`
- 纯逻辑（矩阵/布局/解析）加 `cargo test`
- 提交前过一遍清单（见下）

## 4. 运行期断言

- `note_check()` / `checkLog()`：状态机违规计数，`/actrt fw` 输出 `checks=`
- 能力门禁：缺扩展/特性自动降级，不崩
- 帧状态机：`frame_open`、`pending`、`frame_passes` 边界都要考虑“0 通道”“上一帧未完成”等情况

## 5. 数值探针（必须有读数，不看“看起来对”）

- `/actrt fw`：框架自检（缓冲、纹理、BLAS/TLAS、帧、泄漏）
- `/actrt shadow run`：光追探针（命中/遮挡/距离）
- 26.4 线：`actrt-game.txt`、`actrt-depth.txt`、`actrt-device.txt`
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
