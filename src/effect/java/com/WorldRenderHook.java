package com.example.actrt;

import net.minecraft.client.Minecraft;
import net.minecraft.util.EnumHand;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.RenderSpecificHandEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.event.world.BlockEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import fw.DepthAccess;
import fw.ProjectionInfo;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * ray_query 通道的帧钩子。
 *
 * <p>第一人称在绘制手之前合成，手不会被阴影缓冲压暗；其他视角模式
 * 在 GUI 阶段开始时合成，位于 HUD 之前。两条路径都绘制一个全屏乘性
 * 四边形，并恢复它们用到的 GL 状态。
 */
@SideOnly(Side.CLIENT)
public class WorldRenderHook {
    private ShadowComposite immediate;
    private boolean compositeDone;
    private int depthWarnFrames;
    private static boolean depthWarnLogged;
    private static boolean depthActiveLogged;

    /** 第一人称：在绘制手之前合成。 */
    @SubscribeEvent
    public void onRenderHand(RenderSpecificHandEvent event) {
        if (!RtConfig.enabled || compositeDone || event.getHand() != EnumHand.MAIN_HAND) return;
        drawImmediate();
    }

    @SubscribeEvent
    public void onWorldLast(net.minecraftforge.client.event.RenderWorldLastEvent event) {
        // 此时世界投影仍然绑定：抓取 near/far 用于深度线性化。
        ProjectionInfo.capture();
        // F1（隐藏 GUI）会完全跳过 RenderGameOverlayEvent，同时隐藏第一人称
        // 手部，GUI 合成因此从不执行，所有 RT 效果都会消失。HUD 隐藏时改为
        // 在这里合成；此时世界渲染已经完成。
        Minecraft mc = Minecraft.getMinecraft();
        if (!RtConfig.enabled || !mc.gameSettings.hideGUI) return;
        if (compositeDone) {
            compositeDone = false;
            return;
        }
        compositeWorld(mc);
    }

    @SubscribeEvent
    public void onOverlayPre(RenderGameOverlayEvent.Pre event) {
        Minecraft mcNow = Minecraft.getMinecraft();
        if (mcNow.world != null && mcNow.player != null) {
            CompatPack.ensureActive();
        }
        if (!RtConfig.enabled) return;
        if (event.getType() != RenderGameOverlayEvent.ElementType.ALL) return;
        RtCapability.drawStatus(mcNow);
        if (compositeDone) {
            // 手部路径本帧已经合成过
            compositeDone = false;
        } else {
            compositeWorld(Minecraft.getMinecraft());
        }
    }

    /** 当前帧的全屏 RT 合成（屏幕空间的阴影/光照缓冲）。 */
    private void compositeWorld(Minecraft mc) {
            RtPass.renderShadowNow();
            int depthTex = RtConfig.depthMask ? DepthAccess.irisDepthTexture() : 0;
            if (depthTex > 0 && !depthActiveLogged) {
                depthActiveLogged = true;
                System.out.println("[ActiniumRT] depth alignment active: iris depth texture=" + depthTex);
            }
            if (RtConfig.depthMask && RtConfig.compatPack && depthTex <= 0
                    && !depthWarnLogged && ++depthWarnFrames > 120) {
                depthWarnLogged = true;
                System.out.println("[ActiniumRT] warning: depth alignment requested but the Iris"
                        + " compatibility pack is not active; is another shaderpack selected?");
            }
            // 只使用着色器合成：它仅按 R 通道的可见性相乘。
            // 旧的固定管线乘性路径会乘上全部 RGB 通道，
            // 而阴影贴图现在把 RT 深度存放在 G/B 中，
            // 那条路径会把深度值画到屏幕上（出现绿/黄/蓝色偏）。
            if (RtPass.lastShadow == null) return;
            if (immediate == null) {
                immediate = new ShadowComposite();
                immediate.init();
            }
            immediate.upload(RtPass.lastShadowW, RtPass.lastShadowH, RtPass.lastShadow);
            LightComposite.uploadShadow(RtPass.lastShadowW, RtPass.lastShadowH, RtPass.lastShadow);
            immediate.draw(mc.displayWidth, mc.displayHeight, depthTex,
                    ProjectionInfo.near, ProjectionInfo.far,
                    RtConfig.depthUpsample && RtConfig.downscale > 1);
            LightComposite.draw(depthTex, ProjectionInfo.near, ProjectionInfo.far);
    }

    /** 用裁剪空间四边形立即绘制（不碰投影/模型视图状态）。 */
    private void drawImmediate() {
        Minecraft mc = Minecraft.getMinecraft();
        RtPass.renderShadowNow();
        if (RtPass.lastShadow == null) {
            // 标记为已处理，避免 GUI 路径之后又在手上合成一次
            compositeDone = true;
            return;
        }
        if (immediate == null) {
            immediate = new ShadowComposite();
            immediate.init();
        }
        immediate.upload(RtPass.lastShadowW, RtPass.lastShadowH, RtPass.lastShadow);
        LightComposite.uploadShadow(RtPass.lastShadowW, RtPass.lastShadowH, RtPass.lastShadow);
        int depthTex = RtConfig.depthMask ? DepthAccess.irisDepthTexture() : 0;
        if (depthTex > 0 && !depthActiveLogged) {
            depthActiveLogged = true;
            System.out.println("[ActiniumRT] depth alignment active: iris depth texture=" + depthTex);
        }
        immediate.draw(mc.displayWidth, mc.displayHeight, depthTex,
                    ProjectionInfo.near, ProjectionInfo.far,
                    RtConfig.depthUpsample && RtConfig.downscale > 1);
        LightComposite.draw(depthTex, ProjectionInfo.near, ProjectionInfo.far);
        compositeDone = true;
    }

    // 方块/实体变化会使缓存的静态 RT 几何失效，使放置/破坏的方块
    // 及其阴影在下一帧更新。
    @SubscribeEvent
    public void onBlockBreak(BlockEvent.BreakEvent e) {
        SceneGeometry.markDirty();
    }

    @SubscribeEvent
    public void onBlockPlace(BlockEvent.PlaceEvent e) {
        SceneGeometry.markDirty();
    }

    @SubscribeEvent
    public void onMultiPlace(BlockEvent.MultiPlaceEvent e) {
        SceneGeometry.markDirty();
    }

    @SubscribeEvent
    public void onLeftClick(PlayerInteractEvent.LeftClickBlock e) {
        SceneGeometry.markDirty();
    }

    @SubscribeEvent
    public void onRightClick(PlayerInteractEvent.RightClickBlock e) {
        SceneGeometry.markDirty();
    }
}
