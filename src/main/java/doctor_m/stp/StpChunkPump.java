package doctor_m.stp;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

import java.util.*;

/**
 * 区块预发送的滴灌泵（多流版）。
 *
 * <p>队列键为 (玩家, 维度)：一个玩家可以同时有多条流在铺（站在两扇门之间），
 * 每条流独立预算 {@link StpConfig#CHUNK_SEND_PER_TICK}，全局另有
 *  总闸防多玩家 × 多维度爆带宽。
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

    /**
     * 把一个半径内的区块排进该玩家的该维度流（不立即发送）。
     * 从内圈到外圈依次排队；已排过的区块跳过，反复走动不膨胀队列。
     */
    public static void enqueueRadius(ServerPlayer player, ServerLevel level,
                                     int centerX, int centerZ, int radius) {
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
    }

    /** 清空某玩家全部流（断线）。 */
    public static void clear(UUID playerId) {
        QUEUES.keySet().removeIf(k -> k.player().equals(playerId));
        MARKED.keySet().removeIf(k -> k.player().equals(playerId));
    }

    /** 该玩家该维度流还剩多少区块（增量流冷加载门控用，P4）。 */
    public static int pending(UUID playerId, ResourceKey<net.minecraft.world.level.Level> dim) {
        Deque<ChunkPos> q = QUEUES.get(new StreamKey(playerId, dim));
        return q == null ? 0 : q.size();
    }

    /**
     * 每 tick 发送：每流独立预算 + 全局总闸。
     * 结构性修改全部延迟到遍历之后（见类头遍历纪律）。
     */
    public static void tick(MinecraftServer server) {
        if (QUEUES.isEmpty()) return;
        int globalBudget = StpConfig.GLOBAL_SEND_BUDGET_PER_TICK;

        // 离线玩家清扫：他们的流没人消费，会永久占位并卡住 pending() 门控
        QUEUES.keySet().removeIf(k -> {
            if (server.getPlayerList().getPlayer(k.player()) == null) {
                MARKED.remove(k);
                return true;
            }
            return false;
        });
        if (QUEUES.isEmpty()) return;

        List<Map.Entry<StreamKey, Deque<ChunkPos>>> snapshot =
                new ArrayList<>(QUEUES.entrySet());
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = player.getUUID();
            List<StreamKey> drained = null;
            for (Map.Entry<StreamKey, Deque<ChunkPos>> e : snapshot) {
                if (!e.getKey().player().equals(id)) continue;
                Deque<ChunkPos> queue = e.getValue();
                if (queue.isEmpty()) {

                    if (drained == null) drained = new ArrayList<>(2);
                    drained.add(e.getKey());
                    continue;
                }
                if (globalBudget <= 0) break;
                ServerLevel level = server.getLevel(e.getKey().dim());
                if (level == null) {

                    continue;
                }
                int budget = StpConfig.CHUNK_SEND_PER_TICK;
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
                if (queue.isEmpty()) {
                    if (drained == null) drained = new ArrayList<>(2);
                    drained.add(e.getKey());
                }
            }
            if (drained != null) {
                for (StreamKey key : drained) {
                    QUEUES.remove(key);
                    MARKED.remove(key);
                    StpConfig.debug("chunk pump drained {} / {}",
                            player.getGameProfile().name(), key.dim().identifier());
                }
            }
            if (globalBudget <= 0) break; // 总闸关死：剩余流留到下 tick
        }
    }

    /** 玩家断线清理。 */
    public static void onPlayerDisconnect(UUID playerId) {
        clear(playerId);
    }

    private static boolean mark(StreamKey key, ChunkPos pos) {
        return MARKED.computeIfAbsent(key, k -> new HashSet<>()).add(pos.pack());
    }
}