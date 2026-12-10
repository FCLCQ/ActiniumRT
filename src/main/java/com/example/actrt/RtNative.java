package com.example.actrt;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

/**
 * libactrt.so（Vulkan ray_query 后端）的 JNI 桥，首次使用时从 mod jar 中解出。
 * 所有方法都是可选的：调用方必须处理 {@link #isAvailable()} 返回 false 的情况。
 */
public final class RtNative {
    private static boolean loaded = false;
    private static boolean available = false;
    private static String loadError = null;

    private RtNative() {}

    /**
     * 是否运行在 Android 上。不能只看 os.name：Android 的 os.name 是 "Linux"，
     * 启动器通常只额外设置 os.version（例如 FCL 传 -Dos.version=Android-16），
     * 所以这里用多个特征判断，任一命中即认为是 Android。
     */
    public static boolean isAndroid() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (os.contains("android")) return true;
        String ver = System.getProperty("os.version", "").toLowerCase(java.util.Locale.ROOT);
        if (ver.contains("android")) return true;
        String vendor = System.getProperty("java.vendor", "").toLowerCase(java.util.Locale.ROOT);
        if (vendor.contains("android")) return true;
        // 不用 /system/build.prop 或 android.os.Build 判据：在 Android 上跑的 proot
        // 桌面环境里这两者同样存在，会把桌面误判成 Android。上面三个属性足够区分。
        String vm = System.getProperty("java.vm.name", "").toLowerCase(java.util.Locale.ROOT);
        return vm.contains("dalvik");
    }

    /** 当前系统与架构对应的资源目录；不支持时返回 null。 */
    public static String platformTag() {
        String arch = System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT);
        boolean arm64 = arch.contains("aarch64") || arch.contains("arm64");
        boolean x64 = arch.contains("x86_64") || arch.contains("amd64");
        if (isAndroid()) return arm64 ? "arm64-v8a" : null;
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (os.contains("linux")) return x64 ? "linux-x86_64" : (arm64 ? "linux-aarch64" : null);
        if (os.contains("windows")) return x64 ? "windows-x86_64" : null;
        return null;
    }

    public static synchronized boolean ensureLoaded(File configDir) {
        if (loaded) return available;
        loaded = true;
        try {
            String tag = platformTag();
            if (tag == null) {
                loadError = "不支持的平台: " + System.getProperty("os.name") + " / "
                        + System.getProperty("os.arch");
                return false;
            }
            // 桌面平台的文件名由 System.mapLibraryName 决定（Windows 为 actrt.dll）。
            String libName = System.mapLibraryName("actrt");
            String resource = "/assets/actrt/native/" + tag + "/" + libName;
            File out = new File(configDir, libName);
            // 每次都覆盖：jar 里的构建可能比上次解出的更新
            InputStream in = RtNative.class.getResourceAsStream(resource);
            if (in == null) {
                loadError = "jar 内没有 " + resource;
                return false;
            }
            if (!configDir.exists()) configDir.mkdirs();
            try (OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            } finally {
                in.close();
            }
            System.load(out.getAbsolutePath());
            available = true;
        } catch (Throwable t) {
            loadError = t.toString();
            available = false;
        }
        return available;
    }

    public static boolean isAvailable() { return available; }

    /** 原生库已成功加载时返回 true。 */
    public static boolean ensureLoaded() { return available; }
    public static String loadError() { return loadError; }

    /** 创建 Vulkan 设备并检查 ray_query/AS 支持。返回 0 表示正常。 */
    public static native int rtInit();
    /** 三角面片集合场景（烘焙后的方块模型 + 盒体）；depth 参数保留但不再读取。 */
    public static native int rtShadowWorldTri(int width, int height, FloatBuffer depth,
                                              FloatBuffer vertices, int vertexCount,
                                              FloatBuffer transVertices, int transVertexCount,
                                              FloatBuffer dynVertices, int dynVertexCount,
                                              FloatBuffer shadowVertices, int shadowVertexCount,
                                              int aoStrength, int aoSamples,
                                              FloatBuffer vp, FloatBuffer camera, ByteBuffer outShadow,
                                              FloatBuffer lights, int lightCount, ByteBuffer outLight,
                                              int staticRevision);

    /**
     * 返回 rtInit 时探测到的设备与驱动信息（设备名、厂商、Vulkan 版本、驱动版本、设备类型、
     * 光追扩展支持情况）。旧版 .so 没有这个符号，调用方必须捕获异常并退回占位文本。
     */
    public static native String rtDeviceInfo();

    /** 上传 MC 光照网格（头部 8 个 float + 每格一个打包值）。旧版 .so 没有该符号，调用方需捕获。 */
    public static native int rtSetLightGrid(FloatBuffer grid, int floatCount);

    /** 原生耗时：高 32 位为 dispatch 微秒均值，低 32 位为回读微秒均值。 */
    public static native long rtTimings();

    public static native void rtResize(int width, int height);
    public static native void rtShutdown();
}
