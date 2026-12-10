#!/usr/bin/env bash
# 为指定目标构建两个原生库并放进模组资源目录。API 只有 Vulkan，平台差异只在加载器名字。
#
# 用法：scripts/build-native.sh [目标三元组] [资源目录名]
#   默认 aarch64-linux-android arm64-v8a（安卓 arm64）
#   其他：x86_64-unknown-linux-gnu linux-x86_64
#         x86_64-pc-windows-gnu   windows-x86_64
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TARGET="${1:-aarch64-linux-android}"

case "$TARGET" in
    aarch64-linux-android) ABI="${2:-arm64-v8a}"; LIB_SUFFIX="so" ;;
    x86_64-unknown-linux-gnu|aarch64-unknown-linux-gnu) ABI="${2:-linux-x86_64}"; LIB_SUFFIX="so" ;;
    x86_64-pc-windows-gnu|x86_64-pc-windows-msvc) ABI="${2:-windows-x86_64}"; LIB_SUFFIX="dll" ;;
    *) echo "未知目标: $TARGET" >&2; exit 1 ;;
esac

command -v glslangValidator >/dev/null 2>&1 || {
    echo "找不到 glslangValidator（安装 glslang-tools 或 Vulkan SDK）" >&2
    exit 1
}
command -v cargo >/dev/null 2>&1 || { echo "找不到 cargo" >&2; exit 1; }

if ! test -d "$(rustc --print target-libdir --target "$TARGET" 2>/dev/null)"; then
    rustup target add "$TARGET"
fi

cd "$ROOT/native"
for f in rt/shaders/*.comp fx/shaders/*.comp; do
  glslangValidator -V --target-env vulkan1.2 -o "${f%.comp}.spv" "$f"
done

cargo build --release --target "$TARGET"

# cargo 的产物名固定为 libactrt.so / libactrt.dylib / actrt.dll，这里改成 Java 侧
# System.mapLibraryName("actrt") 期望的名字。
# 产物名：Unix 为 libactrt.so，Windows 的 cdylib 是 actrt.dll（没有 lib 前缀）。
if [ "$LIB_SUFFIX" = "dll" ]; then
    RT_SRC="actrt.dll"; FX_SRC="actfx.dll"
    RT_NAME="actrt.dll"; FX_NAME="actfx.dll"
else
    RT_SRC="libactrt.so"; FX_SRC="libactfx.so"
    RT_NAME="libactrt.so"; FX_NAME="libactfx.so"
fi
OUT="$ROOT/src/main/resources/assets"
mkdir -p "$OUT/actrt/native/$ABI" "$OUT/actfx/native/$ABI"
cp "target/$TARGET/release/$RT_SRC" "$OUT/actrt/native/$ABI/$RT_NAME"
cp "target/$TARGET/release/$FX_SRC" "$OUT/actfx/native/$ABI/$FX_NAME"
echo "done: $OUT/actrt/native/$ABI/$RT_NAME"
echo "done: $OUT/actfx/native/$ABI/$FX_NAME"
