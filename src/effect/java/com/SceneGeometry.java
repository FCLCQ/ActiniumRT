package com.example.actrt;

import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.model.ModelBox;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.RenderItem;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.block.model.ItemTransformVec3f;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.passive.AbstractChestHorse;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHandSide;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.lwjgl.BufferUtils;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.List;

/**
 * 由真实方块模型（烘焙四边形）加实体/方块实体的盒体构建光追场景，
 * 形式为世界空间中的三角面片集合。
 */
public final class SceneGeometry {
    /** 世界空间三角形顶点：每顶点 3 个 float，每三角形 3 个顶点。 */
    public static FloatBuffer vertices;
    public static int vertexCount;
    public static FloatBuffer transVertices;
    public static int transVertexCount;
    public static FloatBuffer dynVertices;
    public static int dynVertexCount;
    public static FloatBuffer shadowVertices;
    public static int shadowVertexCount;

    private static final HashMap<IBlockState, float[]> STATE_CACHE = new HashMap<>();
    private static final HashMap<IBlockState, float[]> PLANT_CACHE = new HashMap<>();
    private static float[] staging = new float[1 << 16];
    private static int stagingSize = 0;
    private static float[] transStaging = new float[1 << 14];
    private static int transSize = 0;
    private static float[] dynStaging = new float[1 << 12];
    private static int dynSize = 0;
    private static float[] shadowStaging = new float[1 << 11];
    private static int shadowSize = 0;
    private static volatile boolean hasStatic = false;
    private static int staticRevision = 1;
    private static int staticTick = 0;
    private static volatile boolean staticDirty = true;
    private static int lastBaseX, lastBaseY, lastBaseZ;

    /** 光照网格：头部 8 个 float（origin xyz、dims xyz、valid、保留），随后每格一个 float，
     *  位模式为 blockLevel | (skyLevel << 4)。只在静态几何重建时刷新。 */
    private static FloatBuffer lightGrid;
    private static int lightGridSize;
    private static boolean lightGridDirty;
    private static int gridSx, gridSy, gridSz;
    private static long lastLightResampleMs;

    private SceneGeometry() {}

    private static void put(float v) {
        if (stagingSize == staging.length) {
            staging = Arrays.copyOf(staging, staging.length * 2);
        }
        staging[stagingSize++] = v;
    }

    private static void putTrans(float v) {
        if (transSize == transStaging.length) {
            transStaging = Arrays.copyOf(transStaging, transStaging.length * 2);
        }
        transStaging[transSize++] = v;
    }

    private static void boxTrans(double x0, double y0, double z0, double x1, double y1, double z1) {
        if (x1 - x0 < 1e-4 || y1 - y0 < 1e-4 || z1 - z0 < 1e-4) return;
        float ax0 = (float) x0, ay0 = (float) y0, az0 = (float) z0;
        float ax1 = (float) x1, ay1 = (float) y1, az1 = (float) z1;
        float[][] v = {
                {ax0, ay0, az0}, {ax1, ay0, az0}, {ax1, ay1, az0}, {ax0, ay1, az0},
                {ax0, ay0, az1}, {ax1, ay0, az1}, {ax1, ay1, az1}, {ax0, ay1, az1},
        };
        int[] idx = {
                0, 1, 2, 0, 2, 3,
                4, 6, 5, 4, 7, 6,
                0, 4, 5, 0, 5, 1,
                3, 2, 6, 3, 6, 7,
                0, 3, 7, 0, 7, 4,
                1, 5, 6, 1, 6, 2,
        };
        for (int i : idx) {
            putTrans(v[i][0]); putTrans(v[i][1]); putTrans(v[i][2]);
        }
    }

    /** 绕竖直轴（偏航）旋转的盒体，追加到不透明暂存区。 */
    private static void rotatedBoxDyn(double px, double py, double pz,
                                      double cx, double cy, double cz,
                                      double sx, double sy, double sz, float yawDeg) {
        double rad = Math.toRadians(yawDeg);
        double co = Math.cos(rad), si = Math.sin(rad);
        double[][] local = {
                {-1, -1, -1}, {1, -1, -1}, {1, 1, -1}, {-1, 1, -1},
                {-1, -1, 1}, {1, -1, 1}, {1, 1, 1}, {-1, 1, 1},
        };
        float[][] v = new float[8][3];
        for (int i = 0; i < 8; i++) {
            double lx = local[i][0] * sx * 0.5D;
            double ly = local[i][1] * sy * 0.5D;
            double lz = local[i][2] * sz * 0.5D;
            v[i][0] = (float) (px + cx + lx * co - lz * si);
            v[i][1] = (float) (py + cy + ly);
            v[i][2] = (float) (pz + cz + lx * si + lz * co);
        }
        int[] tri = {
                0, 1, 2, 0, 2, 3,
                4, 6, 5, 4, 7, 6,
                0, 4, 5, 0, 5, 1,
                3, 2, 6, 3, 6, 7,
                0, 3, 7, 0, 7, 4,
                1, 5, 6, 1, 6, 2,
        };
        for (int i : tri) {
            putDyn(v[i][0]); putDyn(v[i][1]); putDyn(v[i][2]);
        }
    }

    private static void rotatedBox(double px, double py, double pz,
                                   double cx, double cy, double cz,
                                   double sx, double sy, double sz, float yawDeg) {
        double rad = Math.toRadians(yawDeg);
        double co = Math.cos(rad), si = Math.sin(rad);
        double[][] local = {
                {-1, -1, -1}, {1, -1, -1}, {1, 1, -1}, {-1, 1, -1},
                {-1, -1, 1}, {1, -1, 1}, {1, 1, 1}, {-1, 1, 1},
        };
        float[][] v = new float[8][3];
        for (int i = 0; i < 8; i++) {
            double lx = local[i][0] * sx * 0.5D;
            double ly = local[i][1] * sy * 0.5D;
            double lz = local[i][2] * sz * 0.5D;
            v[i][0] = (float) (px + cx + lx * co - lz * si);
            v[i][1] = (float) (py + cy + ly);
            v[i][2] = (float) (pz + cz + lx * si + lz * co);
        }
        int[] tri = {
                0, 1, 2, 0, 2, 3,
                4, 6, 5, 4, 7, 6,
                0, 4, 5, 0, 5, 1,
                3, 2, 6, 3, 6, 7,
                0, 3, 7, 0, 7, 4,
                1, 5, 6, 1, 6, 2,
        };
        for (int i : tri) {
            put(v[i][0]); put(v[i][1]); put(v[i][2]);
        }
    }

    private static void putDyn(float v) {
        if (dynSize == dynStaging.length) {
            dynStaging = Arrays.copyOf(dynStaging, dynStaging.length * 2);
        }
        dynStaging[dynSize++] = v;
    }

    /** 肢体盒体，绕枢轴做俯仰（X）与偏航（Y）旋转；写入动态暂存区。 */
    private static float interpolateRotation(float prev, float current, float partial) {
        float delta = current - prev;
        while (delta < -180.0F) delta += 360.0F;
        while (delta >= 180.0F) delta -= 360.0F;
        return prev + partial * delta;
    }

    private static void limbBoxDyn(double px, double py, double pz,
                                   double pvx, double pvy, double pvz,
                                   double cx, double cy, double cz,
                                   double sx, double sy, double sz,
                                   float pitchDeg, float yawDeg) {
        double pr = Math.toRadians(pitchDeg), yr = Math.toRadians(yawDeg);
        double cp = Math.cos(pr), sp = Math.sin(pr);
        double cy0 = Math.cos(yr), sy0 = Math.sin(yr);
        double[][] local = {
                {-1, -1, -1}, {1, -1, -1}, {1, 1, -1}, {-1, 1, -1},
                {-1, -1, 1}, {1, -1, 1}, {1, 1, 1}, {-1, 1, 1},
        };
        int[] tri = {
                0, 1, 2, 0, 2, 3,
                4, 6, 5, 4, 7, 6,
                0, 4, 5, 0, 5, 1,
                3, 2, 6, 3, 6, 7,
                0, 3, 7, 0, 7, 4,
                1, 5, 6, 1, 6, 2,
        };
        for (int t = 0; t < tri.length; t += 3) {
            for (int q = 0; q < 3; q++) {
                double[] c = local[tri[t + q]];
                double lx = c[0] * sx * 0.5D + cx;
                double ly = c[1] * sy * 0.5D + cy;
                double lz = c[2] * sz * 0.5D + cz;
                double ry = ly * cp - lz * sp;
                double rz = ly * sp + lz * cp;
                double wx = lx * cy0 - rz * sy0;
                double wz = lx * sy0 + rz * cy0;
                putDyn((float) (px + pvx + wx));
                putDyn((float) (py + pvy + ry));
                putDyn((float) (pz + pvz + wz));
            }
        }
    }

    private static void putShadow(float v) {
        if (shadowSize == shadowStaging.length) {
            shadowStaging = Arrays.copyOf(shadowStaging, shadowStaging.length * 2);
        }
        shadowStaging[shadowSize++] = v;
    }

    /** 与 limbBoxDyn 相同，但写入仅阴影暂存区（不参与主射线命中）。 */
    private static void limbBoxShadow(double px, double py, double pz,
                                      double pvx, double pvy, double pvz,
                                      double cx, double cy, double cz,
                                      double sx, double sy, double sz,
                                      float pitchDeg, float yawDeg) {
        double pr = Math.toRadians(pitchDeg), yr = Math.toRadians(yawDeg);
        double cp = Math.cos(pr), sp = Math.sin(pr);
        double cy0 = Math.cos(yr), sy0 = Math.sin(yr);
        double[][] local = {
                {-1, -1, -1}, {1, -1, -1}, {1, 1, -1}, {-1, 1, -1},
                {-1, -1, 1}, {1, -1, 1}, {1, 1, 1}, {-1, 1, 1},
        };
        int[] tri = {
                0, 1, 2, 0, 2, 3,
                4, 6, 5, 4, 7, 6,
                0, 4, 5, 0, 5, 1,
                3, 2, 6, 3, 6, 7,
                0, 3, 7, 0, 7, 4,
                1, 5, 6, 1, 6, 2,
        };
        for (int t = 0; t < tri.length; t += 3) {
            for (int q = 0; q < 3; q++) {
                double[] c = local[tri[t + q]];
                double lx = c[0] * sx * 0.5D + cx;
                double ly = c[1] * sy * 0.5D + cy;
                double lz = c[2] * sz * 0.5D + cz;
                double ry = ly * cp - lz * sp;
                double rz = ly * sp + lz * cp;
                double wx = lx * cy0 - rz * sy0;
                double wz = lx * sy0 + rz * cy0;
                putShadow((float) (px + pvx + wx));
                putShadow((float) (py + pvy + ry));
                putShadow((float) (pz + pvz + wz));
            }
        }
    }

    private static void box(double x0, double y0, double z0, double x1, double y1, double z1) {
        if (x1 - x0 < 1e-4 || y1 - y0 < 1e-4 || z1 - z0 < 1e-4) return;
        float ax0 = (float) x0, ay0 = (float) y0, az0 = (float) z0;
        float ax1 = (float) x1, ay1 = (float) y1, az1 = (float) z1;
        float[][] v = {
                {ax0, ay0, az0}, {ax1, ay0, az0}, {ax1, ay1, az0}, {ax0, ay1, az0},
                {ax0, ay0, az1}, {ax1, ay0, az1}, {ax1, ay1, az1}, {ax0, ay1, az1},
        };
        int[] idx = {
                0, 1, 2, 0, 2, 3,
                4, 6, 5, 4, 7, 6,
                0, 4, 5, 0, 5, 1,
                3, 2, 6, 3, 6, 7,
                0, 3, 7, 0, 7, 4,
                1, 5, 6, 1, 6, 2,
        };
        for (int i : idx) {
            put(v[i][0]); put(v[i][1]); put(v[i][2]);
        }
    }

    /**
     * 薄片植物/藤蔓方块的模型空间三角形，按 sprite 的 alpha 做掩码，
     * 使阴影贴合真实的叶片/花瓣轮廓，不使用完整的交叉四边形。
     * 按方块状态缓存（仅在切换世界或更换资源时重建）。
     */
    /** 只重采样光照网格，不动几何。格数与当前半径一致时才有意义。 */
    private static void resampleLights(World world, BlockPos base, int r, int ry) {
        if (lightGrid == null || gridSx != 2 * r + 1 || gridSy != 2 * ry + 1) return;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = -ry; dy <= ry; dy++) {
                    BlockPos pos = base.add(dx, dy, dz);
                    int gi = 8 + (dx + r) + (dz + r) * gridSx + (dy + ry) * gridSx * gridSz;
                    int value = 0xFF;
                    if (world.isBlockLoaded(pos)) {
                        int combined = world.getLightFromNeighbors(pos);
                        value = ((combined >> 4) & 0xF) | (((combined >> 20) & 0xF) << 4);
                    }
                    lightGrid.put(gi, Float.intBitsToFloat(value));
                }
            }
        }
    }

    /** 四边形的顶点坐标指纹，用于剔除完全重合的面。 */
    private static String quadKey(int[] vd) {
        float[][] v = new float[4][3];
        for (int k = 0; k < 4; k++) {
            v[k][0] = Float.intBitsToFloat(vd[k * 7]);
            v[k][1] = Float.intBitsToFloat(vd[k * 7 + 1]);
            v[k][2] = Float.intBitsToFloat(vd[k * 7 + 2]);
        }
        java.util.Arrays.sort(v, new java.util.Comparator<float[]>() {
            @Override
            public int compare(float[] a, float[] b) {
                int c = Float.compare(a[0], b[0]);
                if (c != 0) return c;
                c = Float.compare(a[1], b[1]);
                return c != 0 ? c : Float.compare(a[2], b[2]);
            }
        });
        StringBuilder sb = new StringBuilder(48);
        for (int k = 0; k < 4; k++) {
            sb.append(Math.round(v[k][0] * 1000f)).append(',')
              .append(Math.round(v[k][1] * 1000f)).append(',')
              .append(Math.round(v[k][2] * 1000f)).append(';');
        }
        return sb.toString();
    }

    private static float[] plantTriangles(BlockRendererDispatcher brd, IBlockState state) {
        float[] cached = PLANT_CACHE.get(state);
        if (cached != null) return cached;
        if (PLANT_CACHE.size() > 1024) PLANT_CACHE.clear();
        float[] result = null;
        try {
            IBakedModel model = brd.getModelForState(state);
            if (model != null && !model.isBuiltInRenderer()) {
                List<BakedQuad> quads = new ArrayList<>();
                List<BakedQuad> general = model.getQuads(state, null, 0);
                if (general != null) quads.addAll(general);
                for (EnumFacing facing : EnumFacing.values()) {
                    List<BakedQuad> side = model.getQuads(state, facing, 0);
                    if (side != null) quads.addAll(side);
                }
                ArrayList<Float> out = new ArrayList<Float>();
                boolean any = false;
                for (BakedQuad quad : quads) {
                    float[] pos = quadPositions(quad);
                    float[] uvs = quadUvs(quad);
                    if (pos == null || uvs == null) continue;
                    int cells = emitMaskedQuad(quad, pos, uvs, out, 8);
                    if (cells == 0) {
                        emitRawQuad(out, quad);
                    }
                    any = true;
                }
                if (any) {
                    result = new float[out.size()];
                    for (int i = 0; i < result.length; i++) result[i] = out.get(i);
                }
            }
        } catch (Throwable ignored) {
        }
        PLANT_CACHE.put(state, result);
        return result;
    }

    /** 某个方块状态的局部空间三角形（烘焙模型四边形）。 */
    private static float[] localTriangles(BlockRendererDispatcher brd, IBlockState state) {
        float[] cached = STATE_CACHE.get(state);
        if (cached != null) return cached;
        if (STATE_CACHE.size() > 2048) STATE_CACHE.clear();
        float[] out = null;
        try {
            IBakedModel model = brd.getModelForState(state);
            if (model != null && !model.isBuiltInRenderer()) {
                List<BakedQuad> quads = new ArrayList<>();
                List<BakedQuad> general = model.getQuads(state, null, 0);
                if (general != null) quads.addAll(general);
                for (EnumFacing facing : EnumFacing.values()) {
                    List<BakedQuad> side = model.getQuads(state, facing, 0);
                    if (side != null) quads.addAll(side);
                }
                if (!quads.isEmpty()) {
                    out = new float[quads.size() * 18];
                    int i = 0;
                    int[] order = {0, 1, 2, 0, 2, 3};
                    // 材质包的草侧面等模型会在同一平面给出两张重合的 quad。重合面在 BVH 里
                    // 让射线偏移后仍可能命中另一层，造成自遮挡暗带，这里按顶点集合去重。
                    java.util.HashSet<String> seen = new java.util.HashSet<String>();
                    for (BakedQuad quad : quads) {
                        int[] vd = quad.getVertexData();
                        if (vd == null || vd.length < 28) continue;
                        if (!seen.add(quadKey(vd))) continue;
                        for (int o : order) {
                            out[i++] = Float.intBitsToFloat(vd[o * 7]);
                            out[i++] = Float.intBitsToFloat(vd[o * 7 + 1]);
                            out[i++] = Float.intBitsToFloat(vd[o * 7 + 2]);
                        }
                    }
                    if (i == 0) out = null;
                    else if (i != out.length) out = Arrays.copyOf(out, i);
                }
            }
        } catch (Throwable ignored) {
        }
        STATE_CACHE.put(state, out);
        return out;
    }


    // ---- 手持物品：按原版第三人称手部姿态摆放的烘焙模型三角形 ----

    private static float[] ident() {
        return new float[]{1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }

    private static float[] mul(float[] a, float[] b) {
        float[] r = new float[16];
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                float v = 0.0f;
                for (int k = 0; k < 4; k++) v += a[i * 4 + k] * b[k * 4 + j];
                r[i * 4 + j] = v;
            }
        }
        return r;
    }

    private static float[] translate(float x, float y, float z) {
        float[] m = ident();
        m[3] = x; m[7] = y; m[11] = z;
        return m;
    }

    private static float[] scale(float x, float y, float z) {
        float[] m = ident();
        m[0] = x; m[5] = y; m[10] = z;
        return m;
    }

    private static float[] rotX(float deg) {
        double r = Math.toRadians(deg), c = Math.cos(r), s = Math.sin(r);
        float[] m = ident();
        m[5] = (float) c; m[6] = (float) -s; m[9] = (float) s; m[10] = (float) c;
        return m;
    }

    private static float[] rotY(float deg) {
        double r = Math.toRadians(deg), c = Math.cos(r), s = Math.sin(r);
        float[] m = ident();
        m[0] = (float) c; m[2] = (float) s; m[8] = (float) -s; m[10] = (float) c;
        return m;
    }

    private static float[] rotZ(float deg) {
        double r = Math.toRadians(deg), c = Math.cos(r), s = Math.sin(r);
        float[] m = ident();
        m[0] = (float) c; m[1] = (float) -s; m[4] = (float) s; m[5] = (float) c;
        return m;
    }

    /**
     * 复现原版第三人称手持物品姿态：实体变换（翻转 + 0.9375 玩家缩放
     * + 手部偏移）-> 手臂旋转 -> LayerHeldItem 的固定手部变换 ->
     * 模型的 ItemCameraTransforms 条目 -> 0..1 的模型中心。
     */
    private static float[] itemMatrix(EntityPlayer p, double px, double py, double pz,
                                      float yawDeg, float pt, boolean left,
                                      ItemTransformVec3f tr) {
        float[] m = ident();
        m = mul(m, translate((float) px, (float) py, (float) pz));
        m = mul(m, rotY(180.0f - yawDeg));
        m = mul(m, scale(-1.0f, -1.0f, 1.0f));
        m = mul(m, scale(0.9375f, 0.9375f, 0.9375f));
        m = mul(m, translate(0.0f, -1.501f, 0.0f));
        if (p.isSneaking()) m = mul(m, translate(0.0f, 0.2f, 0.0f));

        float age = p.ticksExisted + pt;
        float limbSwing = p.limbSwing - p.limbSwingAmount * (1.0f - pt);
        float limbAmt = p.prevLimbSwingAmount + (p.limbSwingAmount - p.prevLimbSwingAmount) * pt;
        float armX = (float) (Math.cos(limbSwing * 0.6662f + (left ? 0.0f : (float) Math.PI))
                * 2.0f * limbAmt * 0.5f);
        float idle = (float) (Math.sin(age * 0.067f) * 0.05f);
        armX += left ? -idle : idle;
        float armZBase = (float) (Math.cos(age * 0.09f) * 0.05f + 0.05f);
        float armZ = left ? -armZBase : armZBase;
        float armY = 0.0f;
        if (p.isSneaking()) armX += 0.4f;
        float swing = p.getSwingProgress(pt);
        if (swing > 0.0f) {
            float f1 = 1.0f - swing;
            f1 *= f1;
            f1 *= f1;
            f1 = 1.0f - f1;
            float f2 = (float) Math.sin(f1 * (float) Math.PI);
            float headPitch = p.rotationPitch * (float) (Math.PI / 180.0);
            float f3 = (float) Math.sin(swing * (float) Math.PI) * -(headPitch - 0.7f) * 0.75f;
            armX -= f2 * 1.2f + f3;
            armZ += (float) Math.sin(swing * (float) Math.PI) * -0.4f;
        }

        m = mul(m, translate((left ? 5.0f : -5.0f) * 0.0625f, 2.0f * 0.0625f, 0.0f));
        m = mul(m, rotZ((float) Math.toDegrees(armZ)));
        m = mul(m, rotY((float) Math.toDegrees(armY)));
        m = mul(m, rotX((float) Math.toDegrees(armX)));
        m = mul(m, rotX(-90.0f));
        m = mul(m, rotY(180.0f));
        m = mul(m, translate(left ? -1.0f / 16.0f : 1.0f / 16.0f, 0.125f, -0.625f));

        if (tr != null && tr != ItemTransformVec3f.DEFAULT) {
            m = mul(m, translate(tr.translation.x, tr.translation.y, tr.translation.z));
            m = mul(m, rotX(tr.rotation.x));
            m = mul(m, rotY(tr.rotation.y));
            m = mul(m, rotZ(tr.rotation.z));
            m = mul(m, scale(tr.scale.x, tr.scale.y, tr.scale.z));
        }
        m = mul(m, translate(-0.5f, -0.5f, -0.5f));
        return m;
    }

    private static void itemFallback(double px, double py, double pz, double legH, float yaw,
                                     double armPitchDeg, boolean shadowOnly,
                                     double itemS, boolean left) {
        double x = left ? 0.375D : -0.375D;
        if (shadowOnly) {
            limbBoxShadow(px, py, pz, x, legH * 2.0D, 0, 0, -legH * 0.5D, 0.28D,
                    itemS, itemS * 0.45D, itemS, (float) armPitchDeg, yaw);
        } else {
            limbBoxDyn(px, py, pz, x, legH * 2.0D, 0, 0, -legH * 0.5D, 0.28D,
                    itemS, itemS * 0.45D, itemS, (float) armPitchDeg, yaw);
        }
    }

    private static final Map<IBakedModel, float[]> ITEM_TRIS = new WeakHashMap<IBakedModel, float[]>();

    /** 单个手持物品模型的缓存模型空间（0..1）三角形。 */
    private static float[] itemTriangles(IBakedModel model, List<BakedQuad> quads) {
        float[] cached = ITEM_TRIS.get(model);
        if (cached != null) return cached;
        float[] built = buildItemTriangles(quads);
        ITEM_TRIS.put(model, built);
        return built;
    }

    /**
     * 平面（"generated"）物品模型每层只有一张 1x1 卡片：剑的形状存在于
     * 贴图 alpha 中，几何体里并没有。对这类模型我们细分卡片，只保留
     * 纹素不透明的格子；3D 模型（方块）原样使用。
     */
    private static float[] buildItemTriangles(List<BakedQuad> quads) {
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (BakedQuad quad : quads) {
            int[] vd = quad.getVertexData();
            if (vd == null || vd.length < 28) continue;
            for (int v = 0; v < 4; v++) {
                float x = Float.intBitsToFloat(vd[v * 7]);
                float y = Float.intBitsToFloat(vd[v * 7 + 1]);
                float z = Float.intBitsToFloat(vd[v * 7 + 2]);
                minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
            }
        }
        float thin = Math.min(maxX - minX, Math.min(maxY - minY, maxZ - minZ));
        // Generated（"builtin/generated"）物品模型由一叠薄片组成：每层一张完整的
        // 1x1 卡片，加上沿轮廓的 1 像素条带用来伪造深度。
        // 卡片几何完全是不透明的，轮廓只存在于贴图 alpha 中：
        // 因此对大卡片做掩码并丢弃条带，既保留真实外形，
        // 又让三角形数量很小。3D 模型则保留原始四边形。
        boolean flat = thin < 0.15f;
        int maskedCells = 0;
        final int maxCells = 400;
        ArrayList<Float> out = new ArrayList<Float>();
        if (flat) {
            ArrayList<Float> masked = new ArrayList<Float>();
            for (BakedQuad quad : quads) {
                if (maskedCells >= maxCells) break;
                float[] pos = quadPositions(quad);
                float[] uvs = quadUvs(quad);
                if (pos == null || uvs == null) continue;
                if (quadArea(pos) < 0.2f) continue; // 伪造深度用的条带，卡片掩码已覆盖其外形
                maskedCells += emitMaskedQuad(quad, pos, uvs, masked, 12);
            }
            if (maskedCells > 0) {
                out = masked;
            } else {
                // 取不到 sprite alpha：保留原始卡片，避免什么都不留。
                flat = false;
                for (BakedQuad quad : quads) emitRawQuad(out, quad);
            }
        } else {
            for (BakedQuad quad : quads) emitRawQuad(out, quad);
        }
        float[] arr = new float[out.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = out.get(i);
        return arr;
    }

    private static float[] quadPositions(BakedQuad quad) {
        int[] vd = quad.getVertexData();
        if (vd == null || vd.length < 28) return null;
        float[] pos = new float[12];
        for (int v = 0; v < 4; v++) {
            pos[v * 3] = Float.intBitsToFloat(vd[v * 7]);
            pos[v * 3 + 1] = Float.intBitsToFloat(vd[v * 7 + 1]);
            pos[v * 3 + 2] = Float.intBitsToFloat(vd[v * 7 + 2]);
        }
        return pos;
    }

    private static float[] quadUvs(BakedQuad quad) {
        int[] vd = quad.getVertexData();
        if (vd == null || vd.length < 28) return null;
        float[] uvs = new float[8];
        for (int v = 0; v < 4; v++) {
            uvs[v * 2] = Float.intBitsToFloat(vd[v * 7 + 4]);
            uvs[v * 2 + 1] = Float.intBitsToFloat(vd[v * 7 + 5]);
        }
        return uvs;
    }

    /** 以模型单位表示的四边形面积（完整的 0..1 卡片为 0.5）。 */
    private static float quadArea(float[] p) {
        float ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2];
        float bx = p[9] - p[0], by = p[10] - p[1], bz = p[11] - p[2];
        float cx = ay * bz - az * by;
        float cy = az * bx - ax * bz;
        float cz = ax * by - ay * bx;
        return (float) (Math.sqrt(cx * cx + cy * cy + cz * cz) * 0.5);
    }

    private static void emitRawQuad(List<Float> out, BakedQuad quad) {
        float[] pos = quadPositions(quad);
        if (pos == null) return;
        emitTriangle(out, pos, 0, 1, 2);
        emitTriangle(out, pos, 0, 2, 3);
    }

    private static void emitTriangle(List<Float> out, float[] p, int a, int b, int c) {
        out.add(p[a * 3]); out.add(p[a * 3 + 1]); out.add(p[a * 3 + 2]);
        out.add(p[b * 3]); out.add(p[b * 3 + 1]); out.add(p[b * 3 + 2]);
        out.add(p[c * 3]); out.add(p[c * 3 + 1]); out.add(p[c * 3 + 2]);
    }

    /** 每顶点两个分量的数组（四边形 UV，步长 2）的双线性插值。 */
    private static float bilerp(float[] v, int c, float s, float t) {
        float p0 = v[c], p1 = v[2 + c], p2 = v[4 + c], p3 = v[6 + c];
        return (1 - s) * (1 - t) * p0 + s * (1 - t) * p1 + s * t * p2 + (1 - s) * t * p3;
    }

    /** 每顶点三个分量的数组（位置，步长 3）中某一分量的双线性插值。 */
    private static float bilerpPos(float[] v, int c, float s, float t) {
        float p0 = v[c], p1 = v[3 + c], p2 = v[6 + c], p3 = v[9 + c];
        return (1 - s) * (1 - t) * p0 + s * (1 - t) * p1 + s * t * p2 + (1 - s) * t * p3;
    }

    /** 在交错数组中把插值得到的一个格子角点 (x, y, z) 写到 {@code at}。 */
    private static void putCorner(float[] cell, int at, float[] pos, float s, float t) {
        cell[at] = bilerpPos(pos, 0, s, t);
        cell[at + 1] = bilerpPos(pos, 1, s, t);
        cell[at + 2] = bilerpPos(pos, 2, s, t);
    }

    private static int clampIndex(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 输出平面四边形中不透明纹素的格子；返回输出的格子数量。 */
    private static int emitMaskedQuad(BakedQuad quad, float[] pos, float[] uvs,
                                      List<Float> out, int n) {
        TextureAtlasSprite sprite = quad.getSprite();
        if (sprite == null) return 0;
        int[][] frames = sprite.getFrameTextureData(0);
        if (frames == null || frames.length == 0 || frames[0] == null) return 0;
        int[] pixels = frames[0];
        int w = sprite.getIconWidth(), h = sprite.getIconHeight();
        if (w <= 0 || h <= 0 || pixels.length < w * h) return 0;
        float minU = sprite.getMinU(), maxU = sprite.getMaxU();
        float minV = sprite.getMinV(), maxV = sprite.getMaxV();
        float spanU = maxU - minU, spanV = maxV - minV;
        if (spanU <= 1e-6f || spanV <= 1e-6f) return 0;

        int cells = 0;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                float s = (i + 0.5f) / n, t = (j + 0.5f) / n;
                float u = bilerp(uvs, 0, s, t);
                float v = bilerp(uvs, 1, s, t);
                int px = clampIndex((int) ((u - minU) / spanU * w), 0, w - 1);
                int py = clampIndex((int) ((v - minV) / spanV * h), 0, h - 1);
                int argb = pixels[py * w + px];
                if (((argb >>> 24) & 0xFF) < 128) continue;
                float s0 = (float) i / n, s1 = (float) (i + 1) / n;
                float t0 = (float) j / n, t1 = (float) (j + 1) / n;
                // 四个格子角点，每角点三个 float：emitTriangle 把该格子当作
                // 交错的顶点读取，位置在 `pos` 中同样是交错排列。
                float[] cell = new float[12];
                putCorner(cell, 0, pos, s0, t0);
                putCorner(cell, 3, pos, s0, t1);
                putCorner(cell, 6, pos, s1, t1);
                putCorner(cell, 9, pos, s1, t0);
                emitTriangle(out, cell, 0, 1, 2);
                emitTriangle(out, cell, 0, 2, 3);
                cells++;
            }
        }
        return cells;
    }

    private static void itemGeometry(Minecraft mc, EntityPlayer player, ItemStack held,
                                     double px, double py, double pz, float yaw, float pt,
                                     boolean shadowOnly, double itemS, double legH,
                                     float armPitchDeg) {
        boolean left = player.getPrimaryHand() == EnumHandSide.LEFT;
        try {
            RenderItem renderer = mc.getRenderItem();
            IBakedModel model = renderer.getItemModelWithOverrides(held, mc.world, player);
            if (model == null || model.isBuiltInRenderer()) {
                itemFallback(px, py, pz, legH, yaw, armPitchDeg, shadowOnly, itemS, left);
                return;
            }
            List<BakedQuad> quads = new ArrayList<BakedQuad>();
            for (EnumFacing facing : EnumFacing.values()) quads.addAll(model.getQuads(null, facing, 0L));
            quads.addAll(model.getQuads(null, null, 0L));
            if (quads.isEmpty()) {
                itemFallback(px, py, pz, legH, yaw, armPitchDeg, shadowOnly, itemS, left);
                return;
            }
            ItemCameraTransforms.TransformType type = left
                    ? ItemCameraTransforms.TransformType.THIRD_PERSON_LEFT_HAND
                    : ItemCameraTransforms.TransformType.THIRD_PERSON_RIGHT_HAND;
            ItemTransformVec3f tr = model.getItemCameraTransforms().getTransform(type);
            float[] m = itemMatrix(player, px, py, pz, yaw, pt, left, tr);
            float[] tris = itemTriangles(model, quads);
            float ix0 = Float.MAX_VALUE, iy0 = Float.MAX_VALUE, iz0 = Float.MAX_VALUE;
            float ix1 = -Float.MAX_VALUE, iy1 = -Float.MAX_VALUE, iz1 = -Float.MAX_VALUE;
            for (int i = 0; i + 2 < tris.length; i += 3) {
                float x = tris[i], y = tris[i + 1], z = tris[i + 2];
                float wx = m[0] * x + m[1] * y + m[2] * z + m[3];
                float wy = m[4] * x + m[5] * y + m[6] * z + m[7];
                float wz = m[8] * x + m[9] * y + m[10] * z + m[11];
                if (wx < ix0) ix0 = wx; if (wy < iy0) iy0 = wy; if (wz < iz0) iz0 = wz;
                if (wx > ix1) ix1 = wx; if (wy > iy1) iy1 = wy; if (wz > iz1) iz1 = wz;
                if (shadowOnly) {
                    putShadow(wx); putShadow(wy); putShadow(wz);
                } else {
                    putDyn(wx); putDyn(wy); putDyn(wz);
                }
            }
        } catch (Throwable t) {
            itemFallback(px, py, pz, legH, yaw, armPitchDeg, shadowOnly, itemS, left);
        }
    }


    // ---- 附近的生物实体：使用真实模型部件，不用碰撞箱 ----

    private static final Map<ModelBase, Map<String, ModelRenderer>> MODEL_FIELDS =
            new WeakHashMap<ModelBase, Map<String, ModelRenderer>>();
    private static final float MODEL_SCALE = 0.0625f;

    private static Map<String, ModelRenderer> modelFields(ModelBase model) {
        Map<String, ModelRenderer> out = MODEL_FIELDS.get(model);
        if (out != null) return out;
        out = new HashMap<String, ModelRenderer>();
        for (Class<?> c = model.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (!ModelRenderer.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(model);
                    if (v instanceof ModelRenderer) out.put(f.getName(), (ModelRenderer) v);
                } catch (Throwable ignored) {
                }
            }
        }
        MODEL_FIELDS.put(model, out);
        return out;
    }

    /**
     * 原版只在动物已装备或已配置时才绘制的部件（鞍、挽具、
     * 箱子、另一物种的耳朵）。这里针对 ModelHorse 保留，使未上鞍的驴
     * 不会投出鞍和缰绳的阴影。
     */
    private static Set<ModelRenderer> hideConditionalParts(ModelBase model, EntityLivingBase e) {
        if (!model.getClass().getSimpleName().startsWith("ModelHorse")) return null;
        boolean chestHorse = e instanceof AbstractChestHorse;
        boolean hasChest = false;
        if (chestHorse) {
            try {
                hasChest = ((AbstractChestHorse) e).hasChest();
            } catch (Throwable ignored) {
            }
        }
        Set<ModelRenderer> skip = Collections.newSetFromMap(
                new IdentityHashMap<ModelRenderer, Boolean>());
        for (Map.Entry<String, ModelRenderer> entry : modelFields(model).entrySet()) {
            String name = entry.getKey().toLowerCase(java.util.Locale.ROOT);
            if (name.contains("saddle") || name.contains("rein") || name.contains("rope")
                    || name.contains("metal")) {
                skip.add(entry.getValue());
            } else if (name.contains("chest") && !hasChest) {
                skip.add(entry.getValue());
            } else if (name.contains("mule") && name.contains("ear") && !chestHorse) {
                skip.add(entry.getValue());
            } else if (name.contains("horse") && name.contains("ear") && chestHorse) {
                skip.add(entry.getValue());
            }
        }
        return skip;
    }

    private static void emitModelBox(ModelBox box, float[] m) {
        float x0 = box.posX1 * MODEL_SCALE, y0 = box.posY1 * MODEL_SCALE, z0 = box.posZ1 * MODEL_SCALE;
        float x1 = box.posX2 * MODEL_SCALE, y1 = box.posY2 * MODEL_SCALE, z1 = box.posZ2 * MODEL_SCALE;
        float[][] p = new float[8][3];
        float[][] local = {
                {x0, y0, z0}, {x1, y0, z0}, {x1, y1, z0}, {x0, y1, z0},
                {x0, y0, z1}, {x1, y0, z1}, {x1, y1, z1}, {x0, y1, z1},
        };
        for (int i = 0; i < 8; i++) {
            float x = local[i][0], y = local[i][1], z = local[i][2];
            p[i][0] = m[0] * x + m[1] * y + m[2] * z + m[3];
            p[i][1] = m[4] * x + m[5] * y + m[6] * z + m[7];
            p[i][2] = m[8] * x + m[9] * y + m[10] * z + m[11];
        }
        int[] tri = {
                0, 1, 2, 0, 2, 3, 4, 6, 5, 4, 7, 6,
                0, 4, 5, 0, 5, 1, 3, 2, 6, 3, 6, 7,
                0, 3, 7, 0, 7, 4, 1, 5, 6, 1, 6, 2,
        };
        for (int i : tri) {
            entTrack(p[i][0], p[i][1], p[i][2]);
            if (entityShadowOnly) {
                putShadow(p[i][0]);
                putShadow(p[i][1]);
                putShadow(p[i][2]);
            } else {
                putDyn(p[i][0]);
                putDyn(p[i][1]);
                putDyn(p[i][2]);
            }
        }
    }

    private static void renderModelPart(ModelRenderer part, float[] parent, Set<ModelRenderer> skip) {
        if (part == null || part.isHidden || !part.showModel) return;
        if (skip != null && skip.contains(part)) return;
        float[] m = parent;
        m = mul(m, translate(part.offsetX, part.offsetY, part.offsetZ));
        m = mul(m, translate(part.rotationPointX * MODEL_SCALE, part.rotationPointY * MODEL_SCALE,
                part.rotationPointZ * MODEL_SCALE));
        if (part.rotateAngleZ != 0.0f) m = mul(m, rotZ((float) Math.toDegrees(part.rotateAngleZ)));
        if (part.rotateAngleY != 0.0f) m = mul(m, rotY((float) Math.toDegrees(part.rotateAngleY)));
        if (part.rotateAngleX != 0.0f) m = mul(m, rotX((float) Math.toDegrees(part.rotateAngleX)));
        for (ModelBox box : part.cubeList) emitModelBox(box, m);
        if (part.childModels != null) {
            for (ModelRenderer child : part.childModels) renderModelPart(child, m, skip);
        }
    }

    /**
     * 在世界空间输出生物实体摆好姿势的模型（身体/腿/头/耳朵等）。
     * 姿势遵循 RenderLivingBase：插值后的身体/头部旋转、肢体摆动、
     * 生物动画以及实体翻转。
     * 无法可靠复现的情况（幼体、骑乘、模组渲染器/模型、预渲染缩放）
     * 退回碰撞箱。
     */
    private static boolean entityShadowOnly = false;

    private static float entMinX, entMinY, entMinZ, entMaxX, entMaxY, entMaxZ;

    private static void entTrack(float x, float y, float z) {
        if (x < entMinX) entMinX = x;
        if (y < entMinY) entMinY = y;
        if (z < entMinZ) entMinZ = z;
        if (x > entMaxX) entMaxX = x;
        if (y > entMaxY) entMaxY = y;
        if (z > entMaxZ) entMaxZ = z;
    }


    private static final Map<Class<?>, Boolean> PRERENDER_OVERRIDES = new HashMap<Class<?>, Boolean>();

    private static boolean overridesPreRender(Object renderer) {
        Class<?> key = renderer.getClass();
        Boolean cached = PRERENDER_OVERRIDES.get(key);
        if (cached != null) return cached;
        boolean found = false;
        for (Class<?> c = key; c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Method method : c.getDeclaredMethods()) {
                if (method.getName().equals("preRenderCallback")) {
                    found = true;
                    break;
                }
            }
            if (found || c == net.minecraft.client.renderer.entity.RenderLivingBase.class) break;
        }
        PRERENDER_OVERRIDES.put(key, found);
        return found;
    }

    private static void entityModelGeometry(Minecraft mc, EntityLivingBase e, float pt) {
        entityModelGeometry(mc, e, pt, 1.0f, false, false);
    }

    private static void entityModelGeometry(Minecraft mc, EntityLivingBase e, float pt,
                                            float extraScale, boolean forceModel,
                                            boolean shadowOnly) {
        try {
            Object renderer = mc.getRenderManager().getEntityRenderObject(e);
            if (!(renderer instanceof net.minecraft.client.renderer.entity.RenderLivingBase)) {
                return;
            }
            if (!forceModel && (e.isChild() || e.isRiding() || overridesPreRender(renderer))) {
                return;
            }
            ModelBase model = ((net.minecraft.client.renderer.entity.RenderLivingBase) renderer)
                    .getMainModel();
            if (model == null
                    || !model.getClass().getName().startsWith("net.minecraft.client.model.")
                    || !renderer.getClass().getName().startsWith("net.minecraft.client.renderer.entity.")) {
                return;
            }
            float bodyYaw = interpolateRotation(e.prevRenderYawOffset, e.renderYawOffset, pt);
            float headYaw = interpolateRotation(e.prevRotationYawHead, e.rotationYawHead, pt);
            float headPitch = e.prevRotationPitch + (e.rotationPitch - e.prevRotationPitch) * pt;
            float age = e.ticksExisted + pt;
            float limbAmt = e.prevLimbSwingAmount
                    + (e.limbSwingAmount - e.prevLimbSwingAmount) * pt;
            if (limbAmt > 1.0f) limbAmt = 1.0f;
            float limbSwing = e.limbSwing - e.limbSwingAmount * (1.0f - pt);
            model.swingProgress = e.getSwingProgress(pt);
            model.isRiding = false;
            model.isChild = false;
            model.setLivingAnimations(e, limbSwing, limbAmt, pt);
            model.setRotationAngles(limbSwing, limbAmt, age, headYaw - bodyYaw, headPitch,
                    MODEL_SCALE, e);

            double ex = e.lastTickPosX + (e.posX - e.lastTickPosX) * pt;
            double ey = e.lastTickPosY + (e.posY - e.lastTickPosY) * pt;
            double ez = e.lastTickPosZ + (e.posZ - e.lastTickPosZ) * pt;
            float[] m = ident();
            m = mul(m, translate((float) ex, (float) ey, (float) ez));
            m = mul(m, rotY(180.0f - bodyYaw));
            m = mul(m, scale(-extraScale, -extraScale, extraScale));
            m = mul(m, translate(0.0f, -1.501f, 0.0f));
            Set<ModelRenderer> skip = hideConditionalParts(model, e);
            entMinX = entMinY = entMinZ = Float.MAX_VALUE;
            entMaxX = entMaxY = entMaxZ = -Float.MAX_VALUE;
            entityShadowOnly = shadowOnly;
            for (ModelRenderer part : model.boxList) renderModelPart(part, m, skip);
            entityShadowOnly = false;
        } catch (Throwable t) {
            // 没有可用模型：该实体不投射阴影
        }
    }

    /** 掉落物：使用真实的物品/方块模型，按 RenderEntityItem 的方式旋转与缩放。 */
    private static void droppedItemGeometry(Minecraft mc, net.minecraft.entity.item.EntityItem item,
                                            float pt) {
        try {
            net.minecraft.item.ItemStack stack = item.getItem();
            if (stack == null || stack.isEmpty()) return;
            net.minecraft.client.renderer.RenderItem ri = mc.getRenderItem();
            IBakedModel model = ri.getItemModelWithOverrides(stack, mc.world, null);
            if (model == null || model.isBuiltInRenderer()) return;
            List<BakedQuad> quads = new ArrayList<BakedQuad>();
            for (EnumFacing facing : EnumFacing.values()) {
                quads.addAll(model.getQuads(null, facing, 0L));
            }
            quads.addAll(model.getQuads(null, null, 0L));
            if (quads.isEmpty()) return;
            float[] tris = itemTriangles(model, quads);
            if (tris == null || tris.length == 0) return;
            double ex = item.lastTickPosX + (item.posX - item.lastTickPosX) * pt;
            double ey = item.lastTickPosY + (item.posY - item.lastTickPosY) * pt;
            double ez = item.lastTickPosZ + (item.posZ - item.lastTickPosZ) * pt;
            // 精确复刻 RenderEntityItem：按 hoverStart 上下浮动、按存在时间旋转、
            // 应用模型的 GROUND 变换（其中带有真实的物品/方块缩放），
            // 以及 RenderItem 对 3D（方块）模型施加的 -0.5 居中。
            float bob = (float) (Math.sin((item.getAge() + pt) / 10.0 + item.hoverStart) * 0.1 + 0.1);
            float spin = (float) (((item.getAge() + pt) / 20.0 + item.hoverStart)
                    * (180.0 / Math.PI));
            net.minecraft.client.renderer.block.model.ItemTransformVec3f tr =
                    model.getItemCameraTransforms().getTransform(
                            net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType.GROUND);
            float[] m = ident();
            m = mul(m, translate((float) ex, (float) (ey + bob + 0.25 * tr.scale.y), (float) ez));
            m = mul(m, rotY(spin));
            m = mul(m, translate(tr.translation.x, tr.translation.y, tr.translation.z));
            if (tr.rotation.x != 0.0f) m = mul(m, rotX(tr.rotation.x));
            if (tr.rotation.y != 0.0f) m = mul(m, rotY(tr.rotation.y));
            if (tr.rotation.z != 0.0f) m = mul(m, rotZ(tr.rotation.z));
            m = mul(m, scale(tr.scale.x, tr.scale.y, tr.scale.z));
            if (model.isGui3d()) m = mul(m, translate(-0.5f, -0.5f, -0.5f));
            for (int i = 0; i + 2 < tris.length; i += 3) {
                float x = tris[i], y = tris[i + 1], z = tris[i + 2];
                putDyn(m[0] * x + m[1] * y + m[2] * z + m[3]);
                putDyn(m[4] * x + m[5] * y + m[6] * z + m[7]);
                putDyn(m[8] * x + m[9] * y + m[10] * z + m[11]);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 下落方块：在实体所在方块位置使用真实方块模型。 */
    private static void fallingBlockGeometry(Minecraft mc,
                                             net.minecraft.entity.item.EntityFallingBlock fb,
                                             float pt) {
        try {
            IBlockState state = fb.getBlock();
            if (state == null || state.getBlock() == Blocks.AIR) return;
            float[] tris = localTriangles(mc.getBlockRendererDispatcher(), state);
            if (tris == null || tris.length == 0) return;
            BlockPos pos = new BlockPos(fb.posX, fb.posY, fb.posZ);
            for (int i = 0; i + 2 < tris.length; i += 3) {
                putDyn(tris[i] + pos.getX());
                putDyn(tris[i + 1] + pos.getY());
                putDyn(tris[i + 2] + pos.getZ());
            }
        } catch (Throwable ignored) {
        }
    }

    /** 船：使用 ModelBoat，并套用 RenderBoat 的平移/旋转/缩放，不用碰撞箱。 */
    private static void boatGeometry(Minecraft mc, net.minecraft.entity.item.EntityBoat boat,
                                     float pt) {
        try {
            net.minecraft.client.model.ModelBoat model = new net.minecraft.client.model.ModelBoat();
            model.setRotationAngles(0.0f, 0.0f, boat.ticksExisted + pt, 0.0f, 0.0f,
                    MODEL_SCALE, boat);
            double ex = boat.lastTickPosX + (boat.posX - boat.lastTickPosX) * pt;
            double ey = boat.lastTickPosY + (boat.posY - boat.lastTickPosY) * pt;
            double ez = boat.lastTickPosZ + (boat.posZ - boat.lastTickPosZ) * pt;
            float yaw = interpolateRotation(boat.prevRotationYaw, boat.rotationYaw, pt);
            float[] m = ident();
            m = mul(m, translate((float) ex, (float) (ey + 0.375), (float) ez));
            m = mul(m, rotY(180.0f - yaw));
            m = mul(m, scale(-1.0f, -1.0f, 1.0f));
            for (ModelRenderer part : model.boxList) renderModelPart(part, m, null);
        } catch (Throwable ignored) {
        }
    }

    /** 矿车：使用 ModelMinecart，并套用 RenderMinecart 的平移/旋转，不用碰撞箱。 */
    private static void minecartGeometry(Minecraft mc,
                                         net.minecraft.entity.item.EntityMinecart cart, float pt) {
        try {
            net.minecraft.client.model.ModelMinecart model =
                    new net.minecraft.client.model.ModelMinecart();
            double ex = cart.lastTickPosX + (cart.posX - cart.lastTickPosX) * pt;
            double ey = cart.lastTickPosY + (cart.posY - cart.lastTickPosY) * pt;
            double ez = cart.lastTickPosZ + (cart.posZ - cart.lastTickPosZ) * pt;
            float yaw = interpolateRotation(cart.prevRotationYaw, cart.rotationYaw, pt);
            float[] m = ident();
            m = mul(m, translate((float) ex, (float) (ey + 0.375), (float) ez));
            m = mul(m, rotY(180.0f - yaw));
            m = mul(m, rotZ(-cart.rotationPitch));
            for (ModelRenderer part : model.boxList) renderModelPart(part, m, null);
        } catch (Throwable ignored) {
        }
    }

    /** 已点燃的 TNT：在实体所在方块位置使用真实 TNT 方块模型。 */
    private static void tntGeometry(Minecraft mc,
                                    net.minecraft.entity.item.EntityTNTPrimed tnt, float pt) {
        try {
            float[] tris = localTriangles(mc.getBlockRendererDispatcher(),
                    net.minecraft.init.Blocks.TNT.getDefaultState());
            if (tris == null || tris.length == 0) return;
            BlockPos pos = new BlockPos(tnt.posX, tnt.posY, tnt.posZ);
            for (int i = 0; i + 2 < tris.length; i += 3) {
                putDyn(tris[i] + pos.getX());
                putDyn(tris[i + 1] + pos.getY());
                putDyn(tris[i + 2] + pos.getZ());
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 统计静态几何中属于该方块自身的三角形，并按面分类。
     *
     * <p>相邻方块会在同一平面上给出自己的面（例如左邻的 +X 面与本方块的 -X 面共面），
     * 单看坐标分不开，因此按三角形法线的朝向过滤：只统计背向方块中心、朝外的面。
     * 完整立方体应为 total=12 且六面各 2；某一面为 0 就是该面缺失。
     */
    public static String countTrianglesInBlock(int bx, int by, int bz) {
        if (staging == null) return "no geometry";
        final double e = 1e-3;
        double x0 = bx - e, x1 = bx + 1 + e;
        double y0 = by - e, y1 = by + 1 + e;
        double z0 = bz - e, z1 = bz + 1 + e;
        double cx0 = bx + 0.5, cy0 = by + 0.5, cz0 = bz + 0.5;
        int total = 0, xmin = 0, xmax = 0, ymin = 0, ymax = 0, zmin = 0, zmax = 0;
        int foreign = 0, unclassified = 0;
        for (int i = 0; i + 8 < stagingSize; i += 9) {
            float ax = staging[i], ay = staging[i + 1], az = staging[i + 2];
            float bx2 = staging[i + 3], by2 = staging[i + 4], bz2 = staging[i + 5];
            float cx = staging[i + 6], cy = staging[i + 7], cz = staging[i + 8];
            boolean inside = ax > x0 && ax < x1 && ay > y0 && ay < y1 && az > z0 && az < z1
                    && bx2 > x0 && bx2 < x1 && by2 > y0 && by2 < y1 && bz2 > z0 && bz2 < z1
                    && cx > x0 && cx < x1 && cy > y0 && cy < y1 && cz > z0 && cz < z1;
            if (!inside) continue;
            // 三角形法线（未归一化）与重心相对方块中心的方向。
            double ux = bx2 - ax, uy = by2 - ay, uz = bz2 - az;
            double vx = cx - ax, vy = cy - ay, vz = cz - az;
            double nx = uy * vz - uz * vy;
            double ny = uz * vx - ux * vz;
            double nz = ux * vy - uy * vx;
            double gx = (ax + bx2 + cx) / 3.0 - cx0;
            double gy = (ay + by2 + cy) / 3.0 - cy0;
            double gz = (az + bz2 + cz) / 3.0 - cz0;
            double dot = nx * gx + ny * gy + nz * gz;
            if (dot < -1e-6) {
                foreign++;   // 邻居贴在这一侧的面，法线朝方块内部
                continue;
            }
            total++;
            if (Math.abs(ax - bx) < e && Math.abs(bx2 - bx) < e && Math.abs(cx - bx) < e) xmin++;
            else if (Math.abs(ax - (bx + 1)) < e && Math.abs(bx2 - (bx + 1)) < e
                    && Math.abs(cx - (bx + 1)) < e) xmax++;
            else if (Math.abs(ay - by) < e && Math.abs(by2 - by) < e && Math.abs(cy - by) < e) ymin++;
            else if (Math.abs(ay - (by + 1)) < e && Math.abs(by2 - (by + 1)) < e
                    && Math.abs(cy - (by + 1)) < e) ymax++;
            else if (Math.abs(az - bz) < e && Math.abs(bz2 - bz) < e && Math.abs(cz - bz) < e) zmin++;
            else if (Math.abs(az - (bz + 1)) < e && Math.abs(bz2 - (bz + 1)) < e
                    && Math.abs(cz - (bz + 1)) < e) zmax++;
            else unclassified++;   // 半砖、台阶、植物等不在六个面上
        }
        return "total=" + total + " xmin=" + xmin + " xmax=" + xmax
                + " ymin=" + ymin + " ymax=" + ymax + " zmin=" + zmin + " zmax=" + zmax
                + " neighborFaces=" + foreign + " unclassified=" + unclassified;
    }

    /** 光照网格（含 8 个 float 头部）；从未构建过时返回 null。 */
    public static FloatBuffer lightGrid() {
        return lightGrid;
    }

    /** 网格格数，不含头部。 */
    public static int lightGridCellCount() {
        return lightGridSize;
    }

    /** 网格自上次上传后是否变化；读取即清除标记。 */
    public static boolean takeLightGridDirty() {
        boolean d = lightGridDirty;
        lightGridDirty = false;
        return d;
    }

    /** 上传失败（旧版 .so 没有该符号）时重新标脏，下次再试。 */
    public static void markLightGridDirty() {
        lightGridDirty = true;
    }

    /** 静态方块面片集合的单调计数器；数值变化时原生侧重建其 BLAS。 */
    public static int staticRevision() {
        return staticRevision;
    }

    /** 使缓存的静态几何失效（切换世界）。 */
    public static void resetCache() {
        hasStatic = false;
        staticDirty = true;
        PLANT_CACHE.clear();
    }

    /** 方块被放置或破坏：下一帧重建静态方块几何。 */
    public static void markDirty() {
        staticDirty = true;
    }

    public static FloatBuffer build(Minecraft mc) {
        dynSize = 0;
        shadowSize = 0;
        World world = mc.world;
        EntityPlayer player = mc.player;
        if (world == null || player == null) {
            vertexCount = 0;
            return vertices;
        }
        BlockRendererDispatcher brd = mc.getBlockRendererDispatcher();
        BlockPos base = player.getPosition();
        int r = Math.max(4, Math.min(16, RtConfig.shadowRadius));
        int ry = Math.max(4, (int) (r * 0.66f));
        boolean rebuild = !RtConfig.geometryCache || staticDirty || !hasStatic
                || base.getX() != lastBaseX || base.getY() != lastBaseY || base.getZ() != lastBaseZ;
        if (rebuild) {
            staticRevision++;
            stagingSize = 0;
            transSize = 0;
            gridSx = 2 * r + 1;
            gridSy = 2 * ry + 1;
            gridSz = 2 * r + 1;
            int cells = gridSx * gridSy * gridSz;
            if (lightGrid == null || lightGrid.capacity() < cells + 8) {
                lightGrid = BufferUtils.createFloatBuffer(cells + 8);
            }
            lightGrid.clear();
            lightGrid.put(0f).put(0f).put(0f);              // origin，填完方块循环后回写
            lightGrid.put((float) gridSx).put((float) gridSy).put((float) gridSz);
            lightGrid.put(0f).put(0f);                      // valid / 保留
            for (int i = 0; i < cells; i++) lightGrid.put(0f);
            lightGridDirty = true;
            SceneLights.setPlayer(player.posX, player.posY, player.posZ);
            SceneLights.resetBlocks();
        }
        long nowMs = System.currentTimeMillis();
        if (!rebuild && nowMs - lastLightResampleMs >= 1000L) {
            // 光照会随红石灯、其他玩家放置光源、水流等变化，但几何没变。单独重采样一遍，
            // 否则门控数据会一直停在最后一次几何重建的时刻。
            resampleLights(world, base, r, ry);
            lastLightResampleMs = nowMs;
            lightGridDirty = true;
        }
        if (rebuild) for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = -ry; dy <= ry; dy++) {
                    BlockPos pos = base.add(dx, dy, dz);
                    if (!world.isBlockLoaded(pos)) {
                        // 未加载的格子写 block=15/sky=15（亮），让门控保持 1，而不是当成全黑，
                        // 否则捕获半径伸出已加载区块时边缘会出现阴影与 AO 突然消失的缝。
                        int gi0 = 8 + (dx + r) + (dz + r) * gridSx + (dy + ry) * gridSx * gridSz;
                        lightGrid.put(gi0, Float.intBitsToFloat(0xFF));
                        continue;
                    }
                    // 光照网格先于几何采样：空气格也要有值，主射线命中的面可能落在相邻空气格。
                    {
                        int combined = world.getLightFromNeighbors(pos);
                        int blockLevel = (combined >> 4) & 0xF;
                        int skyLevel = (combined >> 20) & 0xF;
                        int gi = 8 + (dx + r) + (dz + r) * gridSx + (dy + ry) * gridSx * gridSz;
                        lightGrid.put(gi, Float.intBitsToFloat(blockLevel | (skyLevel << 4)));
                    }
                    IBlockState state = world.getBlockState(pos);
                    Block block = state.getBlock();
                    if (block == Blocks.AIR) continue;
                    if (state.getLightValue() > 0) SceneLights.offerBlock(state, pos);
                    Material mat = state.getMaterial();
                    // 液体与类玻璃方块不产生实体阴影。
                    // 海晶灯属于 Material.GLASS，但必须留在场景中，让主射线
                    // 命中其表面（否则阴影会从它身上漏过去）。
                    if (mat == Material.FIRE || block == Blocks.PORTAL) {
                        // 火/传送门要么自发光要么透明：绝不作不透明遮挡体
                        continue;
                    }
                    if (mat.isLiquid()) {
                        // 水/岩浆：保留表面供主射线命中（避免阴影从流体中漏过），
                        // 但不产生阴影/AO（透明）。
                        boxTrans(pos.getX(), pos.getY(), pos.getZ(),
                                pos.getX() + 1, pos.getY() + 1, pos.getZ() + 1);
                        continue;
                    }
                    boolean translucent = (mat == Material.GLASS || mat == Material.ICE)
                            || block == Blocks.SEA_LANTERN;
                    // 火把是光源，不属于植物：无论植物阴影开关如何，
                    // 都把它排除在不透明场景之外（否则其细薄模型
                    // 会投出意料之外的火把阴影）。
                    if (block instanceof net.minecraft.block.BlockTorch) continue;
                    if (!RtConfig.plantShadows
                            && (mat == Material.PLANTS || mat == Material.VINE)) continue;

                    // TESR / 方块实体：使用真实的选中包围盒
                    boolean tesr = false;
                    try {
                        IBakedModel m = brd.getModelForState(state);
                        tesr = m == null || m.isBuiltInRenderer();
                    } catch (Throwable ignored) {
                    }
                    if (block.hasTileEntity(state) || tesr) {
                        try {
                            AxisAlignedBB bb = state.getSelectedBoundingBox(world, pos);
                            if (bb != null) {
                                if (translucent) boxTrans(bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ);
                                else box(bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ);
                            }
                        } catch (Throwable ignored) {
                        }
                        continue;
                    }
                    try {
                        IBlockState actual = state.getActualState(world, pos);
                        if (mat == Material.PLANTS || mat == Material.VINE) {
                            float[] ptris = plantTriangles(brd, actual);
                            if (ptris != null) {
                                for (int i = 0; i + 2 < ptris.length; i += 3) {
                                    put(ptris[i] + pos.getX());
                                    put(ptris[i + 1] + pos.getY());
                                    put(ptris[i + 2] + pos.getZ());
                                }
                                continue;
                            }
                        }
                        float[] tris = localTriangles(brd, actual);
                        if (tris != null) {
                            for (int i = 0; i + 2 < tris.length; i += 3) {
                                float vx = tris[i] + pos.getX();
                                float vy = tris[i + 1] + pos.getY();
                                float vz = tris[i + 2] + pos.getZ();
                                if (translucent) { putTrans(vx); putTrans(vy); putTrans(vz); }
                                else { put(vx); put(vy); put(vz); }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (rebuild) {
            lastBaseX = base.getX(); lastBaseY = base.getY(); lastBaseZ = base.getZ();
            hasStatic = true;
            staticDirty = false;
            lightGrid.put(0, (float) base.getX());
            lightGrid.put(1, (float) base.getY());
            lightGrid.put(2, (float) base.getZ());
            lightGrid.put(6, 1f);                            // valid
            lightGridSize = gridSx * gridSy * gridSz;
            lastLightResampleMs = nowMs;
            lightGridDirty = true;
        }

        // 附近实体：生物使用摆好姿势的模型部件，其余使用 AABB
        SceneLights.beginFrame();
        try {
            List<Entity> ents = world.getEntitiesWithinAABBExcludingEntity(
                    null, player.getEntityBoundingBox().grow(Math.max(8, RtConfig.shadowRadius)));
            int drawn = 0;
            for (Entity e : ents) {
                if (e == null || e == player || !e.isEntityAlive()) continue;
                if (e.isInvisible()) continue;
                if (drawn++ >= 32) break;
                if (e instanceof net.minecraft.entity.item.EntityItem) {
                    SceneLights.offerItemEntity((net.minecraft.entity.item.EntityItem) e);
                    droppedItemGeometry(mc, (net.minecraft.entity.item.EntityItem) e,
                            mc.getRenderPartialTicks());
                } else if (e instanceof net.minecraft.entity.item.EntityFallingBlock) {
                    fallingBlockGeometry(mc, (net.minecraft.entity.item.EntityFallingBlock) e,
                            mc.getRenderPartialTicks());
                } else if (e instanceof net.minecraft.entity.item.EntityBoat) {
                    boatGeometry(mc, (net.minecraft.entity.item.EntityBoat) e,
                            mc.getRenderPartialTicks());
                } else if (e instanceof net.minecraft.entity.item.EntityMinecart) {
                    minecartGeometry(mc, (net.minecraft.entity.item.EntityMinecart) e,
                            mc.getRenderPartialTicks());
                } else if (e instanceof net.minecraft.entity.item.EntityTNTPrimed) {
                    tntGeometry(mc, (net.minecraft.entity.item.EntityTNTPrimed) e,
                            mc.getRenderPartialTicks());
                } else if (e instanceof EntityLivingBase) {
                    entityModelGeometry(mc, (EntityLivingBase) e, mc.getRenderPartialTicks());
                }
                // 其他非生物实体没有烘焙模型：不投射阴影，也不用 AABB
            }
        } catch (Throwable ignored) {
        }
        // 方块实体（箱子、告示牌等）。上面的方块扫描已经为每个
        // hasTileEntity(state) 为真的方块输出了选中包围盒，因此这个循环只处理
        // 方块实体未申报包围盒的模组方块；它同样限制在同一半径内，否则
        // 世界中所有已加载的方块实体都会进入 BLAS。
        if (rebuild) try {
            for (TileEntity te : world.loadedTileEntityList) {
                if (te == null || te.isInvalid()) continue;
                BlockPos pos = te.getPos();
                if (Math.abs(pos.getX() - base.getX()) > r || Math.abs(pos.getZ() - base.getZ()) > r
                        || Math.abs(pos.getY() - base.getY()) > ry) continue;
                if (!world.isBlockLoaded(pos)) continue;
                IBlockState st = world.getBlockState(pos);
                if (st.getBlock().hasTileEntity(st)) continue;
                AxisAlignedBB bb = st.getSelectedBoundingBox(world, pos);
                if (bb != null) box(bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ);
            }
        } catch (Throwable ignored) {
        }
        // 本地玩家：第三人称与第一人称都由 entityModelGeometry 输出真实的 ModelPlayer
        // （0.9375 缩放、仅进阴影层 0x04），下面只补手持物品与手臂摆动角度。
        // 原先用盒体拼人形的实现已移除。
        {
            AxisAlignedBB bb = player.getEntityBoundingBox();
            if (bb != null) {
                float pt2 = mc.getRenderPartialTicks();
                double px = player.lastTickPosX + (player.posX - player.lastTickPosX) * pt2;
                double py = player.lastTickPosY + (player.posY - player.lastTickPosY) * pt2;
                double pz = player.lastTickPosZ + (player.posZ - player.lastTickPosZ) * pt2;
                float yaw = player.prevRenderYawOffset
                        + (player.renderYawOffset - player.prevRenderYawOffset) * pt2;
                double h = bb.maxY - bb.minY;
                double legH = h * 0.375D;
                float limbSwing = player.limbSwing - player.limbSwingAmount * (1.0f - pt2);
                float limbAmt = player.prevLimbSwingAmount
                        + (player.limbSwingAmount - player.prevLimbSwingAmount) * pt2;
                float phase = limbSwing * 0.6662F;
                float legR = (float) Math.toDegrees(Math.cos(phase) * 1.4F * limbAmt);
                float legL = (float) Math.toDegrees(Math.cos(phase + Math.PI) * 1.4F * limbAmt);
                float armR = (float) Math.toDegrees(Math.cos(phase + Math.PI) * 0.7F * limbAmt);
                float armL = (float) Math.toDegrees(Math.cos(phase) * 0.7F * limbAmt);
                // 头部几何跟随头部本身（视角偏航/俯仰），而不跟随身体。
                // renderYawOffset 是腿/手臂/躯干使用的身体朝向；
                // 当玩家侧向行走或扭动身体时，
                // 头部仍然朝向相机所看的方向。
                float headYaw = interpolateRotation(player.prevRotationYawHead,
                        player.rotationYawHead, pt2);
                float headPitch = player.prevRotationPitch
                        + (player.rotationPitch - player.prevRotationPitch) * pt2;
                double headH = h * 0.25D;
                boolean third = mc.gameSettings.thirdPersonView != 0;
                // 护甲会使对应身体部位外扩约 1 像素；手持物品是手部的一个盒体
                boolean aHead = false, aChest = false, aLegs = false, aFeet = false;
                try {
                    aHead = !player.getItemStackFromSlot(net.minecraft.inventory.EntityEquipmentSlot.HEAD).isEmpty();
                    aChest = !player.getItemStackFromSlot(net.minecraft.inventory.EntityEquipmentSlot.CHEST).isEmpty();
                    aLegs = !player.getItemStackFromSlot(net.minecraft.inventory.EntityEquipmentSlot.LEGS).isEmpty();
                    aFeet = !player.getItemStackFromSlot(net.minecraft.inventory.EntityEquipmentSlot.FEET).isEmpty();
                } catch (Throwable ignored) {
                }
                double headS = 0.5D + (aHead ? 0.12D : 0.0D);
                double torsoW = 0.5D + (aChest ? 0.12D : 0.0D);
                double torsoD = 0.25D + (aChest ? 0.06D : 0.0D);
                double armS = 0.25D + (aChest ? 0.06D : 0.0D);
                double legS = 0.25D + ((aLegs || aFeet) ? 0.06D : 0.0D);
                double itemS = 0.3D;
                boolean hasItem = false;
                try {
                    net.minecraft.item.ItemStack held = player.getHeldItemMainhand();
                    hasItem = !held.isEmpty();
                    if (hasItem && held.getItem() instanceof net.minecraft.item.ItemBlock) itemS = 0.45D;
                } catch (Throwable ignored) {
                }
                if (third && RtConfig.playerShadow != 0) {
                    // 第三人称：使用真实的 ModelPlayer 几何（与原版渲染器相同的
                    // 0.9375 缩放），使 RT 光照/阴影贴合可见模型，
                    // 不使用拟合出的盒体身体（那会让模型看起来半透明）。
                    // 写入仅阴影层（0x04）：手持光源位于这个身体内部，
                    // 若放在光照可见层（0x01），会在火把周围包出一圈 3D 玩家
                    // 轮廓。第三人称下主射线仍能看到 0x04（掩码 0x07），
                    // 因此身体继续接受 RT 着色。
                    entityModelGeometry(mc, player, pt2, 0.9375f, true, true);
                    if (hasItem) {
                        itemGeometry(mc, player, player.getHeldItemMainhand(), px, py, pz, yaw, pt2,
                                true, itemS, legH, armR);
                    }
                } else if (!third && RtConfig.playerShadow == 2) {
                    // 第一人称：真实模型写入仅阴影层（不参与主射线命中）
                    entityModelGeometry(mc, player, pt2, 0.9375f, true, true);
                    if (hasItem) {
                        itemGeometry(mc, player, player.getHeldItemMainhand(), px, py, pz, yaw, pt2,
                                true, itemS, legH, armR);
                    }
                }
            }
        }

        int floats = stagingSize;
        if (vertices == null || vertices.capacity() < floats) {
            vertices = BufferUtils.createFloatBuffer(Math.max(floats, 1 << 16));
        }
        vertices.clear();
        vertices.put(staging, 0, floats);
        vertices.flip();
        vertexCount = floats / 3;

        transVertexCount = transSize / 3;
        if (transVertices == null || transVertices.capacity() < Math.max(transSize, 3)) {
            transVertices = BufferUtils.createFloatBuffer(Math.max(transSize, 3));
        }
        transVertices.clear();
        if (transSize > 0) transVertices.put(transStaging, 0, transSize);
        transVertices.flip();

        dynVertexCount = dynSize / 3;
        if (dynVertices == null || dynVertices.capacity() < Math.max(dynSize, 3)) {
            dynVertices = BufferUtils.createFloatBuffer(Math.max(dynSize, 3));
        }
        dynVertices.clear();
        if (dynSize > 0) dynVertices.put(dynStaging, 0, dynSize);
        dynVertices.flip();

        shadowVertexCount = shadowSize / 3;
        if (shadowVertices == null || shadowVertices.capacity() < Math.max(shadowSize, 3)) {
            shadowVertices = BufferUtils.createFloatBuffer(Math.max(shadowSize, 3));
        }
        shadowVertices.clear();
        if (shadowSize > 0) shadowVertices.put(shadowStaging, 0, shadowSize);
        shadowVertices.flip();
        return vertices;
    }
}
