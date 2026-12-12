package actrt;

import net.minecraft.client.Minecraft;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.nio.ByteBuffer;

/**
 * 用于 Outlands/Forge 1.12.2 客户端 GPU 计算特效的最小 MIT 授权框架。
 *
 * 流程：RenderGameOverlayEvent.Pre（GUI 阶段）-> 原生特效 -> GL 纹理 -> 全屏四边形。
 * 把原生着色器换成自己的特效即可；其余管线保持不变。
 */
public class FrameworkMod {
    public static final String MODID = "actrt";
    private static FrameworkMod instance;
    public static final Logger LOG = LogManager.getLogger("actrt");

    private static String status = null;
    private static long statusUntil = 0L;

    private static ByteBuffer out;
    private static ByteBuffer scene;
    private static ByteBuffer full;
    private static ByteBuffer ping;
    private static byte[] passResult;
    private static int outW, outH, sceneW, sceneH, fullW, fullH;
    private static long startNs = System.nanoTime();

    /**
     * 计算管线的可选启动入口：加载原生库、初始化设备并注册叠加层监听器。
     * 本仓库的 jar 不会从模组容器启动它，需要计算特效的模组
     * 要在自己的初始化代码里调用本方法；仅仅把它放进 classpath
     * 不会运行任何东西。
     */
    public static synchronized void install() {
        if (instance != null) return;
        // 与原先 preInit 的顺序一致：先装兼容包并选中，再初始化设备，否则深度输入没有来源。
        CompatPack.install();
        instance = new FrameworkMod();
        instance.start();
        MinecraftForge.EVENT_BUS.register(instance);
    }

    private void start() {
        if (!NativeBridge.ensureLoaded()) {
            status = "actrt: native unavailable (" + NativeBridge.error() + ")";
            LOG.warn("native library unavailable: {}", NativeBridge.error());
            return;
        }
        int rc = NativeBridge.init();
        if (rc == 0) {
            Runtime.getRuntime().addShutdownHook(new Thread(NativeBridge::shutdown, "actrt-cache"));
        }
        ShaderReloader.tick();
        status = rc == 0
                ? "actrt: native ready (" + NativeBridge.passCount() + " passes)"
                : "actrt: init failed rc=" + rc;
        statusUntil = System.currentTimeMillis() + 6000;
        LOG.warn("native init rc={}", rc);
    }

    private void drawStatus(Minecraft mc) {
        if (status == null || System.currentTimeMillis() > statusUntil) return;
        try {
            int sw = new net.minecraft.client.gui.ScaledResolution(mc).getScaledWidth();
            int tw = mc.fontRenderer.getStringWidth(status);
            mc.fontRenderer.drawStringWithShadow(status, Math.max(4, (sw - tw) / 2), 6, 0xFFE0E0E0);
        } catch (Throwable ignored) {
        }
    }

    /** 世界投影在这里仍处于绑定状态：在此捕获真实的近、远裁剪面。 */
    @SubscribeEvent
    public void onWorldLast(RenderWorldLastEvent event) {
        ProjectionInfo.capture();
    }

    @SubscribeEvent
    public void onOverlayPre(RenderGameOverlayEvent.Pre event) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null) return;
        // 首次拿到世界的帧：确认 Iris 确实在运行兼容着色器包。
        CompatPack.ensureActive();
        if (event.getType() != RenderGameOverlayEvent.ElementType.ALL) return;
        if (!NativeBridge.isAvailable()) return;

        int w = Math.max(1, mc.displayWidth / 2);
        int h = Math.max(1, mc.displayHeight / 2);
        int n = w * h * 4;
        if (out == null || outW != w || outH != h) {
            out = BufferUtils.createByteBuffer(n);
            outW = w; outH = h;
        }
        int sw = w;
        int sh = h;
        int fw = Math.max(1, mc.displayWidth);
        int fh = Math.max(1, mc.displayHeight);
        if (full == null || fullW != fw || fullH != fh) {
            full = BufferUtils.createByteBuffer(fw * fh * 4);
            fullW = fw; fullH = fh;
        }
        if (scene == null || sceneW != sw || sceneH != sh) {
            scene = BufferUtils.createByteBuffer(sw * sh * 4);
            sceneW = sw; sceneH = sh;
        }
        if (!SceneCapture.capture(fw, fh, sw, sh, scene)) {
            // 尺寸变化后的第一帧：还没有异步数据
            return;
        }
        // 特效分辨率下的真实场景深度（与特效输出使用同一网格）。
        boolean haveDepth = DepthCapture.capture(w, h);
        ByteBuffer depth = haveDepth ? DepthCapture.pixels() : null;
        int depthW = haveDepth ? w : 0;
        int depthH = haveDepth ? h : 0;
        out.clear();
        float t = (System.nanoTime() - startNs) / 1e9f;
        if (ping == null || ping.capacity() != n) ping = BufferUtils.createByteBuffer(n);
        if (passResult == null || passResult.length != n) passResult = new byte[n];

        // 通道链：每个已注册的通道按顺序执行，各自采样上一个通道的结果。
        int rc = 0;
        ShaderReloader.tick();
        int passes = NativeBridge.passCount();
        if (passes <= 0) return;
        ByteBuffer input = scene;
        int inW = sw, inH = sh;
        for (int pass = 0; pass < passes; pass++) {
            out.clear();
            rc = NativeBridge.render(pass, w, h, t, inW, inH, input, out, depth, depthW, depthH);
            if (rc != 0) break;
            if (pass + 1 < passes) {
                out.clear();
                out.get(passResult);
                ping.clear();
                ping.put(passResult).flip();
                input = ping;
                inW = w; inH = h;
            }
        }
        if (rc != 0) {
            status = "actrt: effect failed rc=" + rc;
            statusUntil = System.currentTimeMillis() + 3000;
            return;
        }
        byte[] rgba = new byte[n];
        out.clear();
        out.get(rgba);
        EffectComposite.upload(w, h, rgba);
        EffectComposite.draw();
        drawStatus(mc);
    }
}
