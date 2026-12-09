#!/usr/bin/env bash
# 为 Android arm64 构建两个原生库并放进模组资源目录。
#   rt -> libactrt.so   光追本体
#   fx -> libactfx.so   计算框架
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

command -v glslangValidator >/dev/null 2>&1 || {
    echo "glslangValidator not found (install glslang-tools / the Vulkan SDK)" >&2
    exit 1
}
command -v cargo >/dev/null 2>&1 || {
    echo "cargo not found" >&2
    exit 1
}

if ! test -d "$(rustc --print target-libdir --target aarch64-linux-android 2>/dev/null)"; then
    command -v rustup >/dev/null 2>&1 && rustup target add aarch64-linux-android
fi

cd "$ROOT/native"

for f in rt/shaders/*.comp fx/shaders/*.comp; do
  glslangValidator -V --target-env vulkan1.3 -o "${f%.comp}.spv" "$f"
done

cargo build --release --target aarch64-linux-android

OUT="$ROOT/src/main/resources/assets"
mkdir -p "$OUT/actrt/native/arm64-v8a" "$OUT/actfx/native/arm64-v8a"
cp target/aarch64-linux-android/release/libactrt.so "$OUT/actrt/native/arm64-v8a/"
cp target/aarch64-linux-android/release/libactfx.so "$OUT/actfx/native/arm64-v8a/"
echo "done: $OUT/actrt/native/arm64-v8a/libactrt.so"
echo "done: $OUT/actfx/native/arm64-v8a/libactfx.so"
