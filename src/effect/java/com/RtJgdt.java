package com.example.actrt;

import java.lang.reflect.Method;

/**
 * 与 Actinium 调试栈（JGDT）的可选对接。
 *
 * <p>JGDT 只在 Actinium 的 DEBUG 产物里存在，正式 jar 没有。因此这里全部走反射：
 * 类不存在时每个入口都退化成空操作，不产生类加载错误，也不拖慢正常路径。
 *
 * <p>已验证的签名（net.morphismmc.jgdt 0.1.0，javap 核对）：
 * <ul>
 *   <li>{@code Profiler.zone(String) -> ProfileScope}（AutoCloseable）</li>
 *   <li>{@code Profiler.mark(String)}、{@code Profiler.plot(String, long)}</li>
 *   <li>{@code RenderDoc.enableVulkanImplicitLayer() -> boolean}</li>
 * </ul>
 */
final class RtJgdt {

    private static boolean resolved;
    private static Method zoneMethod;
    private static Method markMethod;
    private static Method plotLong;
    private static Method enableLayer;
    private static boolean zoneFailed;

    private RtJgdt() {}

    private static void resolve() {
        if (resolved) return;
        resolved = true;
        try {
            Class<?> profiler = Class.forName("net.morphismmc.jgdt.profiler.Profiler");
            zoneMethod = profiler.getMethod("zone", String.class);
            markMethod = profiler.getMethod("mark", String.class);
            plotLong = profiler.getMethod("plot", String.class, long.class);
        } catch (Throwable ignored) {
        }
        try {
            Class<?> rd = Class.forName("net.morphismmc.jgdt.renderdoc.RenderDoc");
            enableLayer = rd.getMethod("enableVulkanImplicitLayer");
        } catch (Throwable ignored) {
        }
    }

    /** 是否检测到 JGDT 的性能后端。 */
    static boolean profilerAvailable() {
        resolve();
        return zoneMethod != null;
    }

    /** 开一个区间；调用方必须 close。JGDT 不存在时返回一个空对象。 */
    static Scope zone(String name) {
        resolve();
        if (zoneMethod == null || zoneFailed) return Scope.NOOP;
        try {
            return new Scope(zoneMethod.invoke(null, name));
        } catch (Throwable t) {
            zoneFailed = true;   // 只失败一次，后续直接走空实现
            return Scope.NOOP;
        }
    }

    static void mark(String name) {
        resolve();
        if (markMethod == null) return;
        try {
            markMethod.invoke(null, name);
        } catch (Throwable ignored) {
        }
    }

    static void plot(String name, long value) {
        resolve();
        if (plotLong == null) return;
        try {
            plotLong.invoke(null, name, value);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 让 RenderDoc 的 Vulkan 隐式层在 vkCreateInstance 时被加载。
     * 必须在原生 rtInit 之前调用；返回 false 表示未启用。
     */
    static boolean enableRenderDocLayer() {
        resolve();
        if (enableLayer == null) return false;
        try {
            Object r = enableLayer.invoke(null);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 区间句柄；close 时结束区间。 */
    static final class Scope implements AutoCloseable {
        static final Scope NOOP = new Scope(null);
        private final Object inner;

        private Scope(Object inner) {
            this.inner = inner;
        }

        @Override
        public void close() {
            if (inner instanceof AutoCloseable) {
                try {
                    ((AutoCloseable) inner).close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
