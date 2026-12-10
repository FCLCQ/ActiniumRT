# ActiniumRT

Minecraft 1.12.2 上的硬件光追阴影与 RTAO，基于 Vulkan `VK_KHR_ray_query`，运行在
Outlands 加载器与 Actinium 渲染栈之上。仓库同时包含支撑它的 GPU 计算框架。

使用 `ray_query` 而不是完整的 `ray_tracing_pipeline`：移动 GPU（Adreno、Mali）普遍只提供前者，
桌面级光追管线在手机上拿不到。

## 特性

- **太阳光追阴影**：主光线求可见表面，再从命中点向太阳打 1 到 8 根软阴影射线。太阳高度低于约
  20.5° 开始淡出、高于约 36.9° 全强度；下雨与雷雨按强度衰减；非主世界不投太阳阴影。
- **RTAO**：用主光线命中的三角面真实法线做半球采样，2 到 8 根短射线，强度 0 到 100%。
- **时域累积**：相机静止时与历史帧混合，静止 1 到 2 秒收敛；移动或转向时按历史差异阈值丢弃旧值。
- **点光源**：手持火把/灯笼、附近发光方块、掉落的发光物品都会照亮周围，并做射线遮挡，墙后有影子。
- **几何**：烘焙模型三角面（栅栏、楼梯、花、火把），实体按真实模型部件，玩家使用 `ModelPlayer`。
- **深度对齐**：内置极简 Iris 兼容光影包激活 deferred 管线，读取真实场景深度，方块不再盖住手与实体。
- **性能**：静态与动态 BLAS 分离，静态几何只在方块变化时重建；相机静止时隔帧追踪；无太阳且无
  AO、无点光源时整条 pass 跳过。
- **环境下限自检**：架构、`libvulkan.so`、临时目录、原生库、Iris、Actinium 逐项检查，缺失时自动
  关闭功能、把开关置灰、写出诊断报告，不影响游戏启动。

## 运行要求

- Minecraft 1.12.2，仅客户端，装进 `mods/`
- Outlands 加载器（运行需 JDK 25）与 [Actinium](https://github.com/Actinium-Dev/Actinium)
- 支持的系统与架构：**Android arm64、Linux x86_64、Windows x86_64**。三者都走 Vulkan，
  jar 内按 `arm64-v8a` / `linux-x86_64` / `windows-x86_64` 分目录放置原生库，运行时按
  `os.name` 与 `os.arch` 选择。Apple（macOS/iOS）与 Android x86 不在范围内：前者
  MoltenVK 未暴露 `VK_KHR_ray_query`，后者的 GPU 普遍无光追单元
- GPU 需支持四个 Vulkan 扩展：`VK_KHR_acceleration_structure`、`VK_KHR_ray_query`、
  `VK_KHR_buffer_device_address`、`VK_KHR_deferred_host_operations`，且对应特性
  （`accelerationStructure`、`rayQuery`、`bufferDeviceAddress`）为 true。
  **不要求特定 Vulkan 版本**：实例版本取驱动实际支持值（上限 1.3），能力只由扩展与特性判定。
  着色器按 SPIR-V 1.5（Vulkan 1.2 目标）编译，1.3 驱动同样接受
- 深度对齐需要 Iris 的 deferred 管线，模组会安装并选中内置兼容包；其他光影包不受支持

## 构建

```
JAVA_HOME=<jdk25> JAVA8_HOME=<jdk8> ./scripts/build-mod.sh   # jar -> build/libs/actrt-<版本>.jar
./scripts/build-native.sh                                   # 默认 android arm64
./scripts/build-native.sh x86_64-unknown-linux-gnu linux-x86_64
./scripts/build-native.sh x86_64-pc-windows-gnu windows-x86_64
python3 scripts/check-jni.py                                 # 校验 Java native 声明与 .so 导出符号一致
```

本地构建默认复用 Gradle daemon，改动后的一次增量构建约 4 秒（新起 JVM 约 15 秒）。首次构建需要
下载 1.12.2 的客户端与服务端 jar 并完成合并与重映射，约 10 分钟，之后走缓存。`--no-daemon` 或
`GRADLE_NO_DAEMON=1` 可强制单次进程，CI 就是这样跑的；清理常驻进程用 `./gradlew --stop`。

Gradle 用 JDK 25 运行；编译 MC 1.12.2 需要一个 Java 8 toolchain（重映射器与 1.12.2 工具链是
Java 8 时代的实现，产出字节码也面向 Java 8）。两者通过 `JAVA25_HOME` / `JAVA8_HOME` 传入，
缺失时 foojay 会尝试下载。

原生库只构建 `aarch64-linux-android`，需要 Android NDK 的 clang 链接器；`native/` 是 cargo
workspace，`cargo check --workspace` 可在普通桌面环境验证两个 crate。

## 反馈问题

不用截图。在游戏里执行：

```
/actrt report
```

会把当前状态写成 `config/actrt-report.json`，内容全部是数字与枚举：

| 字段 | 内容 |
|---|---|
| `capability` / `device` | 环境判定结果、GPU 型号、Vulkan 与驱动版本、光追扩展支持 |
| `config` | 生效的配置快照 |
| `scene` | 顶点数、静态版本号、光照网格格数、相机矩阵来源 |
| `frame` | 上一帧的场景构建与原生调用耗时、阴影纹理尺寸 |
| `shadowStats` | 可见度缓冲区的均值、最小值、暗像素占比与八段直方图 |
| `lightStats` | 点光源缓冲区的均值、最大值、有光像素占比 |
| `depth` | Iris 深度纹理编号、投影 near/far |
| `native` | 原生库加载状态、光照网格上传返回码与次数 |

配合 logcat 里 `ActiniumRT` 标签的日志，足以定位大部分渲染问题，且不依赖对画面的主观描述。

## 调试日志

原生侧默认只写 logcat（标签 `ActiniumRT`），不会在游戏目录生成文件。需要留存时设置环境变量
`ACTRT_LOG` 指向目标文件，例如：

```
ACTRT_LOG=/sdcard/actrt-native.log
```

逐帧耗时由配置项 `debugStats` 控制，Java 侧每 60 帧输出一次构建与原生耗时。

## 目录

```
src/framework/java/fw/            计算框架：Vulkan 设备、JNI 桥、颜色与深度捕获、兼容包安装
src/main/java/com/example/actrt/  光追本体：ray_query pass、场景几何、合成、选项页、配置、自检
native/rt                         libactrt.so，光追内核
native/fx                         libactfx.so，计算框架内核
src/main/resources/assets/        两个原生库与内置兼容包
scripts/                          native 构建、模组构建、JNI 边界检查
docs/                             架构、当前状态与问题记录
```

## 维护优先级

框架（`src/framework/java/fw/`、`native/fx/`）是**最高优先维护与优化对象**：它的价值与游戏版本
无关，可复用到任何需要 JNI + Vulkan compute 的场合。光追本体是框架的第一个消费者。稳定面、
新增效果步骤与回归要求见 [docs/framework-priority.md](docs/framework-priority.md)。

框架的实机验证：进游戏执行 `/actrt fw`，应输出 `loaded=true initRc=0 passes=N`。

## 设计边界

1. 框架（`fw.*`）不引用光追本体，可以被单独抽走；本体可以直接调用框架。
2. 计算管线不随模组自动启动，需要时调用 `fw.FrameworkMod.install()`。
3. 新增性能热点优先写进 `native/rt`，用窄接口暴露给 Java；Java 侧保留 Minecraft 对象遍历、GL
   状态与事件接线，保证其他模组开发者读得懂。

## 许可

MIT。第三方代码遵循各自原许可证，见 `LICENSE`。
