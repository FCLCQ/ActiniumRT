# actrt

actrt — a Fabric mod for Minecraft 26.4.1 (26.x line), scaffolded by minecraft-dev.


## 当前效果状态（26.4.1-Fabric）

- **默认**：硬件光追太阳阴影（真实方块模型 BLAS/TLAS、alpha 裁剪，半分辨率乘法遮罩），需要设备支持 `VK_KHR_ray_query` 与加速结构；不认识/缺能力时不启用，无软件回退。
- **M1**：全屏主射线（`pathtrace.comp`）已验证命中/法线/alpha 裁剪。
- **M2a（实验开关，已验证）**：在 `.minecraft` 根目录创建空文件 `actrt-pt-debug` 后启用：
  - 全屏主射线用 ray_query 查真实方块模型 TLAS，命中距离与主深度比对，只处理真实方块表面；实体/方块实体/手/天空保留原版画面；
  - sprite 烘焙 32×32 RGBA 纹理表，用于 alpha 裁剪、染色玻璃透射色和阴影判定；
  - 最终颜色 = 原版光栅颜色 × 光追阴影/透射系数：未被太阳遮挡的像素与原版逐像素一致，整体明暗/颜色不再偏；
  - 阴影射线到太阳：不透明像素挡住；染色玻璃按纹理颜色/alpha 累计 RGB 透射率并继续穿，只统计进入面，避免单格玻璃双面重复变黑；降低环境光占比并加少量透射色散射，让绿色草地上的彩色玻璃阴影可见；
  - 清玻璃仍走 alpha 镂空（框挡光、中间穿过）；
  - 局限：玻璃本体仍是原版半透明外观（无折射/高光/独立表面着色）；无环境遮蔽/间接光；不处理发光材质；动画贴图只取第一帧；阴影中透明玻璃后的实体可能被误处理；性能与 1200×540 主射线开销待进一步优化。
  - 删除 `actrt-pt-debug` 即恢复默认阴影效果。

## Build

```sh
# Windows
gradlew.bat build

# Linux / macOS
./gradlew build
```

The deployable jar is `build/libs/actrt-0.1.0.jar`.

## Install

Copy `build/libs/actrt-0.1.0.jar` into your Fabric server's `mods/` directory (or your client's) and restart.

## Notes

- 26.x 线用原生 fabric-loom（无 -remap）与 `implementation` 依赖配置；loom 默认官方映射，无独立映射行。
- 高版本分支随游戏最新版本命名：当前为 `26.4.1-Fabric`（每次游戏小版本更新时改名）。
- 26.x 生态仍在跟进中（2026-06 起的新线），第三方模组库可能滞后。

## Layout

- `src/main/java/actrt/Actrt.java` — mod entry point (ModInitializer.onInitialize + ClientModInitializer.onInitializeClient)
- `src/main/resources/fabric.mod.json` — mod metadata (`id`, `entrypoints`, `depends`)