package actrt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 每帧捕获的相机参数，供原生 compute 着色器把屏幕像素 + 深度还原成世界坐标。
 *
 * - projection：由 ProjectionMatrixBufferMixin 捕获，包含 GameRenderer.renderLevel 里叠加的
 *   视角晃动/传送门扭曲等项目，和实际渲染用的 ProjMat 完全一致。
 * - view：CameraRenderState.viewRotationMatrix 再平移 -相机世界坐标（引擎渲染世界时是相机相对的）。
 * - 太阳方向：SkyRenderer 把太阳放在 R_y(-90°) * R_x(sunAngle) * (0,1,0) 方向，
 *   即 (-sin(sunAngle), cos(sunAngle), 0)，用作测试阴影的方向光。
 */
public final class CameraData {
    private static final Matrix4f LAST_PROJECTION = new Matrix4f();
    private static boolean hasProjection;

    /** 22 个 float：invViewProj(16) + 相机世界坐标(3) + 太阳方向(3)，小端。 */
    private static final ByteBuffer PARAMS = ByteBuffer.allocateDirect(24 * 4).order(ByteOrder.LITTLE_ENDIAN);
    private static final Matrix4f VIEW = new Matrix4f();
    private static final Matrix4f VP = new Matrix4f();
    private static final Matrix4f INV = new Matrix4f();
    private static final float[] MAT = new float[16];

    private CameraData() {}

    public static void setProjection(Matrix4f projectionMatrix) {
        if (projectionMatrix != null) {
            LAST_PROJECTION.set(projectionMatrix);
            hasProjection = true;
        }
    }

    /** 返回 false 表示还没有可用矩阵，本帧跳过效果。 */
    public static boolean update(CameraRenderState camera, float sunAngle) {
        if (camera == null || !hasProjection || camera.viewRotationMatrix == null) return false;
        VIEW.set(camera.viewRotationMatrix);
        VIEW.translate((float) -camera.pos.x, (float) -camera.pos.y, (float) -camera.pos.z);
        VP.set(LAST_PROJECTION).mul(VIEW);
        VP.invert(INV);
        if (!Float.isFinite(INV.m00()) || !Float.isFinite(INV.m11()) || !Float.isFinite(INV.m22())) return false;
        INV.get(MAT);
        PARAMS.clear();
        for (int i = 0; i < 16; i++) PARAMS.putFloat(MAT[i]);
        PARAMS.putFloat((float) camera.pos.x);
        PARAMS.putFloat((float) camera.pos.y);
        PARAMS.putFloat((float) camera.pos.z);
        PARAMS.putFloat(-(float) Math.sin(sunAngle));
        PARAMS.putFloat((float) Math.cos(sunAngle));
        PARAMS.putFloat(0f);
        PARAMS.flip();
        return true;
    }

    public static ByteBuffer params() { return PARAMS; }
}
