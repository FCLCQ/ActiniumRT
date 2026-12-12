package com.example.actrt;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.BufferUtils;
import java.nio.FloatBuffer;

/** 全屏乘性合成：dst *= shadowTex。 */
final class ShadowComposite {
    private int prog, vao, vbo, tex;
    private int texW, texH;
    private int uTex, uGameDepth, uUseDepth, uNear, uFar, uUpsample, uTexel, uDepthTol;
    private static int debugLogged = 0;
    static int drawCount = 0;

    void init() {
        String vs = "#version 330 core\n" +
                "layout(location=0) in vec2 p;\n" +
                "out vec2 uv;\n" +
                "void main(){ uv = p*0.5+0.5; gl_Position = vec4(p,0.0,1.0); }\n";
        String fs = "#version 330 core\n" +
                "in vec2 uv; out vec4 c;\n" +
                "uniform sampler2D t;\n" +
                "uniform sampler2D gd;\n" +
                "uniform int useDepth;\n" +
                "uniform float nearPlane;\n" +
                "uniform float farPlane;\n" +
                "uniform float depthTol;\n" +
                "uniform int upsample;\n" +
                "uniform vec2 texelSize;\n" +
                "float lin(float d){ return (nearPlane*farPlane)/(farPlane - d*(farPlane-nearPlane)); }\n" +
                "float tapVis(vec2 uv){\n" +
                "  vec4 s = texture(t, uv);\n" +
                "  if (useDepth == 0) return s.r;\n" +
                "  float rtZ = (s.g*65280.0 + s.b*255.0)/65535.0;\n" +
                "  float gLin = lin(texture(gd, uv).r);\n" +
                "  float rLin = lin(rtZ);\n" +
                "  return (gLin < rLin - max(depthTol, rLin*0.002)) ? 1.0 : s.r;\n" +
                "}\n" +
                "void main(){\n" +
                "  float vis;\n" +
                "  if (upsample == 1) {\n" +
                "    float d0 = texture(gd, uv).r;\n" +
                "    vec2 base = floor(uv / texelSize - 0.5) + 0.5;\n" +
                "    float sumW = 0.0; float sumV = 0.0;\n" +
                "    for (int i = 0; i < 2; i++) for (int j = 0; j < 2; j++) {\n" +
                "      vec2 suv = (base + vec2(i, j)) * texelSize;\n" +
                "      float dg = texture(gd, suv).r;\n" +
                "      float w = 1.0 / (abs(dg - d0) * 12000.0 + 1.0);\n" +
                "      sumV += tapVis(suv) * w; sumW += w;\n" +
                "    }\n" +
                "    vis = sumV / sumW;\n" +
                "  } else {\n" +
                "    vis = tapVis(uv);\n" +
                "  }\n" +
                "  c = vec4(vec3(vis),1.0);\n" +
                "}\n";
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
        uGameDepth = GL20.glGetUniformLocation(prog, "gd");
        uUseDepth = GL20.glGetUniformLocation(prog, "useDepth");
        uNear = GL20.glGetUniformLocation(prog, "nearPlane");
        uFar = GL20.glGetUniformLocation(prog, "farPlane");
        uDepthTol = GL20.glGetUniformLocation(prog, "depthTol");
        uUpsample = GL20.glGetUniformLocation(prog, "upsample");
        uTexel = GL20.glGetUniformLocation(prog, "texelSize");

        FloatBuffer quad = BufferUtils.createFloatBuffer(12);
        quad.put(new float[]{-1,-1, 1,-1, -1,1, -1,1, 1,-1, 1,1}).flip();
        vao = GL30.glGenVertexArrays();
        GL30.glBindVertexArray(vao);
        vbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, quad, GL15.GL_STATIC_DRAW);
        GL20.glEnableVertexAttribArray(0);
        GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 8, 0);
        GL30.glBindVertexArray(0);

        tex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
    }

    void upload(int w, int h, byte[] rgba) {
        if (w != texW || h != texH) {
            texW = w; texH = h;
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (java.nio.ByteBuffer) null);
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, w, h,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(rgba));
    }

    void draw(int screenW, int screenH, int gameDepthTex, float nearPlane, float farPlane,
              boolean upsample) {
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
        boolean useDepth = gameDepthTex > 0;
        GL20.glUniform1i(uUseDepth, useDepth ? 1 : 0);
        GL20.glUniform1f(uNear, nearPlane);
        GL20.glUniform1f(uFar, farPlane);
        GL20.glUniform1f(uDepthTol, com.example.actrt.RtConfig.depthTolerance);
        boolean up = upsample && useDepth;
        GL20.glUniform1i(uUpsample, up ? 1 : 0);
        GL20.glUniform2f(uTexel, texW > 0 ? 1.0f / texW : 1.0f / screenW,
                texH > 0 ? 1.0f / texH : 1.0f / screenH);
        if (useDepth) {
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, gameDepthTex);
            GL20.glUniform1i(uGameDepth, 1);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
        }
        // 乘性混合：dst = dst * src
        GL11.glEnable(GL11.GL_BLEND);
        GL20.glBlendEquation(GL20.GL_FUNC_ADD);
        GL11.glBlendFunc(GL11.GL_DST_COLOR, GL11.GL_ZERO);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        GL30.glBindVertexArray(vao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 6);
        drawCount++;
        GL30.glBindVertexArray(prevVao);
        GL14.glBlendFuncSeparate(prevSrcRgb, prevDstRgb, prevSrcA, prevDstA);
        GL20.glBlendEquationSeparate(prevEqRgb, prevEqA);
        GL11.glDisable(GL11.GL_BLEND);
        int err = GL11.glGetError();
        if (err != 0 && debugLogged < 3) { debugLogged++; System.out.println("[ActiniumRT] composite gl error=0x" + Integer.toHexString(err)); }
        GL20.glUseProgram(prevProg);
        bindUnit(0, prevTex0);
        bindUnit(1, prevTex1);
        bindUnit(2, prevTex2);
        GL13.glActiveTexture(prevActive);
        if (depthWas) GL11.glEnable(GL11.GL_DEPTH_TEST);
        if (blendWas) GL11.glEnable(GL11.GL_BLEND);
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
