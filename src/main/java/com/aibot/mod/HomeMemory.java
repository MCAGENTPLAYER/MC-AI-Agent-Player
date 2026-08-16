package com.aibot.mod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * 家记忆：蓝图建房完成后自动记录家（门坐标/锚点/内部范围/维度）。
 * 单家制（新家覆盖旧家）。home_info 查询时核验门方块是否还在。
 */
public final class HomeMemory {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private HomeMemory() {}

    /** 家记录 */
    public static final class Home {
        String name;            // 蓝图名
        String blueprint;       // 蓝图名
        int doorX, doorY, doorZ;
        int anchorX, anchorY, anchorZ;
        int minX, maxX, minY, maxY, minZ, maxZ;  // 内部范围（绝对坐标）
        String dim;
        String time;
    }

    /** 建房完成后写入家记录 */
    public static synchronized void set(ServerLevel level, String blueprint,
                                        BlockPos door, BlockPos anchor,
                                        int inMinX, int inMaxX, int inMinY, int inMaxY, int inMinZ, int inMaxZ) {
        Home h = new Home();
        h.name = blueprint;
        h.blueprint = blueprint;
        h.doorX = door.getX();
        h.doorY = door.getY();
        h.doorZ = door.getZ();
        h.anchorX = anchor.getX();
        h.anchorY = anchor.getY();
        h.anchorZ = anchor.getZ();
        h.minX = inMinX;
        h.maxX = inMaxX;
        h.minY = inMinY;
        h.maxY = inMaxY;
        h.minZ = inMinZ;
        h.maxZ = inMaxZ;
        h.dim = level.dimension().location().toString();
        h.time = new SimpleDateFormat("MM-dd HH:mm").format(new Date());
        save(h);
        AiBotMod.LOGGER.info("[HomeMemory] 家已设置：{} 门({},{},{})", blueprint, doorX(door), doorY(door), doorZ(door));
    }

    private static int doorX(BlockPos p) { return p.getX(); }
    private static int doorY(BlockPos p) { return p.getY(); }
    private static int doorZ(BlockPos p) { return p.getZ(); }

    /** 查询家（核验门是否还在）；返回 null = 没设置过家 */
    public static synchronized Home get(MinecraftServer server) {
        Home h = load();
        if (h == null) return null;
        if (server != null) {
            for (ServerLevel lvl : server.getAllLevels()) {
                if (!lvl.dimension().location().toString().equals(h.dim)) continue;
                BlockState st = lvl.getBlockState(new BlockPos(h.doorX, h.doorY, h.doorZ));
                boolean isDoor = st.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN);
                if (!isDoor) {
                    AiBotMod.LOGGER.info("[HomeMemory] 核验：门没了，家可能被拆（{}）", h.name);
                }
                break;
            }
        }
        return h;
    }

    /** 家信息文本（供 home_info 使用） */
    public static synchronized String info(MinecraftServer server) {
        Home h = get(server);
        if (h == null) return "还没有设置家（先 drive_build_blueprint 建房，完成后自动记录）";
        StringBuilder sb = new StringBuilder("家「" + h.name + "」");
        sb.append("：门 (").append(h.doorX).append(",").append(h.doorY).append(",").append(h.doorZ).append(")");
        sb.append("，内部空间 ").append(h.maxX - h.minX + 1).append("×").append(h.maxY - h.minY + 1)
                .append("×").append(h.maxZ - h.minZ + 1)
                .append("：x[").append(h.minX).append(",").append(h.maxX).append("] y[")
                .append(h.minY).append(",").append(h.maxY).append("] z[")
                .append(h.minZ).append(",").append(h.maxZ).append("]");
        sb.append("，锚点 (").append(h.anchorX).append(",").append(h.anchorY).append(",").append(h.anchorZ).append(")");
        sb.append("，蓝图「").append(h.blueprint).append("」");
        return sb.toString();
    }

    private static void save(Home h) {
        try {
            Path file = file();
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(h));
        } catch (IOException e) {
            AiBotMod.LOGGER.warn("[HomeMemory] 保存失败: {}", e.getMessage());
        }
    }

    private static Home load() {
        Path file = file();
        if (!Files.exists(file)) return null;
        try {
            return GSON.fromJson(Files.readString(file), Home.class);
        } catch (Exception e) {
            AiBotMod.LOGGER.warn("[HomeMemory] 读取失败: {}", e.getMessage());
            return null;
        }
    }

    private static Path file() {
        return Path.of(net.minecraft.client.Minecraft.getInstance().gameDirectory.getAbsolutePath(),
                "ai_bot", "home.json");
    }
}
