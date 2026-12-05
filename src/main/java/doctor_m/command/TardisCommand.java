package doctor_m.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.tree.LiteralCommandNode;
import mosslib.core.api.CommandApi;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

/**
 * {@code /doctor_m} 命令树。
 *
 * <h2>本类只负责"结构"</h2>
 * 这里只声明命令层级与参数，业务实现按领域分散在：
 * <ul>
 * <li>{@link TardisLifecycleCommands} —— 创建 / 传送 / 删除 / 查询 / 列表</li>
 * <li>{@link TardisInteractionCommands} —— 门开关、外观 / 内饰界面</li>
 * <li>{@link TardisFlightCommands} —— 目的地 / 油门 / 制动</li>
 * <li>{@link TardisCommandSupport} —— 参数建议、TARDIS 寻址语义、ID / 维度解析</li>
 * <li>{@link TardisDebugCommand} —— {@code debug} 子命令</li>
 * </ul>
 *
 * <p>寻址语义集中在 {@link TardisCommandSupport#TARDIS}（{@code CommandApi.CommandTarget}），
 * 树形状由 {@link CommandApi} 组合子提供：dual = 附近/按 id 双寻址，byId = 仅按 id，
 * xyz = 坐标链零件。业务方法签名统一为 {@code (ctx, data)}——目标已解析好。
 */
public final class TardisCommand {

    private TardisCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        // 深子树先建局部变量：主链行行闭合，尾部括号深度 ≤3，抄不错
        LiteralArgumentBuilder<CommandSourceStack> dest = Commands.literal("dest")
                .then(CommandApi.xyz(
                        CommandApi.nearbyExecutor(TardisCommandSupport.TARDIS, TardisFlightCommands::setDestNearby),
                        CommandApi.nearbyExecutor(TardisCommandSupport.TARDIS, TardisFlightCommands::setDestNearbyWithDim),
                        TardisCommandSupport.DIMENSION_IDS))
                .then(CommandApi.idNode(TardisCommandSupport.TARDIS)
                        .then(CommandApi.xyz(
                                CommandApi.byIdExecutor(TardisCommandSupport.TARDIS, TardisFlightCommands::setDestById),
                                CommandApi.byIdExecutor(TardisCommandSupport.TARDIS, TardisFlightCommands::setDestByIdWithDim),
                                TardisCommandSupport.DIMENSION_IDS)));

        LiteralArgumentBuilder<CommandSourceStack> throttle = Commands.literal("throttle")
                .then(Commands.argument("tier", IntegerArgumentType.integer(0, 4))
                        .executes(CommandApi.nearbyExecutor(TardisCommandSupport.TARDIS,
                                TardisFlightCommands::setThrottleFromCtx))
                        .then(CommandApi.idArgument(TardisCommandSupport.TARDIS,
                                TardisFlightCommands::setThrottleFromCtx)));

        LiteralCommandNode<CommandSourceStack> root = dispatcher.register(Commands.literal("doctor_m")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("tardis")
                        .then(Commands.literal("create")
                                .executes(TardisLifecycleCommands::createTardis))
                        .then(CommandApi.dual("tp", TardisCommandSupport.TARDIS, TardisLifecycleCommands::tp))
                        .then(CommandApi.byId("release", TardisCommandSupport.TARDIS, TardisLifecycleCommands::release))
                        .then(CommandApi.dual("info", TardisCommandSupport.TARDIS, TardisLifecycleCommands::info))
                        .then(Commands.literal("list")
                                .executes(TardisLifecycleCommands::listAll))
                        .then(Commands.literal("door")
                                .then(CommandApi.dual("open", TardisCommandSupport.TARDIS,
                                        (ctx, d) -> TardisInteractionCommands.setDoor(ctx.getSource(), d, true)))
                                .then(CommandApi.dual("close", TardisCommandSupport.TARDIS,
                                        (ctx, d) -> TardisInteractionCommands.setDoor(ctx.getSource(), d, false))))
                        .then(CommandApi.dual("appearance", TardisCommandSupport.TARDIS,
                                TardisInteractionCommands::openAppearance))
                        .then(CommandApi.dual("interior", TardisCommandSupport.TARDIS,
                                TardisInteractionCommands::openInterior))
                        // ★ brake：上一版转录时丢过一次，setParkingBrake 差点成死代码——别再丢
                        .then(Commands.literal("brake")
                                .then(CommandApi.dual("on", TardisCommandSupport.TARDIS,
                                        (ctx, d) -> TardisFlightCommands.setParkingBrake(ctx.getSource(), d, true)))
                                .then(CommandApi.dual("off", TardisCommandSupport.TARDIS,
                                        (ctx, d) -> TardisFlightCommands.setParkingBrake(ctx.getSource(), d, false))))
                        .then(dest)
                        .then(throttle)));

        TardisDebugCommand.register(dispatcher, root);
    }
}