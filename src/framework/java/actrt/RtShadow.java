package actrt;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 阴影探针：用框架的加速结构与 ray_query 跑一次真实的光追遮挡计算。
 *
 * <p>场景是一个当前是"合成场景"：单位立方体 BLAS 加一组按玩家周围网格摆放的实例。
 * 目的是验证"BLAS → TLAS → ray_query → 回读"整条链路可用且数值合理，
 * 而不是最终效果——正式渲染会换成真实世界几何。
 */
public final class RtShadow {

    private static final int BUF_CUBE = 101;
    private static final int BUF_INST = 102;
    private static final int BUF_CAM = 103;
    private static final int BLAS = 201;
    private static final int TLAS = 202;
    /** 内置通道索引：0 调色、1 暗角、2 纹理探针、3 阴影探针。 */
    public static final int PASS_SHADOW = 3;

    private RtShadow() {}

    /** 最简场景：两块三角形组成的水平面（y=0 平面，边长 100），用于排除一切几何复杂度。 */
    private static ByteBuffer floorQuad() {
        float[] v = {
                -50f, 0f, -50f,   50f, 0f, -50f,   50f, 0f, 50f,
                -50f, 0f, -50f,   50f, 0f,  50f,  -50f, 0f, 50f,
        };
        ByteBuffer b = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder());
        b.asFloatBuffer().put(v);
        return b;
    }

    private static ByteBuffer cube() {
        // 单位立方体（以玩家为中心 ±0.5），12 个三角形、36 个顶点
        float[] c = {
                -0.5f,-0.5f,-0.5f,  0.5f,-0.5f,-0.5f,  0.5f, 0.5f,-0.5f,
                -0.5f,-0.5f,-0.5f,  0.5f, 0.5f,-0.5f, -0.5f, 0.5f,-0.5f,
                -0.5f,-0.5f, 0.5f,  0.5f,-0.5f, 0.5f,  0.5f, 0.5f, 0.5f,
                -0.5f,-0.5f, 0.5f,  0.5f, 0.5f, 0.5f, -0.5f, 0.5f, 0.5f,
                -0.5f,-0.5f,-0.5f, -0.5f, 0.5f,-0.5f, -0.5f, 0.5f, 0.5f,
                -0.5f,-0.5f,-0.5f, -0.5f, 0.5f, 0.5f, -0.5f,-0.5f, 0.5f,
                 0.5f,-0.5f,-0.5f,  0.5f, 0.5f,-0.5f,  0.5f, 0.5f, 0.5f,
                 0.5f,-0.5f,-0.5f,  0.5f, 0.5f, 0.5f,  0.5f,-0.5f, 0.5f,
                -0.5f, 0.5f,-0.5f,  0.5f, 0.5f,-0.5f,  0.5f, 0.5f, 0.5f,
                -0.5f, 0.5f,-0.5f,  0.5f, 0.5f, 0.5f, -0.5f, 0.5f, 0.5f,
                -0.5f,-0.5f,-0.5f,  0.5f,-0.5f,-0.5f,  0.5f,-0.5f, 0.5f,
                -0.5f,-0.5f,-0.5f,  0.5f,-0.5f, 0.5f, -0.5f,-0.5f, 0.5f,
        };
        ByteBuffer b = ByteBuffer.allocateDirect(c.length * 4).order(ByteOrder.nativeOrder());
        b.asFloatBuffer().put(c);
        return b;
    }

    /**
     * 运行一次探针。返回可读结果字符串。
     *
     * @param eye  眼睛位置（世界坐标）
     * @param invVP 逆视图投影矩阵，列主序 16 个 float
     */
    public static String probe(double ex, double ey, double ez,
                             float[] fwd, float[] right, float[] up,
                             float tanX, float tanY, boolean dispatch) {
        StringBuilder r = new StringBuilder("阴影探针: ");
        try {
            int w = 64, h = 36;
            // 1) 立方体 BLAS
            ByteBuffer cbuf = floorQuad();
            int c1 = NativeBridge.createBuffer(BUF_CUBE, cbuf.capacity());
            int c2 = NativeBridge.uploadBuffer(BUF_CUBE, cbuf, cbuf.capacity());
            int vtx = cbuf.capacity() / 12;
            int c3 = NativeBridge.buildBlas(BLAS, BUF_CUBE, vtx, 1);
            if (c1 != 0 || c2 != 0 || c3 != 0) {
                return r.append("BLAS 步骤失败 创建=").append(c1).append(" 上传=").append(c2)
                        .append(" 构建=").append(c3).append(" 顶点数=").append(vtx).toString();
            }

            // 2) 实例网格：以玩家为中心 5x1x5，间距 2 格，避免立方体重叠
            int count = 1;   // 最简场景：只有一块地面
            int nx = 0, nz = 0;
            ByteBuffer inst = ByteBuffer.allocateDirect(count * 13 * 4).order(ByteOrder.nativeOrder());
            int i = 0;
            for (int a = 0; a < nx; a++) {
                for (int b = 0; b < nz; b++) {
                    float px = (float) (Math.floor(ex) + (a - 2) * 2);
                    float pz = (float) (Math.floor(ez) + (b - 2) * 2);
                    inst.putFloat(i * 52, BLAS);
                    float[] m = {1,0,0, px, 0,1,0, (float) Math.floor(ey), 0,0,1, pz};
                    for (int k = 0; k < 12; k++) inst.putFloat(i * 52 + 4 + k * 4, m[k]);
                    i++;
                }
            }
            // 唯一实例：无旋转、无缩放，整体平移到眼睛下方 2 格
            {
                inst.putFloat(i * 52, BLAS);
                float gy = (float) (ey - 2.0);
                float[] m = {1,0,0, (float) Math.floor(ex), 0,1,0, gy, 0,0,1, (float) Math.floor(ez)};
                for (int k = 0; k < 12; k++) inst.putFloat(i * 52 + 4 + k * 4, m[k]);
                i++;
            }
            int t1 = NativeBridge.createBuffer(BUF_INST, inst.capacity());
            int t2 = NativeBridge.uploadBuffer(BUF_INST, inst, inst.capacity());
            int t3 = NativeBridge.buildTlas(TLAS, BUF_INST, count);
            if (t1 != 0 || t2 != 0 || t3 != 0) {
                return r.append("TLAS 步骤失败 创建=").append(t1).append(" 上传=").append(t2)
                        .append(" 构建=").append(t3).append(" 实例数=").append(count).toString();
            }

            // 3) 相机参数：invVP(16) + eye.xyz + far + sun.xyz + 保留
            ByteBuffer cam = ByteBuffer.allocateDirect(6 * 16).order(ByteOrder.nativeOrder());
            cam.putFloat(0, (float) ex); cam.putFloat(4, (float) ey); cam.putFloat(8, (float) ez);
            cam.putFloat(12, 80.0f);                       // 最大距离
            cam.putFloat(16, fwd[0]); cam.putFloat(20, fwd[1]); cam.putFloat(24, fwd[2]);
            cam.putFloat(28, tanX);
            cam.putFloat(32, right[0]); cam.putFloat(36, right[1]); cam.putFloat(40, right[2]);
            cam.putFloat(44, tanY);
            cam.putFloat(48, up[0]); cam.putFloat(52, up[1]); cam.putFloat(56, up[2]);
            cam.putFloat(60, 0.0f);
            cam.putFloat(64, 0.35f); cam.putFloat(68, 0.80f); cam.putFloat(72, 0.45f);  // 太阳方向
            cam.putFloat(76, 1.0f);
            int m1 = NativeBridge.createBuffer(BUF_CAM, cam.capacity());
            int m2 = NativeBridge.uploadBuffer(BUF_CAM, cam, cam.capacity());
            if (m1 != 0 || m2 != 0) {
                return r.append("相机缓冲失败 创建=").append(m1).append(" 上传=").append(m2).toString();
            }

            if (!dispatch) {
                // 只验证加速结构构建：不提交任何 dispatch，排除着色器/射线导致挂起的可能
                NativeBridge.bindAccel(0);
                return String.format("阴影构建: BLAS=0 TLAS=0 实例=%d 顶点=%d %s "
                        + "眼=(%.2f,%.2f,%.2f) 前=(%.2f,%.2f,%.2f) tanX=%.3f tanY=%.3f"
                        + "（未提交 dispatch，确认无异常后再用 /actrt shadow run）",
                        count, vtx, NativeBridge.accelDebug(),
                        ex, ey, ez, fwd[0], fwd[1], fwd[2], tanX, tanY);
            }

            // 4) 绑定并跑一帧
            int a1 = NativeBridge.bindAccel(TLAS);
            int a2 = NativeBridge.bindBuffer(0, 0);      // 槽 0 = 输出缓冲（默认）
            int a3 = NativeBridge.bindBuffer(1, BUF_CAM); // 槽 1 = 相机参数
            if (a1 != 0 || a3 != 0) {
                return r.append("绑定失败 加速结构=").append(a1).append(" 相机槽=").append(a3).toString();
            }
            ByteBuffer scene = ByteBuffer.allocateDirect(w * h * 4);
            ByteBuffer out = ByteBuffer.allocateDirect(w * h * 4);
            int b0 = NativeBridge.beginFrame(w, h, scene, null, 0, 0);
            int p0 = NativeBridge.framePass(PASS_SHADOW, w, h, 0.0f);
            int e0 = NativeBridge.endFrame(w, h, out);
            int wt = NativeBridge.waitReadback(w, h, out);
            NativeBridge.bindBuffer(1, 0);
            NativeBridge.bindAccel(0);
            if (b0 != 0 || p0 != 0 || e0 != 0 || wt != 0) {
                return r.append("帧失败 begin=").append(b0).append(" pass=").append(p0)
                        .append(" end=").append(e0).append(" wait=").append(wt)
                        .append(" checks=").append(NativeBridge.checkLog()).toString();
            }

            // 5) 统计：r=命中, g=遮挡, b=命中距离
            int hit = 0, occluded = 0, sky = 0, untouched = 0, marked = 0;
            float maxT = 0f, sumT = 0f;
            for (int k = 0; k < w * h; k++) {
                int hitByte = out.get(k * 4) & 0xFF;
                int occByte = out.get(k * 4 + 1) & 0xFF;
                int tByte = out.get(k * 4 + 2) & 0xFF;
                if (hitByte == 0) {
                    sky++;
                    // 未命中时着色器会把 b 写 1.0（255）作为"执行过"的标记；
                    // b 仍为 0 说明这一个像素根本没被写过。
                    if (tByte == 0) untouched++; else marked++;
                    continue;
                }
                hit++;
                if (occByte != 0) occluded++;
                float t = tByte / 255f * 100f;
                if (t > maxT) maxT = t;
                sumT += t;
            }
            int total = w * h;
            return String.format("%s 实例=%d 像素=%d 命中=%d(%.1f%%) 其中遮挡=%d(%.1f%%) "
                            + "未命中=%d(标记%d/未写%d) 平均距离=%.1f 最远=%.1f",
                    "阴影探针", count, total, hit, 100.0 * hit / total,
                    occluded, 100.0 * occluded / Math.max(1, total), sky, marked, untouched,
                    hit > 0 ? sumT / hit : 0f, maxT);
        } catch (Throwable t) {
            return "阴影探针失败: " + t;
        }
    }
}
