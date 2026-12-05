package doctor_m.command;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import mosslib.core.api.CommandApi;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * 命令层的 doctor_m 语义：TARDIS 寻址、参数建议、维度解析。
 * 形状构建在 {@link CommandApi}（mosslib），这里只回答"目标是什么"。
 */
public final class TardisCommandSupport {

    private TardisCommandSupport() {}

    // =========================================================
    // 参数建议
    // =========================================================

    /** 建议所有已注册 TARDIS 的 UUID。 */
    public static final SuggestionProvider<CommandSourceStack> TARDIS_IDS = (ctx, builder) -> {
        MinecraftServer server = ctx.getSource().getServer();
        for (TardisData d : TardisManager.getRegistry(server).all()) {
            builder.suggest(d.id().toString());
        }
        return builder.buildFuture();
    };

    /** 目的地命令的维度建议：纯 UUID，{@link #parseDestDimInput} 负责补全。 */
    public static final SuggestionProvider<CommandSourceStack> DIMENSION_IDS = (ctx, builder) -> {
        MinecraftServer server = ctx.getSource().getServer();
        for (TardisData d : TardisManager.getRegistry(server).all()) {
            builder.suggest(d.id().toString());
        }
        return builder.buildFuture();
    };

    // =========================================================
    // TARDIS 寻址语义——整个 mod 声明这一次，所有命令共用
    // =========================================================

    /** 附近 = 玩家所在 / 所站的 TARDIS；id = 注册表 UUID 查询。 */
    public static final CommandApi.CommandTarget<TardisData> TARDIS =
            CommandApi.CommandTarget.of(
                    TARDIS_IDS,
                    source -> {
                        ServerPlayer player = source.getPlayerOrException();  // 控制台 → 异常，同旧行为
                        TardisData data = TardisManager.findContextTardis(source.getServer(), player);
                        if (data == null) {
                            source.sendFailure(Component.translatable("doctor_m.command.tardis.nearby.none"));
                        }
                        return data;
                    },
                    TardisCommandSupport::resolveById);

    /** UUID 字符串 → TardisData；失败时已发失败消息，返回 null。 */
    public static @Nullable TardisData resolveById(CommandSourceStack source, String raw) {
        UUID id;
        try {
            id = UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            source.sendFailure(Component.translatable("doctor_m.command.error.invalid_id", raw));
            return null;
        }
        TardisData data = TardisManager.get(source.getServer(), id);
        if (data == null) {
            source.sendFailure(Component.translatable("doctor_m.command.tardis.not_found", id.toString()));
        }
        return data;
    }

    // =========================================================
    // 坐标 / 维度解析
    // =========================================================

    /** 读 {@code x y z} 三个 double 参数并取整为方块坐标。 */
    public static BlockPos readXyz(CommandContext<CommandSourceStack> ctx) {
        return BlockPos.containing(
                DoubleArgumentType.getDouble(ctx, "x"),
                DoubleArgumentType.getDouble(ctx, "y"),
                DoubleArgumentType.getDouble(ctx, "z"));
    }

    /** 接受纯 UUID / {@code tardis/<uuid>} / {@code namespace:path}。非法返回 null。 */
    public static @Nullable Identifier parseDimInput(String input) {
        try {
            if (input.matches("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}" + "-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")) {
                return Identifier.fromNamespaceAndPath("doctor_m", "tardis/" + input);
            }
            if (input.contains(":")) return Identifier.parse(input);
            if (input.startsWith("tardis/")) return Identifier.fromNamespaceAndPath("doctor_m", input);
            return Identifier.fromNamespaceAndPath("doctor_m", "tardis/" + input);
        } catch (Exception e) {
            return null;
        }
    }

    /** dest 专用：比 {@link #parseDimInput} 多三个原版维度别名。 */
    public static @Nullable Identifier parseDestDimInput(String input) {
        try {
            if ("overworld".equals(input)) return Identifier.withDefaultNamespace("overworld");
            if ("the_nether".equals(input) || "nether".equals(input)) {
                return Identifier.withDefaultNamespace("the_nether");
            }
            if ("the_end".equals(input) || "end".equals(input)) {
                return Identifier.withDefaultNamespace("the_end");
            }
            if (input.contains(":")) return Identifier.parse(input);
            return Identifier.fromNamespaceAndPath("doctor_m", "tardis/" + input);
        } catch (Exception e) {
            return null;
        }
    }
}