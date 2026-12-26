#version 460 core
// 把 world_effect 的输出缓冲（效果分辨率）按主目标分辨率采样并写回主颜色。
// 目前是最近邻放大；以后可以换成双线性/时间超分。
layout(binding = 0) readonly buffer OutBuf { vec4 outColor[]; } o;
layout(push_constant) uniform PC {
    ivec4 size;   // xy = 效果分辨率；zw = 主目标分辨率
} pc;
layout(location = 0) out vec4 fragColor;

void main() {
    ivec2 esz = pc.size.xy;
    ivec2 msz = pc.size.zw;
    if (esz.x <= 0 || esz.y <= 0 || msz.x <= 0 || msz.y <= 0) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }
    ivec2 scr = ivec2(gl_FragCoord.xy);
    ivec2 ep = ivec2((vec2(scr) + 0.5) * vec2(esz) / vec2(msz));
    ep = clamp(ep, ivec2(0), esz - ivec2(1));
    fragColor = o.outColor[ep.y * esz.x + ep.x];
}
