#!/usr/bin/env python3
"""检查 26.4.1 分支所有着色器与 Rust 描述符/推送常量契约是否一致。

GLSL 里的 `layout(binding = N)` 与 `native/fx/src/lib.rs` 里
`DescriptorSetLayoutBinding::binding(N)` 只要有一处对不上，运行时表现可能是
“着色器读到别的缓冲区”或设备创建失败，且很难从画面定位。

同时检查每个 compute 着色器的推送常量不超过 pipeline layout 声明的 128 字节，
以及 compose.frag 的推送常量正好是 compose pipeline layout 的 16 字节。

用法：python3 scripts/check-shader-layout.py
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SHADER_DIR = ROOT / 'native/fx/shaders'
FX_RS = ROOT / 'native/fx/src/lib.rs'

BINDING_RE = re.compile(r'layout\s*\([^)]*binding\s*=\s*(\d+)')
RUST_BINDING_RE = re.compile(r'\.binding\((\d+)\)')
PUSH_SIZE_RE = re.compile(r'\.size\((\d+)\)')

# GLSL 类型到字节数（当前项目用到的类型；新增类型时同步扩展）
TYPE_SIZE = {
    'float': 4, 'int': 4, 'uint': 4, 'bool': 4,
    'vec2': 8, 'vec3': 12, 'vec4': 16,
    'ivec2': 8, 'ivec3': 12, 'ivec4': 16,
    'uvec2': 8, 'uvec3': 12, 'uvec4': 16,
    'mat4': 64,
}


def shader_bindings(path):
    text = path.read_text(encoding='utf-8')
    return sorted(int(x) for x in BINDING_RE.findall(text))


def rust_bindings(path):
    text = path.read_text(encoding='utf-8')
    return sorted(int(x) for x in RUST_BINDING_RE.findall(text))


def rust_push_sizes(path):
    text = path.read_text(encoding='utf-8')
    return [int(x) for x in PUSH_SIZE_RE.findall(text)]


def push_constant_size(path):
    """解析 `layout(push_constant) uniform PC { ... }` 的字段总大小（按 std430 字段顺序相加；
    项目内各 PC 字段都按 16 字节/自然对齐排布，这个求和与 glslang 的 std430 布局一致）。"""
    text = path.read_text(encoding='utf-8')
    m = re.search(r'layout\s*\(\s*push_constant\s*\)\s*uniform\s+\w+\s*\{(.*?)\}', text, re.S)
    if not m:
        return None
    total = 0
    for line in m.group(1).splitlines():
        line = line.split('//')[0].strip().rstrip(';')
        if not line or line.startswith('struct'):
            continue
        field = line.split()
        if len(field) < 2:
            continue
        t = field[0]
        if t not in TYPE_SIZE:
            raise SystemExit(f'{path.name}: 无法计算的推送常量类型 `{t}`，请扩展 TYPE_SIZE')
        total += TYPE_SIZE[t]
    return total


def main():
    failed = False
    rust = set(rust_bindings(FX_RS))
    push_sizes = rust_push_sizes(FX_RS)
    max_compute_push = max(push_sizes) if push_sizes else 128
    print(f'rust 声明的 binding: {sorted(rust)}；pipeline push 常量上限: {max_compute_push}')

    shaders = sorted(SHADER_DIR.glob('*.comp')) + sorted(SHADER_DIR.glob('*.vert')) + sorted(SHADER_DIR.glob('*.frag'))
    if not shaders:
        print('没有找到着色器文件')
        return 1
    for path in shaders:
        s = shader_bindings(path)
        if s and not set(s).issubset(rust):
            failed = True
            print(f'{path.name}: 使用了 lib.rs 未声明的 binding {sorted(set(s) - rust)}')
        pc = push_constant_size(path)
        if path.suffix == '.comp' and pc is not None and pc > max_compute_push:
            failed = True
            print(f'{path.name}: 推送常量 {pc} 字节 > pipeline layout {max_compute_push} 字节')
        if path.name == 'compose.frag' and pc != 16:
            failed = True
            print(f'{path.name}: 推送常量 {pc} 字节，compose pipeline layout 要求 16 字节')
        bind_txt = ','.join(map(str, s)) if s else '-'
        pc_txt = '-' if pc is None else str(pc)
        print(f'  {path.name}: binding=[{bind_txt}] push_constant={pc_txt}')

    if failed:
        print('shader/原生绑定契约被破坏：修好之前不要发布。')
        return 1
    print('shader 与原生绑定/推送常量契约一致。')
    return 0


if __name__ == '__main__':
    sys.exit(main())
