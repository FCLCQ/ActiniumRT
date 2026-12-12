package com.example.actrt;

import net.minecraft.client.Minecraft;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.FloatBuffer;

/**
 * 光追点光源的加性全屏合成：{@code dst += lightTex}。
 *
 * <p>用自带的裁剪空间四边形绘制（与 {@link ShadowComposite} 相同），因此在
 * 第一人称手部阶段和 GUI 阶段都能工作，后者没有搭建 GUI 正交投影。
 */
public final class LightComposite {
    private static int prog, vao, vbo, tex, uTex;
    private static int shadowTex, uShadow, uGameDepth, uUseDepth, uNear, uFar;
    private static int texW, texH, shadowW, shadowH;
    private static byte[] pending;
    private static int pendingW, pendingH;
    private static boolean dirty, inited, logged, failed;

    private LightComposite() {}

    public static void queue(int w, int h, byte[] rgba) {
        pending = rgba;
        pendingW = w;
        pendingH = h;
        dirty = true;
    }

    /** 丢弃按世界创建的贴图。切换世界时调用，下一帧会重新创建。 */
    public static void reset() {
        // 真正释放 GL 对象：每次切换世界都会调用这里，
        // 过去旧贴图会在整个会话期间不断累积。
        try {
            if (tex != 0) GL11.glDeleteTextures(tex);
            if (shadowTex != 0) GL11.glDeleteTextures(shadowTex);
        } catch (Throwable ignored) {
        }
        tex = 0;
        texW = 0;
        texH = 0;
        shadowTex = 0;
        shadowW = 0;
        shadowH = 0;
        dirty = false;
        pending = null;
    }

    private static void init() {
        if (inited) return;
        inited = true;
        String vs = "#version 330 core\n"
                + "layout(location=0) in vec2 p;\n"
                + "out vec2 uv;\n"
                + "void main(){ uv = p*0.5+0.5; gl_Position = vec4(p,0.0,1.0); }\n";
        String fs = "#version 330 core\n"
                + "in vec2 uv; out vec4 c;\n"
                + "uniform sampler2D t;\n"
                + "uniform sampler2D sh;\n"
                + "uniform sampler2D gd;\n"
                + "uniform int useDepth;\n"
                + "uniform float nearPlane;\n"
                + "uniform float farPlane;\n"
                + "float lin(float d){ return (nearPlane*farPlane)/(farPlane - d*(farPlane-nearPlane)); }\n"
                + "void main(){\n"
                + "  vec3 l = texture(t, uv).rgb;\n"
                + "  if (useDepth == 1) {\n"
                + "    vec4 s = texture(sh, uv);\n"
                + "    float rtZ = (s.g * 65280.0 + s.b * 255.0) / 65535.0;\n"
                + "    float gZ = texture(gd, uv).r;\n"
                // 窗口深度是非线性的，同样的 0.001 差值在近处是厘米级，在远处则是米级。
                // 先像阴影合成那样把两侧都线性化，
                // 再使用相同的容差。
                + "    float rLin = lin(rtZ);\n"
                + "    if (lin(gZ) < rLin - max(0.05, rLin * 0.002)) l = vec3(0.0);\n"
                + "  }\n"
                + "  c = vec4(l, 1.0);\n"
                + "}\n";
        int v = compile(GL20.GL_VERTEX_SHADER, vs);
        int f = compile(GL20.GL_FRAGMENT_SHADER, fs);
        prog = GL20.glCreateProgram();
        GL20.glAttachShader(prog, v);
        GL20.glAttachShader(prog, f);
        GL20.glLinkProgram(prog);
        if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == 0) {
            throw new IllegalStateException("链接失败: " + GL20.glGetProgramInfoLog(prog));
        }
        GL20.glDeleteShader(v);
        GL20.glDeleteShader(f);
        uTex = GL20.glGetUniformLocation(prog, "t");
        uShadow = GL20.glGetUniformLocation(prog, "sh");
        uGameDepth = GL20.glGetUniformLocation(prog, "gd");
        uUseDepth = GL20.glGetUniformLocation(prog, "useDepth");
        uNear = GL20.glGetUniformLocation(prog, "nearPlane");
        uFar = GL20.glGetUniformLocation(prog, "farPlane");

        FloatBuffer quad = BufferUtils.createFloatBuffer(12);
        quad.put(new float[]{-1, -1, 1, -1, -1, 1, -1, 1, 1, -1, 1, 1}).flip();
        vao = GL30.glGenVertexArrays();
        GL30.glBindVertexArray(vao);
        vbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, quad, GL15.GL_STATIC_DRAW);
        GL20.glEnableVertexAttribArray(0);
        GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 8, 0);
        GL30.glBindVertexArray(0);

        ensureTexture();
        ensureShadowTexture();
    }

    private static void ensureShadowTexture() {
        if (shadowTex != 0) return;
        shadowTex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        shadowW = 0;
        shadowH = 0;
    }

    /** 上传阴影贴图（其 G/B 通道携带 RT 窗口深度）。 */
    public static void uploadShadow(int w, int h, byte[] rgba) {
        try {
            if (!inited) init();
            ensureShadowTexture();
            if (w != shadowW || h != shadowH) {
                shadowW = w;
                shadowH = h;
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (java.nio.ByteBuffer) null);
            }
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, w, h,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(rgba));
        } catch (Throwable ignored) {
        }
    }

    private static void ensureTexture() {
        if (tex != 0) return;
        tex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        texW = 0;
        texH = 0;
    }

    private static void upload(int w, int h, byte[] rgba) {
        ensureTexture();
        if (w != texW || h != texH) {
            texW = w;
            texH = h;
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (java.nio.ByteBuffer) null);
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, w, h,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(rgba));
    }

    public static void draw(int gameDepthTex, float nearPlane, float farPlane) {
        if (!RtConfig.dynamicLights || RtConfig.lightStrength <= 0) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.player == null) return;
        try {
            if (!inited) init();
            if (dirty && pending != null) {
                upload(pendingW, pendingH, pending);
                dirty = false;
            }
            if (tex == 0) return;

            boolean depthWas = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            boolean blendWas = GL11.glIsEnabled(GL11.GL_BLEND);
            int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            int prevSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
            int prevDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
            int prevSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
            int prevDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
            int prevEqRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
            int prevEqA = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
            int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            int prevTex0 = bindingOf(0), prevTex1 = bindingOf(1), prevTex2 = bindingOf(2);

            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL20.glUseProgram(prog);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
            GL20.glUniform1i(uTex, 0);
            boolean useDepth = gameDepthTex > 0 && shadowTex != 0;
            GL20.glUniform1i(uUseDepth, useDepth ? 1 : 0);
            GL20.glUniform1f(uNear, nearPlane);
            GL20.glUniform1f(uFar, farPlane);
            if (shadowTex != 0) {
                GL13.glActiveTexture(GL13.GL_TEXTURE1);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
                GL20.glUniform1i(uShadow, 1);
            }
            if (useDepth) {
                GL13.glActiveTexture(GL13.GL_TEXTURE2);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, gameDepthTex);
                GL20.glUniform1i(uGameDepth, 2);
            }
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glEnable(GL11.GL_BLEND);
            GL20.glBlendEquation(GL20.GL_FUNC_ADD);
            GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ONE);
            int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            GL30.glBindVertexArray(vao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 6);
            GL30.glBindVertexArray(prevVao);

            GL14.glBlendFuncSeparate(prevSrcRgb, prevDstRgb, prevSrcA, prevDstA);
            GL20.glBlendEquationSeparate(prevEqRgb, prevEqA);
            GL11.glDisable(GL11.GL_BLEND);
            if (depthWas) GL11.glEnable(GL11.GL_DEPTH_TEST);
            if (blendWas) GL11.glEnable(GL11.GL_BLEND);
            GL20.glUseProgram(prevProg);
            bindUnit(0, prevTex0);
            bindUnit(1, prevTex1);
            bindUnit(2, prevTex2);
            GL13.glActiveTexture(prevActive);

            if (!logged) {
                logged = true;
                int err = GL11.glGetError();
                System.out.println("[ActiniumRT] light composite: tex=" + tex + " "
                        + texW + "x" + texH + " glErr=0x" + Integer.toHexString(err));
            }
        } catch (Throwable t) {
            if (!failed) {
                failed = true;
                System.out.println("[ActiniumRT] light composite failed: " + t);
            }
        }
    }

    /** 最近一次点光源缓冲区的数值统计（按需计算，命令调用时才跑一遍）。 */
    public static String lastStats() {
        byte[] buf = pending;
        if (buf == null || pendingW <= 0 || pendingH <= 0) return "unavailable";
        int n = Math.min(buf.length / 4, pendingW * pendingH);
        long sum = 0;
        int max = 0, lit = 0;
        for (int i = 0; i < n; i++) {
            int r = buf[i * 4] & 0xFF, g = buf[i * 4 + 1] & 0xFF, bl = buf[i * 4 + 2] & 0xFF;
            int v = Math.max(r, Math.max(g, bl));
            sum += v;
            if (v > max) max = v;
            if (v > 8) lit++;
        }
        return String.format(java.util.Locale.US,
                "w=%d h=%d mean=%.1f max=%d litPct=%.1f", pendingW, pendingH,
                sum / (double) n, max, lit * 100.0 / n);
    }

    private static int bindingOf(int unit) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        int id = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        return id;
    }

    private static void bindUnit(int unit, int tex) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
    }

    private static int compile(int type, String src) {
        int s = GL20.glCreateShader(type);
        GL20.glShaderSource(s, src);
        GL20.glCompileShader(s);
        if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == 0) {
            throw new IllegalStateException(GL20.glGetShaderInfoLog(s));
        }
        return s;
    }
}
