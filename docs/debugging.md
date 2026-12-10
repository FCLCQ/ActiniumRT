# 调试与取证工具

视觉问题无法靠看截图定位，本模块的所有排障路径都围绕"拿数字"设计。

## 一、模组自带的取证手段

| 入口 | 输出 |
|---|---|
| `/actrt report` | `config/actrt-report.json`：环境判定、设备与驱动、配置、几何规模、上一帧耗时、可见度与点光源缓冲区的统计直方图、深度纹理编号 |
| `/actrt geom` | 准星所指方块在静态几何中的三角形数与六面分布，用于判断是否缺面 |
| `/actrt fw` | 框架原生库加载、设备初始化、内置 pass 数量 |
| `config/actrt-diagnostics.txt` | 启动时写一次，含原生探测文本（设备名、厂商、Vulkan 版本、驱动版本、扩展支持） |

这三条命令都在客户端线程执行，不需要改配置、不需要重启。

## 二、与 Actinium 调试栈（JGDT）对接

JGDT（`net.morphismmc.jgdt`）只在 Actinium 的 DEBUG 产物里存在，正式 jar 没有，因此
`RtJgdt` 全部走反射，类不存在时每个入口都是空操作。

已核对的签名（`javap` 于 jgdt 0.1.0）：

```
Profiler.zone(String) -> ProfileScope (AutoCloseable)
Profiler.mark(String)
Profiler.plot(String, long)
RenderDoc.enableVulkanImplicitLayer() -> boolean
```

接入点：

- `RtPass.renderShadowNow` 外层包 `Profiler.zone("actrt.pass")`，几何构建单独包一层
  `actrt.build`，在 Actinium 的 Tracy 时间轴上与地形、实体、合成的区间并列显示；
- 每次 pass 结束写以下数值指标（均为 long，单位微秒或计数）：

| 指标 | 含义 |
|---|---|
| `actrt.buildUs` | Java 侧场景几何构建耗时 |
| `actrt.nativeUs` | 原生调用总耗时（含 dispatch 与回读） |
| `actrt.frameUs` | 上面两项之和，即这一 pass 实际占用 |
| `actrt.dispatchUs` | 原生侧 compute 分发均值（`rtTimings()` 高 32 位） |
| `actrt.readbackUs` | 原生侧回读均值（`rtTimings()` 低 32 位） |
| `actrt.vertices` | 场景顶点数 |
| `actrt.lights` | 本帧点光源数量 |
| `actrt.gridCells` | 光照网格格数 |

- 光照网格上传成功时发一个离散标记 `actrt.gridUpload`，用于对照"卡顿是否发生在重建帧"；
- 依赖仓库：`https://repo.morphismmc.net/releases`，组 `net.morphismmc.jgdt`，
  模块 `profiler` / `renderdoc` / `tracy`（版本 `0.1.0`，tracy 为 `0.15.0-0.1.0`）。

## 三、Actinium 现场采集（debug.capture）

接口来自 Actinium 源码 `glsm/.../glsm/debug/capture`，已核对：

```
RenderCaptures.isActive()                     -> boolean
RenderCaptures.accepts(CaptureEvidence)       -> boolean
RenderCaptures.open(RenderSubject, String, long, boolean) -> CaptureScope
RenderCaptures.event(CaptureEvidence, String, Map, CaptureStackSite)
RenderSubject(Kind.PASS, Map)
CaptureEvidence.{STATE, STATE_CHANGES, STACKS, RESOURCES, PIXELS}
```

`RtCapture` 用反射接入（这些类只在 DEBUG 产物里存在）：

- 采集激活且监听 `STACKS` 时，为每个 RT pass 开一个 `CaptureScope`，主题为
  `RenderSubject(Kind.PASS, {mod=actrt})`，阶段名 `actrt`；
- 每个 pass 结束发一条 `actrt.pass` 事件，过程值为
  `buildUs / nativeUs / dispatchUs / readbackUs / vertices / lights`。

采集未激活时不构造任何对象，正式版每帧只多一次反射调用与一次 `isActive()`。

## 四、RenderDoc

启动参数加 `-Dactrt.renderdoc=true` 时，preInit 会在原生建 Vulkan 实例之前调用
`RenderDoc.enableVulkanImplicitLayer()`，让系统加载器在 `vkCreateInstance` 时挂上 RenderDoc 的层。
返回 false 表示本机没有找到 RenderDoc，不影响启动。

Android 上的抓帧依赖应用可调试。FCL 是正式签名的 APK，通常挂不上层；这条路径的价值在桌面。

## 五、rdc-cli（RenderDoc 抓帧转文本）

`rdc-cli` 把 `.rdc` 文件变成可用 `grep` / `jq` 处理的行文本：

```
rdc open frame.rdc
rdc draws | grep -i shadow | sort -k3 -rn | head
rdc shader 142 ps | grep -i depth
rdc diff before.rdc after.rdc --draws
```

它支持 Android 的远程抓帧（`rdc setup-renderdoc --android`、`rdc android setup`），前提同样是
RenderDoc 能在目标应用上加载层。拿到 `.rdc` 后，即使不能图形界面上看，也能靠文本比对两次改动。

## 六、minecraft-dev-mcp

`@dhjcomical/minecraft-dev-mcp` 提供 22 个工具：反编译 MC / 模组 jar、索引与搜索源码、
`analyze_mixin`、`validate_access_transformer`、`validate_access_widener`、映射查询。

它与渲染排障无关，价值在兼容层：例如 2026.12.10-2 上 Actinium 的 `MixinTextureUtil`
`@Overwrite` 目标消失这类问题，用 `analyze_mixin` 对 jar 跑一遍就能直接给出"目标成员不存在"。

## 七、当前缺口

- 没有自动化抓帧：抓到 `.rdc` 需要桌面环境或可调试构建；
- 没有像素级比对：改动前后的画面差异目前靠 `shadowStats` 的直方图间接比较；
- Actinium 的 `CaptureScope` / `CaptureEvidence`（`glsm/.../debug/capture/`）尚未接入，它能在
  一次抓帧里同时记录 GL 状态与 compute 时序，但属于 Actinium 内部 API，需要上游承诺稳定性。
