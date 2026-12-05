package doctor_m.client.stp;

import doctor_m.client.mixin.ClientPacketListenerAccessor;
import doctor_m.stp.StpConfig;
import doctor_m.stp.StpPackets;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.ByteArrayInputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

/**
 * STP 客户端预加载池：为需求集合内的每个维度各维护一份预构建 ClientLevel。
 *
 * <h2>多维度池（原单槽对偶的继任者）</h2>
 * 旧版只有一个 prepared 槽位 —— 两台 TARDIS 的门并排时，第二扇门会拿第一扇门
 * 的对层数据烘焙，"两门同画面"。现在按维度键控：
 *
 * <pre>
 * 需求集合 = 玩家附近所有门各自"对侧维度"的并集 − 玩家所在维度
 * </pre>
 *
 * ===== 本轮改动：池无上限 =====
 * 服务端（StpTrigger + StpShadowSync）为每个对侧维度独立发流；客户端池里每个
 * 维度一条 {@link Prepared}。同维度天然合并（键去重）。池<b>无容量上限</b>：
 * 唯一回收入口是 30s 保鲜过期（{@link StpConfig#PREPARE_TIMEOUT_MS}，每 tick
 * 开头清扫）。旧版 LRU 容量驱逐已删——它与跟踪集（只受半径约束）互搏：池满
 * 驱逐的维度仍在跟踪集里，≤2s 后被 prepare 重建，驱逐/重建乒乓；条目已随
 * radius 6→3 瘦身 ÷3.4，上限的内存理由不复存在。
 *
 * <h2>保鲜与淘汰</h2>
 * {@code lastTouchMs} 是唯一过期时钟，touch 点：prepare 重发（服务端仍在周期
 * 同步 = 数据在用）、门户渲染 keepAliveFor（正在看这扇门）。停止同步且不看门
 * 超过 {@link StpConfig#PREPARE_TIMEOUT_MS} → 淘汰。expire 不再误杀"持续同步
 * 中"的数据（旧版 reusable 分支忘了 touch，每 30s 全量重建一次的死循环已修）。
 *
 * <h2>per-条目状态</h2>
 * chunkRevision / 实体注入列表 / CRC 指纹 / 光照泵脏位全部随条目走 ——
 * 一个维度的区块更新只触发指向它的门重烘，不再全局联动。
 *
 * <h2>实体快照生命周期</h2>
 * 注入实体记在各自 Prepared 上；换血/重建/交接/淘汰按条目清理。交接
 * （consumePreparedLevel）只摘目标维度一条，池内其余条目保留 —— 穿门不
 * 清池，转身看回门立即有数据。
 */
public final class StpClientState {

    private static final Logger LOGGER = LoggerFactory.getLogger("doctor_m/STP");

    private StpClientState() {}

    // ============================================================
    // Prepared：池内单条目
    // ============================================================
    private static final class Prepared {
        final UUID sessionId;
        final ResourceKey<Level> dimension;
        final ResourceKey<DimensionType> dimensionType;
        final ClientLevel level;
        final ClientLevel.ClientLevelData levelData;
        /** 对侧维度 dayTime 快照；-1 = 未同步。影世界每 tick 本地 +1，服务端 prepare 重发作真值覆盖。 */
        volatile long dayTime = -1;
        /** 保鲜时钟：最后一次 touch 的毫秒时刻。touch 点见类头。 */
        volatile long lastTouchMs;
        /** 本条目区块版本号：区块写入 / 光照泵排空时自增，驱动门户网格重烘。
         * 注意：实体换血【不】bump（见 applyEntitySnapshot）——实体是活体层，
         * 不进网格。 */
        volatile int chunkRevision;
        /** 光照引擎尚有积压时置位；排空那一刻翻回 false 并 bump 一次 revision。 */
        volatile boolean lightPumpDirty;
        /** 本条目区块内容指纹（影世界周期重灌去重）。随条目生命周期清空。 */
        final Map<Long, Integer> chunkCrc = new HashMap<>();
        /** 注入的快照实体：门户烘焙与增量查找的权威数据源，交接/淘汰时清理。 */
        final List<Entity> injectedEntities = new ArrayList<>();
        int lastAppliedEntityCount = -1;
        /** 对侧天气强度快照（0=晴，1=暴雨）。prepare 重发时刷新；
         *  drawWeather 首行判 0 跳过——未同步/晴天零开销。 */
        volatile float rainStrength;

        Prepared(UUID sessionId, ResourceKey<Level> dimension, ResourceKey<DimensionType> dimensionType, ClientLevel level, ClientLevel.ClientLevelData levelData) {
            this.sessionId = sessionId;
            this.dimension = dimension;
            this.dimensionType = dimensionType;
            this.level = level;
            this.levelData = levelData;
            this.lastTouchMs = System.currentTimeMillis();
        }

        void touch() { this.lastTouchMs = System.currentTimeMillis(); }
        boolean isExpired(long nowMs) { return nowMs - lastTouchMs > StpConfig.PREPARE_TIMEOUT_MS; }

        final Map<UUID, StpPackets.StpEntityDeltaS2C.Entry> pendingDelta = new LinkedHashMap<>();
    }

    // ============================================================
    // 池
    // ============================================================
    private static final Map<ResourceKey<Level>, Prepared> POOL = new ConcurrentHashMap<>();
    private static volatile boolean suppressNextLoading = false;
    private static volatile boolean skipLoadingThisRespawn = false;

    private static ResourceKey<Level> keyOf(Identifier dimensionId) {
        return ResourceKey.create(Registries.DIMENSION, dimensionId);
    }

    // ---- 门户渲染查询口（全部按维度；无全局单槽口，杜绝错画别门） ----

    /** 指定对侧维度的预构建 level；无数据返回 null（门户不渲染，绝不回退别门）。 */
    public static ClientLevel portalLevelFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? null : p.level;
    }

    /** 指定维度的 dayTime 快照；-1 = 未同步。 */
    public static long dayTimeFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? -1 : p.dayTime;
    }

    /** 指定维度的区块版本号（门户网格重烘信号，per 条目）。 */
    public static int chunkRevisionFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? 0 : p.chunkRevision;
    }

    // ===== 免拷贝 =====
    /** 指定维度已注入实体快照（门户活体层数据源，per 条目）。
     * 直接返回内部列表：渲染端每帧每门调一次，旧版每次 List.copyOf 纯增
     * 分配压力。调用方只读；增删只发生在主线程 tick（applyEntitySnapshot /
     * applyEntityDelta），与渲染同线程，无并发。 */
    public static List<Entity> injectedEntitiesFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? List.of() : p.injectedEntities;
    }

    /** 渲染端正在使用该维度：刷新保鲜时钟。 */
    public static void keepAliveFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        if (p != null) p.touch();
    }

    // ============================================================
    // prepare 包（按维度路由进池）
    // ============================================================
    public static void onPrepare(StpPackets.StpPrepareS2C payload) {
        ResourceKey<Level> dim = keyOf(payload.dimensionId());
        Prepared current = POOL.get(dim);
        boolean reusable = current != null && !current.isExpired(System.currentTimeMillis()) && payload.sessionId().equals(current.sessionId) && payload.dimensionTypeId().equals(current.dimensionType.identifier());
        if (reusable) {
            // level 可复用，时间快照必须刷新；touch 是 P1 修复的核心——
            // 服务端还在周期同步 = 数据在用，绝不能让 30s 过期把它重建掉
            current.dayTime = payload.dayTime();
            current.rainStrength = payload.rainStrength();
            current.touch();
            StpConfig.debug("prepare: reusing prepared level for {}", payload.dimensionId());
        } else {
            if (current != null) disposePrepared(current);
            if (!build(payload, dim)) return;
        }
        if (payload.enterNow()) {
            suppressNextLoading = POOL.containsKey(dim);
            StpConfig.debug("prepare: enterNow for {}, suppressLoading={}", payload.dimensionId(), suppressNextLoading);
        }
    }

    private static boolean build(StpPackets.StpPrepareS2C payload, ResourceKey<Level> dim) {
        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener conn = mc.getConnection();
        if (conn == null) return false;
        var dimTypeReg = conn.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE);
        ResourceKey<DimensionType> dimTypeKey = ResourceKey.create(Registries.DIMENSION_TYPE, payload.dimensionTypeId());
        var holderOpt = dimTypeReg.get(dimTypeKey);
        if (holderOpt.isEmpty()) {
            StpConfig.warn("dimension type {} not found; cannot prebuild", payload.dimensionTypeId());
            return false;
        }
        ClientLevel.ClientLevelData levelData = new ClientLevel.ClientLevelData(
                mc.level != null ? mc.level.getDifficulty() : Difficulty.NORMAL, false, false);
        int chunkRadius = ((ClientPacketListenerAccessor) conn).doctor_m$getServerChunkRadius();
        int simDist = ((ClientPacketListenerAccessor) conn).doctor_m$getServerSimulationDistance();
        try {
            ClientLevel level = new ClientLevel(conn, levelData, dim, holderOpt.get(), chunkRadius, simDist, mc.levelExtractor, false, payload.biomeZoomSeed(), payload.seaLevel());
            Prepared p = new Prepared(payload.sessionId(), dim, dimTypeKey, level, levelData);
            p.dayTime = payload.dayTime();
            p.rainStrength = payload.rainStrength();
            POOL.put(dim, p);
            // ===== 本轮改动：evictIfNeeded() 已删——池无容量上限，回收全权
            // 交给 tick() 开头的 30s 保鲜过期清扫 =====
            StpConfig.debug("prebuilt ClientLevel for {} (chunkRadius={}, simDist={}, dayTime={})", payload.dimensionId(), chunkRadius, simDist, p.dayTime);
            return true;
        } catch (Throwable t) {
            StpConfig.warn("prebuilding ClientLevel for {} failed: {}", payload.dimensionId(), t.toString());
            return false;
        }
    }

    private static void disposePrepared(Prepared p) {
        POOL.remove(p.dimension, p);
        for (Entity e : p.injectedEntities) {
            try {
                p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
            } catch (Throwable ignored) {}
        }
        p.injectedEntities.clear();
    }

    // ============================================================
    // 区块数据（按维度路由）
    // ============================================================
    /** 待应用区块；携带目标维度，主线程应用时定位池条目。 */
    private record PendingChunk(int x, int z, ResourceKey<Level> dim, ClientboundLevelChunkPacketData data, ClientboundLightUpdatePacketData light) {}
    private static final ConcurrentLinkedQueue<PendingChunk> PENDING = new ConcurrentLinkedQueue<>();

    // ===== CRC 登记挪到溢出检查之后 + 溢出撤销指纹 =====
    /**
     * 网络线程/主线程（见 P8）调用：解码区块包并排队。CRC 指纹记在目标条目上，
     * 影世界周期重灌时未变区块在此拦截，不排队、不 bump 该条目的 revision。
     */
    public static void onChunkData(StpPackets.StpChunkS2C payload) {
        Prepared target = POOL.get(keyOf(payload.dimensionId()));
        if (target == null || target.isExpired(System.currentTimeMillis())) return;
        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener conn = mc.getConnection();
        if (conn == null) return;
        try {
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(
                    Unpooled.wrappedBuffer(payload.packetData()), conn.registryAccess());
            ClientboundLevelChunkWithLightPacket pkt = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
            Long key = chunkKey(pkt.x(), pkt.z());
            int crc = chunkFingerprint(payload.packetData());
            Integer prev = target.chunkCrc.get(key);
            if (prev != null && prev == crc) return;
            // 溢出丢包必须同步撤销指纹：被挤掉的区块若留着 CRC，同内容重发
            // 被永久去重 → 门里永久空洞。穿门瞬间 289 包爆发正是触发场景。
            while (PENDING.size() >= StpConfig.CLIENT_QUEUE_LIMIT) {
                PendingChunk dropped = PENDING.poll();
                if (dropped != null) {
                    Prepared dp = POOL.get(dropped.dim());
                    if (dp != null) dp.chunkCrc.remove(chunkKey(dropped.x(), dropped.z()));
                }
            }
            target.chunkCrc.put(key, crc);
            PENDING.add(new PendingChunk(pkt.x(), pkt.z(), target.dimension, pkt.chunkData(), pkt.lightData()));
        } catch (Throwable t) {
            StpConfig.warn("decoding chunk {}/{} failed: {}", payload.chunkX(), payload.chunkZ(), t.toString());
        }
    }

    private static int chunkFingerprint(byte[] packetData) {
        CRC32 crc = new CRC32();
        crc.update(packetData, 0, packetData.length);
        return (int) crc.getValue();
    }

    /** 26.3 无 ChunkPos.asLong 静态入口，本地等价实现（负数安全）。 */
    private static long chunkKey(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    // ============================================================
    // 实体快照（按维度路由）
    // ============================================================
    private record PendingEntities(ResourceKey<Level> dim, CompoundTag root) {}
    private static final ConcurrentLinkedQueue<PendingEntities> PENDING_ENTITIES = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger SNAPSHOT_ENTITY_IDS = new AtomicInteger(1 << 30);

    /** 网络线程/主线程调用：解码实体快照 NBT，排队等主线程按维度注入。 */
    public static void onEntitySnapshot(StpPackets.StpEntitiesS2C payload) {
        Prepared target = POOL.get(keyOf(payload.dimensionId()));
        if (target == null || target.isExpired(System.currentTimeMillis())) return;
        try {
            CompoundTag root = NbtIo.readCompressed(
                    new ByteArrayInputStream(payload.nbtData()), NbtAccounter.unlimitedHeap());
            PENDING_ENTITIES.add(new PendingEntities(target.dimension, root));
        } catch (Throwable t) {
            StpConfig.warn("decoding entity snapshot failed: {}", t.toString());
        }
    }

    /**
     * 实体换血：先构建（零副作用，失败保留旧实体）后注入（同 tick 完成）。
     */
    private static void applyEntitySnapshot(Prepared p, CompoundTag root) {
        List<Entity> loaded = new ArrayList<>();
        int declared = 0;
        try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(LOGGER)) {
            var input = TagValueInput.create(reporter, p.level.registryAccess(), root);
            var list = input.childrenListOrEmpty("Entities");
            var players = input.childrenListOrEmpty("Players");
            // ValueInputList 是 NBT 子标签的懒视图，没有 size()——只能迭代计数。
            declared = countChildren(list) + countChildren(players);
            EntityType.loadEntitiesRecursive(list, p.level, EntitySpawnReason.LOAD).forEach(loaded::add);
            Minecraft mc = Minecraft.getInstance();
            ClientPacketListener conn = mc.getConnection();
            if (conn != null) {
                for (ValueInput pt : players) {
                    try {
                        Entity player = createSnapshotPlayer(p.level, conn, pt);
                        if (player != null) loaded.add(player);
                    } catch (Throwable t) {
                        StpConfig.warn("creating snapshot player failed: {}", t.toString());
                    }
                }
            }
        } catch (Throwable t) {
            StpConfig.warn("entity snapshot BUILD failed, keeping {} entities: {}", p.injectedEntities.size(), t.toString());
            return;
        }

        // ===== Bug 4 闸门：声明的实体一个都没建出来 → 构建链路出问题 =====
        if (loaded.isEmpty() && declared > 0) {
            StpConfig.warn("entity snapshot for {} decoded {} but built 0; keeping {} existing", p.dimension.identifier(), declared, p.injectedEntities.size());
            return;
        }

        // ===== 换血位置继承：清场前先记住旧实体 =====
        Map<UUID, Entity> oldByUuid = new HashMap<>();
        for (Entity old : p.injectedEntities) oldByUuid.put(old.getUUID(), old);
        int added = 0;
        for (Entity e : p.injectedEntities) {
            try {
                p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
            } catch (Throwable ignored) {}
        }
        p.injectedEntities.clear();
        for (Entity e : loaded) {
            try {
                Entity old = oldByUuid.get(e.getUUID());
                if (old != null) {
                    e.snapTo(old.position(), old.getYRot(), old.getXRot());
                }
                registerWithPassengers(p.level, p.injectedEntities, e);
                added++;
            } catch (Throwable t) {
                StpConfig.warn("registering snapshot entity {} failed: {}", e.getType(), t.toString());
            }
        }
        StpConfig.debug("snapshot swap {}: built={} added={} injected={}", p.dimension.identifier(), loaded.size(), added, p.injectedEntities.size());
        if (added == 0 && !loaded.isEmpty()) {
            StpConfig.warn("snapshot swap {}: built {} but injected 0 — addEntity path suspect", p.dimension.identifier(), loaded.size());
        }
        p.lastAppliedEntityCount = added;

        // ===== 换血不再 bump revision =====
        // 实体换血不影响网格：PortalMesher 只烘方块 + 方块实体，实体是每帧
        // 从 injectedEntities 提取的活体层。旧版这里 chunkRevision++ →
        // 每 10s 一次全量重烘（33³ mesh + VBO 重传 + holeRevision 连锁重建
        // mask），纯浪费。区块写入 / 光照排空路径的 revision 自增保持不变。

        // 回放快照落地前积压的增量（applyEntityDelta 的 null 分支存的）
        if (!p.pendingDelta.isEmpty()) {
            int replayed = 0;
            for (StpPackets.StpEntityDeltaS2C.Entry en : p.pendingDelta.values()) {
                Entity e = findInjected(p, en.uuid());
                if (e == null) continue;
                applyOneDelta(e, en);
                replayed++;
            }
            p.pendingDelta.clear();
            if (replayed > 0) {
                StpConfig.debug("delta replay {}: {}", p.dimension.identifier(), replayed);
            }
        }
    }

    /** ValueInputList 无 size()（26.3 实锤）：迭代计数。参数用 Iterable 免引入新 import。 */
    private static int countChildren(Iterable<ValueInput> list) {
        int n = 0;
        for (ValueInput ignored : list) {
            n++;
        }
        return n;
    }

    private static void registerWithPassengers(ClientLevel level, List<Entity> registry, Entity entity) {
        entity.setId(SNAPSHOT_ENTITY_IDS.incrementAndGet());
        level.addEntity(entity);
        registry.add(entity);
        for (Entity passenger : entity.getPassengers()) {
            registerWithPassengers(level, registry, passenger);
        }
    }

    private static Entity createSnapshotPlayer(ClientLevel level, ClientPacketListener conn, ValueInput pt) {
        UUID uuid = new UUID(pt.getLongOr("DM_UUID_MOST", 0L), pt.getLongOr("DM_UUID_LEAST", 0L));
        if (uuid.getMostSignificantBits() == 0L && uuid.getLeastSignificantBits() == 0L) return null;
        PlayerInfo info = conn.getPlayerInfo(uuid);
        if (info == null) return null;
        RemotePlayer rp = new RemotePlayer(level, info.getProfile());
        rp.load(pt);
        return rp;
    }

    // ============================================================
    // 实体增量流（按维度路由）
    // ============================================================
    private record PendingDelta(ResourceKey<Level> dim, StpPackets.StpEntityDeltaS2C payload) {}
    private static final ConcurrentLinkedQueue<PendingDelta> PENDING_DELTAS = new ConcurrentLinkedQueue<>();

    public static void onEntityDelta(StpPackets.StpEntityDeltaS2C payload) {
        Prepared target = POOL.get(keyOf(payload.dimensionId()));
        if (target == null || target.isExpired(System.currentTimeMillis())) return;
        PENDING_DELTAS.add(new PendingDelta(target.dimension, payload));
    }

    // ===== 一次 uuid 索引替代逐条线性扫 =====
    private static void applyEntityDelta(Prepared p, StpPackets.StpEntityDeltaS2C payload) {
        // 旧版每条增量线性扫 injectedEntities（100 实体 × 50 动条目 =
        // 每包每流 5000 次 uuid 比较）。建一次索引，O(1) 查找。
        Map<UUID, Entity> byUuid = new HashMap<>();
        for (Entity e : p.injectedEntities) byUuid.put(e.getUUID(), e);
        for (StpPackets.StpEntityDeltaS2C.Entry en : payload.entries()) {
            Entity e = byUuid.get(en.uuid());
            if (e == null) {
                // 快照还没注入（本维度区块没排空 / 正在重灌）→ 缓存而不是丢弃。
                // 丢弃就是"实体不会动"的直接原因：快照一落地，后续增量
                // 全部在 findInjected 上 miss，实体永远停在快照位置。
                p.pendingDelta.put(en.uuid(), en);
                continue;
            }
            applyOneDelta(e, en);
        }
        // 防泄漏：真消失的实体不会无限积压（gone 分支会同步摘除）
        if (p.pendingDelta.size() > 512) p.pendingDelta.clear();
        for (UUID gone : payload.gone()) {
            p.pendingDelta.remove(gone);
            Entity e = byUuid.remove(gone);
            if (e != null) {
                p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
                p.injectedEntities.remove(e);
            }
        }
    }

    private static void applyOneDelta(Entity e, StpPackets.StpEntityDeltaS2C.Entry en) {
        Vec3 target = new Vec3(en.x(), en.y(), en.z());
        if (e.position().distanceToSqr(target) > 4096.0) {
            e.snapTo(target, en.bodyYaw(), en.pitch());
        } else {
            e.moveOrInterpolateTo(target, en.bodyYaw(), en.pitch());
        }
        e.lerpHeadTo(en.headYaw(), 3);
        if (e instanceof RemotePlayer rp) applyPlayerDelta(rp, en);
    }

    private static void applyPlayerDelta(RemotePlayer rp, StpPackets.StpEntityDeltaS2C.Entry en) {
        Pose[] poses = Pose.values();
        if (en.pose() >= 0 && en.pose() < poses.length) {
            rp.setPose(poses[en.pose()]);
        }
        rp.setSprinting((en.flags() & StpPackets.StpEntityDeltaS2C.FLAG_SPRINT) != 0);
    }

    private static Entity findInjected(Prepared p, UUID uuid) {
        for (Entity e : p.injectedEntities) {
            if (uuid.equals(e.getUUID())) return e;
        }
        return null;
    }

    // ============================================================
    // 影世界步进（遍历全池）
    // ============================================================
    /**
     * 每 tick 步进池内全部条目：时间推进 + 实体 tick。
     * 注意<b>不 touch</b>——步进只证明数据存在，保鲜由"服务端仍在同步"
     * （prepare 重发）与"门户正在渲染"（keepAliveFor）两个真信号负责。
     *
     * <p>dayTime 只步进本地快照、<b>不写</b> levelData / clockManager：
     * 26.3 的 {@code ClientLevelData} 没有 dayTime 字段（对照反编译实锤），
     * 时间在 {@code connection.clockManager()} —— <b>per-连接共享</b>、由主世界
     * 时间包驱动；写入会污染主世界，且多维度各自 dayTime 也无法用共享时钟表达。
     * 昼夜表现由自有链承担：{@code dayTimeFor → PortalViewManager.computeSkyFactor}
     * （顶点天光压暗 + 清屏色乘法）。
     */
    public static void tickShadowWorld() {
        for (Prepared p : POOL.values()) {
            if (p.isExpired(System.currentTimeMillis())) continue;
            if (p.dayTime >= 0) {
                p.dayTime++;
            }
            try {
                p.level.tickEntities();
            } catch (Throwable t) {
                StpConfig.warn("shadow world tick {} failed: {}", p.dimension.identifier(), t.toString());
            }
        }
    }

    // ============================================================
    // 主线程 tick（按条目应用，预算分摊）
    // ============================================================
    /** 每 tick 限量写入区块 + 注入实体 + 应用增量 + 泵送光照（全部按条目归属）。 */
    public static void tick() {
        // ===== 本轮改动：过期清扫提到早退之前（删容量上限的配套，必须）=====
        // 上限已删，30s 保鲜过期是池的唯一回收器。旧序里清扫排在「有活干」
        // 判定之后：玩家走远 → 流停 → 队列排空 → tick 每次从早退行返回，
        // 过期条目没人收，内存滞留到下一次有流到来。清扫 O(池大小)、
        // 空池零成本，放最前面。
        long now = System.currentTimeMillis();
        for (Prepared p : POOL.values()) {
            if (p.isExpired(now)) {
                StpConfig.debug("prepared level for {} expired, discarded", p.dimension.identifier());
                disposePrepared(p);
            }
        }

        if (PENDING.isEmpty() && PENDING_ENTITIES.isEmpty() && PENDING_DELTAS.isEmpty() && !anyLightPumpDirty()) return;

        int budget = StpConfig.CLIENT_APPLY_PER_TICK;
        if (budget > 0 && !PENDING.isEmpty()) {
            // 锚点优先排序：穿门转头场景锚点 3×3 不排在 289 个包的中段
            List<PendingChunk> batch = new ArrayList<>();
            PendingChunk pc;
            while ((pc = PENDING.poll()) != null) batch.add(pc);
            if (!PRIORITY_ANCHORS.isEmpty()) {
                // List.sort 是稳定排序：距离相同的保持 FIFO 相对序
                batch.sort(Comparator.comparingDouble(StpClientState::priorityDistance));
            }
            // ===== 时间闸 =====
            // 数量上限管平均速率，时间上限管单帧尖峰（区块首次写入 =
            // 建空区块 + 解码光照 + section 标脏，单个可达数 ms）。
            // 至少应用 2 个再查时间，防止极端慢块拖死排空；到达速率由
            // PLAYER_SEND_BUDGET_PER_TICK 锚死，时间闸不损失任何实际吞吐。
            long deadline = System.nanoTime() + StpConfig.CLIENT_APPLY_BUDGET_MS * 1_000_000L;
            int applied = 0;
            int i = 0;
            for (; i < batch.size() && applied < budget; i++) {
                if (applied >= 2 && System.nanoTime() >= deadline) break;
                PendingChunk chunk = batch.get(i);
                Prepared target = POOL.get(chunk.dim());
                if (target == null) continue;
                try {
                    target.level.getChunkSource().replaceWithPacketData(chunk.x(), chunk.z(), chunk.data());
                    applyLight(target.level, chunk.light(), chunk.x(), chunk.z());
                    enableChunkLight(target.level, chunk.x(), chunk.z());
                } catch (Throwable t) {
                    StpConfig.warn("applying chunk {}/{} failed: {}", chunk.x(), chunk.z(), t.toString());
                }
                target.chunkRevision++;
                applied++;
            }
            // 剩余按（排好序的）顺序放回队列
            for (; i < batch.size(); i++) PENDING.offer(batch.get(i));
        }

        // ===== 实体快照：per 维度门控 =====
        Map<ResourceKey<Level>, Integer> outstanding = new HashMap<>();
        if (!PENDING.isEmpty()) {
            for (PendingChunk pc2 : PENDING) outstanding.merge(pc2.dim(), 1, Integer::sum);
        }
        if (!PENDING_ENTITIES.isEmpty()) {
            List<PendingEntities> drained = new ArrayList<>();
            PendingEntities pe;
            while ((pe = PENDING_ENTITIES.poll()) != null) drained.add(pe);
            Map<ResourceKey<Level>, PendingEntities> latest = new LinkedHashMap<>();
            for (PendingEntities p : drained) latest.put(p.dim(), p);
            for (Map.Entry<ResourceKey<Level>, PendingEntities> en : latest.entrySet()) {
                if (outstanding.containsKey(en.getKey())) {
                    PENDING_ENTITIES.offer(en.getValue());
                    continue;
                }
                Prepared target = POOL.get(en.getKey());
                if (target != null) applyEntitySnapshot(target, en.getValue().root());
            }
        }
        PendingDelta delta;
        while ((delta = PENDING_DELTAS.poll()) != null) {
            Prepared target = POOL.get(delta.dim());
            if (target == null) continue;
            try {
                applyEntityDelta(target, delta.payload());
            } catch (Throwable t) {
                StpConfig.warn("applying entity delta failed: {}", t.toString());
            }
        }
        for (Prepared p : POOL.values()) {
            lightPump(p);
        }
    }

    private static boolean anyLightPumpDirty() {
        for (Prepared p : POOL.values()) {
            if (p.lightPumpDirty) return true;
        }
        return false;
    }

    private static void lightPump(Prepared p) {
        p.level.pollLightUpdates();
        LevelLightEngine engine = p.level.getChunkSource().getLightEngine();
        for (int i = 0; i < 64; i++) {
            if (engine.runLightUpdates() <= 0) {
                if (p.lightPumpDirty) {
                    p.lightPumpDirty = false;
                    p.chunkRevision++;
                }
                return;
            }
        }
        p.lightPumpDirty = true;
    }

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
        level.setSectionRangeDirty(x - 1, level.getMinSectionY(), z - 1, x + 1, level.getMaxSectionY(), z + 1);
    }

    private static void applyLight(ClientLevel level, ClientboundLightUpdatePacketData light, int x, int z) {
        if (light == null) return;
        LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        ChunkPos chunkPos = new ChunkPos(x, z);
        applyLightLayer(lightEngine, LightLayer.SKY, chunkPos, light.skyYMask(), light.emptySkyYMask(), light.skyUpdates());
        applyLightLayer(lightEngine, LightLayer.BLOCK, chunkPos, light.blockYMask(), light.emptyBlockYMask(), light.blockUpdates());
        lightEngine.setLightEnabled(chunkPos, true);
    }

    private static void applyLightLayer(LevelLightEngine engine, LightLayer layer, ChunkPos pos, BitSet filledMask, BitSet emptyMask, List<byte[]> updates) {
        if (filledMask == null || emptyMask == null || updates == null) return;
        int minLightSection = engine.getMinLightSection();
        int index = 0;
        for (int y = filledMask.nextSetBit(0); y >= 0; y = filledMask.nextSetBit(y + 1)) {
            if (index >= updates.size()) break;
            byte[] data = updates.get(index++);
            engine.queueSectionData(layer, SectionPos.of(pos, y + minLightSection), new DataLayer(data.clone()));
        }
        for (int y = emptyMask.nextSetBit(0); y >= 0; y = emptyMask.nextSetBit(y + 1)) {
            engine.queueSectionData(layer, SectionPos.of(pos, y + minLightSection), new DataLayer());
        }
    }

    // ============================================================
    // 换场（供 Mixin 调用）：只摘目标维度一条，池内其余保留
    // ============================================================
    public static ClientLevel consumePreparedLevel(ResourceKey<Level> requestedDimension) {
        Prepared p = POOL.get(requestedDimension);
        if (p == null) return null;
        long now = System.currentTimeMillis();
        if (p.isExpired(now)) {
            StpConfig.debug("prepared level for {} expired, discarded", p.dimension.identifier());
            disposePrepared(p);
            return null;
        }
        for (Entity e : p.injectedEntities) {
            try {
                p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
            } catch (Throwable ignored) {}
        }
        p.injectedEntities.clear();
        POOL.remove(requestedDimension, p);
        StpConfig.debug("handing over prepared ClientLevel for {}", p.dimension.identifier());
        return p.level;
    }

    // ===== 区块应用优先级（门户锚点，渲染端每帧登记） =====
    private static final Map<ResourceKey<Level>, Set<BlockPos>> PRIORITY_ANCHORS = new ConcurrentHashMap<>();

    /** PortalViewManager 每帧调用：登记各对侧维度的门锚点，整表替换（没人看的维度自动清掉）。 */
    public static void setPriorityAnchors(Map<Identifier, List<BlockPos>> anchorsByDim) {
        PRIORITY_ANCHORS.clear();
        for (Map.Entry<Identifier, List<BlockPos>> e : anchorsByDim.entrySet()) {
            PRIORITY_ANCHORS.put(keyOf(e.getKey()), Set.copyOf(e.getValue()));
        }
    }

    /** 排序键：到该维度最近锚点的 chunk 距离平方；未登记维度排最后（组内保持 FIFO 相对序）。 */
    private static double priorityDistance(PendingChunk c) {
        Set<BlockPos> anchors = PRIORITY_ANCHORS.get(c.dim());
        if (anchors == null || anchors.isEmpty()) return Double.MAX_VALUE;
        double best = Double.MAX_VALUE;
        for (BlockPos a : anchors) {
            double dx = (a.getX() >> 4) - c.x();
            double dz = (a.getZ() >> 4) - c.z();
            double d = dx * dx + dz * dz;
            if (d < best) best = d;
        }
        return best;
    }

    // ============================================================
    // 全局清理
    // ============================================================
    public static boolean consumeSuppress() {
        boolean r = suppressNextLoading || skipLoadingThisRespawn;
        suppressNextLoading = false;
        skipLoadingThisRespawn = false;
        return r;
    }

    public static void clear() {
        for (Prepared p : POOL.values()) {
            disposePrepared(p);
        }
        POOL.clear();
        suppressNextLoading = false;
        skipLoadingThisRespawn = false;
        PENDING.clear();
        PENDING_ENTITIES.clear();
        PENDING_DELTAS.clear();
    }
}