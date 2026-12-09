#!/usr/bin/env python3
"""检查 Java 里声明的每个 native 方法都存在于已发布的 .so 中，且 .so 没有导出 Java 侧
漏声明的符号。

不碰 Rust 的贡献者也会移动 Java 代码；这里守住唯一一个会在运行时静默失败（首帧
UnsatisfiedLinkError）、而 javac 抓不到的东西。

用法：python3 scripts/check-jni.py [--verbose]
两边集合不一致时返回 1。
"""
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

# （Java 类文件, 相对仓库根目录的原生库）
PAIRS = [
    ("src/main/java/com/example/actrt/RtNative.java",
     "src/main/resources/assets/actrt/native/arm64-v8a/libactrt.so"),
    ("src/framework/java/fw/NativeBridge.java",
     "src/main/resources/assets/actfx/native/arm64-v8a/libactfx.so"),
]

# native 声明，例如 `public static native int rtInit();`
NATIVE_RE = re.compile(r"\bnative\s+[\w.<>\[\]]+\s+(\w+)\s*\(")

# 注释里会出现 native 字样（例如「native effect library」），扫描前先剥掉注释：
# 这里一旦出现误报，整套检查就会被关掉。
BLOCK_COMMENT_RE = re.compile(r"/\*.*?\*/", re.S)
LINE_COMMENT_RE = re.compile(r"//[^\n]*")
STRING_RE = re.compile(r'"(?:\\.|[^"\\])*"')


def strip_non_code(text: str) -> str:
    text = BLOCK_COMMENT_RE.sub(" ", text)
    text = LINE_COMMENT_RE.sub(" ", text)
    return STRING_RE.sub('""', text)


def class_symbols(java: Path) -> set:
    text = strip_non_code(java.read_text(encoding="utf-8"))
    pkg = re.search(r"^\s*package\s+([\w.]+)\s*;", text, re.M)
    cls = re.search(r"\bclass\s+(\w+)", text)
    if not pkg or not cls:
        raise SystemExit(f"cannot determine package/class in {java}")
    prefix = "Java_" + (pkg.group(1) + "." + cls.group(1)).replace(".", "_") + "_"
    return {prefix + m.group(1) for m in NATIVE_RE.finditer(text)}


def so_symbols(so: Path) -> set:
    if not so.is_file():
        raise SystemExit(f"missing native library: {so}")
    out = subprocess.run(["nm", "-D", "--defined-only", str(so)],
                         capture_output=True, text=True, check=True).stdout
    found = set()
    for line in out.splitlines():
        for tok in line.split():
            if tok.startswith("Java_"):
                # 重载的 native 会追加 "__<签名>"；只比较基础名
                found.add(tok.split("__")[0])
    return found


def main() -> int:
    verbose = "--verbose" in sys.argv
    failed = False
    for java_rel, so_rel in PAIRS:
        declared = class_symbols(ROOT / java_rel)
        exported = so_symbols(ROOT / so_rel)
        missing = sorted(declared - exported)
        extra = sorted(exported - declared)
        status = "ok" if not missing and not extra else "MISMATCH"
        print(f"{so_rel.split('/')[-1]}: {len(declared)} declared, "
              f"{len(exported)} exported -> {status}")
        if missing:
            failed = True
            for s in missing:
                print(f"  missing in .so (Java declares it): {s}")
        if extra:
            failed = True
            for s in extra:
                print(f"  exported but no Java declaration: {s}")
        if verbose and not missing and not extra:
            for s in sorted(declared):
                print(f"  {s}")
    if failed:
        print("JNI boundary broken: rebuild the native library, or revert the Java rename.")
        return 1
    print("JNI boundary intact.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
