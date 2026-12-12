package com.example.actrt;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.relauncher.Side;

/**
 * ActiniumRT 入口类。
 *
 * <p>为 Outlands/Actinium 1.12.2 客户端提供硬件 ray_query 太阳阴影与 RTAO。
 * 原生后端在 preInit 阶段从 jar 中解出，渲染钩子只在客户端侧注册，
 * 服务端不加载这些钩子。
 */
@Mod(modid = ActiniumRt.MODID, name = "ActiniumRT", version = ActiniumRt.VERSION,
     acceptedMinecraftVersions = "[1.12.2]", clientSideOnly = true,
     dependencies = "required-after:actinium")
public class ActiniumRt {
    public static final String MODID = "actrt";
    /** 需与 Gradle 工程版本保持一致（见 build.gradle）。 */
    public static final String VERSION = "0.1.0";

    public static final org.apache.logging.log4j.Logger LOG =
            org.apache.logging.log4j.LogManager.getLogger("ActiniumRT");

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent e) {
        // 缺少某项能力时不能中断游戏启动：整个引导流程都被保护起来，
        // 环境无法运行时由 RtCapability 关闭相应功能。
        try {
            bootstrap(e);
        } catch (Throwable t) {
            System.out.println("[ActiniumRT] preInit failed, RT stays disabled: " + t);
            LOG.warn("preInit failed", t);
        }
    }

    private void bootstrap(FMLPreInitializationEvent e) {
        System.out.println("[ActiniumRT] preInit");
        RtConfig.load(e.getSuggestedConfigurationFile());
        CompatPack.install();
        // Android 的链接器只允许从应用私有目录 dlopen，因此把随包附带的库
        // 解到 JVM 的 tmpdir（FCL：/data/user/0/<pkg>/cache/fclauncher）。
        java.io.File configDir = new java.io.File(
                System.getProperty("java.io.tmpdir", "."), "actrt-native");
        // 可选：让 RenderDoc 的 Vulkan 隐式层生效，必须在原生 rtInit 建实例之前。
        // 用 -Dactrt.renderdoc=true 开启；没有 RenderDoc 时返回 false，不影响启动。
        if (Boolean.getBoolean("actrt.renderdoc")) {
            boolean enabled = RtJgdt.enableRenderDocLayer();
            LOG.warn("renderdoc layer enabled={}", enabled);
            System.out.println("[ActiniumRT] renderdoc layer enabled=" + enabled);
        }
        boolean ok = RtNative.ensureLoaded(configDir);
        LOG.warn("native loaded={} err={}", ok, RtNative.loadError());
        if (ok) {
            int rc = RtNative.rtInit();
            LOG.warn("rtInit rc={}", rc);
            if (rc != 0) RtCapability.reportNativeRc(rc);
            System.out.println("[ActiniumRT] native loaded, rtInit rc=" + rc);
        } else {
            System.out.println("[ActiniumRT] native load failed: " + RtNative.loadError());
        }
        RtCapability.evaluate(e.getSuggestedConfigurationFile().getParentFile());
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent e) {
        try {
            registerClientHooks(e);
        } catch (Throwable t) {
            System.out.println("[ActiniumRT] init failed, RT stays disabled: " + t);
            LOG.warn("init failed", t);
        }
    }

    private void registerClientHooks(FMLInitializationEvent e) {
        LOG.warn("init: enabled={} downscale={}", RtConfig.enabled, RtConfig.downscale);
        if (e.getSide() == Side.CLIENT) {
            MinecraftForge.EVENT_BUS.register(new WorldRenderHook());
            // 客户端命令 /actrt report 写出数值诊断，代替截图反馈。
            try {
                net.minecraftforge.client.ClientCommandHandler.instance
                        .registerCommand(new RtReportCommand());
            } catch (Throwable t) {
                LOG.warn("report command unavailable: {}", t.toString());
            }
            // 在 Actinium/Reese's Sodium Options 界面中加入 "Actinium RT" 页面。
            // 走反射调用，宿主缺少 embeddium API 时 mod 仍能启动。
            try {
                Class.forName("com.example.actrt.RtOptionsPage")
                        .getMethod("register").invoke(null);
            } catch (Throwable t) {
                LOG.warn("options page unavailable: {}", t.toString());
            }
        }
    }
}
