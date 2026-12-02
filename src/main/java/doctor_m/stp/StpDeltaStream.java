package doctor_m.stp;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.portal.PortalForcer;
import net.minecraft.world.phys.AABB;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 影世界实体增量流（服务端）：每 2 tick diff 门区域实体，只发"动了/消失"的部分。
 *
 * <p>与 {@link StpManager#requestEntitySnapshot} 的分工：快照负责<b>创建</b>
 * （NBT 重建，10s 低频），本流负责<b>驱动</b>（位置/姿态真值，10Hz 高频）。
 * 客户端对增量走原版 lerp 链路（见 StpClientState.applyEntityDelta），
 * 位移累进 walkAnimation/limbSwing——走路、游泳摆尾动画自动出来。
 *
 * <p><b>双框扫描</b>：增量框 24 格（=快照半径）、存在框 32 格。两框之间是
 * 静默灰区——实体在这里"保留但不发"，防止游荡的怪在边界上反复进出造成
 * gone→重建→gone 的闪断；超出存在框才判 gone（客户端渲染端按 16 格 AABB
 * 自行剔除，灰区里多保留的不会画出来）。
 *
 * <p><b>观察者无需特判</b>：增量框在玩家不在的维度（单槽对偶），观察者自己
 * 不可能出现在扫描结果里；同一维度站在门边的其他玩家会正常进入流——这正是
 * "透过门看到朋友"的数据来源。
 *
 * <p>开销：每玩家每 2 tick 一次 5×5 区块表查询（已加载时近零）+ 一段实体
 * section 索引查询。带宽：单个移动实体 ~30B/包 × 5 包/s，十个怪也就 1.5KB/s。
 *
 * <p>注册：由 StpManager 的 static 块调用（与 StpShadowSync 同时机）。
 */
public final class StpDeltaStream {
    private StpDeltaStream() {}

    private static final int PUMP_INTERVAL_TICKS = 2;      // 10Hz
    private static final double DELTA_RADIUS = 24.0;       // 增量扫描半径 = 快照半径
    private static final double PRESENCE_RADIUS = 32.0;    // 超出它才判 gone
    private static final float POS_EPSILON = 0.015625f;    // 1/64 格
    private static final float ROT_EPSILON = 0.5f;         // 度

    /**
     * 玩家 → (实体 uuid → 上次发送的 [x,y,z,bodyYaw,headYaw,pitch])。
     * 仅服务器线程访问（END_SERVER_TICK），value 用普通 HashMap 即可；
     * 外层 ConcurrentHashMap 只是沿用项目习惯，无并发语义要求。
     */
    private static final Map<UUID, Map<UUID, float[]>> LAST = new ConcurrentHashMap<>();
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
        if (tracked.isEmpty()) return;
        for (UUID playerId : tracked) {
            ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            if (player == null) continue;
            StpShadowSync.Opposite opp = StpShadowSync.oppositeOf(player);
            if (opp == null || opp.center() == null) continue;
            ServerLevel level = server.getLevel(opp.dimension());
            if (level == null) continue;
            try {
                scanAndSend(player, level, opp.center());
            } catch (Throwable t) {
                StpConfig.warn("delta scan failed for {}: {}",
                        player.getName().getString(), t.toString());
            }
        }
    }

    private static void scanAndSend(ServerPlayer player, ServerLevel level, BlockPos center) {

        ChunkPos ticketPos = new ChunkPos(center.getX() >> 4, center.getZ() >> 4);

        level.getChunkSource().addTicketWithRadius(
                TicketType.PORTAL, ticketPos, PortalForcer.TICKET_RADIUS);

        int r = (int) PRESENCE_RADIUS;
        int minCX = (center.getX() - r) >> 4;
        int maxCX = (center.getX() + r) >> 4;
        int minCZ = (center.getZ() - r) >> 4;
        int maxCZ = (center.getZ() + r) >> 4;
        for (int cx = minCX; cx <= maxCX; cx++) {
            for (int cz = minCZ; cz <= maxCZ; cz++) {
                level.getChunk(cx, cz);
            }
        }
        double bx = center.getX() + 0.5;
        double bz = center.getZ() + 0.5;
        AABB deltaBox = new AABB(bx - DELTA_RADIUS, level.getMinY(), bz - DELTA_RADIUS,
                bx + DELTA_RADIUS, level.getMaxY(), bz + DELTA_RADIUS);
        AABB presenceBox = new AABB(bx - PRESENCE_RADIUS, level.getMinY(), bz - PRESENCE_RADIUS,
                bx + PRESENCE_RADIUS, level.getMaxY(), bz + PRESENCE_RADIUS);

        Map<UUID, float[]> last = LAST.computeIfAbsent(player.getUUID(), k -> new HashMap<>());
        List<StpPackets.StpEntityDeltaS2C.Entry> entries = new ArrayList<>();
        Set<UUID> present = new HashSet<>();
        for (Entity e : level.getEntities((Entity) null, presenceBox)) {
            if (e.isSpectator() || !e.isAlive() || e.isPassenger()) continue;
            present.add(e.getUUID());
            // 静默灰区：保留（不判 gone）但不发增量
            if (!e.getBoundingBox().intersects(deltaBox)) continue;
            float[] snap = snapshotOf(e);
            float[] prev = last.get(e.getUUID());
            if (prev == null || moved(prev, snap)) {
                last.put(e.getUUID(), snap);
                entries.add(toEntry(e, snap));
            }
        }
        List<UUID> gone = new ArrayList<>();
        for (Iterator<UUID> it = last.keySet().iterator(); it.hasNext(); ) {
            UUID id = it.next();
            if (!present.contains(id)) {
                gone.add(id);
                it.remove();
            }
        }
        // 验证计数器：必须在空判 return 之前——"present 掉 0"恰恰发生在
        // entries/gone 双空的时刻，放 return 之后永远看不到。确诊后可删。
        StpConfig.debug("delta scan {}: present={} entries={} gone={}",
                level.dimension().identifier(), present.size(), entries.size(), gone.size());
        if (entries.isEmpty() && gone.isEmpty()) return;
        ServerPlayNetworking.send(player, new StpPackets.StpEntityDeltaS2C(
                level.dimension().identifier(), entries, gone));
    }

    /** getYHeadRot 在 LivingEntity 上（非生物无头转，回退身体朝向）。 */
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
