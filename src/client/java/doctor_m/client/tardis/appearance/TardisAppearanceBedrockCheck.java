package doctor_m.client.tardis.appearance;

import doctor_m.tardis.appearance.TardisAppearance;
import doctor_m.tardis.appearance.TardisAppearanceRegistry;
import mosslib.core.bedrock.command.BedrockDebugCommand;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 把 TARDIS 外观的基岩资产检查注册进 mosslib 的 {@code /mossbedrock check}。
 * 外观是 doctor_m 的领域——检查体必须是本模组的代码，mosslib 只提供框架。
 */
public final class TardisAppearanceBedrockCheck {

    private TardisAppearanceBedrockCheck() {}

    /** 客户端 init 调用一次。 */
    public static void register() {
        BedrockDebugCommand.registerCheck("tardis_appearance", TardisAppearanceBedrockCheck::run);
    }

    private static List<Component> run() {
        List<Component> out = new ArrayList<>();
        for (TardisAppearance app : TardisAppearanceRegistry.all().values()) {
            List<String> problems = TardisAppearanceAssets.warmUp(app);
            if (problems.isEmpty()) continue;
            out.add(Component.literal(" ✗ " + app.displayName() + " (" + app.id() + ")")
                    .withStyle(ChatFormatting.RED));
            for (String p : problems) {
                out.add(Component.literal("   " + p).withStyle(ChatFormatting.GRAY));
            }
        }
        return out;
    }
}