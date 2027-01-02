# actrt

actrt — a Fabric mod for Minecraft 26.4.1 (26.x line), scaffolded by minecraft-dev.


## 当前效果状态（26.4.1-Fabric）

- **默认**：硬件光追太阳阴影（真实方块模型 BLAS/TLAS、alpha 裁剪，半分辨率乘法遮罩），需要设备支持 `VK_KHR_ray_query` 与加速结构；不认识/缺能力时不启用，无软件回退。
- **M1**：全屏主射线（`pathtrace.comp`）已验证命中/法线/alpha 裁剪；调试法线视图已让位给 M2a。
- **M2a（实验开关）**：在 `.minecraft` 根目录创建空文件 `actrt-pt-debug` 后启用：
  - 全屏主射线 + 真实贴图（sprite 烘焙 32×32 RGBA）+ 太阳直接光 + 半透明染色玻璃 RGB 透射；
  - 主射线命中距离与光栅深度比对，只替换真实方块表面；实体/方块实体/天空等保留光栅颜色；
  - 阴影射线遇到染色玻璃会累计颜色并继续穿过，形成带颜色的透射光；清玻璃仍走 alpha 镂空（框挡光、中间穿过）；
  - 局限：玻璃本体作为半透明层被近似成"带透射色的背景"，尚无折射/高光；无环境遮蔽/间接光；不处理发光材质；半透明玻璃后方的实体可能被错误替换；纹理只有 32×32 采样；性能待测。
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
