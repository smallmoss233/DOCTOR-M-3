package doctor_m.command;

import com.mojang.brigadier.context.CommandContext;
import doctor_m.network.OpenAppearanceScreenPayload;
import doctor_m.network.OpenInteriorScreenPayload;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.interior.TardisInteriorRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * 交互类子命令：门开关、打开外观 / 内饰选择界面。
 *
 * <p>这些命令的产物是"对 TARDIS 做一次即时操作"或"给玩家弹一个界面"，
 * 与生命周期（创建/删除）和飞行（目的地/油门）区分开。
 *
 * <p>寻址由 {@link TardisCommandSupport#TARDIS} 解析，签名统一 {@code (ctx, data)}。
 */
public final class TardisInteractionCommands {

    private TardisInteractionCommands() {}

    // =========================================================
    // 门
    // =========================================================

    static int setDoor(CommandSourceStack source, TardisData data, boolean open) {
        TardisManager.setDoorOpen(source.getServer(), data, open);
        source.sendSuccess(() -> Component.translatable(
                open ? "doctor_m.command.tardis.door.opened" : "doctor_m.command.tardis.door.closed",
                data.id().toString()), false);
        return 1;
    }

    // =========================================================
    // 外观界面
    // =========================================================

    /** player 可空（控制台走 id 路径）——弹界面必须有玩家，空则 player_only，同旧行为。 */
    static int openAppearance(CommandContext<CommandSourceStack> ctx, TardisData data) {
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.translatable("doctor_m.command.error.player_only"));
            return 0;
        }
        ServerPlayNetworking.send(player, new OpenAppearanceScreenPayload(data.id(), data.appearanceId()));
        source.sendSuccess(() -> Component.translatable(
                "doctor_m.command.tardis.appearance.opened", data.id().toString()), false);
        return 1;
    }

    // =========================================================
    // 内饰界面
    // =========================================================

    static int openInterior(CommandContext<CommandSourceStack> ctx, TardisData data) {
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.translatable("doctor_m.command.error.player_only"));
            return 0;
        }
        var list = TardisInteriorRegistry.getAvailableInteriors(source.getServer());
        ServerPlayNetworking.send(player, new OpenInteriorScreenPayload(data.id(), data.interiorId(), list));
        source.sendSuccess(() -> Component.translatable(
                "doctor_m.command.tardis.interior.opened", data.id().toString()), false);
        return 1;
    }
}