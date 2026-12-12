package actrt;

import net.minecraft.client.Minecraft;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.lwjgl.BufferUtils;

/**
 * 从 <instance>/config/actfx/shaders/*.spv 加载用户自行编译的 SPIR-V 通道，
 * 目录变化时重新加载。在 PC 上编译，例如：
 *
 *   glslangValidator -V --target-env vulkan1.3 -o effect.spv effect.comp
 */
public final class ShaderReloader {
    private static File dir;
    private static long lastStamp = -1;

    private ShaderReloader() {}

    private static File dir() {
        if (dir == null) {
            dir = new File(System.getProperty("user.dir", "."), "config/actfx/shaders");
        }
        return dir;
    }

    private static long stamp(File d) {
        File[] fs = d.listFiles((x, n) -> n.endsWith(".spv"));
        if (fs == null) return -1;
        long s = fs.length;
        for (File f : fs) s = s * 31 + f.length() * 17 + f.lastModified();
        return s;
    }

    /** 目录变化时重新加载 .spv 通道。发生了加载时返回 true。 */
    public static boolean tick() {
        File d = dir();
        if (!d.isDirectory()) {
            d.mkdirs();
            return false;
        }
        long s = stamp(d);
        if (s < 0 || s == lastStamp) return false;
        lastStamp = s;
        File[] files = d.listFiles((x, n) -> n.endsWith(".spv"));
        if (files == null || files.length == 0) return false;
        List<File> list = new ArrayList<>(Arrays.asList(files));
        list.sort((a, b) -> a.getName().compareTo(b.getName()));

        NativeBridge.clearPasses();
        int ok = 0;
        for (File f : list) {
            try {
                byte[] bytes = Files.readAllBytes(f.toPath());
                ByteBuffer buf = BufferUtils.createByteBuffer(bytes.length);
                buf.put(bytes).flip();
                if (NativeBridge.registerPass(buf, bytes.length) >= 0) ok++;
            } catch (Throwable t) {
                FrameworkMod.LOG.warn("failed to load pass {}", f.getName(), t);
            }
        }
        FrameworkMod.LOG.info("loaded {} shader passes from {}", ok, d.getAbsolutePath());
        return true;
    }
}
