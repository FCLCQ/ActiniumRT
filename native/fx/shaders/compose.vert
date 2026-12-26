#version 460 core
// 全屏三角形：无顶点缓冲，位置由 gl_VertexIndex 生成（Vulkan NDC 直接输出）。
void main() {
    vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2) * 2.0 - 1.0;
    gl_Position = vec4(p, 0.0, 1.0);
}
