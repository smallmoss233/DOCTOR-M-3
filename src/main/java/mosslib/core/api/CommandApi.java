package mosslib.core.api;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.jetbrains.annotations.Nullable;

/**
 * 命令树构建词汇表——只有构建期工具，零运行时状态。
 *
 * <p><b>形状与语义分离</b>：本类只提供结构（裸命令找附近、id 参数显式寻址、
 * x y z [dim] 链），「附近是什么、id 怎么解析、建议什么」由使用方的
 * {@link CommandTarget} 注入。库不持任何翻译键——失败消息由使用方的
 * resolver 自己发。
 *
 * <p>刻意<b>不走</b>注解扫描（命令版 AutoRegister）：命令树是异构结构，
 * 注解化等于用字符串重新发明 Brigadier，还丢掉编译期检查。词汇表方案
 * 漏接线直接编译错误，这正是要的性质。
 */
public final class CommandApi {

    private CommandApi() {}

    /** 拿到目标之后要做的事。ctx 全能访问——业务可以读任意参数（如 tier）。 */
    @FunctionalInterface
    public interface TargetExecutor<T> {
        int run(CommandContext<CommandSourceStack> ctx, T target) throws CommandSyntaxException;
    }

    /**
     * 一种目标的寻址语义。整个使用方 mod 通常只声明一两个实例。
     *
     * <p><b>契约</b>：resolve 返回 null = 失败，库静默返回 0——
     * 需要失败消息的话，resolver 在返回 null 前自己发。
     * 附近分支若要求玩家，用 {@code getPlayerOrException()}（控制台 → 异常）。
     */
    public record CommandTarget<T>(
            @Nullable SuggestionProvider<CommandSourceStack> idSuggestions,
            Nearby<T> nearby,
            ById<T> byId
    ) {
        @FunctionalInterface
        public interface Nearby<T> {
            @Nullable T resolve(CommandSourceStack source) throws CommandSyntaxException;
        }

        @FunctionalInterface
        public interface ById<T> {
            @Nullable T resolve(CommandSourceStack source, String id) throws CommandSyntaxException;
        }

        public static <T> CommandTarget<T> of(@Nullable SuggestionProvider<CommandSourceStack> idSuggestions,
                                              Nearby<T> nearby, ById<T> byId) {
            return new CommandTarget<>(idSuggestions, nearby, byId);
        }
    }

    // ==================== 执行器（原语） ====================

    /** 附近寻址执行器：解析 → 失败返 0 → 成功跑 action。 */
    public static <T> Command<CommandSourceStack> nearbyExecutor(CommandTarget<T> target, TargetExecutor<T> action) {
        return ctx -> {
            T t = target.nearby().resolve(ctx.getSource());
            return t == null ? 0 : action.run(ctx, t);
        };
    }

    /** 显式寻址执行器：读 {@code id} 参数解析。player 可空（控制台）。 */
    public static <T> Command<CommandSourceStack> byIdExecutor(CommandTarget<T> target, TargetExecutor<T> action) {
        return ctx -> {
            T t = target.byId().resolve(ctx.getSource(), StringArgumentType.getString(ctx, "id"));
            return t == null ? 0 : action.run(ctx, t);
        };
    }

    // ==================== 节点 ====================

    /** id 参数 + 补全，不带 executes——异形命令的拼装件（dest 形式二 / throttle）。 */
    public static <T> RequiredArgumentBuilder<CommandSourceStack, String> idNode(CommandTarget<T> target) {
        RequiredArgumentBuilder<CommandSourceStack, String> node =
                Commands.argument("id", StringArgumentType.word());
        if (target.idSuggestions() != null) {
            node.suggests(target.idSuggestions());
        }
        return node;
    }

    /** id 参数 + 补全 + 显式寻址执行。 */
    public static <T> RequiredArgumentBuilder<CommandSourceStack, String> idArgument(
            CommandTarget<T> target, TargetExecutor<T> action) {
        return idNode(target).executes(byIdExecutor(target, action));
    }

    /** x y z [dim] 参数链，dim 位带补全。dim 分支可省（onCoordsDim = null）。 */
    public static RequiredArgumentBuilder<CommandSourceStack, Double> xyz(
            Command<CommandSourceStack> onCoords,
            @Nullable Command<CommandSourceStack> onCoordsDim,
            @Nullable SuggestionProvider<CommandSourceStack> dimSuggestions) {
        RequiredArgumentBuilder<CommandSourceStack, Double> z =
                Commands.argument("z", DoubleArgumentType.doubleArg()).executes(onCoords);
        if (onCoordsDim != null) {
            RequiredArgumentBuilder<CommandSourceStack, String> dim =
                    Commands.argument("dim", StringArgumentType.word());
            if (dimSuggestions != null) dim.suggests(dimSuggestions);
            z.then(dim.executes(onCoordsDim));
        }
        return Commands.argument("x", DoubleArgumentType.doubleArg())
                .then(Commands.argument("y", DoubleArgumentType.doubleArg())
                        .then(z));
    }

    // ==================== 形状 ====================

    /** 双寻址子命令：裸命令 = 附近，带 id = 显式。id 分支结构自带，漏不掉。 */
    public static <T> LiteralArgumentBuilder<CommandSourceStack> dual(
            String name, CommandTarget<T> target, TargetExecutor<T> action) {
        return Commands.literal(name)
                .executes(nearbyExecutor(target, action))
                .then(idArgument(target, action));
    }

    /** 仅 id 寻址子命令（没有"附近"语义的命令，如 release）。 */
    public static <T> LiteralArgumentBuilder<CommandSourceStack> byId(
            String name, CommandTarget<T> target, TargetExecutor<T> action) {
        return Commands.literal(name).then(idArgument(target, action));
    }
}
