package actrt;

import actrt.mixin.SpriteContentsAccessor;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.QuadInstance;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 真实模型网格的光追世界几何。
 *
 * 用游戏自己的区块模型管线（BlockStateModelSet + ModelBlockRenderer.tesselateBlock）把相机附近
 * 16×16×16 方块段重新生成四边形，顶点三角化后上传为顶点缓冲，每段建一个 BLAS；
 * 再用这些 BLAS 建一个 TLAS（每个实例平移到该段的世界坐标）。
 * 遮挡形状来自方块的实际渲染模型（台阶、楼梯、栅栏、雪层、植物/冰晶等），不是碰撞箱。
 *
 * 透明裁剪（alpha cutout）：每个顶点额外存「sprite 局部 UV + 材质号」到辅助缓冲，
 * 每个材质烘焙最多 32×32 的 1-bit alpha 掩码；BLAS 以非不透明几何构建，
 * 着色器用 ray_query 逐个 candidate 做 alpha 测试，透明像素不算遮挡。
 * 这样植物的实际轮廓（纹理镂空）会正确投影，而不是整张四边形。
 *
 * 段窗口 5×5×3（水平 ±2 段 = ±32 格，垂直 ±1 段），窗口跟随相机所在段移动；
 * 已有段缓存复用，只重建新进入窗口的段和方块变化影响的段（含边界相邻段）。
 */
public final class WorldGeometry {
    private static final int SEC = 16;
    private static final int RX = 2, RY = 1, RZ = 2;
    private static final int WINDOW = (RX * 2 + 1) * (RY * 2 + 1) * (RZ * 2 + 1); // 75
    private static final int MAX_SLOTS = 96;

    private static final int VBUF_BASE = 7000;
    private static final int BLAS_BASE = 8000;
    private static final int INST_BUF = 9000;
    private static final int TLAS = 9100;
    private static final int AUX_HDR_BUF = 7600;
    private static final int AUX_VERT_BUF = 7601;
    private static final int INST_BYTES = 13 * 4 * MAX_SLOTS;

    // 每段几何/辅助顶点上限；一个段 16^3，正常远低于此（地面段约 1~2k 顶点）
    private static final int MAX_VERTS = 16384;
    // 每个顶点 8 个 uint：u, v, 裁剪材质号, nx, ny, nz, 纹理号, tint(0xAARRGGBB)
    private static final int AUX_STRIDE = 8;
    private static final int AUX_SLOT_WORDS = MAX_VERTS * AUX_STRIDE;
    // M2 纹理表：每个 sprite 烘焙成 32x32 RGBA8（uint 打包成 r|g<<8|b<<16|a<<24），
    // 追加在 aux 顶点缓冲尾部，避免单独新增描述符绑定。
    private static final int TEX_MAX = 1024;
    private static final int TEX_SIZE = 32;
    private static final int TEX_WORDS = TEX_SIZE * TEX_SIZE;
    private static final int AUX_TEX_BASE = MAX_SLOTS * AUX_SLOT_WORDS;
    private static final int AUX_VERT_WORDS = AUX_TEX_BASE + TEX_MAX * TEX_WORDS;
    private static final int AUX_VERT_BYTES = AUX_VERT_WORDS * 4;

    // 辅助表头（uint32 字），与 world_effect.comp 保持一致
    private static final int HDR_INSTANCE_MAP = 0;       // 128 字：TLAS 实例号 -> 段槽位
    private static final int HDR_MAX_INSTANCES = 128;
    private static final int HDR_MAT_TABLE = 128;        // 每材质 4 字：[宽, 高, 0, 0]
    private static final int MAT_MAX = 256;              // 0 = 不裁剪；1..255 有效材质
    private static final int HDR_MAT_STRIDE = 4;
    private static final int HDR_MAT_MASK = HDR_MAT_TABLE + MAT_MAX * HDR_MAT_STRIDE; // 1152
    private static final int MASK_WORDS = 32;            // 每行 1 个字（最多 32 列），最多 32 行
    private static final int HDR_WORDS = HDR_MAT_MASK + MAT_MAX * MASK_WORDS;         // 9344
    private static final int HDR_BYTES = HDR_WORDS * 4;

    private static final ByteBuffer INST_DATA = ByteBuffer.allocateDirect(INST_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final int[] HEADER = new int[HDR_WORDS];
    private static final Map<TextureAtlasSprite, Integer> MATERIALS = new HashMap<>();
    private static final Map<TextureAtlasSprite, Integer> TEXTURES = new HashMap<>();
    private static final int[] TEX_BAKE = new int[TEX_WORDS];
    private static int texCount;
    private static final Collector COLLECTOR = new Collector();
    private static final Deque<Integer> FREE_SLOTS = new ArrayDeque<>();
    private static final Map<Key, Integer> ACTIVE = new HashMap<>();
    private static final Set<Key> NEEDED = new HashSet<>();
    private static final LinkedHashSet<Key> PENDING = new LinkedHashSet<>();
    private static final LinkedHashSet<Key> DIRTY = new LinkedHashSet<>();

    private static final int[] SLOT_SX = new int[MAX_SLOTS];
    private static final int[] SLOT_SY = new int[MAX_SLOTS];
    private static final int[] SLOT_SZ = new int[MAX_SLOTS];
    private static final boolean[] SLOT_VALID = new boolean[MAX_SLOTS];
    private static final int[] SLOT_VERTICES = new int[MAX_SLOTS];

    private static boolean initialized;
    private static boolean instBufReady;
    private static boolean auxReady;
    private static boolean tlasBuilt;
    private static boolean tlasReady;
    private static boolean tlasDirty;
    private static boolean headerDirty;
    private static int tlasInstances;
    private static int matCount;
    private static int lastCsX = Integer.MIN_VALUE, lastCsY, lastCsZ;
    private static Level lastLevel;
    private static BlockStateModelSet lastModelSet;
    private static ModelBlockRenderer renderer;
    private static long lastWarnMs;
    private static int builtSections;
    private static int totalVertices;

    private WorldGeometry() {}

    public static void tick() {
        if (!Actrt.isDeviceReady() || !NativeBridge.isAvailable()) return;
        try {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            if (level == null) {
                if (initialized) { resetAll(); initialized = false; }
                return;
            }
            BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
            if (modelSet == null) return;
            if (!initialized || modelSet != lastModelSet || level != lastLevel) {
                resetAll();
                lastModelSet = modelSet;
                lastLevel = level;
                renderer = new ModelBlockRenderer(false, true, mc.getBlockColors());
                initialized = true;
                lastCsX = Integer.MIN_VALUE;
                builtSections = 0;
                totalVertices = 0;
            }
            if (!ensureAuxBuffers()) return; // 辅助缓冲不可用：不建 TLAS，EffectRunner 会停止光追并报告原因
            Vec3 cam = mc.gameRenderer.mainCamera().position();
            int csx = Math.floorDiv((int) Math.floor(cam.x), SEC);
            int csy = Math.floorDiv((int) Math.floor(cam.y), SEC);
            int csz = Math.floorDiv((int) Math.floor(cam.z), SEC);
            if (csx != lastCsX || csy != lastCsY || csz != lastCsZ) {
                updateWindow(csx, csy, csz);
            }
            long t0 = System.nanoTime();
            // 1) 方块变化触发的段重建优先
            if (!DIRTY.isEmpty()) {
                List<Key> todo = new ArrayList<>(DIRTY);
                DIRTY.clear();
                for (int i = 0; i < todo.size(); i++) {
                    Key k = todo.get(i);
                    Integer slot = ACTIVE.get(k);
                    if (slot != null) {
                        rebuildSlot(level, slot, k);
                        tlasDirty = true;
                    }
                    if (System.nanoTime() - t0 > 12_000_000L) {
                        for (int j = i + 1; j < todo.size(); j++) {
                            Key r = todo.get(j);
                            if (ACTIVE.containsKey(r)) DIRTY.add(r);
                        }
                        break;
                    }
                }
            }
            // 2) 新进入窗口的段（最近的优先），每个 tick 最多 3 段，控制单帧耗时
            int built = 0;
            while (!PENDING.isEmpty()) {
                if (built >= 3) break;
                if (built > 0 && System.nanoTime() - t0 > 8_000_000L) break;
                Iterator<Key> it = PENDING.iterator();
                Key k = it.next();
                it.remove();
                if (ACTIVE.containsKey(k) || !NEEDED.contains(k)) continue;
                Integer slot = FREE_SLOTS.poll();
                if (slot == null) break;
                ACTIVE.put(k, slot);
                SLOT_SX[slot] = k.x; SLOT_SY[slot] = k.y; SLOT_SZ[slot] = k.z;
                SLOT_VALID[slot] = false;
                rebuildSlot(level, slot, k);
                tlasDirty = true;
                built++;
            }
            if (tlasDirty) {
                tlasDirty = false;
                rebuildTlas();
            }
            if (headerDirty) {
                if (!uploadHeader()) tlasReady = false;
                else if (tlasBuilt) tlasReady = true;
            }
        } catch (Throwable t) {
            long now = System.currentTimeMillis();
            if (now - lastWarnMs > 5000) {
                lastWarnMs = now;
                Actrt.LOGGER.warn("[actrt] 世界几何更新失败: {}", t.toString());
            }
        }
    }

    private static void resetAll() {
        // 旧 TLAS 可能仍引用这些 BLAS：先移入延迟销毁队列（新 TLAS 建好后再 flush），
        // 段的顶点缓冲不依赖 TLAS，可以立即释放（原生会等 GPU 空闲）。
        for (int slot : ACTIVE.values()) {
            NativeBridge.retireAccel(BLAS_BASE + slot);
            NativeBridge.releaseBuffer(VBUF_BASE + slot);
        }
        ACTIVE.clear();
        NEEDED.clear();
        PENDING.clear();
        DIRTY.clear();
        FREE_SLOTS.clear();
        for (int i = 0; i < MAX_SLOTS; i++) {
            FREE_SLOTS.add(i);
            SLOT_VALID[i] = false;
        }
        MATERIALS.clear();
        TEXTURES.clear();
        texCount = 0;
        java.util.Arrays.fill(HEADER, 0);
        matCount = 0;
        lastCsX = Integer.MIN_VALUE;
        tlasBuilt = false;
        tlasReady = false;
        tlasDirty = false;
        tlasInstances = 0;
        headerDirty = true;
    }

    private static void updateWindow(int csx, int csy, int csz) {
        lastCsX = csx; lastCsY = csy; lastCsZ = csz;
        Set<Key> nowNeeded = new HashSet<>();
        List<Key> order = new ArrayList<>(WINDOW);
        for (int dx = -RX; dx <= RX; dx++) {
            for (int dy = -RY; dy <= RY; dy++) {
                for (int dz = -RZ; dz <= RZ; dz++) {
                    Key k = new Key(csx + dx, csy + dy, csz + dz);
                    nowNeeded.add(k);
                    order.add(k);
                }
            }
        }
        Iterator<Map.Entry<Key, Integer>> it = ACTIVE.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Key, Integer> e = it.next();
            if (!nowNeeded.contains(e.getKey())) {
                int slot = e.getValue();
                SLOT_VALID[slot] = false;
                // BLAS 延迟到新 TLAS 构建成功后再销毁；顶点缓冲可立即释放（等 GPU 空闲）。
                NativeBridge.retireAccel(BLAS_BASE + slot);
                NativeBridge.releaseBuffer(VBUF_BASE + slot);
                FREE_SLOTS.add(slot);
                DIRTY.remove(e.getKey());
                it.remove();
                tlasDirty = true;
            }
        }
        NEEDED.clear();
        NEEDED.addAll(nowNeeded);
        DIRTY.removeIf(k -> !nowNeeded.contains(k));
        order.sort(Comparator.comparingInt(k -> (k.x - csx) * (k.x - csx) + (k.y - csy) * (k.y - csy) + (k.z - csz) * (k.z - csz)));
        PENDING.clear();
        for (Key k : order) {
            if (!ACTIVE.containsKey(k)) PENDING.add(k);
        }
    }

    private static boolean ensureInstanceBuffer() {
        if (instBufReady) return true;
        int rc = NativeBridge.createBuffer(INST_BUF, INST_BYTES);
        if (rc != 0) {
            Actrt.LOGGER.warn("[actrt] TLAS 实例缓冲创建失败 rc={}", rc);
            return false;
        }
        instBufReady = true;
        return true;
    }

    private static boolean ensureAuxBuffers() {
        if (auxReady) return true;
        int rc = NativeBridge.createBuffer(AUX_HDR_BUF, HDR_BYTES);
        if (rc != 0) {
            warnThrottled("[actrt] 光追辅助表头缓冲创建失败 rc=" + rc + "，硬件光追暂停（无软件回退）");
            return false;
        }
        rc = NativeBridge.createBuffer(AUX_VERT_BUF, AUX_VERT_BYTES);
        if (rc != 0) {
            warnThrottled("[actrt] 光追辅助顶点缓冲创建失败 rc=" + rc + "，硬件光追暂停（无软件回退）");
            return false;
        }
        auxReady = true;
        headerDirty = true;
        return true;
    }

    private static boolean uploadHeader() {
        if (!auxReady) return false;
        ByteBuffer hb = ByteBuffer.allocateDirect(HDR_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        hb.asIntBuffer().put(HEADER);
        int rc = NativeBridge.uploadBuffer(AUX_HDR_BUF, hb, HDR_BYTES);
        if (rc != 0) {
            warnThrottled("[actrt] 光追辅助表头上传失败 rc=" + rc);
            return false;
        }
        headerDirty = false;
        return true;
    }

    private static void rebuildSlot(ClientLevel level, int slot, Key k) {
        long t0 = System.nanoTime();
        COLLECTOR.reset();
        int bx = k.x * SEC, by = k.y * SEC, bz = k.z * SEC;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int errors = 0;
        for (int y = 0; y < SEC; y++) {
            for (int z = 0; z < SEC; z++) {
                for (int x = 0; x < SEC; x++) {
                    pos.set(bx + x, by + y, bz + z);
                    BlockState st = level.getBlockState(pos);
                    if (st.isAir()) continue;
                    if (st.getRenderShape() != RenderShape.MODEL) continue;
                    BlockStateModel model = lastModelSet.get(st);
                    if (model == null) continue;
                    try {
                        renderer.tesselateBlock(COLLECTOR, x, y, z, level, pos, st, model, st.getSeed(pos));
                    } catch (Throwable t) {
                        if (errors++ == 0) {
                            Actrt.LOGGER.warn("[actrt] 方块模型网格失败 {} @ {}: {}", st, pos, t.toString());
                        }
                    }
                }
            }
        }
        int vertexCount = COLLECTOR.vcount;
        if (vertexCount < 3) {
            SLOT_VALID[slot] = false;
            SLOT_VERTICES[slot] = 0;
            return;
        }
        int floats = vertexCount * 3;
        ByteBuffer bb = ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.LITTLE_ENDIAN);
        bb.asFloatBuffer().put(COLLECTOR.pos, 0, floats);
        int vbuf = VBUF_BASE + slot;
        int blas = BLAS_BASE + slot;
        // opaque=false：所有几何都作为 candidate 交给着色器，以便按纹理 alpha 做裁剪
        int rc = NativeBridge.createBuffer(vbuf, floats * 4);
        if (rc == 0) rc = NativeBridge.uploadBuffer(vbuf, bb, floats * 4);
        if (rc == 0) rc = NativeBridge.buildBlas(blas, vbuf, vertexCount, false);
        if (rc == 0) {
            int auxWords = vertexCount * AUX_STRIDE;
            ByteBuffer ab = ByteBuffer.allocateDirect(auxWords * 4).order(ByteOrder.LITTLE_ENDIAN);
            ab.asIntBuffer().put(COLLECTOR.aux, 0, auxWords);
            rc = NativeBridge.uploadBufferRange(AUX_VERT_BUF, ab,
                    slot * AUX_SLOT_WORDS * 4, auxWords * 4);
        }
        if (rc != 0) {
            SLOT_VALID[slot] = false;
            SLOT_VERTICES[slot] = 0;
            Actrt.LOGGER.warn("[actrt] 世界几何构建失败 段=({},{},{}) rc={}", k.x, k.y, k.z, rc);
            return;
        }
        SLOT_VALID[slot] = true;
        SLOT_VERTICES[slot] = vertexCount;
        builtSections++;
        totalVertices += vertexCount;
        if (COLLECTOR.truncated) {
            Actrt.LOGGER.warn("[actrt] 世界几何段 ({},{},{}) 超过 {} 顶点，已截断", k.x, k.y, k.z, MAX_VERTS);
        }
        Actrt.LOGGER.info("[actrt] 世界几何 段=({},{},{}) 顶点={} 耗时={}ms",
                k.x, k.y, k.z, vertexCount, (System.nanoTime() - t0) / 1_000_000L);
    }

    private static void rebuildTlas() {
        int count = 0;
        // 注意：ByteBuffer.putFloat(index, v) 的 index 是「字节偏移」；这里用 FloatBuffer 的
        // 浮点下标，避免 13 个 float 互相覆盖（之前把 13 当字节用，blasId 被写坏导致 buildTlas rc=6）。
        FloatBuffer fb = INST_DATA.asFloatBuffer();
        for (int slot = 0; slot < MAX_SLOTS; slot++) {
            if (!SLOT_VALID[slot]) continue;
            int off = count * 13;
            fb.put(off, (float) (BLAS_BASE + slot));
            int bx = SLOT_SX[slot] * SEC, by = SLOT_SY[slot] * SEC, bz = SLOT_SZ[slot] * SEC;
            fb.put(off + 1, 1f); fb.put(off + 2, 0f);
            fb.put(off + 3, 0f); fb.put(off + 4, bx);
            fb.put(off + 5, 0f); fb.put(off + 6, 1f);
            fb.put(off + 7, 0f); fb.put(off + 8, by);
            fb.put(off + 9, 0f); fb.put(off + 10, 0f);
            fb.put(off + 11, 1f); fb.put(off + 12, bz);
            HEADER[HDR_INSTANCE_MAP + count] = slot;
            count++;
        }
        headerDirty = true;
        if (count == 0) {
            tlasBuilt = false;
            tlasReady = false;
            tlasInstances = 0;
            return;
        }
        if (!ensureInstanceBuffer()) { tlasBuilt = false; tlasReady = false; return; }
        int bytes = count * 13 * 4;
        int rc = NativeBridge.uploadBuffer(INST_BUF, INST_DATA, bytes);
        if (rc == 0) rc = NativeBridge.buildTlas(TLAS, INST_BUF, count);
        if (rc != 0) {
            tlasBuilt = false;
            tlasReady = false;
            warnThrottled("[actrt] TLAS 构建失败 rc=" + rc + " 实例=" + count);
            return;
        }
        // 新 TLAS 已经引用最新 BLAS，旧 TLAS 已在原生 buildTlas 内被替换并销毁；
        // 现在才安全地释放被替换下来的旧 BLAS（原生会先等 GPU 空闲）。
        NativeBridge.flushRetired();
        boolean changed = count != tlasInstances;
        tlasBuilt = true;
        tlasReady = true;
        tlasInstances = count;
        if (changed) Actrt.LOGGER.info("[actrt] RT TLAS 实例={} 已建段={} 顶点={}", count, builtSections, totalVertices);
    }

    /**
     * 方块变化：标记其所在段（以及方块位于段边界时受面剔除/连接模型影响的相邻段）为脏，
     * 下个 tick 重建这些段。只在相机窗口内的段需要处理。
     */
    public static void onBlockChanged(BlockPos pos, BlockState state) {
        if (!initialized || ACTIVE.isEmpty() || pos == null) return;
        int sx = Math.floorDiv(pos.getX(), SEC);
        int sy = Math.floorDiv(pos.getY(), SEC);
        int sz = Math.floorDiv(pos.getZ(), SEC);
        Key k = new Key(sx, sy, sz);
        if (ACTIVE.containsKey(k)) DIRTY.add(k);
        if (!NEEDED.contains(k)) return;
        int lx = pos.getX() - sx * SEC;
        int ly = pos.getY() - sy * SEC;
        int lz = pos.getZ() - sz * SEC;
        if (lx == 0) markDirtyIfActive(sx - 1, sy, sz);
        if (lx == SEC - 1) markDirtyIfActive(sx + 1, sy, sz);
        if (ly == 0) markDirtyIfActive(sx, sy - 1, sz);
        if (ly == SEC - 1) markDirtyIfActive(sx, sy + 1, sz);
        if (lz == 0) markDirtyIfActive(sx, sy, sz - 1);
        if (lz == SEC - 1) markDirtyIfActive(sx, sy, sz + 1);
    }

    private static void markDirtyIfActive(int sx, int sy, int sz) {
        Key k = new Key(sx, sy, sz);
        if (ACTIVE.containsKey(k)) DIRTY.add(k);
    }

    private static void warnThrottled(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastWarnMs > 5000) {
            lastWarnMs = now;
            Actrt.LOGGER.warn(msg);
        }
    }

    /**
     * 返回 sprite 的材质号：0 = 完全不透明（不做 alpha 测试）；-1 = 完全透明（整个四边形跳过）；
     * >0 = 裁剪材质，掩码已写入表头。
     */
    private static int materialFor(TextureAtlasSprite sprite) {
        Integer cached = MATERIALS.get(sprite);
        if (cached != null) return cached;
        SpriteContents contents = sprite.contents();
        if (contents == null) { MATERIALS.put(sprite, 0); return 0; }
        int sw = contents.width(), sh = contents.height();
        if (sw <= 0 || sh <= 0) { MATERIALS.put(sprite, 0); return 0; }
        int mw = Math.min(32, sw), mh = Math.min(32, sh);
        int[] rows = new int[mh];
        boolean anyTransparent = false, anyOpaque = false;
        for (int my = 0; my < mh; my++) {
            int sy = (int) ((long) my * sh / mh);
            int row = 0;
            for (int mx = 0; mx < mw; mx++) {
                int sx = (int) ((long) mx * sw / mw);
                boolean transparent = contents.isTransparent(0, sx, sy);
                if (transparent) anyTransparent = true;
                else { row |= 1 << mx; anyOpaque = true; }
            }
            rows[my] = row;
        }
        if (!anyTransparent) { MATERIALS.put(sprite, 0); return 0; }
        if (!anyOpaque) { MATERIALS.put(sprite, -1); return -1; }
        if (matCount >= MAT_MAX - 1) {
            MATERIALS.put(sprite, 0);
            warnThrottled("[actrt] 裁剪材质超过 " + (MAT_MAX - 1) + " 个，后续材质不做 alpha 裁剪");
            return 0;
        }
        int mat = ++matCount;
        MATERIALS.put(sprite, mat);
        int base = HDR_MAT_TABLE + mat * HDR_MAT_STRIDE;
        HEADER[base] = mw;
        HEADER[base + 1] = mh;
        int maskBase = HDR_MAT_MASK + mat * MASK_WORDS;
        for (int y = 0; y < mh; y++) HEADER[maskBase + y] = rows[y];
        headerDirty = true;
        return mat;
    }

    /**
     * 给 sprite 分配纹理号并烘焙 32x32 RGBA 到 aux 顶点缓冲尾部的纹理表。
     * 0 表示无纹理（白色）；1..TEX_MAX-1 为已烘焙纹理。
     */
    private static int textureFor(TextureAtlasSprite sprite) {
        if (sprite == null) return 0;
        Integer cached = TEXTURES.get(sprite);
        if (cached != null) return cached;
        if (texCount >= TEX_MAX - 1) {
            TEXTURES.put(sprite, 0);
            warnThrottled("[actrt] 纹理表超过 " + (TEX_MAX - 1) + " 个，后续方块使用白色材质");
            return 0;
        }
        try {
            SpriteContents contents = sprite.contents();
            if (contents == null) { TEXTURES.put(sprite, 0); return 0; }
            NativeImage img = ((SpriteContentsAccessor) contents).actrt$getOriginalImage();
            int sw = contents.width(), sh = contents.height();
            if (img == null || sw <= 0 || sh <= 0) { TEXTURES.put(sprite, 0); return 0; }
            for (int y = 0; y < TEX_SIZE; y++) {
                int sy = Math.min(sh - 1, (int) ((long) y * sh / TEX_SIZE));
                for (int x = 0; x < TEX_SIZE; x++) {
                    int sx = Math.min(sw - 1, (int) ((long) x * sw / TEX_SIZE));
                    int argb = img.getPixel(sx, sy); // ARGB
                    int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF, a = (argb >>> 24) & 0xFF;
                    TEX_BAKE[y * TEX_SIZE + x] = r | (g << 8) | (b << 16) | (a << 24);
                }
            }
            int id = ++texCount;
            ByteBuffer tb = ByteBuffer.allocateDirect(TEX_WORDS * 4).order(ByteOrder.LITTLE_ENDIAN);
            tb.asIntBuffer().put(TEX_BAKE);
            int rc = NativeBridge.uploadBufferRange(AUX_VERT_BUF, tb,
                    (AUX_TEX_BASE + id * TEX_WORDS) * 4, TEX_WORDS * 4);
            if (rc != 0) {
                warnThrottled("[actrt] 纹理上传失败 mat=" + id + " rc=" + rc);
                TEXTURES.put(sprite, 0);
                return 0;
            }
            TEXTURES.put(sprite, id);
            return id;
        } catch (Throwable t) {
            warnThrottled("[actrt] 读取 sprite 纹理失败: " + t);
            TEXTURES.put(sprite, 0);
            return 0;
        }
    }

    public static boolean tlasReady() { return tlasReady; }
    public static int tlasId() { return TLAS; }
    public static int auxHeaderBufferId() { return auxReady ? AUX_HDR_BUF : 0; }
    public static int auxVertexBufferId() { return auxReady ? AUX_VERT_BUF : 0; }
    public static int activeSections() { return ACTIVE.size(); }

    private static final class Key {
        final int x, y, z;
        Key(int x, int y, int z) { this.x = x; this.y = y; this.z = z; }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Key k)) return false;
            return x == k.x && y == k.y && z == k.z;
        }
        @Override public int hashCode() { return (x * 31 + y) * 31 + z; }
    }

    /**
     * 收集 ModelBlockRenderer 输出的四边形：位置（每个四边形拆两个三角形、6 个顶点），
     * 同时收集每个顶点的 sprite 局部 UV 与材质号，供着色器做 alpha 裁剪。
     */
    private static final class Collector implements BlockQuadOutput {
        final float[] pos = new float[MAX_VERTS * 3];
        final int[] aux = new int[MAX_VERTS * AUX_STRIDE];
        int vcount;
        boolean truncated;

        void reset() { vcount = 0; truncated = false; }

        private void emit(float x, float y, float z, Vector3fc p, float u, float v, int mat,
                          float nx, float ny, float nz, int tex, int tint) {
            int pi = vcount * 3;
            pos[pi] = x + p.x();
            pos[pi + 1] = y + p.y();
            pos[pi + 2] = z + p.z();
            int ai = vcount * AUX_STRIDE;
            aux[ai] = Float.floatToIntBits(u);
            aux[ai + 1] = Float.floatToIntBits(v);
            aux[ai + 2] = mat;
            aux[ai + 3] = Float.floatToIntBits(nx);
            aux[ai + 4] = Float.floatToIntBits(ny);
            aux[ai + 5] = Float.floatToIntBits(nz);
            aux[ai + 6] = tex;
            aux[ai + 7] = tint;
            vcount++;
        }

        @Override
        public void put(float x, float y, float z, BakedQuad quad, QuadInstance instance) {
            if (vcount + 6 > MAX_VERTS) { truncated = true; return; }
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            int mat = sprite == null ? 0 : materialFor(sprite);
            if (mat < 0) return; // 整张纹理透明，不参与投影
            int tex = sprite == null ? 0 : textureFor(sprite);
            int tint = instance == null ? 0xFFFFFFFF : instance.getColor();
            if ((tint >>> 24) == 0) tint = 0xFFFFFFFF;
            float u0 = 0f, v0 = 0f, uw = 1f, vh = 1f;
            if (sprite != null) {
                u0 = sprite.getU0(); v0 = sprite.getV0();
                float u1 = sprite.getU1(), v1 = sprite.getV1();
                uw = u1 - u0; vh = v1 - v0;
                if (uw == 0f) uw = 1f;
                if (vh == 0f) vh = 1f;
            }
            Vector3fc p0 = quad.position0(), p1 = quad.position1(), p2 = quad.position2(), p3 = quad.position3();
            long q0 = quad.packedUV(0), q1 = quad.packedUV(1), q2 = quad.packedUV(2), q3 = quad.packedUV(3);
            // 平面四边形法线：cross(p1-p0, p2-p0)；用 quad.direction() 定朝向（null 表示交叉/双面模型）
            float e1x = p1.x() - p0.x(), e1y = p1.y() - p0.y(), e1z = p1.z() - p0.z();
            float e2x = p2.x() - p0.x(), e2y = p2.y() - p0.y(), e2z = p2.z() - p0.z();
            float nx = e1y * e2z - e1z * e2y;
            float ny = e1z * e2x - e1x * e2z;
            float nz = e1x * e2y - e1y * e2x;
            float nl = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (nl > 1e-12f) { nx /= nl; ny /= nl; nz /= nl; }
            else { nx = 0f; ny = 1f; nz = 0f; }
            net.minecraft.core.Direction dir = quad.direction();
            if (dir != null) {
                float d = nx * dir.getStepX() + ny * dir.getStepY() + nz * dir.getStepZ();
                if (d < 0f) { nx = -nx; ny = -ny; nz = -nz; }
            }
            // 顶点顺序与三角形索引一致：0,1,2, 0,2,3
            emitQuadVertex(x, y, z, p0, q0, mat, u0, v0, uw, vh, nx, ny, nz, tex, tint);
            emitQuadVertex(x, y, z, p1, q1, mat, u0, v0, uw, vh, nx, ny, nz, tex, tint);
            emitQuadVertex(x, y, z, p2, q2, mat, u0, v0, uw, vh, nx, ny, nz, tex, tint);
            emitQuadVertex(x, y, z, p0, q0, mat, u0, v0, uw, vh, nx, ny, nz, tex, tint);
            emitQuadVertex(x, y, z, p2, q2, mat, u0, v0, uw, vh, nx, ny, nz, tex, tint);
            emitQuadVertex(x, y, z, p3, q3, mat, u0, v0, uw, vh, nx, ny, nz, tex, tint);
        }

        private void emitQuadVertex(float x, float y, float z, Vector3fc p, long packedUV,
                                    int mat, float u0, float v0, float uw, float vh,
                                    float nx, float ny, float nz, int tex, int tint) {
            float u = 0f, v = 0f;
            if (tex > 0) {
                float au = Float.intBitsToFloat((int) packedUV);
                float av = Float.intBitsToFloat((int) (packedUV >>> 32));
                u = (au - u0) / uw;
                v = (av - v0) / vh;
                if (u < 0f) u = 0f; else if (u > 1f) u = 1f;
                if (v < 0f) v = 0f; else if (v > 1f) v = 1f;
            }
            emit(x, y, z, p, u, v, mat, nx, ny, nz, tex, tint);
        }
    }
}
