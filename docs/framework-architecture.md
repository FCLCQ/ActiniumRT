# 框架架构

```
Minecraft 客户端线程
  RenderWorldLastEvent
    └─ ProjectionInfo.capture()                        // 世界投影的 near/far
  RenderGameOverlayEvent.Pre（GUI pass）
    └─ FrameworkMod.onOverlayPre
         ├─ CompatPack.ensureActive()                  // 仅世界首帧
         ├─ SceneCapture.capture()                     // 按效果分辨率捕获画面颜色
         ├─ DepthCapture.capture()                     // 按效果分辨率捕获 Iris 场景深度
         ├─ NativeBridge.render(pass, ..., scene, out, depth, depthW, depthH)  // JNI -> Rust
         │     └─ Vulkan：dispatch 计算 -> 回读 RGBA8
         └─ EffectComposite.upload() + draw()          // 走 Minecraft 的 GL 管线绘制
```

## 原生侧（`native/fx/src/lib.rs`）

* `Gpu::new()`：经 `dlopen` 打开系统 `libvulkan.so`，创建实例、物理/逻辑设备、计算队列与命令池。
* 计算管线：binding 0 为输出存储缓冲区，binding 3 为深度缓冲区，binding 1 为组合图像采样器，
  推送常量 `{ivec4 size; float time; int depthValid; int depthW; int depthH; int pad;}`（32 字节）。
* `render()`：GPU 缓冲区按需扩容（每像素 `vec4`，16 字节）；把深度切片上传到设备本地存储缓冲区
  （Java 没有深度时绑定一个只含一个 float 的零缓冲区）；以 `(w+7)/8` 分发，插入屏障，拷贝到
  host 可见缓冲区，把 float 转成 RGBA8，写入 Java 的直接缓冲区。

## 深度管线

真实场景深度只在 Iris 运行 deferred 管线时存在，框架分四步取到：

1. **解析**（`fw/DepthAccess`）：反射 `net.coderbot.iris.Iris.pipelineManager` 的
   `getPipelineNullable()`；类名以 `DeferredWorldRenderingPipeline` 结尾时调用 `getRenderTargets()`，
   优先 `getDepthTextureNoHand()`，其次 `getDepthTextureNoTranslucents()`。直接取 `getDepthTexture()`
   得到的纹理不可采样。字段与方法句柄按类缓存；任何异常、管线为空或固定管线模式都返回 0。
2. **捕获**（`fw/DepthCapture`）：用全屏 `#version 330 core` 着色器把该深度纹理采样到自有 FBO，
   分辨率与效果一致。支持时颜色附件用 `GL_R32F` 并按 `GL_RED`/`GL_FLOAT` 回读，否则用 `RGBA8`
   保存高低字节、在 CPU 解码。framebuffer 绑定、program、VAO、数组缓冲、激活纹理单元及其 2D 绑定、
   viewport 与相关开关都在退出时恢复。float 缓冲区按行主序、原点在左下，与原生输出网格一致。
3. **投影**（`fw/ProjectionInfo`）：`RenderWorldLastEvent` 阶段世界投影仍然绑定，对透视矩阵
   （`m11` 接近 -1）取 `near = m14/(m10-1)`、`far = m14/(m10+1)`；正交帧沿用默认值 0.05 / 256。
4. **上传**（`native/fx/src/lib.rs`）：float 缓冲区拷贝到 binding 3 的设备本地存储缓冲区
   （`readonly buffer DepthBuf { float depth[]; }`），由 `depthValid`/`depthW`/`depthH` 三个推送常量
   告知着色器。没有深度时绑定单 float 零缓冲区并把 `depthValid` 置 0。着色器侧用
   `native/fx/shaders/effect.comp` 中的 `sceneDepth(ivec2 p)`，`pass_vignette` 不读深度。

**兼容包。** 为了让 deferred 管线保持激活，框架内置 `assets/actrt/compat/actrt-compat.zip`：
一套最小的直通着色器，其 `composite.fsh` 引用 `depthtex1`/`depthtex2`，使 Iris 保留深度副本。
`preInit` 阶段 `CompatPack.install()` 把 zip 解压到 `<游戏目录>/shaderpacks/`，向
`<游戏目录>/config/shaders.properties` 写入 `shaderPack` 与 `enableShaders=true`，并通过
`Iris.irisConfig` 的 `setShaderPackName`、`setShadersEnabled` 更新运行中的配置。
`CompatPack.ensureActive()` 在第一个有世界的帧执行，若管线仍非 deferred 就调用一次
`Iris.loadShaderpack()`。`-Dactrt.noCompatPack=true` 可整体关闭；其他光影包不受支持，因为它们
未必暴露深度副本。

## JNI 约定

* Java 侧签名在 `src/framework/java/fw/NativeBridge.java`，原生符号形如
  `Java_fw_NativeBridge_<方法名>`。
* 缓冲区都是直接缓冲区（`BufferUtils.createByteBuffer`），原生侧用 `GetDirectBufferAddress`
  （JNI 函数表下标 230）取地址。`render` 的画面颜色、输出与可选深度都走这条路径
  （`depthW = depthH = 0` 表示没有深度）。
* 所有调用都在客户端线程执行，`Mutex` 保护 GPU 状态。

## Android 相关

* `.so` 解压到 `java.io.tmpdir`（应用私有目录），绝不写到 `/sdcard`。
* jar 内置 `assets/actrt/native/arm64-v8a/libactrt.so`。
* 原生设备来自**系统 Vulkan loader**（测试机为 Adreno），与游戏自身使用的 loader 相互独立。

## 为什么放在 GUI pass

在 `RenderGameOverlayEvent.Pre`（HUD 之前）绘制效果，可以复用 Minecraft 自己的 GL 状态处理
（`Tessellator` 与 `GlStateManager`），不必在世界渲染中途直接操作裸 GL；后者在模拟或重定向的
渲染器下会稳定地破坏状态。
