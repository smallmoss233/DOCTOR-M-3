package doctor_m.client.stp;

import doctor_m.client.mixin.ClientPacketListenerAccessor;
import doctor_m.stp.StpConfig;
import doctor_m.stp.StpPackets;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.storage.TagValueInput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * STP 客户端状态机：prepare（预构建 ClientLevel + 灌区块/光照/实体）
 * → 换场（Mixin 把预构建实例换入，抑制加载界面）→ 复用后失效。
 *
 * <h2>光照落库链条（对齐原版 handleLevelChunkWithLight，缺一即黑/错光）</h2>
 * replaceWithPacketData 写方块 → queueSectionData <b>入队</b>（非落库）→
 * updateSectionStatus 登记 section 非空（漏了引擎当空跳过）→ setLightEnabled →
 * runLightUpdates 泵干队列（预构建 level 休眠，没人替你泵）。
 *
 * <h2>实体快照生命周期</h2>
 * 注入的实体引用记入 {@link #INJECTED_ENTITIES}：清空/重注入/交接时按列表
 * 删除（ClientLevel 的实体管理器是 protected，没有公开的全量遍历入口）。
 * 门户烘焙的数据源也是这个列表（{@link #injectedEntities()}）——刻意绕开
 * {@code entitiesForRendering()}：那条路径受实体管理器 chunk 状态门控，
 * 状态提升由 tick() 驱动的队列推进，prepared level 休眠永不 tick，被 defer
 * 的实体永不转正（概率性不渲染的根因之一）。
 * 交接（consumePreparedLevel）前把注入实体清掉——原版追踪系统会重新
 * AddEntity，保留快照实体会与同 UUID 的包产生重复。
 */
public final class StpClientState {

    private static final Logger LOGGER = LoggerFactory.getLogger("doctor_m/STP");

    private StpClientState() {}

    // ============================================================
    // 预构建实例
    // ============================================================

    private static final class Prepared {
        final UUID sessionId;
        final ResourceKey<Level> dimension;
        final ResourceKey<DimensionType> dimensionType;
        final ClientLevel level;
        final ClientLevel.ClientLevelData levelData;
        long createdAtMs;

        /**
         * 对侧维度 dayTime 快照；-1 = 未同步（按白天处理）。lightmap 由玩家所在
         * 维度驱动，prepared level 自身时间救不了场，渲染端拿它算昼夜压暗。
         * volatile：网络线程写 / 渲染线程读。
         */
        volatile long dayTime = -1;

        Prepared(UUID sessionId, ResourceKey<Level> dimension, ResourceKey<DimensionType> dimensionType,
                 ClientLevel level, ClientLevel.ClientLevelData levelData) {
            this.sessionId = sessionId;
            this.dimension = dimension;
            this.dimensionType = dimensionType;
            this.level = level;
            this.levelData = levelData;
            this.createdAtMs = System.currentTimeMillis();
        }

        boolean isExpired(long nowMs) {
            return nowMs - createdAtMs > StpConfig.PREPARE_TIMEOUT_MS;
        }

        /** 门户渲染仍在使用时刷新时间戳，避免被过期逻辑清掉。 */
        void touch() {
            this.createdAtMs = System.currentTimeMillis();
        }
    }

    /**
     * 当前预构建的对侧 ClientLevel（不消费）。对偶不变量："prepared 就是对面"。
     * null = 无可用对侧数据（未接近/已消费/已过期），门户隐藏。
     */
    public static ClientLevel portalLevel() {
        Prepared p = prepared;
        return p == null ? null : p.level;
    }

    /** 对侧维度 dayTime 快照；-1 = 未同步。新鲜度取决于服务端重发 prepare 频率。 */
    public static long portalDayTime() {
        Prepared p = prepared;
        return p == null ? -1 : p.dayTime;
    }

    private static volatile Prepared prepared = null;
    private static volatile boolean suppressNextLoading = false;
    private static volatile boolean skipLoadingThisRespawn = false;

    // ============================================================
    // prepare 包
    // ============================================================

    public static void onPrepare(StpPackets.StpPrepareS2C payload) {
        Prepared current = prepared;
        boolean reusable = current != null
                && !current.isExpired(System.currentTimeMillis())
                && payload.sessionId().equals(current.sessionId)
                && payload.dimensionId().equals(current.dimension.identifier())
                && payload.dimensionTypeId().equals(current.dimensionType.identifier());

        if (reusable) {
            // level 可复用，时间快照不能——漏了则首拍后时间冻结
            current.dayTime = payload.dayTime();
            StpConfig.debug("prepare: reusing prepared level for {}", payload.dimensionId());
        } else {
            prepared = null;
            if (!build(payload)) {
                suppressNextLoading = false; // 构建失败绝不能吞加载界面
                return;
            }
        }

        if (payload.enterNow()) {
            suppressNextLoading = prepared != null;
            StpConfig.debug("prepare: enterNow for {}, suppressLoading={}",
                    payload.dimensionId(), suppressNextLoading);
        }
    }

    private static boolean build(StpPackets.StpPrepareS2C payload) {
        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener conn = mc.getConnection();
        if (conn == null) return false;

        var dimTypeReg = conn.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE);
        ResourceKey<DimensionType> dimTypeKey =
                ResourceKey.create(Registries.DIMENSION_TYPE, payload.dimensionTypeId());
        var holderOpt = dimTypeReg.get(dimTypeKey);
        if (holderOpt.isEmpty()) {
            StpConfig.warn("dimension type {} not found; cannot prebuild", payload.dimensionTypeId());
            return false;
        }
        ResourceKey<Level> dimKey = ResourceKey.create(Registries.DIMENSION, payload.dimensionId());

        ClientLevel.ClientLevelData levelData = new ClientLevel.ClientLevelData(
                mc.level != null ? mc.level.getDifficulty() : Difficulty.NORMAL, false, false);
        int chunkRadius = ((ClientPacketListenerAccessor) conn).doctor_m$getServerChunkRadius();
        int simDist = ((ClientPacketListenerAccessor) conn).doctor_m$getServerSimulationDistance();

        try {
            ClientLevel level = new ClientLevel(conn, levelData, dimKey, holderOpt.get(),
                    chunkRadius, simDist, mc.levelExtractor, false,
                    payload.biomeZoomSeed(), payload.seaLevel());
            prepared = new Prepared(payload.sessionId(), dimKey, dimTypeKey, level, levelData);
            prepared.dayTime = payload.dayTime();
            INJECTED_ENTITIES.clear(); // 新 level，旧实体引用作废
            lastAppliedEntityCount = -1;
            StpConfig.debug("prebuilt ClientLevel for {} (chunkRadius={}, simDist={}, dayTime={})",
                    payload.dimensionId(), chunkRadius, simDist, prepared.dayTime);
            return true;
        } catch (Throwable t) {
            StpConfig.warn("prebuilding ClientLevel for {} failed: {}",
                    payload.dimensionId(), t.toString());
            return false;
        }
    }

    // ============================================================
    // 区块数据
    // ============================================================

    private record PendingChunk(int x, int z, ClientboundLevelChunkPacketData data,
                                ClientboundLightUpdatePacketData light) {}

    /**
     * 反序列化在网络线程，写入 ClientChunkCache/光照引擎必须回主线程；
     * 一帧写几百个正是"传送瞬间卡顿"。按预算摊帧。上限丢弃最旧的。
     */
    private static final ConcurrentLinkedQueue<PendingChunk> PENDING = new ConcurrentLinkedQueue<>();

    /** 已写入预构建 level 的区块版本号；渲染端按它决定是否重烘门户网格。 */
    private static volatile int chunkRevision;

    public static int chunkRevision() {
        return chunkRevision;
    }

    /** 网络线程调用：解码区块包并排队。 */
    public static void onChunkData(StpPackets.StpChunkS2C payload) {
        Prepared target = prepared;
        if (target == null || target.isExpired(System.currentTimeMillis())) return;
        if (!target.dimension.identifier().equals(payload.dimensionId())) return;

        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener conn = mc.getConnection();
        if (conn == null) return;

        try {
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(
                    Unpooled.wrappedBuffer(payload.packetData()), conn.registryAccess());
            ClientboundLevelChunkWithLightPacket pkt =
                    ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
            while (PENDING.size() >= StpConfig.CLIENT_QUEUE_LIMIT) {
                PENDING.poll();
            }
            PENDING.add(new PendingChunk(pkt.x(), pkt.z(), pkt.chunkData(), pkt.lightData()));
        } catch (Throwable t) {
            StpConfig.warn("decoding chunk {}/{} failed: {}", payload.chunkX(), payload.chunkZ(), t.toString());
        }
    }

    // ============================================================
    // 实体快照
    // ============================================================

    private record PendingEntities(CompoundTag root) {}

    private static final ConcurrentLinkedQueue<PendingEntities> PENDING_ENTITIES = new ConcurrentLinkedQueue<>();

    /**
     * 客户端侧自分配实体 id。实体 id 是运行时概念（原版由 AddEntity 包赋值），
     * NBT 不含 id，重建的实体必须自己赋。计数器起点远超服务器实际分配规模；
     * 且注入实体只存在于隔离的 prepared level，交接前全部移除，与真实
     * id 空间无交集。
     */
    private static final java.util.concurrent.atomic.AtomicInteger SNAPSHOT_ENTITY_IDS =
            new java.util.concurrent.atomic.AtomicInteger(1 << 30);

    /**
     * 已注入 prepared level 的实体引用。应用快照（清旧 + 注新）、重建 level、
     * 交接、全局 clear 四个时机都要维护。单 prepared level 生命周期内有效。
     * 同时是门户烘焙的权威数据源（见 {@link #injectedEntities()}）。
     */
    private static final List<Entity> INJECTED_ENTITIES = new ArrayList<>();

    /** 上次注入实体数；仅数量变化时打日志，同数快照重推不刷屏。 */
    private static int lastAppliedEntityCount = -1;

    /**
     * 已注入实体的只读快照（门户烘焙数据源）。刻意不走
     * {@code entitiesForRendering()}：那条路径受实体管理器 chunk 状态门控，
     * 状态提升由 tick() 驱动的队列完成——prepared level 休眠永不 tick，
     * 被 defer 的实体永不转正、永不进渲染列表（概率性不渲染的根因之一）。
     * 注入列表是我们自己记的权威数据，与原版簿记完全解耦；实体全撤走时
     * 返回空列表，"空快照 = 清空实体"的语义经此通道依然成立。
     */
    public static List<Entity> injectedEntities() {
        return List.copyOf(INJECTED_ENTITIES);
    }

    /** 网络线程调用：解码实体快照 NBT，排队等主线程注入。 */
    public static void onEntitySnapshot(StpPackets.StpEntitiesS2C payload) {
        Prepared target = prepared;
        if (target == null || target.isExpired(System.currentTimeMillis())) return;
        if (!target.dimension.identifier().equals(payload.dimensionId())) return;
        try {
            CompoundTag root = NbtIo.readCompressed(
                    new ByteArrayInputStream(payload.nbtData()), NbtAccounter.unlimitedHeap());
            PENDING_ENTITIES.add(new PendingEntities(root));
        } catch (Throwable t) {
            StpConfig.warn("decoding entity snapshot failed: {}", t.toString());
        }
    }

    /**
     * 实体快照注入：先清后加（幂等），完成后 bump chunkRevision 触发门户重烘。
     * 逐实体 try——单个坏实体只跳过，不崩客户端。
     */
    private static void applyEntitySnapshot(ClientLevel level, CompoundTag root) {
        // 清旧：按注入记录删除（实体管理器 protected，无公开全量遍历入口）
        for (Entity e : INJECTED_ENTITIES) {
            level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
        }
        INJECTED_ENTITIES.clear();

        List<Entity> loaded = new ArrayList<>();
        try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(LOGGER)) {
            var input = TagValueInput.create(reporter, level.registryAccess(), root);
            var list = input.childrenListOrEmpty("Entities");
            EntityType.loadEntitiesRecursive(list, level, EntitySpawnReason.LOAD).forEach(loaded::add);
        } catch (Throwable t) {
            StpConfig.warn("applying entity snapshot failed: {}", t.toString());
            return;
        }

        for (Entity e : loaded) {
            try {
                registerWithPassengers(level, e);
            } catch (Throwable t) {
                StpConfig.warn("registering snapshot entity {} failed: {}", e.getType(), t.toString());
            }
        }
        if (loaded.size() != lastAppliedEntityCount) {
            lastAppliedEntityCount = loaded.size();
            StpConfig.debug("entity snapshot applied: {} roots", loaded.size());
        }

        chunkRevision++;
    }

    /**
     * 赋 id 后注册。loadEntitiesRecursive 只返回根实体——嵌套乘客（如蜘蛛骑士）
     * 已挂好 riding 关系但不入 level，需递归补注册。
     */
    private static void registerWithPassengers(ClientLevel level, Entity entity) {
        entity.setId(SNAPSHOT_ENTITY_IDS.incrementAndGet());
        level.addEntity(entity);
        INJECTED_ENTITIES.add(entity);
        for (Entity passenger : entity.getPassengers()) {
            registerWithPassengers(level, passenger);
        }
    }

    // ============================================================
    // 主线程 tick
    // ============================================================

    /** 光照引擎尚有积压任务时置位；终态翻回 false 并 bump 一次 revision。 */
    private static volatile boolean lightPumpDirty;

    /** 每 tick 限量写入区块 + 注入实体 + 泵送光照。 */
    public static void tick() {
        if (PENDING.isEmpty() && PENDING_ENTITIES.isEmpty() && !lightPumpDirty) return;

        Prepared target = prepared;
        if (target == null) {
            PENDING.clear();
            PENDING_ENTITIES.clear();
            lightPumpDirty = false;
            return;
        }
        if (target.isExpired(System.currentTimeMillis())) {
            PENDING.clear();
            PENDING_ENTITIES.clear();
            lightPumpDirty = false;
            return;
        }

        int applied = 0;
        PendingChunk chunk;
        while (applied < StpConfig.CLIENT_APPLY_PER_TICK && (chunk = PENDING.poll()) != null) {
            try {
                target.level.getChunkSource().replaceWithPacketData(chunk.x(), chunk.z(), chunk.data());
                applyLight(target.level, chunk.light(), chunk.x(), chunk.z());
                enableChunkLight(target.level, chunk.x(), chunk.z());
            } catch (Throwable t) {
                StpConfig.warn("applying chunk {}/{} failed: {}", chunk.x(), chunk.z(), t.toString());
            }
            applied++;
            chunkRevision++;
        }

        // 实体延迟到 chunk 队列排空后注入：PersistentEntitySectionManager 要求
        // 所在 chunk 达到 ENTITY_LOADED 才把实体转 visible，而 prepared level
        // 休眠、无 chunk tick 推动状态机——chunk 未就绪时注入的实体可能被 defer。
        // 快照是全量清空重注语义，排空后只应用最新一份，排队期间的中间份直接跳过。
        if (PENDING.isEmpty()) {
            PendingEntities entities;
            PendingEntities latest = null;
            while ((entities = PENDING_ENTITIES.poll()) != null) {
                latest = entities;
            }
            if (latest != null) {
                applyEntitySnapshot(target.level, latest.root());
            }
        }

        lightPump(target.level);
    }

    /**
     * 渐进泵送光照引擎。预构建 level 休眠没人泵队列，必须手动；按预算跨 tick
     * 排空（单帧到底会卡主线程，单次截断会让跨界传播停在半途）。排空那一刻
     * bump 一次 revision——之前是半成品光照，这次才是终态，门户按终态重烘。
     */
    private static void lightPump(ClientLevel level) {
        LevelLightEngine engine = level.getChunkSource().getLightEngine();
        for (int i = 0; i < 64; i++) {
            if (engine.runLightUpdates() <= 0) {
                if (lightPumpDirty) {
                    lightPumpDirty = false;
                    chunkRevision++;
                }
                return;
            }
        }
        lightPumpDirty = true;
    }

    /**
     * 原版 {@code enableChunkLight} 等价物：登记各 section 非空状态 + 相邻一圈
     * 标脏。漏了这步光照引擎把 section 当空处理，传播整体跳过。
     */
    private static void enableChunkLight(ClientLevel level, int x, int z) {
        LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        LevelChunk chunk = level.getChunkSource().getChunk(x, z, false);
        if (chunk == null) return;

        LevelChunkSection[] sections = chunk.getSections();
        ChunkPos chunkPos = new ChunkPos(x, z);
        for (int sectionIndex = 0; sectionIndex < sections.length; ++sectionIndex) {
            int sectionY = level.getSectionYFromSectionIndex(sectionIndex);
            lightEngine.updateSectionStatus(
                    SectionPos.of(chunkPos, sectionY), sections[sectionIndex].hasOnlyAir());
        }
        level.setSectionRangeDirty(x - 1, level.getMinSectionY(), z - 1,
                x + 1, level.getMaxSectionY(), z + 1);
    }

    /**
     * 光照写入，照原版 {@code applyLightData}：逐层写天空/方块光，空层标记空，
     * 最后开传播。数据此刻只是<b>入队</b>，真正落库由 {@link #lightPump} 完成。
     */
    private static void applyLight(ClientLevel level, ClientboundLightUpdatePacketData light, int x, int z) {
        if (light == null) return;
        LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        ChunkPos chunkPos = new ChunkPos(x, z);
        applyLightLayer(lightEngine, LightLayer.SKY, chunkPos,
                light.skyYMask(), light.emptySkyYMask(), light.skyUpdates());
        applyLightLayer(lightEngine, LightLayer.BLOCK, chunkPos,
                light.blockYMask(), light.emptyBlockYMask(), light.blockUpdates());
        lightEngine.setLightEnabled(chunkPos, true);
    }

    /**
     * 写入单层光照（对应原版 readSectionList）。
     *
     * <p><b>坐标语义（防回归）</b>：必须用 {@code SectionPos.of(ChunkPos, sectionY)}
     * ——按区块坐标直接打包。不能传区块坐标给 {@code SectionPos.of(x, y, z)}
     * （那是世界坐标，内部 x/z 各 >>4），否则所有区块的光照错位堆进原点附近。
     * Y = getMinLightSection() + bitset 位索引。
     */
    private static void applyLightLayer(LevelLightEngine engine, LightLayer layer, ChunkPos pos,
                                        BitSet filledMask, BitSet emptyMask, List<byte[]> updates) {
        if (filledMask == null || emptyMask == null || updates == null) return;
        int minLightSection = engine.getMinLightSection();
        int index = 0;
        for (int y = filledMask.nextSetBit(0); y >= 0; y = filledMask.nextSetBit(y + 1)) {
            if (index >= updates.size()) break;
            byte[] data = updates.get(index++);
            // clone 防上游 buffer 复用改数据；空层用非 null 空 DataLayer
            engine.queueSectionData(layer, SectionPos.of(pos, y + minLightSection),
                    new DataLayer(data.clone()));
        }
        for (int y = emptyMask.nextSetBit(0); y >= 0; y = emptyMask.nextSetBit(y + 1)) {
            engine.queueSectionData(layer, SectionPos.of(pos, y + minLightSection), new DataLayer());
        }
    }

    // ============================================================
    // 换场（供 Mixin 调用）
    // ============================================================

    /**
     * 取出与目标维度匹配的预构建 level 并立即失效。维度不一致就丢弃并返回
     * null 让原版照常新建——宁可多一次正常加载，也不能换错世界。
     *
     * <p>交接前清掉注入实体：原版追踪系统会为视野内实体重新 AddEntity，
     * 保留快照实体会与同 UUID 的包重复。门户渲染发生在交接前，不受影响。
     */
    public static ClientLevel consumePreparedLevel(ResourceKey<Level> requestedDimension) {
        Prepared p = prepared;
        if (p == null) return null;
        if (p.isExpired(System.currentTimeMillis())) {
            StpConfig.debug("prepared level for {} expired, discarded", p.dimension.identifier());
            prepared = null;
            INJECTED_ENTITIES.clear();
            return null;
        }
        if (requestedDimension != null && !requestedDimension.equals(p.dimension)) {
            StpConfig.warn("prepared level is for {} but respawn wants {}; discarding prepared data",
                    p.dimension.identifier(), requestedDimension.identifier());
            prepared = null;
            INJECTED_ENTITIES.clear();
            return null;
        }

        for (Entity e : INJECTED_ENTITIES) {
            p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
        }
        INJECTED_ENTITIES.clear();
        prepared = null;
        StpConfig.debug("handing over prepared ClientLevel for {}", p.dimension.identifier());
        return p.level;
    }

    // ============================================================
    // 门户渲染（BOTI）访问
    // ============================================================

    public static void portalKeepAlive() {
        Prepared p = prepared;
        if (p != null) p.touch();
    }

    public static ClientLevel portalLevelFor(net.minecraft.resources.Identifier dimensionId) {
        Prepared p = prepared;
        if (p == null) return null;
        if (!p.dimension.identifier().equals(dimensionId)) return null;
        return p.level;
    }

    public static boolean consumeSuppress() {
        boolean r = suppressNextLoading || skipLoadingThisRespawn;
        suppressNextLoading = false;
        skipLoadingThisRespawn = false;
        return r;
    }

    public static void clear() {
        prepared = null;
        suppressNextLoading = false;
        skipLoadingThisRespawn = false;
        PENDING.clear();
        PENDING_ENTITIES.clear();
        INJECTED_ENTITIES.clear();
        lastAppliedEntityCount = -1;
        lightPumpDirty = false;
    }
}