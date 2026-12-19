# 贡献指南

这个仓库不要求会 Rust。Rust 只承担计算内核（`native/fx`），
Java 侧是 21 个文件、约 4500 行，模组功能、配置、选项页、兼容处理、文档都在那里。
两条贡献路径互不阻塞。

## Java 路径（不需要 Rust、不需要 NDK）

需要：JDK 25、JDK 8（MC 1.12.2 的编译 toolchain）、Gradle 由 wrapper 自带。

```
JAVA_HOME=<jdk25> JAVA8_HOME=<jdk8> ./gradlew build
python3 scripts/check-jni.py          # 或 ./gradlew checkJniBoundary
```

可以改：`src/framework/java/actrt/`（框架）、
`src/main/resources/`（兼容包、`mcmod.info`、语言文件）、`docs/`、`scripts/`。

提交前必须满足：

1. `./gradlew build` 通过。仓库里带着预编译的 `.so`，不装 Rust 也能出 jar。
2. `python3 scripts/check-jni.py` 输出 `JNI boundary intact.`。

## 不能做的三件事（只有 Rust 路径可以）

1. 重命名 `native` 方法。JNI 符号由包名 + 类名 + 方法名拼成，改名会让 `.so` 找不到入口，
   运行到第一帧才抛 `UnsatisfiedLinkError`。
2. 移动 `actrt.NativeBridge` 这两个类或改它们的包名。
3. 删除或改变 `native` 方法的参数个数与类型顺序。

前两条由 `scripts/check-jni.py` 拦住；第三条需要人工看，改动这类签名时在 PR 里说明。

## Rust 路径

需要：`rustup`、`aarch64-linux-android` target、Android NDK 的 clang、`glslangValidator`。
本机（arm64 Linux）产不出 `.so`，产物在 x86_64 的 CI 上构建：

```
./scripts/build-native.sh    # shader -> SPIR-V -> 两个 .so -> src/main/resources/assets/
cargo check --workspace --manifest-path native/Cargo.toml
```

改 Rust 的 PR 必须同时更新仓库里的 `.so`（由 CI 产出并提交到 release 分支），否则 Java 侧
拿到的是旧内核。只改注释和 shader 也要说明是否重新编译。

## CI 检查什么

`.github/workflows/build.yml` 有三个 job：

| job | 触发 | 内容 |
|---|---|---|
| `native-check` | 每次 push 与 PR | `cargo check` 两个目标（host、`aarch64-linux-android`）、编译全部 shader、校验内置两个 `.so` 是 aarch64 ELF、跑 JNI 符号检查 |
| `mod-build` | 每次 push 与 PR，依赖 `native-check` | JDK 25 跑 `./gradlew build checkJniBoundary`、校验 jar 布局与 `mcmod.info`、校验 Gradle/`@Mod`/`mcmod.info` 三处版本一致、上传 jar |
| `native-build` | 只在 push 到 main 与手动触发 | 用 runner 自带的 NDK 真正产出两个 `.so` 并作为工件上传 |

PR 只需要过前两个 job，不需要装 Rust 或 NDK。`native-build` 只在合并后跑，产物是发布时替换进 jar 的原生库。

## 边界规则

1. 框架类只依赖 `actrt.*` 与 Minecraft/Forge/LWJGL，不引用其它业务包，保证能被抽走单独使用。
2. 新增性能热点优先写进 `native/fx`，通过窄接口暴露给 Java；Java 侧保留 Minecraft 对象遍历、
   GL 状态和事件接线。判断标准是这段代码是否需要 Minecraft 的类型：需要就留在 Java。
3. 合成 jar 里只有一个模组容器（`actrt`）。框架的计算管线通过 `fw.FrameworkMod.install()` 显式启动。

## 语言约定

- 仓库以中文为主：文档、注释、提交信息、issue 模板一律用简体中文。
- 代码标识符、类名、方法名、配置键、路径、日志格式串保持英文，不要翻译。第三方 API 名称、
  Vulkan 常量、JNI 符号按原样书写。
- 引用上游英文原文（日志、报错、协议字段）时保留原文，可在其后用括号补充中文说明。

## 代码与文档

- 不引入新的第三方依赖，除非在 PR 里说明体积与许可证。
- 修复渲染问题的 PR 附上复现场景：光影包、分辨率、渲染距离、相关模组，以及 `/actrt fw` 的自检输出
  生成的 `config/actrt-report.json`。
- 提交信息用 `type(scope): description`，例如 `fix(scene): correct masked plant quads`。

## 质量检查

提交前请按 [`docs/QUALITY.md`](docs/QUALITY.md) 的六层检查走一遍：编译门禁 → 契约检查 → 静态检查 → 运行期断言 → 数值探针 → 回归清单。
