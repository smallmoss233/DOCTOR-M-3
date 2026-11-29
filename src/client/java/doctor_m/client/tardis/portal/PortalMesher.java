package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 扫描 prepared level 中锚点周围半径内的方块，烘焙为 PortalMesh。
 * 用 ModelBlockRenderer.tesselateBlock，光照/AO/颜色由 level 自动提供。
 * 直接以 ClientLevel 作为 BlockAndTintGetter，方块坐标传绝对坐标。
 *
 * <p>合并自原 PortalMesher + PortalVertexCollector 两个顶层文件 ——
 * Collector 是 Mesher 的专属实现细节，没有第二个调用方，顺势从
 * public 顶层类收紧为 private 嵌套类。
 *
 * <p>对外 API：仅 {@link #build(ClientLevel, BlockPos)}。
 */
public final class PortalMesher {

    private static final Logger LOGGER = LoggerFactory.getLogger(PortalMesher.class);

    /** 扫描半径（方块）。门周围 2–3 个 section ≈ 32–48 格。 */
    private static final int SCAN_RADIUS = 16;

    /**
     * 已报告过烘焙失败的方块坐标——每个坏方块终身只报一次，
     * chunk revision 反复重烘不会重复刷屏。只有真正烘焙失败的方块才进，
     * 正常存档里通常为空或个位数条目，无需清理逻辑。
     */
    private static final Set<BlockPos> REPORTED_BAKE_FAILURES = ConcurrentHashMap.newKeySet();

    private PortalMesher() {}

    public static PortalMesh build(ClientLevel level, BlockPos anchor) {
        Minecraft mc = Minecraft.getInstance();
        BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
        ModelBlockRenderer renderer = new ModelBlockRenderer(true, true, mc.getBlockColors());

        Collector collector = new Collector();
        BlockQuadOutput output = (x, y, z, quad, instance) ->
                collector.putBlockBakedQuad(x, y, z, quad, instance);

        List<PortalMesh.Quad> quads = new ArrayList<>();

        int minX = anchor.getX() - SCAN_RADIUS;
        int minY = anchor.getY() - SCAN_RADIUS;
        int minZ = anchor.getZ() - SCAN_RADIUS;
        int maxX = anchor.getX() + SCAN_RADIUS;
        int maxY = anchor.getY() + SCAN_RADIUS;
        int maxZ = anchor.getZ() + SCAN_RADIUS;

        // 先在 section 粒度上跳过全空气层：预构建维度里绝大多数空间是空的，
        // 逐方块调用 getBlockState 会把 49³ ≈ 11.7 万次查表全走一遍。
        int minSectionY = Math.max(level.getMinSectionY(), minY >> 4);
        int maxSectionY = Math.min(level.getMaxSectionY(), maxY >> 4);

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                // 未加载的区块在 ClientLevel 里是空区块，不会触发生成。
                LevelChunk chunk = level.getChunk(cx, cz);
                int x0 = Math.max(cx << 4, minX);
                int x1 = Math.min((cx << 4) + 15, maxX);
                int z0 = Math.max(cz << 4, minZ);
                int z1 = Math.min((cz << 4) + 15, maxZ);

                for (int sy = minSectionY; sy <= maxSectionY; sy++) {
                    LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(sy));
                    if (section == null || section.hasOnlyAir()) continue;

                    int yBase = sy << 4;
                    int y0 = Math.max(yBase, minY);
                    int y1 = Math.min(yBase + 15, maxY);

                    for (int y = y0; y <= y1; y++) {
                        for (int z = z0; z <= z1; z++) {
                            for (int x = x0; x <= x1; x++) {
                                cursor.set(x, y, z);
                                BlockState state = level.getBlockState(cursor);
                                if (state.isAir()) continue;
                                if (state.getRenderShape() != RenderShape.MODEL) continue;

                                // 只有真正要烘焙的方块才需要不可变坐标
                                BlockPos pos = cursor.immutable();
                                BlockStateModel model = modelSet.get(state);
                                try {
                                    renderer.tesselateBlock(output, x, y, z, level, pos, state, model, state.getSeed(pos));
                                } catch (Exception e) {
                                    // 真正的错误才打印；同一方块只报一次，避免每次重烘都刷屏
                                    if (REPORTED_BAKE_FAILURES.add(pos)) {
                                        LOGGER.error(
                                                "Portal mesh: failed to bake block {} at {}",
                                                state.getBlock(), pos, e);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        quads.addAll(collector.drainQuads());
        return new PortalMesh(quads);
    }

    // =========================================================================
    // 内部：顶点拦截器（原 PortalVertexCollector）
    // =========================================================================

    /**
     * 拦截 VertexConsumer 调用，捕获世界坐标顶点。
     *
     * <p>注意：26.3 的 VertexConsumer 可能新增抽象方法；若编译失败，
     * 按报错补全对应 setter 即可（逻辑都是记录字段）。
     * putBlockBakedQuad 走 default 实现，会依次调用 addVertex/setColor/setUv/setLight/setNormal。
     */
    private static final class Collector implements VertexConsumer {

        private final List<PortalMesh.Vertex> captured = new ArrayList<>(1024);

        private float x, y, z;
        private int color = 0xFFFFFFFF;
        private float u, v;
        private int light = 0;
        private float nx = 0, ny = 1, nz = 0;
        private boolean hasVertex = false;

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            flush();
            this.x = x; this.y = y; this.z = z;
            this.hasVertex = true;
            return this;
        }

        @Override
        public void addVertex(float x, float y, float z, int color, float u, float v,
                              int overlay, int light, float nx, float ny, float nz) {
            flush();
            captured.add(new PortalMesh.Vertex(x, y, z, color, u, v, light, nx, ny, nz));
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            this.color = (a << 24) | (r << 16) | (g << 8) | b;
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            this.color = color;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            this.u = u; this.v = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) { return this; }

        @Override
        public VertexConsumer setOverlay(int packedOverlay) { return this; }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            this.light = (u & 0xFFFF) | ((v & 0xFFFF) << 16);
            return this;
        }

        @Override
        public VertexConsumer setUv3(float u, float v) { return this; }

        @Override
        public VertexConsumer setLight(int packedLight) {
            this.light = packedLight;
            return this;
        }

        @Override
        public VertexConsumer setNormal(float nx, float ny, float nz) {
            this.nx = nx; this.ny = ny; this.nz = nz;
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) { return this; }

        private void flush() {
            if (hasVertex) {
                captured.add(new PortalMesh.Vertex(x, y, z, color, u, v, light, nx, ny, nz));
                hasVertex = false;
                color = 0xFFFFFFFF;
                u = 0; v = 0;
                light = 0;
                nx = 0; ny = 1; nz = 0;
            }
        }

        /** 取走已捕获顶点并清空，每 4 个一组视为一个 quad。 */
        List<PortalMesh.Quad> drainQuads() {
            flush();
            List<PortalMesh.Quad> quads = new ArrayList<>(captured.size() / 4);
            for (int i = 0; i + 3 < captured.size(); i += 4) {
                quads.add(new PortalMesh.Quad(
                        captured.get(i), captured.get(i + 1),
                        captured.get(i + 2), captured.get(i + 3)));
            }
            captured.clear();
            return quads;
        }
    }
}