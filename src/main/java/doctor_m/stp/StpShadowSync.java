package doctor_m.stp;

import mosslib.core.dimension.DimensionTemplate;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 影世界服务端维持器：对预载中的玩家周期性重推对侧世界的数据流。
 *
 * <p>没有它，预构建影世界是一帧定格快照；有了它 + 客户端 tickShadowWorld，
 * 玩家可以站在门前看对面维度度过时间：太阳落山、怪物走动、地形被改。
 *
 * <p>三条流、三种节奏（编码缓存的主体是区块序列化，节奏按开销分层）：
 * <ul>
 * <li><b>prepare 重发（每 2s）</b>：dayTime 真值 + prepared 存活兜底。客户端
 *     onPrepare 走 reusable 分支只刷新时间快照，无副作用（enterNow=false
 *     不碰 loading 抑制位）。</li>
 * <li><b>区块重灌（每 6s）</b>：对侧地形改动（爆炸/建筑/风蚀）经
 *     StpChunkPump → replaceWithPacketData → chunkRevision++ → 门户网格重烘。
 *     客户端 CRC 去重保证未变的区块不触发重烘。间隔须覆盖
 *     StpManager 的 5s 编码缓存 TTL，否则回灌陈旧字节。</li>
 * <li><b>实体快照重推（每 10s）</b>：实体"结构真值"（创建/死亡/装备），与
 *     {@link StpDeltaStream} 的 10Hz 位置增量互补——快照管创建，增量管驱动。</li>
 * </ul>
 *
 * <p><b>单槽对偶不变量</b>：prepared 永远是"玩家当前不在的那一侧"。同步前按
 * 玩家所在维度筛方向（在主世界→同步 TARDIS 内饰；在 TARDIS 内→同步主世界），
 * 否则内外两条预载每 2s 互踢 prepared 槽位，两侧门户全部闪断。
 * {@link #oppositeOf} 是同一不变量对增量流的暴露。
 *
 * <p>注册：由 StpManager 的 static 块调用 {@link #register()}（服务器路径
 * 必经类加载，时序与原有 END_SERVER_TICK 钩子一致）。
 */
public final class StpShadowSync {
    private StpShadowSync() {}

    private static final int SYNC_INTERVAL_TICKS = 40;      // 2s：prepare 时钟真值
    private static final int CHUNK_REFRESH_EVERY = 3;       // 每 3 次同步（6s）重灌区块
    private static final int ENTITY_REFRESH_EVERY = 5;      // 每 5 次同步（10s）重推实体

    private static final class TardisEntry {
        final UUID tardisId;
        final ResourceKey<Level> dimension;
        final BlockPos center; // 内饰锚点；null = 未定锚（只发 prepare 不泵块）
        TardisEntry(UUID tardisId, ResourceKey<Level> dimension, BlockPos center) {
            this.tardisId = tardisId; this.dimension = dimension; this.center = center;
        }
    }

    private record WorldEntry(ResourceKey<Level> dimension, int centerX, int centerZ) {}

    private static final Map<UUID, TardisEntry> TARDIS_PRELOADS = new ConcurrentHashMap<>();
    private static final Map<UUID, WorldEntry> WORLD_PRELOADS = new ConcurrentHashMap<>();
    private static int clock;
    private static boolean registered;

    public static void register() {
        if (registered) return;
        registered = true;
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            clock++;
            if (clock % SYNC_INTERVAL_TICKS != 0) return;
            if (TARDIS_PRELOADS.isEmpty() && WORLD_PRELOADS.isEmpty()) return;
            for (Map.Entry<UUID, TardisEntry> e : TARDIS_PRELOADS.entrySet()) {
                syncTardis(server, e.getKey(), e.getValue());
            }
            for (Map.Entry<UUID, WorldEntry> e : WORLD_PRELOADS.entrySet()) {
                syncWorld(server, e.getKey(), e.getValue());
            }
        });
    }

    public static void trackTardis(UUID player, UUID tardisId, BlockPos interiorPos) {
        ResourceKey<Level> dim = ResourceKey.create(
                Registries.DIMENSION, DimensionTemplate.dimensionIdFor(tardisId));
        TARDIS_PRELOADS.put(player, new TardisEntry(tardisId, dim, interiorPos));
    }

    public static void untrackTardis(UUID player) { TARDIS_PRELOADS.remove(player); }

    public static void trackWorld(UUID player, ResourceKey<Level> dim, int cx, int cz) {
        WORLD_PRELOADS.put(player, new WorldEntry(dim, cx, cz));
    }

    /** 在"完全离开世界预载"的逻辑处调用；不调用的影响：每 2s 一个小包 + 对侧 prepared 常驻。 */
    public static void untrackWorld(UUID player) { WORLD_PRELOADS.remove(player); }

    // ===== 同步方向筛选：只同步玩家不在的那一侧（单槽对偶） =====

    private static void syncTardis(MinecraftServer server, UUID playerId, TardisEntry entry) {
        ServerPlayer player = server.getPlayerList().getPlayer(playerId);
        if (player == null) return;
        if (player.level().dimension().equals(entry.dimension)) return; // 人已在内饰，world 条目负责对侧
        StpManager.sendPrepare(server, player, entry.tardisId, entry.dimension, false, 0);
        boolean chunkTurn = clock % (SYNC_INTERVAL_TICKS * CHUNK_REFRESH_EVERY) == 0;
        if (chunkTurn && entry.center != null) {
            ServerLevel level = server.getLevel(entry.dimension);
            if (level != null) {
                StpChunkPump.enqueueRadius(player, level,
                        entry.center.getX(), entry.center.getZ(), StpConfig.TARDIS_PRELOAD_RADIUS);
            }
        }
        boolean entityTurn = clock % (SYNC_INTERVAL_TICKS * ENTITY_REFRESH_EVERY) == 0;
        if (entityTurn && entry.center != null) {
            ServerLevel level = server.getLevel(entry.dimension);
            if (level != null) {
                StpManager.requestEntitySnapshot(server, level,
                        entry.center.getX(), entry.center.getZ(), player);
            }
        }
    }

    private static void syncWorld(MinecraftServer server, UUID playerId, WorldEntry entry) {
        ServerPlayer player = server.getPlayerList().getPlayer(playerId);
        if (player == null) return;
        if (player.level().dimension().equals(entry.dimension)) return; // 人已在主世界，tardis 条目负责对侧
        StpManager.sendPrepare(server, player, playerId, entry.dimension, false, 0);
        boolean chunkTurn = clock % (SYNC_INTERVAL_TICKS * CHUNK_REFRESH_EVERY) == 0;
        boolean entityTurn = clock % (SYNC_INTERVAL_TICKS * ENTITY_REFRESH_EVERY) == 0;
        if (!chunkTurn && !entityTurn) return;
        ServerLevel level = server.getLevel(entry.dimension);
        if (level == null) return;
        if (chunkTurn) {
            StpChunkPump.enqueueRadius(player, level,
                    entry.centerX(), entry.centerZ(), StpConfig.WORLD_PRELOAD_RADIUS);
        }
        if (entityTurn) {
            StpManager.requestEntitySnapshot(server, level,
                    entry.centerX(), entry.centerZ(), player);
        }
    }

    // ============================================================
    // 增量流查询（StpDeltaStream 用；服务器线程调用）
    // ============================================================
    /** 对侧（prepared 侧）描述：维度 + 扫描锚点。center 为 null = 只发 prepare 不泵数据。 */
    record Opposite(ResourceKey<Level> dimension, BlockPos center) {}

    /**
     * 玩家当前"对面"的维度与锚点。沿用单槽对偶不变量：prepared 永远是玩家不在
     * 的那一侧——在主世界→内饰条目；在内饰→主世界条目；其余（无跟踪等）→ null。
     */
    static Opposite oppositeOf(ServerPlayer player) {
        UUID id = player.getUUID();
        ResourceKey<Level> playerDim = player.level().dimension();
        TardisEntry t = TARDIS_PRELOADS.get(id);
        if (t != null && !playerDim.equals(t.dimension)) {
            return new Opposite(t.dimension, t.center);
        }
        WorldEntry w = WORLD_PRELOADS.get(id);
        if (w != null && !playerDim.equals(w.dimension)) {
            // 主世界条目只有 X/Z 锚（扫描 Y 全高度），Y 取玩家脚位占位
            return new Opposite(w.dimension,
                    new BlockPos(w.centerX(), player.getBlockY(), w.centerZ()));
        }
        return null;
    }

    static boolean isTracked(UUID playerId) {
        return TARDIS_PRELOADS.containsKey(playerId) || WORLD_PRELOADS.containsKey(playerId);
    }

    /** 当前有对侧跟踪的全部玩家（副本；增量流遍历用）。 */
    static Set<UUID> trackedPlayers() {
        Set<UUID> out = new HashSet<>();
        out.addAll(TARDIS_PRELOADS.keySet());
        out.addAll(WORLD_PRELOADS.keySet());
        return out;
    }
}