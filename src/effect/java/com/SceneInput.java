package com.example.actrt;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/** 收集原生 ray_query 内核所需的最小场景描述。 */
public final class SceneInput {
    public static int blockCount = 0;
    public static int boxCount = 0;
    public static String matrixSource = "none";
    public static final float[] lastView = new float[16];
    public static final float[] lastProj = new float[16];
    public static final float[] lastVP = new float[16];
    private static FloatBuffer mvBuffer, prBuffer;
    private static boolean buffersLookedUp = false;

    private SceneInput() {}

    private static float[] perspective(float fovDeg, float aspect, float near, float far) {
        float f = (float) (1.0 / Math.tan(Math.toRadians(fovDeg) / 2.0));
        float[] m = new float[16];
        m[0] = f / aspect;
        m[5] = f;
        m[10] = (far + near) / (near - far);
        m[11] = -1f;
        m[14] = (2f * far * near) / (near - far);
        return m;
    }

    private static float[] mul(float[] a, float[] b) {
        float[] r = new float[16];
        for (int c = 0; c < 4; c++) {
            for (int row = 0; row < 4; row++) {
                float s = 0f;
                for (int k = 0; k < 4; k++) s += a[k * 4 + row] * b[c * 4 + k];
                r[c * 4 + row] = s;
            }
        }
        return r;
    }

    /** 先 Ry(-yaw) 再 Rx(-pitch)；仅在拿不到 MC 矩阵时使用。 */
    private static float[] view(EntityPlayer p, float pt) {
        double yaw = Math.toRadians(p.prevRotationYaw + (p.rotationYaw - p.prevRotationYaw) * pt);
        double pitch = Math.toRadians(p.prevRotationPitch + (p.rotationPitch - p.prevRotationPitch) * pt);
        double cy = Math.cos(yaw), sy = Math.sin(yaw);
        double cp = Math.cos(pitch), sp = Math.sin(pitch);
        float[] ry = { (float) cy, 0, (float) -sy, 0,
                       0, 1, 0, 0,
                       (float) sy, 0, (float) cy, 0,
                       0, 0, 0, 1 };
        float[] rx = { 1, 0, 0, 0,
                       0, (float) cp, (float) sp, 0,
                       0, (float) -sp, (float) cp, 0,
                       0, 0, 0, 1 };
        // view = Rx(-pitch) * Ry(-yaw)   （先对世界施加 yaw）
        float[] r = mul(rx, ry);
        double ex = p.lastTickPosX + (p.posX - p.lastTickPosX) * pt;
        double ey = p.lastTickPosY + (p.posY - p.lastTickPosY) * pt + p.getEyeHeight();
        double ez = p.lastTickPosZ + (p.posZ - p.lastTickPosZ) * pt;
        // 右乘 translate(-eye)
        r[12] = (float) -(r[0] * ex + r[4] * ey + r[8] * ez);
        r[13] = (float) -(r[1] * ex + r[5] * ey + r[9] * ez);
        r[14] = (float) -(r[2] * ex + r[6] * ey + r[10] * ez);
        return r;
    }

    private static float[] invert(float[] m) {
        float[] inv = new float[16];
        inv[0] = m[5]*m[10]*m[15] - m[5]*m[11]*m[14] - m[9]*m[6]*m[15] + m[9]*m[7]*m[14] + m[13]*m[6]*m[11] - m[13]*m[7]*m[10];
        inv[4] = -m[4]*m[10]*m[15] + m[4]*m[11]*m[14] + m[8]*m[6]*m[15] - m[8]*m[7]*m[14] - m[12]*m[6]*m[11] + m[12]*m[7]*m[10];
        inv[8] = m[4]*m[9]*m[15] - m[4]*m[11]*m[13] - m[8]*m[5]*m[15] + m[8]*m[7]*m[13] + m[12]*m[5]*m[11] - m[12]*m[7]*m[9];
        inv[12] = -m[4]*m[9]*m[14] + m[4]*m[10]*m[13] + m[8]*m[5]*m[14] - m[8]*m[6]*m[13] - m[12]*m[5]*m[10] + m[12]*m[6]*m[9];
        inv[1] = -m[1]*m[10]*m[15] + m[1]*m[11]*m[14] + m[9]*m[2]*m[15] - m[9]*m[3]*m[14] - m[13]*m[2]*m[11] + m[13]*m[3]*m[10];
        inv[5] = m[0]*m[10]*m[15] - m[0]*m[11]*m[14] - m[8]*m[2]*m[15] + m[8]*m[3]*m[14] + m[12]*m[2]*m[11] - m[12]*m[3]*m[10];
        inv[9] = -m[0]*m[9]*m[15] + m[0]*m[11]*m[13] + m[8]*m[1]*m[15] - m[8]*m[3]*m[13] - m[12]*m[1]*m[11] + m[12]*m[3]*m[9];
        inv[13] = m[0]*m[9]*m[14] - m[0]*m[10]*m[13] - m[8]*m[1]*m[14] + m[8]*m[2]*m[13] + m[12]*m[1]*m[10] - m[12]*m[2]*m[9];
        inv[2] = m[1]*m[6]*m[15] - m[1]*m[7]*m[14] - m[5]*m[2]*m[15] + m[5]*m[3]*m[14] + m[13]*m[2]*m[7] - m[13]*m[3]*m[6];
        inv[6] = -m[0]*m[6]*m[15] + m[0]*m[7]*m[14] + m[4]*m[2]*m[15] - m[4]*m[3]*m[14] - m[12]*m[2]*m[7] + m[12]*m[3]*m[6];
        inv[10] = m[0]*m[5]*m[15] - m[0]*m[7]*m[13] - m[4]*m[1]*m[15] + m[4]*m[3]*m[13] + m[12]*m[1]*m[7] - m[12]*m[3]*m[5];
        inv[14] = -m[0]*m[5]*m[14] + m[0]*m[6]*m[13] + m[4]*m[1]*m[14] - m[4]*m[2]*m[13] - m[12]*m[1]*m[6] + m[12]*m[2]*m[5];
        inv[3] = -m[1]*m[6]*m[11] + m[1]*m[7]*m[10] + m[5]*m[2]*m[11] - m[5]*m[3]*m[10] - m[9]*m[2]*m[7] + m[9]*m[3]*m[6];
        inv[7] = m[0]*m[6]*m[11] - m[0]*m[7]*m[10] - m[4]*m[2]*m[11] + m[4]*m[3]*m[10] + m[8]*m[2]*m[7] - m[8]*m[3]*m[6];
        inv[11] = -m[0]*m[5]*m[11] + m[0]*m[7]*m[9] + m[4]*m[1]*m[11] - m[4]*m[3]*m[9] - m[8]*m[1]*m[7] + m[8]*m[3]*m[5];
        inv[15] = m[0]*m[5]*m[10] - m[0]*m[6]*m[9] - m[4]*m[1]*m[10] + m[4]*m[2]*m[9] + m[8]*m[1]*m[6] - m[8]*m[2]*m[5];
        float det = m[0]*inv[0] + m[1]*inv[4] + m[2]*inv[8] + m[3]*inv[12];
        if (Math.abs(det) < 1e-9f) return inv;
        for (int i = 0; i < 16; i++) inv[i] /= det;
        return inv;
    }

    /**
     * ActiveRenderInfo 采集到的 Minecraft 投影/模型视图矩阵（private static 的
     * FloatBuffer，运行时为 srg 名）。使用它们可得到逐帧精确对齐：
     * 矩阵在世界渲染阶段开始时每帧刷新。
     */
    private static void lookupBuffers() {
        if (buffersLookedUp) return;
        buffersLookedUp = true;
        try {
            Class<?> ai = Class.forName("net.minecraft.client.renderer.ActiveRenderInfo");
            mvBuffer = staticBuffer(ai, "MODELVIEW", "field_178812_b");
            prBuffer = staticBuffer(ai, "PROJECTION", "field_178813_c");
        } catch (Throwable ignored) {
        }
    }

    private static FloatBuffer staticBuffer(Class<?> c, String... names) {
        for (String n : names) {
            try {
                Field f = c.getDeclaredField(n);
                f.setAccessible(true);
                Object v = f.get(null);
                if (v instanceof FloatBuffer) return (FloatBuffer) v;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean camLookedUp = false;
    private static Object camInstance = null;
    private static java.lang.reflect.Method camGetPos = null;
    private static java.lang.reflect.Method vecX = null, vecY = null, vecZ = null;

    /**
     * 实际相机位置（含第三人称偏移）。Actinium 通过 Camera.INSTANCE 暴露其渲染相机
     * 及绝对坐标；取不到时退回实体眼睛位置。
     */
    private static double[] cameraPosition(Minecraft mc, float pt) {
        if (!camLookedUp) {
            camLookedUp = true;
            try {
                Class<?> c = Class.forName("com.gtnewhorizons.angelica.compat.mojang.Camera");
                camInstance = c.getField("INSTANCE").get(null);
                camGetPos = c.getMethod("getPos");
                Class<?> v = Class.forName("dhj.embeddedt.embeddium.impl.shadow.joml.Vector3d");
                vecX = v.getMethod("x");
                vecY = v.getMethod("y");
                vecZ = v.getMethod("z");
            } catch (Throwable ignored) {
            }
        }
        if (camInstance != null && camGetPos != null) {
            try {
                Object pos = camGetPos.invoke(camInstance);
                double x = (double) vecX.invoke(pos);
                double y = (double) vecY.invoke(pos);
                double z = (double) vecZ.invoke(pos);
                if (Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)) {
                    return new double[]{x, y, z};
                }
            } catch (Throwable ignored) {
            }
        }
        Entity cam = mc.getRenderViewEntity();
        if (cam == null) cam = mc.player;
        double x = cam.lastTickPosX + (cam.posX - cam.lastTickPosX) * pt;
        double y = cam.lastTickPosY + (cam.posY - cam.lastTickPosY) * pt + cam.getEyeHeight();
        double z = cam.lastTickPosZ + (cam.posZ - cam.lastTickPosZ) * pt;
        return new double[]{x, y, z};
    }

    /** 合理性检查：真实 GL 投影矩阵满足 [11] ~= -1 且 [15] == 0。 */
    private static boolean plausibleProj(float[] p) {
        for (float v : p) if (!Float.isFinite(v)) return false;
        return Math.abs(p[11] + 1f) < 0.2f && Math.abs(p[0]) > 0.05f
                && Math.abs(p[5]) > 0.05f && Math.abs(p[15]) < 0.01f;
    }

    /** 合理性检查：真实模型视图矩阵最后一行为仿射，各列范数为 1。 */
    private static boolean plausibleView(float[] v) {
        for (float f : v) if (!Float.isFinite(f)) return false;
        if (Math.abs(v[3]) > 1e-3f || Math.abs(v[7]) > 1e-3f
                || Math.abs(v[11]) > 1e-3f || Math.abs(v[15] - 1f) > 1e-3f) return false;
        for (int c = 0; c < 3; c++) {
            double n = Math.sqrt(v[c*4]*v[c*4] + v[c*4+1]*v[c*4+1] + v[c*4+2]*v[c*4+2]);
            if (n < 0.5 || n > 1.5) return false;
        }
        return true;
    }

    /** invVP(16) + eyePos(x,y,z) + 软阴影样本数(1) + sunDir(x,y,z) + 强度(1)，共 24 个 float。 */
    public static float[] camera(Minecraft mc) {
        EntityPlayer p = mc.player;
        float pt = mc.getRenderPartialTicks();
        Entity cam = mc.getRenderViewEntity();
        if (cam == null) cam = p;
        double[] camPos = cameraPosition(mc, pt);
        double ex = camPos[0];
        double ey = camPos[1];
        double ez = camPos[2];

        float[] vp = null;
        float[] capturedProj = null;
        String src = null;
        lookupBuffers();
        if (mvBuffer != null && prBuffer != null
                && mvBuffer.capacity() >= 16 && prBuffer.capacity() >= 16) {
            float[] view = new float[16], proj = new float[16];
            for (int i = 0; i < 16; i++) {
                view[i] = mvBuffer.get(i);
                proj[i] = prBuffer.get(i);
            }
            if (plausibleProj(proj)) capturedProj = proj;
            if (plausibleProj(proj) && plausibleView(view)) {
                // Actinium 的渲染器工作在相机相对空间：世界渲染时的 GL 模型视图矩阵
                // 只带旋转，不带世界相机位置。
                // 用绝对眼睛位置重建平移列，使反投影得到的像素与原生 BLAS
                // 共用同一个世界坐标系。
                view[12] = (float) -(view[0] * ex + view[4] * ey + view[8] * ez);
                view[13] = (float) -(view[1] * ex + view[5] * ey + view[9] * ez);
                view[14] = (float) -(view[2] * ex + view[6] * ey + view[10] * ez);
                vp = mul(proj, view);
                System.arraycopy(vp, 0, lastVP, 0, 16);
                src = "mc";
                System.arraycopy(view, 0, lastView, 0, 16);
                System.arraycopy(proj, 0, lastProj, 0, 16);
            } else {
                src = "mc-invalid";
            }
        }
        if (vp == null) {
            int w = mc.displayWidth, h = mc.displayHeight;
            float aspect = (float) w / Math.max(1, h);
            float[] proj = capturedProj != null ? capturedProj
                    : perspective(70f, aspect, 0.05f, 512f);
            float[] v = view(p, pt);
            vp = mul(proj, v);
            System.arraycopy(vp, 0, lastVP, 0, 16);
            System.arraycopy(v, 0, lastView, 0, 16);
            System.arraycopy(proj, 0, lastProj, 0, 16);
            src = src == null ? "fallback" : src + "+fallback";
        }
        matrixSource = src;
        float[] inv = invert(vp);
        float[] out = new float[24];
        System.arraycopy(inv, 0, out, 0, 16);

        out[16] = (float) ex;
        out[17] = (float) ey;
        out[18] = (float) ez;
        out[19] = RtConfig.samples;
        // 太阳方向取自世界的天体角度（旋转天空：Ry(-90) * Rx(angle)）。
        // celestial 0 = 正午 (+Y)，0.25 = 日落 (-X)，0.5 = 午夜 (-Y)，0.75 = 日出 (+X)。
        float cel = mc.world != null ? mc.world.getCelestialAngle(pt) : 0f;
        double theta = cel * Math.PI * 2.0;
        float sx = (float) -Math.sin(theta);
        float sy = (float) Math.cos(theta);
        // 太阳接近或低于地平线时让阴影淡出（夜间没有太阳阴影）；
        // 下界/末地没有天空太阳 -> 那里不做太阳阴影（AO 仍在运行）。
        float strength;
        if (mc.world != null && mc.world.provider.getDimension() != 0) {
            strength = 0f;
        } else {
            strength = Math.max(0f, Math.min(1f, (sy - 0.35f) / 0.25f));
            if (mc.world != null) {
                // 下雨/雷暴会削弱太阳：太阳阴影随之淡出
                float rain = mc.world.getRainStrength(pt);
                float thunder = mc.world.getThunderStrength(pt);
                float weather = Math.max(0.15f, 1.0f - rain * 0.75f - thunder * 0.15f);
                strength *= weather;
            }
        }
        out[20] = sx;
        out[21] = sy;
        out[22] = 0f;
        out[23] = strength * (RtConfig.strengthPct / 100.0f);
        return out;
    }
}
