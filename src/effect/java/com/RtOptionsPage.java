package com.example.actrt;

import net.minecraft.client.resources.I18n;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * 在 Actinium 的 Reese's Sodium Options 界面中加入 "Actinium RT" 页面。
 *
 * <p>Actinium 是本 mod 的运行期依赖（声明为 {@code required-after:actinium}），
 * 其 jar 在构建 ActiniumRT 时不需要，也不随包分发。因此 Actinium 附带的
 * 选项 API（Embeddium/Celeritas 分支）完全通过反射调用：
 * 下文的方法名与签名对应 Actinium beta-0.1.1。
 */
public final class RtOptionsPage {
    private static final String MOD = "actrt";
    private static final String API = "dhj.embeddedt.embeddium.api.";
    private static final String STRUCT = API + "options.structure.";
    private static final String CTRL = API + "options.control.";
    private static final String TEXT = "dhj.embeddedt.embeddium.impl.gui.framework.TextComponent";

    private static Class<?> cId, cText, cStorage, cOptionImpl, cOption, cImpact,
            cTickBox, cSlider, cCycling, cFormatter, cPage, cGroupBuilder,
            cEvent, cRegistrar, cHandler;

    private RtOptionsPage() {}

    /** 客户端 init 时调用一次。宿主没有 Actinium API 时不做任何事。 */
    public static void register() {
        try {
            cId = type(API + "options.OptionIdentifier");
            cText = type(TEXT);
            cStorage = type(STRUCT + "OptionStorage");
            cOptionImpl = type(STRUCT + "OptionImpl");
            cOption = type(STRUCT + "Option");
            cImpact = type(STRUCT + "OptionImpact");
            cTickBox = type(CTRL + "TickBoxControl");
            cSlider = type(CTRL + "SliderControl");
            cCycling = type(CTRL + "CyclingControl");
            cFormatter = type(CTRL + "ControlValueFormatter");
            cPage = type(STRUCT + "OptionPage");
            cGroupBuilder = type(STRUCT + "OptionGroup$Builder");
            cEvent = type(API + "OptionGUIConstructionEvent");
            cRegistrar = type(API + "eventbus.EventHandlerRegistrar");
            cHandler = type(API + "eventbus.EventHandlerRegistrar$Handler");

            Object bus = cEvent.getField("BUS").get(null);
            Object handler = Proxy.newProxyInstance(loader(), new Class<?>[]{cHandler},
                    (proxy, method, args) -> {
                        if (method.getName().equals("acceptEvent") && args != null && args.length == 1) {
                            try {
                                addPage(args[0]);
                            } catch (Throwable t) {
                                System.out.println("[ActiniumRT] options page failed: " + t);
                            }
                            return null;
                        }
                        return objectMethod(proxy, method, args);
                    });
            cRegistrar.getMethod("addListener", cHandler).invoke(bus, handler);
            System.out.println("[ActiniumRT] options page registered");
        } catch (Throwable t) {
            System.out.println("[ActiniumRT] options page unavailable: " + t);
        }
    }

    private static void addPage(Object event) throws Exception {
        Object storage = storage();
        Object group = cGroupBuilder.getConstructor().newInstance();
        Class<?> gb = group.getClass();
        gb.getMethod("setId", cId).invoke(group, id("general"));
        gb.getMethod("setName", cText).invoke(group, text("actrt.option.group.general", "通用"));

        addOption(group, storage, Boolean.class, "enabled",
                "actrt.option.enabled", "启用 RT 阴影",
                "actrt.option.enabled.tooltip", "主射线求可见表面 + 太阳阴影射线，实时计算方块阴影",
                (s, v) -> { if ((Boolean) v && !RtCapability.canRun()) return; RtConfig.enabled = (Boolean) v; },
                s -> RtConfig.enabled,
                tickBox(), "MEDIUM");

        addOption(group, storage, Boolean.class, "plants",
                "actrt.option.plants", "植物投影",
                "actrt.option.plants.tooltip", "花/草/藤蔓等植物参与 RT 投影（火把是光源，不在此列）；关闭可避免细线状影子",
                (s, v) -> RtConfig.plantShadows = (Boolean) v, s -> RtConfig.plantShadows,
                tickBox(), "LOW");

        addOption(group, storage, Integer.class, "strength",
                "actrt.option.strength", "阴影强度",
                "actrt.option.strength.tooltip", "阴影最深处的暗化比例",
                (s, v) -> RtConfig.strengthPct = (Integer) v, s -> RtConfig.strengthPct,
                slider(0, 100, 5, true), "MEDIUM");

        addOption(group, storage, Integer.class, "samples",
                "actrt.option.samples", "软阴影样本",
                "actrt.option.samples.tooltip", "每个像素的太阳阴影射线数量；越高越柔和，开销越大",
                (s, v) -> RtConfig.samples = (Integer) v, s -> RtConfig.samples,
                slider(1, 8, 1, false), "HIGH");

        addOption(group, storage, Integer.class, "resolution",
                "actrt.option.resolution", "阴影分辨率",
                "actrt.option.resolution.tooltip", "1/2 可显著降低 GPU 开销",
                (s, v) -> RtConfig.downscale = (Integer) v, s -> RtConfig.downscale,
                cycling(new Integer[]{1, 2, 4}, new String[][]{
                        {"1/1", "1/1"}, {"1/2", "1/2"}, {"1/4", "1/4"}}), "MEDIUM");

        addOption(group, storage, Integer.class, "radius",
                "actrt.option.radius", "阴影半径",
                "actrt.option.radius.tooltip", "以玩家为中心的水平捕获范围（格）；越大远处阴影越完整，但更吃性能",
                (s, v) -> RtConfig.shadowRadius = (Integer) v, s -> RtConfig.shadowRadius,
                cycling(new Integer[]{8, 12, 16}, new String[][]{
                        {"8", "8"}, {"12", "12"}, {"16", "16"}}), "MEDIUM");

        addOption(group, storage, Integer.class, "playerShadow",
                "actrt.option.playerShadow", "玩家阴影",
                "actrt.option.playerShadow.tooltip", "玩家自身是否参与投影：开 = 第一/第二/第三人称；第一人称除外 = 仅第二/第三人称；关 = 不投影",
                (s, v) -> RtConfig.playerShadow = (Integer) v, s -> RtConfig.playerShadow,
                cycling(new Integer[]{2, 1, 0}, new String[][]{
                        {"actrt.option.playerShadow.on", "开"},
                        {"actrt.option.playerShadow.notFp", "第一人称除外"},
                        {"actrt.option.playerShadow.off", "关"}}), "LOW");

        addOption(group, storage, Integer.class, "aoStrength",
                "actrt.option.aoStrength", "AO 强度",
                "actrt.option.aoStrength.tooltip", "环境光遮蔽（接触阴影）的强度",
                (s, v) -> RtConfig.aoStrength = (Integer) v, s -> RtConfig.aoStrength,
                slider(0, 100, 5, true), "MEDIUM");

        addOption(group, storage, Integer.class, "aoSamples",
                "actrt.option.aoSamples", "AO 样本",
                "actrt.option.aoSamples.tooltip", "每像素的环境光遮蔽射线数；越高越干净，开销越大",
                (s, v) -> RtConfig.aoSamples = (Integer) v, s -> RtConfig.aoSamples,
                cycling(new Integer[]{2, 4, 8}, new String[][]{
                        {"2", "2"}, {"4", "4"}, {"8", "8"}}), "MEDIUM");

        addOption(group, storage, Boolean.class, "geometryCache",
                "actrt.option.geometryCache", "方块几何缓存",
                "actrt.option.geometryCache.tooltip", "缓存方块几何，仅方块变化时重建；关闭则每帧重建",
                (s, v) -> RtConfig.geometryCache = (Boolean) v, s -> RtConfig.geometryCache,
                tickBox(), "MEDIUM");

        addOption(group, storage, Boolean.class, "dynamicLights",
                "actrt.option.dynamicLights", "动态光源",
                "actrt.option.dynamicLights.tooltip", "手持火把/灯笼等光源跟随玩家照亮周围；附近发光方块也参与光照",
                (s, v) -> RtConfig.dynamicLights = (Boolean) v, s -> RtConfig.dynamicLights,
                tickBox(), "MEDIUM");

        addOption(group, storage, Boolean.class, "heldLight",
                "actrt.option.heldLight", "手持光源",
                "actrt.option.heldLight.tooltip", "手持火把/海晶灯等光源跟随玩家照亮周围；关闭则只有附近发光方块参与光照",
                (s, v) -> RtConfig.heldLight = (Boolean) v, s -> RtConfig.heldLight,
                tickBox(), "MEDIUM");

        addOption(group, storage, Boolean.class, "itemLight",
                "actrt.option.itemLight", "掉落物光源",
                "actrt.option.itemLight.tooltip", "掉落在地上的火把/发光方块物品也作为光源",
                (s, v) -> RtConfig.itemLight = (Boolean) v, s -> RtConfig.itemLight,
                tickBox(), "LOW");

        addOption(group, storage, Boolean.class, "lightShadows",
                "actrt.option.lightShadows", "光源遮挡阴影",
                "actrt.option.lightShadows.tooltip", "点光源是否做 ray_query 遮挡；关闭可明显降低开销，但光会穿墙",
                (s, v) -> RtConfig.lightShadows = (Boolean) v, s -> RtConfig.lightShadows,
                tickBox(), "HIGH");

        addOption(group, storage, Integer.class, "lightStrength",
                "actrt.option.lightStrength", "光源强度",
                "actrt.option.lightStrength.tooltip", "动态点光源的亮度倍率",
                (s, v) -> RtConfig.lightStrength = (Integer) v, s -> RtConfig.lightStrength,
                slider(0, 200, 10, true), "MEDIUM");

        addOption(group, storage, Boolean.class, "compatPack",
                "actrt.option.compatPack", "内置兼容光影包",
                "actrt.option.compatPack.tooltip", "随 mod 安装并强制使用内置极简 Iris 兼容包以提供真实深度；关闭后不使用任何光影包（退回无深度模式）",
                (s, v) -> RtConfig.compatPack = (Boolean) v, s -> RtConfig.compatPack,
                tickBox(), "HIGH");

        addOption(group, storage, Boolean.class, "sunShadows",
                "actrt.option.sunShadows", "太阳阴影",
                "actrt.option.sunShadows.tooltip", "ray_query 太阳/月亮投影；关闭后只保留 AO 与动态光源（便于单独排查遮挡）",
                (s, v) -> RtConfig.sunShadows = (Boolean) v, s -> RtConfig.sunShadows,
                tickBox(), "HIGH");

        addOption(group, storage, Boolean.class, "depthMask",
                "actrt.option.depthMask", "深度对齐",
                "actrt.option.depthMask.tooltip", "用 Iris 真实深度做遮挡判断：游戏实际表面更近的像素跳过 RT 压暗/加光（需要光影包处于启用状态）",
                (s, v) -> RtConfig.depthMask = (Boolean) v, s -> RtConfig.depthMask,
                tickBox(), "MEDIUM");

        addOption(group, storage, Boolean.class, "depthUpsample",
                "actrt.option.depthUpsample", "深度感知上采样",
                "actrt.option.depthUpsample.tooltip", "用真实深度对 RT 缓冲做双边滤波上采样；降分辨率时边缘更干净，开销略增",
                (s, v) -> RtConfig.depthUpsample = (Boolean) v, s -> RtConfig.depthUpsample,
                tickBox(), "MEDIUM");

        addOption(group, storage, Boolean.class, "debugStats",
                "actrt.option.debugStats", "性能统计（日志）",
                "actrt.option.debugStats.tooltip", "每 60 帧输出场景构建/native 调用的耗时",
                (s, v) -> RtConfig.debugStats = (Boolean) v, s -> RtConfig.debugStats,
                tickBox(), "LOW");

        Object built = gb.getMethod("build").invoke(group);
        Object page = cPage.getConstructor(cId, cText, List.class)
                .newInstance(id("page"), text("actrt.option.page", "Actinium RT"),
                        new ArrayList<Object>(Arrays.asList(built)));
        cEvent.getMethod("addPage", cPage).invoke(event, page);
    }

    private static void addOption(Object group, Object storage, Class<?> valueType, String path,
                                  String nameKey, String nameFallback,
                                  String tipKey, String tipFallback,
                                  BiConsumer<Object, Object> setter, Function<Object, Object> getter,
                                  Function<Object, Object> control, String impact) throws Exception {
        Object builder = cOptionImpl.getMethod("createBuilder", Class.class, cStorage)
                .invoke(null, valueType, storage);
        Class<?> b = builder.getClass();
        b.getMethod("setId", cId).invoke(builder, id(path, valueType));
        b.getMethod("setName", cText).invoke(builder, text(nameKey, nameFallback));
        b.getMethod("setTooltip", cText).invoke(builder, text(tipKey, tipFallback));
        b.getMethod("setBinding", BiConsumer.class, Function.class).invoke(builder, setter, getter);
        b.getMethod("setControl", Function.class).invoke(builder, control);
        b.getMethod("setImpact", cImpact).invoke(builder, impact(impact));
        // 可用性由环境检测结果驱动：缺少某项硬性能力时该行显示为灰色，
        // TickBoxControlElement.mouseClicked 也会忽略点击（两者都调用 Option.isAvailable()），
        // 因此开关无法被打开。
        b.getMethod("setEnabledPredicate", java.util.function.BooleanSupplier.class)
                .invoke(builder, (java.util.function.BooleanSupplier) RtCapability::canRun);
        if (valueType == Boolean.class) {
            b.getMethod("setDisabledDisplayValue", Object.class).invoke(builder, Boolean.FALSE);
        }
        Object option = b.getMethod("build").invoke(builder);
        group.getClass().getMethod("add", cOption).invoke(group, option);
    }

    private static Object storage() {
        return Proxy.newProxyInstance(loader(), new Class<?>[]{cStorage}, (proxy, method, args) -> {
            if (method.getName().equals("save")) {
                RtConfig.save();
                return null;
            }
            return objectMethod(proxy, method, args);
        });
    }

    private static Function<Object, Object> tickBox() {
        return option -> {
            try {
                return cTickBox.getConstructor(cOption).newInstance(option);
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        };
    }

    private static Function<Object, Object> slider(int min, int max, int step, boolean percent) {
        return option -> {
            try {
                Object formatter = cFormatter.getMethod(percent ? "percentage" : "number").invoke(null);
                return cSlider.getConstructor(cOption, int.class, int.class, int.class, cFormatter)
                        .newInstance(option, min, max, step, formatter);
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        };
    }

    private static Function<Object, Object> cycling(Integer[] values, String[][] names) {
        return option -> {
            try {
                Object textArray = java.lang.reflect.Array.newInstance(cText, names.length);
                for (int i = 0; i < names.length; i++) {
                    java.lang.reflect.Array.set(textArray, i, text(names[i][0], names[i][1]));
                }
                return cCycling.getConstructor(cOption, Object[].class,
                                textArray.getClass())
                        .newInstance(option, values, textArray);
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        };
    }

    private static Object id(String path) throws Exception {
        return cId.getMethod("create", String.class, String.class).invoke(null, MOD, path);
    }

    private static Object id(String path, Class<?> valueType) throws Exception {
        return cId.getMethod("create", String.class, String.class, Class.class)
                .invoke(null, MOD, path, valueType);
    }

    private static Object text(String key, String fallback) {
        try {
            if (I18n.hasKey(key)) {
                return cText.getMethod("translatable", String.class, Object[].class)
                        .invoke(null, key, new Object[0]);
            }
        } catch (Throwable ignored) {
        }
        try {
            return cText.getMethod("literal", String.class).invoke(null, fallback);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object impact(String name) {
        return Enum.valueOf((Class) cImpact, name);
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        switch (method.getName()) {
            case "toString":
                return "actrt-options";
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return proxy == (args == null ? null : args[0]);
            default:
                return null;
        }
    }

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, true, loader());
    }

    private static ClassLoader loader() {
        return RtOptionsPage.class.getClassLoader();
    }
}
