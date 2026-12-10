#!/usr/bin/env python3
"""检查 shader 与 Rust 侧的绑定契约是否一致。

GLSL 里的 `layout(binding = N)` 与 `rt.rs` 里 `DescriptorSetLayoutBinding::binding(N)`
只要有一处对不上，运行时表现是"着色器读到别的缓冲区"或者设备创建失败，
而且不会给出任何指向性的错误。视觉上看起来可能是"阴影方向奇怪"或"全黑"，
这类问题无法靠看画面定位，只能靠静态检查。

同时检查推送常量的总字节数：shader 的结构体必须正好等于 pipeline layout 声明的大小。

用法：python3 scripts/check-shader-layout.py
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SHADERS = [ROOT / 'native/rt/shaders/shadow.comp', ROOT / 'native/fx/shaders/effect.comp']
RT_RS = ROOT / 'native/rt/src/rt.rs'
FX_RS = ROOT / 'native/fx/src/lib.rs'

BINDING_RE = re.compile(r'layout\s*\(\s*binding\s*=\s*(\d+)\s*\)')
RUST_BINDING_RE = re.compile(r'\.binding\((\d+)\)')
PUSH_SIZE_RE = re.compile(r'\.size\((\d+)\)')

# GLSL 类型到字节数；只覆盖本项目用到的标量与向量/矩阵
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


def push_constant_size(path):
    """解析 `layout(push_constant) uniform PC { ... }` 的字段总大小。"""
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

    rt_shader = ROOT / 'native/rt/shaders/shadow.comp'
    shader = shader_bindings(rt_shader)
    rust = rust_bindings(RT_RS)
    if shader != rust:
        failed = True
        print('rt: binding 不一致')
        print('  shader:', shader)
        print('  rt.rs :', rust)
        only_shader = sorted(set(shader) - set(rust))
        only_rust = sorted(set(rust) - set(shader))
        if only_shader:
            print('  只在 shader 里声明:', only_shader)
        if only_rust:
            print('  只在 rt.rs 里声明:', only_rust)
    else:
        print(f'rt: binding 一致（0..{max(shader)}，共 {len(shader)} 个）')

    pc = push_constant_size(rt_shader)
    declared = [int(x) for x in PUSH_SIZE_RE.findall(RT_RS.read_text(encoding='utf-8'))]
    if pc is not None and declared:
        if pc not in declared:
            failed = True
            print(f'rt: 推送常量大小不一致 shader={pc} rt.rs={declared}')
        else:
            print(f'rt: 推送常量大小一致（{pc} 字节）')

    fx_shader = ROOT / 'native/fx/shaders/effect.comp'
    if fx_shader.is_file():
        s = shader_bindings(fx_shader)
        r = rust_bindings(FX_RS)
        if s and r and not set(s).issubset(set(r)):
            failed = True
            print('fx: shader 使用的 binding 在 lib.rs 里没有声明:', sorted(set(s) - set(r)))
        else:
            print(f'fx: binding 一致（{sorted(set(s))} 全部在 lib.rs 中声明）')

    if failed:
        print('shader/原生绑定契约被破坏：修好之前不要发布。')
        return 1
    print('shader 与原生绑定契约一致。')
    return 0


if __name__ == '__main__':
    sys.exit(main())
