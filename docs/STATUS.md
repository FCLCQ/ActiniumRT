# 状态

当前版本 `0.1.0`，只有框架，不含具体效果实现。

## 实机验证（Adreno 750 / Android 16 / Vulkan 1.3.128 / 驱动 512.762.1）

`/actrt fw` 一次跑完下列链路，全部通过：

```
自检: buffer=0 upload=0 bind=0 tex=0/0/0 tex2=0/0/0 blas=0 inst=0/0 tlas=0
      bindAs=0 frame=0/0/0/0 gpuUs=6 outSum=64 wait=0 us=[6,2] val=0 checks=0 slots=3 live=29
```

| 链路 | 判据 |
|---|---|
| 设备 | `as=true rayQuery=true tsPeriod=52.08 tsCompute=true`，扩展 132 |
| 资源 | 缓冲创建/上传/绑定、纹理创建/上传/绑定（两种采样器）全部返回 0 |
| 加速结构 | BLAS（三角形汤）与 TLAS（单实例）构建成功，绑定成功 |
| 帧记录 | `beginFrame` / 两个 `framePass` / `endFrame` 全部返回 0，一次提交 |
| GPU 计时 | 两个通道各 11 μs 与 2 μs，`us=[11,2]` 与 `gpuUs` 一致 |
| 回读 | `outSum=64`（8×8 像素的 alpha 通道），`wait=0` 表示延迟读回取到了上一帧结果 |
| 泄漏 | 初始化后 `live0=0`；自检结束的存活句柄与保留资源数量一致 |
| 断言 | `checks=0`，四类状态机检查（帧嵌套、槽位复用、fence 状态、工作组为 0）均未触发 |

设备不提供 `VK_LAYER_KHRONOS_validation`（实测 `valEnv=1 valLayer=0`），因此校验层
在安卓上不可用，框架改以自带断言兜底，详见 `docs/debugging.md`。

## 修复记录

这一轮暴露并修掉四个状态生命周期问题，都在同一类：

1. 时间戳查询池从未重置，写入无效 → 每槽 32 个查询点分区重置；
2. 读回从 `flip` 反推槽位，取到的是刚提交未完成的那一帧 → 槽位改为显式传入；
3. 复用命令缓冲前没 `reset_command_buffer`，提交被驱动忽略 → 补上重置，并在提交后同步等 fence；
4. 自检把顶点缓冲绑到 binding 0（即输出缓冲），结果写进了别处 → BLAS 改用槽 3，槽位测试后移；
5. 延迟读回下连续两帧复用同一个命令缓冲，重置仍在执行的缓冲导致 GPU 挂起 → 命令缓冲
   改为每个读回槽位一份，`init()` 同时改为幂等。

## 未验证

- Linux x86_64 / Windows x86_64 桌面运行（原生库已构建，未实机跑过）
- 浮点直出 `setOutputFormat(1)`（接口就绪，无调用方）
- 长时间运行稳定性
- validation layer 实机验证（`ACTRT_VALIDATION=1`，接口就绪）

## 下一步

1. 在框架之上重写效果实现；
2. 开发构建开 `ACTRT_VALIDATION=1` 跑一局，确认驱动视角无违规；
3. 图形管线（画三角形）视调试需要决定。


## 加速结构调查（未结论）

在 Adreno 750 / Vulkan 1.3.128 / 驱动 512.762.1 上，`ray_query` 路径**不可用**。

### 现象

- `buildBlas` / `buildTlas` 均返回 0，诊断显示构建尺寸合理：
  BLAS 2176 字节（12 三角形）、TLAS 8709 字节（26 实例），顶点/索引/AS 设备地址全部非零
- 着色器确实执行（每个像素都写了标记），但 `ray_query` **永不命中**：
  命中 0 / 未命中 2304，`rayQueryProceedEXT` 直接返回无相交
- 重复运行探针会**挂起游戏**（GPU 侧无响应）

### 已排除（逐项实测）

| # | 假设 | 处理 | 结果 |
|---|---|---|---|
| 1 | 资源缓冲缺 `SHADER_DEVICE_ADDRESS` | 加该用法 | 无效 |
| 2 | TLAS 实例缓冲 DEVICE_LOCAL 不可映射 | 改 `HOST_VISIBLE` | 无效 |
| 3 | 无索引三角形不被驱动接受 | 合成 UINT32 索引 | 无效 |
| 4 | 描述符 binding 2 未写入 | 补写加速结构描述符 | 无效 |
| 5 | 重建后描述符指向旧句柄 | 绑定/重建后立即重写 | 无效 |
| 6 | 相机矩阵错误 | 改固定竖直射线 | 无效 |
| 7 | 场景过于复杂 | 简化为单平面单实例 | 无效 |

### 当前处置

`/actrt shadow` 已禁用，只打印说明，不再提交任何 Vulkan 工作，避免挂起。

### 下一步可选

1. **软件求交**：把三角形放进 storage buffer，着色器自行遍历求最近交点。
   不依赖加速结构与 `ray_query`，而 storage buffer 读写已验证可用（自检 `outSum=64`）。
2. **屏幕空间效果**（SSAO 等）先落地，RT 作为后续升级。

设备无 `VK_LAYER_KHRONOS_validation`（`valLayer=0`），`ray_query` 静默失败不产生任何
错误信息，缺少继续定位的手段；若将来有 validation layer 或可复现的桌面环境，应在此重查。

## 兼容性验证：Actinium beta-0.2.0

2026-12-13 实测，实例升级到 Actinium `beta-0.2.0` 后框架自检全绿：

```
框架: loaded=true initRc=0 passes=3 accel=1 rayQuery=1 live0=0
自检: buffer=0 upload=0 bind=0 tex=0/0/0 tex2=0/0/0 blas=0 inst=0/0 tlas=0
      bindAs=0 frame=0/0/0/0 gpuUs=13 outSum=64 wait=0 val=0 checks=0 norm=97 slots=3 live=27
```

`norm=97` 说明深度纹理 ID 仍能取到，反射链路未断。逐项核对 0.2.0 的二进制：

| 反射目标 | 状态 |
|---|---|
| `Iris.pipelineManager`（private static） | 存在 |
| `PipelineManager.getPipelineNullable()` | 存在 |
| `DeferredWorldRenderingPipeline.getRenderTargets()`（private） | 存在 |
| `RenderTargets.get(int)` / `getDepthTexture*()` | 存在 |
| `IRenderTargetExt.iris$getDepthTextureId()` | 存在 |
| `GLStateManager.glGetTexImage(…, ByteBuffer)` | 存在 |

0.2.0 中值得关注的新增：`feat(api): register third-party video options`（第三方可以把
自己的选项注册进 Actinium 的视频设置界面），以及 `feat(debugger)` 把调试产物隔离成
可选插件——方向与本框架"删掉 readbackDebug"的取舍一致。
