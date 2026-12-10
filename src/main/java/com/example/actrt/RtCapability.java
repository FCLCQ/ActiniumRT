package com.example.actrt;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * ray_query 通道的环境与能力检测。
 *
 * <p>本 mod 的运行环境面很窄（Android arm64、支持 ray_query 的 Vulkan、用于取
 * 深度的 Iris 延迟管线），其中任何一项在真实设备上都可能缺失。缺失时原生侧
 * 只往 stderr 打日志，玩家看不到，因此这个类把检测结果转成游戏内状态行、
 * 玩家可发送的报告文件，以及一个停止条件：一旦确认硬性失败，
 * {@link #nativeUsable()} 变为 false，{@link RtPass} 停止调用原生代码，
 * 避免每帧都失败一次。
 *
 * <p>需要 Vulkan 设备本身的检查（扩展、特性）由原生库完成并记录日志；
 * 第一次原生调用的结果通过 {@link #reportNativeRc(int)} 回传，
 * 在这里映射为玩家可见的原因。
 */
public final class RtCapability {

    /** 世界加载后状态行在屏幕上停留的时长。 */
    private static final long STATUS_MILLIS = 12000L;

    public enum Severity { BLOCKER, DEGRADED, INFO }

    public static final class Issue {
        public final Severity severity;
        public final String code;
        public final String text;

        Issue(Severity severity, String code, String text) {
            this.severity = severity;
            this.code = code;
            this.text = text;
        }

        @Override
        public String toString() {
            return severity + " " + code + ": " + text;
        }
    }

    private static final List<Issue> ISSUES = new ArrayList<Issue>();
    private static boolean evaluated;
    private static boolean nativeBroken;
    private static int degradedFailures;
    private static long statusUntil;
    private static File reportFile;

    private RtCapability() {}

    private static void add(Severity severity, String code, String text) {
        for (Issue i : ISSUES) {
            if (i.code.equals(code)) return;
        }
        ISSUES.add(new Issue(severity, code, text));
        System.out.println("[ActiniumRT] env: " + severity + " " + code + " " + text);
    }

    public static Issue blocker(String code) {
        for (Issue i : ISSUES) {
            if (i.severity == Severity.BLOCKER && i.code.equals(code)) return i;
        }
        return null;
    }

    /**
     * 执行不需要世界的检测项。preInit 阶段在原生库加载完成后调用一次，
     * init 阶段再调用一次，使 Iris/Actinium 探测能看到完整的 mod 列表。
     */
    public static synchronized void evaluate(File configDir) {
        if (evaluated) return;
        evaluated = true;
        statusUntil = System.currentTimeMillis() + STATUS_MILLIS;
        if (configDir != null) reportFile = new File(configDir, "actrt-diagnostics.txt");

        String arch = System.getProperty("os.arch", "?");
        String os = System.getProperty("os.name", "?");
        if (RtNative.platformTag() == null) {
            add(Severity.BLOCKER, "arch",
                    "不支持的平台 " + os + " / " + arch + "，jar 内没有对应的原生库");
        }
        if (!vulkanLoaderPresent()) {
            add(Severity.BLOCKER, "vulkan",
                    "未找到系统 libvulkan.so，设备没有可用的 Vulkan 驱动");
        }
        if (!tmpDirWritable()) {
            add(Severity.BLOCKER, "tmpdir",
                    "无法写入 " + System.getProperty("java.io.tmpdir")
                            + "，原生库无法解压加载");
        }
        if (!RtNative.isAvailable()) {
            add(Severity.BLOCKER, "native",
                    "原生库加载失败: " + nullToDash(RtNative.loadError()));
        }
        if (!hasClass("net.coderbot.iris.Iris")) {
            add(Severity.DEGRADED, "iris",
                    "未检测到 Iris，深度对齐不可用（阴影会盖住手与实体）");
        }
        if (!hasClass("com.gtnewhorizons.angelica.compat.mojang.Camera")) {
            add(Severity.DEGRADED, "actinium",
                    "未检测到 Actinium 的运行期类，相机矩阵可能退回玩家视点近似值");
        }
        enforceDisabledState();
        System.out.println("[ActiniumRT] env: os=" + os + " arch=" + arch + " " + summaryLine()
                + " device=" + deviceSummary());
        writeReport();
    }

    /** 把第一次原生调用的结果映射为玩家可据此处理的原因。 */
    public static synchronized void reportNativeRc(int rc) {
        if (rc == 0) return;
        switch (rc) {
            case 1:
                add(Severity.BLOCKER, "device",
                        "Vulkan 初始化失败：实例或设备创建不成功，光追已停用");
                nativeBroken = true;
                break;
            case 7:
                add(Severity.BLOCKER, "device",
                        "Vulkan 设备创建失败：驱动不支持 ray_query 或所需扩展，光追已停用");
                nativeBroken = true;
                break;
            case 3:
                add(Severity.BLOCKER, "buffers", "原生调用收到空缓冲区，光追已停用");
                nativeBroken = true;
                break;
            case 5:
                add(Severity.DEGRADED, "geometry", "场景几何构建失败，光追几何已跳过");
                break;
            case 6:
                add(Severity.DEGRADED, "render", "光追 dispatch 失败，本帧结果被丢弃");
                break;
            default:
                add(Severity.DEGRADED, "native", "原生调用返回 rc=" + rc);
                break;
        }
        if (rc == 5 || rc == 6) {
            degradedFailures++;
            if (degradedFailures >= 120) {
                nativeBroken = true;
                add(Severity.BLOCKER, "native-repeat",
                        "原生调用连续失败 " + degradedFailures + " 次，光追已停用");
            }
        }
        enforceDisabledState();
        writeReport();
    }

    /** 出现硬性失败后返回 false：调用方必须停止发起原生调用。 */
    public static boolean nativeUsable() {
        return !nativeBroken;
    }

    public static boolean hasBlocker() {
        for (Issue i : ISSUES) {
            if (i.severity == Severity.BLOCKER) return true;
        }
        return false;
    }

    /**
     * ray_query 通道能否运行。该结果驱动选项的可用性判定，设备无法运行时
     * 游戏内开关显示为灰色并忽略点击。
     */
    public static boolean canRun() {
        return evaluated && RtNative.isAvailable() && !hasBlocker() && !nativeBroken;
    }

    /** 环境无法运行时强制关闭总开关，并把该状态持久化。 */
    private static void enforceDisabledState() {
        if (canRun() || !RtConfig.enabled) return;
        RtConfig.enabled = false;
        RtConfig.save();
        System.out.println("[ActiniumRT] env: RT disabled by the environment checks");
    }

    private static String nullToDash(String s) {
        return s == null ? "-" : s;
    }

    private static boolean hasClass(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean vulkanLoaderPresent() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("android")) {
            // 桌面平台把加载器放在库搜索路径里，路径不固定；交给原生 dlopen 报真实错误。
            return true;
        }
        // Android 把 loader 放在 /system/lib[64]，厂商驱动注册在 /vendor/lib[64]/hw；
        // 两处任一存在即表示 dlopen("libvulkan.so") 可以解析成功。
        String[] paths = {
                "/system/lib64/libvulkan.so", "/vendor/lib64/libvulkan.so",
                "/system/lib/libvulkan.so", "/vendor/lib/libvulkan.so",
        };
        for (String p : paths) {
            if (new File(p).exists()) return true;
        }
        return false;
    }

    /** 设备名与驱动版本的一行摘要；原生库没有 rtDeviceInfo 时给出说明。 */
    public static String deviceSummary() {
        String info = deviceInfo();
        StringBuilder summary = new StringBuilder();
        for (String line : info.split("\n")) {
            String t = line.trim();
            if (t.startsWith("device:") || t.startsWith("driver:")) {
                if (summary.length() > 0) summary.append(' ');
                summary.append(t);
            }
        }
        if (summary.length() > 0) return summary.toString();
        return info.isEmpty() ? "未知" : info.trim();
    }

    /** 原生探测文本，失败时返回说明文字而不是抛出。 */
    private static String deviceInfo() {
        try {
            String s = RtNative.rtDeviceInfo();
            return s == null ? "" : s;
        } catch (Throwable t) {
            // 旧版 .so 不含该符号，退化为提示，不影响其它功能。
            return "设备信息不可用（原生库未提供 rtDeviceInfo）";
        }
    }

    private static boolean tmpDirWritable() {
        File dir = new File(System.getProperty("java.io.tmpdir", "."));
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            File probe = File.createTempFile("actrt-probe", ".tmp", dir);
            return probe.delete();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 供日志与状态浮层使用的一行摘要。 */
    public static String summaryLine() {
        if (ISSUES.isEmpty()) return "checks=ok";
        StringBuilder sb = new StringBuilder("checks=");
        for (int i = 0; i < ISSUES.size(); i++) {
            if (i > 0) sb.append(',');
            Issue is = ISSUES.get(i);
            sb.append(is.code);
            if (is.severity == Severity.BLOCKER) sb.append('!');
        }
        return sb.toString();
    }

    /** 面向玩家的短文本，无需提示时返回 null。 */
    public static String statusText() {
        Issue first = null;
        for (Issue i : ISSUES) {
            if (i.severity == Severity.BLOCKER) { first = i; break; }
        }
        if (first == null) {
            for (Issue i : ISSUES) {
                if (i.severity == Severity.DEGRADED) { first = i; break; }
            }
        }
        if (first == null) return null;
        return "ActiniumRT: " + first.text;
    }

    /** 在世界加载后的最初几秒内绘制状态行。 */
    public static void drawStatus(Minecraft mc) {
        if (System.currentTimeMillis() > statusUntil) return;
        String text = statusText();
        if (text == null || mc == null || mc.fontRenderer == null) return;
        try {
            FontRenderer fr = mc.fontRenderer;
            int sw = new net.minecraft.client.gui.ScaledResolution(mc).getScaledWidth();
            int tw = fr.getStringWidth(text);
            int color = hasBlocker() ? 0xFFFF6060 : 0xFFFFE080;
            fr.drawStringWithShadow(text, Math.max(2, (sw - tw) / 2), 8, color);
        } catch (Throwable ignored) {
        }
    }

    /** 把完整报告写到配置文件旁，便于玩家附在问题反馈里。 */
    public static synchronized void writeReport() {
        if (reportFile == null) return;
        try {
            File parent = reportFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (PrintWriter w = new PrintWriter(new FileWriter(reportFile))) {
                w.println("ActiniumRT " + ActiniumRt.VERSION + " diagnostics");
                w.println("os=" + System.getProperty("os.name") + " " + System.getProperty("os.version"));
                w.println("arch=" + System.getProperty("os.arch"));
                w.println("java=" + System.getProperty("java.version") + " vm=" + System.getProperty("java.vm.name"));
                w.println("tmpdir=" + System.getProperty("java.io.tmpdir"));
                w.println("nativeLoaded=" + RtNative.isAvailable() + " loadError=" + nullToDash(RtNative.loadError()));
                w.println("nativeUsable=" + nativeUsable() + " degradedFailures=" + degradedFailures);
                w.println("config: enabled=" + RtConfig.enabled + " depthMask=" + RtConfig.depthMask
                        + " compatPack=" + RtConfig.compatPack + " downscale=" + RtConfig.downscale
                        + " sunShadows=" + RtConfig.sunShadows + " aoStrength=" + RtConfig.aoStrength);
                if (ISSUES.isEmpty()) {
                    w.println("issues: none");
                } else {
                    w.println("issues:");
                    for (Issue i : ISSUES) w.println("  " + i);
                }
                w.println();
                w.println("原生探测（Vulkan 设备与驱动）：");
                for (String line : deviceInfo().split("\n")) {
                    if (!line.trim().isEmpty()) w.println("  " + line.trim());
                }
                w.println();
                w.println("若上面没有设备信息，见 logcat 里 ActiniumRT 标签下以 'rtInit ok:' 开头的多行文本。");
            }
        } catch (Throwable ignored) {
        }
    }
}
