# 当前状态

版本 **0.1.0**。面向 Minecraft 1.12.2 + Outlands + Actinium，使用 Vulkan `VK_KHR_ray_query`。

框架在 `src/framework/java/fw/`，光追本体在 `src/main/java/com/example/actrt/`，两者编译打包为
一个 jar，模组容器只有 `actrt`。框架的计算管线通过 `fw.FrameworkMod.install()` 显式启动。

## 功能

- **太阳 RT 阴影**：主射线求可见表面 + 太阳软阴影（样本 1–8），太阳高度低于约 20.5° 开始淡出、
  高于约 36.9° 全强度（`SceneInput` 中 `(sy-0.35)/0.25`）；下雨/雷雨按 `getRainStrength` /
  `getThunderStrength` 衰减；非主世界不投太阳阴影。
- **RTAO**：主射线命中三角面的真实法线，半球 2–8 根短射线（默认 4），强度 0–100%（默认 60%）。
- **时间累积**：相机静止时历史权重 0.85，静止 1–2 秒收敛；相机移动/转向时按差异阈值丢弃旧值。
- **半透明双实例**：玻璃/冰/海晶灯/水/岩浆对主射线可见，对阴影/AO 射线透明。
- **几何**：baked model 三角面；实体按真实模型部件；玩家使用 `ModelPlayer`（0.9375 缩放）。
- **点光源**：手持光源、附近发光方块、掉落发光物品，支持射线遮挡。
- **深度对齐**：内置 Iris 兼容包，按投影矩阵线性化后比较深度。
- **环境下限自检**：见 `RtCapability`，硬失败时关闭功能并把选项置灰。
- **性能**：静态/动态 BLAS 分离，静态 BLAS 只在方块变化时重建（隔帧节流）；相机静止时隔帧追踪
  并复用纹理；无太阳、AO 与点光源时整条 RT 跳过；离开下载地形界面后 10/30 帧才启用。

配置：游戏内 **Reese's Sodium Options → Actinium RT** 页（即时生效并写回 cfg），或直接编辑
`config/actrt.cfg`。键与默认值见 [README](../README.md#特性)。

## 代码结构

| 文件 | 职责 |
|---|---|
| `fw/SceneCapture.java`、`fw/DepthCapture.java` | 场景颜色与 Iris 场景深度按效果分辨率捕获 |
| `fw/DepthAccess.java`、`fw/ProjectionInfo.java` | Iris 深度纹理解析、投影 near/far 捕获与线性化 |
| `fw/NativeBridge.java`、`fw/FrameworkMod.java` | 计算管线 JNI 桥与显式启动入口 `install()` |
| `src/main/java/com/example/actrt/ActiniumRt.java` | `@Mod` 入口：读配置、解压并加载 native、注册事件、环境自检 |
| `src/main/java/com/example/actrt/WorldRenderHook.java` | 渲染事件：第一人称在画手前合成，其余在 GUI pass 开头合成；方块变化时使几何失效 |
| `src/main/java/com/example/actrt/RtPass.java` | 每帧光追 pass：相机、场景几何、JNI 调用、结果入队 |
| `src/main/java/com/example/actrt/SceneInput.java` | 相机矩阵重建、太阳方向与强度 |
| `src/main/java/com/example/actrt/SceneGeometry.java` | baked model 三角面、静态/动态/半透明/只投影顶点组 |
| `src/main/java/com/example/actrt/RtCapability.java` | 环境下限检测、诊断报告、开关可用性判定 |
| `src/main/java/com/example/actrt/RtNative.java` | JNI 桥与 `.so` 解压/加载 |
| `src/main/java/com/example/actrt/ShadowComposite.java`、`LightComposite.java` | 阴影的乘法合成与点光源的加色合成 |
| `src/main/java/com/example/actrt/RtConfig.java` | `config/actrt.cfg` 读写（逐键容错） |
| `src/main/java/com/example/actrt/RtOptionsPage.java` | Actinium/Reese's Sodium Options 的 Actinium RT 页面 |
| `native/rt/src/rt.rs` | Vulkan 设备、BLAS/TLAS、compute 管线、回读 |
| `native/rt/src/lib.rs` | JNI 导出、场景构建入口 |
| `native/rt/shaders/shadow.comp` | 主射线 + 太阳阴影 + RTAO + 点光源 |

## 已知问题（非本模组）

- **Actinium/Angelica 告示牌 TESR 崩溃**：FFP 顶点着色器 attribute location 5/6 重叠；
- **调整窗口分辨率花屏**：Actinium/Outlands/Adreno 上游问题，禁用本模组仍复现；
- 玻璃/半透明表面不参与太阳压暗、AO 在玻璃面跳过（设计如此）；
- 液体表面用整格 AABB 近似；
- 历史缓冲在世界切换时不重置，依赖着色器里的差异阈值丢弃旧值；
- 每像素只有排序后前 4 个点光源计算遮挡射线，第 5 到第 8 个光源的光不投遮挡，属已知限制。

## 构建与验证

```bash
./scripts/build-native.sh                 # shaders/*.comp -> .so -> mod assets
JAVA_HOME=<jdk25> ./scripts/build-mod.sh  # mod jar -> build/libs/
python3 scripts/check-jni.py              # Java native 声明与 .so 导出符号
cargo check --workspace --manifest-path native/Cargo.toml
```

选项页通过反射接入 Actinium 内置的选项 API（模组元数据声明 `required-after:actinium`），构建不需要
Actinium jar，也不随包分发。
