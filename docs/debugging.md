# 调试与取证

## `/actrt fw`

框架自检，一次跑完并回显每一步的返回码：

```
框架: loaded=true initRc=0 passes=2 accel=1 rayQuery=1 live0=0 dev=device=Adreno (TM) 750 ...
自检: buffer=0 upload=0 bind=0 tex=0/0/0 blas=0 inst=0/0 tlas=0 bindAs=0 live=13
```

| 字段 | 含义 |
|---|---|
| `initRc` | 设备创建结果，0 为成功 |
| `passes` | 已注册通道数 |
| `accel` / `rayQuery` | 设备是否启用加速结构与光追查询 |
| `live0` | 初始化后的存活句柄数，0 表示无泄漏 |
| `buffer/upload/bind` | 存储缓冲的创建、上传、绑定 |
| `tex` | 纹理的创建/上传/绑定 |
| `blas` / `inst` / `tlas` / `bindAs` | 加速结构构建链 |
| `live` | 自检结束时的存活句柄数，与自检保留的资源数量对应 |

返回码：0 成功、2 参数非法、3 资源创建失败、4 提交或上传失败、5 未初始化、
6 引用不存在、7 设备不支持加速结构、8 缓冲容量不足。

## 启动日志

```
[ActiniumRT] preInit loaded=true
[ActiniumRT] init rc=0 dev=device=... features=... as=true rayQuery=true
[ActiniumRT] command /actrt registered
```

## 运行时断言

设备通常不提供 `VK_LAYER_KHRONOS_validation`（实测 Adreno 750：`valEnv=1 valLayer=0`），
因此框架自带一组状态机断言，违反时计数并记录最近 8 条：

- `frame_begin` 时上一帧未 `endFrame`
- 复用仍处于 pending 的读回槽位
- 提交前 fence 仍处于 signaled（未被回收）
- `dispatch` 工作组为 0

`/actrt fw` 输出里的 `checks=` 就是断言结果，`checks=0` 表示没有违反约定。

## validation layer

开发期排查设置环境变量后重启游戏即可启用：

```
ACTRT_VALIDATION=1
```

启用后实例创建时加载 `VK_LAYER_KHRONOS_validation`，消息收集到环形缓冲（最多 32 条），
由 `validationEnabled()` 与 `validationLog()` 取回。`/actrt fw` 的输出会附上 `val=1`
以及最近的 validation 消息。

这一层能直接指出同步、布局与描述符错误——框架早期那四个状态生命周期问题，
在这个模式下会由驱动直接报出来，不用靠自检逐项试。

## 与 Actinium 调试栈对接

`deviceInfo()` 输出的格式与 Actinium 侧的设备描述一致，便于把两边日志对齐比较。
JGDT 与 `debug.capture` 需要 Actinium 的 DEBUG 构建，框架本身不依赖它们。
