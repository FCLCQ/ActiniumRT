package actrt;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 光追探针：验证"加速结构 → ray_query → 回读"这条链路在 26.4 的 Vulkan 驱动上是否可用。
 * 场景是固定的：一块 y=0 水平面（2 个三角形）+ 1 个实例，射线从 (0,10,0) 竖直向下 20 格。
 */
public final class Probe {

    private static final int BUF_QUAD = 101;
    private static final int BUF_INST = 102;
    private static final int BUF_CAM = 103;
    private static final int BLAS = 201;
    private static final int TLAS = 202;
    private static final int PASS_SHADOW = 3;

    private Probe() {}

    private static ByteBuffer quad() {
        float[] v = {
                -50f, 0f, -50f,   50f, 0f, -50f,   50f, 0f, 50f,
                -50f, 0f, -50f,   50f, 0f,  50f,  -50f, 0f, 50f,
        };
        ByteBuffer b = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder());
        b.asFloatBuffer().put(v);
        return b;
    }

    public static String run() {
        try {
            ByteBuffer qb = quad();
            int rc = NativeBridge.createBuffer(BUF_QUAD, qb.capacity());
            rc |= NativeBridge.uploadBuffer(BUF_QUAD, qb, qb.capacity());
            rc |= NativeBridge.buildBlas(BLAS, BUF_QUAD, 6, true);
            if (rc != 0) return "BLAS 失败 rc=" + rc;

            ByteBuffer inst = ByteBuffer.allocateDirect(13 * 4).order(ByteOrder.nativeOrder());
            inst.putFloat(0, BLAS);
            float[] m = {1,0,0, 0, 0,1,0, 0, 0,0,1, 0};
            for (int k = 0; k < 12; k++) inst.putFloat(4 + k * 4, m[k]);
            rc = NativeBridge.createBuffer(BUF_INST, inst.capacity());
            rc |= NativeBridge.uploadBuffer(BUF_INST, inst, inst.capacity());
            rc |= NativeBridge.buildTlas(TLAS, BUF_INST, 1);
            if (rc != 0) return "TLAS 失败 rc=" + rc;

            // 相机缓冲：v[0] = 眼位 + 最大距离；v[4] = 太阳方向
            ByteBuffer cam = ByteBuffer.allocateDirect(6 * 16).order(ByteOrder.nativeOrder());
            cam.putFloat(0, 0f); cam.putFloat(4, 5f); cam.putFloat(8, 0f); cam.putFloat(12, 20f);
            cam.putFloat(16, 0f); cam.putFloat(20, -1f); cam.putFloat(24, 0f); cam.putFloat(28, 1f);
            cam.putFloat(32, 1f); cam.putFloat(36, 0f); cam.putFloat(40, 0f); cam.putFloat(44, 1f);
            cam.putFloat(48, 0f); cam.putFloat(52, 0f); cam.putFloat(56, 1f); cam.putFloat(60, 1f);
            cam.putFloat(64, 0.35f); cam.putFloat(68, 0.80f); cam.putFloat(72, 0.45f); cam.putFloat(76, 1f);
            rc = NativeBridge.createBuffer(BUF_CAM, cam.capacity());
            rc |= NativeBridge.uploadBuffer(BUF_CAM, cam, cam.capacity());
            if (rc != 0) return "相机缓冲失败 rc=" + rc;

            int rb = NativeBridge.bindAccel(TLAS);
            int sc = NativeBridge.bindBuffer(1, BUF_CAM);
            if (rb != 0 || sc != 0) return "绑定失败 accel=" + rb + " 相机槽=" + sc;

            int w = 64, h = 36;
            ByteBuffer scene = ByteBuffer.allocateDirect(w * h * 4);
            ByteBuffer out = ByteBuffer.allocateDirect(w * h * 4);
            int b0 = NativeBridge.beginFrame(w, h, scene, null, 0, 0);
            int p0 = NativeBridge.framePass(PASS_SHADOW, w, h, 0f);
            int e0 = NativeBridge.endFrame(w, h, out);
            int wt = NativeBridge.waitReadback(w, h, out);
            if (b0 != 0 || p0 != 0 || e0 != 0 || wt != 0) {
                return "帧失败 begin=" + b0 + " pass=" + p0 + " end=" + e0 + " wait=" + wt
                        + " checks=" + NativeBridge.checkLog();
            }

            int hit = 0, occluded = 0, sky = 0, untouched = 0;
            float sumT = 0f, maxT = 0f;
            for (int k = 0; k < w * h; k++) {
                int hb = out.get(k * 4) & 0xFF;
                int ob = out.get(k * 4 + 1) & 0xFF;
                int tb = out.get(k * 4 + 2) & 0xFF;
                if (hb == 0) {
                    sky++;
                    if (tb == 0) untouched++;
                    continue;
                }
                hit++;
                if (ob != 0) occluded++;
                float t = tb / 255f * 100f;
                if (t > maxT) maxT = t;
                sumT += t;
            }
            return String.format("命中=%d(%d/%d) 遮挡=%d 未命中=%d(未写=%d) 平均距离=%.2f 最远=%.2f 驱动=%s",
                    hit, w * h, w * h, occluded, sky, untouched,
                    hit > 0 ? sumT / hit : 0f, maxT, NativeBridge.deviceInfo());
        } catch (Throwable t) {
            return "探针异常: " + t;
        }
    }
}
