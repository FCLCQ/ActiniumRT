#version 460 core
// 把效果缓冲（效果分辨率）双线性放大后输出。
// 阴影模式：缓冲里是标量阴影系数（RGB 相同），管线用乘法混合（dst * src）压暗被遮挡像素；
// 主射线调试模式（M1 pathtrace）：缓冲里是命中法线的可视化 RGB，管线用覆盖混合直接显示。
layout(binding = 0) readonly buffer OutBuf { vec4 outColor[]; } o;
layout(push_constant) uniform PC {
    ivec4 size;   // xy = 效果分辨率；zw = 主目标分辨率
} pc;
layout(location = 0) out vec4 fragColor;

vec3 fetchColor(ivec2 q, ivec2 esz) {
    q = clamp(q, ivec2(0), esz - ivec2(1));
    return o.outColor[q.y * esz.x + q.x].rgb;
}

void main() {
    ivec2 esz = pc.size.xy;
    ivec2 msz = pc.size.zw;
    if (esz.x <= 0 || esz.y <= 0 || msz.x <= 0 || msz.y <= 0) {
        fragColor = vec4(1.0);
        return;
    }
    vec2 coord = (vec2(gl_FragCoord.xy) + 0.5) * vec2(esz) / vec2(msz) - 0.5;
    ivec2 i0 = ivec2(floor(coord));
    vec2 t = fract(coord);
    vec3 v = mix(mix(fetchColor(i0, esz), fetchColor(i0 + ivec2(1, 0), esz), t.x),
                 mix(fetchColor(i0 + ivec2(0, 1), esz), fetchColor(i0 + ivec2(1, 1), esz), t.x), t.y);
    fragColor = vec4(v, 1.0);
}
