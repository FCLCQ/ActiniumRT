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

    public static synchronized boolean ensureLoaded(File configDir) {
        if (loaded) return available;
        loaded = true;
        try {
            File out = new File(configDir, "libactrt.so");
            // 每次都覆盖：jar 里的构建可能比上次解出的更新
            if (true) {
                InputStream in = RtNative.class.getResourceAsStream(
                        "/assets/actrt/native/arm64-v8a/libactrt.so");
                if (in == null) {
                    loadError = "asset not found";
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

    public static native void rtResize(int width, int height);
    public static native void rtShutdown();
}
