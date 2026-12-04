package doctor_m.stp;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.PortalForcer;
import net.minecraft.world.phys.AABB;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 影世界实体增量流（多流版）：对每个"玩家 × 对侧维度"独立 diff 扫描。
 *
 * <p>LAST 状态按 (玩家, 维度) 分桶——同一玩家看两扇门时，两条流互不干扰。
 * 双框灰区滞回（增量 24 / 存在 32）语义不变，per 流生效。
 *
 * <p>区块暖机票据（P3）：26.3 的 TicketType 注册入口收窄（旧 create 重载不存在，
 * 自建短超时类型不可行），复用原版 PORTAL 类型 + 本类自行对账：
 * <ul>
 * <li>扫描进行时每次重加即续期（新票务系统里重加会重置过期计时）；</li>
 * <li>玩家离开某条流的扫描范围 / 下线 / 注销 → {@link #reconcileTickets}
 * 在下一个泵周期内显式 removeTicketWithRadius，主动释放；
 * <li>对账兜底：即使移除因任何原因失效，PORTAL 自身也有时长上限，不会永久悬空。
 * </ul>
 * 注意与原版传送门共用类型：若原版恰在同区块放了 PORTAL 票据，我们的移除会
 * 提前收掉它——原版下次使用传送门时会自补，影响可忽略。
 *
 * <p>冷加载门控（P4）：泵未排空 = 该维度还在预热，跳过扫描——避免对侧维度
 * 闲置卸载后首拍 36 个区块同步加载的尖峰；泵本来就是滴灌预热同一片区域。
 */
public final class StpDeltaStream {
    private StpDeltaStream() {}

    private static final int PUMP_INTERVAL_TICKS = 2;
    private static final double DELTA_RADIUS = 24.0;
    private static final double PRESENCE_RADIUS = 32.0;
    private static final float POS_EPSILON = 0.015625f;
    private static final float ROT_EPSILON = 0.5f;

    /** 暖机票据：复用原版 PORTAL（见类头 P3 说明——26.3 无法自建类型）。 */
    private static final TicketType WARMUP = TicketType.PORTAL;

    /** 玩家 → (维度 → (实体 uuid → 上次发送快照 + 连续缺席计数))。仅服务器线程访问。 */
    private static final Map<UUID, Map<ResourceKey<Level>, Map<UUID, Tracked>>> LAST = new ConcurrentHashMap<>();

    /** 玩家 → (维度 → 已放置暖机票据的区块坐标集合)：对账用。仅服务器线程访问。 */
    private static final Map<UUID, Map<ResourceKey<Level>, Set<ChunkPos>>> TICKETS = new HashMap<>();

    /** 本泵周期实际扫描过的 (玩家 → 维度集合)：对账依据，每周期清空。仅服务器线程访问。 */
    private static final Map<UUID, Set<ResourceKey<Level>>> SCANNED = new HashMap<>();

    private static int clock;
    private static boolean registered;

    public static void register() {
        if (registered) return;
        registered = true;
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            clock++;
            if (clock % PUMP_INTERVAL_TICKS != 0) return;
            try {
                pump(server);
            } catch (Throwable t) {
                StpConfig.warn("delta pump crashed: {}", t.toString());
            }
        });
    }

    private static void pump(MinecraftServer server) {
        LAST.keySet().removeIf(id -> !StpShadowSync.isTracked(id));
        Set<UUID> tracked = StpShadowSync.trackedPlayers();
        SCANNED.clear();
        if (tracked.isEmpty()) { releaseAllTickets(server); return; }

        for (UUID playerId : tracked) {
            ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            if (player == null) continue;

            // 按 (维度) 聚合该玩家的所有门：同一维度多门必须合成一条流。
            Map<ResourceKey<Level>, List<StpShadowSync.Opposite>> byDim = new LinkedHashMap<>();
            for (StpShadowSync.Opposite opp : StpShadowSync.oppositesOf(player)) {
                byDim.computeIfAbsent(opp.dimension(), k -> new ArrayList<>()).add(opp);
            }

            for (Map.Entry<ResourceKey<Level>, List<StpShadowSync.Opposite>> en : byDim.entrySet()) {
                ServerLevel level = server.getLevel(en.getKey());
                if (level == null) continue;
                try {
                    scanAndSend(player, level, en.getValue());
                } catch (Throwable t) {
                    StpConfig.warn("delta scan failed for {}: {}",
                            player.getName().getString(), t.toString());
                }
            }
        }
        reconcileTickets(server);
    }

    /** gone 判定需要的连续缺席拍数（滞回），与 24/32 双框灰区同一套哲学。 */
    private static final int GONE_GRACE_SCANS = 3;

    /** 跟踪状态：快照 + 连续缺席计数。 */
    private record Tracked(float[] snap, int misses) {}

    private static void scanAndSend(ServerPlayer player, ServerLevel level,
                                    List<StpShadowSync.Opposite> opps) {
        UUID playerId = player.getUUID();
        ResourceKey<Level> dim = level.dimension();

        // 先标记本流"仍活跃"（reconcileTickets 依据），与门控无关。
        SCANNED.computeIfAbsent(playerId, k -> new HashSet<>()).add(dim);

        // ===== Fix A：票据先行（必须在 P4 门控之前） =====
        // 旧版票据在门控之后才加：冷加载窗口 + 每 6s 重灌窗口都得不到续期，
        // 全靠 PORTAL 300 tick 超时兜底；多流抢预算排空超 15s 时票据真过期 →
        // 区块真卸载 → 实体进 gone。票据异步生效，提前放不造成同步加载尖峰
        // （尖峰风险在下面的 getChunk，继续由门控管）。
        Set<ChunkPos> tickets = TICKETS
                .computeIfAbsent(playerId, k -> new HashMap<>())
                .computeIfAbsent(dim, k -> new HashSet<>());
        for (StpShadowSync.Opposite opp : opps) {
            ChunkPos ticketPos = new ChunkPos(opp.anchor().getX() >> 4, opp.anchor().getZ() >> 4);
            level.getChunkSource().addTicketWithRadius(WARMUP, ticketPos, PortalForcer.TICKET_RADIUS);
            tickets.add(ticketPos);
        }

        Map<UUID, Tracked> last = LAST
                .computeIfAbsent(playerId, k -> new HashMap<>())
                .computeIfAbsent(dim, k -> new HashMap<>());

        // ===== Fix B：P4 门控只保护首次冷加载 =====
        // last 为空 = 本流还没有基线（刚 track / 实体全走光）：泵未排空说明区块
        // 还没铺完，跳过扫描避免同步加载尖峰（P4 原意）。
        // last 非空 = 热流：周期重灌让 pending 每 6s 重新 >0（169/4≈43 tick
        // 内饰、289/4≈73 tick 主世界），若照样整流跳过，增量流 36%~61% 时间
        // 停摆——客户端 lerp 走完就地冻结，门控重开第一拍把停摆期间的全部位移
        // 压进 3 tick 插值 → 活跃生物（鸡）的周期性"瞬移"。
        // 热流的扫描半径（presence 32 格 = 5×5 chunk）早被上面 7×7 票据保活，
        // getChunk 全命中，零尖峰。
        if (last.isEmpty() && StpChunkPump.pending(playerId, dim) > 0) return;

        Set<UUID> present = new HashSet<>();
        List<StpPackets.StpEntityDeltaS2C.Entry> entries = new ArrayList<>();

        for (StpShadowSync.Opposite opp : opps) {
            BlockPos center = opp.anchor();
            // （ticket 两行已挪到门控之前，此处不再重复加票）
            int r = (int) PRESENCE_RADIUS;
            for (int cx = (center.getX() - r) >> 4; cx <= (center.getX() + r) >> 4; cx++) {
                for (int cz = (center.getZ() - r) >> 4; cz <= (center.getZ() + r) >> 4; cz++) {
                    level.getChunk(cx, cz);
                }
            }
            double bx = center.getX() + 0.5, bz = center.getZ() + 0.5;
            AABB deltaBox = new AABB(bx - DELTA_RADIUS, level.getMinY(), bz - DELTA_RADIUS,
                    bx + DELTA_RADIUS, level.getMaxY(), bz + DELTA_RADIUS);
            AABB presenceBox = new AABB(bx - PRESENCE_RADIUS, level.getMinY(), bz - PRESENCE_RADIUS,
                    bx + PRESENCE_RADIUS, level.getMaxY(), bz + PRESENCE_RADIUS);
            for (Entity e : level.getEntities((Entity) null, presenceBox)) {
                if (e.isSpectator() || !e.isAlive() || e.isPassenger()) continue;
                present.add(e.getUUID());
                if (!e.getBoundingBox().intersects(deltaBox)) continue;
                float[] snap = snapshotOf(e);
                Tracked prev = last.get(e.getUUID());
                if (prev == null || moved(prev.snap(), snap)) {
                    last.put(e.getUUID(), new Tracked(snap, 0));
                    entries.add(toEntry(e, snap));
                } else if (prev.misses() != 0) {
                    last.put(e.getUUID(), new Tracked(prev.snap(), 0));
                }
            }
        }

        // gone 带滞回：present 是每拍重建的瞬时集合，单帧缺席就判 gone 等于把
        // 客户端实体删掉——这就是"出现一会就消失"。
        List<UUID> gone = new ArrayList<>();
        for (Iterator<Map.Entry<UUID, Tracked>> it = last.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<UUID, Tracked> en = it.next();
            if (present.contains(en.getKey())) continue;
            int n = en.getValue().misses() + 1;
            if (n >= GONE_GRACE_SCANS) {
                gone.add(en.getKey());
                it.remove();
            } else {
                en.setValue(new Tracked(en.getValue().snap(), n));
            }
        }

        StpConfig.debug("delta scan {}: present={} entries={} gone={}",
                dim.identifier(), present.size(), entries.size(), gone.size());

        if (!entries.isEmpty() || !gone.isEmpty()) {
            ServerPlayNetworking.send(player,
                    new StpPackets.StpEntityDeltaS2C(dim.identifier(), entries, gone));
        }
    }

    /**
     * 票据对账：本周期没扫到的 (玩家, 维度) → 释放其暖机票据。
     * 逐条目粒度——多门并存时只释放真正离开的那条流，别的门不受影响；
     * 玩家整条流消失（走进对侧维度 / 下线）→ 该玩家全部释放。
     */
    private static void reconcileTickets(MinecraftServer server) {
        for (Iterator<Map.Entry<UUID, Map<ResourceKey<Level>, Set<ChunkPos>>>> pit = TICKETS.entrySet().iterator(); pit.hasNext(); ) {
            Map.Entry<UUID, Map<ResourceKey<Level>, Set<ChunkPos>>> e = pit.next();
            Set<ResourceKey<Level>> scanned = SCANNED.get(e.getKey());
            Map<ResourceKey<Level>, Set<ChunkPos>> dims = e.getValue();
            if (scanned == null || scanned.isEmpty()) {
                for (Map.Entry<ResourceKey<Level>, Set<ChunkPos>> d : dims.entrySet()) {
                    releaseTickets(server, d.getKey(), d.getValue());
                }
                pit.remove();
                continue;
            }
            for (Iterator<Map.Entry<ResourceKey<Level>, Set<ChunkPos>>> dit = dims.entrySet().iterator(); dit.hasNext(); ) {
                Map.Entry<ResourceKey<Level>, Set<ChunkPos>> d = dit.next();
                if (scanned.contains(d.getKey())) continue;
                releaseTickets(server, d.getKey(), d.getValue());
                dit.remove();
            }
            if (dims.isEmpty()) pit.remove();
        }
    }

    private static void releaseAllTickets(MinecraftServer server) {
        for (Map.Entry<UUID, Map<ResourceKey<Level>, Set<ChunkPos>>> e : TICKETS.entrySet()) {
            for (Map.Entry<ResourceKey<Level>, Set<ChunkPos>> d : e.getValue().entrySet()) {
                releaseTickets(server, d.getKey(), d.getValue());
            }
        }
        TICKETS.clear();
    }

    private static void releaseTickets(MinecraftServer server, ResourceKey<Level> dim, Set<ChunkPos> positions) {
        for (ChunkPos pos : positions) {
            releaseTicket(server, dim, pos);
        }
    }

    private static void releaseTicket(MinecraftServer server, ResourceKey<Level> dim, ChunkPos pos) {
        ServerLevel level = server.getLevel(dim);
        if (level == null) return;
        try {
            level.getChunkSource().removeTicketWithRadius(WARMUP, pos, PortalForcer.TICKET_RADIUS);
        } catch (Throwable t) {
            StpConfig.warn("releasing warmup ticket failed: {}", t.toString());
        }
    }

    private static float[] snapshotOf(Entity e) {
        float head = e instanceof LivingEntity le ? le.getYHeadRot() : e.getYRot();
        return new float[]{
                (float) e.getX(), (float) e.getY(), (float) e.getZ(),
                e.getYRot(), head, e.getXRot()
        };
    }

    private static boolean moved(float[] prev, float[] cur) {
        for (int i = 0; i < 3; i++) {
            if (Math.abs(prev[i] - cur[i]) > POS_EPSILON) return true;
        }
        for (int i = 3; i < 6; i++) {
            if (Math.abs(prev[i] - cur[i]) > ROT_EPSILON) return true;
        }
        return false;
    }

    private static StpPackets.StpEntityDeltaS2C.Entry toEntry(Entity e, float[] s) {
        byte flags = e.isSprinting() ? StpPackets.StpEntityDeltaS2C.FLAG_SPRINT : 0;
        return new StpPackets.StpEntityDeltaS2C.Entry(
                e.getUUID(), s[0], s[1], s[2], s[3], s[4], s[5],
                (byte) e.getPose().ordinal(), flags);
    }
}