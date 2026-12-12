package actrt;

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
 * 随包附带的 Iris 兼容着色器包。
 *
 * <p>actfx 需要自己的着色器包：一组最小的直通着色器，用来保持 Iris 的延迟管线
 * 处于活动状态，从而拿到真实场景深度。不支持其他着色器包（它们未必暴露我们依赖
 * 的深度拷贝），因此除非设置 {@code -Dactfx.noCompatPack=true}，
 * 本包会被无条件安装并选中。
 */
public final class CompatPack {
    private static final String PACK_NAME = "actfx-compat.zip";
    private static final String RESOURCE = "/assets/actfx/compat/actfx-compat.zip";
    private static final boolean DISABLED = Boolean.getBoolean("actfx.noCompatPack");
    private static boolean installed;
    private static boolean ensureTried;

    private CompatPack() {}

    /** preInit 阶段：安装该包，在运行中的 Iris 配置里选中它，并把这个选择持久化。 */
    public static void install() {
        if (DISABLED) {
            FrameworkMod.LOG.info("compat pack disabled by actfx.noCompatPack");
            return;
        }
        if (installed) return;
        installed = true;
        try {
            File configDir = Loader.instance().getConfigDir();
            File gameDir = configDir.getParentFile();
            File shaderpacks = new File(gameDir, "shaderpacks");
            if (!shaderpacks.isDirectory() && !shaderpacks.mkdirs()) {
                FrameworkMod.LOG.warn("compat pack: cannot create {}", shaderpacks);
                return;
            }
            File out = new File(shaderpacks, PACK_NAME);
            try (InputStream in = CompatPack.class.getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    FrameworkMod.LOG.warn("compat pack: bundled resource missing");
                    return;
                }
                Files.copy(in, out.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            boolean live = applyLiveIrisConfig();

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
                props.store(os, "actfx: bundled compatibility shaderpack");
            }
            FrameworkMod.LOG.info("compat pack: path={} selected={} liveApplied={}",
                    out.getAbsolutePath(), PACK_NAME, live);
        } catch (Throwable t) {
            FrameworkMod.LOG.warn("compat pack install failed", t);
        }
    }

    /**
     * 首帧补救：如果 Iris 仍在跑固定管线（它的配置可能在 preInit 之后才加载），
     * 就在运行中的配置里选中本包，并让 Iris 加载一次。
     */
    public static void ensureActive() {
        if (DISABLED || ensureTried) return;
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
            FrameworkMod.LOG.info("compat pack: forced shaderpack load");
        } catch (Throwable t) {
            FrameworkMod.LOG.warn("compat pack force-load failed", t);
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
