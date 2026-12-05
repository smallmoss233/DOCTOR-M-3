package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.model.Model;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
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
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 扫描 prepared level 中锚点周围半径内的方块与方块实体，烘焙为 PortalMesh。
 * 方块用 ModelBlockRenderer.tesselateBlock，光照/AO/颜色由 level 自动提供；
 * 直接以 ClientLevel 作为 BlockAndTintGetter，坐标传绝对坐标。
 *
 * <p>除方块模型外，还烘焙半径内所有 BlockEntity 的 BER 输出（箱子/告示牌/床/钟/
 * 头颅/潜影盒、基岩模型类自定义 BER 等）——均通过 {@link PortalBeCollector}
 * 翻译 26.3 的 SubmitNodeCollector 提交接口：submitModel → setupAnim +
 * renderToBuffer 直捕顶点（含 uvMapping 重映射包装），submitCustomGeometry →
 * 直接喂给顶点拦截器，submitItem / submitBlockModel → 逐 BakedQuad 经
 * putBakedQuad 捕获。所有输出按<b>提交时的 RenderType 实例</b>分组捕获
 * （{@code typeQuads}）：entity 系 RT 归各自纹理 sheet 组，cutoutMovingBlock /
 * translucentMovingBlock 等 block-atlas RT 归 block 管线组——PortalViewManager
 * 渲染时按组绑定 RT 自己的管线与 prepare() 纹理集，管线·图集·顶点格式与
 * vanilla 完全一致；不透明地形方块进 blockQuads（BLOCK / block atlas /
 * CUTOUT_BLOCK）。
 *
 * <p><b>半透明分桶（玻璃/冰家族）</b>：分流发生在 <b>state 级</b>而非 quad 级——
 * 26.3 的 quad 材质信息不携带方块侧 RT（MaterialInfo 只有 itemRenderType，
 * blockRenderType 不存在），RT 是渲染层的属性而非 quad 的属性。玻璃/冰全是
 * 单层模型，state 级判定等价且更快：{@link #isTranslucentState} 命中的 state
 * 整体括进 translucent 分组（markGroupMode/markBlockMode 包夹 tesselateBlock），
 * 其 quad 不进 blockQuads（CUTOUT 管线会把它二值化成实心），进
 * {@code typeQuads[PortalMesh.translucentType()]}，桶内按质心到锚点距离<b>降序</b>
 * 预排（远→近，v1 静态排序）。PortalViewManager 的 translucent pass 在不透明
 * 之后、活体层之前消费该桶。水不在内（流体无模型 quad，走 v2 流体烘焙器）。
 *
 * <p><b>实体不再由本类烘焙（影世界改造）</b>：实体渲染移交
 * {@link PortalEntityRenderer}，在离屏 pass 内每帧动态提取 + 烘焙。静态网格
 * 烘焙实体会把姿势定格在烘焙时刻，与影世界 tick 后的真实动画漂移，造成
 * "画面里的实体不动/抽搐"，故整体移出静态通道。
 *
 * <p>注意：烘焙是<b>快照</b>——告示牌文字变化、箱子开合、控制台动画相位
 * 都要等下次 mesh 重烘才反映；submitBlockModel 已实现（旗帜/染色经
 * tintLayers 进顶点），submitText 仍 no-op——告示牌无字，属已知取舍
 * （字体捕获基建待建，下一站）；submitItem 已实现但缺附魔光泽（留 v1.3）。
 *
 * <p>对外 API：仅 {@link #build(ClientLevel, BlockPos)}（其余成员开放到包内
 * 供 PortalEntityRenderer 复用扫描半径 / 提交翻译器 / 顶点拦截器）。
 */
public final class PortalMesher {

    private static final Logger LOGGER = LoggerFactory.getLogger(PortalMesher.class);

    /** 扫描半径（方块）。门周围 2–3 个 section ≈ 32–48 格。包内共享（活体层 AABB 过滤用）。 */
    static final int SCAN_RADIUS = 16;

    /**
     * 已报告过烘焙失败的坐标——每个坏方块/坏 BE 终身只报一次，chunk revision
     * 反复重烘不会重复刷屏。正常存档里通常为空或个位数条目，无需清理逻辑。
     */
    private static final Set<BlockPos> REPORTED_BAKE_FAILURES = ConcurrentHashMap.newKeySet();

    /**
     * BER 提交翻译器。烘焙在主线程执行（renderOffscreenPass 内），
     * 单例 + begin() 换靶是安全的。包内共享（PortalEntityRenderer 活体层复用）。
     */
    static final PortalBeCollector BE_COLLECTOR = new PortalBeCollector();

    private PortalMesher() {}

    public static PortalMesh build(ClientLevel level, BlockPos anchor) {
        Minecraft mc = Minecraft.getInstance();
        BlockStateModelSet modelSet = mc.getModelManager().getBlockStateModelSet();
        ModelBlockRenderer renderer = new ModelBlockRenderer(true, true, mc.getBlockColors());
        Collector collector = new Collector();
        // ===== 本轮改动：output lambda 回到单行 =====
        // 分流不在 quad 级（26.3 的 quad 材质信息没有方块侧 RT），在循环里
        // 按 state 家族包夹——见下方 tesselateBlock 调用点。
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
                                // ===== 本轮改动：半透明 state 整体括进 translucent 分组 =====
                                boolean translucentState = isTranslucentState(state);
                                if (translucentState) {
                                    collector.markGroupMode(PortalMesh.translucentType());
                                }
                                try {
                                    renderer.tesselateBlock(output, x, y, z, level, pos, state, model, state.getSeed(pos));
                                } catch (Exception e) {
                                    // 真正的错误才打印；同一方块只报一次，避免每次重烘都刷屏
                                    if (REPORTED_BAKE_FAILURES.add(pos)) {
                                        LOGGER.error(
                                                "Portal mesh: failed to bake block {} at {}", state.getBlock(), pos, e);
                                    }
                                } finally {
                                    if (translucentState) collector.markBlockMode();
                                }
                            }
                        }
                    }
                }
            }
        }

        List<PortalMesh.Quad> blockQuads = collector.drainBlockQuads();
        bakeBlockEntities(level, anchor, collector);

        Map<RenderType, List<PortalMesh.Quad>> typeQuads = collector.drainTypeQuads();
        List<PortalMesh.Quad> translucent = typeQuads.get(PortalMesh.translucentType());
        if (translucent != null) {
            Vec3 anchorCenter = Vec3.atCenterOf(anchor);
            translucent.sort(Comparator.comparingDouble(
                    q -> -quadCentroid(q).distanceToSqr(anchorCenter)));
        }
        return new PortalMesh(blockQuads, typeQuads);
    }

    /**
     * v1 语义路由：state 是否属于半透明家族。HalfTransparentBlock 是 vanilla
     * 玻璃/染色玻璃/遮光玻璃/冰/浮冰的公共基类（1.13 起稳定）；史莱姆块单列。
     * packed ice 纹理不透明、误入桶也只是最后画，视觉无差。
     * 升级路径：若 26.3 有可靠的 per-state render layer 查询，替换本判定
     * 即可覆盖 modded 半透明块（v1 已知边界）。
     */
    private static boolean isTranslucentState(BlockState state) {
        return state.getBlock() instanceof HalfTransparentBlock
                || state.getBlock() instanceof SlimeBlock;
    }

    /** quad 质心（世界坐标）——半透明桶的排序键。 */
    private static Vec3 quadCentroid(PortalMesh.Quad q) {
        return new Vec3(
                (q.a().x() + q.b().x() + q.c().x() + q.d().x()) * 0.25,
                (q.a().y() + q.b().y() + q.c().y() + q.d().y()) * 0.25,
                (q.a().z() + q.b().z() + q.c().z() + q.d().z()) * 0.25);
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
    private static void bakeOneBlockEntity(BlockEntityRenderDispatcher dispatcher, BlockEntity be, Vec3 extractCameraPos, CameraRenderState camera, Collector collector) {
        // raw 类型绕开 26.3 泛型签名的两段式 <T, S>——烘焙逻辑只关心行为
        BlockEntityRenderer renderer = dispatcher.getRenderer(be);
        if (renderer == null) return;
        try {
            BlockEntityRenderState state = (BlockEntityRenderState) renderer.createRenderState();
            // 26.3 签名：
            // (be, state, tickProgress, cameraPos, @Nullable CrumblingOverlay)
            renderer.extractRenderState(be, state, 0f, extractCameraPos, null);
            BE_COLLECTOR.begin(collector);
            // 根变换 = 平移到方块原点（绝对世界坐标）；BER 内部的 push/scale/rotate
            // 叠加在其上，最终顶点与 vanilla 渲染结果一致，只是不做相机减法。
            // 分组目标由 PortalBeCollector 在每次 submit 时按 RenderType 标记。
            PoseStack pose = new PoseStack();
            pose.translate(be.getBlockPos().getX(), be.getBlockPos().getY(), be.getBlockPos().getZ());
            renderer.submit(state, pose, BE_COLLECTOR, camera);
            // flush 最后一个分组，保证 BE 边界处 quad 划分干净
            collector.markBlockMode();
        } catch (Exception e) {
            // 真正的错误才打印；同一 BE 只报一次
            if (REPORTED_BAKE_FAILURES.add(be.getBlockPos())) {
                LOGGER.error(
                        "Portal mesh: failed to bake block entity {} at {}", be.getType(), be.getBlockPos(), e);
            }
        }
    }

    // =========================================================================
    // 内部：提交翻译器（SubmitNodeCollector → 顶点直捕）
    // =========================================================================

    /**
     * 26.3 的 BER/实体渲染通过 SubmitNodeCollector 提交渲染内容，由引擎后续
     * 按 RenderType 分发。本类截获提交并直接翻译成顶点捕获：
     *
     * <ul>
     * <li>{@code submitModel} —— 调 setupAnim 后 renderToBuffer 直捕（绝大多数
     * vanilla/mod BER 与模型类实体走这里：箱子、床、钟、头颅、潜影盒、
     * 坐垫、盔甲架…）；按 renderType 分组捕获——entity RT 归各自 sheet 组，
     * cutoutMovingBlock 等 block-atlas RT 归 block 管线组（基岩模型类 BER 的
     * UV 本就是最终 atlas 坐标，回到 block 组即纹理正确）；</li>
     * <li>{@code submitCustomGeometry} —— 把拦截器作为 VertexConsumer 直接交给
     * 回调，同样按 renderType 分组（信标光柱、mosslib 基岩模型等）；</li>
     * <li>{@code submitItem} —— 逐 BakedQuad 经 putBakedQuad 捕获（掉落物、
     * 物品展示框内容、盔甲架装备），按 quad.materialInfo().itemRenderType()
     * 自路由分组；附魔光泽暂不做；</li>
     * <li>{@code submitBlockModel} —— 逐 BakedQuad 经 putBakedQuad 捕获（旗帜等
     * block-model 渲染）；RT 用调用方传入的、tint 按 tintIndex 索引，
     * 见方法注释；</li>
     * <li>其余（阴影/名牌/文字/火焰/拴绳/裂纹/gizmo/粒子组）对烘焙无意义，no-op。</li>
     * </ul>
     *
     * <p>两个使用者：PortalMesher（静态 BER，重烘触发）与 PortalEntityRenderer
     * （活体实体，每帧）。烘焙/捕获均发生在主线程，单例 + begin() 换靶安全。
     *
     * <p>已知取舍：submitText no-op → 告示牌只有木牌没字（字体捕获基建
     * 待建，下一站）；submitBlockModel 已实现（旗帜/染色，镜像 submitItem
     * 的 tint 处理）。
     *
     * <p>若编译报"未实现抽象方法"，多半来自 Fabric 的两个父接口
     * （FabricOrderedSubmitNodeCollector）——按报错补 no-op 即可。
     */
    static final class PortalBeCollector implements SubmitNodeCollector {

        private Collector target;

        void begin(Collector target) {
            this.target = target;
        }

        @Override
        public OrderedSubmitNodeCollector order(int order) {
            return this; // 烘焙不区分绘制顺序，恒定自身
        }

        @Override
        public <S> void submitModel(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType, int lightCoords, int overlayCoords, int tintedColor, @Nullable UvMapping uvMapping, int outlineColor) {
            if (target == null) return;
            try {
                model.setupAnim(state);
                int color = tintedColor == -1 ? 0xFFFFFFFF : tintedColor;
                // 按 RT 分组：entity RT → 各自 sheet 组；cutoutMovingBlock → block 管线组
                target.markGroupMode(renderType);
                // uvMapping：BER 模型 UV 是模型局部坐标（0..1 相对单张 sprite），
                // 引擎渲染时经它重映射到 atlas 内 sprite 位置（旧版 Material.buffer()
                // 包装器的继任者）。wrap 返回 SpriteCoordinateExpander：
                // setUv 经 getU/getV 重映射后转发给 target。
                VertexConsumer sink = uvMapping == null ? target : uvMapping.wrap(target);
                model.renderToBuffer(poseStack, sink, lightCoords, overlayCoords, color);
            } catch (Exception e) {
                // 吞掉异常前丢弃挂起中的半个顶点，否则它会随下次 markGroupMode/
                // markBlockMode 落进错误的分组，造成 4 顶点一组的划分错位
                target.abortPending();
            }
        }

        @Override
        public void submitCustomGeometry(PoseStack poseStack, RenderType renderType, SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer) {
            if (target == null) return;
            try {
                // 回调拿到 Pose 与拦截器；impl 内部用 addVertex(pose, x, y, z) 施加变换
                target.markGroupMode(renderType);
                customGeometryRenderer.render(poseStack.last(), target);
            } catch (Exception e) {
                target.abortPending();
            }
        }

        @Override
        public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords, int overlayCoords, int outlineColor, int[] tintLayers, ItemQuads quads, ItemStackRenderState.FoilType foilType) {
            if (target == null || quads.all().isEmpty()) return;
            PoseStack.Pose pose = poseStack.last();
            try {
                // 附魔光泽（foilType）暂不做：需 putBakedQuadWithGlint + glint RT 组，留 v1.3
                for (BakedQuad quad : quads.all()) {
                    var mat = quad.materialInfo();
                    RenderType rt = mat.itemRenderType();
                    if (rt == null) continue;
                    // 一个 ItemQuads 组可能混 solid/translucent 两类 RT，按 quad 自路由
                    target.markGroupMode(rt);
                    // QuadInstance 默认 color=-1（白）、overlay=NO_OVERLAY，补 light/tint 即可
                    QuadInstance instance = new QuadInstance();
                    instance.setLightCoords(lightCoords);
                    instance.setOverlayCoords(overlayCoords);
                    // tint：tintIndex 索引 tintLayers；-1 / 越界 / -1 颜色 = 不染色
                    int tintIndex = mat.tintIndex();
                    if (tintLayers != null && tintIndex >= 0 && tintIndex < tintLayers.length) {
                        int tint = tintLayers[tintIndex];
                        if (tint != -1) {
                            instance.multiplyColor(tint);
                        }
                    }
                    // putBakedQuad：Pose 变换 position/normal，UVPair.unpackU/V 解包 UV，
                    // 自动应用 mat.lightEmission 到 packed light
                    target.putBakedQuad(pose, quad, instance);
                }
            } catch (Exception e) {
                target.abortPending();
            }
        }

        @Override
        public void submitBlockModel(PoseStack poseStack, RenderType renderType, List<BlockStateModelPart> parts, int[] tintLayers, int lightCoords, int overlayCoords, int outlineColor) {
            if (target == null) return;
            PoseStack.Pose pose = poseStack.last();
            try {
                target.markGroupMode(renderType);
                for (BlockStateModelPart part : parts) {
                    // ===== 本轮改动：26.3 试纸（唯一剩下的红点）=====
                    for (BakedQuad quad : part.getQuads(null)) {
                        QuadInstance instance = new QuadInstance();
                        instance.setLightCoords(lightCoords);
                        instance.setOverlayCoords(overlayCoords);
                        int tintIndex = quad.materialInfo().tintIndex();
                        if (tintLayers != null && tintIndex >= 0 && tintIndex < tintLayers.length) {
                            int tint = tintLayers[tintIndex];
                            if (tint != -1) {
                                instance.multiplyColor(tint);
                            }
                        }
                        target.putBakedQuad(pose, quad, instance);
                    }
                }
            } catch (Exception e) {
                target.abortPending();
            }
        }

        // ===== 以下对静态烘焙无意义，全部 no-op =====

        @Override
        public void submitShadow(PoseStack poseStack, float radius, List<EntityRenderState.ShadowPiece> pieces) {
        }

        @Override
        public void submitNameTag(PoseStack poseStack, @Nullable Vec3 nameTagAttachment, int offset, Component name, boolean seeThrough, int lightCoords, CameraRenderState camera) {
        }

        @Override
        public void submitText(PoseStack poseStack, float x, float y, FormattedCharSequence string, boolean dropShadow, Font.DisplayMode displayMode, int lightCoords, int color, int backgroundColor, int outlineColor) {
        }

        @Override
        public void submitTextBackground(PoseStack poseStack, float x0, float y0, float x1, float y1, int color, Font.DisplayMode displayMode, int lightCoords) {
        }

        @Override
        public void submitFlame(PoseStack poseStack, EntityRenderState renderState, Quaternionf rotation) {
        }

        @Override
        public void submitLeash(PoseStack poseStack, EntityRenderState.LeashState leashState) {
        }

        @Override
        public <S> void submitCrumblingOverlay(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType, int lightCoords, int overlayCoords, int tintedColor, ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) {
        }

        @Override
        public void submitMovingBlock(PoseStack poseStack, MovingBlockRenderState movingBlockRenderState, int outlineColor) {
        }

        @Override
        public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts, int progress, boolean isBlockTranslucent) {
        }

        @Override
        public void submitShapeOutline(PoseStack poseStack, VoxelShape shape, RenderType renderType, int color, float width, boolean afterTerrain) {
        }

        @Override
        public void submitQuadParticleGroup(
                net.minecraft.client.renderer.state.level.QuadParticleRenderState particles) {
        }

        @Override
        public void submitGizmoPrimitives(DrawableGizmoPrimitives.Group group, CameraRenderState camera, boolean onTop) {
        }
    }

    // =========================================================================
    // 内部：顶点拦截器（原 PortalVertexCollector）
    // =========================================================================

    /**
     * 拦截 VertexConsumer 调用，捕获世界坐标顶点。
     *
     * <p>双通道捕获：地形热路径（putBlockBakedQuad，default 实现依次调用
     * addVertex/setColor/setUv/setLight/setNormal）直写 blockCaptured；
     * BER/实体路径先经 {@link #markGroupMode} 声明目标分组（按提交时的
     * RenderType 实例），后续顶点进入对应分组。两组渲染方式不同
     * （管线/纹理/顶点格式由分组键决定），PortalViewManager 按组渲染。
     * 包内开放（PortalEntityRenderer 每帧 new 一个捕获活体实体）。
     *
     * <p>半透明地形 quad 走同一机制，但包夹发生在 <b>state 级</b>：build 的循环
     * 对半透明 state 先 markGroupMode(translucentType()) 再 tesselateBlock——
     * 整个 state 的 quad 经 default 实现的 addVertex 链落进 translucent 分组，
     * tesselateBlock 结束（或异常）后 markBlockMode 的 flush 收尾，
     * 分组边界干净。
     *
     * <p>注意：26.3 的 VertexConsumer 可能新增抽象方法；若编译失败，
     * 按报错补全对应 setter 即可（逻辑都是记录字段）。
     */
    static final class Collector implements VertexConsumer {

        /** 地形捕获（putBlockBakedQuad 热路径直写这里，不经 active 切换）。 */
        private final List<PortalMesh.Vertex> blockCaptured = new ArrayList<>(1024);

        /** BER/半透明捕获，按 RenderType 实例分组。vanilla RT 全部 memoize，键稳定。 */
        private final Map<RenderType, List<PortalMesh.Vertex>> typeCaptured = new HashMap<>();

        private List<PortalMesh.Vertex> active = blockCaptured;

        // ===== 挂起顶点状态 =====
        private float x, y, z;
        private int color = 0xFFFFFFFF;
        private float u, v;
        private int light;
        private int overlay;
        private float nx = 0f, ny = 1f, nz = 0f;
        private boolean hasVertex;

        /** 后续顶点进入指定 RenderType 的分组（先 flush 保证分组边界干净）。 */
        void markGroupMode(RenderType rt) {
            flush();
            active = typeCaptured.computeIfAbsent(rt, k -> new ArrayList<>(256));
        }

        /** 切回方块捕获模式（同时 flush 最后一个分组的挂起顶点）。 */
        void markBlockMode() {
            flush();
            active = blockCaptured;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            flush();
            this.x = x;
            this.y = y;
            this.z = z;
            this.hasVertex = true;
            return this;
        }

        @Override
        public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light, float nx, float ny, float nz) {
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
            this.u = u;
            this.v = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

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
        public VertexConsumer setUv3(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer setLight(int packedLight) {
            this.light = packedLight;
            return this;
        }

        @Override
        public VertexConsumer setNormal(float nx, float ny, float nz) {
            this.nx = nx;
            this.ny = ny;
            this.nz = nz;
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }

        private void flush() {
            if (hasVertex) {
                active.add(new PortalMesh.Vertex(x, y, z, color, u, v, light, overlay, nx, ny, nz));
                hasVertex = false;
                color = 0xFFFFFFFF;
                u = 0;
                v = 0;
                light = 0;
                overlay = 0;
                nx = 0;
                ny = 1;
                nz = 0;
            }
        }

        /**
         * 丢弃挂起中的半个顶点（不落盘）。渲染中途抛异常时调用——
         * 那半个顶点若留着，会随下一次模式切换落进错误的分组，
         * 把后续 4 顶点一组的划分整体错位成垃圾 quad。
         */
        void abortPending() {
            if (hasVertex) {
                hasVertex = false;
                color = 0xFFFFFFFF;
                u = 0;
                v = 0;
                light = 0;
                overlay = 0;
                nx = 0;
                ny = 1;
                nz = 0;
            }
        }

        /** 取走方块捕获顶点并清空，每 4 个一组视为一个 quad。 */
        List<PortalMesh.Quad> drainBlockQuads() {
            flush();
            return groupAndClear(blockCaptured);
        }

        /** 取走全部 RT 分组并清空；空组不产出，RT 键不跨 build 保留。 */
        Map<RenderType, List<PortalMesh.Quad>> drainTypeQuads() {
            flush();
            Map<RenderType, List<PortalMesh.Quad>> out = new HashMap<>();
            for (Map.Entry<RenderType, List<PortalMesh.Vertex>> e : typeCaptured.entrySet()) {
                List<PortalMesh.Quad> quads = groupAndClear(e.getValue());
                if (!quads.isEmpty()) out.put(e.getKey(), quads);
            }
            typeCaptured.clear();
            return out;
        }

        private static List<PortalMesh.Quad> groupAndClear(List<PortalMesh.Vertex> verts) {
            List<PortalMesh.Quad> quads = new ArrayList<>(verts.size() / 4);
            for (int i = 0; i + 3 < verts.size(); i += 4) {
                quads.add(new PortalMesh.Quad(
                        verts.get(i), verts.get(i + 1), verts.get(i + 2), verts.get(i + 3)));
            }
            verts.clear();
            return quads;
        }
    }
}