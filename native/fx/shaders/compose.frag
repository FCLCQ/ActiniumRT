#version 460 core
// 把阴影系数（效果分辨率）双线性放大后输出；管线用乘法混合（dst * src）叠到主颜色，
// 所以输出 1.0 的像素保持原样，只有被遮挡处会变暗。
layout(binding = 0) readonly buffer OutBuf { vec4 outColor[]; } o;
layout(push_constant) uniform PC {
    ivec4 size;   // xy = 效果分辨率；zw = 主目标分辨率
} pc;
layout(location = 0) out vec4 fragColor;

float fetchFactor(ivec2 q, ivec2 esz) {
    q = clamp(q, ivec2(0), esz - ivec2(1));
    return o.outColor[q.y * esz.x + q.x].r;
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
    float v = mix(mix(fetchFactor(i0, esz), fetchFactor(i0 + ivec2(1, 0), esz), t.x),
                  mix(fetchFactor(i0 + ivec2(0, 1), esz), fetchFactor(i0 + ivec2(1, 1), esz), t.x), t.y);
    fragColor = vec4(v, v, v, 1.0);
}
