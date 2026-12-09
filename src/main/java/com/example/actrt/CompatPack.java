package com.example.actrt;

import net.minecraftforge.fml.common.Loader;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/**
 * 随包附带的 Iris 兼容光影包。
 *
 * <p>ActiniumRT 需要自己的光影包：一组极简直通着色器，让 Iris 的延迟管线
 * 保持激活，从而拿到真实的场景深度。不支持其他光影包（会与 RT 光照
 * 冲突，且可能不暴露所需深度），因此除非禁用 {@code compatPack}，该包都会被
 * 安装并无条件选中。
 */
public final class CompatPack {
    private static final String PACK_NAME = "actrt-compat.zip";
    private static final String RESOURCE = "/assets/actrt/compat/actrt-compat.zip";
    private static boolean ensureTried;

    private CompatPack() {}

    /** preInit：安装该包，在运行中的 Iris 配置里选中它，并把选择持久化。 */
    public static void install() {
        if (!RtConfig.compatPack) {
            System.out.println("[ActiniumRT] compat pack disabled by config");
            return;
        }
        try {
            File configDir = Loader.instance().getConfigDir();
            File gameDir = configDir.getParentFile();
            File shaderpacks = new File(gameDir, "shaderpacks");
            if (!shaderpacks.isDirectory() && !shaderpacks.mkdirs()) {
                System.out.println("[ActiniumRT] compat pack: cannot create " + shaderpacks);
                return;
            }
            File out = new File(shaderpacks, PACK_NAME);
            try (InputStream in = CompatPack.class.getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    System.out.println("[ActiniumRT] compat pack: bundled resource missing");
                    return;
                }
                Files.copy(in, out.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            Boolean live = applyLiveIrisConfig();

            File irisCfg = new File(configDir, "shaders.properties");
            Properties props = new Properties();
            if (irisCfg.isFile()) {
                try (InputStream in = new FileInputStream(irisCfg)) {
                    props.load(in);
                }
            }
            props.setProperty("shaderPack", PACK_NAME);
            props.setProperty("enableShaders", "true");
            try (OutputStream os = new FileOutputStream(irisCfg)) {
                props.store(os, "ActiniumRT: bundled compatibility shaderpack");
            }
            System.out.println("[ActiniumRT] compat pack: path=" + out.getAbsolutePath()
                    + " selected=" + PACK_NAME + " liveApplied=" + live);
        } catch (Throwable t) {
            System.out.println("[ActiniumRT] compat pack install failed: " + t);
        }
    }

    /**
     * 首帧保护：如果 Iris 仍在用固定管线渲染（其配置在 preInit 之后才加载），
     * 就在运行中的配置里选中该包，并要求 Iris 重新加载。
     */
    public static void ensureActive() {
        if (!RtConfig.compatPack || ensureTried) return;
        ensureTried = true;
        try {
            Class<?> iris = Class.forName("net.coderbot.iris.Iris");
            Field pmF = iris.getDeclaredField("pipelineManager");
            pmF.setAccessible(true);
            Object pm = pmF.get(null);
            if (pm != null) {
                Object pipe = pm.getClass().getMethod("getPipelineNullable").invoke(pm);
                if (pipe != null && pipe.getClass().getName().endsWith("DeferredWorldRenderingPipeline")) {
                    return;
                }
            }
            if (!applyLiveIrisConfig()) return;
            iris.getMethod("loadShaderpack").invoke(null);
            System.out.println("[ActiniumRT] compat pack: forced shaderpack load");
        } catch (Throwable t) {
            System.out.println("[ActiniumRT] compat pack force-load failed: " + t);
        }
    }

    private static boolean applyLiveIrisConfig() {
        try {
            Class<?> iris = Class.forName("net.coderbot.iris.Iris");
            Field f = iris.getDeclaredField("irisConfig");
            f.setAccessible(true);
            Object cfg = f.get(null);
            if (cfg == null) return false;
            cfg.getClass().getMethod("setShaderPackName", String.class).invoke(cfg, PACK_NAME);
            cfg.getClass().getMethod("setShadersEnabled", boolean.class).invoke(cfg, true);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
