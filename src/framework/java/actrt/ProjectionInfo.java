package actrt;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.math.MathHelper;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.nio.FloatBuffer;

/** 当前生效的世界投影的近、远裁剪面，用于把深度线性化。 */
public final class ProjectionInfo {
    public static volatile float near = 0.05f;
    public static volatile float far = 256.0f;
    private static final FloatBuffer MAT = BufferUtils.createFloatBuffer(16);
    /** RenderWorldLast 时 GL 里的真实投影矩阵（含动态 FOV / 疾跑 FOV 修正）。 */
    private static volatile float[] capturedProjection;
    /** RenderWorldLast 时 GL 里的真实 modelview（含原版 bobbing / hurt 等视图变换）。 */
    private static volatile float[] capturedModelview;
    /** 与 capturedProjection 同一帧的 partialTicks。 */
    private static volatile float capturedPartial = Float.NaN;
    /** 上一帧相机矩阵来源，供渲染器记录诊断。 */
    private static volatile String cameraPath = "?";
    /** ActiveRenderInfo 的两个相机矩阵字段（运行时可能是 MCP 名或 SRG 名）。 */
    private static boolean ariTried, ariOk;
    private static java.lang.reflect.Field ariModelview, ariProjection;

    private ProjectionInfo() {}

    /**
     * 从当前绑定的投影矩阵捕获近、远裁剪面。请在
     * {@code RenderWorldLastEvent} 中调用：那里世界投影仍然处于绑定状态，
     * 而 GUI 阶段看到的是正交矩阵。
     */
    public static void capture() {
        capture(net.minecraft.client.Minecraft.getMinecraft().getRenderPartialTicks());
    }

    /** RenderWorldLast 调用：记录世界投影与当帧 partialTicks。 */
    public static void capture(float partialTicks) {
        capturedPartial = partialTicks;
        try {
            MAT.clear();
            GL11.glGetFloatv(GL11.GL_PROJECTION_MATRIX, MAT);
            float[] projCopy = new float[16];
            MAT.get(projCopy);
            capturedProjection = projCopy;
            MAT.rewind();
            try {
                FloatBuffer mv = BufferUtils.createFloatBuffer(16);
                GL11.glGetFloatv(GL11.GL_MODELVIEW_MATRIX, mv);
                float[] mvCopy = new float[16];
                mv.get(mvCopy);
                capturedModelview = mvCopy;
            } catch (Throwable ignored) { capturedModelview = null; }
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
            float usePartial = Float.isNaN(capturedPartial) ? partial : capturedPartial;
            float yaw = cam.prevRotationYaw + (cam.rotationYaw - cam.prevRotationYaw) * usePartial;
            float pitch = cam.prevRotationPitch + (cam.rotationPitch - cam.prevRotationPitch) * usePartial;
            // 走 JOML：真实投影矩阵（动态 FOV）+ 原版 view bobbing 的 translate/rotate，
            // 再做 pitch/yaw 与平移。1.12.2 走路时原版会对 modelview 施加最高 5° 的
            // bobbing 旋转和 0.5 格平移；忽略它会让深度重建的世界坐标整体歪掉，
            // 阴影在移动时出现大块错位/横纹、停下才恢复。
            // 首选：原版 ActiveRenderInfo 在 setupCameraTransform 之后立刻拷贝的 MODELVIEW/PROJECTION。
            // 它正是世界渲染使用的相机矩阵（包含 bobbing、hurt、roll 和实际 FOV），
            // 又不包含后续绘制留下的临时变换。世界坐标 = 相机相对坐标 + 相机（脚）位置，
            // 所以世界视图 = ModelView * Translate(-feet)。
            try {
                if (!ariTried) {
                    ariTried = true;
                    try {
                        Class<?> c = Class.forName("net.minecraft.client.renderer.ActiveRenderInfo");
                        for (String n : new String[]{"MODELVIEW", "field_178812_b"}) {
                            try {
                                java.lang.reflect.Field f = c.getDeclaredField(n);
                                f.setAccessible(true);
                                if (f.get(null) instanceof FloatBuffer) { ariModelview = f; break; }
                            } catch (Throwable ignored) {}
                        }
                        for (String n : new String[]{"PROJECTION", "field_178813_c"}) {
                            try {
                                java.lang.reflect.Field f = c.getDeclaredField(n);
                                f.setAccessible(true);
                                if (f.get(null) instanceof FloatBuffer) { ariProjection = f; break; }
                            } catch (Throwable ignored) {}
                        }
                        ariOk = ariModelview != null && ariProjection != null;
                    } catch (Throwable ignored) { ariOk = false; }
                }
                if (ariOk) {
                    float[] mvArr = new float[16], prArr = new float[16];
                    FloatBuffer mb = ((FloatBuffer) ariModelview.get(null)).duplicate();
                    mb.position(0); mb.get(mvArr);
                    FloatBuffer pb = ((FloatBuffer) ariProjection.get(null)).duplicate();
                    pb.position(0); pb.get(prArr);
                    Matrix4f view = new Matrix4f().set(mvArr);
                    float feetX = (float) (cam.prevPosX + (cam.posX - cam.prevPosX) * usePartial);
                    float feetY = (float) (cam.prevPosY + (cam.posY - cam.prevPosY) * usePartial);
                    float feetZ = (float) (cam.prevPosZ + (cam.posZ - cam.prevPosZ) * usePartial);
                    view.translate(-feetX, -feetY, -feetZ);
                    Matrix4f proj = new Matrix4f().set(prArr);
                    Matrix4f vp = proj.mul(view);
                    if (Math.abs(vp.determinant()) >= 1e-12f) {
                        vp.invert();
                        float[] result = new float[16];
                        vp.get(result);
                        cameraPath = "active-render-info bobView=" + mc.gameSettings.viewBobbing
                                + " partial=" + usePartial;
                        return result;
                    }
                }
            } catch (Throwable ignored) {}
            try {
                Matrix4f view = new Matrix4f();
                if (mc.gameSettings.viewBobbing && cam instanceof EntityPlayer) {
                    EntityPlayer p = (EntityPlayer) cam;
                    float f = p.distanceWalkedModified - p.prevDistanceWalkedModified;
                    float f1 = -(p.distanceWalkedModified + f * usePartial);
                    float f2 = p.prevCameraYaw + (p.cameraYaw - p.prevCameraYaw) * usePartial;
                    float f3 = p.prevCameraPitch + (p.cameraPitch - p.prevCameraPitch) * usePartial;
                    float a = f1 * (float) Math.PI;
                    view.translate(MathHelper.sin(a) * f2 * 0.5F, -Math.abs(MathHelper.cos(a) * f2) * 0.5F, 0.0F);
                    view.rotate((float) Math.toRadians(MathHelper.sin(a) * f2 * 3.0F), 0f, 0f, 1f);
                    view.rotate((float) Math.toRadians(Math.abs(MathHelper.cos(a - 0.2F) * f2) * 5.0F), 1f, 0f, 0f);
                    view.rotate((float) Math.toRadians(f3), 1f, 0f, 0f);
                }
                view.rotate((float) Math.toRadians(pitch), 1f, 0f, 0f);
                view.rotate((float) Math.toRadians(yaw + 180.0F), 0f, 1f, 0f);
                view.translate((float) -eye.x, (float) -eye.y, (float) -eye.z);

                Matrix4f proj = new Matrix4f();
                float[] pcopy = capturedProjection;
                if (pcopy != null) {
                    proj.set(pcopy);
                } else {
                    float fov = mc.gameSettings.fovSetting;
                    if (fov < 30f) fov = 70f;
                    int dw = mc.displayWidth > 0 ? mc.displayWidth : 1200;
                    int dh = mc.displayHeight > 0 ? mc.displayHeight : 540;
                    float aspect = (float) dw / Math.max(1, dh);
                    float ff = (float) (1.0 / Math.tan(Math.toRadians(fov) / 2.0));
                    proj.identity();
                    proj.m00(ff / aspect); proj.m11(ff);
                    proj.m22((far + near) / (near - far)); proj.m23(-1f);
                    proj.m32((2f * far * near) / (near - far)); proj.m33(0f);
                }
                // 真实 GL modelview（RenderWorldLast 时世界的相机视图）是原版 bobbing/hurt/roll
                // 的最终结果。先确认它和我们的 JOML 复刻是否一致：若一致，直接用 GL 视图
                // （最准确），否则仍用 JOML 复刻并在日志中标注。
                Matrix4f chosen = view;
                String source = "joml";
                float[] mv = capturedModelview;
                if (mv != null) {
                    float feetX = (float) (cam.prevPosX + (cam.posX - cam.prevPosX) * usePartial);
                    float feetY = (float) (cam.prevPosY + (cam.posY - cam.prevPosY) * usePartial);
                    float feetZ = (float) (cam.prevPosZ + (cam.posZ - cam.prevPosZ) * usePartial);
                    Matrix4f glView = new Matrix4f().set(mv);
                    Matrix4f glWorld = new Matrix4f(glView).translate(-feetX, -feetY, -feetZ);
                    Matrix4f camRelExpected = new Matrix4f(view).translate(feetX, feetY, feetZ);
                    float errCamRel = maxDiff(glView, camRelExpected);
                    float errWorld = maxDiff(glWorld, view);
                    if (errCamRel < 0.02f) { chosen = glWorld; source = "gl-modelview"; }
                    else if (errWorld < 0.02f) { chosen = glView; source = "gl-world"; }
                    else { source = "joml(err=" + errCamRel + "/" + errWorld + ")"; }
                }
                Matrix4f vp = proj.mul(chosen);
                if (Math.abs(vp.determinant()) < 1e-12f) return null;
                vp.invert();
                float[] result = new float[16];
                vp.get(result);
                cameraPath = source + " bobView=" + mc.gameSettings.viewBobbing + " partial=" + usePartial
                        + " yaw=" + yaw + " pitch=" + pitch;
                return result;
            } catch (Throwable ignored) {
                // 退回下面的手算路径
            }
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

    /** 两个 4x4 矩阵的最大逐元素差（列主序）。 */
    private static float maxDiff(Matrix4f a, Matrix4f b) {
        float[] x = new float[16], y = new float[16];
        a.get(x); b.get(y);
        float m = 0f;
        for (int i = 0; i < 16; i++) {
            float d = Math.abs(x[i] - y[i]);
            if (d > m) m = d;
        }
        return m;
    }

    public static String cameraPath() { return cameraPath; }

    public static float linearize(float depth) {
        float n = near;
        float f = far;
        return (n * f) / (f - depth * (f - n));
    }
}
