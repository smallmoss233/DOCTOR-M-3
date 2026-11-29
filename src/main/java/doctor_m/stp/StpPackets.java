package doctor_m.stp;

import mosslib.core.api.PayloadRegistrar;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.UUID;

public final class StpPackets {

    private StpPackets() {}

    private static final PayloadRegistrar REG = new PayloadRegistrar("doctor_m");

    public static final CustomPacketPayload.Type<StpPrepareS2C> PREPARE_S2C =
            REG.s2c("stp_prepare", StpPrepareS2C.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpChunkRequestC2S> CHUNK_REQUEST_C2S =
            REG.c2s("stp_chunk_req", StpChunkRequestC2S.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpChunkS2C> CHUNK_S2C =
            REG.s2c("stp_chunk", StpChunkS2C.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpEntitiesS2C> ENTITIES_S2C =
            REG.s2c("stp_entities", StpEntitiesS2C.STREAM_CODEC);

    public static void register() {
        REG.commit();
    }

    /**
     * 服务端 → 客户端：准备进入目标维度。8 字段超出 composite 上限，手写 codec。
     *
     * <p><b>dayTime</b>：构造时刻<b>目标维度</b>的 tick 快照，-1 = 未同步。
     * lightmap 全局唯一、由玩家所在维度驱动——玩家站在 fixed_time 内饰里主
     * lightmap 恒正午，对侧天光恒亮；客户端拿它自行算昼夜压暗
     * （PortalViewManager.computeSkyFactor）。内饰 hasSkyLight=false，
     * 客户端直接短路不消费此值。
     */
    public record StpPrepareS2C(
            UUID sessionId,
            Identifier dimensionId,
            Identifier dimensionTypeId,
            long biomeZoomSeed,
            int seaLevel,
            boolean enterNow,
            int preloadRadiusChunks,
            long dayTime
    ) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, StpPrepareS2C> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public StpPrepareS2C decode(RegistryFriendlyByteBuf buf) {
                return new StpPrepareS2C(
                        UUIDUtil.STREAM_CODEC.decode(buf),
                        Identifier.STREAM_CODEC.decode(buf),
                        Identifier.STREAM_CODEC.decode(buf),
                        buf.readVarLong(),
                        buf.readVarInt(),
                        buf.readBoolean(),
                        buf.readVarInt(),
                        buf.readVarLong()
                );
            }

            @Override
            public void encode(RegistryFriendlyByteBuf buf, StpPrepareS2C v) {
                UUIDUtil.STREAM_CODEC.encode(buf, v.sessionId());
                Identifier.STREAM_CODEC.encode(buf, v.dimensionId());
                Identifier.STREAM_CODEC.encode(buf, v.dimensionTypeId());
                buf.writeVarLong(v.biomeZoomSeed());
                buf.writeVarInt(v.seaLevel());
                buf.writeBoolean(v.enterNow());
                buf.writeVarInt(v.preloadRadiusChunks());
                buf.writeVarLong(v.dayTime());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return PREPARE_S2C;
        }
    }

    public record StpChunkRequestC2S(
            Identifier dimensionId,
            int chunkX,
            int chunkZ
    ) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, StpChunkRequestC2S> STREAM_CODEC = StreamCodec.composite(
                Identifier.STREAM_CODEC, StpChunkRequestC2S::dimensionId,
                ByteBufCodecs.VAR_INT, StpChunkRequestC2S::chunkX,
                ByteBufCodecs.VAR_INT, StpChunkRequestC2S::chunkZ,
                StpChunkRequestC2S::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return CHUNK_REQUEST_C2S;
        }
    }

    public record StpChunkS2C(
            Identifier dimensionId,
            int chunkX,
            int chunkZ,
            byte[] packetData
    ) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, StpChunkS2C> STREAM_CODEC = StreamCodec.composite(
                Identifier.STREAM_CODEC, StpChunkS2C::dimensionId,
                ByteBufCodecs.VAR_INT, StpChunkS2C::chunkX,
                ByteBufCodecs.VAR_INT, StpChunkS2C::chunkZ,
                ByteBufCodecs.BYTE_ARRAY, StpChunkS2C::packetData,
                StpChunkS2C::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return CHUNK_S2C;
        }
    }

    /**
     * 服务端 → 客户端：目标维度门周围一圈的实体快照（NBT）。
     *
     * <p>原版区块包不含实体——实体走独立 AddEntity 包族，且客户端 handler
     * 绑定当前连接的 level，无法用于预构建实例，所以走 NBT 路线：服务端
     * save 收集、客户端 loadEntitiesRecursive 在 prepared level 重建。NBT
     * 自带全部 synched data（盔甲架姿势/展示框物品/掉落物 stack/坐垫颜色），
     * 实体不入 tick 循环，位置定格在快照时刻——与门户烘焙语义一致。
     *
     * <p>空列表也发：客户端按"清空旧实体"处理，保证实体全撤走能正确反映。
     * 该通道后续由影世界复用（服务端周期重推 → 门内实体活起来）。
     */
    public record StpEntitiesS2C(
            Identifier dimensionId,
            byte[] nbtData
    ) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, StpEntitiesS2C> STREAM_CODEC = StreamCodec.composite(
                Identifier.STREAM_CODEC, StpEntitiesS2C::dimensionId,
                ByteBufCodecs.BYTE_ARRAY, StpEntitiesS2C::nbtData,
                StpEntitiesS2C::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ENTITIES_S2C;
        }
    }
}