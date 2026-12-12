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
    public static float linearize(float depth) {
        float n = near;
        float f = far;
        return (n * f) / (f - depth * (f - n));
    }
}
