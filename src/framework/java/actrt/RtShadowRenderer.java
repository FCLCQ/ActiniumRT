package actrt;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.Vec3d;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.event.world.BlockEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.BufferUtils;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 1.12.2 光线追踪太阳阴影的渲染事件：
 * RenderWorldLast 捕获投影；GUI 阶段用 Iris 深度重建世界坐标，在光追 TLAS 上算阴影，
 * 结果以乘法混合叠到世界画面；客户端 tick 更新真实方块模型几何/TLAS。
 */
public final class RtShadowRenderer {
    private static final int PASS_WORLD_EFFECT = 4;
    private static ByteBuffer scene;
    private static ByteBuffer out;
    private static ByteBuffer cam;
    private static int sceneW, sceneH, outW, outH;
    private static long startNs = System.nanoTime();
    private static boolean loggedEnabled;
    private static long lastWarn;

    @SubscribeEvent
    public void onWorldLast(RenderWorldLastEvent event) {
        ProjectionInfo.capture();
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        try { RtWorld112.tick(); }
        catch (Throwable t) { warn("世界几何 tick 失败: " + t); }
    }

    @SubscribeEvent
    public void onBlockBreak(BlockEvent.BreakEvent event) {
        RtWorld112.enqueueBlockChanged(event.getWorld(), event.getPos());
    }

    @SubscribeEvent
    public void onBlockPlace(BlockEvent.PlaceEvent event) {
        RtWorld112.enqueueBlockChanged(event.getWorld(), event.getPos());
    }

    @SubscribeEvent
    public void onOverlayPre(RenderGameOverlayEvent.Pre event) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.player == null) return;
        CompatPack.ensureActive();
        if (event.getType() != RenderGameOverlayEvent.ElementType.ALL) return;
        if (!NativeBridge.isAvailable() || NativeBridge.hasAccel() != 1 || NativeBridge.hasRayQuery() != 1) return;
        if (!RtWorld112.isReady() || !RtWorld112.hasAux()) {
            warn("等待世界几何/TLAS 构建完成（阴影尚未启用）");
            return;
        }
        int w = Math.max(1, mc.displayWidth / 4);
        int h = Math.max(1, mc.displayHeight / 4);
        if (!DepthCapture.capture(w, h)) {
            warn("深度捕获失败：需要 Iris/Angelica 延迟管线（兼容包尚未生效？）");
            return;
        }
        float partial = mc.getRenderPartialTicks();
        float[] invVP = ProjectionInfo.inverseViewProjection();
        if (invVP == null) { warn("相机逆视图投影矩阵不可用"); return; }
        Entity view = mc.getRenderViewEntity();
        if (view == null) return;
        Vec3d eye = view.getPositionEyes(partial);
        float sunAngle = mc.world.getCelestialAngleRadians(partial);
        float sx = (float) -Math.sin(sunAngle), sy = (float) Math.cos(sunAngle);
        if (sy <= 0.02f) return; // 太阳在地平线下：不画阴影

        if (cam == null) cam = BufferUtils.createByteBuffer(22 * 4).order(ByteOrder.nativeOrder());
        cam.clear();
        for (int i = 0; i < 16; i++) cam.putFloat(invVP[i]);
        cam.putFloat((float) eye.x).putFloat((float) eye.y).putFloat((float) eye.z);
        cam.putFloat(sx).putFloat(sy).putFloat(0f);
        cam.flip();
        if (NativeBridge.setEffectCamera(cam) != 0) return;

        int n = w * h * 4;
        if (scene == null || sceneW != w || sceneH != h) {
            scene = BufferUtils.createByteBuffer(n);
            sceneW = w; sceneH = h;
        }
        if (out == null || outW != w || outH != h) {
            out = BufferUtils.createByteBuffer(n);
            outW = w; outH = h;
        }
        ByteBuffer depth = DepthCapture.pixels();
        int rc = NativeBridge.bindAccel(RtWorld112.tlasId());
        if (rc == 0) rc = NativeBridge.bindBuffer(4, RtWorld112.auxHeaderId());
        if (rc == 0) rc = NativeBridge.bindBuffer(5, RtWorld112.auxVertId());
        if (rc != 0) { warn("绑定光追资源失败 rc=" + rc); return; }
        float t = (System.nanoTime() - startNs) / 1e9f;
        rc = NativeBridge.render(PASS_WORLD_EFFECT, w, h, t, w, h, scene, out, depth, w, h);
        // 无论成功与否都把绑定恢复，避免影响其他通道/自检
        NativeBridge.bindAccel(0);
        NativeBridge.bindBuffer(4, 0);
        NativeBridge.bindBuffer(5, 0);
        if (rc != 0) { warn("阴影像素通道失败 rc=" + rc); return; }
        out.clear();
        byte[] rgba = new byte[n];
        out.get(rgba);
        boolean any = false;
        for (int i = 0; i < rgba.length; i++) { if (rgba[i] != 0) { any = true; break; } }
        if (!any) { warn("阴影像素缓冲为空（延迟读回尚未就绪/深度无效）"); return; }
        ShadowComposite.upload(w, h, rgba);
        ShadowComposite.draw();
        if (!loggedEnabled) {
            loggedEnabled = true;
            FrameworkMod.LOG.info("[actrt] 光线追踪阴影已启用 分辨率={}x{} 路径=硬件光追(TLAS+ray_query)",
                    w, h);
        }
    }

    private static void warn(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastWarn > 5000L) {
            lastWarn = now;
            FrameworkMod.LOG.warn("[actrt] " + msg);
        }
    }
}
