package com.example.actrt;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 向 Actinium 的现场采集（debug.capture）发射 RT pass 的证据。
 *
 * <p>接口来自 Actinium 源码 {@code glsm/.../glsm/debug/capture}（已核对）：
 * <pre>
 * RenderCaptures.isActive()                        -> boolean
 * RenderCaptures.open(RenderSubject, String, long, boolean) -> CaptureScope
 * RenderCaptures.event(CaptureEvidence, String, Map, CaptureStackSite)
 * RenderSubject(Kind, Map&lt;String,String&gt;)            Kind.PASS 表示一个渲染 pass
 * CaptureStackSite.NONE / ENTRY / CHANGE ...
 * CaptureEvidence.STATE / STATE_CHANGES / STACKS / RESOURCES / PIXELS
 * </pre>
 *
 * <p>这些类只存在于 Actinium 的 DEBUG 产物里，所以全部走反射；正式版是空操作。
 * 采集未激活时也直接返回，不构造任何对象。
 */
final class RtCapture {

    private static boolean resolved;
    private static Method isActive;
    private static Method accepted;
    private static Method open;
    private static Method event;
    private static Object subjectPass;
    private static Object siteEntry;
    private static Object evidenceStacks;
    private static boolean failed;

    private RtCapture() {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void resolve() {
        if (resolved) return;
        resolved = true;
        try {
            Class<?> captures = Class.forName(
                    "com.gtnewhorizons.angelica.glsm.debug.capture.RenderCaptures");
            Class<?> subject = Class.forName(
                    "com.gtnewhorizons.angelica.glsm.debug.capture.RenderSubject");
            Class<?> kindClass = Class.forName(
                    "com.gtnewhorizons.angelica.glsm.debug.capture.RenderSubject$Kind");
            Class<?> siteClass = Class.forName(
                    "com.gtnewhorizons.angelica.glsm.debug.capture.CaptureStackSite");
            Class<?> evidenceClass = Class.forName(
                    "com.gtnewhorizons.angelica.glsm.debug.capture.CaptureEvidence");

            isActive = captures.getMethod("isActive");
            accepted = captures.getMethod("accepts", evidenceClass);
            open = captures.getMethod("open", subject, String.class, long.class, boolean.class);
            event = captures.getMethod("event", evidenceClass, String.class, Map.class, siteClass);

            Object passKind = Enum.valueOf((Class<? extends Enum>) kindClass.asSubclass(Enum.class), "PASS");
            subjectPass = subject.getConstructor(kindClass, Map.class)
                    .newInstance(passKind, java.util.Collections.singletonMap("mod", "actrt"));
            siteEntry = Enum.valueOf(siteClass.asSubclass(Enum.class), "ENTRY");
            evidenceStacks = Enum.valueOf(evidenceClass.asSubclass(Enum.class), "STACKS");
        } catch (Throwable ignored) {
            // 正式版没有这套类，保持全部为空
        }
    }

    static boolean active() {
        resolve();
        if (isActive == null || failed) return false;
        try {
            Object r = isActive.invoke(null);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable t) {
            failed = true;
            return false;
        }
    }

    /** 若采集正在监听 STACKS 证据，开一个 pass 作用域；否则返回 null。 */
    static Scope openPass(long frame) {
        if (!active() || open == null || evidenceStacks == null) return null;
        try {
            Object ok = accepted.invoke(null, evidenceStacks);
            if (!(ok instanceof Boolean) || !((Boolean) ok)) return null;
            Object scope = open.invoke(null, subjectPass, "actrt", frame, false);
            return scope == null ? null : new Scope(scope);
        } catch (Throwable t) {
            failed = true;
            return null;
        }
    }

    /** 把这一帧的耗时与规模作为过程值写进采集。 */
    static void emit(long buildUs, long nativeUs, long dispatchUs, long readbackUs,
                     int vertices, int lights) {
        if (evidenceStacks == null || event == null || failed) return;
        if (!active()) return;
        try {
            Map<String, Object> values = new LinkedHashMap<String, Object>();
            values.put("buildUs", buildUs);
            values.put("nativeUs", nativeUs);
            values.put("dispatchUs", dispatchUs);
            values.put("readbackUs", readbackUs);
            values.put("vertices", vertices);
            values.put("lights", lights);
            event.invoke(null, evidenceStacks, "actrt.pass", values, siteEntry);
        } catch (Throwable t) {
            failed = true;
        }
    }

    static final class Scope implements AutoCloseable {
        private final Object inner;

        Scope(Object inner) {
            this.inner = inner;
        }

        @Override
        public void close() {
            if (inner instanceof AutoCloseable) {
                try {
                    ((AutoCloseable) inner).close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
