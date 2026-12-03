package doctor_m.tardis.data;

import com.mojang.serialization.Codec;
import net.minecraft.util.StringRepresentable;

/**
 * TARDIS 相位状态机 —— 相位类状态，互斥，驱动每 tick 推进。
 *
 * <pre>
 * POWER_OFF ──通电──► STANDBY ──油门&gt;0──► TAKEOFF(去物质化) ──► FLYING
 *                        ▲                                       │
 *                        │            油门==0 / 手刹坠机 ─────────┤
 *                        │                                       ▼
 *                        └──物质化完成──── LANDING(物质化) ◄─────┘
 * </pre>
 *
 * <p>表现类修饰（警报等）不进本枚举：它们要能与任意相位叠加（坠毁+警报），
 * 做成 TardisData 上的独立标志位（待实现）。
 *
 * <h2>序列化兼容</h2>
 * {@link #CODEC} 对未知名字（含旧档的 {@code "landed"} —— 已由 STANDBY 取代，
 * 语义等价：通电且已着陆）一律回落 STANDBY，旧存档无损加载。飞行相位的序列化名
 * （takeoff/flying/landing）保持不变，中断的飞行重载后照常续跑。
 * CRASHED（坠毁，倒计时状态）待设计后单独加入。
 */
public enum TardisState implements StringRepresentable {
    /** 关机：断电。门锁死、控制台无响应（游戏内电源开关待实现，枚举先行占位）。 */
    POWER_OFF("power_off"),
    /** 待机：电源接通、已着陆。一切操作的起点。 */
    STANDBY("standby"),
    /** 起飞阶段 = 去物质化（DEMAT）：关门 → 外壳脉冲淡出 → 移除外壳。 */
    TAKEOFF("takeoff"),
    /** 飞行：推进位移、循环音效。 */
    FLYING("flying"),
    /** 降落阶段 = 物质化（MAT）：提前放外壳 → 脉冲淡入 → 落地回待机。 */
    LANDING("landing");

    /**
     * 名字 → 状态：未知名字（含旧档 {@code "landed"}）一律回落 {@link #STANDBY}，
     * 解码永不失败 —— 兼容不依赖外层 optional 默认值是否吞错的行为。
     */
    public static final Codec<TardisState> CODEC = Codec.STRING.xmap(
            TardisState::bySerializedName, TardisState::getSerializedName);

    private final String name;

    TardisState(String name) {
        this.name = name;
    }

    @Override
    public String getSerializedName() {
        return name;
    }

    public static TardisState bySerializedName(String name) {
        for (TardisState s : values()) {
            if (s.name.equals(name)) return s;
        }
        return STANDBY;
    }

    /** 电源是否接通（关机 false；待机与各飞行阶段均视为通电）。 */
    public boolean isPowered() {
        return this != POWER_OFF;
    }

    /** 是否处于飞行相位（去物质化/飞行/物质化）——驱动状态机 tick 与内饰维度保活。 */
    public boolean isFlightPhase() {
        return this == TAKEOFF || this == FLYING || this == LANDING;
    }

    /** 门是否可以打开 / 玩家是否可以穿门。 */
    public boolean canOpenDoors() {
        return this == STANDBY;
    }
}