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
import net.minecraft.world.entity.Entity;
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
 * <b>该门各自对侧维度</b>的预构建 level，方块模型走 CUTOUT_BLOCK，BER 输出按
 * 提交时的 RenderType 分组渲染；静态网格之后由 {@link PortalEntityRenderer}
 * 在<b>同一个 pass</b> 内每帧动态绘制门内实体（影世界活体层）；</li>
 * <li>主 pass（{@link #renderPortalQuad}）——FBO 画面按门洞角点的真实
 * 投影 UV 贴回当前维度的门洞 quad。</li>
 * </ul>
 *
 * <h2>多门池化（两门同画面 bug 的修复点）</h2>
 * 每扇门经 {@code door.getCounterpartDim()} 拿到<b>自己的</b>对侧维度，按维度
 * 从 {@link StpClientState} 的预加载池取数据：
 * {@code portalLevelFor(dim)} 查不到 → 该门本轮不渲染，<b>绝不回退</b>到别的
 * 门的数据。随之全部 per 门化：chunkRevision（重烘信号）、skyFactor（昼夜压
 * 暗）、实体的注入列表——一个维度的更新只触发指向它的门重烘。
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

        // ===== 池化新增 =====
        /** 本门对侧维度（预加载数据源查询键）。null = 服务端未同步，本轮不渲染。 */
        Identifier counterpartDim;
        /** 本帧该门的天光压暗因子——per 门：不同门的对侧维度昼夜独立推进。 */
        float skyFactor = 1f;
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
    // 池化：factor 是 per 门状态（CacheEntry.skyFactor），不再是全局单值——
    // 一扇门通向深夜主世界、另一扇通向正午内饰时两者必须互不影响。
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

    /**
     * 离屏阶段：对每个激活的门，用<b>它自己</b>的对侧维度预构建 level 烘焙画面。
     * 对侧维度缺失（未同步/旧存档）→ 该门跳过，绝不回退别门数据。
     */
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
        // ===== 修改点 2：锚点优先级登记表（对侧维度 → 锚点列表） =====
        Map<Identifier, List<BlockPos>> priorityByDim = new HashMap<>();
        for (TardisDoorBlockEntity door : activeDoors) {
            if (door.isRemoved() || !door.isOpen()) continue;
            BlockPos counterpart = door.getCounterpartPos();
            Identifier counterpartDim = door.getCounterpartDim();
            // 对侧维度未同步（旧存档 / 协议未到）→ 本轮不渲染该门。
            // 绝不回退到别的门的预载数据 —— 两门同画面 bug 的正主。
            if (counterpart == null || counterpartDim == null) continue;
            // 登记必须放在 portalLevelFor 判空【之前】：池里还没有这个维度的
            // 时候（穿门后转头，对侧数据刚开始流），恰恰是最需要优先级的时候。
            priorityByDim.computeIfAbsent(counterpartDim, k -> new ArrayList<>()).add(counterpart);
            ClientLevel prepared = StpClientState.portalLevelFor(counterpartDim);
            if (prepared == null) continue;
            StpClientState.keepAliveFor(counterpartDim);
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
            // per 条目重烘信号：一个维度的区块更新只触发指向它的门重烘
            int revision = StpClientState.chunkRevisionFor(counterpartDim);
            // per 门天光：每扇门的对侧维度昼夜独立推进
            float skyFactor = computeSkyFactor(prepared, StpClientState.dayTimeFor(counterpartDim));
            boolean inputChanged = entry.sourceLevel != prepared || !counterpart.equals(entry.anchor) || entry.facing != facing || !Objects.equals(entry.appearanceId, appearanceId) || !counterpartDim.equals(entry.counterpartDim);
            // skyFactor 变化不受 200ms 节流：dayTime 只在 prepare 重发/本地步进时更新。
            // 阈值 0.005 在黄昏时段约每 40-80 tick 触发一次重烘（雾色缓变，可接受）。
            // ===== 修改点 3：空 mesh 免 200ms 节流 =====
            // 首次空 build 会消耗 lastMeshRebuildMs；锚点区块落地后若还要等
            // 200ms 窗，门白等。空 level 上 build 很便宜（section 全空气直接跳
            // 过），每帧重试无负担；mesh 非空后恢复正常节流。
            boolean throttleOk = entry.mesh == null
                    || entry.mesh.isEmpty()
                    || nowMs - entry.lastMeshRebuildMs >= MESH_REBUILD_INTERVAL_MS;
            boolean contentChanged = (revision != entry.chunkRevision && throttleOk) || Math.abs(skyFactor - entry.lastSkyFactor) > 0.005f;
            if (entry.mesh == null || inputChanged || contentChanged) {
                entry.sourceLevel = prepared;
                entry.anchor = counterpart;
                entry.facing = facing;
                entry.appearanceId = appearanceId;
                entry.counterpartDim = counterpartDim;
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
                entry.hole = PortalDoorHole.extract(door.getBlockPos(), facing, bedrockOf(app, door.isExterior()));
                entry.remoteFacing = door.getCounterpartFacing();
                entry.remoteHole = PortalDoorHole.extract(
                        counterpart, entry.remoteFacing, bedrockOf(app, !door.isExterior()));
                holeRevision++;
            }
            if (entry.hole == null || entry.remoteHole == null || entry.mesh.isEmpty()) continue;
            entry.fadeAlpha = Mth.clamp(door.getFadeAlpha(), 0.0f, 1.0f);
            entry.skyFactor = skyFactor; // 帧级值：清屏色与活体层用本帧因子
            candidates.add(entry);
        }
        // ===== 修改点 2（续）：整表替换，没开门指向的维度自动失去优先级 =====
        StpClientState.setPriorityAnchors(priorityByDim);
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
            entry.quadSamplerNearest = ratioW >= 0.8f && ratioW <= 1.35f && ratioH >= 0.8f && ratioH <= 1.35f;
            if (doRenderToTarget(entry, camera)) {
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
        Vec3[] corners = {hole.tl(), hole.tr(), hole.br(), hole.bl()};

        // ===== 修复：近平面裁剪，取代旧的 w≤0 整体回退 =====
        final double eps = 0.05;
        double[] vx = new double[8], vy = new double[8], vw = new double[8];
        double[] cx = new double[4], cy = new double[4], cw = new double[4];
        Vector3f tmp = new Vector3f();
        for (int i = 0; i < 4; i++) {
            Vec3 c = corners[i];
            view.transformPosition(tmp.set((float) c.x, (float) c.y, (float) c.z));
            cx[i] = tmp.x;
            cy[i] = tmp.y;
            cw[i] = -tmp.z;                      // 透视除数 w = -z_view
        }
        int n = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) & 3;
            boolean inA = cw[i] >= eps, inB = cw[j] >= eps;
            if (inA) {
                vx[n] = cx[i]; vy[n] = cy[i]; vw[n] = cw[i];
                n++;
            }
            if (inA != inB) {                    // 边与近平面求交
                double t = (eps - cw[i]) / (cw[j] - cw[i]);
                vx[n] = cx[i] + (cx[j] - cx[i]) * t;
                vy[n] = cy[i] + (cy[j] - cy[i]) * t;
                vw[n] = eps;
                n++;
            }
        }
        if (n == 0) {
            // 整个 quad 在眼平面之后：GPU 什么都画不出来，尺寸无关紧要
            return new int[]{winW, winH, winW, winH};
        }
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        Vector4f p = new Vector4f();
        for (int i = 0; i < n; i++) {
            p.set((float) vx[i], (float) vy[i], (float) -vw[i], 1f);
            proj.transform(p);
            if (p.w <= 0f) continue;             // 裁剪后不会发生，纯防御
            float nx = p.x / p.w, ny = p.y / p.w;
            minX = Math.min(minX, nx);
            maxX = Math.max(maxX, nx);
            minY = Math.min(minY, ny);
            maxY = Math.max(maxY, ny);
        }

        // ===== 以下原样未动 =====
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

    public void requestInvalidate() {
        invalidateRequested = true;
    }

    private boolean doRenderToTarget(CacheEntry entry, CameraRenderState camera) {
        ClientLevel prepared = entry.sourceLevel;
        var target = entry.framebuffer.getTarget();
        PortalCamera portalCam = new PortalCamera(
                entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, effectiveEyePos(camera));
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
        // 实体列表每帧只取一次：prepare（pass 外）与 render（pass 内）复用同一份
        // 快照——修掉每门每帧两次 List.copyOf 全量拷贝，也保证两阶段遍历同一批
        // 实体（本帧中途注入的新实体下一帧才可见，无撕裂）。
        List<Entity> liveEntities =
                StpClientState.injectedEntitiesFor(prepared.dimension().identifier());
        PortalEntityRenderer.prepareLive(prepared, liveEntities, entry.anchor, camera, entry.skyFactor);

        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                RenderPassDescriptor.builder(() -> "Tardis Portal Offscreen")
                        .withColorAttachment(target.getColorTextureView(),
                                Optional.of(oppositeClearColor(prepared, BlockPos.containing(portalCam.position), entry.skyFactor)))
                        .withDepthAttachment(target.getDepthTextureView(), OptionalDouble.of(0.0))
                        .build())) {
            Minecraft.getInstance().gameRenderer.lighting().setupFor(Lighting.Entry.LEVEL);
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("Projection", projectionSlice);
            var transform = RenderSystem.getDynamicUniforms().writeTransform(
                    portalCam.viewMatrix, new Vector4f(1, 1, 1, 1), new Vector3f(), new Matrix4f());
            pass.setUniform("DynamicTransforms", transform);

            // ===== Pass 1：方块模型 =====
            var terrainSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            pass.setUniform("Sampler0", Minecraft.getInstance().getTextureManager()
                    .getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView(), terrainSampler);
            var lightSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            pass.setUniform("Sampler2", Minecraft.getInstance().gameRenderer.levelLightmap(), lightSampler);
            pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.CUTOUT_BLOCK));
            submitBlockMeshToPass(entry, pass);

            // ===== Pass 2..N：按 RenderType 分组的 BER 输出 =====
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
            // 纹理已由 pass 外的 prepareLive 预热，这里 prepare 全部命中缓存。
            PortalEntityRenderer.renderLive(prepared, liveEntities, entry.anchor, pass, camera, false, entry.skyFactor);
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
    private static Vector4f oppositeClearColor(ClientLevel level, BlockPos pos, float skyFactor) {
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
     * dayTime 来自 {@link StpClientState#dayTimeFor}（per 维度），由客户端每 tick
     * 本地步进，本函数随帧连续变化——昼夜压暗平滑推进。
     */
    private static float computeSkyFactor(ClientLevel prepared, long dayTime) {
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
            entry.meshBuffer = buildBlockMeshBuffer(entry.mesh, entry.skyFactor);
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
            buffer = buildTypeBuffer(rt, quads, entry.skyFactor);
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
    private static GpuBuffer buildBlockMeshBuffer(PortalMesh mesh, float skyFactor) {
        if (mesh.blockQuads().isEmpty()) return null;
        ByteBufferBuilder byteBuffer = new ByteBufferBuilder(mesh.blockQuads().size() * 4 * 32);
        try {
            BufferBuilder builder = new BufferBuilder(
                    byteBuffer, PrimitiveTopology.QUADS, DefaultVertexFormat.BLOCK);
            for (PortalMesh.Quad q : mesh.blockQuads()) {
                addBlockVertex(builder, q.a(), skyFactor);
                addBlockVertex(builder, q.b(), skyFactor);
                addBlockVertex(builder, q.c(), skyFactor);
                addBlockVertex(builder, q.d(), skyFactor);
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
     * 包内开放：PortalEntityRenderer 活体层每帧临时构建复用（带该门自己的 skyFactor）。
     */
    static GpuBuffer buildTypeBuffer(RenderType rt, List<PortalMesh.Quad> quads, float skyFactor) {
        ByteBufferBuilder byteBuffer = new ByteBufferBuilder(quads.size() * 4 * 64);
        try {
            BufferBuilder builder = new BufferBuilder(byteBuffer, PrimitiveTopology.QUADS, rt.format());
            for (PortalMesh.Quad q : quads) {
                addTypeVertex(builder, q.a(), skyFactor);
                addTypeVertex(builder, q.b(), skyFactor);
                addTypeVertex(builder, q.c(), skyFactor);
                addTypeVertex(builder, q.d(), skyFactor);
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

    private static void addBlockVertex(BufferBuilder builder, PortalMesh.Vertex v, float skyFactor) {
        builder.addVertex(v.x(), v.y(), v.z())
                .setColor(v.color())
                .setUv(v.u(), v.v())
                .setOverlay(OverlayTexture.NO_OVERLAY)
                .setLight(applySkyDimming(v.light(), skyFactor))
                .setNormal(v.nx(), v.ny(), v.nz());
    }

    /** 包内开放：活体层实体的 RT 组顶点走同一构建路径（含该门自己的天光压暗）。 */
    static void addTypeVertex(BufferBuilder builder, PortalMesh.Vertex v, float skyFactor) {
        builder.addVertex(v.x(), v.y(), v.z())
                .setColor(v.color())
                .setUv(v.u(), v.v())
                .setOverlay(v.overlay())
                .setLight(applySkyDimming(v.light(), skyFactor))
                .setNormal(v.nx(), v.ny(), v.nz());
    }

    /** 夜晚压暗烘进 sky nibble（位 20..23）；block nibble 不动。白天零开销直通。 */
    private static int applySkyDimming(int light, float skyFactor) {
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