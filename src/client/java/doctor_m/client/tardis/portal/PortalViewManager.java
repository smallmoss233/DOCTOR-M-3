package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.*;
import com.mojang.renderpearl.api.textures.FilterMode;
import doctor_m.block.AbstractTardisDoorBlock;
import doctor_m.block.entity.TardisDoorBlockEntity;
import doctor_m.client.stp.StpClientState;
import doctor_m.tardis.appearance.TardisAppearance;
import doctor_m.tardis.appearance.TardisAppearanceRegistry;
import doctor_m.tardis.appearance.TardisAsset;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TARDIS 门户预渲染管理器：FBO 离屏渲染对侧画面，主 pass 贴回门洞 quad。
 *
 * <p>渲染分两个阶段：
 * <ul>
 * <li>offscreen（{@link #renderOffscreenPass}）——虚拟相机从对面门洞看进
 * 预构建维度，方块模型走 CUTOUT_BLOCK，BER 输出按提交时的 RenderType
 * 分组渲染（管线/纹理/顶点格式由 RT 自带，与 vanilla 一致）；静态网格
 * 之后由 {@link PortalEntityRenderer} 在<b>同一个 pass</b> 内每帧动态
 * 绘制门内实体（影世界活体层）；</li>
 * <li>主 pass（{@link #renderPortalQuad}）——FBO 画面按门洞角点的真实
 * 投影 UV 贴回当前维度的门洞 quad。</li>
 * </ul>
 *
 * <p>约束：mask（{@link #getActiveHoles}）与 quad 必须严格同源于
 * {@code activeThisFrame}，两边各自剔除会导致"洞打了但没画 quad"的黑洞门。
 */
public final class PortalViewManager {

    private static PortalViewManager INSTANCE;

    public static PortalViewManager get() {
        if (INSTANCE == null) INSTANCE = new PortalViewManager();
        return INSTANCE;
    }

    private record DoorKey(ResourceKey<Level> dimension, BlockPos pos) {}

    private static final class CacheEntry {
        ClientLevel sourceLevel;
        BlockPos anchor;
        Identifier appearanceId;
        Direction facing;
        PortalMesh mesh;
        PortalCamera.Framebuffer framebuffer;
        /** 当前门的门洞（当前维度，主 pass quad 用）。 */
        PortalDoorHole.DoorHole hole;
        /** 对面门的门洞（预构建维度，FBO 视锥用）——视锥必须钉在对侧坐标上，用本地门洞会完全错位。 */
        PortalDoorHole.DoorHole remoteHole;
        Direction remoteFacing;
        int chunkRevision;
        /** 上次烘焙的 skyFactor；变化超阈值触发重烘（压暗烘在顶点里）。 */
        float lastSkyFactor = 1f;
        long lastMeshRebuildMs;
        /** 方块模型 VBO（BLOCK / block atlas / CUTOUT_BLOCK）。 */
        GpuBuffer meshBuffer;
        int meshQuadCount;
        /** BER VBO，按捕获时的 RenderType 实例分组（键为 vanilla memoize 的稳定实例）。 */
        final Map<RenderType, GpuBuffer> typeBuffers = new HashMap<>();
        final Map<RenderType, Integer> typeQuadCounts = new HashMap<>();
        GpuBuffer quadBuffer;
        PortalDoorHole.DoorHole quadHole;
        float lastQuadAlpha = -1f;
        /** quad 采样 FBO 接近 1:1 时用 NEAREST（消除亚像素重采样软化），否则 LINEAR。 */
        boolean quadSamplerNearest;
        /** 上一帧 quad UV（[u0,v0,...]），用于跳过不变 buffer 重建 + FBO 尺寸的 UV span 反推。 */
        float[] lastQuadUvs;
        /** 本帧 FBO 视锥投影 / 虚拟相机视图矩阵（offscreen 写入，quad 贴回 UV 计算用）。 */
        Matrix4f frustumProj;
        Matrix4f portalView;
        /** 本帧淡入透明度快照（quad 与 mask 共用）。 */
        float fadeAlpha = 1.0f;
        /**
         * 本帧是否实际渲染——mask 与 quad 的唯一事实来源，两边不得各自剔除。
         * 贴脸 frustum invalid 时不置位，避免"洞打了但 quad 是清屏色"。
         */
        boolean activeThisFrame;
    }

    private static final float PORTAL_RENDER_SCALE = 1.0f;

    /**
     * FBO 尺寸每帧按门洞 quad 的主屏幕投影包围盒自适应（见 quadFootprintPx）：
     * 固定窗口大小在贴脸时被放大采样（糊的根因），自适应后可见区域恢复 1:1。
     * 量化步长 64 平滑走近时的锐度跳变，上限覆盖到约 0.3m 的 1:1，更近由穿门淡入接管。
     */
    private static final int FBO_MIN_DIM = 128;
    private static final int FBO_MAX_DIM = 4096;
    private static final int FBO_QUANTUM = 64;

    private static final int MAX_ACTIVE_PER_FRAME = 4;
    private static final long MESH_REBUILD_INTERVAL_MS = 200L;
    private static final int MAX_CACHED_PORTALS = 8;

    // ===== 天光压暗 =====
    // lightmap 全局唯一、由玩家所在维度驱动（fixed_time 6000 的内饰恒为正午），
    // 对侧维度的 sky 区域会恒亮。压暗烘进顶点 sky nibble（曲线列内梯度健康，
    // 更小 nibble = 更暗采样点）；block nibble 不动，火把照常亮。清屏色同步乘
    // factor，否则夜晚地面暗、天际线仍白天色。
    private static float skyFactor = 1f;
    /** 深夜下限：15×0.25 → sky nibble 4 ≈ 月夜观感。 */
    private static final float NIGHT_SKY_FACTOR = 0.25f;

    private final LinkedHashMap<DoorKey, CacheEntry> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<DoorKey, CacheEntry> eldest) {
            if (size() > MAX_CACHED_PORTALS) {
                dispose(eldest.getValue());
                return true;
            }
            return false;
        }
    };

    private final Set<TardisDoorBlockEntity> activeDoors = ConcurrentHashMap.newKeySet();

    private volatile boolean invalidateRequested;
    private long holeRevision;

    public long holeRevision() {
        return holeRevision;
    }

    private ProjectionMatrixBuffer portalProjectionBuffer;

    public static final RenderPipeline PORTAL_PLANE = RenderPipeline.builder()
            .withLocation("pipeline/portal_plane")
            .withVertexShader("core/position_tex_color")
            .withFragmentShader("core/position_tex_color")
            .withBindGroupLayout(BindGroupLayouts.PROJECTION)
            .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
            .withBindGroupLayout(BindGroupLayouts.SAMPLER0)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withCull(false)
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
            .build();

    static {
        RenderPipelines.register(PORTAL_PLANE);
    }

    private PortalViewManager() {}

    public static void register() {
        ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(
                new SimpleSynchronousResourceReloadListener() {
                    @Override
                    public Identifier getFabricId() {
                        return Identifier.fromNamespaceAndPath("doctor_m", "tardis_portal_meshes");
                    }

                    @Override
                    public void onResourceManagerReload(ResourceManager rm) {
                        PortalViewManager.get().requestInvalidate();
                    }
                });
    }

    public void trackActiveDoor(TardisDoorBlockEntity door) {
        // 只收当前渲染维度的门：烘焙对侧 BE 时会连带触发对侧门 renderer 的
        // trackActiveDoor 副作用，不筛则每帧造一个伪 CacheEntry 再销毁，
        // holeRevision 每帧空转自增。
        if (door.getLevel() != null && door.getLevel() == Minecraft.getInstance().level) {
            activeDoors.add(door);
        }
    }

    public void renderOffscreenPass() {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        if (portalProjectionBuffer == null) {
            portalProjectionBuffer = new ProjectionMatrixBuffer("Tardis Portal Projection");
        }
        if (invalidateRequested) {
            invalidateRequested = false;
            disposeAll();
        }
        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        ClientLevel prepared = StpClientState.portalLevel();
        if (prepared == null) {
            skyFactor = 1f;
            activeDoors.clear();
            disposeAll();
            return;
        }
        skyFactor = computeSkyFactor(prepared);
        if (!activeDoors.isEmpty()) {
            StpClientState.portalKeepAlive();
        }

        for (CacheEntry e : cache.values()) {
            e.activeThisFrame = false;
        }
        cache.entrySet().removeIf(entry -> {
            DoorKey key = entry.getKey();
            if (!mc.level.dimension().equals(key.dimension())) {
                return dispose(entry.getValue());
            }
            BlockEntity be = mc.level.getBlockEntity(key.pos());
            boolean gone = !(be instanceof TardisDoorBlockEntity door) || door.isRemoved() || !door.isOpen();
            return gone && dispose(entry.getValue());
        });

        List<CacheEntry> candidates = new ArrayList<>(activeDoors.size());
        for (TardisDoorBlockEntity door : activeDoors) {
            if (door.isRemoved() || !door.isOpen()) continue;
            BlockPos counterpart = door.getCounterpartPos();
            if (counterpart == null) continue;
            if (!(door.getBlockState().getBlock() instanceof AbstractTardisDoorBlock)) continue;
            Direction facing = door.getBlockState().getValue(AbstractTardisDoorBlock.FACING);
            Identifier appearanceId = door.getAppearance();
            Level doorLevel = door.getLevel();
            if (doorLevel == null) continue;

            DoorKey key = new DoorKey(doorLevel.dimension(), door.getBlockPos());
            CacheEntry entry = cache.get(key);
            if (entry == null) {
                entry = new CacheEntry();
                cache.put(key, entry);
            }

            long nowMs = System.currentTimeMillis();
            int revision = StpClientState.chunkRevision();
            boolean inputChanged = entry.sourceLevel != prepared
                    || !counterpart.equals(entry.anchor)
                    || entry.facing != facing
                    || !Objects.equals(entry.appearanceId, appearanceId);
            // skyFactor 变化不受 200ms 节流：dayTime 只在 prepare 重发时更新，频率天然低。
            // 影世界：本地 tick 步进 dayTime 后 skyFactor 变化频率=昼夜曲线斜率，
            // 阈值 0.005 在黄昏时段约每 40-80 tick 触发一次重烘（雾色缓变，可接受）。
            boolean contentChanged =
                    (revision != entry.chunkRevision && nowMs - entry.lastMeshRebuildMs >= MESH_REBUILD_INTERVAL_MS)
                            || Math.abs(skyFactor - entry.lastSkyFactor) > 0.005f;

            if (entry.mesh == null || inputChanged || contentChanged) {
                entry.sourceLevel = prepared;
                entry.anchor = counterpart;
                entry.facing = facing;
                entry.appearanceId = appearanceId;
                entry.chunkRevision = revision;
                entry.lastMeshRebuildMs = nowMs;
                entry.lastSkyFactor = skyFactor;

                if (entry.meshBuffer != null) {
                    entry.meshBuffer.close();
                    entry.meshBuffer = null;
                }
                entry.meshQuadCount = 0;
                entry.typeBuffers.values().forEach(PortalViewManager::closeQuietly);
                entry.typeBuffers.clear();
                entry.typeQuadCounts.clear();

                entry.mesh = PortalMesher.build(prepared, counterpart);
                // 本地门洞用本侧 asset，远端门洞用对侧 asset（门洞几何按外观缩放）
                TardisAppearance app = TardisAppearanceRegistry.get(appearanceId);
                entry.hole = PortalDoorHole.extract(door.getBlockPos(), facing,
                        bedrockOf(app, door.isExterior()));
                entry.remoteFacing = door.getCounterpartFacing();
                entry.remoteHole = PortalDoorHole.extract(
                        counterpart, entry.remoteFacing,
                        bedrockOf(app, !door.isExterior()));
                holeRevision++;
            }

            if (entry.hole == null || entry.remoteHole == null || entry.mesh.isEmpty()) continue;
            entry.fadeAlpha = Mth.clamp(door.getFadeAlpha(), 0.0f, 1.0f);
            candidates.add(entry);
        }
        activeDoors.clear();

        if (candidates.size() > MAX_ACTIVE_PER_FRAME) {
            Vec3 camPos = camera.pos;
            candidates.sort(Comparator.comparingDouble(e -> {
                Vec3 c = e.hole.tl().add(e.hole.br()).scale(0.5);
                return c.subtract(camPos).lengthSqr();
            }));
            candidates = candidates.subList(0, MAX_ACTIVE_PER_FRAME);
        }

        for (CacheEntry entry : candidates) {
            if (entry.framebuffer == null) {
                entry.framebuffer = new PortalCamera.Framebuffer();
            }
            // offscreen 投影分辨率无关（NDC），FBO 改尺寸不影响 quad UV 计算
            int[] fbo = quadFootprintPx(entry, camera);
            entry.framebuffer.resize(fbo[0], fbo[1]);
            // fbo[2]/[3] 为量化前的原始需求尺寸，比值即真实缩放率
            float ratioW = fbo[2] > 0 ? (float) fbo[0] / fbo[2] : 1f;
            float ratioH = fbo[3] > 0 ? (float) fbo[1] / fbo[3] : 1f;
            entry.quadSamplerNearest = ratioW >= 0.8f && ratioW <= 1.35f
                    && ratioH >= 0.8f && ratioH <= 1.35f;

            if (doRenderToTarget(entry, camera, prepared)) {
                entry.activeThisFrame = true;
            }
        }
    }

    private static TardisAsset.Bedrock bedrockOf(TardisAppearance app, boolean exteriorSide) {
        if (app == null) return null;
        TardisAsset a = exteriorSide ? app.exterior() : app.interior();
        return a instanceof TardisAsset.Bedrock b ? b : null;
    }

    /**
     * 门洞 quad 的主屏幕投影包围盒（像素），用作 FBO 渲染分辨率。
     *
     * <p>quad 采样的是完整 FBO（门洞角点恒投影到视锥边缘）。贴脸时投影溢出屏幕，
     * 固定窗口大小的 FBO 被放大采样 → 糊。FBO = quad 投影尺寸时恢复 1:1。
     * 另按上一帧角点 UV 跨度（span&lt;1 时门洞只占 FBO 的一部分）反推校正，否则
     * 有效分辨率被摊薄、全距离发糊；滞后一帧，准静态无碍。
     *
     * <p>投影用基础 FOV 重建（疾跑 FOV 带来约 10% 偏差，不影响正确性）；角点落到
     * 相机背后（w≤0）时退回窗口大小——此时已贴近 MIN_PLANE_DIST，渲染即将跳过。
     *
     * @return {@code [fboW, fboH, needW, needH]}：量化后尺寸 + 量化前需求尺寸
     */
    private static int[] quadFootprintPx(CacheEntry entry, CameraRenderState camera) {
        var mc = Minecraft.getInstance();
        int winW = Math.max(1, mc.getWindow().getWidth());
        int winH = Math.max(1, mc.getWindow().getHeight());
        PortalDoorHole.DoorHole hole = entry.hole;
        if (hole == null) return new int[]{winW, winH, winW, winH};

        float fovDeg = mc.options.fov().get().floatValue();
        float aspect = (float) winW / winH;
        Matrix4f proj = new Matrix4f()
                .perspective((float) Math.toRadians(fovDeg), aspect, 0.05f, 1000f);
        Vec3 eyeEff = effectiveEyePos(camera);
        Matrix4f view = new Matrix4f(camera.viewRotationMatrix);
        view.translate(-(float) eyeEff.x, -(float) eyeEff.y, -(float) eyeEff.z);
        Matrix4f vp = proj.mul(view, new Matrix4f());

        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        Vec3[] corners = {hole.tl(), hole.tr(), hole.br(), hole.bl()};
        Vector4f p = new Vector4f();
        for (Vec3 c : corners) {
            p.set((float) c.x, (float) c.y, (float) c.z, 1f);
            vp.transform(p);
            if (p.w <= 0f) {
                return new int[]{winW, winH, winW, winH};
            }
            float nx = p.x / p.w, ny = p.y / p.w;
            minX = Math.min(minX, nx);
            maxX = Math.max(maxX, nx);
            minY = Math.min(minY, ny);
            maxY = Math.max(maxY, ny);
        }

        float uSpan = 1f, vSpan = 1f;
        if (entry.lastQuadUvs != null) {
            float u0 = Float.MAX_VALUE, u1 = -Float.MAX_VALUE;
            float v0 = Float.MAX_VALUE, v1 = -Float.MAX_VALUE;
            for (int i = 0; i < 4; i++) {
                float u = entry.lastQuadUvs[i * 2];
                float v = entry.lastQuadUvs[i * 2 + 1];
                u0 = Math.min(u0, u);
                u1 = Math.max(u1, u);
                v0 = Math.min(v0, v);
                v1 = Math.max(v1, v);
            }
            if (u1 - u0 > 1e-3f) uSpan = Math.min(1f, u1 - u0);
            if (v1 - v0 > 1e-3f) vSpan = Math.min(1f, v1 - v0);
        }

        int needW = Math.round((maxX - minX) * 0.5f * winW * PORTAL_RENDER_SCALE / uSpan);
        int needH = Math.round((maxY - minY) * 0.5f * winH * PORTAL_RENDER_SCALE / vSpan);
        return new int[]{quantizeFboDim(needW), quantizeFboDim(needH), needW, needH};
    }

    /** 量化到 64 倍数并夹在 [MIN, MAX]；向上取整——宁可选超不要欠采样。 */
    private static int quantizeFboDim(int px) {
        int quantized = ((px + FBO_QUANTUM - 1) / FBO_QUANTUM) * FBO_QUANTUM;
        return Math.max(FBO_MIN_DIM, Math.min(FBO_MAX_DIM, quantized));
    }

    private boolean dispose(CacheEntry entry) {
        closeQuietly(entry.meshBuffer);
        entry.meshBuffer = null;
        entry.typeBuffers.values().forEach(PortalViewManager::closeQuietly);
        entry.typeBuffers.clear();
        entry.typeQuadCounts.clear();
        closeQuietly(entry.quadBuffer);
        entry.quadBuffer = null;
        entry.lastQuadUvs = null;
        entry.frustumProj = null;
        entry.portalView = null;
        if (entry.framebuffer != null) {
            entry.framebuffer.destroy();
            entry.framebuffer = null;
        }
        holeRevision++;
        return true;
    }

    private static void closeQuietly(GpuBuffer buffer) {
        if (buffer != null) {
            try {
                buffer.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void disposeAll() {
        cache.values().forEach(this::dispose);
        cache.clear();
    }

    public void invalidateAll() {
        invalidateRequested = false;
        disposeAll();
        activeDoors.clear();
    }

    public void requestInvalidate() {
        invalidateRequested = true;
    }

    private boolean doRenderToTarget(CacheEntry entry, CameraRenderState camera, ClientLevel prepared) {
        var target = entry.framebuffer.getTarget();
        PortalCamera portalCam = new PortalCamera(
                entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing,
                effectiveEyePos(camera));
        PortalCamera.Frustum frustum = new PortalCamera.Frustum(portalCam, entry.remoteHole, camera.depthFar);
        if (!frustum.valid) {
            return false;
        }
        entry.frustumProj = new Matrix4f(frustum.projectionMatrix);
        entry.portalView = new Matrix4f(portalCam.viewMatrix);
        GpuBufferSlice projectionSlice = portalProjectionBuffer.getBuffer(frustum.projectionMatrix);

        for (RenderType rt : entry.mesh.typeQuads().keySet()) {
            if (RenderSystem.getCompiledPipeline(rt.pipeline()) != null) {
                rt.prepare();
            }
        }
        // ===== 活体层纹理预备（26.3 RenderPearl：上传禁止在 pass 内） =====
        // 与上面静态网格的 pass 前 prepare 同款模式：活体层本帧涉及的每组 RT
        // 引用的全部纹理（基础皮肤/变体/图层，原版与模组一律适用）在此无 pass
        // 环境下合法上传；pass 内 renderLive 的 prepare 全部命中缓存。
        PortalEntityRenderer.prepareLive(prepared, entry.anchor, camera);

        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                RenderPassDescriptor.builder(() -> "Tardis Portal Offscreen")
                        .withColorAttachment(target.getColorTextureView(),
                                Optional.of(oppositeClearColor(prepared, BlockPos.containing(portalCam.position))))
                        .withDepthAttachment(target.getDepthTextureView(), OptionalDouble.of(0.0))
                        .build())) {
            Minecraft.getInstance().gameRenderer.lighting().setupFor(Lighting.Entry.LEVEL);
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("Projection", projectionSlice);
            var transform = RenderSystem.getDynamicUniforms().writeTransform(
                    portalCam.viewMatrix, new Vector4f(1, 1, 1, 1), new Vector3f(), new Matrix4f());
            pass.setUniform("DynamicTransforms", transform);

            // ===== Pass 1：方块模型（BLOCK / block atlas / CUTOUT_BLOCK） =====
            var terrainSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            pass.setUniform("Sampler0", Minecraft.getInstance().getTextureManager()
                    .getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView(), terrainSampler);
            var lightSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            pass.setUniform("Sampler2", Minecraft.getInstance().gameRenderer.levelLightmap(), lightSampler);
            pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.CUTOUT_BLOCK));
            submitBlockMeshToPass(entry, pass);

            // ===== Pass 2..N：按 RenderType 分组的 BER 输出 =====
            // 每组用 RT 自己的 pipeline() + prepare() 解析的完整纹理集
            // （Sampler0 图集 / Sampler1 overlay / Sampler2 lightmap，按 RT 声明逐条绑定）。
            // 箱子/床/潜影盒各归各 sheet；mosslib 系 BER 走 cutoutMovingBlock →
            // CUTOUT_BLOCK + block atlas；淡出中的外壳走 translucentMovingBlock
            // → TRANSLUCENT_BLOCK（真实混合）。DynamicTransforms 沿用门户相机变换。
            for (Map.Entry<RenderType, List<PortalMesh.Quad>> group : entry.mesh.typeQuads().entrySet()) {
                RenderType rt = group.getKey();
                var compiled = RenderSystem.getCompiledPipeline(rt.pipeline());
                if (compiled == null) continue;
                PreparedRenderType preparedRT = rt.prepare();
                pass.setPipeline(compiled);
                for (PreparedRenderType.Texture t : preparedRT.textures()) {
                    pass.setUniform(t.name(), t.textureView(), t.sampler());
                }
                submitTypeMeshToPass(entry, pass, rt);
            }

            // ===== 活体层：门内实体每帧动态烘焙（影世界） =====
            // 复用本 pass 的 Projection / DynamicTransforms（门户相机变换）与深度
            // 缓冲，与静态网格在同一 FBO 内经深度测试正确合成。必须在 pass 关闭前。
            // 纹理已由 pass 外的 prepareLive 预热，这里 prepare 全部命中缓存。
            PortalEntityRenderer.renderLive(prepared, entry.anchor, pass, camera, false);
        }
        return true;
    }

    /**
     * 主 pass 有效眼位。26.3 的视角摇晃（bob）以视图空间平移乘进投影矩阵，
     * 等价于相机位于 pos − R⁻¹·t；FBO 视锥必须用这个眼位，否则门内画面相对
     * 门框有 bob 幅度的错位，贴门时被放大成剧烈晃动。
     */
    private static Vec3 effectiveEyePos(CameraRenderState camera) {
        var opts = Minecraft.getInstance().gameRenderer.gameRenderState().optionsRenderState;
        float tX = 0.0F, tY = 0.0F;
        if (opts.bobView && camera.entityRenderState.isPlayer) {
            float walkDist = camera.entityRenderState.backwardsInterpolatedWalkDistance;
            float bob = camera.entityRenderState.bob;
            tX = Mth.sin(walkDist * (float) Math.PI) * bob * 0.5F;
            tY = -Math.abs(Mth.cos(walkDist * (float) Math.PI)) * bob;
        }
        if (tX == 0.0F && tY == 0.0F) {
            return camera.pos;
        }
        Vector3f worldBob = camera.viewRotationMatrix
                .transpose(new Matrix4f())
                .transformPosition(new Vector3f(tX, tY, 0.0F));
        return new Vec3(camera.pos.x - worldBob.x, camera.pos.y - worldBob.y, camera.pos.z - worldBob.z);
    }

    /**
     * FBO 清屏色 = 对侧维度雾色（烘焙网格 16 格边界渐隐进雾色，硬切边不可见）。
     * 夜晚乘 skyFactor 与方块同步；fallback 暗色不乘。
     * <b>实机校准点</b>：若夜晚雾色双重压暗（FOG_COLOR 本身随时间变化），去掉乘法。
     * 影世界：levelData 的 dayTime 被 tickShadowWorld 持续步进，FOG_COLOR 随
     * 对侧时间自然推移——清屏色会跟着黄昏→夜晚变色。
     */
    private static Vector4f oppositeClearColor(ClientLevel level, BlockPos pos) {
        Vector3fc fog = level.environmentAttributes()
                .getValue(EnvironmentAttributes.FOG_COLOR, pos);
        if (fog.x() <= 1e-4f && fog.y() <= 1e-4f && fog.z() <= 1e-4f) {
            return new Vector4f(0.04f, 0.04f, 0.06f, 1.0f);
        }
        return new Vector4f(
                Mth.clamp(fog.x() * skyFactor, 0.0f, 1.0f),
                Mth.clamp(fog.y() * skyFactor, 0.0f, 1.0f),
                Mth.clamp(fog.z() * skyFactor, 0.0f, 1.0f),
                1.0f);
    }

    /**
     * 对侧维度天光压暗因子。dayness = cos((celestial − 0.25)·2π)：≥0 全亮，
     * ≤−0.35（约 tick 14250..21750，原版深夜）压到 NIGHT_SKY_FACTOR，中间线性过渡。
     * 边界：dayTime 未同步、对侧无天光层（内饰）→ 不压暗。
     * 影世界：dayTime 由客户端每 tick 本地步进，本函数随帧连续变化——
     * 昼夜压暗平滑推进（>0.005 阈值触发顶点重烘，见 renderOffscreenPass）。
     */
    private static float computeSkyFactor(ClientLevel prepared) {
        long dayTime = StpClientState.portalDayTime();
        DimensionType dimType = prepared.dimensionType();
        if (dayTime < 0 || !dimType.hasSkyLight()) return 1f;
        float celestial = Mth.frac((float) dayTime / 24000f);
        float dayness = Mth.cos((celestial - 0.25f) * (float) (Math.PI * 2));
        if (dayness >= 0f) return 1f;
        if (dayness <= -0.35f) return NIGHT_SKY_FACTOR;
        return Mth.lerp((dayness + 0.35f) / 0.35f, NIGHT_SKY_FACTOR, 1.0f);
    }

    private void submitBlockMeshToPass(CacheEntry entry, RenderPass pass) {
        if (entry.meshBuffer == null) {
            entry.meshQuadCount = entry.mesh.blockQuads().size();
            entry.meshBuffer = buildBlockMeshBuffer(entry.mesh);
        }
        if (entry.meshBuffer == null || entry.meshQuadCount == 0) return;
        pass.setVertexBuffer(0, entry.meshBuffer.slice());
        var autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        pass.setIndexBuffer(autoIndices.getBuffer(entry.meshQuadCount * 4), autoIndices.type());
        pass.drawIndexed(entry.meshQuadCount * 6, 1, 0, 0, 0);
    }

    private void submitTypeMeshToPass(CacheEntry entry, RenderPass pass, RenderType rt) {
        GpuBuffer buffer = entry.typeBuffers.get(rt);
        if (buffer == null) {
            List<PortalMesh.Quad> quads = entry.mesh.typeQuads().get(rt);
            if (quads == null || quads.isEmpty()) return;
            buffer = buildTypeBuffer(rt, quads);
            if (buffer == null) return;
            entry.typeBuffers.put(rt, buffer);
            entry.typeQuadCounts.put(rt, quads.size());
        }
        int quadCount = entry.typeQuadCounts.getOrDefault(rt, 0);
        if (quadCount == 0) return;
        pass.setVertexBuffer(0, buffer.slice());
        var autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        pass.setIndexBuffer(autoIndices.getBuffer(quadCount * 4), autoIndices.type());
        pass.drawIndexed(quadCount * 6, 1, 0, 0, 0);
    }

    /** 方块模型 → BLOCK 格式 VBO（overlay 分量在 BLOCK 格式里不存在，不写入）。 */
    private static GpuBuffer buildBlockMeshBuffer(PortalMesh mesh) {
        if (mesh.blockQuads().isEmpty()) return null;
        ByteBufferBuilder byteBuffer = new ByteBufferBuilder(mesh.blockQuads().size() * 4 * 32);
        try {
            BufferBuilder builder = new BufferBuilder(
                    byteBuffer, PrimitiveTopology.QUADS, DefaultVertexFormat.BLOCK);
            for (PortalMesh.Quad q : mesh.blockQuads()) {
                addBlockVertex(builder, q.a());
                addBlockVertex(builder, q.b());
                addBlockVertex(builder, q.c());
                addBlockVertex(builder, q.d());
            }
            MeshData data = builder.build();
            if (data == null) return null;
            try {
                GpuBuffer buffer = RenderSystem.getDevice().createBuffer(
                        () -> "portal_offscreen_vbo", 32 | 8 | 2, data.vertexBuffer().remaining());
                try (var view = buffer.map(false, true)) {
                    var src = data.vertexBuffer();
                    src.position(0);
                    view.data().put(src);
                }
                return buffer;
            } finally {
                data.close();
            }
        } finally {
            byteBuffer.close();
        }
    }

    /**
     * RT 组 → VBO。顶点格式来自 rt.format()（entity 系即 ENTITY，moving block 系即
     * BLOCK），不再硬编码。缓冲按 64B/顶点保守预留（覆盖 36B 的 ENTITY），可自动扩容。
     * 包内开放：PortalEntityRenderer 活体层每帧临时构建复用。
     */
    static GpuBuffer buildTypeBuffer(RenderType rt, List<PortalMesh.Quad> quads) {
        ByteBufferBuilder byteBuffer = new ByteBufferBuilder(quads.size() * 4 * 64);
        try {
            BufferBuilder builder = new BufferBuilder(byteBuffer, PrimitiveTopology.QUADS, rt.format());
            for (PortalMesh.Quad q : quads) {
                addTypeVertex(builder, q.a());
                addTypeVertex(builder, q.b());
                addTypeVertex(builder, q.c());
                addTypeVertex(builder, q.d());
            }
            MeshData data = builder.build();
            if (data == null) return null;
            try {
                GpuBuffer buffer = RenderSystem.getDevice().createBuffer(
                        () -> "portal_type_vbo", 32 | 8 | 2, data.vertexBuffer().remaining());
                try (var view = buffer.map(false, true)) {
                    var src = data.vertexBuffer();
                    src.position(0);
                    view.data().put(src);
                }
                return buffer;
            } finally {
                data.close();
            }
        } finally {
            byteBuffer.close();
        }
    }

    private static void addBlockVertex(BufferBuilder builder, PortalMesh.Vertex v) {
        builder.addVertex(v.x(), v.y(), v.z())
                .setColor(v.color())
                .setUv(v.u(), v.v())
                .setOverlay(OverlayTexture.NO_OVERLAY)
                .setLight(applySkyDimming(v.light()))
                .setNormal(v.nx(), v.ny(), v.nz());
    }

    /** 包内开放：活体层实体的 RT 组顶点走同一构建路径（含天光压暗）。 */
    static void addTypeVertex(BufferBuilder builder, PortalMesh.Vertex v) {
        builder.addVertex(v.x(), v.y(), v.z())
                .setColor(v.color())
                .setUv(v.u(), v.v())
                .setOverlay(v.overlay()) // BLOCK 格式的构建器会静默忽略（地形路径已验证）
                .setLight(applySkyDimming(v.light()))
                .setNormal(v.nx(), v.ny(), v.nz());
    }

    /** 夜晚压暗烘进 sky nibble（位 20..23）；block nibble 不动。白天零开销直通。 */
    private static int applySkyDimming(int light) {
        if (skyFactor >= 0.999f) return light;
        int sky = (light >>> 20) & 15;
        return (light & ~0xF00000) | (Math.round(sky * skyFactor) << 20);
    }

    /**
     * 主 pass：FBO 画面贴回门洞 quad。
     *
     * <p>UV 由对面门洞 4 角点经本帧视锥投影得出（正对门中心时退化为 0..1；
     * 斜视时 quad 对应 FBO 的斜投影梯形本身，楔形清屏区与透视畸变一并消除）。
     * GPU 对平面 quad 透视校正插值，4 角正确即整幅 homography 正确。
     */
    public void renderPortalQuad(RenderPass pass) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        var projection = RenderSystem.getProjectionMatrixBuffer();
        if (projection != null) pass.setUniform("Projection", projection);
        Matrix4f camMat = new Matrix4f(camera.viewRotationMatrix);
        camMat.translate((float) -camera.pos.x, (float) -camera.pos.y, (float) -camera.pos.z);
        var transform = RenderSystem.getDynamicUniforms().writeTransform(
                camMat, new Vector4f(1, 1, 1, 1), new Vector3f(), new Matrix4f());
        pass.setUniform("DynamicTransforms", transform);

        for (CacheEntry entry : cache.values()) {
            if (!entry.activeThisFrame) continue;
            if (entry.framebuffer == null || entry.hole == null) continue;
            if (entry.frustumProj == null || entry.portalView == null) continue;

            float[][] uvs = computeQuadUvs(entry);
            if (entry.quadBuffer == null || entry.quadHole != entry.hole
                    || quadAlphaOf(entry) != entry.lastQuadAlpha
                    || uvsChanged(uvs, entry.lastQuadUvs)) {
                closeQuietly(entry.quadBuffer);
                entry.quadBuffer = buildQuadBuffer(entry.hole, entry.fadeAlpha, uvs);
                entry.quadHole = entry.hole;
                entry.lastQuadAlpha = quadAlphaOf(entry);
                entry.lastQuadUvs = flattenUvs(uvs);
            }
            if (entry.quadBuffer == null) continue;

            var target = entry.framebuffer.getTarget();
            var sampler = RenderSystem.getSamplerCache().getClampToEdge(
                    entry.quadSamplerNearest ? FilterMode.NEAREST : FilterMode.LINEAR);
            pass.setUniform("Sampler0", target.getColorTextureView(), sampler);
            pass.setPipeline(RenderSystem.getCompiledPipeline(PORTAL_PLANE));
            pass.setVertexBuffer(0, entry.quadBuffer.slice());
            var autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            pass.setIndexBuffer(autoIndices.getBuffer(4), autoIndices.type());
            pass.drawIndexed(6, 1, 0, 0, 0);
        }
    }

    /**
     * 门洞 4 角的 FBO 采样 UV。角对应由 180° 旋转穿门映射推导：
     * 本地 tl ↔ 远端 tr、tr ↔ tl、br ↔ bl、bl ↔ br（虚拟相机从远端门洞背面朝 fB 看）。
     * 返回下标：0=tl, 1=tr, 2=br, 3=bl。
     */
    private static float[][] computeQuadUvs(CacheEntry entry) {
        Matrix4f vp = new Matrix4f(entry.frustumProj).mul(entry.portalView);
        Vec3[] remoteCorners = {
                entry.remoteHole.tr(), // ↔ 本地 tl
                entry.remoteHole.tl(), // ↔ 本地 tr
                entry.remoteHole.bl(), // ↔ 本地 br
                entry.remoteHole.br()  // ↔ 本地 bl
        };
        float[][] uvs = new float[4][2];
        Vector3f p = new Vector3f();
        for (int i = 0; i < 4; i++) {
            Vec3 c = remoteCorners[i];
            p.set((float) c.x, (float) c.y, (float) c.z);
            vp.transformProject(p);
            uvs[i][0] = p.x * 0.5f + 0.5f;
            uvs[i][1] = p.y * 0.5f + 0.5f;
        }
        return uvs;
    }

    private static boolean uvsChanged(float[][] uvs, float[] last) {
        if (last == null) return true;
        int k = 0;
        for (float[] uv : uvs) {
            if (uv[0] != last[k++] || uv[1] != last[k++]) return true;
        }
        return false;
    }

    private static float[] flattenUvs(float[][] uvs) {
        float[] flat = new float[8];
        for (int i = 0; i < 4; i++) {
            flat[i * 2] = uvs[i][0];
            flat[i * 2 + 1] = uvs[i][1];
        }
        return flat;
    }

    private static float quadAlphaOf(CacheEntry entry) {
        return entry.fadeAlpha;
    }

    private static GpuBuffer buildQuadBuffer(PortalDoorHole.DoorHole hole, float alpha, float[][] uvs) {
        ByteBufferBuilder bb = new ByteBufferBuilder(256);
        try {
            BufferBuilder builder = new BufferBuilder(
                    bb, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            int color = ARGB.color((int) (alpha * 255.0f), 255, 255, 255);
            putQuadVertex(builder, hole.tl(), uvs[0][0], uvs[0][1], color);
            putQuadVertex(builder, hole.bl(), uvs[3][0], uvs[3][1], color);
            putQuadVertex(builder, hole.br(), uvs[2][0], uvs[2][1], color);
            putQuadVertex(builder, hole.tr(), uvs[1][0], uvs[1][1], color);
            MeshData meshData = builder.build();
            if (meshData == null) return null;
            try {
                GpuBuffer buffer = RenderSystem.getDevice().createBuffer(
                        () -> "portal_quad_vbo", 32 | 8 | 2, meshData.vertexBuffer().remaining());
                try (var view = buffer.map(false, true)) {
                    var src = dataVertexBuffer(meshData);
                    src.position(0);
                    view.data().put(src);
                }
                return buffer;
            } finally {
                meshData.close();
            }
        } finally {
            bb.close();
        }
    }

    private static java.nio.ByteBuffer dataVertexBuffer(MeshData meshData) {
        return meshData.vertexBuffer();
    }

    private static void putQuadVertex(BufferBuilder builder, Vec3 worldPos, float u, float v, int color) {
        builder.addVertex((float) worldPos.x, (float) worldPos.y, (float) worldPos.z)
                .setUv(u, v)
                .setColor(color);
    }

    /**
     * mask 消费的本帧孔洞集合：只含 activeThisFrame（与 quad 同源）；
     * fade 进行中（alpha &lt; 1）摘出，让洞后真实地形透出配合半透明 quad。
     * 必须在同一帧 renderOffscreenPass 之后调用。
     */
    public Collection<PortalDoorHole.DoorHole> getActiveHoles() {
        List<PortalDoorHole.DoorHole> holes = new ArrayList<>(cache.size());
        for (CacheEntry entry : cache.values()) {
            if (entry.activeThisFrame && entry.hole != null && entry.fadeAlpha >= 0.999f) {
                holes.add(entry.hole);
            }
        }
        return holes;
    }
}