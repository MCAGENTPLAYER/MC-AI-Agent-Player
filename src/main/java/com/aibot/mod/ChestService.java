package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 箱子存取服务：把物品存进/取出最近的箱子或木桶。
 * 全部走服务端权威点击（menu.clicked），打开箱子界面可见过程。
 * 取货默认全部；指定数量时：左键拿起整叠 → 右键逐格放 1 个 → 余量放回。
 * 必须在服务端线程调用。
 */
public final class ChestService {
    private static final int FIND_RADIUS = 16;
    private static final double OPEN_DISTANCE_SQ = 8.0 * 8.0;
    // 步间延迟用固定毫秒而非 tick：单机整合服务器跟着客户端帧率走，tick 数在低帧率下会被拉长
    private static final int STEP_DELAY_MS = 200;

    private ChestService() {}

    /** 存：背包指定物品 → 最近箱子/木桶。count<=0 = 全部 */
    public static void store(ServerPlayer player, String itemId, int count, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        Item item = resolveItem(itemId);
        if (item == null) { done.accept("未知物品: " + itemId + "（先用 lookup_item 查 ID）"); return; }

        int invTotal = inventoryCount(player, item);
        if (invTotal <= 0) { done.accept("背包里没有 " + itemName(item)); return; }

        ContainerCtx ctx = openContainer(player, done);
        if (ctx == null) return;

        int targetCount = count > 0 ? Math.min(count, invTotal) : invTotal;
        MoveState state = new MoveState();
        List<Runnable> steps = buildMoveSteps(player, ctx, item, targetCount, false, state);
        runSteps(player.getServer(), steps, () -> {
            if (state.moved <= 0) return "没有可存入的 " + itemName(item) + "（箱子可能已满）";
            return "已存入 " + itemName(item) + " " + state.moved + " 个"
                    + (state.moved < targetCount ? "（箱子空间不足，剩 " + (targetCount - state.moved) + " 个没存）" : "");
        }, msg -> {
            closeMenus(player);
            done.accept(msg);
        });
    }

    /** 取：最近箱子/木桶的指定物品 → 背包。count<=0 = 全部 */
    public static void take(ServerPlayer player, String itemId, int count, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        Item item = resolveItem(itemId);
        if (item == null) { done.accept("未知物品: " + itemId + "（先用 lookup_item 查 ID）"); return; }

        ContainerCtx ctx = openContainer(player, done);
        if (ctx == null) return;

        int chestTotal = countItemsInSlots(ctx, ctx.chestSlots, item);
        if (chestTotal <= 0) { done.accept("箱子里没有 " + itemName(item)); return; }

        int targetCount = count > 0 ? Math.min(count, chestTotal) : chestTotal;
        MoveState state = new MoveState();
        List<Runnable> steps = buildMoveSteps(player, ctx, item, targetCount, true, state);
        runSteps(player.getServer(), steps, () -> {
            if (state.moved <= 0) return "箱子里的 " + itemName(item) + " 没能取出（背包可能满了）";
            return "已取出 " + itemName(item) + " " + state.moved + " 个"
                    + (state.moved < targetCount ? "（背包空间不足，剩 " + (targetCount - state.moved) + " 个没取）" : "");
        }, msg -> {
            closeMenus(player);
            done.accept(msg);
        });
    }

    /** 完成后自动退出箱子界面 */
    private static void closeMenus(ServerPlayer player) {
        try {
            if (player.containerMenu != player.inventoryMenu) {
                player.closeContainer();
            }
        } catch (Throwable ignored) {}
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            mc.execute(() -> {
                if (mc.screen != null) mc.setScreen(null);
            });
        } catch (Throwable ignored) {}
    }

    // ==== 内部 ====

    private static final class ContainerCtx {
        AbstractContainerMenu menu;
        List<Integer> chestSlots = new ArrayList<>();
        List<Integer> invSlots = new ArrayList<>();
    }

    private static final class MoveState {
        int moved;
    }

    /** 找最近箱子/木桶并打开（已打开则复用），失败返回 null 并 done 报错 */
    private static ContainerCtx openContainer(ServerPlayer player, Consumer<String> done) {
        if (player.containerMenu instanceof ChestMenu) {
            return identifySlots(player, player.containerMenu);
        }
        BlockPos pos = findNearestContainer(player);
        if (pos == null) {
            done.accept("附近 " + FIND_RADIUS + " 格内没有箱子或木桶");
            return null;
        }
        double dist = player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        if (dist > OPEN_DISTANCE_SQ) {
            done.accept("最近的箱子在 " + (int) Math.sqrt(dist) + " 格外，先走过去（8格内）再存取");
            return null;
        }
        var provider = player.serverLevel().getBlockState(pos).getMenuProvider(player.serverLevel(), pos);
        if (provider == null) {
            done.accept("该方块无法打开");
            return null;
        }
        player.openMenu(provider);
        return identifySlots(player, player.containerMenu);
    }

    /** 识别槽位：背包格 container==玩家背包；其余为箱体格（单/双箱、木桶通用） */
    private static ContainerCtx identifySlots(ServerPlayer player, AbstractContainerMenu menu) {
        ContainerCtx ctx = new ContainerCtx();
        ctx.menu = menu;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            if (s.container == player.getInventory()) {
                ctx.invSlots.add(i);
            } else {
                ctx.chestSlots.add(i);
            }
        }
        return ctx;
    }

    private static BlockPos findNearestContainer(ServerPlayer player) {
        BlockPos origin = player.blockPosition();
        var level = player.serverLevel();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -FIND_RADIUS; dx <= FIND_RADIUS; dx++)
            for (int dy = -FIND_RADIUS; dy <= FIND_RADIUS; dy++)
                for (int dz = -FIND_RADIUS; dz <= FIND_RADIUS; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    var state = level.getBlockState(pos);
                    if (state.is(Blocks.CHEST) || state.is(Blocks.BARREL)) {
                        double d = origin.distSqr(pos);
                        if (d < bestDist) { bestDist = d; best = pos; }
                    }
                }
        return best;
    }

    /** 构造搬移步骤：source→target。count>0 时右键逐格放，否则整叠放 */
    private static List<Runnable> buildMoveSteps(ServerPlayer player, ContainerCtx ctx, Item item,
                                                 int targetCount, boolean take, MoveState state) {
        List<Runnable> steps = new ArrayList<>();
        List<Integer> sources = take ? ctx.chestSlots : ctx.invSlots;
        List<Integer> targets = take ? ctx.invSlots : ctx.chestSlots;
        for (int si = 0; si < sources.size(); si++) {
            final int src = sources.get(si);
            final List<Integer> ftargets = targets;
            final MoveState fstate = state;
            steps.add(() -> {
                ItemStack st = ctx.menu.slots.get(src).getItem();
                if (st.isEmpty() || st.getItem() != item) return;
                click(player, ctx.menu, src, 0, ClickType.PICKUP);        // 拿起整叠
                int carried = ctx.menu.getCarried().getCount();
                if (carried <= 0) return;
                int remaining = targetCount > 0 ? Math.min(carried, targetCount - fstate.moved) : carried;

                // ① 先填已有的同物品未满格（填到64）
                for (int s : ftargets) {
                    if (remaining <= 0) break;
                    ItemStack cur = ctx.menu.slots.get(s).getItem();
                    if (cur.isEmpty() || !ItemStack.isSameItemSameTags(cur, st)) continue;
                    int free = 64 - cur.getCount();
                    if (free <= 0) continue;
                    int n = Math.min(free, remaining);
                    if (targetCount > 0) {
                        for (int i = 0; i < n; i++) {
                            click(player, ctx.menu, s, 1, ClickType.PICKUP); // 右键逐格放
                        }
                        fstate.moved += n;
                        remaining -= n;
                    } else {
                        click(player, ctx.menu, s, 0, ClickType.PICKUP);     // 整叠放（自动合并，超量留手上）
                        int movedNow = carried - ctx.menu.getCarried().getCount();
                        fstate.moved += movedNow;
                        remaining -= movedNow;
                    }
                }

                // ② 还有剩余 → 放空格
                if (remaining > 0) {
                    for (int s : ftargets) {
                        if (!ctx.menu.slots.get(s).getItem().isEmpty()) continue;
                        if (targetCount > 0) {
                            int n = Math.min(remaining, 64);
                            for (int i = 0; i < n; i++) {
                                click(player, ctx.menu, s, 1, ClickType.PICKUP);
                            }
                            fstate.moved += n;
                        } else {
                            click(player, ctx.menu, s, 0, ClickType.PICKUP);
                            fstate.moved += carried - ctx.menu.getCarried().getCount();
                        }
                        break;
                    }
                }

                // ③ 余量放回源格
                if (ctx.menu.getCarried().getCount() > 0) {
                    click(player, ctx.menu, src, 0, ClickType.PICKUP);
                }
            });
        }
        return steps;
    }

    private static int countItemsInSlots(ContainerCtx ctx, List<Integer> slots, Item item) {
        int total = 0;
        for (int s : slots) {
            ItemStack st = ctx.menu.slots.get(s).getItem();
            if (!st.isEmpty() && st.getItem() == item) total += st.getCount();
        }
        return total;
    }

    private static void click(ServerPlayer player, AbstractContainerMenu menu, int slotId, int button, ClickType type) {
        menu.clicked(slotId, button, type, player);
    }

    private static void runSteps(MinecraftServer server, List<Runnable> steps,
                                 java.util.function.Supplier<String> msgProvider, Consumer<String> done) {
        Thread th = new Thread(() -> {
            try {
                for (Runnable step : steps) {
                    Thread.sleep(STEP_DELAY_MS);
                    server.execute(step);
                }
                Thread.sleep(STEP_DELAY_MS);
                server.execute(() -> done.accept(msgProvider.get()));
            } catch (InterruptedException ignored) {}
        });
        th.setDaemon(true);
        th.start();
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

    /** 解析物品名：中英词典（中文名）→ 注册ID → minecraft:前缀 → 英文path → 显示名包含匹配 */
    private static Item resolveItem(String name) {
        if (name == null || name.isBlank()) return null;
        String t = name.trim().toLowerCase();
        // 1) 中英词典：写中文（如 圆石/石镐）自动映射为 ID
        String mapped = TranslationDictionary.translateItem(name);
        if (mapped != null && mapped.contains(":")) {
            Item dict = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(mapped));
            if (dict != null && dict != Items.AIR) return dict;
        }
        // 2) 注册ID（含 minecraft: 前缀）
        if (t.contains(":")) {
            Item it = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(t));
            if (it != null && it != Items.AIR) return it;
        }
        Item prefixed = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse("minecraft:" + t));
        if (prefixed != null && prefixed != Items.AIR) return prefixed;
        // 3) 英文 path 精确匹配
        for (var e : ForgeRegistries.ITEMS.getEntries()) {
            if (e.getKey().location().getPath().equals(t)) return e.getValue();
        }
        // 4) 显示名包含匹配（兜底）
        for (var e : ForgeRegistries.ITEMS.getEntries()) {
            String dn = e.getValue().getName(e.getValue().getDefaultInstance()).getString().toLowerCase();
            if (dn.contains(t)) return e.getValue();
        }
        return null;
    }
}
