package actrt;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.nio.FloatBuffer;

/** 当前生效的世界投影的近、远裁剪面，用于把深度线性化。 */
public final class ProjectionInfo {
    public static volatile float near = 0.05f;
    public static volatile float far = 256.0f;
    private static final FloatBuffer MAT = BufferUtils.createFloatBuffer(16);

    private ProjectionInfo() {}

    /**
     * 从当前绑定的投影矩阵捕获近、远裁剪面。请在
     * {@code RenderWorldLastEvent} 中调用：那里世界投影仍然处于绑定状态，
     * 而 GUI 阶段看到的是正交矩阵。
     */
    public static void capture() {
        try {
            MAT.clear();
            GL11.glGetFloatv(GL11.GL_PROJECTION_MATRIX, MAT);
            float m10 = MAT.get(10); // [2][2]
            float m11 = MAT.get(11); // [2][3]，透视投影时为 -1
            float m14 = MAT.get(14); // [3][2]
            if (Math.abs(m11 + 1.0f) < 0.01f) {
                float n = m14 / (m10 - 1.0f);
                float f = m14 / (m10 + 1.0f);
                if (n > 0.0f && f > n) {
                    near = n;
                    far = f;
                }
            }
        } catch (Throwable ignored) {
            // 保留默认值
        }
    }

    /** 把窗口空间深度（范围 [0,1]）换算成线性视距。 */
    /**
     * 当前相机-世界变换的逆视图投影矩阵（列主序 16 个 float）。
     * 视图矩阵取自 GL 的模型视图（Actinium 工作在相机相对空间），
     * 平移列用眼睛位置重建，使反投影结果落在世界坐标。
     *
     * @return 16 个 float，或 null 表示矩阵不可用
     */
    public static float[] inverseViewProjection() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getMinecraft();
            if (mc.getRenderViewEntity() == null) return null;
            net.minecraft.entity.Entity cam = mc.getRenderViewEntity();
            float partial = mc.getRenderPartialTicks();
            net.minecraft.util.math.Vec3d eye = cam.getPositionEyes(partial);

            // 相机朝向：yaw/pitch 插值，构造视图矩阵
            float yaw = cam.prevRotationYaw + (cam.rotationYaw - cam.prevRotationYaw) * partial;
            float pitch = cam.prevRotationPitch + (cam.rotationPitch - cam.prevRotationPitch) * partial;
            double ry = Math.toRadians(yaw), rp = Math.toRadians(pitch);
            double cy = Math.cos(ry), sy = Math.sin(ry);
            double cp = Math.cos(rp), sp = Math.sin(rp);

            // 相机基向量（Minecraft 1.12.2 约定：yaw=0 朝 +Z，pitch 为正时向下看）。
            // 之前这里写成了 "yaw=0 朝 -Z、pitch 为正时向上" 的 OpenGL 约定，
            // 导致反投影相机朝向相反，深度重建/阴影位置全错。
            float[] right = {(float) -cy, 0f, (float) -sy};
            float[] up = {(float) (-sy * sp), (float) cp, (float) (cy * sp)};
            float[] fwd = {(float) (-sy * cp), (float) -sp, (float) (cy * cp)};

            float[] view = new float[16];
            view[0] = right[0]; view[4] = right[1]; view[8]  = right[2];
            view[1] = up[0];    view[5] = up[1];    view[9]  = up[2];
            view[2] = -fwd[0];  view[6] = -fwd[1];  view[10] = -fwd[2];
            view[12] = (float) -(view[0] * eye.x + view[4] * eye.y + view[8]  * eye.z);
            view[13] = (float) -(view[1] * eye.x + view[5] * eye.y + view[9]  * eye.z);
            view[14] = (float) -(view[2] * eye.x + view[6] * eye.y + view[10] * eye.z);
            view[15] = 1f;

            // 投影：FOV 取游戏设置，宽高比取当前 framebuffer
            float fov = mc.gameSettings.fovSetting;
            if (fov < 30f) fov = 70f;
            int w = mc.displayWidth > 0 ? mc.displayWidth : 1200;
            int h = mc.displayHeight > 0 ? mc.displayHeight : 540;
            float aspect = (float) w / Math.max(1, h);
            float f = (float) (1.0 / Math.tan(Math.toRadians(fov) / 2.0));
            float[] pr = new float[16];
            pr[0] = f / aspect;
            pr[5] = f;
            pr[10] = (far + near) / (near - far);
            pr[11] = -1f;
            pr[14] = (2f * far * near) / (near - far);
            float[] vp = mul(pr, view);
            return invert(vp);
        } catch (Throwable t) {
            FrameworkMod.LOG.warn("相机矩阵计算失败: {}", t.toString());
            return null;
        }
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

    private static float[] invert(float[] m) {
        float[] inv = new float[16];
        float[] a = m.clone();
        for (int i = 0; i < 4; i++) inv[i * 4 + i] = 1f;
        for (int col = 0; col < 4; col++) {
            int pivot = col;
            for (int r = col + 1; r < 4; r++) {
                if (Math.abs(a[col * 4 + r]) > Math.abs(a[col * 4 + pivot])) pivot = r;
            }
            if (Math.abs(a[col * 4 + pivot]) < 1e-9f) return null;
            if (pivot != col) {
                for (int k = 0; k < 4; k++) {
                    float t = a[k * 4 + col]; a[k * 4 + col] = a[k * 4 + pivot]; a[k * 4 + pivot] = t;
                    t = inv[k * 4 + col]; inv[k * 4 + col] = inv[k * 4 + pivot]; inv[k * 4 + pivot] = t;
                }
            }
            float d = a[col * 4 + col];
            for (int k = 0; k < 4; k++) { a[k * 4 + col] /= d; inv[k * 4 + col] /= d; }
            for (int r = 0; r < 4; r++) {
                if (r == col) continue;
                float f = a[col * 4 + r];
                if (f == 0f) continue;
                for (int k = 0; k < 4; k++) {
                    a[k * 4 + r] -= f * a[k * 4 + col];
                    inv[k * 4 + r] -= f * inv[k * 4 + col];
                }
            }
        }
        return inv;
    }

    public static float linearize(float depth) {
        float n = near;
        float f = far;
        return (n * f) / (f - depth * (f - n));
    }
}
