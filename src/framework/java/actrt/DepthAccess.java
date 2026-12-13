package actrt;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * 在 Iris 的延迟（着色器）管线处于活动状态时取得真实场景深度。
 *
 * <p>Iris 在 {@code RenderTargets} 上保留了专门的深度拷贝；普通帧缓冲的深度纹理
 * 无法通过 SDL-GPU 的 GL 层采样。"no hand" 深度拷贝优先使用：它包含不透明地形、
 * 实体和半透明几何体，但不包含第一人称手部，而手部在我们的合成
 * 之后才绘制，取用深度时不需要它。
 *
 * <p>Iris 跑固定管线（没有着色器包，或管线不是延迟管线）时返回 0，任何失败
 * 情况下也返回 0；这两种情况特效都照常运行，只是没有深度输入。
 *
 * <p>反射得到的字段与方法句柄只解析一次并缓存；管线管理器本身每次调用都重新读取，
 * 因为着色器包被（重新）加载时它可能被替换掉。
 */
public final class DepthAccess {
    private static boolean resolved, failed, logged;
    private static Field pipelineManagerField;
    private static Method getPipeline;
    private static Method getRenderTargets;
    private static Method getDepthNoHand;
    private static Method getDepthNoTranslucents;
    private static Method getDepth;
    /** colortex1 的世界空间法线纹理（兼容包写入）。 */
    private static Method getRenderTargetByIndex;
    private static final Map<Class<?>, Method> MAIN_TEXTURE = new HashMap<>();
    private static final Map<Class<?>, Method> TEXTURE_ID = new HashMap<>();

    private DepthAccess() {}

    /** 当前 Iris 场景深度的纹理 id；没有活动的延迟管线时返回 0。 */
    public static int irisDepthTexture() {
        if (!resolved) resolve();
        if (failed) return 0;
        try {
            Object pipelineManager = pipelineManagerField.get(null);
            if (pipelineManager == null) return 0;
            Object pipe = getPipeline.invoke(pipelineManager);
            if (pipe == null || !pipe.getClass().getName().endsWith("DeferredWorldRenderingPipeline")) {
                return 0;
            }
            Object targets = getRenderTargets.invoke(pipe);
            if (targets == null) return 0;
            for (Method m : new Method[]{getDepthNoHand, getDepthNoTranslucents}) {
                if (m == null) continue;
                int id = textureId(m.invoke(targets));
                if (id > 0) return id;
            }
            return textureId(getDepth.invoke(targets));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * 当前 Iris 的 colortex{index} 纹理 id。索引 1 是兼容包写入的世界空间法线；
     * 索引 0 是颜色，可用于对照验证读回路径本身是否正常。
     */
    /** 任意 colortex 索引的纹理 id；不存在时返回 0。 */
    public static int irisColorTexture(int index) {
        if (!resolved) resolve();
        if (failed || getRenderTargetByIndex == null) return 0;
        try {
            Object pipelineManager = pipelineManagerField.get(null);
            if (pipelineManager == null) return 0;
            Object pipe = getPipeline.invoke(pipelineManager);
            if (pipe == null || !pipe.getClass().getName().endsWith("DeferredWorldRenderingPipeline")) {
                return 0;
            }
            Object targets = getRenderTargets.invoke(pipe);
            if (targets == null) return 0;
            Object rt = getRenderTargetByIndex.invoke(targets, index);
            if (rt == null) return 0;
            Method m = MAIN_TEXTURE.get(rt.getClass());
            if (m == null) {
                m = rt.getClass().getMethod("getMainTexture");
                m.setAccessible(true);
                MAIN_TEXTURE.put(rt.getClass(), m);
            }
            Object id = m.invoke(rt);
            return id instanceof Integer ? (Integer) id : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** colortex1：兼容包写入的世界空间法线。 */
    public static int irisNormalTexture() { return irisColorTexture(1); }

    private static int textureId(Object target) {
        if (target == null) return 0;
        try {
            Method m = TEXTURE_ID.get(target.getClass());
            if (m == null) {
                m = target.getClass().getMethod("getTextureId");
                m.setAccessible(true);
                TEXTURE_ID.put(target.getClass(), m);
            }
            Object id = m.invoke(target);
            return id instanceof Integer ? (Integer) id : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void resolve() {
        resolved = true;
        try {
            Class<?> iris = Class.forName("net.coderbot.iris.Iris");
            pipelineManagerField = iris.getDeclaredField("pipelineManager");
            pipelineManagerField.setAccessible(true);
            getPipeline = pipelineManagerField.getType().getMethod("getPipelineNullable");
            Class<?> deferred = Class.forName(
                    "net.coderbot.iris.pipeline.DeferredWorldRenderingPipeline");
            getRenderTargets = deferred.getDeclaredMethod("getRenderTargets");
            getRenderTargets.setAccessible(true);
            Class<?> targets = Class.forName("net.coderbot.iris.rendertarget.RenderTargets");
            getDepthNoHand = targets.getMethod("getDepthTextureNoHand");
            getDepthNoTranslucents = targets.getMethod("getDepthTextureNoTranslucents");
            getDepth = targets.getMethod("getDepthTexture");
            getRenderTargetByIndex = targets.getMethod("get", int.class);
        } catch (Throwable t) {
            failed = true;
            if (!logged) {
                logged = true;
                FrameworkMod.LOG.warn("iris depth unavailable: {}", t.toString());
            }
        }
    }
}
