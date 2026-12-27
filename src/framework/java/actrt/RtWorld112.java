package actrt;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.entity.Entity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.lwjgl.BufferUtils;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 1.12.2 真实方块模型的世界几何：按 16³ 段抽取 {@link IBakedModel} 的实际四边形，
 * 每段一个 BLAS，围绕相机的 5×3×5 个段组成 TLAS；非不透明几何 + alpha 掩码做镂空，
 * 与 26.4.1 的阴影光追使用同一套思路。
 *
 * <p>所有段模型/加速结构操作都在客户端线程（tick 或渲染事件）里完成；
 * 方块变化事件（服务端线程，单机集成服务端同进程）只把坐标放进并发队列，
 * tick 时再标记所在段（以及跨边界的相邻段）重建。
 */
public final class RtWorld112 {
    public static final int SEC = 16;
    private static final int R_X = 2;
    private static final int R_Y = 1;
    private static final int R_Z = 2;
    private static final int MAX_SLOTS = 96;
    private static final int MAX_VERTS = 16384;
    private static final int AUX_STRIDE = 3; // u, v, 材质号
    private static final int AUX_SLOT_WORDS = MAX_VERTS * AUX_STRIDE;
    private static final int AUX_TOTAL_WORDS = MAX_SLOTS * AUX_SLOT_WORDS;

    public static final int VBUF_BASE = 7000;
    public static final int BLAS_BASE = 8000;
    public static final int AUX_HDR = 8600;
    public static final int AUX_VERT = 8601;
    private static final int INST_BUF = 9000;
    private static final int TLAS = 9100;

    private static final int HDR_INSTANCE_MAP = 0;
    private static final int HDR_MAT_TABLE = 128;
    private static final int HDR_MAT_STRIDE = 4;
    private static final int HDR_MAT_MASK = 1152;
    private static final int MASK_WORDS = 32;
    private static final int MAT_MAX = 64; // 1..63 可用，材质号 0 = 不透明
    private static final int HDR_WORDS = HDR_MAT_MASK + MAT_MAX * MASK_WORDS;

    private static final Map<Long, Integer> ACTIVE = new HashMap<Long, Integer>();
    private static final int[] SLOT_SX = new int[MAX_SLOTS];
    private static final int[] SLOT_SY = new int[MAX_SLOTS];
    private static final int[] SLOT_SZ = new int[MAX_SLOTS];
    private static final boolean[] SLOT_VALID = new boolean[MAX_SLOTS];
    private static final int[] SLOT_VERTS = new int[MAX_SLOTS];
    private static final ArrayDeque<Integer> FREE = new ArrayDeque<Integer>();
    private static final ArrayDeque<long[]> PENDING = new ArrayDeque<long[]>();
    private static final HashSet<Long> PENDING_KEYS = new HashSet<Long>();
    private static final ArrayDeque<long[]> DIRTY = new ArrayDeque<long[]>();
    private static final HashSet<Long> DIRTY_KEYS = new HashSet<Long>();
    private static final Set<Long> NEEDED = new HashSet<Long>();
    private static final ConcurrentLinkedQueue<long[]> BLOCK_EVENTS = new ConcurrentLinkedQueue<long[]>();

    private static final int[] HEADER = new int[HDR_WORDS];
    private static final Map<TextureAtlasSprite, Integer> MATERIALS = new HashMap<TextureAtlasSprite, Integer>();
    private static int matCount;
    private static boolean materialWarned;
    private static final Set<String> GLASS_LOGGED = new HashSet<String>();

    private static final ByteBuffer POS_BUF = ByteBuffer.allocateDirect(MAX_VERTS * 3 * 4).order(ByteOrder.nativeOrder());
    private static final ByteBuffer AUX_BUF = ByteBuffer.allocateDirect(MAX_VERTS * AUX_STRIDE * 4).order(ByteOrder.nativeOrder());
    private static final ByteBuffer INST_DATA = ByteBuffer.allocateDirect(MAX_SLOTS * 13 * 4).order(ByteOrder.LITTLE_ENDIAN);

    private static final Collector COLLECTOR = new Collector();

    private static World lastWorld;
    private static int lastCsX = Integer.MIN_VALUE, lastCsY, lastCsZ;
    private static boolean initialized;
    private static boolean auxReady;
    private static boolean headerReady;
    private static boolean headerDirty = true;
    private static boolean tlasReady;
    private static boolean tlasDirty = true;
    private static boolean loggedReady;
    private static int builtSections;
    private static long totalVertices;
    private static long lastWarnMs;
    private static long lastTickNs;

    private RtWorld112() {}

    public static boolean isReady() { return tlasReady; }
    public static int tlasId() { return TLAS; }
    public static int auxHeaderId() { return AUX_HDR; }
    public static int auxVertId() { return AUX_VERT; }
    public static boolean hasAux() { return auxReady && headerReady; }

    private static long key(int x, int y, int z) {
        return (((long) (x & 0xFFFFF)) << 40) | (((long) (y & 0xFFFFF)) << 20) | ((long) (z & 0xFFFFF));
    }

    private static long[] unpack(long k) {
        return new long[]{ (k >> 40) & 0xFFFFF, (k >> 20) & 0xFFFFF, k & 0xFFFFF };
    }

    private static int sxOf(long k) {
        int v = (int) ((k >> 40) & 0xFFFFF);
        return (v & 0x80000) != 0 ? v | ~0xFFFFF : v;
    }
    private static int syOf(long k) {
        int v = (int) ((k >> 20) & 0xFFFFF);
        return (v & 0x80000) != 0 ? v | ~0xFFFFF : v;
    }
    private static int szOf(long k) {
        int v = (int) (k & 0xFFFFF);
        return (v & 0x80000) != 0 ? v | ~0xFFFFF : v;
    }

    /** 方块变化（来自服务端线程）：只入队，tick 时处理。 */
    public static void enqueueBlockChanged(World world, BlockPos pos) {
        if (world == null || pos == null) return;
        BLOCK_EVENTS.add(new long[]{ pos.getX(), pos.getY(), pos.getZ() });
    }

    /** 客户端 tick：更新窗口、重建脏段/新段、重建 TLAS。 */
    public static void tick() {
        Minecraft mc = Minecraft.getMinecraft();
        World world = mc.world;
        if (!NativeBridge.isAvailable() || NativeBridge.hasAccel() != 1 || NativeBridge.hasRayQuery() != 1) {
            if (tlasReady) disable("设备不支持硬件光追（accel/rayQuery）");
            return;
        }
        if (world == null || mc.getRenderViewEntity() == null) {
            if (initialized) resetAll();
            lastWorld = null;
            return;
        }
        Entity view = mc.getRenderViewEntity();
        double ex = view.posX, ey = view.posY + view.getEyeHeight(), ez = view.posZ;
        int csx = Math.floorDiv((int) Math.floor(ex), SEC);
        int csy = Math.floorDiv((int) Math.floor(ey), SEC);
        int csz = Math.floorDiv((int) Math.floor(ez), SEC);
        if (!initialized || world != lastWorld) {
            resetAll();
            lastWorld = world;
            buildNeeded(csx, csy, csz);
            queueMissing();
            initialized = true;
            lastCsX = Integer.MIN_VALUE;
        } else {
            drainBlockEvents();
            if (csx != lastCsX || csy != lastCsY || csz != lastCsZ) {
                buildNeeded(csx, csy, csz);
                evictUnneeded();
                queueMissing();
            }
        }
        lastCsX = csx; lastCsY = csy; lastCsZ = csz;

        if (!ensureBuffers()) return;
        long t0 = System.nanoTime();
        // 先重建已有脏段，再建窗口内新段；每 tick 最多 3 个，超时即让出。
        int built = 0;
        while (built < 3 && !DIRTY.isEmpty()) {
            long[] c = DIRTY.pollFirst();
            if (c == null) break;
            long k = key((int) c[0], (int) c[1], (int) c[2]);
            DIRTY_KEYS.remove(k);
            Integer slot = ACTIVE.get(k);
            if (slot == null) continue;
            rebuildSlot(world, slot, (int) c[0], (int) c[1], (int) c[2]);
            built++;
            if (built > 0 && (System.nanoTime() - t0) > 8_000_000L) break;
        }
        while (built < 3 && !PENDING.isEmpty()) {
            long[] c = PENDING.pollFirst();
            if (c == null) break;
            long k = key((int) c[0], (int) c[1], (int) c[2]);
            PENDING_KEYS.remove(k);
            if (ACTIVE.containsKey(k) || !NEEDED.contains(k)) continue;
            Integer slot = FREE.poll();
            if (slot == null) { break; }
            ACTIVE.put(k, slot);
            SLOT_SX[slot] = (int) c[0]; SLOT_SY[slot] = (int) c[1]; SLOT_SZ[slot] = (int) c[2];
            SLOT_VALID[slot] = false;
            rebuildSlot(world, slot, (int) c[0], (int) c[1], (int) c[2]);
            built++;
            if (built > 0 && (System.nanoTime() - t0) > 8_000_000L) break;
        }
        if (tlasDirty) rebuildTlas();
        if (headerDirty && headerReady && tlasReady) uploadHeader();
        lastTickNs = System.nanoTime() - t0;
    }

    private static void disable(String why) {
        tlasReady = false;
        if (FrameworkMod.LOG != null) FrameworkMod.LOG.warn("[actrt] 硬件光追阴影不可用，已禁用: {}", why);
    }

    private static void resetAll() {
        for (Map.Entry<Long, Integer> e : ACTIVE.entrySet()) {
            int slot = e.getValue();
            NativeBridge.retireAccel(BLAS_BASE + slot);
            NativeBridge.releaseBuffer(VBUF_BASE + slot);
        }
        ACTIVE.clear();
        PENDING.clear(); PENDING_KEYS.clear();
        DIRTY.clear(); DIRTY_KEYS.clear();
        NEEDED.clear();
        FREE.clear();
        for (int i = MAX_SLOTS - 1; i >= 0; i--) FREE.add(i);
        for (int i = 0; i < MAX_SLOTS; i++) { SLOT_VALID[i] = false; SLOT_VERTS[i] = 0; }
        tlasReady = false; tlasDirty = true; initialized = false;
        builtSections = 0; totalVertices = 0; loggedReady = false;
    }

    private static void drainBlockEvents() {
        long[] p;
        while ((p = BLOCK_EVENTS.poll()) != null) {
            int bx = (int) p[0], by = (int) p[1], bz = (int) p[2];
            int sx = Math.floorDiv(bx, SEC), sy = Math.floorDiv(by, SEC), sz = Math.floorDiv(bz, SEC);
            markDirty(sx, sy, sz);
            int lx = bx - sx * SEC, ly = by - sy * SEC, lz = bz - sz * SEC;
            if (lx == 0) markDirty(sx - 1, sy, sz);
            if (lx == SEC - 1) markDirty(sx + 1, sy, sz);
            if (ly == 0) markDirty(sx, sy - 1, sz);
            if (ly == SEC - 1) markDirty(sx, sy + 1, sz);
            if (lz == 0) markDirty(sx, sy, sz - 1);
            if (lz == SEC - 1) markDirty(sx, sy, sz + 1);
        }
    }

    private static void markDirty(int sx, int sy, int sz) {
        long k = key(sx, sy, sz);
        if (!ACTIVE.containsKey(k)) return;
        if (DIRTY_KEYS.add(k)) DIRTY.add(new long[]{ sx, sy, sz });
    }

    private static void buildNeeded(int csx, int csy, int csz) {
        NEEDED.clear();
        for (int dx = -R_X; dx <= R_X; dx++)
            for (int dy = -R_Y; dy <= R_Y; dy++)
                for (int dz = -R_Z; dz <= R_Z; dz++)
                    NEEDED.add(key(csx + dx, csy + dy, csz + dz));
    }

    private static void evictUnneeded() {
        ArrayList<Long> drop = new ArrayList<Long>();
        for (Long k : ACTIVE.keySet()) if (!NEEDED.contains(k)) drop.add(k);
        for (Long k : drop) {
            Integer slot = ACTIVE.remove(k);
            if (slot == null) continue;
            NativeBridge.retireAccel(BLAS_BASE + slot);
            NativeBridge.releaseBuffer(VBUF_BASE + slot);
            SLOT_VALID[slot] = false; SLOT_VERTS[slot] = 0;
            FREE.add(slot);
            tlasDirty = true;
        }
        // 丢掉不再需要的待建段
        ArrayDeque<long[]> keep = new ArrayDeque<long[]>();
        long[] c;
        while ((c = PENDING.poll()) != null) {
            long k = key((int) c[0], (int) c[1], (int) c[2]);
            if (NEEDED.contains(k) && !ACTIVE.containsKey(k)) { keep.add(c); }
            else PENDING_KEYS.remove(k);
        }
        PENDING.addAll(keep);
        ArrayList<Long> dropDirty = new ArrayList<Long>();
        for (Long k : DIRTY_KEYS) {
            if (!ACTIVE.containsKey(k) || !NEEDED.contains(k)) dropDirty.add(k);
        }
        for (Long k : dropDirty) {
            DIRTY_KEYS.remove(k);
            if (!ACTIVE.containsKey(k) || !NEEDED.contains(k)) DIRTY.removeIf(d -> key((int) d[0], (int) d[1], (int) d[2]) == k);
        }
    }

    private static void queueMissing() {
        for (Long k : NEEDED) {
            if (ACTIVE.containsKey(k) || PENDING_KEYS.contains(k)) continue;
            PENDING_KEYS.add(k);
            PENDING.add(new long[]{ sxOf(k), syOf(k), szOf(k) });
        }
    }

    private static boolean ensureBuffers() {
        if (auxReady) return true;
        int rc = NativeBridge.createBuffer(AUX_HDR, HDR_WORDS * 4);
        if (rc == 0) rc = NativeBridge.createBuffer(AUX_VERT, AUX_TOTAL_WORDS * 4);
        if (rc != 0) {
            auxReady = false;
            warnThrottled("[actrt] 光追辅助缓冲创建失败 rc=" + rc);
            return false;
        }
        auxReady = true;
        return true;
    }

    private static void rebuildSlot(World world, int slot, int sx, int sy, int sz) {
        long t0 = System.nanoTime();
        Minecraft mc = Minecraft.getMinecraft();
        Collector c = COLLECTOR;
        c.reset();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int baseX = sx * SEC, baseY = sy * SEC, baseZ = sz * SEC;
        for (int lx = 0; lx < SEC && !c.truncated; lx++) {
            for (int ly = 0; ly < SEC && !c.truncated; ly++) {
                for (int lz = 0; lz < SEC && !c.truncated; lz++) {
                    pos.setPos(baseX + lx, baseY + ly, baseZ + lz);
                    IBlockState state = world.getBlockState(pos);
                    Block block = state.getBlock();
                    if (block.isAir(state, world, pos)) continue;
                    IBlockState actual = state;
                    try { actual = block.getActualState(state, world, pos); } catch (Throwable ignored) {}
                    IBakedModel model;
                    try { model = mc.getBlockRendererDispatcher().getBlockModelShapes().getModelForState(actual); }
                    catch (Throwable t) { continue; }
                    if (model == null) continue;
                    Vec3d off;
                    try { off = block.getOffset(actual, world, pos); } catch (Throwable t) { off = null; }
                    if (off == null) off = Vec3d.ZERO;
                    float ox = (float) off.x, oy = (float) off.y, oz = (float) off.z;
                    for (int si = 0; si < 7 && !c.truncated; si++) {
                        EnumFacing side = si < 6 ? EnumFacing.values()[si] : null;
                        if (side != null) {
                            boolean render;
                            try { render = block.shouldSideBeRendered(actual, world, pos, side); }
                            catch (Throwable t) { render = true; }
                            if (!render) continue;
                        }
                        List<BakedQuad> quads;
                        try { quads = model.getQuads(actual, side, 0L); }
                        catch (Throwable t) { continue; }
                        if (quads == null) continue;
                        for (BakedQuad q : quads) {
                            addQuad(c, q, lx + ox, ly + oy, lz + oz);
                            if (c.truncated) break;
                        }
                    }
                }
            }
        }
        int vertexCount = c.vcount;
        long buildStart = System.nanoTime();
        if (vertexCount < 3) {
            // 空段：旧 BLAS 延迟销毁，旧顶点缓冲（只是构建输入）可以立即释放。
            NativeBridge.retireAccel(BLAS_BASE + slot);
            NativeBridge.releaseBuffer(VBUF_BASE + slot);
            SLOT_VALID[slot] = false; SLOT_VERTS[slot] = 0;
            tlasDirty = true;
            return;
        }
        POS_BUF.clear();
        FloatBuffer pf = POS_BUF.asFloatBuffer();
        pf.put(c.pos, 0, vertexCount * 3);
        AUX_BUF.clear();
        IntBuffer af = AUX_BUF.asIntBuffer();
        af.put(c.aux, 0, vertexCount * AUX_STRIDE);
        int rc = NativeBridge.createBuffer(VBUF_BASE + slot, MAX_VERTS * 3 * 4);
        if (rc == 0) rc = NativeBridge.uploadBufferRange(VBUF_BASE + slot, 0, POS_BUF, vertexCount * 3 * 4);
        if (rc == 0) rc = NativeBridge.uploadBufferRange(AUX_VERT, slot * AUX_SLOT_WORDS * 4, AUX_BUF, vertexCount * AUX_STRIDE * 4);
        if (rc == 0) rc = NativeBridge.buildBlas(BLAS_BASE + slot, VBUF_BASE + slot, vertexCount, 0);
        if (rc != 0) {
            SLOT_VALID[slot] = false; SLOT_VERTS[slot] = 0;
            tlasDirty = true;
            warnThrottled("[actrt] 世界几何构建失败 段=(" + sx + "," + sy + "," + sz + ") rc=" + rc);
            return;
        }
        SLOT_VALID[slot] = true;
        SLOT_VERTS[slot] = vertexCount;
        builtSections++;
        totalVertices += vertexCount;
        tlasDirty = true;
        FrameworkMod.LOG.info("[actrt] 世界几何 段=({},{},{}) 顶点={} 耗时={}ms 构建={}ms{}",
                sx, sy, sz, vertexCount, (System.nanoTime() - t0) / 1_000_000L,
                (System.nanoTime() - buildStart) / 1_000_000L, c.truncated ? " 已截断" : "");
    }

    private static void addQuad(Collector c, BakedQuad q, float bx, float by, float bz) {
        int[] data;
        try { data = q.getVertexData(); } catch (Throwable t) { return; }
        if (data == null || data.length != 28) return;
        TextureAtlasSprite sprite;
        try { sprite = q.getSprite(); } catch (Throwable t) { sprite = null; }
        int mat = sprite == null ? 0 : materialFor(sprite);
        if (mat < 0) return;
        if (c.vcount + 6 > MAX_VERTS) { c.truncated = true; return; }
        float minU = 0f, minV = 0f, spanU = 1f, spanV = 1f;
        if (sprite != null) {
            minU = sprite.getMinU(); minV = sprite.getMinV();
            float maxU = sprite.getMaxU(), maxV = sprite.getMaxV();
            spanU = Math.abs(maxU - minU) > 1e-6f ? (maxU - minU) : 1f;
            spanV = Math.abs(maxV - minV) > 1e-6f ? (maxV - minV) : 1f;
        }
        for (int k = 0; k < 6; k++) {
            int vi = k == 3 ? 0 : (k == 4 ? 2 : (k == 5 ? 3 : k));
            int b = vi * 7;
            float x = Float.intBitsToFloat(data[b]) + bx;
            float y = Float.intBitsToFloat(data[b + 1]) + by;
            float z = Float.intBitsToFloat(data[b + 2]) + bz;
            float u = 0.5f, v = 0.5f;
            if (sprite != null) {
                u = (Float.intBitsToFloat(data[b + 4]) - minU) / spanU;
                v = (Float.intBitsToFloat(data[b + 5]) - minV) / spanV;
                u = u < 0f ? 0f : (u > 1f ? 1f : u);
                v = v < 0f ? 0f : (v > 1f ? 1f : v);
            }
            c.emit(x, y, z, u, v, mat);
        }
    }

    private static int materialFor(TextureAtlasSprite sprite) {
        Integer cached = MATERIALS.get(sprite);
        if (cached != null) return cached;
        int[][] frames = null;
        try { frames = sprite.getFrameTextureData(0); } catch (Throwable t) {}
        if (frames == null || frames.length == 0 || frames[0] == null) { MATERIALS.put(sprite, 0); return 0; }
        int sw = sprite.getIconWidth(), sh = sprite.getIconHeight();
        int[] px = frames[0];
        if (sw <= 0 || sh <= 0 || px.length < sw * sh) { MATERIALS.put(sprite, 0); return 0; }
        int mw = Math.min(32, sw), mh = Math.min(32, sh);
        int[] rows = new int[mh];
        boolean anyTransparent = false, anyOpaque = false;
        for (int my = 0; my < mh; my++) {
            int sy = (int) ((long) my * sh / mh);
            int row = 0;
            for (int mx = 0; mx < mw; mx++) {
                int sx = (int) ((long) mx * sw / mw);
                int argb = px[sy * sw + sx];
                boolean transparent = ((argb >>> 24) & 0xFF) == 0;
                if (transparent) anyTransparent = true;
                else { row |= 1 << mx; anyOpaque = true; }
            }
            rows[my] = row;
        }
        if (!anyTransparent) {
            MATERIALS.put(sprite, 0);
            try {
                String n = sprite.getIconName();
                if (n != null && n.toLowerCase().contains("glass") && GLASS_LOGGED.add(n)) {
                    FrameworkMod.LOG.info("[actrt] 玻璃纹理 {} 无透明像素（阴影按完全不透明处理）", n);
                }
            } catch (Throwable ignored) {}
            return 0;
        }
        if (!anyOpaque) { MATERIALS.put(sprite, -1); return -1; }
        if (matCount >= MAT_MAX - 1) {
            MATERIALS.put(sprite, 0);
            if (!materialWarned) { materialWarned = true; warnThrottled("[actrt] alpha 裁剪材质超过 " + (MAT_MAX - 1) + " 个，后续按不透明处理"); }
            return 0;
        }
        int mat = ++matCount;
        MATERIALS.put(sprite, mat);
        String iconName = null;
        try { iconName = sprite.getIconName(); } catch (Throwable ignored) {}
        if (iconName != null && iconName.toLowerCase().contains("glass") && GLASS_LOGGED.add(iconName)) {
            int transparent = 0, opaque = 0;
            for (int i = 0; i < sw * sh; i++) {
                if (((px[i] >>> 24) & 0xFF) == 0) transparent++; else opaque++;
            }
            FrameworkMod.LOG.info("[actrt] 玻璃纹理 {} {}x{} 透明={} 不透明={} mat={}",
                    iconName, sw, sh, transparent, opaque, mat);
        }
        headerDirty = true;
        int base = HDR_MAT_TABLE + mat * HDR_MAT_STRIDE;
        HEADER[base] = mw;
        HEADER[base + 1] = mh;
        int maskBase = HDR_MAT_MASK + mat * MASK_WORDS;
        for (int y = 0; y < mh; y++) HEADER[maskBase + y] = rows[y];
        return mat;
    }

    private static void rebuildTlas() {
        tlasDirty = false;
        int count = 0;
        FloatBuffer fb = INST_DATA.asFloatBuffer();
        for (int slot = 0; slot < MAX_SLOTS; slot++) {
            if (!SLOT_VALID[slot]) continue;
            int off = count * 13;
            fb.put(off, (float) (BLAS_BASE + slot));
            int bx = SLOT_SX[slot] * SEC, by = SLOT_SY[slot] * SEC, bz = SLOT_SZ[slot] * SEC;
            fb.put(off + 1, 1f); fb.put(off + 2, 0f); fb.put(off + 3, 0f); fb.put(off + 4, bx);
            fb.put(off + 5, 0f); fb.put(off + 6, 1f); fb.put(off + 7, 0f); fb.put(off + 8, by);
            fb.put(off + 9, 0f); fb.put(off + 10, 0f); fb.put(off + 11, 1f); fb.put(off + 12, bz);
            HEADER[HDR_INSTANCE_MAP + count] = slot;
            count++;
        }
        if (count == 0) { tlasReady = false; return; }
        int rc = NativeBridge.createBuffer(INST_BUF, MAX_SLOTS * 13 * 4);
        if (rc == 0) rc = NativeBridge.uploadBuffer(INST_BUF, INST_DATA, count * 13 * 4);
        if (rc == 0) rc = NativeBridge.buildTlas(TLAS, INST_BUF, count);
        if (rc != 0) {
            tlasReady = false;
            warnThrottled("[actrt] TLAS 构建失败 rc=" + rc + " 实例=" + count);
            return;
        }
        NativeBridge.flushRetired();
        tlasReady = true;
        headerDirty = true;
        if (!loggedReady) {
            loggedReady = true;
            FrameworkMod.LOG.info("[actrt] RT TLAS 实例={} 已建段={} 顶点={} 总段构建={}",
                    count, count, totalVertices, builtSections);
        }
        headerReady = true;
    }

    private static void uploadHeader() {
        if (!auxReady) return;
        ByteBuffer hb = BufferUtils.createByteBuffer(HDR_WORDS * 4);
        hb.order(ByteOrder.LITTLE_ENDIAN);
        hb.asIntBuffer().put(HEADER);
        int rc = NativeBridge.uploadBuffer(AUX_HDR, hb, HDR_WORDS * 4);
        if (rc != 0) warnThrottled("[actrt] 光追表头上传失败 rc=" + rc);
        else headerDirty = false;
    }

    private static void warnThrottled(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastWarnMs > 5000L) {
            lastWarnMs = now;
            FrameworkMod.LOG.warn(msg);
        }
    }

    private static final class Collector {
        final float[] pos = new float[MAX_VERTS * 3];
        final int[] aux = new int[MAX_VERTS * AUX_STRIDE];
        int vcount;
        boolean truncated;
        void reset() { vcount = 0; truncated = false; }
        void emit(float x, float y, float z, float u, float v, int mat) {
            int pi = vcount * 3;
            pos[pi] = x; pos[pi + 1] = y; pos[pi + 2] = z;
            int ai = vcount * AUX_STRIDE;
            aux[ai] = Float.floatToIntBits(u);
            aux[ai + 1] = Float.floatToIntBits(v);
            aux[ai + 2] = mat;
            vcount++;
        }
    }
}
