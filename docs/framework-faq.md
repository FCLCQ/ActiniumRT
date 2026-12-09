# 框架常见问题

## 支持哪些 Minecraft / 加载器版本？

Minecraft 1.12.2 配 **Outlands** 加载器（测试基线 `2026.12.05`）。模组按 Outlands 的 MCP 映射编译，
其他 1.12.2 加载器未做测试。

## 模组加载了但没有任何效果

先看屏幕顶部的状态行：

* `actfx: native unavailable (...)`：`.so` 没能加载。Android 要求它位于应用私有目录，框架会把它
  解压到 `java.io.tmpdir`。换过 jar 之后请删掉缓存里的 `<应用缓存>/actfx-native/libactfx.so`，
  让新库重新解压。
* `actfx: init failed rc=N`：Vulkan 设备创建失败。确认设备提供计算队列，且 `libvulkan.so` 可加载。
* `actfx: effect failed rc=N`：逐帧调用失败，查 stderr 或 `ACTFX_LOG` 指定的文件。

## 自带玩法效果吗？

不带。这个仓库是框架，内置着色器只是一个占位用的后期调色。要写自己的效果，改
`native/fx/shaders/effect.comp`。

## 为什么效果分辨率低、开销大？

示例按半分辨率运行。`SceneCapture` 把画面 blit 进小 FBO，经双缓冲 PBO 回读，CPU 拿到的是上一帧，
因此不会每帧卡在 GPU 同步上。拷贝本身仍然存在：画面要作为缓冲区上传给计算管线。生产环境可以：

* 需要零拷贝时把画面留在 GPU 上（共享纹理或存储图像）；
* 计算 pass 跑半分辨率或四分之一分辨率；
* 相机静止时复用上一帧。

深度捕获每帧额外一次同步 `glReadPixels`（按效果分辨率），目前没有双缓冲的深度回读。

## 桌面端（Windows/Linux）能用吗？

Java 侧与平台无关，但原生库是为 Android arm64（`aarch64-linux-android`）构建的，并且 `dlopen`
的是 `libvulkan.so`。桌面移植需要换构建目标并另做加载器处理。

## 能和其他渲染器（Sodium/Iris/OptiFine）一起用吗？

框架只依赖 Minecraft 的事件（`RenderGameOverlayEvent.Pre`）和自己的一次 GL 纹理绘制，合成环节
原则上与渲染器无关。深度输入则绑定 Iris：需要它的 deferred 管线与内置兼容光影包。换成其他
渲染器或关闭光影时效果照常运行，只是 `depthValid = 0`。

## 怎样添加自己的绑定？

在 `native/fx/src/lib.rs` 里扩展描述符集布局（`binding` 数组与描述符池容量），补上对应的
`WriteDescriptorSet`，并在自己的着色器里声明该 binding。需要更多数据时从 Java 经
`NativeBridge.render(...)` 传直接缓冲区，JNI 侧用 `direct_addr()` 取地址。

## 许可

MIT。框架不含 Minecraft 或 Actinium 的代码。
