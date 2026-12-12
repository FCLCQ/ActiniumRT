package actrt;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * 把 Iris 的场景深度纹理以特效分辨率渲染到自有 FBO，再按行优先 float 缓冲读回
 * （窗口空间深度，范围 0..1，原点在左下角）。
 *
 * <p>驱动支持时颜色附件使用 {@code GL_R32F}，否则改用打包的 {@code RGBA8} 路径，
 * 把深度存成高、低字节并在 CPU 上解码。
 *
 * <p>这里改动过的所有 GL 状态（帧缓冲绑定、program、VAO、活动纹理单元及其 2D 绑定、
 * 数组缓冲绑定、视口、相关的能力开关）都会先保存再恢复，因为本方法返回后其他模组和
 * Minecraft 自身还要继续绘制。
 */
public final class DepthCapture {
    private static int fbo, texture;
    private static int texW, texH;
    private static boolean packed;       // 当前附件使用 RGBA8 高、低字节
    private static boolean forcePacked;  // 运行时 R32F 失败 -> 改走打包路径
    private static boolean broken, warned;
    private static boolean available;
    private static boolean activeLogged;
    private static int lastTexture;

    private static int program, vao, vbo;
    private static int uDepthTex, uPacked;

    private static ByteBuffer floats;
    private static ByteBuffer packedBytes;
    private static final IntBuffer VIEWPORT = BufferUtils.createIntBuffer(4);

    private DepthCapture() {}

    /** 上一次 {@link #capture(int, int)} 产出了可用深度时为 true。 */
    public static boolean available() {
        return available;
    }

    /** Float32 深度缓冲（w*h，原点在左下角）。捕获成功后有效。 */
    public static ByteBuffer pixels() {
        return floats;
    }

    /** 上一次捕获尝试使用的 Iris 深度纹理 id（不可用时为 0）。 */
    public static int lastDepthTexture() {
        return lastTexture;
    }

    /**
     * 按 {@code w*h} 渲染并读回当前的 Iris 深度纹理。
     *
     * @return 还没有真实深度时返回 false（没有延迟管线、GL 不支持，
     *         或读回失败）
     */
    public static boolean capture(int w, int h) {
        if (broken || w <= 0 || h <= 0) {
            available = false;
            return false;
        }
        int depthTexture = DepthAccess.irisDepthTexture();
        if (depthTexture <= 0) {
            available = false;
            lastTexture = 0;
            return false;
        }
        lastTexture = depthTexture;
        if (!activeLogged) {
            activeLogged = true;
            FrameworkMod.LOG.info("real depth input active: iris depth texture={}", depthTexture);
        }

        // ---- 保存 GL 状态 ----
        int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevArrayBuffer = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int prevTex0;
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        VIEWPORT.clear();
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, VIEWPORT);
        boolean depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);

        try {
            ensureProgram();
            ensureTarget(w, h);
            if (fbo == 0) {
                available = false;
                return false;
            }
            drainErrors();

            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            GL11.glViewport(0, 0, w, h);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glDisable(GL11.GL_CULL_FACE);

            GL20.glUseProgram(program);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTexture);
            GL20.glUniform1i(uDepthTex, 0);
            GL20.glUniform1i(uPacked, packed ? 1 : 0);
            GL30.glBindVertexArray(vao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 6);
            GL30.glBindVertexArray(0);

            // 从同一个 FBO 的颜色附件读回。
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo);
            ByteBuffer out = ensurePixels(w, h);
            if (!packed) {
                out.clear();
                GL11.glReadPixels(0, 0, w, h, GL11.GL_RED, GL11.GL_FLOAT, out);
            } else {
                packedBytes.clear();
                GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, packedBytes);
                unpackPacked(w * h);
            }

            int err = GL11.glGetError();
            if (err != 0) {
                if (!packed && !forcePacked) {
                    // 不支持 float 颜色附件读回：切换到打包路径
                    forcePacked = true;
                    FrameworkMod.LOG.warn("depth readback (R32F) failed err={}, using packed RGBA8", err);
                } else if (!warned) {
                    warned = true;
                    FrameworkMod.LOG.warn("depth readback failed err={}", err);
                }
                available = false;
                return false;
            }
            floats.clear();
            floats.limit(w * h * 4);
            available = true;
            return true;
        } catch (Throwable t) {
            broken = true;
            FrameworkMod.LOG.warn("depth capture failed", t);
            available = false;
            return false;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
            GL11.glViewport(VIEWPORT.get(0), VIEWPORT.get(1), VIEWPORT.get(2), VIEWPORT.get(3));
            GL20.glUseProgram(prevProgram);
            GL30.glBindVertexArray(prevVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevArrayBuffer);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActive);
            setCap(GL11.GL_DEPTH_TEST, depthTest);
            setCap(GL11.GL_BLEND, blend);
            setCap(GL11.GL_SCISSOR_TEST, scissor);
            setCap(GL11.GL_CULL_FACE, cull);
        }
    }

    private static void drainErrors() {
        while (GL11.glGetError() != 0) {
            // 先丢弃其他渲染器残留的错误，再检测本方法自己产生的错误
        }
    }

    private static void setCap(int cap, boolean enabled) {
        if (enabled) GL11.glEnable(cap);
        else GL11.glDisable(cap);
    }

    private static void ensureProgram() {
        if (program != 0) return;
        String vs = "#version 330 core\n"
                + "layout(location = 0) in vec2 p;\n"
                + "out vec2 uv;\n"
                + "void main() { uv = p * 0.5 + 0.5; gl_Position = vec4(p, 0.0, 1.0); }\n";
        String fs = "#version 330 core\n"
                + "in vec2 uv;\n"
                + "out vec4 c;\n"
                + "uniform sampler2D depthTex;\n"
                + "uniform int depthPacked;\n"
                + "void main() {\n"
                + "  float d = texture(depthTex, uv).r;\n"
                + "  if (depthPacked == 1) {\n"
                + "    float v = floor(d * 65535.0 + 0.5);\n"
                + "    float hi = floor(v / 256.0);\n"
                + "    float lo = v - hi * 256.0;\n"
                + "    c = vec4(hi / 255.0, lo / 255.0, 0.0, 1.0);\n"
                + "  } else {\n"
                + "    c = vec4(d, 0.0, 0.0, 1.0);\n"
                + "  }\n"
                + "}\n";
        int v = compile(GL20.GL_VERTEX_SHADER, vs);
        int f = compile(GL20.GL_FRAGMENT_SHADER, fs);
        int p = GL20.glCreateProgram();
        GL20.glAttachShader(p, v);
        GL20.glAttachShader(p, f);
        GL20.glLinkProgram(p);
        GL20.glDeleteShader(v);
        GL20.glDeleteShader(f);
        if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == 0) {
            String log = GL20.glGetProgramInfoLog(p);
            GL20.glDeleteProgram(p);
            throw new IllegalStateException("depth capture program: " + log);
        }
        uDepthTex = GL20.glGetUniformLocation(p, "depthTex");
        uPacked = GL20.glGetUniformLocation(p, "depthPacked");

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
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
        program = p;
    }

    private static int compile(int type, String src) {
        int s = GL20.glCreateShader(type);
        GL20.glShaderSource(s, src);
        GL20.glCompileShader(s);
        if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GL20.glGetShaderInfoLog(s);
            GL20.glDeleteShader(s);
            throw new IllegalStateException("depth capture shader: " + log);
        }
        return s;
    }

    private static void ensureTarget(int w, int h) {
        boolean wantPacked = forcePacked;
        if (fbo != 0 && texW == w && texH == h && packed == wantPacked) return;
        destroyTarget();
        if (!createTarget(w, h, wantPacked)) {
            if (!wantPacked) {
                forcePacked = true;
                FrameworkMod.LOG.warn("GL_R32F colour attachment unsupported, using packed RGBA8");
                if (!createTarget(w, h, true)) {
                    broken = true;
                    return;
                }
            } else {
                broken = true;
                return;
            }
        }
        texW = w;
        texH = h;
    }

    private static boolean createTarget(int w, int h, boolean usePacked) {
        texture = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        if (usePacked) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
        } else {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R32F, w, h, 0,
                    GL11.GL_RED, GL11.GL_FLOAT, (ByteBuffer) null);
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);

        fbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                GL11.GL_TEXTURE_2D, texture, 0);
        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            FrameworkMod.LOG.warn("depth FBO incomplete (0x{}) packed={}",
                    Integer.toHexString(status), usePacked);
            destroyTarget();
            return false;
        }
        packed = usePacked;
        return true;
    }

    private static void destroyTarget() {
        if (fbo != 0) {
            GL30.glDeleteFramebuffers(fbo);
            fbo = 0;
        }
        if (texture != 0) {
            GL11.glDeleteTextures(texture);
            texture = 0;
        }
        texW = texH = 0;
    }

    private static ByteBuffer ensurePixels(int w, int h) {
        int need = w * h * 4;
        if (floats == null || floats.capacity() < need) {
            floats = BufferUtils.createByteBuffer(need);
        }
        if (packed && (packedBytes == null || packedBytes.capacity() < need)) {
            packedBytes = BufferUtils.createByteBuffer(need);
        }
        return floats;
    }

    private static void unpackPacked(int pixels) {
        floats.clear();
        for (int i = 0; i < pixels; i++) {
            int r = packedBytes.get(i * 4) & 0xFF;
            int g = packedBytes.get(i * 4 + 1) & 0xFF;
            floats.putFloat(i * 4, (r * 256 + g) / 65535.0f);
        }
        floats.clear();
        floats.limit(pixels * 4);
    }
}
