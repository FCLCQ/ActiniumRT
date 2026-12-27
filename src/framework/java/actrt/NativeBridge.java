package actrt;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/**
 * 加载随包附带的原生特效库（assets/actrt/native/arm64-v8a/libactrt.so）。
 *
 * 该库会被解压到 JVM 临时目录，因为 Android 的链接器不允许对共享存储中的文件调用
 * dlopen。
 */
public final class NativeBridge {
    private static boolean loaded = false;
    private static boolean available = false;
    private static String error = null;

    private NativeBridge() {}

    public static synchronized boolean ensureLoaded() {
        if (loaded) return available;
        loaded = true;
        try {
            File dir = new File(System.getProperty("java.io.tmpdir", "."), "actrt-native");
            File out = new File(dir, "libactrt.so");
            if (!dir.exists()) dir.mkdirs();
            InputStream in = NativeBridge.class.getResourceAsStream("/assets/actrt/native/arm64-v8a/libactrt.so");
            if (in == null) { error = "asset missing"; return false; }
            try (OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            } finally { in.close(); }
            System.load(out.getAbsolutePath());
            available = true;
        } catch (Throwable t) {
            error = t.toString();
            available = false;
        }
        return available;
    }

    public static boolean isAvailable() { return available; }
    public static String error() { return error; }

    /** 创建 Vulkan 设备。成功时返回 0。 */
    public static native int init();
    /**
     * 渲染一帧特效。
     *
     * @param sceneW/sceneH 场景快照的尺寸（RGBA8，原点在左下角）
     * @param scene        降采样后的场景颜色（sceneW*sceneH*4 字节）
     * @param out          输出的 RGBA8（width*height*4 字节）
     * @param depth        场景深度，float32 格式（depthW*depthH*4 字节），可为 null
     * @param depthW/depthH 深度快照的尺寸；为 0 时关闭深度输入
     */
    /** 原生库中已注册的通道数量（未初始化时为 0）。 */
    public static native int passCount();

    /** 设备摘要：设备名、厂商、API 版本、类型、驱动版本、特性与扩展计数。 */
    public static native String deviceInfo();

    /** 上一次 render 的耗时：高 32 位 dispatch 微秒，低 32 位提交与检查微秒。 */
    public static native long lastTimings();

    /** 创建一个可读写的存储缓冲；id 由调用方给出，重复使用同 id 会替换旧缓冲。 */
    public static native int createBuffer(int id, int size);

    /** 把字节写入指定缓冲，超出容量的部分忽略。 */
    public static native int uploadBuffer(int id, ByteBuffer data, int size);

    /** 把缓冲绑到 binding 0 的槽位 0..3；id 传 0 恢复默认。 */
    public static native int bindBuffer(int slot, int id);

    /** 设备是否启用了加速结构（BLAS/TLAS）。 */
    public static native int hasAccel();

    /** 设备是否启用了 ray_query。 */
    public static native int hasRayQuery();

    /** 用缓冲资源里的三角形汤构建底层加速结构；vertexCount 需为 3 的倍数。 */
    /**
     * 构建底层的 BLAS。
     *
     * @param opaque 1 = 几何标记为不透明（硬件直接提交最近命中）；0 = 非不透明，
     *               命中作为 candidate 交给着色器按纹理 alpha 裁剪（用来给树叶/植物/冰晶做镂空）。
     */
    public static native int buildBlas(int id, int vertexBufferId, int vertexCount, int opaque);

    /** 把一个暂时不用的 BLAS 移入延迟销毁队列（新 TLAS 构建成功后再 flush）。 */
    public static native int retireAccel(int id);

    /** 释放不再使用的缓冲（不能是仍绑在槽位里的缓冲；原生会等待 GPU 空闲）。 */
    public static native int releaseBuffer(int id);

    /** 设置阴影相机：22 个 float = invViewProj(16，列主序) + 相机位置(3) + 太阳方向(3)。 */
    public static native int setEffectCamera(ByteBuffer data);

    /** 延迟销毁旧 BLAS（内部等待 GPU 空闲；新 TLAS 构建成功后调用）。 */
    public static native int flushRetired();

    /** 带偏移上传：把 data 的 size 字节写到缓冲 offset 处（段几何写入共享 aux 缓冲）。 */
    public static native int uploadBufferRange(int id, int offset, ByteBuffer data, int size);

    /**
     * 构建顶层加速结构（TLAS）。
     * 实例缓冲布局：每个实例 13 个 float —— [blasId, 3x4 变换矩阵（行主序）]。
     */
    public static native int buildTlas(int id, int instanceBufferId, int instanceCount);

    /** 把加速结构接到 binding 2；id 传 0 解绑。 */
    public static native int bindAccel(int id);

    /** 设置输出格式：0 = RGBA8（每像素 4 字节），1 = RGBA32F（每像素 16 字节原始浮点）。 */
    public static native int setOutputFormat(int format);

    /** 按当前输出格式计算 out 缓冲所需字节数。 */
    public static int outBytes(int width, int height, int format) {
        return width * height * (format == 1 ? 16 : 4);
    }

    /** 开始一帧：上传场景与深度快照，打开命令缓冲。 */
    public static native int beginFrame(int sceneW, int sceneH, ByteBuffer scene,
                                        ByteBuffer depth, int depthW, int depthH);

    /** 在已开始的帧里记录一个通道（可多次调用，全部进同一次提交）。 */
    public static native int framePass(int pass, int width, int height, float time);

    /** 结束一帧：提交一次并延迟读回。 */
    public static native int endFrame(int width, int height, ByteBuffer out);

    /** 设置校验开关；需在 init() 之前调用。 */
    public static native int setValidation(int on);

    /** 设置自定义 Vulkan ICD json 路径（例如 Turnip）；需在 init() 之前调用，返回 1 表示已接受。 */
    public static native int setVulkanIcd(String path);

    /** 最近一次加速结构构建的诊断信息（BLAS/TLAS 尺寸、实例数、设备地址）。 */
    public static native String accelDebug();

    /** 运行时断言计数与最近的消息；"0" 表示没有违反状态机约定。 */
    public static native String checkLog();

    /** 是否启用了 validation layer（由 ACTRT_VALIDATION=1 或 -Dactrt.validation=1 开启）。 */
    public static native int validationEnabled();

    /** 最近若干条 validation 消息，换行分隔。 */
    public static native String validationLog();

    /** 等待待处理的读回完成并取出结果；0 成功、1 无待处理、4 超时。 */
    public static native int waitReadback(int width, int height, ByteBuffer out);

    /** 上一帧各通道的 GPU 微秒，写入 u32 数组；返回实际写入数量。 */
    public static native int passTimings(ByteBuffer outMicros, int count);

    /**
     * 创建输入纹理；format 0 = RGBA8、1 = RGBA16F；
     * filter 0 = 最近邻、1 = 线性；wrap 0 = clamp、1 = repeat。
     */
    public static native int createTexture(int id, int width, int height, int format,
                                           int filter, int wrap);

    /** 上传纹理内容（RGBA8 每像素 4 字节，RGBA16F 每像素 8 字节）。 */
    public static native int uploadTexture(int id, ByteBuffer data, int size);

    /** 把纹理接到 binding 1 的槽位 0..3；id 传 0 恢复场景色。 */
    public static native int bindTexture(int slot, int id);

    /** dispatch 微秒（从 lastTimings 解包）。 */
    public static long dispatchMicros(long t) { return (t >>> 32) & 0xFFFF_FFFFL; }

    /** 提交与检查微秒（从 lastTimings 解包）。 */
    public static long submitMicros(long t) { return t & 0xFFFF_FFFFL; }

    /** 创建与销毁的 Vulkan 句柄差；0 表示没有泄漏。 */
    public static native long liveHandles();

    /** 把用户自行编译的 SPIR-V 计算着色器注册为新通道；返回其索引，失败返回 -1。 */
    public static native int registerPass(ByteBuffer spirv, int size);

    /** 销毁所有已注册的通道（包含内置通道）。 */
    public static native void clearPasses();

    public static native int render(int pass, int width, int height, float time,
                                    int sceneW, int sceneH, ByteBuffer scene, ByteBuffer out,
                                    ByteBuffer depth, int depthW, int depthH);
    public static native void shutdown();
}
