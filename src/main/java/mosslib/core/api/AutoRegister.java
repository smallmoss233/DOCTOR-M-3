package mosslib.core.api;

import mosslib.MossLib;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 注册表自动填充：字段声明 + 一次性扫描注册。
 *
 * <p>约定：注册类的 {@code public static final} 字段在类初始化时经本类工厂创建
 * （工厂负责 26.3 要求的 setId 并记录 id），随后在 mod init 调用对应入口完成真正的注册。
 *
 * <p><b>线程与时机契约</b>：全部方法仅限 mod 初始化线程调用；同一 (类, 注册表)
 * 组合至多注册一次——重复调用会抛 {@link IllegalStateException}。原生 Registry
 * 对重复 id 是<b>静默替换</b>，比崩溃难查得多，所以拦截必须发生在这一层。
 *
 * <p><b>postRegister 钩子</b>：注册类可声明 {@code static void postRegister()}，
 * 在该类第一次经<b>任意入口</b>完成注册后触发，每类至多一次。
 * 历史教训：旧版钩子只从 items() 接线，走其他入口的类写了钩子静默不跑。
 */
public final class AutoRegister {

    private AutoRegister() {}

    // ==================== 注解 ====================

    /** 标记在 Block 字段上：注册 Block 但不自动创建 BlockItem。 */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public @interface NoItem {}

    // ==================== ID 追踪 ====================

    /** object -> Identifier，扫描时反查 id。
     *  <b>必须强引用</b>：对象在工厂返回到字段赋值之间只被这张表持有——
     *  换成弱引用会让 GC 在这个窗口期回收它。别"优化"成 WeakHashMap。
     *  不清理也不是泄漏：注册对象本来就被注册表终身持有，表不构成增量。 */
    private static final Map<Object, Identifier> ID_BY_OBJECT = new IdentityHashMap<>();

    /** (类, 注册表) 已注册标记：拦重复调用。 */
    private static final Map<Class<?>, Set<Registry<?>>> REGISTERED = new IdentityHashMap<>();

    /** postRegister 已触发的类：一个类经多个入口注册时，钩子只跑一次。 */
    private static final Set<Class<?>> POST_REGISTER_DONE =
            Collections.newSetFromMap(new IdentityHashMap<>());

    // ==================== 工厂方法（26.3 必须在构造前 setId） ====================

    /**
     * 创建一个带注册 id 的 Item。
     * <p>26.3 起 {@link Item.Properties} 必须在构造前通过 {@code setId} 声明注册键，
     * 否则会抛 {@code NullPointerException: Item id not set}。
     *
     * @param modId 命名空间（使用方自己的 MOD_ID）
     * @param id 路径，如 {@code "sonic_screwdriver"}
     * @param factory 接收已经带 id 的 {@link Item.Properties}，返回具体 Item 实例
     */
    public static Item item(String modId, String id, Function<Item.Properties, Item> factory) {
        Identifier ident = Identifier.fromNamespaceAndPath(modId, id);
        ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, ident);
        Item item = factory.apply(new Item.Properties().setId(key));
        ID_BY_OBJECT.put(item, ident);
        return item;
    }

    /** 创建一个带注册 id 的 Block。 */
    public static Block block(String modId, String id, Function<Block.Properties, Block> factory) {
        Identifier ident = Identifier.fromNamespaceAndPath(modId, id);
        ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK, ident);
        Block block = factory.apply(Block.Properties.of().setId(key));
        ID_BY_OBJECT.put(block, ident);
        return block;
    }

    /**
     * 构建并登记一个 {@link EntityType}（推荐）。
     * <p>工厂拿到的 key 保证与登记 id 一致——预构建版 {@link #entity(String, String, EntityType)}
     * 里 id 要写两遍，写岔了是静默 desync。
     */
    public static <T extends EntityType<?>> T entity(String modId, String id,
                                                     Function<ResourceKey<EntityType<?>>, T> factory) {
        Identifier ident = Identifier.fromNamespaceAndPath(modId, id);
        T type = factory.apply(ResourceKey.create(Registries.ENTITY_TYPE, ident));
        ID_BY_OBJECT.put(type, ident);
        return type;
    }

    /**
     * 为已构造的 {@link EntityType} 登记 id。
     * <p>{@code EntityType.Builder#build(ResourceKey)} 已经处理了 setId，
     * 这里只负责记录 id 供扫描时反查。<b>调用方自证</b>：build 用的 key
     * 必须和这里的 modId/id 一致。
     */
    public static <T extends EntityType<?>> T entity(String modId, String id, T type) {
        ID_BY_OBJECT.put(type, Identifier.fromNamespaceAndPath(modId, id));
        return type;
    }

    /** 构建并登记一个 {@link BlockEntityType}（推荐，同 {@link #entity(String, String, Function)} 的理由）。 */
    public static <T extends BlockEntityType<?>> T blockEntity(String modId, String id,
                                                               Function<ResourceKey<BlockEntityType<?>>, T> factory) {
        Identifier ident = Identifier.fromNamespaceAndPath(modId, id);
        T type = factory.apply(ResourceKey.create(Registries.BLOCK_ENTITY_TYPE, ident));
        ID_BY_OBJECT.put(type, ident);
        return type;
    }

    /** 为已构造的 {@link BlockEntityType} 登记 id（调用方自证 key 一致）。 */
    public static <T extends BlockEntityType<?>> T blockEntity(String modId, String id, T type) {
        ID_BY_OBJECT.put(type, Identifier.fromNamespaceAndPath(modId, id));
        return type;
    }

    /** 创建一个带注册 id 的 SoundEvent（variable-range，适合绝大多数音效）。 */
    public static SoundEvent sound(String modId, String id) {
        Identifier ident = Identifier.fromNamespaceAndPath(modId, id);
        SoundEvent event = SoundEvent.createVariableRangeEvent(ident);
        ID_BY_OBJECT.put(event, ident);
        return event;
    }

    // ==================== 公开注册入口 ====================

    /** 注册类里所有 public static final Item 字段。 */
    public static void items(Class<?> clazz) {
        int count = scan(clazz, Item.class, BuiltInRegistries.ITEM);
        MossLib.LOGGER.info("[AutoRegister] {} items from {}", count, clazz.getSimpleName());
        tryInvokePostRegister(clazz);
    }

    /** 注册类里所有 public static final Block 字段。 */
    public static void blocks(Class<?> clazz) {
        int count = scan(clazz, Block.class, BuiltInRegistries.BLOCK);
        MossLib.LOGGER.info("[AutoRegister] {} blocks from {}", count, clazz.getSimpleName());
        tryInvokePostRegister(clazz);
    }

    /**
     * 注册所有 Block，并为每个 Block 创建一个带同样 id 的 BlockItem。
     * <p>被 {@link NoItem} 注解标记的字段会跳过 BlockItem 创建。
     */
    public static void blocksWithItems(Class<?> clazz) {
        markRegistered(clazz, BuiltInRegistries.BLOCK);
        int blocks = 0;
        int items = 0;
        for (Field field : clazz.getDeclaredFields()) {
            if (!isValid(field, Block.class)) continue;
            Block block = getStaticField(field, Block.class);
            Identifier blockId = ID_BY_OBJECT.get(block);
            if (blockId == null) {
                MossLib.LOGGER.error(
                        "[AutoRegister] Block {} was not created via AutoRegister.block(), skipping",
                        field.getName());
                continue;
            }
            Registry.register(BuiltInRegistries.BLOCK, blockId, block);
            blocks++;
            if (!field.isAnnotationPresent(NoItem.class)) {
                ResourceKey<Item> itemKey = ResourceKey.create(Registries.ITEM, blockId);
                BlockItem blockItem = new BlockItem(block, new Item.Properties().setId(itemKey));
                Registry.register(BuiltInRegistries.ITEM, blockId, blockItem);
                items++;
            }
        }
        MossLib.LOGGER.info("[AutoRegister] {} blocks + {} items from {}", blocks, items, clazz.getSimpleName());
        tryInvokePostRegister(clazz);
    }

    /** 注册所有 EntityType 字段。 */
    public static void entities(Class<?> clazz) {
        int count = scan(clazz, EntityType.class, BuiltInRegistries.ENTITY_TYPE);
        MossLib.LOGGER.info("[AutoRegister] {} entities from {}", count, clazz.getSimpleName());
        tryInvokePostRegister(clazz);
    }

    /** 注册所有 BlockEntityType 字段。 */
    public static void blockEntities(Class<?> clazz) {
        int count = scan(clazz, BlockEntityType.class, BuiltInRegistries.BLOCK_ENTITY_TYPE);
        MossLib.LOGGER.info("[AutoRegister] {} block entities from {}", count, clazz.getSimpleName());
        tryInvokePostRegister(clazz);
    }

    /** 注册类里所有 public static final SoundEvent 字段。 */
    public static void sounds(Class<?> clazz) {
        int count = scan(clazz, SoundEvent.class, BuiltInRegistries.SOUND_EVENT);
        MossLib.LOGGER.info("[AutoRegister] {} sounds from {}", count, clazz.getSimpleName());
        tryInvokePostRegister(clazz);
    }

    // ==================== 私有工具 ====================

    /** 通用扫描注册。id 从 {@link #ID_BY_OBJECT} 查，查不到就跳过并报错。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static int scan(Class<?> clazz, Class<?> type, Registry registry) {
        markRegistered(clazz, registry);
        int count = 0;
        for (Field field : clazz.getDeclaredFields()) {
            if (!isValid(field, type)) continue;
            Object instance = getStaticField(field, type);
            Identifier id = ID_BY_OBJECT.get(instance);
            if (id == null) {
                MossLib.LOGGER.error(
                        "[AutoRegister] {} was not created via AutoRegister factory, skipping",
                        field.getName());
                continue;
            }
            Registry.register(registry, id, instance);
            MossLib.LOGGER.debug("[AutoRegister] Registered {} -> {}", id, clazz.getSimpleName());
            count++;
        }
        return count;
    }

    /** 同一 (类, 注册表) 第二次注册 = 静默替换已注册对象，必须在这里炸响。 */
    private static void markRegistered(Class<?> clazz, Registry<?> registry) {
        Set<Registry<?>> set = REGISTERED.computeIfAbsent(clazz,
                c -> Collections.newSetFromMap(new IdentityHashMap<>()));
        if (!set.add(registry)) {
            throw new IllegalStateException(
                    "[AutoRegister] " + clazz.getName() + " already registered to this registry — duplicate init call?");
        }
    }

    private static <T> T getStaticField(Field field, Class<T> type) {
        try {
            Object value = field.get(null);
            if (value == null) {
                MossLib.LOGGER.error("[AutoRegister] Field {} is null. " +
                        "AutoRegister must be called AFTER field initialization.", field.getName());
                throw new IllegalStateException("Field " + field.getName() + " is null.");
            }
            return type.cast(value);
        } catch (IllegalAccessException e) {
            MossLib.LOGGER.error("[AutoRegister] Failed to read field: {}", field.getName(), e);
            throw new RuntimeException("Failed to read field: " + field.getName(), e);
        }
    }

    /** 每个类至多触发一次，无论经几个入口注册。钩子可选，名字约定 {@code postRegister}。 */
    private static void tryInvokePostRegister(Class<?> clazz) {
        if (!POST_REGISTER_DONE.add(clazz)) return;
        Method method;
        try {
            method = clazz.getDeclaredMethod("postRegister");
        } catch (NoSuchMethodException e) {
            return;    // 钩子可选：没写就没事
        }
        if (!Modifier.isStatic(method.getModifiers())) {
            MossLib.LOGGER.error("[AutoRegister] postRegister() must be static in {}", clazz.getName());
            throw new IllegalStateException(
                    "postRegister() must be static in " + clazz.getName());
        }
        try {
            method.setAccessible(true);
            method.invoke(null);
            MossLib.LOGGER.debug("[AutoRegister] Invoked postRegister() on {}", clazz.getSimpleName());
        } catch (InvocationTargetException e) {
            // 解包：让钩子里抛的真实异常直接浮上来，栈帧指向出错的业务代码
            Throwable cause = e.getCause();
            MossLib.LOGGER.error("[AutoRegister] postRegister() failed on {}", clazz.getName(), cause);
            throw cause instanceof RuntimeException re ? re : new RuntimeException(cause);
        } catch (ReflectiveOperationException e) {
            MossLib.LOGGER.error("[AutoRegister] Failed to invoke postRegister() on {}", clazz.getName(), e);
            throw new RuntimeException(e);
        }
    }

    private static boolean isValid(Field field, Class<?> expectedType) {
        int mod = field.getModifiers();
        return Modifier.isPublic(mod) && Modifier.isStatic(mod) && Modifier.isFinal(mod)
                && expectedType.isAssignableFrom(field.getType());
    }
}