package com.aibot.mod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraftforge.registries.ForgeRegistries;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 预制房蓝图系统（分层版）：
 * - 保存时按位置打标签：floor/wall/ceiling/door/interior
 * - phase=shell 只建外壳（floor+wall+ceiling+door，第一天用），phase=all 全建（默认）
 * - 预检：对比"蓝图-已建-背包"，缺料就停并报缺口+原料链
 * - 续建：跳过已存在的方块（幂等，第二天再跑只补缺的）
 * - 材料替换：build 时指定 material，外壳可换材料（如 木板→圆石）
 */
public final class BlueprintService {
    private static final double REACH = 5.5;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int STEP_DELAY_MS = 200;
    /** 建房互斥锁：同一时间只允许一个建房线程，防止重复命令互相抢玩家 */
    private static volatile boolean building = false;
    /** 移动互斥锁：一次只允许一个 drive_goto（防止并发走位互相抢 Baritone） */
    private static volatile boolean moving = false;

    private BlueprintService() {}

    public static synchronized boolean tryBeginBuild() {
        if (building) return false;
        building = true;
        return true;
    }

    public static synchronized void endBuild() {
        building = false;
    }

    public static synchronized boolean tryBeginMove() {
        if (moving) return false;
        moving = true;
        return true;
    }

    public static synchronized void endMove() {
        moving = false;
    }

    /** 保存蓝图：扫描玩家周围 宽×高×深 区域的所有非空气方块，按位置打分层标签 */
    public static String save(ServerPlayer player, String name, int w, int h, int d) {
        if (name == null || name.isBlank()) return "需要给蓝图起个名字";
        String safeName = name.trim().replaceAll("[^\\w\\u4e00-\\u9fa5-]", "_");
        var level = player.serverLevel();
        BlockPos anchor = player.blockPosition();
        int cx = w / 2, cz = d / 2, hy = h / 2;

        List<Entry> entries = new ArrayList<>();
        for (int dx = -cx; dx <= cx; dx++)
            for (int dy = -hy; dy <= hy; dy++)
                for (int dz = -cz; dz <= cz; dz++) {
                    BlockPos pos = anchor.offset(dx, dy, dz);
                    BlockState st = level.getBlockState(pos);
                    if (st.isAir()) continue;
                    var key = ForgeRegistries.BLOCKS.getKey(st.getBlock());
                    if (key == null) continue;
                    Entry e = new Entry();
                    e.block = key.toString();
                    e.x = dx;
                    e.y = dy;
                    e.z = dz;
                    Optional<Direction> facing = st.getOptionalValue(BlockStateProperties.HORIZONTAL_FACING);
                    if (facing.isPresent()) e.facing = facing.get().getName();
                    entries.add(e);
                }

        // 计算边界、归一化到最小角（地板角=(0,0,0)）并打标签
        if (!entries.isEmpty()) {
            int minX = entries.stream().mapToInt(e -> e.x).min().orElse(0);
            int minY = entries.stream().mapToInt(e -> e.y).min().orElse(0);
            int minZ = entries.stream().mapToInt(e -> e.z).min().orElse(0);
            int maxX = entries.stream().mapToInt(e -> e.x).max().orElse(0);
            int maxY = entries.stream().mapToInt(e -> e.y).max().orElse(0);
            int maxZ = entries.stream().mapToInt(e -> e.z).max().orElse(0);
            for (Entry e : entries) {
                e.x -= minX;
                e.y -= minY;
                e.z -= minZ;
                e.role = roleOf(e, 0, maxX - minX, 0, maxY - minY, 0, maxZ - minZ);
            }
        }

        JsonArray blocks = new JsonArray();
        for (Entry e : entries) {
            JsonObject o = new JsonObject();
            o.addProperty("block", e.block);
            o.addProperty("x", e.x);
            o.addProperty("y", e.y);
            o.addProperty("z", e.z);
            o.addProperty("role", e.role);
            if (e.facing != null) o.addProperty("facing", e.facing);
            blocks.add(o);
        }

        JsonObject root = new JsonObject();
        root.addProperty("name", safeName);
        root.addProperty("size", blocks.size());
        root.add("blocks", blocks);

        try {
            Path dir = dir().resolve("blueprints");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(safeName + ".json"), GSON.toJson(root));
        } catch (IOException e) {
            return "蓝图保存失败: " + e.getMessage();
        }
        return "已保存蓝图「" + safeName + "」：" + blocks.size() + " 个方块（区域 " + w + "×" + h + "×" + d
                + "），已分层：外壳/家具 可分期建设";
    }

    /** 回放建造：phase=shell|all，material 可选替换外壳材料 */
    public static void build(ServerPlayer player, String name, int ax, int ay, int az,
                             String phase, String material,
                             Consumer<String> notice, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        if (!tryBeginBuild()) {
            done.accept("建房进行中（刚才的建房还没完成），等它结束再试");
            return;
        }
        List<Entry> entries = load(name);
        if (entries == null) {
            endBuild();
            done.accept("没有找到蓝图「" + name + "」（先 !blueprint_save 保存）");
            return;
        }
        if (entries.isEmpty()) {
            endBuild();
            done.accept("蓝图「" + name + "」是空的");
            return;
        }

        boolean shellOnly = "shell".equalsIgnoreCase(phase);
        if (shellOnly) {
            List<Entry> filtered = new ArrayList<>();
            for (Entry e : entries) if (isShell(e.role)) filtered.add(e);
            entries = filtered;
            if (entries.isEmpty()) { done.accept("蓝图没有外壳部分（已经建完外壳？）"); return; }
        }

        // 材料替换：外壳（floor/wall/ceiling）换用指定材料
        Block materialBlock = null;
        if (material != null && !material.isBlank()) {
            materialBlock = resolveBlock(material);
            if (materialBlock == null) { done.accept("未知材料: " + material); return; }
        }
        for (Entry e : entries) {
            Block b = resolveBlock(e.block);
            if (b == null || b == Blocks.AIR) continue;
            if (materialBlock != null && isShell(e.role) && !e.block.contains("door")) {
                b = materialBlock;
            }
            e.resolved = b;
        }

        // 预检（服务端线程）：蓝图 - 已建 - 背包。锚点=地表一角，房子整体下沉1格（地板在坑里，门与地齐平）
        var level = player.serverLevel();
        Map<Item, Integer> needed = new LinkedHashMap<>();
        for (Entry e : entries) {
            if (e.resolved == null) continue;
            BlockPos abs = new BlockPos(ax + e.x, ay + e.y, az + e.z);
            if (level.getBlockState(abs).is(e.resolved)) continue; // 宸插缓
            needed.merge(e.resolved.asItem(), 1, Integer::sum);
        }
        if (!needed.isEmpty()) {
            List<String> missing = new ArrayList<>();
            for (var n : needed.entrySet()) {
                int have = inventoryCount(player, n.getKey());
                if (have < n.getValue()) {
                    missing.add(itemName(n.getKey()) + " x" + (n.getValue() - have));
                }
            }
            if (!missing.isEmpty()) {
                StringBuilder sb = new StringBuilder("缺材料：");
                sb.append(String.join("「", missing)).append("」");
                sb.append(CraftingService.materialHint(player, needed.keySet().iterator().next(),
                        needed.values().iterator().next()));
                if (shellOnly) sb.append("（建议先建外壳过夜，材料齐了再回来续建）");
                done.accept(sb.toString());
                return;
            }
        }

        buildShellPhases(player, entries, name, ax, ay, az, shellOnly, notice, done);
    }

    /** 通用外壳建造执行器：整地→外墙→门→进门→内部地板→内部顶板（蓝图和算法房共用） */
    public static void buildShellPhases(ServerPlayer player, List<Entry> entries, String name,
                                        int ax, int ay, int az, boolean shellOnly,
                                        Consumer<String> notice, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        if (!tryBeginBuild()) {
            done.accept("建房进行中（刚才的建房还没完成），等它结束再试");
            return;
        }
        if (entries == null || entries.isEmpty()) {
            endBuild();
            done.accept("没有可建造的方块");
            return;
        }
        // 材料预检（蓝图 - 已建 - 背包）：缺材料不停手，先发第一轮建造通知，缺口留给完成时汇报
        var level = player.serverLevel();
        Map<Item, Integer> needed = new LinkedHashMap<>();
        for (Entry e : entries) {
            if (e.resolved == null) continue;
            BlockPos abs = new BlockPos(ax + e.x, ay + e.y, az + e.z);
            if (level.getBlockState(abs).is(e.resolved)) continue; // 宸插缓
            needed.merge(e.resolved.asItem(), 1, Integer::sum);
        }
        final List<String> missingList = new ArrayList<>();
        if (!needed.isEmpty()) {
            for (var n : needed.entrySet()) {
                int have = inventoryCount(player, n.getKey());
                if (have < n.getValue()) {
                    missingList.add(itemName(n.getKey()) + " x" + (n.getValue() - have));
                }
            }
            if (!missingList.isEmpty()) {
                List<String> cur = new ArrayList<>();
                List<String> needAll = new ArrayList<>();
                for (var n : needed.entrySet()) {
                    cur.add(itemName(n.getKey()) + " x" + inventoryCount(player, n.getKey()));
                    needAll.add(itemName(n.getKey()) + " x" + n.getValue());
                }
                StringBuilder nb = new StringBuilder("当前材料：").append(String.join("「", cur))
                        .append("；所需：").append(String.join("「", needAll))
                        .append("；缺：").append(String.join("「", missingList))
                        .append("。正在开始第一轮建造（有材料的先建，缺的补料后再续建）");
                if (notice != null) notice.accept(nb.toString());
            }
        }

        // 分阶段建造参数
        int maxX = entries.stream().mapToInt(e -> e.x).max().orElse(0);
        int maxY = entries.stream().mapToInt(e -> e.y).max().orElse(0);
        int maxZ = entries.stream().mapToInt(e -> e.z).max().orElse(0);

        // 建房命令启动 → 划定 21×21 领地（门与领地地面齐平）
        TerritoryMemory.record(player.getServer(), ax, ay, az,
                player.serverLevel().dimension().location().toString());

        // 建房期间禁止 Baritone 破坏/放置
        net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(true));

        final MinecraftServer server = player.getServer();
        final int[] placed = new int[1];
        final int[] skipped = new int[1];
        final List<String> missing2 = new ArrayList<>();

        final List<Entry> fEntries = entries;
        Thread th = new Thread(() -> {
            boolean interrupted = false;
            try {
                // 阶段0：整平房子地基（7×7 凸挖凹填到 ay，一格一格，高起草方块先清掉）
                int[] fr = flattenBlockByBlock(player, server, ax, ay, az, 0, maxX, 0, maxZ, 1);
                checkAlive(player);
                // 阶段1：建地板 + 校验补齐（缺块先驱离玩家再补；补不齐则停止，绝不带洞进下一阶段）
                buildPhase(player, server, fEntries, "floor", ax, ay, az, placed, skipped, missing2);
                if (!verifyPhase(player, server, fEntries, "floor", ax, ay, az, placed, skipped, missing2)) {
                    reportIncomplete(player, server, name, "地板", placed, skipped, missing2, done);
                    return;
                }
                checkAlive(player);
                // 阶段2：墙（逐层，外部绕圈）+ 校验补齐（按 y 从下往上补）
                buildPhase(player, server, fEntries, "walls", ax, ay, az, placed, skipped, missing2);
                if (!verifyPhase(player, server, fEntries, "walls", ax, ay, az, placed, skipped, missing2)) {
                    reportIncomplete(player, server, name, "墙体", placed, skipped, missing2, done);
                    return;
                }
                // 阶段3：顶（边缘→中心） 校验
                buildPhase(player, server, fEntries, "ceiling", ax, ay, az, placed, skipped, missing2);
                if (!verifyPhase(player, server, fEntries, "ceiling", ax, ay, az, placed, skipped, missing2)) {
                    reportIncomplete(player, server, name, "顶板", placed, skipped, missing2, done);
                    return;
                }
                // 阶段4：门最后装 + 校验
                buildPhase(player, server, fEntries, "door", ax, ay, az, placed, skipped, missing2);
                verifyPhase(player, server, fEntries, "door", ax, ay, az, placed, skipped, missing2);
            } catch (InterruptedException ignored) {
                interrupted = true;
            } finally {
                net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(false));
                endBuild();
            }
            final boolean wasInterrupted = interrupted;
            server.execute(() -> {
                // 建完 → 自动设置家（门坐标=门条目中 y 最小的=门底；内部范围 bbox 缩一圈）
                if (!wasInterrupted && placed[0] > 0) {
                    setHome(player, ax, ay, az, name, maxX, maxY, maxZ, fEntries);
                }
                StringBuilder sb = new StringBuilder("「" + name + "」");
                if (wasInterrupted) {
                    sb.append("建房中断（玩家死亡或离线）：已放置").append(placed[0])
                            .append(" 块。重新执行命令可续建（已建的会自动跳过）");
                } else {
                    sb.append("建造完成：放置 ").append(placed[0])
                            .append(" 块，跳过 ").append(skipped[0]).append(" 块）");
                    if (!missingList.isEmpty()) {
                        sb.append("。还需材料：").append(String.join("「", missingList))
                                .append("（补料后重新执行命令即可续建）");
                    }
                    if (!missing2.isEmpty()) {
                        sb.append("（例如：").append(String.join("，", missing2)).append("）");
                    }
                    sb.append("。领地已划分（房子在 1 区），需要整平用 territory_level");
                }
                done.accept(sb.toString());
            });
        });
        th.setDaemon(true);
        th.start();
    }

    /** 玩家存活检查：死亡/离线 → 中断建房（抛 InterruptedException，finally 释放锁） */
    private static void checkAlive(ServerPlayer player) throws InterruptedException {
        if (player == null || !player.isAlive()) {
            throw new InterruptedException("player dead");
        }
    }

    /** 算法建房（外壳）：按尺寸/材料/门朝向生成外壳方块表，完全确定无推断 */
    public static void buildHouse(ServerPlayer player, int ax, int ay, int az,
                                  int w, int d, int h, String material, String facing,
                                  Consumer<String> notice, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        if (w < 3 || d < 3 || h < 3 || w % 2 == 0 || d % 2 == 0 || h % 2 == 0) {
            done.accept("尺寸要是 ≥3 的奇数（如 7 7 7）");
            return;
        }
        Block mat = (material == null || material.isBlank())
                ? Blocks.OAK_PLANKS : resolveBlock(material);
        if (mat == null || mat == Blocks.AIR) {
            done.accept("未知材料: " + material);
            return;
        }
        Direction doorSide = Direction.byName(facing == null ? "" : facing.trim().toLowerCase());
        if (doorSide == null || doorSide.getAxis() == Direction.Axis.Y) {
            doorSide = Direction.SOUTH; // 默认朝南
        }

        List<Entry> entries = generateHouseShell(w, d, h, mat, doorSide);
        for (Entry e : entries) e.resolved = resolveBlock(e.block);
        buildShellPhases(player, entries, "算法房" + w + "×" + d + "×" + h, ax, ay, az, true,
                notice, done);
    }
    /** 生成外壳方块表：地板(rel 0) + 墙(rel 1..h-2 周界留门洞) + 门(rel 1-2) + 顶(rel h-1) */
    private static List<Entry> generateHouseShell(int w, int d, int h, Block material, Direction doorSide) {
        List<Entry> entries = new ArrayList<>();
        String matId = ForgeRegistries.BLOCKS.getKey(material).toString();
        int wallTop = h - 2;
        int ceilY = h - 1;
        // 门柱（门高 rel 1，架在地板上）→ 下沉1格后门底=地表，与地齐平
        int doorX, doorZ;
        if (doorSide == Direction.NORTH) { doorX = w / 2; doorZ = 0; }
        else if (doorSide == Direction.SOUTH) { doorX = w / 2; doorZ = d - 1; }
        else if (doorSide == Direction.EAST) { doorX = w - 1; doorZ = d / 2; }
        else { doorX = 0; doorZ = d / 2; } // WEST

        // 地板
        for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) {
            Entry e = new Entry();
            e.block = matId; e.x = x; e.y = 0; e.z = z; e.role = "floor";
            entries.add(e);
        }
        // 墙（周界，留门洞）
        for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) {
            if (x != 0 && x != w - 1 && z != 0 && z != d - 1) continue;
            for (int y = 1; y <= wallTop; y++) {
                if (x == doorX && z == doorZ && y <= 2) continue; // 门洞
                Entry e = new Entry();
                e.block = matId; e.x = x; e.y = y; e.z = z; e.role = "walls";
                entries.add(e);
            }
        }
        // 门
        for (int y = 1; y <= 2; y++) {
            Entry e = new Entry();
            e.block = "minecraft:oak_door"; e.x = doorX; e.y = y; e.z = doorZ; e.role = "door";
            e.facing = doorSide.getName();
            entries.add(e);
        }
        // 顶
        for (int x = 0; x < w; x++) for (int z = 0; z < d; z++) {
            Entry e = new Entry();
            e.block = matId; e.x = x; e.y = ceilY; e.z = z; e.role = "ceiling";
            entries.add(e);
        }
        return entries;
    }

    /** 按指定范围保存蓝图（锚点=范围一角），供领地等场景自动存档 */
    public static String saveRegion(String name, int ax, int ay, int az, int w, int h, int d) {
        String safeName = name.trim().replaceAll("[^\\w\\u4e00-\\u9fa5-]", "_");
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.level == null) return "世界未加载";
        var level = mc.level;
        List<Entry> entries = new ArrayList<>();
        for (int dx = 0; dx < w; dx++)
            for (int dy = 0; dy < h; dy++)
                for (int dz = 0; dz < d; dz++) {
                    BlockPos pos = new BlockPos(ax + dx, ay + dy, az + dz);
                    BlockState st = level.getBlockState(pos);
                    if (st.isAir()) continue;
                    var key = ForgeRegistries.BLOCKS.getKey(st.getBlock());
                    if (key == null) continue;
                    Entry e = new Entry();
                    e.block = key.toString();
                    e.x = dx;
                    e.y = dy;
                    e.z = dz;
                    Optional<Direction> facing = st.getOptionalValue(BlockStateProperties.HORIZONTAL_FACING);
                    if (facing.isPresent()) e.facing = facing.get().getName();
                    entries.add(e);
                }
        // 归一化到最小角并打标签
        if (!entries.isEmpty()) {
            int minX = entries.stream().mapToInt(e -> e.x).min().orElse(0);
            int minY = entries.stream().mapToInt(e -> e.y).min().orElse(0);
            int minZ = entries.stream().mapToInt(e -> e.z).min().orElse(0);
            int maxX = entries.stream().mapToInt(e -> e.x).max().orElse(0);
            int maxY = entries.stream().mapToInt(e -> e.y).max().orElse(0);
            int maxZ = entries.stream().mapToInt(e -> e.z).max().orElse(0);
            for (Entry e : entries) {
                e.x -= minX;
                e.y -= minY;
                e.z -= minZ;
                e.role = roleOf(e, 0, maxX - minX, 0, maxY - minY, 0, maxZ - minZ);
            }
        }
        JsonArray blocks = new JsonArray();
        for (Entry e : entries) {
            JsonObject o = new JsonObject();
            o.addProperty("block", e.block);
            o.addProperty("x", e.x);
            o.addProperty("y", e.y);
            o.addProperty("z", e.z);
            o.addProperty("role", e.role);
            if (e.facing != null) o.addProperty("facing", e.facing);
            blocks.add(o);
        }
        JsonObject root = new JsonObject();
        root.addProperty("name", safeName);
        root.addProperty("size", blocks.size());
        root.add("blocks", blocks);
        try {
            Path dir = dir().resolve("blueprints");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(safeName + ".json"), GSON.toJson(root));
        } catch (IOException e) {
            return "蓝图保存失败: " + e.getMessage();
        }
        return "已保存领地蓝图「" + safeName + "」：" + blocks.size() + " 个方块（区域 " + w + "×" + h + "×" + d + "）";
    }

    /** 领地整平：21×21 泥土大平面（避开中心 7×7 房子区域），完成后自动存领地蓝图 */
    public static void territoryLevel(ServerPlayer player, Consumer<String> notice, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        TerritoryMemory.Territory t = TerritoryMemory.get(player.getServer());
        if (t == null) { done.accept("还没有领地（先建房划定）"); return; }
        final MinecraftServer server = player.getServer();
        final int[] dug = new int[1];
        final int[] filled = new int[1];
        // 领地范围减中心房子区域（7×7）
        int houseMinX = t.anchorX, houseMaxX = t.anchorX + TerritoryMemory.HOUSE_SPAN - 1;
        int houseMinZ = t.anchorZ, houseMaxZ = t.anchorZ + TerritoryMemory.HOUSE_SPAN - 1;
        // 整地期间禁止 Baritone 破坏/放置 + 不抢转向（防转圈）
        net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(true));

        Thread th = new Thread(() -> {
            try {
                int[] fr = levelTerritory(player, server, t, houseMinX, houseMaxX, houseMinZ, houseMaxZ);
                dug[0] = fr[0];
                filled[0] = fr[1];
                // 校验：表面是否全为泥土（缺的补、草换土），深洞不强行填
                int fixed = verifyTerritory(player, server, t, houseMinX, houseMaxX, houseMinZ, houseMaxZ);
                // 整平完成 → 自动存领地蓝图（21×21，覆盖到房子顶）
                String saveMsg = saveRegion("领地", t.minX, t.levelY - 2, t.minZ,
                        TerritoryMemory.TERRITORY_SIZE, 10, TerritoryMemory.TERRITORY_SIZE);
                TerritoryMemory.markLeveled(server);
                server.execute(() -> {
                    StringBuilder sb = new StringBuilder("领地整平完成：挖 ").append(dug[0])
                            .append(" 格、泥土垫 ").append(filled[0]).append(" 格、校验补洞").append(fixed).append(" 处");
                    sb.append("。").append(saveMsg);
                    sb.append("。以后领地缺块（苦力怕炸等）用 drive_build_blueprint 领地 修复");
                    done.accept(sb.toString());
                });
            } catch (InterruptedException ignored) {
                server.execute(() -> done.accept("领地整平中断（玩家死亡/离线），重新执行可继续"));
            } finally {
                net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(false));
            }
        });
        th.setDaemon(true);
        th.start();
    }

    /** 走到安全站立点：目标旁若无安全可站格（坑里），找离目标最近的可站立点；找不到返回 false（跳过处理，防埋人） */
    private static boolean walkToSafeStand(ServerPlayer player, BlockPos around) throws InterruptedException {
        var level = player.serverLevel();
        BlockPos goal = new BlockPos(around.getX() + 1, around.getY(), around.getZ());
        if (!LocalWalker.isStandable(level, goal)) {
            // 大坑/障碍时：在 ±5 内找离目标最近的可站立点（绝不能选远处，避免被派到房子门口）
            BlockPos best = null;
            double bestD = Double.MAX_VALUE;
            for (int dx = -5; dx <= 5; dx++)
                for (int dz = -5; dz <= 5; dz++)
                    for (int dy = -3; dy <= 3; dy++) {
                        BlockPos p = new BlockPos(around.getX() + dx, around.getY() + dy, around.getZ() + dz);
                        if (!LocalWalker.isStandable(level, p)) continue;
                        double dd = sqDist2(p, around);
                        if (dd < bestD) { bestD = dd; best = p; }
                    }
            if (best == null) return false;
            goal = best;
        }
        walkTo(player, goal);
        return true;
    }

    /** 等待玩家走到目标格附近（≤2 格，y 对齐），最多约 12 秒；返回是否到位（防止隔空锄地/放置） */
    private static boolean waitReach(ServerPlayer player, BlockPos pos) throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            double dx = player.getX() - (pos.getX() + 0.5);
            double dz = player.getZ() - (pos.getZ() + 0.5);
            double dy = player.getY() - pos.getY();
            if (dx * dx + dz * dz <= 4.0 && dy > -0.5 && dy < 2.5) return true;
            Thread.sleep(300);
        }
        return false;
    }

    /** 领地逐格整平：先一次性扫描全区域记录需处理列，只走过去处理；凸起挖、凹陷填、杂草清、表面补土 */
    private static int[] levelTerritory(ServerPlayer player, MinecraftServer server,
                                        TerritoryMemory.Territory t,
                                        int houseMinX, int houseMaxX, int houseMinZ, int houseMaxZ)
            throws InterruptedException {
        var level = player.serverLevel();
        int dug = 0;
        int filled = 0;
        int skippedSafe = 0;
        // 一次性扫描：找出需要处理的列（凸起/凹陷/杂草/洞），平坦列直接跳过
        List<int[]> work = new ArrayList<>();
        for (int x = t.minX; x <= t.maxX; x++)
            for (int z = t.minZ; z <= t.maxZ; z++) {
                if (x >= houseMinX && x <= houseMaxX && z >= houseMinZ && z <= houseMaxZ) continue; // 避开房子
                int top = Integer.MIN_VALUE;
                for (int y = t.levelY + 6; y >= t.levelY - 8; y--) {
                    if (!level.getBlockState(new BlockPos(x, y, z)).isAir()) { top = y; break; }
                }
                if (top == Integer.MIN_VALUE) top = t.levelY - 1;
                boolean surfaceClean = level.getBlockState(new BlockPos(x, t.levelY, z)).is(Blocks.DIRT)
                        || level.getBlockState(new BlockPos(x, t.levelY, z)).is(Blocks.GRASS_BLOCK);
                if (top != t.levelY || !surfaceClean) {
                    work.add(new int[]{x, z, top});
                }
            }
        AiBotMod.LOGGER.info("[Territory] 扫描完成：{} 列需处理 / {} 列平坦跳过",
                work.size(), TerritoryMemory.TERRITORY_SIZE * TerritoryMemory.TERRITORY_SIZE - TerritoryMemory.HOUSE_SPAN * TerritoryMemory.HOUSE_SPAN - work.size());
        // 只处理需处理的列
        for (int[] w : work) {
            int x = w[0];
            int z = w[1];
            int top = w[2];
            checkAlive(player);
            // 走到安全站立点（坑旁边，绝不进坑）
            if (!walkToSafeStand(player, new BlockPos(x, t.levelY, z))) {
                skippedSafe++;
                continue;
            }
            // 1) 凸起：挖掉高于平面高度的
            if (top > t.levelY) {
                for (int y = top; y > t.levelY; y--) {
                    final BlockPos p = new BlockPos(x, y, z);
                    server.execute(() -> {
                        lookAtBlock(player, p);
                        player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                        level.destroyBlock(p, true);
                    });
                    Thread.sleep(130);
                    dug++;
                }
            }
            // 2) 凹陷：垫土（最多 3 格厚，深洞/洞穴不填满；没泥土用免费泥土兜底）
            if (top < t.levelY) {
                int fillTo = Math.min(t.levelY, top + 3);
                for (int y = top + 1; y <= fillTo; y++) {
                    final BlockPos p = new BlockPos(x, y, z);
                    server.execute(() -> {
                        if (!level.getBlockState(p).isAir()) return;
                        placeDirt(player, level, p);
                    });
                    Thread.sleep(130);
                    filled++;
                }
            }
            // 3) 表面 ay 层：杂草（非实心植物）→ 清掉补土；空气洞 → 补土；草方块/泥土保留不动
            final BlockPos surf = new BlockPos(x, t.levelY, z);
            server.execute(() -> {
                BlockState st = level.getBlockState(surf);
                if (st.is(Blocks.DIRT) || st.is(Blocks.GRASS_BLOCK)) return; // 地面方块保留
                // 植物类（杂草/花等可替换非实心）→ 清除
                if (st.canBeReplaced() || !st.isSolidRender(level, surf)) {
                    lookAtBlock(player, surf);
                    player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                    level.destroyBlock(surf, true);
                }
            });
            Thread.sleep(130);
            server.execute(() -> {
                if (level.getBlockState(surf).isAir()
                        && level.getBlockState(surf.below()).isSolidRender(level, surf.below())) {
                    placeDirt(player, level, surf);
                }
            });
            Thread.sleep(130);
            if ((dug + filled) % 40 == 1) {
                AiBotMod.LOGGER.info("[Territory] 整平进度：挖 {} 垫 {} @ ({},{})", dug, filled, x, z);
            }
        }
        AiBotMod.LOGGER.info("[Territory] 整平完成：挖 {} 垫 {}（无安全站立点跳过 {} 列）", dug, filled, skippedSafe);
        return new int[]{dug, filled};
    }

    // ==================== 基地建造（统一入口：建筑名 + 区号） ====================

    /** 划定基地：AI 选中心坐标 → 21×21 基地范围（1 区=左上角房子）。每存档唯一——已有基地则拒绝 */
    public static void baseSet(ServerPlayer player, int cx, int cy, int cz, Consumer<String> progress, Consumer<String> done) {
        var server = player.server;
        TerritoryMemory.Territory old = TerritoryMemory.get(server);
        if (old != null) {
            done.accept("该存档已有基地（中心 (" + old.centerX + "," + old.centerZ + ")）。每存档只能设一个基地，暂不支持更换（未来版本支持删除后重设）");
            return;
        }
        TerritoryMemory.record(server, cx, cy, cz, player.serverLevel().dimension().location().toString());
        done.accept("基地已划定：中心 (" + cx + "," + cy + "," + cz + ")，21×21 范围，1 区（左上角）建房子。之后用 drive_build 指定区建建筑");
    }

    /** 单区清场（3D 整平）：扫描 7×7 列地形 → 基准高度（中位数）→ 凸起挖平、凹陷填平（≤3格）、表面清杂草；返回基准高度 */
    private static int clearCell(ServerPlayer player, MinecraftServer server,
                                 TerritoryMemory.Territory t, int minX, int minZ,
                                 Consumer<String> progress) throws InterruptedException {
        var level = player.serverLevel();
        List<Integer> tops = new ArrayList<>();
        int[][] topMap = new int[7][7];
        // 1) 扫描列地形
        for (int x = 0; x < 7; x++)
            for (int z = 0; z < 7; z++) {
                int top = Integer.MIN_VALUE;
                for (int y = t.levelY + 6; y >= t.levelY - 8; y--) {
                    if (!level.getBlockState(new BlockPos(minX + x, y, minZ + z)).isAir()) { top = y; break; }
                }
                if (top == Integer.MIN_VALUE) top = t.levelY - 1;
                topMap[x][z] = top;
                tops.add(top);
            }
        // 2) 基准 = 中位数
        tops.sort(Integer::compareTo);
        int base = tops.get(tops.size() / 2);
        AiBotMod.LOGGER.info("[Clear] 区 ({},{}) 地形中位基准 y={}", minX, minZ, base);
        // 3) 逐列整平：凸起挖、凹陷填（≤3格）、表面清理
        int dug = 0, filled = 0;
        for (int x = 0; x < 7; x++)
            for (int z = 0; z < 7; z++) {
                int top = topMap[x][z];
                int bx = minX + x;
                int bz = minZ + z;
                checkAlive(player);
                if (!walkToSafeStand(player, new BlockPos(bx, base, bz))) continue;
                if (!waitArrive(player, bx, base, bz)) continue;
                // 凸起：挖到基准
                if (top > base) {
                    for (int y = top; y > base; y--) {
                        final BlockPos p = new BlockPos(bx, y, bz);
                        server.execute(() -> {
                            lookAtBlock(player, p);
                            player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                            level.destroyBlock(p, true);
                        });
                        Thread.sleep(130);
                        dug++;
                    }
                }
                // 凹陷：填到基准（≤3 格）
                if (top < base) {
                    int fillTo = Math.min(base, top + 3);
                    for (int y = top + 1; y <= fillTo; y++) {
                        final BlockPos p = new BlockPos(bx, y, bz);
                        server.execute(() -> {
                            if (!level.getBlockState(p).isAir()) return;
                            placeDirt(player, level, p);
                        });
                        Thread.sleep(130);
                        filled++;
                    }
                }
                // 表面 (bx, base, bz) 必须是泥土：非泥土 → 挖掉补土
                final BlockPos surf = new BlockPos(bx, base, bz);
                server.execute(() -> {
                    BlockState st = level.getBlockState(surf);
                    if (st.is(Blocks.DIRT)) return;
                    lookAtBlock(player, surf);
                    player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                    level.destroyBlock(surf, true);
                });
                Thread.sleep(130);
                server.execute(() -> {
                    if (level.getBlockState(surf).isAir()
                            && level.getBlockState(surf.below()).isSolidRender(level, surf.below())) {
                        placeDirt(player, level, surf);
                    }
                });
                Thread.sleep(130);
                if ((dug + filled) % 25 == 1) {
                    progress.accept("清场中：挖 " + dug + " 垫 " + filled);
                }
            }
        progress.accept("清场完成：挖 " + dug + " 垫 " + filled + "，基准高度 y=" + base);
        return base;
    }

    /** 基地建造：building=home（1 区建房）/ farm（指定区或自动找空区建农田）；cell=区号 1~9，0=自动 */
    public static void buildBase(ServerPlayer player, String building, int cell,
                                 Consumer<String> progress, Consumer<String> done) {
        String b = building == null ? "" : building.trim().toLowerCase();
        MinecraftServer server = player.server;
        TerritoryMemory.Territory t = TerritoryMemory.get(server);
        if (t == null) {
            done.accept("还没有基地（先调 drive_base_set 选中心坐标划定 21×21 基地）");
            return;
        }
        if (b.contains("家") || b.contains("房") || b.equals("home") || b.equals("house") || b.equals("h")) {
            // 房子固定 1 区：1 区已占用则拒绝（房子只能建一次）
            if (TerritoryMemory.isOccupied(1)) {
                done.accept("1 区（房子）已建造。新建筑请在 2~9 区选空区（4/5/6 区是道路区禁建）");
                return;
            }
            int[] xz = cellXZ(t, 1);
            buildBaseWithClear(player, server, t, "home", 1, xz[0], xz[1], progress, done);
        } else if (b.contains("田") || b.equals("farm") || b.equals("f")) {
            int target = cell;
            // 非法（0/1/4~9 道路区/已占用）→ 自动找空区
            if (target < 2 || target > 9 || target == 1
                    || (target >= 4 && target <= 6)
                    || TerritoryMemory.isOccupied(target)) {
                target = 0;
            }
            if (target == 0) {
                target = TerritoryMemory.findNextFreeCell();
            }
            if (target == -1) {
                done.accept("还没有基地（先调 drive_base_set 选中心坐标）");
                return;
            }
            if (target == 0) {
                done.accept("2~3/7~9 区已全部占用，请先清理（drive_territory_restore）或扩展基地");
                return;
            }
            int[] xz = cellXZ(t, target);
            buildBaseWithClear(player, server, t, "farm", target, xz[0], xz[1], progress, done);
        } else {
            done.accept("未知建筑名: " + building + "（支持 home=房子（1区）、farm=农田（2~9区，4/5/6 道路区禁建））");
        }
    }

    /** 清场 + 建筑（清场算法含高低：凸起挖、凹陷填、基准=地形中位数） */
    private static void buildBaseWithClear(ServerPlayer player, MinecraftServer server,
                                           TerritoryMemory.Territory t, String kind, int cell,
                                           int minX, int minZ,
                                           Consumer<String> progress, Consumer<String> done) {
        if (!tryBeginBuild()) {
            done.accept("建造进行中，稍后再试");
            return;
        }
        new Thread(() -> {
            try {
                net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(true));
                // 1) 3D 清场：基准高度 = 该区地形中位数
                progress.accept("开始清场（" + cell + " 区）……");
                int base = clearCell(player, server, t, minX, minZ, progress);
                // 2) 建筑
                if ("home".equals(kind)) {
                    // buildHouse 是异步的（内部起线程）：占用标记放在完成回调里
                    buildHouse(player, minX, base, minZ, 7, 7, 5, "", "south", progress, msg -> {
                        TerritoryMemory.markOccupied(1); // 房子建完 → 1 区占用
                        progress.accept("1 区（房子）建造完成，已设为占用");
                        done.accept(msg);
                    });
                } else {
                    // farm：清场后直接锄地（不调 buildFarm——它自管锁/线程，这里会冲突）
                    int hoeSlot = findHoeSlot(player);
                    if (hoeSlot < 0) {
                        done.accept("背包没有锄头（任意材质），先合成一把");
                        return;
                    }
                    checkAlive(player);
                    String r = buildOneFarm(player, server, t, minX, minZ, base, hoeSlot);
                    if (r.startsWith("完成")) {
                        TerritoryMemory.markOccupied(cell); // 农田建完 → 占用
                        progress.accept("农田 " + cell + " 区：" + r);
                        done.accept("农田建造完成（" + cell + " 区已占用，中心已放水，耕地不会变回泥土）");
                    } else {
                        progress.accept("农田 " + cell + " 区：" + r);
                        done.accept("农田建造未完成（原因见上一步报告）");
                    }
                }
            } catch (InterruptedException e) {
                done.accept("建造中断（玩家死亡/离线）");
            } catch (Exception e) {
                AiBotMod.LOGGER.error("[Build] 异常", e);
                done.accept("建造异常：" + e.getMessage());
            } finally {
                net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(false));
                endBuild();
            }
        }, "base-build").start();
    }

    /** 放泥土：背包有泥土用背包的，没有用免费泥土（施工兜底，保证整平完成） */
    private static void placeDirt(ServerPlayer player, net.minecraft.world.level.Level level, BlockPos pos) {
        Item fill = pickFillItem(player, true);
        if (fill != null) {
            removeOne(player, fill);
        }
        lookAtBlock(player, pos);
        player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
        level.setBlock(pos, Blocks.DIRT.defaultBlockState(), 3);
    }

    // ==================== 农田建造与维护（领地 7×7 格） ====================

    /** 建造农田（工具集合：农田块）：在指定格子（默认 2,3）建 7×7 农田——中心挖坑先放水（防止耕地变回泥土），再锄出 48 块耕地 */
    /** 建造农田（自动选址或指定区）：cell=0 自动找第一个空位（从 2 开始，1 区是房子）；cell 2~9 指定区 */
    public static void buildFarm(ServerPlayer player, int cell, Consumer<String> progress, Consumer<String> done) {
        if (!tryBeginBuild()) {
            done.accept("农田建造进行中，稍后再试");
            return;
        }
        new Thread(() -> {
            try {
                // 施工模式：禁止 Baritone 破坏/放置方块（防止它拆方块开路）+ freeLook 防抢转向
                net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(true));
                MinecraftServer server = player.server;
                TerritoryMemory.Territory t = TerritoryMemory.get(server);
                if (t == null) {
                    done.accept("还没有领地（先建房，建房命令启动即划定 21×21 领地）");
                    return;
                }
                // 选址：cell 2~9 指定；0 = 自动找第一个空位（从 2 开始，1 区是房子）
                int targetCell = cell;
                if (targetCell < 2 || targetCell > 9 || targetCell == 1
                        || (targetCell >= 4 && targetCell <= 6)
                        || TerritoryMemory.isOccupied(targetCell)) {
                    targetCell = 0;
                }
                if (targetCell == 0) {
                    targetCell = TerritoryMemory.findNextFreeCell();
                }
                if (targetCell == -1) {
                    done.accept("还没有基地（先调 drive_base_set 选中心坐标）");
                    return;
                }
                if (targetCell == 0) {
                    done.accept("2~3/7~9 区已全部占用，请先清理或扩展基地");
                    return;
                }
                // 预检：锄头（水桶可选——中心已有水/或能自动装水就不用满水桶）
                int hoeSlot = findHoeSlot(player);
                if (hoeSlot < 0) {
                    done.accept("背包没有锄头（任意材质），先合成一把");
                    return;
                }
                checkAlive(player);
                int[] xz = cellXZ(t, targetCell);
                AiBotMod.LOGGER.info("[Farm] 选址：{} 区 @ ({},{})", targetCell, xz[0], xz[1]);
                String r = buildOneFarm(player, server, t, xz[0], xz[1], t.levelY, hoeSlot);
                AiBotMod.LOGGER.info("[Farm] {} 区结果：{}", targetCell, r);
                if (r.startsWith("完成")) {
                    TerritoryMemory.markOccupied(targetCell);
                    progress.accept("农田 " + targetCell + " 区：" + r);
                    done.accept("农田建造完成（" + targetCell + " 区已占用，中心已放水，耕地不会变回泥土）");
                } else {
                    progress.accept("农田 " + targetCell + " 区：" + r);
                    done.accept("农田建造未完成（原因见上一步报告）");
                }
            } catch (InterruptedException e) {
                AiBotMod.LOGGER.info("[Farm] 中断");
                done.accept("农田建造中断（玩家死亡/离线）");
            } catch (Exception e) {
                AiBotMod.LOGGER.error("[Farm] 建造异常", e);
                done.accept("农田建造异常：" + e.getMessage());
            } finally {
                net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(false));
                endBuild();
            }
        }, "farm-build").start();
    }

    /** 建一块 7×7 农田：中心挖坑放水 → 锄地 48 格 → 校验；返回结果描述。ay=农田基准高度（清场后） */
    private static String buildOneFarm(ServerPlayer player, MinecraftServer server,
                                       TerritoryMemory.Territory t, int minX, int minZ,
                                       int ay, int hoeSlot)
            throws InterruptedException {
        var level = player.serverLevel();
        int cx = minX + 3;
        int cz = minZ + 3;
        BlockPos center = new BlockPos(cx, ay, cz);
        // 续建检查：中心已有水 → 跳过挖坑放水（中断恢复，不浪费水桶）
        boolean centerWater = level.getBlockState(center).getFluidState().is(net.minecraft.world.level.material.Fluids.WATER);
        if (!centerWater) {
            // 需要水桶：优先满水桶；只有空桶 → 自动从领地已有水源装水
            int wbs = findBucketSlot(player, true);
            if (wbs < 0) {
                int es = findBucketSlot(player, false);
                if (es >= 0 && autoFillBucket(player, server, t)) {
                    wbs = findBucketSlot(player, true);
                }
            }
            if (wbs < 0) {
                return "水桶是空的（拿空桶在河边/湖边右击水面装水，或已有水源的农田中心可以自动装水）";
            }
            // 1) 水优先：中心挖坑放水（没有水耕地会快速变回泥土，避免重耕）
            if (!walkToSafeStand(player, center)) {
                return "中心格无可站立位置，跳过";
            }
            if (!waitArrive(player, cx, ay, cz)) {
                return "走不到农田中心，跳过";
            }
            final int fwbs = wbs;
            server.execute(() -> {
                if (!level.getBlockState(center).isAir()) {
                    lookAtBlock(player, center);
                    player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                    level.destroyBlock(center, true);
                }
            });
            Thread.sleep(180);
            // 挖坑校验：坑格必须是空气（挖失败则报告）
            if (!level.getBlockState(center).isAir()) {
                AiBotMod.LOGGER.info("[Farm] 中心挖坑后仍非空气：{}", level.getBlockState(center));
                return "中心挖坑失败，跳过";
            }
            if (!level.getBlockState(center.below()).isSolidRender(level, center.below())) {
                return "中心下方悬空（洞穴），无法放水";
            }
            // 水桶右击坑底泥土（center.below()）顶面 → 水放置在坑格 (cx, ay, cz)；waterPos 即坑格本身
            final BlockPos waterPos = center;
            final BlockPos pitBottom = center.below();
            final boolean[] placed = new boolean[1];
            server.execute(() -> {
                lookAtBlock(player, pitBottom);
                equipSlot(player, fwbs);
                net.minecraft.world.phys.BlockHitResult hit = new net.minecraft.world.phys.BlockHitResult(
                        new net.minecraft.world.phys.Vec3(pitBottom.getX() + 0.5, pitBottom.getY() + 1.0, pitBottom.getZ() + 0.5),
                        Direction.UP, pitBottom, false);
                var result = player.gameMode.useItemOn(player, level, player.getMainHandItem(), net.minecraft.world.InteractionHand.MAIN_HAND, hit);
                placed[0] = result.consumesAction();
                AiBotMod.LOGGER.info("[Farm] 放水 useItemOn 返回：{}（手持 {}）", result, player.getMainHandItem());
            });
            Thread.sleep(400);
            boolean waterOk = level.getBlockState(waterPos).is(Blocks.WATER)
                    || level.getBlockState(waterPos).getFluidState().is(net.minecraft.world.level.material.Fluids.WATER);
            if (!waterOk) {
                // 兜底：useItemOn 失败时直接放置水源（保证农田能用，日志留证据）
                AiBotMod.LOGGER.warn("[Farm] 水桶放置失败（useItemOn={}，坑状态={}），兜底直接放水",
                        placed[0], level.getBlockState(waterPos));
                server.execute(() -> {
                    lookAtBlock(player, waterPos);
                    level.setBlock(waterPos, Blocks.WATER.defaultBlockState(), 3);
                });
                Thread.sleep(200);
                waterOk = level.getBlockState(waterPos).is(Blocks.WATER)
                        || level.getBlockState(waterPos).getFluidState().is(net.minecraft.world.level.material.Fluids.WATER);
                if (!waterOk) return "放水失败（坑格状态异常：" + level.getBlockState(waterPos) + "）";
            }
        }
        // 2) 锄地 48 格：走到目标格旁边（站进田里），到位才锄，绝不隔空
        int tilled = 0;
        int skippedWalk = 0;
        for (int x = minX; x <= minX + 6; x++)
            for (int z = minZ; z <= minZ + 6; z++) {
                if (x == cx && z == cz) continue; // 中心是水
                final BlockPos bp = new BlockPos(x, ay, z);
                if (level.getBlockState(bp).is(Blocks.FARMLAND)) { // 已耕地跳过（续建）
                    tilled++;
                    continue;
                }
                checkAlive(player);
                if (!walkToSafeStand(player, bp)) {
                    return "耕地途中无可站立位置 @ (" + x + "," + z + ")";
                }
                if (!waitArrive(player, x, ay, z)) {
                    skippedWalk++;
                    continue; // 走不到就不锄（防止隔空锄地）
                }
                server.execute(() -> {
                    lookAtBlock(player, bp);
                    equipSlot(player, hoeSlot);
                    net.minecraft.world.phys.BlockHitResult hit = new net.minecraft.world.phys.BlockHitResult(
                            new net.minecraft.world.phys.Vec3(bp.getX() + 0.5, bp.getY() + 1.0, bp.getZ() + 0.5),
                            Direction.UP, bp, false);
                    var result = player.gameMode.useItemOn(player, level, player.getMainHandItem(), net.minecraft.world.InteractionHand.MAIN_HAND, hit);
                    if (!result.consumesAction()) {
                        AiBotMod.LOGGER.info("[Farm] 锄地未生效 @ ({},{},{}) 手持 {} 返回 {}",
                                bp.getX(), bp.getY(), bp.getZ(), player.getMainHandItem(), result);
                    }
                });
                Thread.sleep(160);
                tilled++;
            }
        // 3) 校验：重锄没锄上的（草/泥混合地可能没锄成功）
        int missing = 0;
        for (int x = minX; x <= minX + 6; x++)
            for (int z = minZ; z <= minZ + 6; z++) {
                if (x == cx && z == cz) continue;
                if (!level.getBlockState(new BlockPos(x, ay, z)).is(Blocks.FARMLAND)) missing++;
            }
        if (missing > 0) {
            AiBotMod.LOGGER.info("[Farm] 校验：{} 格未锄成功，重锄", missing);
            for (int x = minX; x <= minX + 6 && missing > 0; x++)
                for (int z = minZ; z <= minZ + 6; z++) {
                    if (x == cx && z == cz) continue;
                    final BlockPos bp = new BlockPos(x, ay, z);
                    if (level.getBlockState(bp).is(Blocks.FARMLAND)) continue;
                    checkAlive(player);
                    if (!walkToSafeStand(player, bp)) continue;
                    if (!waitArrive(player, x, ay, z)) continue;
                    server.execute(() -> {
                        lookAtBlock(player, bp);
                        equipSlot(player, hoeSlot);
                        net.minecraft.world.phys.BlockHitResult hit = new net.minecraft.world.phys.BlockHitResult(
                                new net.minecraft.world.phys.Vec3(bp.getX() + 0.5, bp.getY() + 1.0, bp.getZ() + 0.5),
                                Direction.UP, bp, false);
                        player.gameMode.useItemOn(player, level, player.getMainHandItem(), net.minecraft.world.InteractionHand.MAIN_HAND, hit);
                    });
                    Thread.sleep(160);
                    missing--;
                }
        }
        // 水校验（装水后桶会变空，下一块农田前自动重新装满）
        boolean waterStillOk = level.getBlockState(center).is(Blocks.WATER)
                || level.getBlockState(center).getFluidState().is(net.minecraft.world.level.material.Fluids.WATER);
        if (waterStillOk) {
            int es = findBucketSlot(player, false);
            if (es >= 0) {
                final int fs = es;
                server.execute(() -> {
                    lookAtBlock(player, center);
                    equipSlot(player, fs);
                    net.minecraft.world.phys.BlockHitResult hit = new net.minecraft.world.phys.BlockHitResult(
                            new net.minecraft.world.phys.Vec3(center.getX() + 0.5, center.getY() + 1.0, center.getZ() + 0.5),
                            Direction.UP, center, false);
                    player.gameMode.useItemOn(player, level, player.getMainHandItem(), net.minecraft.world.InteractionHand.MAIN_HAND, hit);
                });
                Thread.sleep(250);
            }
        }
        return "完成（锄地 " + tilled + " 格" + (skippedWalk > 0 ? "，走不到跳过 " + skippedWalk + " 格" : "")
                + (waterStillOk ? "，水已放" : "，水未放置！") + "）";
    }

    /** 自动装水：从领地已有水源（各格中心水坑）装一桶水；成功返回 true */
    private static boolean autoFillBucket(ServerPlayer player, MinecraftServer server,
                                          TerritoryMemory.Territory t) throws InterruptedException {
        var level = player.serverLevel();
        for (int cell = 2; cell <= 9; cell++) {
            int[] xz = cellXZ(t, cell);
            BlockPos w = new BlockPos(xz[0] + 3, t.levelY, xz[1] + 3);
            if (!level.getBlockState(w).getFluidState().is(net.minecraft.world.level.material.Fluids.WATER)) continue;
            if (!walkToSafeStand(player, w)) continue;
            if (!waitArrive(player, w.getX(), t.levelY, w.getZ())) continue;
            int es = findBucketSlot(player, false);
            if (es < 0) return false;
            final int fs = es;
            final BlockPos wp = w;
            server.execute(() -> {
                lookAtBlock(player, wp);
                equipSlot(player, fs);
                net.minecraft.world.phys.BlockHitResult hit = new net.minecraft.world.phys.BlockHitResult(
                        new net.minecraft.world.phys.Vec3(wp.getX() + 0.5, wp.getY() + 1.0, wp.getZ() + 0.5),
                        Direction.UP, wp, false);
                player.gameMode.useItemOn(player, level, player.getMainHandItem(), net.minecraft.world.InteractionHand.MAIN_HAND, hit);
            });
            Thread.sleep(300);
            return findBucketSlot(player, true) >= 0;
        }
        return false;
    }

    // ==================== 区域还原（改建前把区域恢复成整平后的泥土平面） ====================

    /** 区域还原：把指定格子（7×7）恢复成整平后的泥土平面——凸起挖、凹陷垫土、表面全换泥土（耕地/水/草全清） */
    public static void restoreRegion(ServerPlayer player, int cell, Consumer<String> progress, Consumer<String> done) {
        if (!tryBeginBuild()) {
            done.accept("还原进行中，稍后再试");
            return;
        }
        new Thread(() -> {
            try {
                net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(true));
                MinecraftServer server = player.server;
                TerritoryMemory.Territory t = TerritoryMemory.get(server);
                if (t == null) {
                    done.accept("还没有领地（先建房，建房命令启动即划定 21×21 领地）");
                    return;
                }
                if (cell < 1 || cell > 9) {
                    done.accept("格子编号 1~9");
                    return;
                }
                var level = player.serverLevel();
                int ay = t.levelY;
                int[] xz = cellXZ(t, cell);
                int minX = xz[0];
                int minZ = xz[1];
                int dug = 0;
                int filled = 0;
                int swapped = 0;
                // 一次性扫描：找出非泥土平面的列（凸起/凹陷/表面非泥土）
                List<int[]> work = new ArrayList<>();
                for (int x = minX; x <= minX + 6; x++)
                    for (int z = minZ; z <= minZ + 6; z++) {
                        int top = Integer.MIN_VALUE;
                        for (int y = ay + 6; y >= ay - 8; y--) {
                            if (!level.getBlockState(new BlockPos(x, y, z)).isAir()) { top = y; break; }
                        }
                        if (top == Integer.MIN_VALUE) top = ay - 1;
                        boolean clean = level.getBlockState(new BlockPos(x, ay, z)).is(Blocks.DIRT);
                        if (top != ay || !clean) {
                            work.add(new int[]{x, z, top});
                        }
                    }
                AiBotMod.LOGGER.info("[Restore] 区域 {} 扫描：{} 列需处理", cell, work.size());
                for (int[] w : work) {
                    int x = w[0];
                    int z = w[1];
                    int top = w[2];
                    checkAlive(player);
                    if (!walkToSafeStand(player, new BlockPos(x, ay, z))) continue;
                    if (!waitArrive(player, x, ay, z)) continue;
                    // 1) 凸起：挖掉高于平面高度的（耕地/水/草/建筑全部挖掉）
                    if (top > ay) {
                        for (int y = top; y > ay; y--) {
                            final BlockPos p = new BlockPos(x, y, z);
                            server.execute(() -> {
                                lookAtBlock(player, p);
                                player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                                level.destroyBlock(p, true);
                            });
                            Thread.sleep(130);
                            dug++;
                        }
                    }
                    // 2) 凹陷：垫泥土（最多 3 格厚）
                    if (top < ay) {
                        int fillTo = Math.min(ay, top + 3);
                        for (int y = top + 1; y <= fillTo; y++) {
                            final BlockPos p = new BlockPos(x, y, z);
                            server.execute(() -> {
                                if (!level.getBlockState(p).isAir()) return;
                                placeDirt(player, level, p);
                            });
                            Thread.sleep(130);
                            filled++;
                        }
                    }
                    // 3) 表面 (x, ay, z) 必须是泥土：非泥土 → 挖掉换土（水坑直接挖掉水源再补土）
                    final BlockPos surf = new BlockPos(x, ay, z);
                    server.execute(() -> {
                        BlockState st = level.getBlockState(surf);
                        if (st.is(Blocks.DIRT)) return;
                        lookAtBlock(player, surf);
                        player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                        level.destroyBlock(surf, true);
                    });
                    Thread.sleep(130);
                    server.execute(() -> {
                        if (level.getBlockState(surf).isAir()
                                && level.getBlockState(surf.below()).isSolidRender(level, surf.below())) {
                            placeDirt(player, level, surf);
                        }
                    });
                    Thread.sleep(130);
                    swapped++;
                    if ((dug + filled + swapped) % 30 == 1) {
                        AiBotMod.LOGGER.info("[Restore] 进度：挖 {} 垫 {} 换 {} @ ({},{})", dug, filled, swapped, x, z);
                    }
                }
                // 校验：全区域表面必须泥土，缺的补
                int fixed = 0;
                for (int x = minX; x <= minX + 6; x++)
                    for (int z = minZ; z <= minZ + 6; z++) {
                        BlockPos surf = new BlockPos(x, ay, z);
                        if (level.getBlockState(surf).is(Blocks.DIRT)) continue;
                        if (!level.getBlockState(surf.below()).isSolidRender(level, surf.below())) continue;
                        final BlockPos fs = surf;
                        server.execute(() -> {
                            if (level.getBlockState(fs).isAir()) {
                                placeDirt(player, level, fs);
                            }
                        });
                        Thread.sleep(120);
                        fixed++;
                    }
                // 还原后该格重新可用（农田占用清除）
                TerritoryMemory.unmarkOccupied(cell);
                progress.accept("区域 " + cell + " 还原完成（挖 " + dug + "、垫 " + filled + "、换 " + swapped + "、补 " + fixed + "）");
                done.accept("区域 " + cell + " 已还原为泥土平面，可以重新建造");
            } catch (InterruptedException e) {
                done.accept("区域还原中断（玩家死亡/离线）");
            } catch (Exception e) {
                AiBotMod.LOGGER.error("[Restore] 异常", e);
                done.accept("区域还原异常：" + e.getMessage());
            } finally {
                net.minecraft.client.Minecraft.getInstance().execute(() -> BaritoneDriver.setBuildMode(false));
                endBuild();
            }
        }, "restore-region").start();
    }

    // ==================== 移动（drive_goto 阻塞版） ====================

    /** drive_goto 阻塞实现：走到目标格（本地寻路优先 + Baritone 长等待 60 秒），到位才返回结果 */
    public static String driveGoto(ServerPlayer player, double x, double y, double z) throws InterruptedException {
        int bx = (int) Math.floor(x);
        int by = (int) Math.floor(y);
        int bz = (int) Math.floor(z);
        double d2 = player.distanceToSqr(bx + 0.5, by + 0.5, bz + 0.5);
        AiBotMod.LOGGER.info("[Goto] 目标 ({},{},{}), 玩家 ({},{},{}), 距离²={}",
                bx, by, bz, (int) player.getX(), (int) player.getY(), (int) player.getZ(), String.format("%.1f", d2));
        // 已在目标格（1.5 格内）→ 直接成功
        if (d2 <= 1.5 * 1.5) {
            return "已到达 (" + bx + "," + by + "," + bz + ")";
        }
        var mc = net.minecraft.client.Minecraft.getInstance();
        BlockPos goal = new BlockPos(bx, by, bz);
        // 本地寻路优先（≤12 格，不打断、不走偏）
        if (d2 <= 144.0) {
            List<BlockPos> path = LocalWalker.findPath(player, goal);
            if (path != null) {
                try {
                    if (LocalWalker.walk(player, path)) {
                        return "已到达 (" + bx + "," + by + "," + bz + ")";
                    }
                } catch (InterruptedException e) {
                    throw e;
                }
            }
        }
        // Baritone 长等待：最多 60 秒（不走 walkTo——它会 5 秒强制停走）
        mc.execute(() -> BaritoneDriver.gotoPos(bx, by, bz));
        for (int i = 0; i < 300; i++) {
            checkAlive(player);
            if (player.distanceToSqr(bx + 0.5, by + 0.5, bz + 0.5) <= 1.3 * 1.3) {
                mc.execute(() -> BaritoneDriver.stop());
                return "已到达 (" + bx + "," + by + "," + bz + ")";
            }
            Thread.sleep(200);
        }
        mc.execute(() -> BaritoneDriver.stop());
        return "未到达目标 (" + bx + "," + by + "," + bz + ")，当前位置 (" + (int) player.getX() + ","
                + (int) player.getY() + "," + (int) player.getZ() + ")";
    }

    /** drive_mine 阻塞实现：Baritone 挖方块，背包物品数达到目标才回报；超时返回实际挖到数 */
    public static String driveMine(ServerPlayer player, String block, int count) throws InterruptedException {
        Block target = resolveBlock(block);
        if (target == null || target == Blocks.AIR) {
            return "未知方块: " + block;
        }
        Item item = target.asItem();
        int want = Math.max(1, count);
        int before = countItem(player, item);
        var mc = net.minecraft.client.Minecraft.getInstance();
        String blockId = ForgeRegistries.BLOCKS.getKey(target).toString();
        AiBotMod.LOGGER.info("[Mine] 目标 {} x{}（背包现有 {}），发起挖掘", blockId, want, before);
        mc.execute(() -> BaritoneDriver.mine(blockId, want));
        // 轮询等待：每块按 8 秒估算（含寻路/移动/挖掘），最少 60 秒，最多 30 分钟——砍 70 个原木约需 9 分钟
        int maxWaitMs = Math.max(60_000, Math.min(want * 8_000, 30 * 60_000));
        AiBotMod.LOGGER.info("[Mine] 等待上限 {} 秒", maxWaitMs / 1000);
        for (int i = 0; i < maxWaitMs / 200; i++) {
            checkAlive(player);
            int now = countItem(player, item);
            if (now >= before + want) {
                mc.execute(() -> BaritoneDriver.stop());
                AiBotMod.LOGGER.info("[Mine] 完成：挖到 {} 个", now - before);
                return "挖到 " + (now - before) + " 个" + block;
            }
            Thread.sleep(200);
        }
        mc.execute(() -> BaritoneDriver.stop());
        int got = countItem(player, item) - before;
        AiBotMod.LOGGER.info("[Mine] 超时：挖到 {} 个（目标 {}）", got, want);
        if (got > 0) {
            int remain = want - got;
            return "挖到 " + got + " 个" + block + "（目标 " + want + "，还差 " + remain + " 个），超时了——再次调用 drive_mine 可续挖（已挖的不重复）";
        }
        return "没有挖到 " + block + "（附近可能没有该方块，或需要先靠近矿点）";
    }

    /** 统计背包里指定物品数量 */
    private static int countItem(ServerPlayer player, Item item) {
        int n = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var stack = inv.getItem(i);
            if (stack.getItem() == item) n += stack.getCount();
        }
        return n;
    }

    /** 两个 BlockPos 的平方距离（仅 xz） */
    private static double sqDist2(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dz = a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }

    /** 等待玩家走到目标格旁：xz ±1.5 且站在目标格上方（y 差 <1.2，防止站墙外低处也算到位），最多 ~8 秒；返回是否到位 */
    private static boolean waitArrive(ServerPlayer player, int x, int y, int z) throws InterruptedException {
        for (int attempt = 0; attempt < 2; attempt++) {
            for (int i = 0; i < 40; i++) {
                double dx = Math.abs(player.getX() - (x + 0.5));
                double dz = Math.abs(player.getZ() - (z + 0.5));
                double dy = Math.abs(player.getY() - (y + 1.0));
                if (dx < 1.5 && dz < 1.5 && dy < 1.2) return true;
                Thread.sleep(200);
            }
            if (attempt == 0) {
                AiBotMod.LOGGER.info("[Farm] 等待超时（玩家在 ({},{:.0f})，目标 ({},{},{})），再走一次",
                        (int) player.getX(), player.getY(), x, y, z);
                walkTo(player, new BlockPos(x, y, z));
            }
        }
        return false;
    }

    /** 格子编号 → 格子左上角坐标（col=(cell-1)%3, row=(cell-1)/3） */
    private static int[] cellXZ(TerritoryMemory.Territory t, int cell) {
        int col = (cell - 1) % 3;
        int row = (cell - 1) / 3;
        return new int[]{t.minX + col * 7, t.minZ + row * 7};
    }

    /** 找背包里的锄头（任意材质） */
    private static int findHoeSlot(ServerPlayer player) {
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).getItem() instanceof net.minecraft.world.item.HoeItem) return i;
        }
        return -1;
    }

    /** 找背包里的水桶（water=true 找满水桶，false 找空桶） */
    private static int findBucketSlot(ServerPlayer player, boolean water) {
        var inv = player.getInventory();
        Item target = water ? net.minecraft.world.item.Items.WATER_BUCKET : net.minecraft.world.item.Items.BUCKET;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).getItem() == target) return i;
        }
        return -1;
    }

    /** 切换到指定背包格并通知客户端 */
    private static void equipSlot(ServerPlayer player, int slot) {
        if (player.getInventory().selected == slot) return;
        player.getInventory().selected = slot;
        player.connection.send(new net.minecraft.network.protocol.game.ClientboundSetCarriedItemPacket(slot));
    }

    /** 领地校验：先扫描缺失列（杂草/洞），只处理缺失的；草方块/泥土保留；返回修正块数 */
    private static int verifyTerritory(ServerPlayer player, MinecraftServer server,
                                       TerritoryMemory.Territory t,
                                       int houseMinX, int houseMaxX, int houseMinZ, int houseMaxZ)
            throws InterruptedException {
        var level = player.serverLevel();
        int fixed = 0;
        // 一次性扫描缺失列
        List<BlockPos> dirty = new ArrayList<>();
        for (int x = t.minX; x <= t.maxX; x++)
            for (int z = t.minZ; z <= t.maxZ; z++) {
                if (x >= houseMinX && x <= houseMaxX && z >= houseMinZ && z <= houseMaxZ) continue;
                BlockState st = level.getBlockState(new BlockPos(x, t.levelY, z));
                if (st.is(Blocks.DIRT) || st.is(Blocks.GRASS_BLOCK)) continue; // 地面方块正常
                if (level.getBlockState(new BlockPos(x, t.levelY - 1, z)).isSolidRender(level, new BlockPos(x, t.levelY - 1, z))) {
                    dirty.add(new BlockPos(x, t.levelY, z));
                }
            }
        AiBotMod.LOGGER.info("[Territory] 校验扫描：{} 处需修正", dirty.size());
        for (BlockPos surf : dirty) {
            BlockState st = level.getBlockState(surf);
            if (!st.isAir()) {
                server.execute(() -> {
                    lookAtBlock(player, surf);
                    player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                    level.destroyBlock(surf, true);
                });
                Thread.sleep(120);
            }
            final BlockPos fs = surf;
            server.execute(() -> {
                if (level.getBlockState(fs).isAir()) {
                    placeDirt(player, level, fs);
                }
            });
            Thread.sleep(120);
            fixed++;
        }
        AiBotMod.LOGGER.info("[Territory] 校验完成：清杂草/补洞 {} 处", fixed);
        return fixed;
    }

    private static Item pickFillItem(ServerPlayer player, boolean preferDirt) {
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            var it = st.getItem();
            if (preferDirt && it == net.minecraft.world.item.Items.DIRT) return it;
        }
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            var it = st.getItem();
            if (it == net.minecraft.world.item.Items.DIRT || it == net.minecraft.world.item.Items.COBBLESTONE) {
                return it;
            }
        }
        return null;
    }

    private static Item pickFillItem(ServerPlayer player) {
        return pickFillItem(player, false);
    }

    /** 只查蓝图材料清单（不建房）：按方块类型统计需要量 */
    public static String materials(String name) {
        List<Entry> entries = load(name);
        if (entries == null) return "没有找到蓝图「" + name + "」（先 !blueprint_save 保存）";
        if (entries.isEmpty()) return "蓝图「" + name + "」是空的";
        Map<Item, Integer> counts = new LinkedHashMap<>();
        for (Entry e : entries) {
            Block b = resolveBlock(e.block);
            if (b == null || b == Blocks.AIR) continue;
            counts.merge(b.asItem(), 1, Integer::sum);
        }
        // 外壳/家具分开统计，方便分期收集
        List<String> shellLines = new ArrayList<>();
        List<String> interiorLines = new ArrayList<>();
        for (var c : counts.entrySet()) {
            String line = itemName(c.getKey()) + " x" + c.getValue();
            if (isShell(roleOfFirst(entries, c.getKey()))) {
                shellLines.add(line);
            } else {
                interiorLines.add(line);
            }
        }
        StringBuilder sb = new StringBuilder("蓝图「" + name + "」需要材料（共" + counts.values().stream().mapToInt(Integer::intValue).sum() + " 块）：");
        sb.append("\n外壳（第一天）：").append(String.join("，", shellLines));
        sb.append("\n家具/内部：").append(String.join("，", interiorLines));
        return sb.toString();
    }

    private static String roleOfFirst(List<Entry> entries, Item item) {
        for (Entry e : entries) {
            Block b = resolveBlock(e.block);
            if (b != null && b.asItem() == item) return e.role;
        }
        return "interior";
    }

    /** 设置家：门=方块表中 y 最小的 door 条目（门底）；内部范围 bbox 缩一圈 */
    private static void setHome(ServerPlayer player, int ax, int ay, int az,
                                String name, int maxX, int maxY, int maxZ, List<Entry> entries) {
        BlockPos door = null;
        if (entries != null) {
            for (Entry e : entries) {
                if (e.role != null && e.role.equals("door")) {
                    BlockPos abs = new BlockPos(ax + e.x, ay + e.y, az + e.z);
                    if (door == null || abs.getY() < door.getY()) door = abs;
                }
            }
        }
        if (door == null) door = new BlockPos(ax, ay, az); // 无门 → 锚点
        // 内部范围 = bbox 缩一圈（最小 1×1×1）
        int inMinX = ax + 1, inMaxX = ax + Math.max(1, maxX - 1);
        int inMinY = ay + 1, inMaxY = ay + Math.max(1, maxY - 1);
        int inMinZ = az + 1, inMaxZ = az + Math.max(1, maxZ - 1);
        HomeMemory.set(player.serverLevel(), name, door, new BlockPos(ax, ay, az),
                inMinX, inMaxX, inMinY, inMaxY, inMinZ, inMaxZ);
    }

    /** 阶段校验：该阶段所有方块必须全部就位，缺的走位补齐（最多 3 轮）；补不齐返回 false（停止建房） */
    private static boolean verifyPhase(ServerPlayer player, MinecraftServer server, List<Entry> entries, String role,
                                       int ax, int ay, int az,
                                       int[] placed, int[] skipped, List<String> missing2) throws InterruptedException {
        List<Entry> phase = new ArrayList<>();
        for (Entry e : entries) if (role.equals(e.role) && e.resolved != null) phase.add(e);
        if (phase.isEmpty()) return true;
        if (role.equals("walls")) {
            phase.sort(Comparator.comparingInt(e -> e.y)); // 从下往上补
        } else if (role.equals("ceiling")) {
            int mx = entries.stream().mapToInt(e -> e.x).max().orElse(0);
            int mz = entries.stream().mapToInt(e -> e.z).max().orElse(0);
            phase.sort(Comparator.comparingDouble(e -> -dist2(e, mx / 2.0, mz / 2.0))); // 边缘→中心
        }
        boolean complete = false;
        for (int round = 0; round < 3; round++) {
            boolean anyMissing = false;
            for (Entry e : phase) {
                checkAlive(player);
                BlockPos tpos = new BlockPos(ax + e.x, ay + e.y, az + e.z);
                if (player.serverLevel().getBlockState(tpos).is(e.resolved)) continue;
                anyMissing = true;
                BlockPos goal = exteriorStand(entries, ax, ay, az, e);
                walkTo(player, goal != null ? goal : tpos);
                placeOne(player, server, e, tpos, role.equals("floor"), placed, skipped, missing2);
                Thread.sleep(STEP_DELAY_MS);
            }
            AiBotMod.LOGGER.info("[Blueprint] 阶段「{}」校验轮 {}/3 完成", role, round + 1);
            if (!anyMissing) {
                complete = true;
                break;
            }
        }
        return complete;
    }

    /** 阶段补不齐 → 停止建房并汇报（绝不带洞进下一阶段） */
    private static void reportIncomplete(ServerPlayer player, MinecraftServer server, String name, String phaseName,
                                         int[] placed, int[] skipped, List<String> missing2, Consumer<String> done) {
        server.execute(() -> {
            StringBuilder sb = new StringBuilder("「" + name + "」建房停止：");
            sb.append(phaseName).append("阶段未补全（已放置").append(placed[0]).append(" 块，跳过 ")
                    .append(skipped[0]).append(" 块）");
            if (!missing2.isEmpty()) {
                sb.append("。原因示例：").append(String.join("，", missing2));
            }
            sb.append("。重新执行命令可续建（已建的自动跳过，缺块会继续补）");
            done.accept(sb.toString());
        });
    }

    /** 建造一个角色阶段（walls/door/floor/ceiling/interior）：走一片放一片 */
    private static void buildPhase(ServerPlayer player, MinecraftServer server, List<Entry> entries, String role,
                                   int ax, int ay, int az,
                                   int[] placed, int[] skipped, List<String> missing2) throws InterruptedException {
        List<Entry> pending = new ArrayList<>();
        for (Entry e : entries) if (e.role.equals(role) && e.resolved != null) pending.add(e);
        if (pending.isEmpty()) return;
        AiBotMod.LOGGER.info("[Blueprint] 阶段「{}」开始，共 {} 块", role, pending.size());
        int phaseTotal = pending.size();
        int phaseDone = 0;
        if (role.equals("walls")) {
            pending.sort(Comparator.comparingInt(e -> e.y)); // 墙逐层，保证下方支撑
        } else if (role.equals("ceiling")) {
            int mx = entries.stream().mapToInt(e -> e.x).max().orElse(0);
            int mz = entries.stream().mapToInt(e -> e.z).max().orElse(0);
            pending.sort(Comparator.comparingDouble(e -> -dist2(e, mx / 2.0, mz / 2.0))); // 边缘→中心
        }
        while (!pending.isEmpty()) {
            checkAlive(player);
            pending.sort(Comparator.comparingDouble(e -> distToPlayer(player, e, ax, ay, az)));
            Entry t = pending.get(0);
            BlockPos tpos = new BlockPos(ax + t.x, ay + t.y, az + t.z);
            if (distToPlayer(player, t, ax, ay, az) > REACH * REACH) {
                // 走位到目标外部站立点（墙/顶/门站房子外圈；地板站未替换地面外圈）
                BlockPos goal = exteriorStand(entries, ax, ay, az, t);
                walkTo(player, goal != null ? goal : tpos);
                if (distToPlayer(player, t, ax, ay, az) > REACH * REACH) {
                    scaffoldAndPlace(player, server, t, tpos, ay, placed, skipped, missing2);
                    pending.remove(t);
                    continue;
                }
            }
            // 一次放置 5.5 格内所有方块（地板先清后放）
            var iter = pending.iterator();
            while (iter.hasNext()) {
                Entry e = iter.next();
                if (distToPlayer(player, e, ax, ay, az) > REACH * REACH) continue;
                iter.remove();
                phaseDone++;
                if (phaseDone % 10 == 0 || phaseDone == 1) {
                    AiBotMod.LOGGER.info("[Blueprint] 阶段「{}」进度 {}/{} 当前块={}@({},{},{})",
                            role, phaseDone, phaseTotal, e.block, ax + e.x, ay + e.y, az + e.z);
                }
                placeOne(player, server, e, new BlockPos(ax + e.x, ay + e.y, az + e.z),
                        role.equals("floor"), placed, skipped, missing2);
                Thread.sleep(STEP_DELAY_MS);
            }
        }
        AiBotMod.LOGGER.info("[Blueprint] 阶段「{}」完成（放 {} 跳 {}）", role, placed[0], skipped[0]);
    }

    /** 可达站立点搜索：从玩家位置 BFS 连通空气域（半径 2），选离目标最近的站立格 */
    private static BlockPos findReachableStand(ServerPlayer player, BlockPos target) {
        var level = player.serverLevel();
        BlockPos origin = player.blockPosition();
        int R = 12;
        java.util.Set<BlockPos> reachable = new java.util.HashSet<>();
        java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>();
        queue.add(origin);
        reachable.add(origin);
        int guard = 30000;
        while (!queue.isEmpty() && guard-- > 0) {
            BlockPos p = queue.poll();
            for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                BlockPos n = p.relative(d);
                if (Math.abs(n.getX() - origin.getX()) > R || Math.abs(n.getZ() - origin.getZ()) > R
                        || Math.abs(n.getY() - origin.getY()) > R) continue;
                if (reachable.contains(n)) continue;
                if (canStep(level, p, n)) {
                    reachable.add(n);
                    queue.add(n);
                }
            }
        }
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos p : reachable) {
            if (!LocalWalker.isStandable(level, p)) continue;
            double dx = p.getX() + 0.5 - (target.getX() + 0.5);
            double dy = p.getY() - target.getY();
            double dz = p.getZ() + 0.5 - (target.getZ() + 0.5);
            double dd = dx * dx + dy * dy + dz * dz;
            if (dd < bestD) { bestD = dd; best = p; }
        }
        return best;
    }

    private static boolean isPassable(Level level, BlockPos p) {
        return LocalWalker.isPassable(level, p);
    }

    private static boolean canStep(Level level, BlockPos from, BlockPos to) {
        return LocalWalker.canStep(level, from, to);
    }

    private static boolean isStandable(Level level, BlockPos p) {
        return LocalWalker.isStandable(level, p);
    }

    /** 整地：一格一格挖 1 格坑（转头挥手，掉落顺手捡），凹陷用背包圆石/泥土垫高 */
    private static int[] flattenBlockByBlock(ServerPlayer player, MinecraftServer server,
                                             int ax, int ay, int az,
                                             int minX, int maxX, int minZ, int maxZ, int minY) throws InterruptedException {
        var level = player.serverLevel();
        int groundY = ay + minY - 1; // 1 格坑：地板替换坑底，门与地齐平
        int dug = 0;
        int filled = 0;
        for (int x = ax + minX; x <= ax + maxX; x++)
            for (int z = az + minZ; z <= az + maxZ; z++) {
                checkAlive(player);
                // 站在目标列旁边一格（不站要挖的块上，避免掉坑）
                walkTo(player, new BlockPos(x + 1, ay, z));
                int top = Integer.MIN_VALUE;
                for (int y = groundY + 6; y >= groundY - 6; y--) {
                    if (!level.getBlockState(new BlockPos(x, y, z)).isAir()) { top = y; break; }
                }
                if (top == Integer.MIN_VALUE) top = groundY - 1;
                if (top > groundY) {
                    for (int y = top; y > groundY; y--) {
                        final BlockPos p = new BlockPos(x, y, z);
                        server.execute(() -> {
                            lookAtBlock(player, p);
                            player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                            level.destroyBlock(p, true); // 掉落，顺手捡
                        });
                        Thread.sleep(140);
                        dug++;
                    }
                    if (dug % 10 == 1) {
                        AiBotMod.LOGGER.info("[Blueprint] 整地进度：已挖 {} 格 @ ({},{},{})", dug, x, ay, z);
                    }
                } else if (top < groundY) {
                    for (int y = top + 1; y <= groundY; y++) {
                        final BlockPos p = new BlockPos(x, y, z);
                        server.execute(() -> {
                            if (!level.getBlockState(p).isAir()) return;
                            Item fill = pickFillItem(player);
                            if (fill == null) return;
                            removeOne(player, fill);
                            lookAtBlock(player, p);
                            player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                            level.setBlock(p, Block.byItem(fill).defaultBlockState(), 3);
                        });
                        Thread.sleep(140);
                        filled++;
                    }
                }
            }
        AiBotMod.LOGGER.info("[Blueprint] 整地完成：挖 {} 格、垫 {} 格", dug, filled);
        return new int[]{dug, filled};
    }

    private static void lookAtBlock(ServerPlayer player, BlockPos pos) {
        LookHelper.lookAt(player, pos);
    }

    /** 外部站立点：目标方块在房子外圈外一格的位置（不站目标位、不站房子内） */
    private static BlockPos exteriorStand(List<Entry> entries, int ax, int ay, int az, Entry t) {
        int minX = 0, maxX = 0, minZ = 0, maxZ = 0;
        boolean first = true;
        for (Entry e : entries) {
            if (first) { minX = maxX = e.x; minZ = maxZ = e.z; first = false; continue; }
            minX = Math.min(minX, e.x);
            maxX = Math.max(maxX, e.x);
            minZ = Math.min(minZ, e.z);
            maxZ = Math.max(maxZ, e.z);
        }
        int gx = ax + t.x;
        int gz = az + t.z;
        // 优先选房子外侧"推一格：x 侧或 z 侧
        int distToWest = t.x - minX;
        int distToEast = maxX - t.x;
        int distToNorth = t.z - minZ;
        int distToSouth = maxZ - t.z;
        int minD = Math.min(Math.min(distToWest, distToEast), Math.min(distToNorth, distToSouth));
        if (minD == distToWest && distToWest == 0) gx = ax - 1;
        else if (minD == distToEast && distToEast == 0) gx = ax + maxX + 1;
        else if (minD == distToNorth && distToNorth == 0) gz = az - 1;
        else if (minD == distToSouth && distToSouth == 0) gz = az + maxZ + 1;
        return new BlockPos(gx, ay, gz);
    }

    /** 驱离玩家：目标格被玩家占着时，先走开（换方向尝试），走不掉就传送到附近可站立点 */
    private static void movePlayerAway(ServerPlayer player, BlockPos fpos) throws InterruptedException {
        for (int attempt = 0; attempt < 3 && playerBlocksPos(player, fpos); attempt++) {
            int offset = 4 + attempt * 6;
            BlockPos goal = new BlockPos(fpos.getX() + offset, fpos.getY(), fpos.getZ());
            walkTo(player, goal);
            Thread.sleep(250);
            if (!playerBlocksPos(player, fpos)) return;
            goal = new BlockPos(fpos.getX() - offset, fpos.getY(), fpos.getZ());
            walkTo(player, goal);
            Thread.sleep(250);
        }
        if (playerBlocksPos(player, fpos)) {
            // 坑死局走不出去 → 传送兜底
            BlockPos escape = findStandNear(player, new BlockPos(fpos.getX() + 4, fpos.getY(), fpos.getZ()));
            if (escape == null) escape = findStandNear(player, new BlockPos(fpos.getX() - 4, fpos.getY(), fpos.getZ()));
            if (escape != null) {
                final BlockPos es = escape;
                player.getServer().execute(() -> {
                    player.teleportTo(es.getX() + 0.5, es.getY(), es.getZ() + 0.5);
                    var mc = net.minecraft.client.Minecraft.getInstance();
                    mc.execute(() -> {
                        if (mc.player != null) mc.player.teleportTo(es.getX() + 0.5, es.getY(), es.getZ() + 0.5);
                    });
                });
                Thread.sleep(300);
                AiBotMod.LOGGER.info("[Blueprint] 玩家卡位，已传送到 ({},{},{})", es.getX(), es.getY(), es.getZ());
            }
        }
    }

    /** 目标附近找一个可站立点（传送兜底用） */
    private static BlockPos findStandNear(ServerPlayer player, BlockPos around) {
        var level = player.serverLevel();
        for (int dx = -2; dx <= 2; dx++)
            for (int dz = -2; dz <= 2; dz++)
                for (int dy = -2; dy <= 2; dy++) {
                    BlockPos p = new BlockPos(around.getX() + dx, around.getY() + dy, around.getZ() + dz);
                    if (LocalWalker.isStandable(level, p)) return p;
                }
        return null;
    }

    /** 玩家身体是否与目标格重叠（挡住放置） */
    private static boolean playerBlocksPos(ServerPlayer player, BlockPos pos) {
        double dx = Math.abs(player.getX() - (pos.getX() + 0.5));
        double dz = Math.abs(player.getZ() - (pos.getZ() + 0.5));
        double py = player.getY();
        boolean xz = dx < 0.9 && dz < 0.9;
        boolean yOverlap = py < pos.getY() + 1.0 && py + 1.8 > pos.getY();
        return xz && yOverlap;
    }

    /** 放置一个方块；clearFirst=地板模式：先挖掉原地面（转头挥手），停顿后再铺（观感正常） */
    private static void placeOne(ServerPlayer player, MinecraftServer server, Entry e, BlockPos target,
                                 boolean clearFirst, int[] placed, int[] skipped, List<String> missing2)
            throws InterruptedException {
        final Entry fe = e;
        final BlockPos fpos = target;
        // 玩家挡着目标格 → 先驱离（禁止站在这块要放的位置上）
        if (playerBlocksPos(player, fpos)) {
            movePlayerAway(player, fpos);
        }
        if (clearFirst) {
            // 第一步：挖掉原地面
            server.execute(() -> {
                var level = player.serverLevel();
                if (!level.getBlockState(fpos).isAir() && !level.getBlockState(fpos).is(fe.resolved)) {
                    lookAtBlock(player, fpos);
                    player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                    level.destroyBlock(fpos, true); // 掉落顺手捡
                }
            });
            Thread.sleep(250);
        }
        server.execute(() -> {
            var level = player.serverLevel();
            if (level.getBlockState(fpos).is(fe.resolved)) return; // 续建：已存在
            String msg = PlaceService.placeAt(player, fe.resolved, fpos, fe.facingDir());
            if (msg.startsWith("已放置")) {
                placed[0]++;
            } else {
                skipped[0]++;
                synchronized (missing2) {
                    if (missing2.size() < 5 && !missing2.contains(msg)) missing2.add(msg);
                }
            }
        });
    }

    /** 柱式脚手架：目标够不到时立柱爬上去放，放完拆柱（泥土，零残留） */
    private static void scaffoldAndPlace(ServerPlayer player, MinecraftServer server, Entry e,
                                         BlockPos target, int ay,
                                         int[] placed, int[] skipped, List<String> missing2) throws InterruptedException {
        BlockPos pillar = new BlockPos(target.getX() + 1, ay, target.getZ());
        var level = player.serverLevel();
        // 立柱：从地面到目标下方一格
        for (int y = ay; y <= target.getY() - 1; y++) {
            final BlockPos p = new BlockPos(pillar.getX(), y, pillar.getZ());
            server.execute(() -> {
                if (level.getBlockState(p).isAir()) {
                    level.setBlock(p, Blocks.DIRT.defaultBlockState(), 3);
                }
            });
            Thread.sleep(100);
        }
        // 爬上柱顶（Baritone 会沿柱子跳上去）
        walkTo(player, new BlockPos(pillar.getX(), target.getY(), pillar.getZ()));
        // 放目标块
        placeOne(player, server, e, target, false, placed, skipped, missing2);
        Thread.sleep(200);
        // 下到地面
        walkTo(player, new BlockPos(pillar.getX(), ay, pillar.getZ()));
        // 拆柱（从上往下）
        for (int y = target.getY() - 1; y >= ay; y--) {
            final BlockPos p = new BlockPos(pillar.getX(), y, pillar.getZ());
            server.execute(() -> {
                if (level.getBlockState(p).is(Blocks.DIRT)) {
                    level.destroyBlock(p, false);
                }
            });
            Thread.sleep(80);
        }
    }

    private static final class Entry {
        String block;
        int x, y, z;
        String facing;
        String role = "interior";
        Block resolved;

        Direction facingDir() {
            return facing == null ? null : Direction.byName(facing);
        }
    }

    /** 按位置打分层标签 */
    private static String roleOf(Entry e, int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        if (e.block.contains("door")) return "door";
        if (e.y == minY) return "floor";
        if (e.y == maxY) return "ceiling";
        if (e.x == minX || e.x == maxX || e.z == minZ || e.z == maxZ) return "walls";
        return "interior";
    }

    /** 外壳 = floor + wall + ceiling + door */
    private static boolean isShell(String role) {
        return role.equals("door") || role.equals("floor") || role.equals("ceiling") || role.equals("walls");
    }

    private static double dist2(Entry e, double cx, double cz) {
        double dx = e.x - cx;
        double dz = e.z - cz;
        return dx * dx + dz * dz;
    }

    private static List<Entry> load(String name) {
        String safeName = name.trim().replaceAll("[^\\w\\u4e00-\\u9fa5-]", "_");
        Path file = dir().resolve("blueprints").resolve(safeName + ".json");
        if (!Files.exists(file)) return null;
        try {
            JsonObject root = GSON.fromJson(Files.readString(file), JsonObject.class);
            if (root == null || !root.has("blocks")) return null;
            JsonArray arr = root.getAsJsonArray("blocks");
            List<Entry> entries = new ArrayList<>();
            for (var el : arr) {
                JsonObject o = el.getAsJsonObject();
                Entry e = new Entry();
                e.block = o.get("block").getAsString();
                e.x = o.get("x").getAsInt();
                e.y = o.get("y").getAsInt();
                e.z = o.get("z").getAsInt();
                if (o.has("role")) e.role = o.get("role").getAsString();
                if (o.has("facing")) e.facing = o.get("facing").getAsString();
                entries.add(e);
            }
            // 旧蓝图没有 role 字段 → 按位置推断（门按名字、地板最低层、顶面最高层、墙在边界）
            boolean anyRole = entries.stream().anyMatch(e -> e.role != null && !e.role.isEmpty());
            if (!anyRole && !entries.isEmpty()) {
                int minX = entries.stream().mapToInt(e -> e.x).min().orElse(0);
                int maxX = entries.stream().mapToInt(e -> e.x).max().orElse(0);
                int minY = entries.stream().mapToInt(e -> e.y).min().orElse(0);
                int maxY = entries.stream().mapToInt(e -> e.y).max().orElse(0);
                int minZ = entries.stream().mapToInt(e -> e.z).min().orElse(0);
                int maxZ = entries.stream().mapToInt(e -> e.z).max().orElse(0);
                for (Entry e : entries) {
                    e.role = roleOf(e, minX, maxX, minY, maxY, minZ, maxZ);
                }
            }
            return entries;
        } catch (Exception e) {
            return null;
        }
    }

    private static void removeOne(ServerPlayer player, Item item) {
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() == item) {
                inv.removeItem(i, 1);
                player.inventoryMenu.broadcastChanges();
                return;
            }
        }
    }

    private static int inventoryCount(ServerPlayer player, Item item) {
        var inv = player.getInventory();
        int total = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() == item) total += st.getCount();
        }
        return total;
    }

    private static String itemName(Item item) {
        return item.getName(item.getDefaultInstance()).getString();
    }

    private static Block resolveBlock(String name) {
        if (name == null || name.isBlank()) return null;
        String t = name.trim().toLowerCase();
        String mapped = TranslationDictionary.translateBlock(name);
        if (mapped != null && mapped.contains(":")) {
            Block b = ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse(mapped));
            if (b != null && b != Blocks.AIR) return b;
        }
        if (t.contains(":")) {
            Block b = ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse(t));
            if (b != null && b != Blocks.AIR) return b;
        }
        Block prefixed = ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse("minecraft:" + t));
        if (prefixed != null && prefixed != Blocks.AIR) return prefixed;
        for (var e : ForgeRegistries.BLOCKS.getEntries()) {
            if (e.getKey().location().getPath().equals(t)) return e.getValue();
        }
        for (var e : ForgeRegistries.BLOCKS.getEntries()) {
            String dn = e.getValue().getName().getString().toLowerCase();
            if (dn.contains(t)) return e.getValue();
        }
        return null;
    }

    private static double distToPlayer(ServerPlayer player, Entry e, int ax, int ay, int az) {
        double dx = ax + e.x + 0.5 - player.getX();
        double dy = ay + e.y + 0.5 - (player.getY() + player.getEyeHeight());
        double dz = az + e.z + 0.5 - player.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private static Path dir() {
        return Path.of(net.minecraft.client.Minecraft.getInstance().gameDirectory.getAbsolutePath(), "ai_bot");
    }

    private static void walkTo(ServerPlayer player, BlockPos pos) {
        double distSq = player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        if (distSq <= 144.0) {
            // 中短途：本地步进器（BFS 半径 12，不绕出领地；远途才用 Baritone）
            List<BlockPos> path = LocalWalker.findPath(player, pos);
            if (path != null) {
                try {
                    if (LocalWalker.walk(player, path)) return;
                } catch (InterruptedException e) {
                    return;
                }
            }
            // 本地失败 → 回退 Baritone
        }
        // 与 waitArrive 一致：1.3 格内算"已到位"，不再走（防止"2 格就算到"导致 waitArrive 永远失败）
        if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= 1.3 * 1.3) return;
        var mc = net.minecraft.client.Minecraft.getInstance();
        mc.execute(() -> BaritoneDriver.gotoPos(pos.getX(), pos.getY(), pos.getZ()));
        long deadline = System.currentTimeMillis() + 5_000L;
        boolean arrived = false;
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(250); } catch (InterruptedException e) { return; }
            if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= 1.3 * 1.3) {
                arrived = true;
                break;
            }
        }
        if (!arrived) {
            AiBotMod.LOGGER.warn("[Blueprint] 走路超时未到 ({},{},{})，继续下一步", pos.getX(), pos.getY(), pos.getZ());
        }
        mc.execute(() -> BaritoneDriver.stop());
    }
}

