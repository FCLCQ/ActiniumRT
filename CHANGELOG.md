# Changelog

## 0.1.0

首个版本。Minecraft 1.12.2 客户端模组，基于 Vulkan `VK_KHR_ray_query` 做硬件光追阴影与 RTAO，
仓库内同时提供支撑它的 GPU 计算框架。

功能：

- 太阳光追阴影：1 到 8 根软阴影射线，太阳低于约 20.5° 淡出、高于约 36.9° 全强度，
  雨天与雷雨衰减，非主世界不投太阳阴影。
- RTAO：命中面真实法线做半球采样，2 到 8 根射线，强度可调，只在静态方块上生效。
- 时域累积：相机静止时与历史帧混合，移动时按差异阈值丢弃旧值。
- 点光源：手持光源、附近发光方块与掉落发光物品参与照明，并做射线遮挡。
- 几何：烘焙模型三角面、实体真实模型部件、`ModelPlayer` 玩家身体、液体整格与玻璃半透明双实例。
- 深度对齐：内置极简 Iris 兼容包，读取真实场景深度，按投影矩阵线性化后比较。
- 选项页：接入 Actinium 的 Reese's Sodium Options，改动即时生效并写回 `config/actrt.cfg`。
- 环境下限自检：架构、`libvulkan.so`、临时目录、原生库、Iris、Actinium 逐项检查；硬失败时自动
  关闭功能、把开关置灰并改写配置，写出 `config/actrt-diagnostics.txt`，不影响游戏启动。

修复：

- 原生日志不再无条件写入游戏实例根目录：只有设置 `ACTRT_LOG` 环境变量时才写文件，否则只进
  logcat。此前一次会话会在实例目录留下上万行、1 MB 以上的 `actrt-native.log`。
- 原生的每帧性能统计从每 30 帧一次降到每 300 帧一次；需要逐帧数据时用配置项 `debugStats`，
  Java 侧会输出构建与原生耗时。

工程：

- 框架与本体分为两个源码树与两个 Rust crate，编译打包成一个 jar，模组容器只有 `actrt`。
- `scripts/check-jni.py` 校验 Java 的 native 声明与 `.so` 导出符号一致，防止改名导致运行时
  `UnsatisfiedLinkError`。
- 仓库语言为简体中文；标识符、配置键、日志格式串、Vulkan 常量与 JNI 符号保留英文。
