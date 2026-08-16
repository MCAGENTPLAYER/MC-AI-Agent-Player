package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.function.Consumer;

/**
 * 放置方块服务：AI 给绝对坐标 → 检查背包 → 手持 → 走位 → 找支撑面 → 转头挥手 → 右键放置 → 验证。
 * 目标位置由 AI 决定，脚本只做物理执行。服务端权威操作。
 */
public final class PlaceService {
    private static final double WALK_DIST = 4.0;

    private PlaceService() {}

    public static void place(ServerPlayer player, String blockName, int x, int y, int z, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        Block block = resolveBlock(blockName);
        if (block == null || block == Blocks.AIR) {
            done.accept("未知方块: " + blockName + "（先用 lookup_item 查 ID）");
            return;
        }
        Item item = block.asItem();
        if (item == null || item == Items.AIR) {
            done.accept("方块 " + blockName + " 没有对应物品，无法手持放置");
            return;
        }
        if (!hasItem(player, item)) {
            done.accept("背包里没有 " + blockName + "（需要先获取该方块）");
            return;
        }

        final MinecraftServer server = player.getServer();
        final BlockPos target = new BlockPos(x, y, z);
        final Item fitem = item;
        final Block fblock = block;

        Thread th = new Thread(() -> {
            try {
                walkTo(player, target);
                // 观感：转头 + 挥手
                server.execute(() -> {
                    lookAt(player, target, null);
                    player.swing(InteractionHand.MAIN_HAND);
                });
                Thread.sleep(150);
                // 支撑检查 + 占用检查 + 手持 + 放置 + 验证（全部在服务端线程，无跨线程问题）
                server.execute(() -> {
                    BlockHitResult support = findSupport(player, target);
                    if (support == null) {
                        done.accept("目标位置 (" + x + "," + y + "," + z + ") 悬空，周围没有可支撑的面");
                        return;
                    }
                    var level = player.serverLevel();
                    if (!level.getBlockState(target).canBeReplaced()) {
                        done.accept("目标位置 (" + x + "," + y + "," + z + ") 被占用，无法放置");
                        return;
                    }
                    if (!equipBlock(player, fitem)) {
                        done.accept("背包里没有 " + blockName);
                        return;
                    }
                    player.gameMode.useItemOn(player, level, player.getMainHandItem(), InteractionHand.MAIN_HAND, support);
                    if (level.getBlockState(target).is(fblock)) {
                        // 可交互方块 → 自动记录坐标
                        BlockMemory.record(fblock, target, level.dimension().location().toString());
                        done.accept("已放置 " + fblock.getName().getString() + " 到 (" + x + "," + y + "," + z + ")");
                    } else {
                        done.accept("放置失败：目标位置被流体/实体阻挡或条件不允许");
                    }
                });
            } catch (InterruptedException ignored) {}
        });
        th.setDaemon(true);
        th.start();
    }

    /**
     * 核心放置（必须在服务端线程调用）：支撑+占用检查 → 手持 → 转头（可指定朝向）→ 挥手 → 右键 → 验证 → 记坐标。
     * 返回结果消息（以"已放置"开头 = 成功）。
     */
    public static String placeAt(ServerPlayer player, Block block, BlockPos target, Direction facingOverride) {
        var level = player.serverLevel();
        BlockHitResult support = findSupport(player, target);
        if (support == null) {
            return "目标位置 (" + target.getX() + "," + target.getY() + "," + target.getZ() + ") 悬空，周围没有可支撑的面";
        }
        if (!level.getBlockState(target).canBeReplaced()) {
            return "目标位置 (" + target.getX() + "," + target.getY() + "," + target.getZ() + ") 被占用，无法放置";
        }
        if (!equipBlock(player, block.asItem())) {
            return "背包里没有 " + block.getName().getString();
        }
        lookAt(player, target, facingOverride);
        player.swing(InteractionHand.MAIN_HAND);
        player.gameMode.useItemOn(player, level, player.getMainHandItem(), InteractionHand.MAIN_HAND, support);
        if (level.getBlockState(target).is(block)) {
            BlockMemory.record(block, target, level.dimension().location().toString());
            return "已放置 " + block.getName().getString() + " 到 (" + target.getX() + "," + target.getY() + "," + target.getZ() + ")";
        }
        return "放置失败：目标位置被流体/实体阻挡或条件不允许";
    }

    /** 找支撑面：优先目标下方的实心方块（放地上），其次朝向玩家的侧面，最后上方 */
    private static BlockHitResult findSupport(ServerPlayer player, BlockPos target) {
        var level = player.serverLevel();
        Direction best = null;
        if (level.getBlockState(target.below()).isSolidRender(level, target.below())) {
            best = Direction.DOWN;
        } else {
            Direction facing = null;
            double bestDot = Double.NEGATIVE_INFINITY;
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos n = target.relative(d);
                if (!level.getBlockState(n).isSolidRender(level, n)) continue;
                double dx = target.getX() + 0.5 - player.getX();
                double dz = target.getZ() + 0.5 - player.getZ();
                double dot = d.getStepX() * dx + d.getStepZ() * dz;
                if (dot > bestDot) { bestDot = dot; facing = d; }
            }
            best = facing;
            if (best == null && level.getBlockState(target.above()).isSolidRender(level, target.above())) {
                best = Direction.UP;
            }
        }
        if (best == null) return null;
        return new BlockHitResult(
                new Vec3(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5),
                best.getOpposite(), target, false);
    }

    /** 把方块移到主手（服务端改背包+广播；客户端直接改选中槽） */
    private static boolean equipBlock(ServerPlayer player, Item item) {
        var inv = player.getInventory();
        int selected = inv.selected;
        if (inv.getItem(selected).getItem() == item) return true;
        int slot = -1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).getItem() == item) { slot = i; break; }
        }
        if (slot < 0) return false;
        if (slot < 9) {
            inv.selected = slot;
        } else {
            int emptyHotbar = -1;
            for (int i = 0; i < 9; i++) {
                if (inv.getItem(i).isEmpty()) { emptyHotbar = i; break; }
            }
            if (emptyHotbar >= 0) {
                inv.setItem(emptyHotbar, inv.getItem(slot));
                inv.setItem(slot, ItemStack.EMPTY);
                inv.selected = emptyHotbar;
            } else {
                ItemStack cur = inv.getItem(selected);
                inv.setItem(selected, inv.getItem(slot));
                inv.setItem(slot, cur);
                inv.selected = selected;
            }
        }
        player.inventoryMenu.broadcastChanges();
        var mc = net.minecraft.client.Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) mc.player.getInventory().selected = inv.selected;
        });
        return true;
    }

    private static void walkTo(ServerPlayer player, BlockPos pos) {
        if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= WALK_DIST * WALK_DIST) return;
        var mc = net.minecraft.client.Minecraft.getInstance();
        mc.execute(() -> BaritoneDriver.gotoPos(pos.getX(), pos.getY(), pos.getZ()));
        long deadline = System.currentTimeMillis() + 25_000L;
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(400); } catch (InterruptedException e) { return; }
            if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= WALK_DIST * WALK_DIST) break;
        }
        mc.execute(() -> BaritoneDriver.stop());
    }

    /** 玩家视角转向目标（客户端直接设置，直播可见）；facing 指定时按该方向平视（门等朝向方块用） */
    private static void lookAt(ServerPlayer player, BlockPos pos, Direction facing) {
        LookHelper.lookAt(player, pos, facing);
    }

    private static boolean hasItem(ServerPlayer player, Item item) {
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() == item) return true;
        }
        return false;
    }

    /** 解析方块：中英词典 → 注册ID → minecraft:前缀 → 英文path → 显示名包含 */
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
}
