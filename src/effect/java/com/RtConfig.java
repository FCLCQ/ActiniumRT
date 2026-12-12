package com.example.actrt;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.Properties;

/** 精简的 properties 配置；enabled / downscale / debug。 */
public final class RtConfig {
    public static boolean enabled = true;
    public static int downscale = 1;   // 阴影分辨率除数（1 = 全分辨率）
    public static boolean compositeDebug = true; // 合成总开关
    public static int strengthPct = 50;   // 阴影压暗强度，0..100
    public static int samples = 8;        // 软阴影样本数，1..8
    public static boolean plantShadows = false; // 细薄植物/藤蔓是否投 RT 阴影
    public static int shadowRadius = 12;   // 水平捕获半径（格）
    public static int playerShadow = 2;    // 玩家自身阴影：0=关，1=第一人称除外，2=开
    public static int aoStrength = 60;     // RTAO 强度 0..100
    public static int aoSamples = 4;       // 每像素 RTAO 射线数 1..8
    public static boolean geometryCache = true; // 缓存静态方块几何（事件驱动）
    public static boolean debugStats = false;   // 输出各阶段耗时日志
    /** 按原生耗时自动在 4 与配置值之间调整 AO 样本数；实测瓶颈不在样本数，默认关闭。 */
    public static boolean adaptiveAo = false;
    public static boolean dynamicLights = true; // 移动点光源（手持光源 + 发光方块）
    public static boolean heldLight = true;     // 手持光源跟随玩家
    public static boolean itemLight = true;     // 掉落的发光物品也发出光照
    public static boolean lightShadows = true;  // 点光源的 ray_query 遮挡
    public static int lightStrength = 100;      // 点光源强度，0..200
    public static boolean compatPack = true;    // 安装并选中随包附带的 Iris 兼容光影包
    public static boolean depthUpsample = false; // 对 RT 缓冲做深度感知（双边）上采样
    public static boolean depthMask = true;
    /** 深度掩码容差（格）。默认 0.05；斜视地面时半分辨率缓冲需要更宽的容差。 */
    public static float depthTolerance = 0.05f;     // 游戏表面更近处丢弃 RT 着色
    public static boolean sunShadows = true;    // 光追太阳/月亮阴影（AO 与点光源各自独立）

    private static File file;

    private RtConfig() {}

    /**
     * 单独读取每一个键：用户写错的值只让该键保留默认值，
     * 不会因此中断其余键的读取。过去把所有键放在同一个 try 块里解析，
     * 遇到第一个格式错误的数字就中断，随后的 {@link #save()} 又用从未加载过的
     * 默认值把整个文件重写一遍。
     */
    private static int intProp(Properties p, String key, int def) {
        String raw = p.getProperty(key);
        if (raw == null) return def;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            System.out.println("[ActiniumRT] config: ignoring invalid " + key + "=\"" + raw
                    + "\", keeping " + def);
            return def;
        }
    }

    private static float floatProp(Properties p, String key, float def) {
        String v = p.getProperty(key);
        if (v == null) return def;
        try {
            float f = Float.parseFloat(v.trim());
            return Float.isFinite(f) && f >= 0f ? f : def;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean boolProp(Properties p, String key, boolean def) {
        String raw = p.getProperty(key);
        if (raw == null) return def;
        String v = raw.trim();
        if (v.equalsIgnoreCase("true")) return true;
        if (v.equalsIgnoreCase("false")) return false;
        System.out.println("[ActiniumRT] config: ignoring invalid " + key + "=\"" + raw
                + "\", keeping " + def);
        return def;
    }

    public static void load(File f) {
        file = f;
        if (f != null && f.exists()) {
            try (FileReader r = new FileReader(f)) {
                Properties p = new Properties();
                p.load(r);
                enabled = boolProp(p, "enabled", true);
                downscale = Math.max(1, intProp(p, "downscale", 1));
                compositeDebug = boolProp(p, "compositeDebug", true);
                strengthPct = Math.max(0, Math.min(100, intProp(p, "strengthPct", 50)));
                samples = Math.max(1, Math.min(8, intProp(p, "samples", 8)));
                plantShadows = boolProp(p, "plantShadows", false);
                shadowRadius = Math.max(4, Math.min(16, intProp(p, "shadowRadius", 12)));
                playerShadow = Math.max(0, Math.min(2, intProp(p, "playerShadow", 2)));
                dynamicLights = boolProp(p, "dynamicLights", true);
                heldLight = boolProp(p, "heldLight", true);
                itemLight = boolProp(p, "itemLight", true);
                lightShadows = boolProp(p, "lightShadows", true);
                lightStrength = Math.max(0, Math.min(200, intProp(p, "lightStrength", 100)));
                compatPack = boolProp(p, "compatPack", true);
                depthUpsample = boolProp(p, "depthUpsample", false);
                depthMask = boolProp(p, "depthMask", true);
                depthTolerance = floatProp(p, "depthTolerance", 0.05f);
                sunShadows = boolProp(p, "sunShadows", true);
                aoStrength = Math.max(0, Math.min(100, intProp(p, "aoStrength", 60)));
                aoSamples = Math.max(1, Math.min(8, intProp(p, "aoSamples", 4)));
                geometryCache = boolProp(p, "geometryCache", true);
                debugStats = boolProp(p, "debugStats", false);
                adaptiveAo = boolProp(p, "adaptiveAo", false);
            } catch (Throwable t) {
                System.out.println("[ActiniumRT] config: cannot read " + f + ": " + t);
            }
        }
        save();
    }

    public static void save() {
        if (file == null) return;
        try {
            if (!file.getParentFile().exists()) file.getParentFile().mkdirs();
            Properties p = new Properties();
            p.setProperty("enabled", Boolean.toString(enabled));
            p.setProperty("downscale", Integer.toString(downscale));
            p.setProperty("compositeDebug", Boolean.toString(compositeDebug));
            p.setProperty("strengthPct", Integer.toString(strengthPct));
            p.setProperty("samples", Integer.toString(samples));
            p.setProperty("plantShadows", Boolean.toString(plantShadows));
            p.setProperty("shadowRadius", Integer.toString(shadowRadius));
            p.setProperty("playerShadow", Integer.toString(playerShadow));
            p.setProperty("aoStrength", Integer.toString(aoStrength));
            p.setProperty("dynamicLights", Boolean.toString(dynamicLights));
            p.setProperty("heldLight", Boolean.toString(heldLight));
            p.setProperty("itemLight", Boolean.toString(itemLight));
            p.setProperty("lightShadows", Boolean.toString(lightShadows));
            p.setProperty("lightStrength", Integer.toString(lightStrength));
            p.setProperty("compatPack", Boolean.toString(compatPack));
            p.setProperty("depthUpsample", Boolean.toString(depthUpsample));
            p.setProperty("depthMask", Boolean.toString(depthMask));
            p.setProperty("depthTolerance", Float.toString(depthTolerance));
            p.setProperty("sunShadows", Boolean.toString(sunShadows));
            p.setProperty("aoSamples", Integer.toString(aoSamples));
            p.setProperty("geometryCache", Boolean.toString(geometryCache));
            p.setProperty("debugStats", Boolean.toString(debugStats));
            p.setProperty("adaptiveAo", Boolean.toString(adaptiveAo));
            try (FileWriter w = new FileWriter(file)) { p.store(w, "Actinium RT"); }
        } catch (Throwable ignored) {}
    }
}
