package doctor_m.block.entity;

import doctor_m.register.DMBlockEntities;
import doctor_m.tardis.flight.TardisFadeTracks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import java.util.UUID;

public class TardisDoorBlockEntity extends BlockEntity {

    private Identifier appearanceId = null;
    private UUID tardisId = null;
    private boolean open = false;
    private boolean exterior = false;

    // 对端门的锚点（BOTI 门户渲染用）：另一侧门方块的位置、朝向与维度。
    // counterpartDim 是门户渲染的数据源查询键（StpClientState.portalLevelFor）——
    // 外门存内饰维度、内门存外壳维度；null = 未同步（旧存档/协议未到）→
    // 门户本轮不渲染该门，绝不回退到别的门的数据（多门池化的正确性前提）。
    private BlockPos counterpartPos = null;
    private Direction counterpartFacing = Direction.NORTH;
    private Identifier counterpartDim = null;

    // 淡入淡出状态（脉冲轨道制）：
    // 曲线与时长来自 TardisFadeTracks（DEMAT 185t / MAT 389t），不再是单一
    // FADE_DURATION 的线性插值。仍是临时状态：不存盘，仅经 update tag 同步，
    // 客户端本地递减 + 服务端同步递减，与旧架构一致。
    /** 本次过渡的剩余 tick 倒计时；0 = 已结束或无过渡。 */
    private int fadeTicks = 0;
    /** 本次过渡的总时长；0 = 无过渡（默认完全不透明）。 */
    private int fadeDuration = 0;
    /** true = 淡出（DEMAT 轨道），false = 淡入（MAT 轨道）。 */
    private boolean fadeOut = false;

    public TardisDoorBlockEntity(BlockPos pos, BlockState state) {
        super(DMBlockEntities.TARDIS_DOOR, pos, state);
    }

    // ---- getter / setter ----

    public Identifier getAppearance() {
        return appearanceId;
    }

    public void setAppearance(Identifier id) {
        if (id == null ? appearanceId == null : id.equals(appearanceId)) return;
        this.appearanceId = id;
        setChanged();
        syncToClient();
    }

    public UUID getTardisId() {
        return tardisId;
    }

    public void setTardisId(UUID id) {
        if (id == null ? tardisId == null : id.equals(tardisId)) return;
        this.tardisId = id;
        setChanged();
        syncToClient();
    }

    public boolean isOpen() {
        return open;
    }

    public void setOpen(boolean v) {
        if (this.open == v) return;
        this.open = v;
        setChanged();
        syncToClient();
    }

    public boolean isExterior() {
        return exterior;
    }

    public void setExterior(boolean v) {
        if (this.exterior == v) return;
        this.exterior = v;
        setChanged();
        syncToClient();
    }

    /**
     * 对端门锚点：一次设置位置 / 朝向 / 维度三项，只触发一次客户端同步。
     * 维度即门户渲染的数据源键，见 {@link #getCounterpartDim()}。
     */
    public void setCounterpart(BlockPos pos, Direction facing, Identifier dimension) {
        boolean same = (pos == null ? counterpartPos == null : pos.equals(counterpartPos))
                && facing == counterpartFacing
                && (dimension == null ? counterpartDim == null : dimension.equals(counterpartDim));
        if (same) return;
        this.counterpartPos = pos == null ? null : pos.immutable();
        this.counterpartFacing = facing == null ? Direction.NORTH : facing;
        this.counterpartDim = dimension;
        setChanged();
        syncToClient();
    }

    public BlockPos getCounterpartPos() {
        return counterpartPos;
    }

    public Direction getCounterpartFacing() {
        return counterpartFacing;
    }

    /**
     * 对侧维度（外门 = 内饰维度，内门 = 外壳维度）。
     * PortalViewManager 按它从 StpClientState 的预加载池取该门自己的数据。
     */
    public Identifier getCounterpartDim() {
        return counterpartDim;
    }

    // ---- 淡入淡出 ----

    public int getFadeTicks() {
        return fadeTicks;
    }

    /**
     * 0~1，1 = 完全不透明，0 = 完全透明。
     *
     * <p>激活中按轨道采样（fadeDuration - fadeTicks = 轨道内经过 tick）；
     * 结束后停在轨道终点（淡出 0 / 淡入 1）；无过渡时默认全不透明。
     */
    public float getFadeAlpha() {
        if (fadeDuration <= 0) return 1f;
        if (fadeTicks <= 0) return fadeOut ? 0f : 1f;
        int elapsed = fadeDuration - fadeTicks;
        return fadeOut ? TardisFadeTracks.dematAlpha(elapsed) : TardisFadeTracks.matAlpha(elapsed);
    }

    /** 淡出：DEMAT 脉冲轨道（27.5t 全实体保持 → 五次递进脉冲 → 185t 归零）。 */
    public void startFadeOut() {
        this.fadeOut = true;
        this.fadeDuration = TardisFadeTracks.DEMAT_DURATION_TICKS;
        this.fadeTicks = this.fadeDuration;
        setChanged();
        syncToClient();
    }

    /** 淡入：MAT 脉冲轨道（前 215t 隐身 → 镜像脉冲 → 389t 实体化）。 */
    public void startFadeIn() {
        this.fadeOut = false;
        this.fadeDuration = TardisFadeTracks.MAT_DURATION_TICKS;
        this.fadeTicks = this.fadeDuration;
        setChanged();
        syncToClient();
    }

    /** 取消过渡，回到完全不透明。 */
    public void clearFade() {
        this.fadeTicks = 0;
        this.fadeDuration = 0;
        this.fadeOut = false;
        setChanged();
        syncToClient();
    }

    /** 客户端每 tick 调用一次：推进本地动画。 */
    public void clientTick() {
        if (fadeTicks > 0) {
            fadeTicks--;
        }
    }

    /**
     * 服务端每 tick 调用一次：推进同一份倒计时。
     * 同步给客户端。若服务端不推进，{@code fadeTicks} 会永远停在轨道全长，
     * 之后任何一次同步（右键开关门、外观切换……）都会把这份「开场淡入」
     * 重发给客户端 —— 表现就是每次开关门都重播一遍显形动画。
     *
     * <p>走到 0 时无需归一化：{@link #getFadeAlpha()} 在 {@code fadeTicks == 0}
     * 时直接返回轨道终点值（淡出 0 / 淡入 1），状态天然中性。
     * 这里<b>不发网络包</b>：客户端自己也在递减，两边最终都会到 0；
     * 下一次自然同步时带出去的已经是中性值。
     */
    public void serverTick() {
        if (fadeTicks <= 0) return;
        fadeTicks--;
        if (fadeTicks == 0) {
            setChanged();
        }
    }

    // ---- NBT（存盘） ----

    @Override
    protected void saveAdditional(ValueOutput output) {
        super.saveAdditional(output);
        if (appearanceId != null) output.putString("appearance", appearanceId.toString());
        if (tardisId != null) output.putString("tardis_id", tardisId.toString());
        output.putBoolean("open", open);
        output.putBoolean("exterior", exterior);
        if (counterpartPos != null) {
            output.putInt("counterpart_x", counterpartPos.getX());
            output.putInt("counterpart_y", counterpartPos.getY());
            output.putInt("counterpart_z", counterpartPos.getZ());
            output.putString("counterpart_facing", counterpartFacing.getName());
        }
        if (counterpartDim != null) {
            output.putString("counterpart_dim", counterpartDim.toString());
        }
        // fade 状态不存盘 —— 临时状态
    }

    @Override
    protected void loadAdditional(ValueInput input) {
        super.loadAdditional(input);
        String app = input.getStringOr("appearance", "");
        if (!app.isEmpty()) appearanceId = Identifier.tryParse(app);
        String tid = input.getStringOr("tardis_id", "");
        if (!tid.isEmpty()) {
            try {
                tardisId = UUID.fromString(tid);
            } catch (IllegalArgumentException ignored) {}
        }
        open = input.getBooleanOr("open", false);
        exterior = input.getBooleanOr("exterior", false);
        counterpartFacing = Direction.byName(input.getStringOr("counterpart_facing", "north"));
        if (counterpartFacing == null) counterpartFacing = Direction.NORTH;
        int cx = input.getIntOr("counterpart_x", Integer.MIN_VALUE);
        if (cx != Integer.MIN_VALUE) {
            counterpartPos = new BlockPos(
                    cx, input.getIntOr("counterpart_y", 0), input.getIntOr("counterpart_z", 0));
        } else {
            counterpartPos = null;
        }
        // 旧存档缺键 → null：门户对该门安全降级（不渲染），不报错
        String cdim = input.getStringOr("counterpart_dim", "");
        counterpartDim = cdim.isEmpty() ? null : Identifier.tryParse(cdim);

        // ★ 客户端从 update tag 读到 fade 状态；磁盘加载时这些 key 不存在，
        // 用默认值（无过渡 → 完全不透明）。
        fadeTicks = input.getIntOr("fade_ticks", 0);
        fadeDuration = input.getIntOr("fade_duration", 0);
        fadeOut = input.getBooleanOr("fade_out", false);
    }

    // ---- 同步（网络） ----

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        CompoundTag tag = new CompoundTag();
        if (appearanceId != null) tag.putString("appearance", appearanceId.toString());
        if (tardisId != null) tag.putString("tardis_id", tardisId.toString());
        tag.putBoolean("open", open);
        tag.putBoolean("exterior", exterior);
        if (counterpartPos != null) {
            tag.putInt("counterpart_x", counterpartPos.getX());
            tag.putInt("counterpart_y", counterpartPos.getY());
            tag.putInt("counterpart_z", counterpartPos.getZ());
            tag.putString("counterpart_facing", counterpartFacing.getName());
        }
        if (counterpartDim != null) {
            tag.putString("counterpart_dim", counterpartDim.toString());
        }
        tag.putInt("fade_ticks", fadeTicks);
        tag.putInt("fade_duration", fadeDuration);
        tag.putBoolean("fade_out", fadeOut);
        return tag;
    }

    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    private void syncToClient() {
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(getBlockPos(), getBlockState(), getBlockState(), 2);
        }
    }
}