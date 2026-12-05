package mosslib.core.dimension;

import mosslib.mixin.MinecraftServerAccessor;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 动态维度的调试工具。
 *
 * <p>只读：查询维度的运行时状态和存档路径。
 * <p>写：强制保存 / 重载 / 删除，用于持久化测试。
 *
 * <p><b>性能契约</b>：{@link #listDynamic(MinecraftServer)} 是零磁盘 I/O 的
 * 快速路径——10+ 维度每次列表只做 N 次 map 遍历 + N 次 isDirectory。
 * 目录大小统计（每维度一次全递归 stat，大存档可卡服数秒）必须显式
 * 用 {@link #listDynamic(MinecraftServer, boolean)} 开启。
 */
public final class DimensionDebug {

    private DimensionDebug() {}

    /** 一条维度的状态快照。{@code pathSizeBytes = -1} 表示未测量（快速模式）。 */
    public record Snapshot(
            ResourceKey<Level> key,
            int playerCount,
            int entityCount,
            int loadedChunks,
            Path dimensionPath,
            boolean pathExists,
            long pathSizeBytes
    ) {}

    /** 快速列表：纯内存查询，零磁盘 I/O（仅 isDirectory 一次 stat/维度）。 */
    public static List<Snapshot> listDynamic(MinecraftServer server) {
        return listDynamic(server, false);
    }

    /**
     * 列出所有动态维度（跳过三大原版维度）。
     *
     * @param withDiskSize true = 递归统计每个维度存档大小。
     *                     <b>主线程全目录遍历</b>——10+ 维度 × 大存档
     *                     可达秒级卡顿，仅在明确需要时开启。
     */
    public static List<Snapshot> listDynamic(MinecraftServer server, boolean withDiskSize) {
        MinecraftServerAccessor acc = (MinecraftServerAccessor) server;
        var storage = acc.mosslib$getStorageSource();
        List<Snapshot> result = new ArrayList<>();
        for (var entry : acc.mosslib$getLevels().entrySet()) {
            ResourceKey<Level> key = entry.getKey();
            if (isVanillaDimension(key)) continue;
            ServerLevel level = entry.getValue();
            int entityCount = 0;
            for (Entity ignored : level.getAllEntities()) entityCount++;
            Path path = storage.getDimensionPath(key);
            boolean exists = Files.isDirectory(path);
            long size = withDiskSize && exists ? directorySize(path) : -1L;
            result.add(new Snapshot(
                    key,
                    level.players().size(),
                    entityCount,
                    level.getChunkSource().getLoadedChunksCount(),
                    path,
                    exists,
                    size
            ));
        }
        return result;
    }

    /** 强制保存所有动态维度（带 flush）。 */
    public static void saveAll(MinecraftServer server) {
        saveAll(server, true);
    }

    /** flush=false 时只落盘不强制 sync——批量保存时对 10+ 维度友好得多。 */
    public static void saveAll(MinecraftServer server, boolean flush) {
        MinecraftServerAccessor acc = (MinecraftServerAccessor) server;
        for (var entry : acc.mosslib$getLevels().entrySet()) {
            if (isVanillaDimension(entry.getKey())) continue;
            entry.getValue().save(null, flush, false);
        }
    }

    /** 卸载所有动态维度。重进时通过 getOrCreate 重新加载。 */
    public static void unloadAll(MinecraftServer server) {
        MinecraftServerAccessor acc = (MinecraftServerAccessor) server;
        List<ResourceKey<Level>> toRemove = new ArrayList<>();
        for (var entry : acc.mosslib$getLevels().entrySet()) {
            if (isVanillaDimension(entry.getKey())) continue;
            toRemove.add(entry.getKey());
        }
        for (ResourceKey<Level> key : toRemove) {
            DynamicDimensionManager.unload(server, key);
        }
    }

    // ================================================================
    // 内部
    // ================================================================

    private static boolean isVanillaDimension(ResourceKey<Level> key) {
        return key == Level.OVERWORLD || key == Level.NETHER || key == Level.END;
    }

    private static long directorySize(Path path) {
        try (var stream = Files.walk(path)) {
            return stream.filter(Files::isRegularFile)
                    .mapToLong(p -> {
                        try {
                            return Files.size(p);
                        } catch (IOException e) {
                            return 0L;
                        }
                    })
                    .sum();
        } catch (IOException e) {
            return -1L;
        }
    }

    public static String formatSize(long bytes) {
        if (bytes < 0) return "?";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}