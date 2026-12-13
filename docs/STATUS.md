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
