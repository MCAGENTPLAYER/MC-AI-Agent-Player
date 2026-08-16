package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.Chicken;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.AxeItem;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * 猎杀服务：扫描指定动物 → 自动装备武器 → 走近 → 转头+攻击循环（服务端权威 attack）
 * → 击杀收集掉落。只打被动动物，不误伤玩家/怪物。
 */
public final class HuntService {
    private static final int SCAN_RADIUS = 16;
    private static final double ATTACK_DIST_SQ = 3.5 * 3.5;
    private static final int ATTACK_INTERVAL_MS = 350;

    private HuntService() {}

    public static void hunt(ServerPlayer player, String target, int count, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        Class<? extends Animal> filter = resolveTarget(target);

        final MinecraftServer server = player.getServer();
        final int[] kills = new int[1];
        final int[] wanted = new int[1];
        final List<String> dropNames = new ArrayList<>();

        Thread th = new Thread(() -> {
            try {
                int limit = count > 0 ? count : Integer.MAX_VALUE;
                while (kills[0] < limit) {
                    if (player.getHealth() < 6.0F) {
                        done.accept("血量过低（" + (int) player.getHealth() + "），停止猎杀，先吃点东西");
                        return;
                    }
                    // 扫最近的目标动物
                    Animal targetAnimal = findNearest(player, filter);
                    if (targetAnimal == null) break;
                    // 走近
                    walkTo(player, targetAnimal.blockPosition());
                    // 装备武器
                    server.execute(() -> equipWeapon(player));
                    // 攻击循环
                    int timeoutTicks = 0;
                    while (targetAnimal.isAlive() && kills[0] < limit) {
                        if (player.getHealth() < 6.0F) break;
                        if (player.distanceToSqr(targetAnimal) > ATTACK_DIST_SQ) {
                            walkTo(player, targetAnimal.blockPosition());
                        }
                        final Animal tgt = targetAnimal;
                        server.execute(() -> {
                            lookAt(player, tgt.blockPosition());
                            player.swing(InteractionHand.MAIN_HAND);
                            player.attack(tgt);
                        });
                        Thread.sleep(ATTACK_INTERVAL_MS);
                        if (++timeoutTicks > 200) break; // 追 70 秒打不死 → 换目标
                    }
                    if (!targetAnimal.isAlive()) {
                        kills[0]++;
                    }
                }
                // 收集掉落
                if (kills[0] > 0) {
                    collectDrops(player);
                }
                final int killCount = kills[0];
                server.execute(() -> {
                    if (killCount == 0) {
                        done.accept("附近 " + SCAN_RADIUS + " 格内没有可猎杀的动物（"
                                + (target == null || target.isBlank() ? "任意动物" : target) + "）");
                        return;
                    }
                    done.accept("猎杀完成：击杀 " + killCount + " 只，掉落物已拾取");
                });
            } catch (InterruptedException ignored) {}
        });
        th.setDaemon(true);
        th.start();
    }

    /** 扫描最近的目标动物 */
    private static Animal findNearest(ServerPlayer player, Class<? extends Animal> filter) {
        var level = player.serverLevel();
        List<Animal> animals = level.getEntitiesOfClass(Animal.class,
                new net.minecraft.world.phys.AABB(player.blockPosition()).inflate(SCAN_RADIUS));
        Animal best = null;
        double bestD = Double.MAX_VALUE;
        for (Animal a : animals) {
            if (!a.isAlive()) continue;
            if (filter != null && !filter.isInstance(a)) continue;
            double d = player.distanceToSqr(a);
            if (d < bestD) { bestD = d; best = a; }
        }
        return best;
    }

    /** 自动装备背包里最好的武器（剑 > 斧 > 空手） */
    private static void equipWeapon(ServerPlayer player) {
        var inv = player.getInventory();
        int swordSlot = -1;
        int axeSlot = -1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (st.getItem() instanceof SwordItem && swordSlot < 0) swordSlot = i;
            else if (st.getItem() instanceof AxeItem && axeSlot < 0) axeSlot = i;
        }
        int slot = swordSlot >= 0 ? swordSlot : axeSlot;
        if (slot < 0) return;
        int selected = inv.selected;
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

    /** 玩家视角转向目标（客户端直接设置） */
    private static void lookAt(ServerPlayer player, BlockPos pos) {
        LookHelper.lookAt(player, pos);
    }

    private static void walkTo(ServerPlayer player, BlockPos pos) {
        if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= 3.0 * 3.0) return;
        var mc = net.minecraft.client.Minecraft.getInstance();
        mc.execute(() -> BaritoneDriver.gotoPos(pos.getX(), pos.getY(), pos.getZ()));
        long deadline = System.currentTimeMillis() + 20_000L;
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(300); } catch (InterruptedException e) { return; }
            if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= 3.0 * 3.0) break;
        }
        mc.execute(() -> BaritoneDriver.stop());
    }

    /** 收集附近掉落物 */
    private static void collectDrops(ServerPlayer player) throws InterruptedException {
        var level = player.serverLevel();
        for (int pass = 0; pass < 2; pass++) {
            List<net.minecraft.world.entity.item.ItemEntity> items = new ArrayList<>(
                    level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
                            new net.minecraft.world.phys.AABB(player.blockPosition()).inflate(12.0)));
            if (items.isEmpty()) break;
            items.sort(Comparator.comparingDouble(it -> player.distanceToSqr(it.getX(), it.getY(), it.getZ())));
            for (net.minecraft.world.entity.item.ItemEntity it : items) {
                if (!it.isAlive()) continue;
                walkTo(player, it.blockPosition());
                Thread.sleep(300);
            }
        }
    }

    /** 解析目标：中文/英文 → 动物类 */
    private static Class<? extends Animal> resolveTarget(String target) {
        if (target == null || target.isBlank()) return null;
        String t = target.trim().toLowerCase();
        if (t.contains("羊") || t.contains("sheep")) return Sheep.class;
        if (t.contains("牛") || t.contains("cow")) return Cow.class;
        if (t.contains("猪") || t.contains("pig")) return Pig.class;
        if (t.contains("鸡") || t.contains("chicken")) return Chicken.class;
        return null;
    }
}
