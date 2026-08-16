package com.aibot.mod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 领地记忆：建房命令启动时确定 21×21 领地（房子 7×7 居中），
 * 领地整平（泥土平面）、领地蓝图（维护/修复参考）。
 */
public final class TerritoryMemory {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    public static final int TERRITORY_SIZE = 21;
    public static final int HOUSE_SPAN = 7;

    private TerritoryMemory() {}

    /** 领地记录 */
    public static final class Territory {
        int anchorX, anchorY, anchorZ;  // 旧格式：房子锚点（地表）
        int centerX, centerZ;           // 基地中心坐标（21×21 基地范围以此为中心）
        int minX, maxX, minZ, maxZ;     // 领地绝对范围（21×21）
        int levelY;                     // 整平高度（门口地面 ay）
        boolean leveled;
        String blueprint;               // 领地蓝图名（自动保存）
        String dim;
        String time;
        java.util.List<Integer> farmCells = new java.util.ArrayList<>();   // 旧格式：已建农田（迁移用）
        java.util.List<Integer> occupiedCells = new java.util.ArrayList<>();  // 已占用格子（房子/农田等所有建筑）
    }

    /** 该存档是否已有基地（唯一基地约束） */
    public static synchronized boolean hasBase() {
        return load() != null;
    }

    /** 找下一个空余格子：从 2 开始，跳过已占用 + 4/5/6 道路区（1 区是房子） */
    public static synchronized int findNextFreeCell() {
        Territory t = load();
        if (t == null) return -1;
        for (int cell = 2; cell <= 9; cell++) {
            if (cell >= 4 && cell <= 6) continue; // 道路区
            if (!t.occupiedCells.contains(cell)) return cell;
        }
        return 0; // 0 = 满了
    }

    /** 记录某个格子已占用（房子/农田等所有建筑建完即占用） */
    public static synchronized void markOccupied(int cell) {
        Territory t = load();
        if (t == null) return;
        if (!t.occupiedCells.contains(cell)) {
            t.occupiedCells.add(cell);
            t.time = new java.text.SimpleDateFormat("MM-dd HH:mm").format(new java.util.Date());
            save(t);
        }
    }

    /** 某个格子是否已占用 */
    public static synchronized boolean isOccupied(int cell) {
        Territory t = load();
        return t != null && t.occupiedCells.contains(cell);
    }

    /** 取消某个格子的占用（区域还原后格子重新可用） */
    public static synchronized void unmarkOccupied(int cell) {
        Territory t = load();
        if (t == null) return;
        if (t.occupiedCells.remove(Integer.valueOf(cell))) {
            t.time = new java.text.SimpleDateFormat("MM-dd HH:mm").format(new java.util.Date());
            save(t);
        }
    }

    /** 划定基地：中心坐标（cx, cz）→ 21×21 基地范围，房子在 1 区（左上角 7×7） */
    public static synchronized void record(MinecraftServer server, int cx, int cy, int cz, String dim) {
        Territory t = new Territory();
        t.centerX = cx;
        t.centerZ = cz;
        t.anchorX = cx - 10;   // 1 区（房子）左上角 = 中心偏移
        t.anchorY = cy;
        t.anchorZ = cz - 10;
        t.minX = cx - 10;
        t.maxX = cx + 10;
        t.minZ = cz - 10;
        t.maxZ = cz + 10;
        t.levelY = cy;
        t.blueprint = "领地";
        t.dim = dim;
        t.time = new java.text.SimpleDateFormat("MM-dd HH:mm").format(new java.util.Date());
        save(t);
        AiBotMod.LOGGER.info("[Territory] 基地已划定：中心 ({},{}) x[{},{}] z[{},{}]（1 区房子 {}×{}）基准高度 {}",
                cx, cz, t.minX, t.maxX, t.minZ, t.maxZ, HOUSE_SPAN, HOUSE_SPAN, t.levelY);
    }

    /** 兼容旧格式：anchor 模式 → 中心模式；farmCells → occupiedCells（加载时迁移） */
    private static Territory migrate(Territory t) {
        if (t.centerX == 0 && t.centerZ == 0 && t.anchorX != 0) {
            t.centerX = t.anchorX + 10;
            t.centerZ = t.anchorZ + 10;
        }
        if (t.occupiedCells == null) {
            t.occupiedCells = new java.util.ArrayList<>();
        }
        if (t.farmCells != null) {
            for (int c : t.farmCells) {
                if (!t.occupiedCells.contains(c)) t.occupiedCells.add(c);
            }
            t.farmCells = null;
        }
        return t;
    }

    public static synchronized void markLeveled(MinecraftServer server) {
        Territory t = load();
        if (t == null) return;
        t.leveled = true;
        t.time = new java.text.SimpleDateFormat("MM-dd HH:mm").format(new java.util.Date());
        save(t);
    }

    public static synchronized Territory get(MinecraftServer server) {
        return load();
    }

    /** 领地信息文本（含 9 格布局） */
    public static synchronized String info(MinecraftServer server) {
        Territory t = load();
        if (t == null) return "还没有领地（先建房，建房命令启动即划定 21×21 领地）";
        String layout = "9 格 7×7（1=房子，4/5/6=道路区禁建）：\n"
                + "  1区 2区 3区\n"
                + "  4区 5区 6区\n"
                + "  7区 8区 9区";
        java.util.List<String> occ = new java.util.ArrayList<>();
        for (int c = 1; c <= 9; c++) {
            if (t.occupiedCells.contains(c)) occ.add(c + "区");
        }
        String occText = occ.isEmpty() ? "（无）" : String.join("、", occ);
        return "基地 21×21：中心 (" + t.centerX + "," + t.centerZ + ") x[" + t.minX + "," + t.maxX + "] z[" + t.minZ + "," + t.maxZ
                + "]（房子在 1 区，左上角 " + HOUSE_SPAN + "×" + HOUSE_SPAN + "），基准高度 y=" + t.levelY
                + (t.leveled ? "，已整平" : "，未整平（territory_level 可整平）")
                + "，已占用：" + occText + "，维护蓝图「" + t.blueprint + "」\n" + layout;
    }

    private static void save(Territory t) {
        try {
            Path file = file();
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(t));
        } catch (IOException e) {
            AiBotMod.LOGGER.warn("[Territory] 保存失败: {}", e.getMessage());
        }
    }

    private static Territory load() {
        Path file = file();
        if (!Files.exists(file)) return null;
        try {
            Territory t = GSON.fromJson(Files.readString(file), Territory.class);
            return t == null ? null : migrate(t);
        } catch (Exception e) {
            AiBotMod.LOGGER.warn("[Territory] 读取失败: {}", e.getMessage());
            return null;
        }
    }

    private static Path file() {
        return Path.of(net.minecraft.client.Minecraft.getInstance().gameDirectory.getAbsolutePath(),
                "ai_bot", "territory.json");
    }
}
