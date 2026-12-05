package doctor_m.stp;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 区块预发送的滴灌泵（多流版）。
 *
 * <p>队列键为 (玩家, 维度)：一个玩家可以同时有多条流在铺（站在两扇门之间）。
 * 预算三层：每流 {@link StpConfig#CHUNK_SEND_PER_TICK}、每玩家
 * {@link StpConfig#PLAYER_SEND_BUDGET_PER_TICK}（= 客户端应用上限，
 * 「到达 ≤ 应用」的结构保证；预算内流间轮转保公平）、全局
 * {@link StpConfig#GLOBAL_SEND_BUDGET_PER_TICK} 防多人爆带宽。
 * 目标维度随键走，不再需要单独的 TARGETS 表。
 *
 * <p><b>遍历纪律</b>：tick 对 QUEUES 只做快照遍历，结构性修改（排空移除、
 * 离线清扫）一律延迟到迭代结束之后 —— HashMap 迭代中 remove 会 CME
 * （两流同窗排空即崩，见崩溃报告 crash-2026-12-03_17.46.57）。
 */
public final class StpChunkPump {
    private StpChunkPump() {}

    private record StreamKey(UUID player, ResourceKey<net.minecraft.world.level.Level> dim) {}

    private static final Map<StreamKey, Deque<ChunkPos>> QUEUES = new HashMap<>();
    private static final Map<StreamKey, Set<Long>> MARKED = new HashMap<>();

    /** 每条流上次增量清扫的时刻（ms）。enqueueDirty 只排此后变过的区块；
     * markSwept 在全量重灌后重置它。生命周期跟流一致：断线清扫时移除。 */
    private static final Map<StreamKey, Long> LAST_SWEEP = new ConcurrentHashMap<>();

    // ===== 本轮改动：每玩家流轮转针 =====
    /** 每玩家轮转针（tick 内起扫位，每 tick +1）：见 {@link #tick} 的预算说明。
     *  生命周期跟流一致：流清空/断线时移除。 */
    private static final Map<UUID, Integer> PLAYER_ROTATION = new ConcurrentHashMap<>();

    /**
     * 把一个半径内的区块排进该玩家的该维度流（不立即发送）。
     * 从内圈到外圈依次排队；已排过的区块跳过，反复走动不膨胀队列。
     */
    public static void enqueueRadius(ServerPlayer player, ServerLevel level, int centerX, int centerZ, int radius) {
        StreamKey key = new StreamKey(player.getUUID(), level.dimension());
        Deque<ChunkPos> queue = QUEUES.computeIfAbsent(key, k -> new ArrayDeque<>());
        int cx = centerX >> 4;
        int cz = centerZ >> 4;
        for (int r = 0; r <= radius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (r > 0 && Math.abs(dx) != r && Math.abs(dz) != r) continue;
                    ChunkPos pos = new ChunkPos(cx + dx, cz + dz);
                    if (mark(key, pos)) {
                        queue.addLast(pos);
                    }
                }
            }
        }
    }

    /** 清空某玩家单条流（离开该维度对应门的触发半径时）。 */
    public static void clear(UUID playerId, ResourceKey<net.minecraft.world.level.Level> dim) {
        StreamKey key = new StreamKey(playerId, dim);
        QUEUES.remove(key);
        MARKED.remove(key);
        // ===== 本轮改动：LAST_SWEEP 补漏 =====
        // 旧版只摘 QUEUES/MARKED：每次 releasePreload 泄漏一条 LAST_SWEEP
        // （StreamKey 永不复用，长时运行缓慢积累）。摘跟踪即摘时间戳。
        // fullFlood 的 clear→enqueueRadius→markSwept 序列不受影响：
        // markSwept 会立即重置它。
        LAST_SWEEP.remove(key);
    }

    /** 清空某玩家全部流（断线）。 */
    public static void clear(UUID playerId) {
        QUEUES.keySet().removeIf(k -> k.player().equals(playerId));
        MARKED.keySet().removeIf(k -> k.player().equals(playerId));
        PLAYER_ROTATION.remove(playerId);   // ===== 本轮改动：轮转针随玩家清理 =====
    }

    /** 该玩家该维度流还剩多少区块（增量流冷加载门控用，P4）。 */
    public static int pending(UUID playerId, ResourceKey<net.minecraft.world.level.Level> dim) {
        Deque<ChunkPos> q = QUEUES.get(new StreamKey(playerId, dim));
        return q == null ? 0 : q.size();
    }

    /**
     * 每 tick 发送：每流独立预算 + 每玩家总闸 + 全局总闸。
     * 结构性修改全部延迟到遍历之后（见类头遍历纪律）。
     */
    public static void tick(MinecraftServer server) {
        if (QUEUES.isEmpty()) return;
        int globalBudget = StpConfig.GLOBAL_SEND_BUDGET_PER_TICK;

        // 离线玩家清扫：他们的流没人消费，会永久占位并卡住 pending() 门控
        QUEUES.keySet().removeIf(k -> {
            if (server.getPlayerList().getPlayer(k.player()) == null) {
                MARKED.remove(k);
                // ===== 本轮改动：兜底网补齐（漏掉 disconnect 事件时同清）=====
                LAST_SWEEP.remove(k);
                PLAYER_ROTATION.remove(k.player());
                return true;
            }
            return false;
        });
        if (QUEUES.isEmpty()) return;

        List<Map.Entry<StreamKey, Deque<ChunkPos>>> snapshot = new ArrayList<>(QUEUES.entrySet());

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = player.getUUID();

            // 该玩家的全部流（从快照挑出，供轮转索引）
            List<Map.Entry<StreamKey, Deque<ChunkPos>>> mine = null;
            for (Map.Entry<StreamKey, Deque<ChunkPos>> e : snapshot) {
                if (!e.getKey().player().equals(id)) continue;
                if (mine == null) mine = new ArrayList<>(4);
                mine.add(e);
            }
            if (mine == null) {
                PLAYER_ROTATION.remove(id);   // 没流了，轮转针不滞留
                continue;
            }

            // ===== 本轮改动：每玩家预算 + 流轮转 =====
            // 旧版每流独立 4/tick：20 门同开 = 单玩家 80/tick，客户端应用
            // 12/tick 追不上 → CLIENT_QUEUE_LIMIT（0.7s）打穿丢最旧 →
            // 门洞留洞到 30s 兜底。每玩家总闸 = PLAYER_SEND_BUDGET_PER_TICK
            // （与客户端应用上限同源）：到达 ≤ 应用，「队列永不积压」从
            // 概率变结构。预算内流间轮转（起扫位每 tick +1）：固定序下
            // 前三条流每 tick 吃满 12，队尾流饿到前排排空；轮转把 12/tick
            // 均摊给全部流（20 流 → 每流 12 块/20 tick，公平）。
            // 单流场景 min(4,12)=4，与旧版行为完全一致。
            int rotation = PLAYER_ROTATION.merge(id, 1, Integer::sum);
            int playerBudget = StpConfig.PLAYER_SEND_BUDGET_PER_TICK;
            List<StreamKey> drained = null;
            int streamCount = mine.size();

            for (int i = 0; i < streamCount; i++) {
                Map.Entry<StreamKey, Deque<ChunkPos>> e =
                        mine.get(Math.floorMod(rotation + i, streamCount));
                Deque<ChunkPos> queue = e.getValue();
                if (queue.isEmpty()) {
                    if (drained == null) drained = new ArrayList<>(2);
                    drained.add(e.getKey());
                    continue;
                }
                if (playerBudget <= 0 || globalBudget <= 0) continue;  // 预算尽：不发，也不打断排空登记
                ServerLevel level = server.getLevel(e.getKey().dim());
                if (level == null) {
                    continue;
                }
                int budget = Math.min(StpConfig.CHUNK_SEND_PER_TICK, playerBudget);
                int sent = 0;
                while (sent < budget && globalBudget > 0 && !queue.isEmpty()) {
                    ChunkPos pos = queue.pollFirst();
                    byte[] payload = StpManager.encodeChunk(server, level, pos);
                    if (payload != null) {
                        ServerPlayNetworking.send(player, new StpPackets.StpChunkS2C(
                                level.dimension().identifier(), pos.x(), pos.z(), payload));
                    }
                    sent++;
                    globalBudget--;
                }
                playerBudget -= sent;
                if (queue.isEmpty()) {
                    if (drained == null) drained = new ArrayList<>(2);
                    drained.add(e.getKey());
                }
            }
            if (drained != null) {
                for (StreamKey key : drained) {
                    QUEUES.remove(key);
                    MARKED.remove(key);
                    // 注意：LAST_SWEEP 不随排空摘——它是增量清扫的时间基准，
                    // 排空后 enqueueDirty 还要靠它算 since；只在 clear()/断线摘。
                    StpConfig.debug("chunk pump drained {} / {}", player.getGameProfile().name(), key.dim().identifier());
                }
            }
            if (globalBudget <= 0) break; // 总闸关死：剩余玩家留下 tick
        }
    }

    /**
     * 增量重灌：只排「上次清扫后变过」的区块（LevelChunkMixin 打的时间戳）。
     * 稳态网络从 289 块/轮 → 实际变更数（TARDIS 日常 ≈ 0~9 块/轮）。
     *
     * <p>顺带作废脏块的编码缓存：缓存字节必然早于本次变更，不失效就会在
     * sendChunk 处拿到陈旧字节、被客户端 CRC 原样丢弃——变更被吞到缓存过期
     * 为止（旧架构门后改动最坏 ~13s 才可见的正主之一）。作废放在 mark()
     * 判断<b>之前</b>：已在队列里的块同样需要新鲜的编码。
     *
     * <p>用 getChunkNow（不强载）：未加载区块跳过——它的客户端数据仍是
     * 离开时的正确快照；真被改过也会被 30s 全量兜底补上。
     */
    public static void enqueueDirty(ServerPlayer player, ServerLevel level, int centerX, int centerZ, int radius) {
        StreamKey key = new StreamKey(player.getUUID(), level.dimension());
        long since = LAST_SWEEP.getOrDefault(key, 0L);
        long now = System.currentTimeMillis();
        int cx = centerX >> 4;
        int cz = centerZ >> 4;
        Deque<ChunkPos> queue = QUEUES.computeIfAbsent(key, k -> new ArrayDeque<>());
        int dirty = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = cx + dx;
                int z = cz + dz;
                if (level.getChunkSource().getChunkNow(x, z) instanceof StpDirtyTracked t && t.stp$lastModifiedMs() > since) {
                    StpManager.invalidateChunkCache(level.dimension(), x, z);
                    if (mark(key, new ChunkPos(x, z))) {
                        queue.addLast(new ChunkPos(x, z));
                        dirty++;
                    }
                }
            }
        }
        LAST_SWEEP.put(key, now);
        if (dirty > 0) {
            StpConfig.debug("incremental flood: {} dirty chunks → {}", dirty, StpConfig.name(level.dimension().identifier()));
        }
    }

    /** 全量重灌（clear + enqueueRadius）之后调用：此刻流内一切区块皆新鲜，
     * 增量清扫的 since 从现在起算——否则下一轮增量会把全量刚发过的块再排一遍。 */
    public static void markSwept(UUID playerId, ResourceKey<Level> dim) {
        LAST_SWEEP.put(new StreamKey(playerId, dim), System.currentTimeMillis());
    }

    /** 该维度是否仍有活跃流（有人跟踪）。LevelChunkMixin 的邻块标脏闸门：
     * 世界生成期 setBlockState 每块数万次调用，非跟踪维度必须零开销跳过。 */
    public static boolean hasStreamFor(ResourceKey<Level> dim) {
        for (StreamKey k : QUEUES.keySet()) {
            if (k.dim().equals(dim)) return true;
        }
        return false;
    }

    /** 玩家断线清理。 */
    public static void onPlayerDisconnect(UUID playerId) {
        clear(playerId);
        LAST_SWEEP.keySet().removeIf(k -> k.player().equals(playerId));
    }

    private static boolean mark(StreamKey key, ChunkPos pos) {
        return MARKED.computeIfAbsent(key, k -> new HashSet<>()).add(pos.pack());
    }
}