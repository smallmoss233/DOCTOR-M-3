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
 * <h2>每帧渲染表与冻结纹理（本轮改动）</h2>
 * 可见门<b>全部上屏</b>；{@link #MAX_ACTIVE_PER_FRAME} 只是「FBO 刷新槽位数」：
 * 最近门钉扎一槽（贴脸门冻结最刺眼），其余槽位按饥饿度（久未刷新优先）分配。
 * 没轮到刷新的门沿用上帧 FBO 上屏（冻结显示）——存的 frustumProj/portalView
 * 与 FBO 内容自洽，UV 映射依旧正确，只有有界的视差滞后。首见门
 * {@code lastRenderMs = 0} 天然最饿 → 落地即渲（snapshot-on-sight）。
 * 缓存池<b>无容量上限</b>：唯一回收信号 = 时间（FBO 2s 空闲销毁、条目本体
 * {@link #RENDER_CACHE_IDLE_MS} 未上屏整条释放），LRU 驱逐/重建乒乓已删。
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
         * 本帧是否上屏——mask 与 quad 的唯一事实来源，两边不得各自剔除。
         * 含「冻结显示」：没轮到刷新 FBO、沿用上帧画面的门也算上屏。
         * 从未渲染过的门（framebuffer == null）不得置位。
         */
        boolean activeThisFrame;
        // ===== 本轮改动：渲染表与冻结纹理的两个新字段 =====
        /** 本帧 FBO 是否实际刷新（渲染表选中）。上屏但未刷新 = 冻结显示。 */
        boolean renderedThisFrame;
        /** 最近一次 FBO 实际刷新时刻——渲染表的饥饿时钟；0 = 从未渲染（首见最饿）。 */
        long lastRenderMs;

        // ===== 池化新增 =====
        /** 本门对侧维度（预加载数据源查询键）。null = 服务端未同步，本轮不渲染。 */
        Identifier counterpartDim;
        /** 本帧该门的天光压暗因子——per 门：不同门的对侧维度昼夜独立推进。 */
        float skyFactor = 1f;
        /** 活体层顶点缓冲，per RT 复用（旧版每组每帧 createBuffer+close，驱动级抖动源）。 */
        final Map<RenderType, GpuBuffer> liveBuffers = new HashMap<>();
        final Map<RenderType, Integer> liveBufferCaps = new HashMap<>();
        /** 最近一次实际上屏时刻——空闲 FBO 显存回收 + 闲置整条回收（去上限配套）依据。 */
        long lastActiveMs;
    }

    /**
     * FBO 尺寸每帧按门洞 quad 的主屏幕投影包围盒自适应（见 quadFootprintPx）：
     * 固定窗口大小在贴脸时被放大采样（糊的根因），自适应后可见区域恢复 1:1。
     * 量化步长 64 平滑走近时的锐度跳变，上限覆盖到约 0.3m 的 1:1，更近由穿门淡入接管。
     */
    private static final int FBO_MIN_DIM = 128;
    private static final int FBO_MAX_DIM = 4096;
    private static final int FBO_QUANTUM = 64;

    // ===== 本轮改动：语义变化 =====
    // 不再决定「哪些门能被看见」——可见门全部上屏（冻结纹理）。
    // 本常量只决定每帧实际刷新几个门的 FBO：1 槽钉扎最近门，其余按饥饿度分配。
    // 停滞上界 = ceil(可见门数 / 4) 帧，与门数线性、与帧预算无关。
    // 连带红利：prepareLive（实体提取，最贵一步）在 doRenderToTarget 里，
    // 自动被槽位闸住——4 次/帧封顶，与门数无关。
    private static final int MAX_ACTIVE_PER_FRAME = 4;
    private static final long MESH_REBUILD_INTERVAL_MS = 200L;

    // ===== 本轮改动：渲染缓存去上限（MAX_CACHED_PORTALS = 8 已删）=====
    // 可见门 > 8 时 LRU 每帧驱逐 12 条又立即重建：每帧 12 次全量
    // PortalMesher.build + 12 次 dispose，holeRevision 每帧 +12 连锁 mask
    // VBO 重传——数据池当年的驱逐/重建乒乓换了户口。改纯闲置回收：FBO 仍走
    // 2s 空闲销毁（显存大头），条目本体连续 60s 未上屏才整条释放。
    // 显存天然有界：FBO 按屏上足迹定尺寸，全部门足迹之和 ≤ 屏幕面积；
    // 网格 VBO 是 MB 级/门。
    private static final long RENDER_CACHE_IDLE_MS = 60_000L;

    // ===== 天光压暗 =====
    // lightmap 全局唯一、由玩家所在维度驱动（fixed_time 6000 的内饰恒为正午），
    // 对侧维度的 sky 区域会恒亮。压暗烘进顶点 sky nibble（曲线列内梯度健康，
    // 更小 nibble = 更暗采样点）；block nibble 不动，火把照常亮。清屏色同步乘
    // factor，否则夜晚地面暗、天际线仍白天色。
    // 池化：factor 是 per 门状态（CacheEntry.skyFactor），不再是全局单值——
    // 一扇门通向深夜主世界、另一扇通向正午内饰时两者必须互不影响。
    private static final float NIGHT_SKY_FACTOR = 0.25f;

    // ===== 本轮改动：removeEldestEntry override 已删（去上限）=====
    private final LinkedHashMap<DoorKey, CacheEntry> cache = new LinkedHashMap<>(16, 0.75f, true);
    /** 上屏洞集合指纹——冻结门进出集合不经过重烘，mask 靠它感知变化。 */
    private int lastDisplayedSig;

    private final Set<TardisDoorBlockEntity> activeDoors = ConcurrentHashMap.newKeySet();
    private volatile boolean invalidateRequested;
    private long holeRevision;
    public long holeRevision() { return holeRevision; }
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
        long sweepNow = System.currentTimeMillis();
        for (CacheEntry e : cache.values()) {
            e.activeThisFrame = false;
            e.renderedThisFrame = false;   // ===== 本轮改动：冻结显示的两位分离 =====
            // ===== 空闲显存回收 =====
            // FBO 是显存大头（窗口级 ≈ 20MB/门）。连续 ~2s 未上屏就释放，
            // 再用时重建（一次纹理分配）；网格 VBO 保留（重建贵得多）。
            if (e.framebuffer != null && sweepNow - e.lastActiveMs > 2000L) {
                e.framebuffer.destroy();
                e.framebuffer = null;
            }
        }
        cache.entrySet().removeIf(entry -> {
            DoorKey key = entry.getKey();
            if (!mc.level.dimension().equals(key.dimension())) {
                return dispose(entry.getValue());
            }
            BlockEntity be = mc.level.getBlockEntity(key.pos());
            boolean gone = !(be instanceof TardisDoorBlockEntity door) || door.isRemoved() || !door.isOpen();
            if (gone) return dispose(entry.getValue());
            // ===== 本轮改动：闲置整条回收（去上限配套，唯一回收信号 = 时间）=====
            return sweepNow - entry.getValue().lastActiveMs > RENDER_CACHE_IDLE_MS
                    && dispose(entry.getValue());
        });
        List<CacheEntry> candidates = new ArrayList<>(activeDoors.size());
        // ===== 锚点优先级登记表（对侧维度 → 锚点列表） =====
        Map<Identifier, List<BlockPos>> priorityByDim = new HashMap<>();

        // ===== 本轮改动：全帧重烘预算 =====
        // 洪泛期每门每 200ms 重烘（per 条目节流），20 门 = 100 烘/秒全落在
        // 渲染线程。全帧最多 1 次「纯内容」重烘；首烘与外观/锚点变化不受限
        // （正确性）。预算每帧重置：区块落地的门最坏等「可见门数」帧。
        int[] rebakeBudget = { 1 };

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
                entry.lastActiveMs = System.currentTimeMillis();   // ===== 本轮改动：闲置时钟从出生起算 =====
                cache.put(key, entry);
            }
            long nowMs = System.currentTimeMillis();
            // per 条目重烘信号：一个维度的区块更新只触发指向它的门重烘
            int revision = StpClientState.chunkRevisionFor(counterpartDim);
            // per 门天光：每扇门的对侧维度昼夜独立推进
            float skyFactor = computeSkyFactor(prepared, StpClientState.dayTimeFor(counterpartDim));
            boolean inputChanged = entry.sourceLevel != prepared || !counterpart.equals(entry.anchor)
                    || entry.facing != facing
                    || !Objects.equals(entry.appearanceId, appearanceId)
                    || !counterpartDim.equals(entry.counterpartDim);
            // skyFactor 变化不受 200ms 节流：dayTime 只在 prepare 重发/本地步进时更新。
            // 空 mesh 免节流：对侧区块未到时每帧重试（空 level 上 build 极便宜），
            // 锚点区块落地当帧就能出画面。
            boolean throttleOk = entry.mesh == null || entry.mesh.isEmpty()
                    || nowMs - entry.lastMeshRebuildMs >= MESH_REBUILD_INTERVAL_MS;
            boolean contentChanged = (revision != entry.chunkRevision && throttleOk)
                    || Math.abs(skyFactor - entry.lastSkyFactor) > 0.005f;
            // ===== 本轮改动：纯内容重烘吃全帧预算 =====
            boolean mustRebuild = entry.mesh == null || inputChanged;
            if (mustRebuild || (contentChanged && rebakeBudget[0] > 0)) {
                if (!mustRebuild) rebakeBudget[0]--;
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
        // ===== 锚点优先级整表替换，没开门指向的维度自动失去优先级 =====
        StpClientState.setPriorityAnchors(priorityByDim);
        activeDoors.clear();
        // ===== 可见性裁剪：屏外/身后的门直接出局，不占 MAX_ACTIVE_PER_FRAME 名额 =====
        // 裁剪含 near 平面：贴脸时伸到相机身后的门洞部分被精确切掉——
        // "角点落到眼平面后"的整个场景不复存在（旧 quadFootprintPx 的 w≤0 骤降分支被消灭）。
        Vec3 eyeEff = effectiveEyePos(camera);
        float[][] planes = screenPlanes(camera, eyeEff);
        Map<CacheEntry, List<Vec3>> polys = new IdentityHashMap<>();
        for (Iterator<CacheEntry> it = candidates.iterator(); it.hasNext(); ) {
            CacheEntry entry = it.next();
            List<Vec3> poly = clipHoleToScreen(entry.hole, planes);
            if (poly.size() < 3) {
                it.remove(); // 整门在屏外或身后：本帧连 offscreen 都不用渲
                continue;
            }
            polys.put(entry, poly);
        }

        // ===== 本轮改动：每帧渲染表 + 冻结纹理（替换旧 subList 截断）=====
        // 旧版 subList(0, MAX_ACTIVE_PER_FRAME) 把第 5 扇起的门整条扔掉 →
        // activeThisFrame 恒 false → 洞不打、quad 不画：20 门展厅 = 16 扇死门。
        // 现在：可见门全部上屏；槽位只决定谁刷新 FBO。1 槽钉扎最近门
        // （贴脸门冻结最刺眼），其余按饥饿度（lastRenderMs 最旧优先）。
        CacheEntry nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (CacheEntry e : candidates) {
            Vec3 c = e.hole.tl().add(e.hole.br()).scale(0.5);
            double d = c.subtract(camera.pos).lengthSqr();
            if (d < nearestDist) { nearestDist = d; nearest = e; }
        }
        Set<CacheEntry> toRender = Collections.newSetFromMap(new IdentityHashMap<>());
        if (nearest != null) toRender.add(nearest);
        List<CacheEntry> starving = new ArrayList<>(candidates);
        if (nearest != null) starving.remove(nearest);
        starving.sort(Comparator.comparingLong(e -> e.lastRenderMs));   // 0 = 首见最饿 → 落地即渲
        for (CacheEntry e : starving) {
            if (toRender.size() >= MAX_ACTIVE_PER_FRAME) break;
            toRender.add(e);
        }
        for (CacheEntry entry : candidates) {
            List<Vec3> poly = polys.get(entry);
            if (poly == null) continue;
            if (toRender.contains(entry)) {
                // FBO 延后到裁剪之后创建：屏外的门不占显存
                if (entry.framebuffer == null) {
                    entry.framebuffer = new PortalCamera.Framebuffer();
                }
                // 需求 = σ(可见多边形 ∪ 钉扎矩形 R) 的屏幕包围盒，天然 ≤ 窗口
                int[] fbo = visibleFootprintPx(entry, poly, camera);
                entry.framebuffer.resize(fbo[0], fbo[1]);   // 只有真刷新允许 resize
                // ratio 用【实际】FBO 尺寸算（含 ×1.3 预占），采样器判断才准
                float ratioW = fbo[2] > 0 ? (float) entry.framebuffer.width() / fbo[2] : 1f;
                float ratioH = fbo[3] > 0 ? (float) entry.framebuffer.height() / fbo[3] : 1f;
                // 密度恒≈1：NEAREST 全程（消亚像素重采样软化）；仅明显过采样（远处小门）才 LINEAR
                entry.quadSamplerNearest = ratioW <= 1.35f && ratioH <= 1.35f;
                if (doRenderToTarget(entry, camera, poly, eyeEff)) {
                    entry.renderedThisFrame = true;
                    entry.lastRenderMs = System.currentTimeMillis();
                }
            }
            // 上屏 = 本帧刷新成功，或冻结显示（有上帧画面可沿用）。
            // 冻结门绝不 resize FBO——TextureTarget.resize 销毁重建，画面蒸发变黑洞。
            if (entry.renderedThisFrame || (entry.framebuffer != null && entry.lastRenderMs > 0)) {
                entry.activeThisFrame = true;
                entry.lastActiveMs = sweepNow;  // 冻结显示也算在用：2s FBO 清扫不许收走正上屏的门
            }
        }
        // ===== 冻结显示配套：上屏洞集合变化必须 bump holeRevision =====
        // 旧版洞只打在真渲染的门上，集合变化必经重烘/销毁（都 bump）；现在
        // 冻结门也打洞，进出集合没人 bump → mask 拿旧集合 → quad 被地形挡死。
        // 用求和而非有序折叠：LinkedHashMap 是访问序迭代，玩家扫视顺序一变
        // 迭代序就变，有序折叠会把同一集合算出不同指纹 → 每帧空转 bump。
        // 顺带治好淡入跨过 0.999 那帧 mask 滞后的老暗病。
        int displayedSig = 0;
        for (CacheEntry e : cache.values()) {
            if (e.activeThisFrame && e.hole != null && e.fadeAlpha >= 0.999f) {
                displayedSig += e.hole.hashCode();
            }
        }
        if (displayedSig != lastDisplayedSig) { lastDisplayedSig = displayedSig; holeRevision++; }
    }

    /**
     * 主相机屏幕棱锥的 5 个半空间（世界坐标，inside ≥ 0）：四侧各带 10% 边距
     * （盖疾跑 FOV 的视角增宽）+ near=0.05（与投影一致）。每帧一次，全部门共用。
     * 平面从视空间旋转到世界空间：value = n_v·(R·p − R·eye) + c = (Rᵀn_v)·p + (c − n_w·eye)。
     */
    private static float[][] screenPlanes(CameraRenderState camera, Vec3 eyeEff) {
        var mc = Minecraft.getInstance();
        int winW = Math.max(1, mc.getWindow().getWidth());
        int winH = Math.max(1, mc.getWindow().getHeight());
        float t = (float) Math.tan(Math.toRadians(mc.options.fov().get().floatValue()) * 0.5) * 1.1f;
        float ta = t * winW / winH;
        float[][] viewPlanes = {
                { 1, 0, -ta, 0 },   // 左缘：x ≥ z·ta
                { -1, 0, -ta, 0 },  // 右缘
                { 0, 1, -t, 0 },    // 下缘
                { 0, -1, -t, 0 },   // 上缘
                { 0, 0, -1, -0.05f } // near
        };
        Matrix4f rotT = new Matrix4f(camera.viewRotationMatrix).transpose();
        Vector3f n = new Vector3f();
        float[][] out = new float[5][4];
        for (int i = 0; i < 5; i++) {
            float[] vp = viewPlanes[i];
            rotT.transformPosition(n.set(vp[0], vp[1], vp[2]));
            out[i][0] = n.x;
            out[i][1] = n.y;
            out[i][2] = n.z;
            out[i][3] = vp[3] - (n.x * (float) eyeEff.x + n.y * (float) eyeEff.y + n.z * (float) eyeEff.z);
        }
        return out;
    }

    private static float planeValue(float[] pl, Vec3 p) {
        return (float) (pl[0] * p.x + pl[1] * p.y + pl[2] * p.z) + pl[3];
    }

    /**
     * 门洞四角裁进屏幕棱锥（Sutherland–Hodgman，凸多边形 × 半空间，≤9 顶点）。
     * 返回空 = 整扇门在屏外或身后——本帧连 offscreen 都不用渲。
     * 裁剪含 near：贴脸时伸到相机身后的部分被精确切掉，"角点落到眼平面后"
     * 不复存在（上轮 w≤0 骤降的整个场景被消除）。
     */
    private static List<Vec3> clipHoleToScreen(PortalDoorHole.DoorHole hole, float[][] planes) {
        List<Vec3> poly = new ArrayList<>(8);
        poly.add(hole.tl());
        poly.add(hole.tr());
        poly.add(hole.br());
        poly.add(hole.bl());
        for (float[] pl : planes) {
            if (poly.size() < 3) break;
            List<Vec3> out = new ArrayList<>(8);
            int s = poly.size();
            Vec3 a = poly.get(s - 1);
            float fa = planeValue(pl, a);
            for (int i = 0; i < s; i++) {
                Vec3 b = poly.get(i);
                float fb = planeValue(pl, b);
                if (fb >= 0f) {
                    if (fa < 0f) out.add(a.add(b.subtract(a).scale(fa / (fa - fb))));
                    out.add(b);
                } else if (fa >= 0f) {
                    out.add(a.add(b.subtract(a).scale(fa / (fa - fb))));
                }
                a = b;
                fa = fb;
            }
            poly = out;
        }
        return poly;
    }

    /**
     * FBO 需求尺寸 = σ(poly) ∪ σ(R) 的屏幕包围盒，夹在 [MIN, 窗口]。
     * R = poly 在门坐标（右/上轴）的包围矩形 = 视锥实际钉扎范围（见 Frustum 多边形
     * 构造器注释）；按 σ(R) 定尺寸，屏上密度恒≈1。上限天然 = 窗口——4096 尖峰消失。
     */
    private static int[] visibleFootprintPx(CacheEntry entry, List<Vec3> poly, CameraRenderState camera) {
        var mc = Minecraft.getInstance();
        int winW = Math.max(1, mc.getWindow().getWidth());
        int winH = Math.max(1, mc.getWindow().getHeight());
        Matrix4f proj = new Matrix4f().perspective(
                (float) Math.toRadians(mc.options.fov().get().floatValue()),
                (float) winW / winH, 0.05f, 1000f);
        Vec3 eyeEff = effectiveEyePos(camera);
        Matrix4f view = new Matrix4f(camera.viewRotationMatrix);
        view.translate(-(float) eyeEff.x, -(float) eyeEff.y, -(float) eyeEff.z);
        // R：poly 在门坐标的包围矩形（hole 是 rA/up 上的矩形，poly ⊆ hole → R ⊆ hole）
        Direction facing = entry.facing;
        Vec3 rA = new Vec3(facing.getClockWise().getStepX(), 0, facing.getClockWise().getStepZ());
        Vec3 center = entry.hole.tl().add(entry.hole.tr()).add(entry.hole.br()).add(entry.hole.bl()).scale(0.25);
        double uMin = Double.MAX_VALUE, uMax = -Double.MAX_VALUE;
        double vMin = Double.MAX_VALUE, vMax = -Double.MAX_VALUE;
        for (Vec3 p : poly) {
            Vec3 rel = p.subtract(center);
            uMin = Math.min(uMin, rel.dot(rA));
            uMax = Math.max(uMax, rel.dot(rA));
            vMin = Math.min(vMin, rel.y);
            vMax = Math.max(vMax, rel.y);
        }
        float[] bb = {Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        Vector3f v3 = new Vector3f();
        Vector4f p4 = new Vector4f();
        for (Vec3 p : poly) {
            // 裁剪保证在屏内 + near 前，直接投影
            projectInto(bb, p, view, proj, v3, p4);
        }
        for (double[] uv : new double[][]{{uMin, vMin}, {uMax, vMin}, {uMax, vMax}, {uMin, vMax}}) {
            // R 四角可能落到 near 后（包围盒松弛），projectInto 内部过滤
            projectInto(bb, center.add(rA.scale(uv[0])).add(0, uv[1], 0), view, proj, v3, p4);
        }
        int needW = Math.round((bb[2] - bb[0]) * 0.5f * winW);
        int needH = Math.round((bb[3] - bb[1]) * 0.5f * winH);
        return new int[]{clampFboDim(needW, winW), clampFboDim(needH, winH), needW, needH};
    }

    private static void projectInto(float[] bb, Vec3 p, Matrix4f view, Matrix4f proj, Vector3f v3, Vector4f p4) {
        view.transformPosition(v3.set((float) p.x, (float) p.y, (float) p.z));
        if (-v3.z <= 0.05f) return;
        p4.set(v3.x, v3.y, v3.z, 1f);
        proj.transform(p4);
        if (p4.w <= 0f) return;
        float nx = p4.x / p4.w, ny = p4.y / p4.w;
        bb[0] = Math.min(bb[0], nx);
        bb[2] = Math.max(bb[2], nx);
        bb[1] = Math.min(bb[1], ny);
        bb[3] = Math.max(bb[3], ny);
    }

    /** 夹在 [MIN, min(窗口, 4096)]：可见性裁剪后需求天然 ≤ 窗口，4096 只是绝对保险。 */
    private static int clampFboDim(int px, int windowDim) {
        int q = ((px + FBO_QUANTUM - 1) / FBO_QUANTUM) * FBO_QUANTUM;
        return Math.max(FBO_MIN_DIM, Math.min(Math.min(FBO_MAX_DIM, windowDim), q));
    }

    private static TardisAsset.Bedrock bedrockOf(TardisAppearance app, boolean exteriorSide) {
        if (app == null) return null;
        TardisAsset a = exteriorSide ? app.exterior() : app.interior();
        return a instanceof TardisAsset.Bedrock b ? b : null;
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
        entry.liveBuffers.values().forEach(PortalViewManager::closeQuietly);
        entry.liveBuffers.clear();
        entry.liveBufferCaps.clear();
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

    private boolean doRenderToTarget(CacheEntry entry, CameraRenderState camera, List<Vec3> localPoly, Vec3 eyeEff) {
        ClientLevel prepared = entry.sourceLevel;
        var target = entry.framebuffer.getTarget();
        PortalCamera portalCam = new PortalCamera(
                entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, eyeEff);
        // 可见多边形穿门映射到对侧门平面——视锥只钉这片，而不是整个门洞
        List<Vec3> remotePoly = new ArrayList<>(localPoly.size());
        for (Vec3 p : localPoly) {
            remotePoly.add(PortalCamera.mapThroughPortal(
                    entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, p));
        }
        PortalCamera.Frustum frustum = new PortalCamera.Frustum(portalCam, remotePoly, entry.remoteHole, camera.depthFar);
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
        // 活体层：pass 外【一次】提取+捕获（旧版 prepare/render 各提取一遍，
        // extractEntity 是实体路径最贵的一步），渲染阶段直接消费捕获结果
        List<Entity> liveEntities = StpClientState.injectedEntitiesFor(prepared.dimension().identifier());
        Map<RenderType, List<PortalMesh.Quad>> liveQuads = PortalEntityRenderer.prepareLive(prepared, liveEntities, entry.anchor, camera);
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                RenderPassDescriptor.builder(() -> "Tardis Portal Offscreen")
                        .withColorAttachment(target.getColorTextureView(), Optional.of(oppositeClearColor(prepared, BlockPos.containing(portalCam.position), entry.skyFactor)))
                        .withDepthAttachment(target.getDepthTextureView(), OptionalDouble.of(0.0))
                        .build())) {
            Minecraft.getInstance().gameRenderer.lighting().setupFor(Lighting.Entry.LEVEL);
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("Projection", projectionSlice);
            var transform = RenderSystem.getDynamicUniforms().writeTransform(
                    portalCam.viewMatrix, new Vector4f(1, 1, 1, 1), new Vector3f(), new Matrix4f());
            pass.setUniform("DynamicTransforms", transform);
            // Pass 1：方块模型（原样）
            var terrainSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            pass.setUniform("Sampler0", Minecraft.getInstance().getTextureManager()
                    .getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView(), terrainSampler);
            var lightSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            pass.setUniform("Sampler2", Minecraft.getInstance().gameRenderer.levelLightmap(), lightSampler);
            pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.CUTOUT_BLOCK));
            submitBlockMeshToPass(entry, pass);
            // Pass 2..N：BER 分组（原样）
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
            // 活体层：消费 pass 外的捕获结果（缓冲 per 门 per RT 复用）
            PortalEntityRenderer.renderLive(liveQuads, pass, entry.skyFactor, entry.liveBuffers, entry.liveBufferCaps);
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
     * 冻结显示的门沿用上帧 frustumProj/portalView——与上帧 FBO 内容自洽，
     * UV 映射依旧正确（有界的视差滞后，无撕裂）。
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
            if (entry.quadBuffer == null || entry.quadHole != entry.hole || quadAlphaOf(entry) != entry.lastQuadAlpha || uvsChanged(uvs, entry.lastQuadUvs)) {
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
     * mask 消费的本帧孔洞集合：只含 activeThisFrame（与 quad 同源，含冻结显示门）；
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