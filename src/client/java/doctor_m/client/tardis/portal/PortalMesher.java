package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.model.Model;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Quaternionf;
import org.jspecify.annotations.Nullable;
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
 * <p>除方块模型外，还烘焙半径内所有 BlockEntity 的 BER 输出（箱子/告示牌/床/钟/
 * 头颅/潜影盒/附魔台书本等）——通过 {@link PortalBeCollector} 翻译 26.3 的
 * SubmitNodeCollector 提交接口：submitModel → setupAnim + renderToBuffer 直捕顶点，
 * submitCustomGeometry → 直接喂给顶点拦截器。BER 内容进 berQuads（NEW_ENTITY /
 * entity atlas），方块内容进 blockQuads（BLOCK / block atlas），两组分开。
 *
 * <p>注意：BER 烘焙是<b>快照</b>——告示牌文字变化、箱子开合要等下次 mesh 重烘
 * 才反映；submitText / submitBlockModel / submitItem 当前 no-op，告示牌无字、
 * 旗帜与物品展示框内容缺失，属已知取舍。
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
     * 已报告过烘焙失败的坐标——每个坏方块/坏 BE 终身只报一次，
     * chunk revision 反复重烘不会重复刷屏。只有真正烘焙失败的才进，
     * 正常存档里通常为空或个位数条目，无需清理逻辑。
     */
    private static final Set<BlockPos> REPORTED_BAKE_FAILURES = ConcurrentHashMap.newKeySet();

    /**
     * BER 提交翻译器。烘焙在主线程执行（renderOffscreenPass 内），
     * 单例 + begin() 换靶是安全的。
     */
    private static final PortalBeCollector BE_COLLECTOR = new PortalBeCollector();

    private PortalMesher() {}

    public static PortalMesh build(ClientLevel level, BlockPos anchor) {
        Minecraft mc = Minecraft.getInstance();
        BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
        ModelBlockRenderer renderer = new ModelBlockRenderer(true, true, mc.getBlockColors());

        Collector collector = new Collector();
        BlockQuadOutput output = (x, y, z, quad, instance) ->
                collector.putBlockBakedQuad(x, y, z, quad, instance);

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

        List<PortalMesh.Quad> blockQuads = collector.drainBlockQuads();

        // BER 内容：方块模型之后再烘，Collector 切到 ber 模式捕获
        bakeBlockEntities(level, anchor, collector);
        List<PortalMesh.Quad> berQuads = collector.drainBerQuads();

        return new PortalMesh(blockQuads, berQuads);
    }

    // =========================================================================
    // 内部：BER 烘焙
    // =========================================================================

    /**
     * 遍历半径内区块的 BlockEntity，逐个提取 RenderState 并把 BER 的
     * submit 输出翻译成顶点捕获。绕开 dispatcher 的距离剔除——
     * 直接 createRenderState + extractRenderState，cameraPos 传锚点中心
     * （BE 全在锚点 16 格内，距离相关的提取逻辑以此为准）。
     */
    private static void bakeBlockEntities(ClientLevel level, BlockPos anchor, Collector collector) {
        Minecraft mc = Minecraft.getInstance();
        BlockEntityRenderDispatcher dispatcher = mc.getBlockEntityRenderDispatcher();
        CameraRenderState camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;

        int minX = anchor.getX() - SCAN_RADIUS;
        int minY = anchor.getY() - SCAN_RADIUS;
        int minZ = anchor.getZ() - SCAN_RADIUS;
        int maxX = anchor.getX() + SCAN_RADIUS;
        int maxY = anchor.getY() + SCAN_RADIUS;
        int maxZ = anchor.getZ() + SCAN_RADIUS;

        Vec3 extractCameraPos = new Vec3(
                anchor.getX() + 0.5, anchor.getY() + 0.5, anchor.getZ() + 0.5);

        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                LevelChunk chunk = level.getChunk(cx, cz);
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    BlockPos pos = be.getBlockPos();
                    if (pos.getX() < minX || pos.getX() > maxX
                            || pos.getY() < minY || pos.getY() > maxY
                            || pos.getZ() < minZ || pos.getZ() > maxZ) {
                        continue;
                    }
                    bakeOneBlockEntity(dispatcher, be, extractCameraPos, camera, collector);
                }
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void bakeOneBlockEntity(BlockEntityRenderDispatcher dispatcher, BlockEntity be,
                                           Vec3 extractCameraPos, CameraRenderState camera,
                                           Collector collector) {
        // raw 类型绕开 26.3 泛型签名的两段式 <T, S>——烘焙逻辑只关心行为
        BlockEntityRenderer renderer = dispatcher.getRenderer(be);
        if (renderer == null) return;

        try {
            BlockEntityRenderState state = (BlockEntityRenderState) renderer.createRenderState();
            // 26.3 签名：(be, state, tickProgress, cameraPos, @Nullable CrumblingOverlay)
            renderer.extractRenderState(be, state, 0f, extractCameraPos, null);

            collector.markBerMode();
            BE_COLLECTOR.begin(collector);

            // 根变换 = 平移到方块原点（绝对世界坐标）；BER 内部的 push/scale/rotate
            // 叠加在其上，最终顶点与 vanilla 渲染结果一致，只是不做相机减法。
            PoseStack pose = new PoseStack();
            pose.translate(be.getBlockPos().getX(), be.getBlockPos().getY(), be.getBlockPos().getZ());
            renderer.submit(state, pose, BE_COLLECTOR, camera);

            collector.markBlockMode();
        } catch (Exception e) {
            // 真正的错误才打印；同一 BE 只报一次
            if (REPORTED_BAKE_FAILURES.add(be.getBlockPos())) {
                LOGGER.error(
                        "Portal mesh: failed to bake block entity {} at {}",
                        be.getType(), be.getBlockPos(), e);
            }
        }
    }

    // =========================================================================
    // 内部：BER 提交翻译器（SubmitNodeCollector → 顶点直捕）
    // =========================================================================

    /**
     * 26.3 的 BER 通过 SubmitNodeCollector 提交渲染内容，由引擎后续按
     * RenderType 分发。本类截获提交并直接翻译成顶点捕获：
     *
     * <ul>
     * <li>{@code submitModel} —— 调 setupAnim 后 renderToBuffer 直捕（绝大多数
     * vanilla/mod BER 走这里：箱子、床、钟、头颅、潜影盒、附魔台书本…）；</li>
     * <li>{@code submitCustomGeometry} —— 把拦截器作为 VertexConsumer 直接交给
     * 回调（信标光柱、末影门、刷怪笼内粒子框等自定义几何）；</li>
     * <li>其余（阴影/名牌/火焰/拴绳/裂纹/物品/gizmo/粒子组）对静态烘焙无意义，no-op。</li>
     * </ul>
     *
     * <p>已知取舍：submitText no-op → 告示牌只有木牌没字；
     * submitBlockModel no-op → 旗帜（block-model 渲染）缺失；
     * submitItem no-op → 物品展示框内容缺失。均为后续增量项。
     *
     * <p>若编译报"未实现抽象方法"，多半来自 Fabric 的两个父接口
     * （FabricOrderedSubmitNodeCollector）——按报错补 no-op 即可。
     */
    private static final class PortalBeCollector implements SubmitNodeCollector {

        private Collector target;

        void begin(Collector target) {
            this.target = target;
        }

        @Override
        public OrderedSubmitNodeCollector order(int order) {
            return this; // 烘焙不区分绘制顺序，恒定自身
        }

        @Override
        public <S> void submitModel(Model<? super S> model, S state, PoseStack poseStack,
                                    RenderType renderType, int lightCoords, int overlayCoords,
                                    int tintedColor, @Nullable UvMapping uvMapping, int outlineColor) {
            if (target == null) return;
            try {
                model.setupAnim(state);
                int color = tintedColor == -1 ? 0xFFFFFFFF : tintedColor;

                VertexConsumer sink = uvMapping == null ? target : uvMapping.wrap(target);
                model.renderToBuffer(poseStack, sink, lightCoords, overlayCoords, color);
            } catch (Exception ignored) {
            }
        }


        @Override
        public void submitCustomGeometry(PoseStack poseStack, RenderType renderType,
                                         SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer) {
            if (target == null) return;
            try {
                // 回调拿到 Pose 与拦截器；impl 内部用 addVertex(pose, x, y, z) 施加变换
                customGeometryRenderer.render(poseStack.last(), target);
            } catch (Exception ignored) {
            }
        }

        // ===== 以下对静态烘焙无意义，全部 no-op =====

        @Override
        public void submitShadow(PoseStack poseStack, float radius,
                                 List<EntityRenderState.ShadowPiece> pieces) { }

        @Override
        public void submitNameTag(PoseStack poseStack, @Nullable Vec3 nameTagAttachment, int offset,
                                  Component name, boolean seeThrough, int lightCoords,
                                  CameraRenderState camera) { }

        @Override
        public void submitText(PoseStack poseStack, float x, float y, FormattedCharSequence string,
                               boolean dropShadow, Font.DisplayMode displayMode, int lightCoords,
                               int color, int backgroundColor, int outlineColor) { }

        @Override
        public void submitTextBackground(PoseStack poseStack, float x0, float y0, float x1, float y1,
                                         int color, Font.DisplayMode displayMode, int lightCoords) { }

        @Override
        public void submitFlame(PoseStack poseStack, EntityRenderState renderState, Quaternionf rotation) { }

        @Override
        public void submitLeash(PoseStack poseStack, EntityRenderState.LeashState leashState) { }

        @Override
        public <S> void submitCrumblingOverlay(Model<? super S> model, S state, PoseStack poseStack,
                                               RenderType renderType, int lightCoords, int overlayCoords,
                                               int tintedColor,
                                               ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) { }

        @Override
        public void submitMovingBlock(PoseStack poseStack, MovingBlockRenderState movingBlockRenderState,
                                      int outlineColor) { }

        @Override
        public void submitBlockModel(PoseStack poseStack, RenderType renderType,
                                     List<BlockStateModelPart> parts, int[] tintLayers,
                                     int lightCoords, int overlayCoords, int outlineColor) { }

        @Override
        public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts,
                                             int progress, boolean isBlockTranslucent) { }

        @Override
        public void submitShapeOutline(PoseStack poseStack, VoxelShape shape, RenderType renderType,
                                       int color, float width, boolean afterTerrain) { }

        @Override
        public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords,
                               int overlayCoords, int outlineColor, int[] tintLayers,
                               ItemQuads quads, ItemStackRenderState.FoilType foilType) { }

        @Override
        public void submitQuadParticleGroup(
                net.minecraft.client.renderer.state.level.QuadParticleRenderState particles) { }

        @Override
        public void submitGizmoPrimitives(DrawableGizmoPrimitives.Group group,
                                          CameraRenderState camera, boolean onTop) { }
    }

    // =========================================================================
    // 内部：顶点拦截器（原 PortalVertexCollector）
    // =========================================================================

    /**
     * 拦截 VertexConsumer 调用，捕获世界坐标顶点。
     *
     * <p>双模式捕获：block 模式（方块模型，putBlockBakedQuad 热路径）进
     * blockCaptured；ber 模式（BER 的 renderToBuffer / CustomGeometry）进
     * berCaptured。两组纹理集不同，PortalViewManager 渲染时必须分 VBO 分管线。
     *
     * <p>注意：26.3 的 VertexConsumer 可能新增抽象方法；若编译失败，
     * 按报错补全对应 setter 即可（逻辑都是记录字段）。
     * putBlockBakedQuad 走 default 实现，会依次调用 addVertex/setColor/setUv/setLight/setNormal。
     */
    private static final class Collector implements VertexConsumer {

        private final List<PortalMesh.Vertex> blockCaptured = new ArrayList<>(1024);
        private final List<PortalMesh.Vertex> berCaptured = new ArrayList<>(256);
        private List<PortalMesh.Vertex> active = blockCaptured;

        private float x, y, z;
        private int color = 0xFFFFFFFF;
        private float u, v;
        private int light = 0;
        private int overlay = 0;
        private float nx = 0, ny = 1, nz = 0;
        private boolean hasVertex = false;

        /** 切到 BER 捕获模式（先 flush 保证分组边界干净）。 */
        void markBerMode() {
            flush();
            active = berCaptured;
        }

        /** 切回方块捕获模式。 */
        void markBlockMode() {
            flush();
            active = blockCaptured;
        }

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
            active.add(new PortalMesh.Vertex(x, y, z, color, u, v, light, overlay, nx, ny, nz));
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
        public VertexConsumer setOverlay(int packedOverlay) {
            this.overlay = packedOverlay;
            return this;
        }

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
                active.add(new PortalMesh.Vertex(x, y, z, color, u, v, light, overlay, nx, ny, nz));
                hasVertex = false;
                color = 0xFFFFFFFF;
                u = 0; v = 0;
                light = 0;
                overlay = 0;
                nx = 0; ny = 1; nz = 0;
            }
        }

        /** 取走方块捕获顶点并清空，每 4 个一组视为一个 quad。 */
        List<PortalMesh.Quad> drainBlockQuads() {
            flush();
            return groupAndClear(blockCaptured);
        }

        /** 取走 BER 捕获顶点并清空，每 4 个一组视为一个 quad。 */
        List<PortalMesh.Quad> drainBerQuads() {
            flush();
            return groupAndClear(berCaptured);
        }

        private static List<PortalMesh.Quad> groupAndClear(List<PortalMesh.Vertex> verts) {
            List<PortalMesh.Quad> quads = new ArrayList<>(verts.size() / 4);
            for (int i = 0; i + 3 < verts.size(); i += 4) {
                quads.add(new PortalMesh.Quad(
                        verts.get(i), verts.get(i + 1),
                        verts.get(i + 2), verts.get(i + 3)));
            }
            verts.clear();
            return quads;
        }
    }
}