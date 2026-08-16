package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 农业服务：用连通域算法识别相连农田（BFS 洪水填充），按田块规划收获/种植。
 * 收获 = 走到田里 → 收掉 5.5 格内所有成熟作物（模拟右键，右键收获mod 自动收+补种+掉落）→ 走下一片。
 * 支持作物：小麦 / 胡萝卜 / 马铃薯 / 甜菜根。
 */
public final class FarmService {
    private static final int SCAN_RADIUS = 16;
    private static final int WALK_THRESHOLD_SQ = 4 * 4;
    private static final double REACH_SQ = 5.5 * 5.5;

    private FarmService() {}

    /** 一块相连农田 */
    private static final class FarmField {
        final Set<BlockPos> farmlands = new HashSet<>();
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        final List<BlockPos> mature = new ArrayList<>();
        final List<BlockPos> emptyFarm = new ArrayList<>();

        int area() { return farmlands.size(); }
        int width() { return maxX - minX + 1; }
        int depth() { return maxZ - minZ + 1; }
    }

    public static void farm(ServerPlayer player, String mode, String seed, String crop, int count, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        String m = mode == null || mode.isBlank() ? "all" : mode.trim().toLowerCase();
        boolean doHarvest = m.equals("harvest") || m.equals("all");
        boolean doPlant = m.equals("plant") || m.equals("all");

        Block filterCrop = resolveCrop(crop);
        Item seedItem = seed != null && !seed.isBlank() ? resolveItem(seed) : autoSeed(player);

        List<FarmField> fields = scanFields(player, filterCrop);
        if (fields.isEmpty()) {
            done.accept("附近 " + SCAN_RADIUS + " 格内没有农田（走近再试）");
            return;
        }
        if (doPlant && seedItem == null) {
            done.accept("背包里没有种子（小麦种子/胡萝卜/马铃薯/甜菜种子）");
            return;
        }

        final MinecraftServer server = player.getServer();
        final int[] harvested = new int[1];
        final int[] planted = new int[1];

        Thread th = new Thread(() -> {
            try {
                if (doHarvest) {
                    // 按成熟作物数量排序田块，优先收最熟的田
                    List<FarmField> harvestFields = new ArrayList<>(fields);
                    harvestFields.sort(Comparator.comparingInt((FarmField f) -> f.mature.size()).reversed());
                    for (FarmField field : harvestFields) {
                        if (field.mature.isEmpty()) continue;
                        if (count > 0 && harvested[0] >= count) break;
                        harvestField(player, server, field, filterCrop, count, harvested);
                        Thread.sleep(300);
                    }
                    // 收完：自动识别周围掉落物并过去拾取
                    if (harvested[0] > 0) {
                        collectDrops(player);
                    }
                }
                if (doPlant) {
                    final Item fseed = seedItem;
                    List<FarmField> plantFields = new ArrayList<>(fields);
                    plantFields.sort(Comparator.comparingInt(FarmField::area).reversed());
                    for (FarmField field : plantFields) {
                        if (field.emptyFarm.isEmpty()) continue;
                        if (count > 0 && planted[0] >= count) break;
                        plantField(player, server, field, fseed, count, planted);
                        Thread.sleep(300);
                    }
                }
                final int h = harvested[0], p = planted[0];
                final List<String> fieldInfo = new ArrayList<>();
                for (FarmField f : fields) {
                    fieldInfo.add(f.width() + "x" + f.depth() + "（" + f.area() + "格）");
                }
                server.execute(() -> {
                    if (h + p == 0) {
                        done.accept("识别到 " + fields.size() + " 块相连农田（" + String.join("、", fieldInfo)
                                + "），但本块没有成熟作物/可种耕地");
                        return;
                    }
                    StringBuilder sb = new StringBuilder("识别到 " + fields.size() + " 块相连农田（"
                            + String.join("、", fieldInfo) + "）");
                    if (h > 0) sb.append("；右键收获 ").append(h).append(" 株成熟作物（mod 自动补种+掉落，掉落物已拾取）");
                    if (p > 0) sb.append("；种下 ").append(p).append(" 株");
                    done.accept(sb.toString());
                });
            } catch (InterruptedException ignored) {}
        });
        th.setDaemon(true);
        th.start();
    }

    /** 收割一块田：走到最近未收的成熟作物 → 收掉5.5格内所有成熟（限本田块） */
    private static void harvestField(ServerPlayer player, MinecraftServer server, FarmField field,
                                     Block filterCrop, int count, int[] harvested) throws InterruptedException {
        var level = player.serverLevel();
        List<BlockPos> pending = new ArrayList<>(field.mature);
        while (!pending.isEmpty()) {
            if (count > 0 && harvested[0] >= count) return;
            pending.sort(Comparator.comparingDouble(
                    pos -> player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)));
            BlockPos target = pending.get(0);
            if (player.distanceToSqr(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5) > REACH_SQ) {
                walkTo(player, target);
            }
            var iter = pending.iterator();
            while (iter.hasNext()) {
                BlockPos c = iter.next();
                if (player.distanceToSqr(c.getX() + 0.5, c.getY() + 0.5, c.getZ() + 0.5) > REACH_SQ) continue;
                iter.remove();
                final BlockPos fc = c;
                // 先转头+挥手（直播观感），再右键
                server.execute(() -> {
                    BlockState st = level.getBlockState(fc);
                    if (!isFarmCrop(st.getBlock())) return;
                    lookAt(player, fc);
                    player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                });
                Thread.sleep(120);
                server.execute(() -> {
                    harvested[0]++;
                    var bhr = new net.minecraft.world.phys.BlockHitResult(
                            new net.minecraft.world.phys.Vec3(fc.getX() + 0.5, fc.getY() + 0.5, fc.getZ() + 0.5),
                            Direction.UP, fc, false);
                    player.gameMode.useItemOn(player, level, player.getMainHandItem(),
                            net.minecraft.world.InteractionHand.MAIN_HAND, bhr);
                });
                Thread.sleep(200);
            }
        }
    }

    /** 种一块田的空闲耕地 */
    private static void plantField(ServerPlayer player, MinecraftServer server, FarmField field,
                                   Item seedItem, int count, int[] planted) throws InterruptedException {
        var level = player.serverLevel();
        List<BlockPos> pending = new ArrayList<>(field.emptyFarm);
        while (!pending.isEmpty()) {
            if (count > 0 && planted[0] >= count) return;
            pending.sort(Comparator.comparingDouble(
                    pos -> player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)));
            BlockPos target = pending.get(0);
            if (player.distanceToSqr(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5) > REACH_SQ) {
                walkTo(player, target);
            }
            var iter = pending.iterator();
            while (iter.hasNext()) {
                BlockPos c = iter.next();
                if (player.distanceToSqr(c.getX() + 0.5, c.getY() + 0.5, c.getZ() + 0.5) > REACH_SQ) continue;
                iter.remove();
                final BlockPos fc = c;
                server.execute(() -> {
                    // 重新检查：位置必须还是空的（all模式下mod补种后这里就不空了，不能覆盖）
                    if (!level.isEmptyBlock(fc)) return;
                    if (hasItem(player, seedItem)) {
                        removeOne(player, seedItem);
                        level.setBlock(fc, cropForSeed(seedItem).defaultBlockState(), 3);
                        planted[0]++;
                    }
                });
                Thread.sleep(200);
            }
        }
    }

    /** 连通域扫描：BFS 洪水填充找相连农田，并收集各田块的成熟作物/空闲耕地 */
    private static List<FarmField> scanFields(ServerPlayer player, Block filterCrop) {
        var level = player.serverLevel();
        BlockPos origin = player.blockPosition();
        Set<BlockPos> farmland = new HashSet<>();
        for (int dx = -SCAN_RADIUS; dx <= SCAN_RADIUS; dx++)
            for (int dy = -SCAN_RADIUS; dy <= SCAN_RADIUS; dy++)
                for (int dz = -SCAN_RADIUS; dz <= SCAN_RADIUS; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    BlockState st = level.getBlockState(pos);
                    if (st.is(Blocks.FARMLAND)) farmland.add(pos.immutable());
                }
        if (farmland.isEmpty()) return List.of();

        List<FarmField> fields = new ArrayList<>();
        Set<BlockPos> visited = new HashSet<>();
        for (BlockPos start : farmland) {
            if (!visited.add(start)) continue;
            FarmField field = new FarmField();
            Deque<BlockPos> queue = new ArrayDeque<>();
            queue.add(start);
            while (!queue.isEmpty()) {
                BlockPos p = queue.poll();
                field.farmlands.add(p);
                field.minX = Math.min(field.minX, p.getX());
                field.maxX = Math.max(field.maxX, p.getX());
                field.minZ = Math.min(field.minZ, p.getZ());
                field.maxZ = Math.max(field.maxZ, p.getZ());
                // 田块内的作物/空地
                BlockPos above = p.above();
                BlockState st = level.getBlockState(above);
                Block b = st.getBlock();
                if (isFarmCrop(b) && (filterCrop == null || b == filterCrop)) {
                    if (b instanceof CropBlock c && c.isMaxAge(st)) field.mature.add(above.immutable());
                } else if (level.isEmptyBlock(above)) {
                    field.emptyFarm.add(above.immutable());
                }
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    BlockPos n = p.relative(d);
                    if (farmland.contains(n) && visited.add(n)) queue.add(n);
                }
            }
            fields.add(field);
        }
        return fields;
    }

    /** 收集周围掉落物：扫描 ItemEntity，走到拾取范围内自动拾取（多轮重扫，覆盖拾取延迟） */
    private static void collectDrops(ServerPlayer player) throws InterruptedException {
        var level = player.serverLevel();
        for (int pass = 0; pass < 3; pass++) {
            List<net.minecraft.world.entity.item.ItemEntity> items = new ArrayList<>(
                    level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
                            new net.minecraft.world.phys.AABB(player.blockPosition()).inflate(16.0)));
            if (items.isEmpty()) break;
            items.sort(Comparator.comparingDouble(it -> player.distanceToSqr(it.getX(), it.getY(), it.getZ())));
            int picked = 0;
            for (net.minecraft.world.entity.item.ItemEntity it : items) {
                if (!it.isAlive()) continue;
                walkTo(player, it.blockPosition(), 2.0); // 走到拾取范围内（拾取半径约1.5格）
                Thread.sleep(400);
                if (!it.isAlive()) picked++;
            }
            if (picked == 0) break; // 这一轮一个都没捡到 → 剩下的有延迟或捡不了，放弃
        }
    }

    /** 让玩家视角转向目标方块（客户端直接设置，直播可见） */
    private static void lookAt(ServerPlayer player, BlockPos pos) {
        LookHelper.lookAt(player, pos);
    }

    /** 走到目标附近（Baritone）；threshold 为允许的停止距离（格） */
    private static void walkTo(ServerPlayer player, BlockPos pos, double threshold) {
        double sq = threshold * threshold;
        if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= sq) return;
        var mc = net.minecraft.client.Minecraft.getInstance();
        mc.execute(() -> BaritoneDriver.gotoPos(pos.getX(), pos.getY(), pos.getZ()));
        long deadline = System.currentTimeMillis() + 25_000L;
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(400); } catch (InterruptedException e) { return; }
            if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= sq) break;
        }
        mc.execute(() -> BaritoneDriver.stop());
    }

    private static void walkTo(ServerPlayer player, BlockPos pos) {
        walkTo(player, pos, 4.0);
    }

    private static boolean isFarmCrop(Block b) {
        return b == Blocks.WHEAT || b == Blocks.CARROTS || b == Blocks.POTATOES || b == Blocks.BEETROOTS;
    }

    private static Block cropForSeed(Item seed) {
        if (seed == Items.WHEAT_SEEDS) return Blocks.WHEAT;
        if (seed == Items.CARROT) return Blocks.CARROTS;
        if (seed == Items.POTATO) return Blocks.POTATOES;
        if (seed == Items.BEETROOT_SEEDS) return Blocks.BEETROOTS;
        return null;
    }

    private static Item autoSeed(ServerPlayer player) {
        Item[] candidates = {Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO, Items.BEETROOT_SEEDS};
        for (Item it : candidates) {
            if (hasItem(player, it)) return it;
        }
        return null;
    }

    private static boolean hasItem(ServerPlayer player, Item item) {
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() == item) return true;
        }
        return false;
    }

    private static void removeOne(ServerPlayer player, Item item) {
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() == item) {
                inv.removeItem(i, 1);
                player.inventoryMenu.broadcastChanges();
                return;
            }
        }
    }

    /** 解析作物：中文/英文名 → 作物方块 */
    private static Block resolveCrop(String name) {
        if (name == null || name.isBlank()) return null;
        String t = name.trim().toLowerCase();
        if (t.contains("胡萝卜") || t.equals("carrots") || t.equals("carrot")) return Blocks.CARROTS;
        if (t.contains("马铃薯") || t.contains("土豆") || t.equals("potatoes") || t.equals("potato")) return Blocks.POTATOES;
        if (t.contains("甜菜") || t.equals("beetroots") || t.equals("beetroot")) return Blocks.BEETROOTS;
        if (t.contains("小麦") || t.contains("麦") || t.equals("wheat")) return Blocks.WHEAT;
        return null;
    }

    /** 解析物品名（种子）：中英词典 → 注册ID → 英文path */
    private static Item resolveItem(String name) {
        if (name == null || name.isBlank()) return null;
        String t = name.trim().toLowerCase();
        String mapped = TranslationDictionary.translateItem(name);
        if (mapped != null && mapped.contains(":")) {
            Item dict = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(mapped));
            if (dict != null && dict != Items.AIR) return dict;
        }
        if (t.contains(":")) {
            Item it = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(t));
            if (it != null && it != Items.AIR) return it;
        }
        Item prefixed = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse("minecraft:" + t));
        if (prefixed != null && prefixed != Items.AIR) return prefixed;
        for (var e : ForgeRegistries.ITEMS.getEntries()) {
            if (e.getKey().location().getPath().equals(t)) return e.getValue();
        }
        return null;
    }
}
