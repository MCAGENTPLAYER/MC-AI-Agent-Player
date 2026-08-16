package com.aibot.mod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;

/**
 * 全局可交互方块坐标记忆：AI 放置的可交互方块（箱子/熔炉/工作台/门/开关…）自动记录坐标。
 * 持久化到 游戏目录/ai_bot/blocks.json。带核验：查询时跨维度验证方块是否还在，被挖走的自动删除。
 */
public final class BlockMemory {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final List<BlockEntry> ENTRIES = new ArrayList<>();
    private static boolean loaded;

    private BlockMemory() {}

    /** 可交互方块记录条目 */
    public static final class BlockEntry {
        String block;  // 注册ID，如 minecraft:chest
        String type;   // 分类，如 容器/熔炉/工作台/床/门/开关
        int x, y, z;
        String dim;    // 维度ID，如 minecraft:overworld
        String time;
    }

    /** 放置成功后记录（可交互方块才记） */
    public static synchronized void record(Block block, BlockPos pos, String dim) {
        if (!isInteractive(block)) return;
        loadIfNeeded();
        removeEntry(pos);
        BlockEntry e = new BlockEntry();
        var key = ForgeRegistries.BLOCKS.getKey(block);
        e.block = key != null ? key.toString() : "?";
        e.type = categoryOf(e.block);
        e.x = pos.getX();
        e.y = pos.getY();
        e.z = pos.getZ();
        e.dim = dim;
        e.time = new SimpleDateFormat("MM-dd HH:mm").format(new Date());
        ENTRIES.add(e);
        save();
        AiBotMod.LOGGER.info("[BlockMemory] 记录 {} @ ({},{},{}) {}", e.block, e.x, e.y, e.z, e.dim);
    }

    /** 查询坐标库（自动核验：方块被挖走的删除）；type 可过滤（中文分类/注册ID片段） */
    public static synchronized String list(String typeFilter, MinecraftServer server) {
        loadIfNeeded();
        List<String> lines = new ArrayList<>();
        boolean changed = false;
        Iterator<BlockEntry> it = ENTRIES.iterator();
        while (it.hasNext()) {
            BlockEntry e = it.next();
            if (!verify(server, e)) {
                it.remove();
                changed = true;
                AiBotMod.LOGGER.info("[BlockMemory] 核验失效，删除 {} @ ({},{},{})", e.block, e.x, e.y, e.z);
                continue;
            }
            if (typeFilter != null && !typeFilter.isBlank()
                    && !e.type.contains(typeFilter) && !e.block.contains(typeFilter)) continue;
            lines.add(e.type + " " + e.block + " (" + e.x + "," + e.y + "," + e.z + ") " + e.dim + " [" + e.time + "]");
        }
        if (changed) save();
        if (lines.isEmpty()) {
            return typeFilter != null && !typeFilter.isBlank()
                    ? "坐标库里没有匹配「" + typeFilter + "」的可交互方块记录"
                    : "坐标库为空（AI 还没放置过可交互方块）";
        }
        return "坐标库 " + lines.size() + " 条:\n" + String.join("\n", lines);
    }

    /** 附近核验：玩家靠近记录点时检查方块是否还在（客户端tick调用） */
    public static synchronized void verifyNearby(BlockPos playerPos, double radiusSq) {
        loadIfNeeded();
        var level = net.minecraft.client.Minecraft.getInstance().level;
        if (level == null) return;
        boolean changed = false;
        Iterator<BlockEntry> it = ENTRIES.iterator();
        while (it.hasNext()) {
            BlockEntry e = it.next();
            double d = e.x * 1.0 - playerPos.getX();
            double dy = e.y * 1.0 - playerPos.getY();
            double dz = e.z * 1.0 - playerPos.getZ();
            if (d * d + dy * dy + dz * dz > radiusSq) continue;
            var key = ForgeRegistries.BLOCKS.getKey(level.getBlockState(new BlockPos(e.x, e.y, e.z)).getBlock());
            if (key == null || !key.toString().equals(e.block)) {
                it.remove();
                changed = true;
                AiBotMod.LOGGER.info("[BlockMemory] 附近核验失效，删除 {} @ ({},{},{})", e.block, e.x, e.y, e.z);
            }
        }
        if (changed) save();
    }

    /** 找最近某类型的记录（已核验存在），如"床"；找不到返回 null */
    public static synchronized BlockPos findNearestOfType(String type, BlockPos from, MinecraftServer server) {
        loadIfNeeded();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockEntry e : ENTRIES) {
            if (!e.type.contains(type) && !e.block.contains(type)) continue;
            if (!verify(server, e)) continue;
            double dx = e.x * 1.0 - from.getX();
            double dy = e.y * 1.0 - from.getY();
            double dz = e.z * 1.0 - from.getZ();
            double d = dx * dx + dy * dy + dz * dz;
            if (d < bestD) {
                bestD = d;
                best = new BlockPos(e.x, e.y, e.z);
            }
        }
        return best;
    }

    /** 核验：在对应维度查该坐标方块是否仍是记录的方块 */
    private static boolean verify(MinecraftServer server, BlockEntry e) {
        if (server == null) return true;
        for (ServerLevel lvl : server.getAllLevels()) {
            if (!lvl.dimension().location().toString().equals(e.dim)) continue;
            BlockState st = lvl.getBlockState(new BlockPos(e.x, e.y, e.z));
            var key = ForgeRegistries.BLOCKS.getKey(st.getBlock());
            return key != null && key.toString().equals(e.block);
        }
        return true;
    }

    /** 可交互方块判定：按注册ID路径匹配 */
    private static boolean isInteractive(Block block) {
        var key = ForgeRegistries.BLOCKS.getKey(block);
        if (key == null) return false;
        String p = key.getPath();
        return p.contains("chest") || p.contains("barrel") || p.contains("shulker")
                || p.contains("furnace") || p.contains("smoker") || p.contains("crafting_table")
                || p.contains("door") || p.contains("gate") || p.contains("trapdoor")
                || p.contains("lever") || p.contains("button") || p.contains("pressure_plate")
                || p.contains("bed") || p.contains("jukebox") || p.contains("lectern")
                || p.contains("hopper") || p.contains("dispenser") || p.contains("dropper")
                || p.contains("note_block") || p.contains("anvil") || p.contains("enchanting_table")
                || p.contains("brewing_stand") || p.contains("cartography") || p.contains("smithing")
                || p.contains("fletching") || p.contains("grindstone") || p.contains("loom")
                || p.contains("stonecutter") || p.contains("campfire") || p.contains("cauldron")
                || p.contains("bell") || p.contains("beacon") || p.contains("respawn_anchor");
    }

    private static String categoryOf(String id) {
        String p = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        if (p.contains("chest") || p.contains("barrel") || p.contains("shulker")) return "容器";
        if (p.contains("furnace") || p.contains("smoker")) return "熔炉";
        if (p.contains("crafting_table")) return "工作台";
        if (p.contains("bed")) return "床";
        if (p.contains("door") || p.contains("gate") || p.contains("trapdoor")) return "门";
        if (p.contains("lever") || p.contains("button") || p.contains("pressure_plate")) return "开关";
        return "交互方块";
    }

    private static void removeEntry(BlockPos pos) {
        ENTRIES.removeIf(e -> e.x == pos.getX() && e.y == pos.getY() && e.z == pos.getZ());
    }

    private static synchronized void loadIfNeeded() {
        if (loaded) return;
        loaded = true;
        Path file = file();
        if (!Files.exists(file)) return;
        try {
            String json = Files.readString(file);
            var wrapper = GSON.fromJson(json, Wrapper.class);
            ENTRIES.clear();
            if (wrapper != null && wrapper.blocks != null) ENTRIES.addAll(wrapper.blocks);
        } catch (Exception e) {
            AiBotMod.LOGGER.warn("[BlockMemory] 读取失败: {}", e.getMessage());
        }
    }

    private static void save() {
        try {
            Wrapper wrapper = new Wrapper();
            wrapper.blocks = ENTRIES;
            Path file = file();
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(wrapper));
        } catch (IOException e) {
            AiBotMod.LOGGER.warn("[BlockMemory] 保存失败: {}", e.getMessage());
        }
    }

    private static Path file() {
        return Path.of(net.minecraft.client.Minecraft.getInstance().gameDirectory.getAbsolutePath(),
                "ai_bot", "blocks.json");
    }

    private static final class Wrapper {
        List<BlockEntry> blocks = new ArrayList<>();
    }
}
