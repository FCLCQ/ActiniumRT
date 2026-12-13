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
    public static String probe(double ex, double ey, double ez, float[] invVP) {
        StringBuilder r = new StringBuilder("阴影探针: ");
        try {
            int w = 64, h = 36;
            // 1) 立方体 BLAS
            ByteBuffer cbuf = cube();
            int rc = NativeBridge.createBuffer(BUF_CUBE, cbuf.capacity());
            rc |= NativeBridge.uploadBuffer(BUF_CUBE, cbuf, cbuf.capacity());
            int vtx = cbuf.capacity() / 12;
            rc |= NativeBridge.buildBlas(BLAS, BUF_CUBE, vtx);
            if (rc != 0) return r.append("BLAS 失败 rc=").append(rc).toString();

            // 2) 实例网格：以玩家为中心 5x1x5，间距 2 格，避免立方体重叠
            int nx = 5, nz = 5;
            int count = nx * nz;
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
            rc = NativeBridge.createBuffer(BUF_INST, inst.capacity());
            rc |= NativeBridge.uploadBuffer(BUF_INST, inst, inst.capacity());
            rc |= NativeBridge.buildTlas(TLAS, BUF_INST, count);
            if (rc != 0) return r.append("TLAS 失败 rc=").append(rc).toString();

            // 3) 相机参数：invVP(16) + eye.xyz + far + sun.xyz + 保留
            ByteBuffer cam = ByteBuffer.allocateDirect(6 * 16).order(ByteOrder.nativeOrder());
            for (int k = 0; k < 16; k++) cam.putFloat(k * 4, invVP[k]);
            cam.putFloat(64, (float) ex); cam.putFloat(68, (float) ey); cam.putFloat(72, (float) ez);
            cam.putFloat(76, 80.0f);                       // 最大距离
            cam.putFloat(80, 0.35f); cam.putFloat(84, 0.80f); cam.putFloat(88, 0.45f);  // 太阳方向
            cam.putFloat(92, 1.0f);
            rc = NativeBridge.createBuffer(BUF_CAM, cam.capacity());
            rc |= NativeBridge.uploadBuffer(BUF_CAM, cam, cam.capacity());
            if (rc != 0) return r.append("相机缓冲失败 rc=").append(rc).toString();

            // 4) 绑定并跑一帧
            NativeBridge.bindAccel(TLAS);
            NativeBridge.bindBuffer(0, 0);      // 槽 0 = 输出缓冲（默认）
            NativeBridge.bindBuffer(1, BUF_CAM); // 槽 1 = 相机参数
            ByteBuffer scene = ByteBuffer.allocateDirect(w * h * 4);
            ByteBuffer out = ByteBuffer.allocateDirect(w * h * 4);
            int b0 = NativeBridge.beginFrame(w, h, scene, null, 0, 0);
            int p0 = NativeBridge.framePass(PASS_SHADOW, w, h, 0.0f);
            int e0 = NativeBridge.endFrame(w, h, out);
            int wt = NativeBridge.waitReadback(w, h, out);
            NativeBridge.bindBuffer(1, 0);
            NativeBridge.bindAccel(0);
            if (b0 != 0 || p0 != 0 || e0 != 0 || wt != 0) {
                return r.append("帧失败 rc=").append(b0).append('/').append(p0)
                        .append('/').append(e0).append('/').append(wt).toString();
            }

            // 5) 统计：0=被遮挡，1=受光，-1=天空
            int shadowed = 0, lit = 0, sky = 0;
            for (int k = 0; k < w * h; k++) {
                int v = out.get(k * 4) & 0xFF;
                if (v == 0) shadowed++; else if (v == 255) lit++; else sky++;
            }
            int total = w * h;
            return String.format("%s 实例=%d 像素=%d 受光=%d(%.1f%%) 遮挡=%d(%.1f%%) 天空=%d(%.1f%%)",
                    "阴影探针", count, total, lit, 100.0 * lit / total,
                    shadowed, 100.0 * shadowed / total, sky, 100.0 * sky / total);
        } catch (Throwable t) {
            return "阴影探针失败: " + t;
        }
    }
}
