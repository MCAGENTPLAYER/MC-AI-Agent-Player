package com.aibot.mod;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * 进食服务：自动从背包找最好的食物（按饱食度）→ 手持 → 服务端使用（真实进食动画）
 * → 等 2 秒验证饥饿恢复 → 循环吃到 饥饿≥15 或 没食物。
 */
public final class EatService {
    private static final int EAT_WAIT_MS = 2200;

    private EatService() {}

    public static void eat(ServerPlayer player, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }

        final MinecraftServer server = player.getServer();
        final int[] eaten = new int[1];
        final int[] before = new int[1];
        final List<String> foods = new ArrayList<>();

        Thread th = new Thread(() -> {
            try {
                before[0] = player.getFoodData().getFoodLevel();
                while (player.getFoodData().getFoodLevel() < 15) {
                    // 找最好的食物（饱食度降序）
                    ItemStack best = findBestFood(player);
                    if (best.isEmpty()) break;
                    final ItemStack stack = best.copy();
                    final FoodProperties props = stack.getItem().getFoodProperties();
                    if (props == null) break;
                    String foodName = stack.getItem().getName(stack).getString();
                    // 手持
                    server.execute(() -> equipFood(player, stack));
                    Thread.sleep(150);
                    // 服务端使用（进食）
                    server.execute(() -> {
                        var level = player.serverLevel();
                        player.gameMode.useItem(player, level, player.getMainHandItem(), InteractionHand.MAIN_HAND);
                    });
                    // 等进食完成
                    Thread.sleep(EAT_WAIT_MS);
                    eaten[0]++;
                    synchronized (foods) {
                        if (foods.size() < 5 && !foods.contains(foodName)) foods.add(foodName);
                    }
                }
                final int beforeLevel = before[0];
                final int eatenCount = eaten[0];
                server.execute(() -> {
                    int after = player.getFoodData().getFoodLevel();
                    if (eatenCount == 0) {
                        done.accept("没有可吃的食物（去 farm 收菜 / hunt 打猎弄点吃的）");
                        return;
                    }
                    done.accept("进食完成：吃了 " + String.join("、", foods)
                            + "，饥饿 " + beforeLevel + "→" + after);
                });
            } catch (InterruptedException ignored) {}
        });
        th.setDaemon(true);
        th.start();
    }

    /** 找背包里饱食度最高的食物 */
    private static ItemStack findBestFood(ServerPlayer player) {
        var inv = player.getInventory();
        ItemStack best = ItemStack.EMPTY;
        int bestNutrition = -1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            Item it = st.getItem();
            if (!it.isEdible()) continue;
            FoodProperties props = it.getFoodProperties();
            if (props == null) continue;
            if (props.getNutrition() > bestNutrition) {
                bestNutrition = props.getNutrition();
                best = st;
            }
        }
        return best;
    }

    /** 食物移到主手（服务端改背包+广播，客户端改选中槽） */
    private static void equipFood(ServerPlayer player, ItemStack stack) {
        var inv = player.getInventory();
        int selected = inv.selected;
        if (inv.getItem(selected).getItem() == stack.getItem()) return;
        int slot = -1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).getItem() == stack.getItem()) { slot = i; break; }
        }
        if (slot < 0) return;
        if (slot < 9) {
            inv.selected = slot;
        } else {
            int empty = -1;
            for (int i = 0; i < 9; i++) {
                if (inv.getItem(i).isEmpty()) { empty = i; break; }
            }
            if (empty >= 0) {
                inv.setItem(empty, inv.getItem(slot));
                inv.setItem(slot, ItemStack.EMPTY);
                inv.selected = empty;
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
    }
}
