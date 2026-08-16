package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.FurnaceMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.BlastingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.Container;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 熔炉烧炼服务：自动选炉型（高炉→烟熏炉→熔炉）、放材料+燃料、关界面后台轮询、
 * 烧完自动取结果并回报。全走服务端权威点击，必须在服务端线程调用。
 */
public final class SmeltService {
    private static final int FIND_RADIUS = 16;
    private static final double OPEN_DISTANCE_SQ = 8.0 * 8.0;
    private static final int STEP_DELAY_MS = 200;
    private static final int POLL_INTERVAL_MS = 2000;

    private SmeltService() {}

    public static void smelt(ServerPlayer player, String itemId, int count, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        Item item = resolveItem(itemId);
        if (item == null) { done.accept("未知物品: " + itemId + "（先用 lookup_item 查 ID）"); return; }

        var level = player.serverLevel();
        boolean canBlast = hasRecipe(level, RecipeType.BLASTING, item);
        boolean canSmoke = hasRecipe(level, RecipeType.SMOKING, item);
        boolean canSmelt = hasRecipe(level, RecipeType.SMELTING, item);
        if (!canBlast && !canSmoke && !canSmelt) {
            done.accept(itemName(item) + " 不能烧炼");
            return;
        }
        Item product = findSmeltResult(level, item);
        if (product == null) { done.accept("找不到 " + itemName(item) + " 的烧炼产物"); return; }

        // 选炉型：高炉 > 烟熏炉 > 熔炉
        net.minecraft.world.level.block.Block wantType = canBlast ? Blocks.BLAST_FURNACE
                : canSmoke ? Blocks.SMOKER : Blocks.FURNACE;
        BlockPos pos = findNearest(player, wantType);
        if (pos == null && wantType != Blocks.FURNACE) {
            pos = findNearest(player, Blocks.FURNACE);
            wantType = Blocks.FURNACE;
        }
        if (pos == null) {
            done.accept("附近 " + FIND_RADIUS + " 格内没有可用炉子");
            return;
        }
        double dist = player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        if (dist > OPEN_DISTANCE_SQ) {
            done.accept("炉子在 " + (int) Math.sqrt(dist) + " 格外，先走过去（8格内）再烧");
            return;
        }

        // 预检材料
        int invTotal = inventoryCount(player, item);
        if (invTotal <= 0) { done.accept("背包里没有 " + itemName(item)); return; }
        int target = count > 0 ? Math.min(count, invTotal) : Math.min(invTotal, 64);

        // 预检燃料
        Object[] fuel = planFuel(player, target);
        if (fuel == null) { done.accept("没有燃料（需要 煤/木炭/木板）"); return; }
        Item fuelItem = (Item) fuel[0];
        int fuelAmount = (int) fuel[1];

        // 打开炉子
        var provider = level.getBlockState(pos).getMenuProvider(level, pos);
        if (provider == null) { done.accept("该方块无法打开"); return; }
        player.openMenu(provider);
        AbstractContainerMenu menu = player.containerMenu;
        if (!(menu instanceof FurnaceMenu)) { done.accept("炉子没打开"); return; }

        // 识别槽位：0=输入 1=燃料 2=产物
        int inputSlot = -1, fuelSlot = -1, resultSlot = -1;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            if (s.container == player.getInventory()) continue;
            int c = s.getContainerSlot();
            if (c == 0) inputSlot = i;
            else if (c == 1) fuelSlot = i;
            else if (c == 2) resultSlot = i;
        }
        if (inputSlot < 0 || fuelSlot < 0 || resultSlot < 0) { done.accept("炉子槽位解析失败"); return; }
        if (!menu.slots.get(inputSlot).getItem().isEmpty()) {
            // 炉子里有材料：燃料耗尽且没在烧 → 续烧（补燃料，烧完炉里材料）；正在烧 → 稍后再试
            var furnaceBE = level.getBlockEntity(pos);
            boolean stuck = furnaceBE instanceof AbstractFurnaceBlockEntity ff
                    && !ff.getItem(0).isEmpty() && ff.getItem(1).isEmpty()
                    && !level.getBlockState(pos).getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.LIT);
            if (stuck) {
                Object[] fuel2 = planFuel(player, 8);
                if (fuel2 == null) {
                    done.accept("炉子里的材料还没烧完但燃料耗尽，背包也没有燃料了（需要 煤/木炭/木板），先收集燃料再调 drive_smelt");
                    return;
                }
                moveFuel(player, menu, (Item) fuel2[0], (int) fuel2[1], fuelSlot);
                closeMenus(player);
                startPolling(player, pos, product, 0, done); // 0 = 烧完炉里现有材料为止
                return;
            }
            done.accept("炉子正在烧别的东西，稍后再试");
            return;
        }

        // 分步：放材料 → 放燃料（可见过程）
        final int finInputSlot = inputSlot;
        final int finFuelSlot = fuelSlot;
        final BlockPos fpos = pos;
        final Item fproduct = product;
        final int ftarget = target;
        final Consumer<String> fdone = done;
        List<Runnable> steps = new ArrayList<>();
        steps.add(() -> moveFromInv(player, menu, item, target, finInputSlot));
        steps.add(() -> moveFuel(player, menu, fuelItem, fuelAmount, finFuelSlot));
        runSteps(player.getServer(), steps, () -> "", ignored -> {
            closeMenus(player);
            startPolling(player, fpos, fproduct, ftarget, fdone);
        });
    }

    /** 后台轮询烧炼进度，完成后取结果并回报 */
    private static void startPolling(ServerPlayer player, BlockPos pos, Item product, int target, Consumer<String> done) {
        long deadline = System.currentTimeMillis() + (long) target * 12_000L + 60_000L;
        MinecraftServer server = player.getServer();
        Thread th = new Thread(() -> {
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(POLL_INTERVAL_MS); } catch (InterruptedException e) { return; }
                Boolean finished = runOnServer(server, () -> checkDone(player, pos, product, target));
                if (Boolean.TRUE.equals(finished)) {
                    runOnServer(server, () -> { finish(player, pos, product, target, done); return true; });
                    return;
                }
                // 燃料耗尽检测：有材料、燃料空、没在烧 → 自动从背包补燃料
                Boolean fuelOut = runOnServer(server, () -> {
                    var be = player.serverLevel().getBlockEntity(pos);
                    if (be instanceof AbstractFurnaceBlockEntity ff) {
                        return !ff.getItem(0).isEmpty() && ff.getItem(1).isEmpty()
                                && !player.serverLevel().getBlockState(pos)
                                        .getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.LIT);
                    }
                    return false;
                });
                if (Boolean.TRUE.equals(fuelOut)) {
                    Boolean refilled = runOnServer(server, () -> refillFuel(player, pos));
                    if (Boolean.TRUE.equals(refilled)) {
                        continue; // 补上了，继续等烧完
                    }
                    runOnServer(server, () -> { done.accept(
                            "烧炼中断：燃料耗尽且背包没有燃料了，材料还在炉子里（坐标 " + pos.toShortString() + "）。先收集燃料（煤/木炭/木板），再调 drive_smelt 续烧");
                            return true; });
                    return;
                }
            }
            runOnServer(server, () -> { done.accept("烧炼超时（炉子可能被挖走），材料仍在炉子里"); return true; });
        });
        th.setDaemon(true);
        th.start();
    }

    /** 在服务端线程执行并同步等结果 */
    private static Boolean runOnServer(MinecraftServer server, java.util.function.Supplier<Boolean> task) {
        CompletableFuture<Boolean> f = new CompletableFuture<>();
        server.execute(() -> f.complete(task.get()));
        try {
            return f.get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean checkDone(ServerPlayer player, BlockPos pos, Item product, int target) {
        var level = player.serverLevel();
        if (level.getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity furnace) {
            ItemStack in = furnace.getItem(0);
            ItemStack out = furnace.getItem(2);
            if (!in.isEmpty() || out.isEmpty()) return false;
            if (target <= 0) return true; // 续烧模式：炉里材料烧完即可
            return out.getItem() == product && out.getCount() >= target;
        }
        return false;
    }

    /** 烧完：打开炉子，取走产物，回报 */
    private static void finish(ServerPlayer player, BlockPos pos, Item product, int target, Consumer<String> done) {
        var level = player.serverLevel();
        var provider = level.getBlockState(pos).getMenuProvider(level, pos);
        if (provider != null) player.openMenu(provider);
        AbstractContainerMenu menu = player.containerMenu;
        if (!(menu instanceof FurnaceMenu)) {
            done.accept("烧炼完成，但炉子无法打开取物（坐标 " + pos.toShortString() + "）");
            return;
        }
        int resultSlot = -1;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            if (s.container == player.getInventory()) continue;
            if (s.getContainerSlot() == 2) { resultSlot = i; break; }
        }
        if (resultSlot < 0) { done.accept("烧炼完成，但取物失败（槽位解析异常）"); return; }

        final int fresultSlot = resultSlot;
        final Item fproduct = product;
        final int ftarget = target;
        final Consumer<String> fdone = done;
        List<Runnable> steps = new ArrayList<>();
        steps.add(() -> {
            ItemStack out = menu.slots.get(fresultSlot).getItem();
            if (out.isEmpty()) return;
            click(player, menu, fresultSlot, 0, ClickType.PICKUP);
            int carried = menu.getCarried().getCount();
            if (carried <= 0) return;
            int invSlot = findInvTarget(menu, player, out);
            if (invSlot >= 0) {
                click(player, menu, invSlot, 0, ClickType.PICKUP); // 整叠放（自动合并，超量留手上）
            }
            if (menu.getCarried().getCount() > 0) {
                click(player, menu, fresultSlot, 0, ClickType.PICKUP); // 余量放回
            }
        });
        runSteps(player.getServer(), steps, () -> "", ignored -> {
            closeMenus(player);
            fdone.accept("烧炼完成：已烧出 " + itemName(fproduct) + " x" + ftarget + "，已放入背包");
        });
    }

    /** 找背包里可放置的目标格：同物品未满优先，其次空格 */
    private static int findInvTarget(AbstractContainerMenu menu, ServerPlayer player, ItemStack st) {
        int empty = -1;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            if (s.container != player.getInventory()) continue;
            ItemStack cur = s.getItem();
            if (cur.isEmpty()) { if (empty < 0) empty = i; continue; }
            if (ItemStack.isSameItemSameTags(cur, st) && cur.getCount() < 64) return i;
        }
        return empty;
    }

    /** 从背包搬 count 个 item 到目标格（右键逐个放，余量放回） */
    private static void moveFromInv(ServerPlayer player, AbstractContainerMenu menu, Item item, int count, int targetSlot) {
        for (int i = 0; i < menu.slots.size(); i++) {
            if (count <= 0) return;
            Slot s = menu.slots.get(i);
            if (s.container != player.getInventory()) continue;
            ItemStack st = s.getItem();
            if (st.isEmpty() || st.getItem() != item) continue;
            click(player, menu, i, 0, ClickType.PICKUP);
            int carried = menu.getCarried().getCount();
            int n = Math.min(carried, count);
            for (int k = 0; k < n; k++) {
                click(player, menu, targetSlot, 1, ClickType.PICKUP);
            }
            count -= n;
            if (menu.getCarried().getCount() > 0) {
                click(player, menu, i, 0, ClickType.PICKUP);
            }
        }
    }

    /** 搬燃料到燃料槽（跨槽收集：一个槽不够就继续搬下一个槽，直到搬够 amount） */
    private static void moveFuel(ServerPlayer player, AbstractContainerMenu menu, Item fuelItem, int amount, int fuelSlot) {
        int remaining = amount;
        for (int i = 0; i < menu.slots.size() && remaining > 0; i++) {
            Slot s = menu.slots.get(i);
            if (s.container != player.getInventory()) continue;
            ItemStack st = s.getItem();
            if (st.isEmpty() || st.getItem() != fuelItem) continue;
            click(player, menu, i, 0, ClickType.PICKUP);
            int carried = menu.getCarried().getCount();
            int n = Math.min(carried, remaining);
            for (int k = 0; k < n; k++) {
                click(player, menu, fuelSlot, 1, ClickType.PICKUP);
            }
            remaining -= n;
            if (menu.getCarried().getCount() > 0) {
                click(player, menu, i, 0, ClickType.PICKUP);
            }
        }
    }

    /** 打开炉子补燃料（polling 燃料耗尽时调用，在服务端线程内）；成功返回 true */
    private static boolean refillFuel(ServerPlayer player, BlockPos pos) {
        var level = player.serverLevel();
        var provider = level.getBlockState(pos).getMenuProvider(level, pos);
        if (provider == null) return false;
        player.openMenu(provider);
        AbstractContainerMenu menu = player.containerMenu;
        if (!(menu instanceof FurnaceMenu)) return false;
        int fuelSlot = -1;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            if (s.container == player.getInventory()) continue;
            if (s.getContainerSlot() == 1) { fuelSlot = i; break; }
        }
        if (fuelSlot < 0) return false;
        Object[] fuel = planFuel(player, 8);
        if (fuel == null) return false;
        moveFuel(player, menu, (Item) fuel[0], (int) fuel[1], fuelSlot);
        closeMenus(player);
        return true;
    }

    /** 燃料规划：煤 > 木炭 > 木板。按背包实际量返回（不够就给实际有的量，绝不超量）；一个都没有返回 null */
    private static Object[] planFuel(ServerPlayer player, int targetItems) {
        int coal = inventoryCount(player, Items.COAL);
        if (coal > 0) return new Object[]{Items.COAL, Math.min(coal, Math.max(1, (targetItems + 7) / 8))};
        int charcoal = inventoryCount(player, Items.CHARCOAL);
        if (charcoal > 0) return new Object[]{Items.CHARCOAL, Math.min(charcoal, Math.max(1, (targetItems + 7) / 8))};
        var planksTag = player.serverLevel().registryAccess()
                .registryOrThrow(net.minecraft.core.registries.Registries.ITEM)
                .getTag(net.minecraft.tags.ItemTags.PLANKS).orElse(null);
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && planksTag != null && planksTag.contains(st.getItem().builtInRegistryHolder())) {
                return new Object[]{st.getItem(), Math.min(st.getCount(), Math.max(1, (targetItems * 2 + 2) / 3))};
            }
        }
        return null;
    }

    private static BlockPos findNearest(ServerPlayer player, net.minecraft.world.level.block.Block block) {
        BlockPos origin = player.blockPosition();
        var level = player.serverLevel();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -FIND_RADIUS; dx <= FIND_RADIUS; dx++)
            for (int dy = -FIND_RADIUS; dy <= FIND_RADIUS; dy++)
                for (int dz = -FIND_RADIUS; dz <= FIND_RADIUS; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (level.getBlockState(pos).is(block)) {
                        double d = origin.distSqr(pos);
                        if (d < bestDist) { bestDist = d; best = pos; }
                    }
                }
        return best;
    }

    private static <C extends Recipe<Container>> boolean hasRecipe(net.minecraft.world.level.Level level, RecipeType<C> type, Item item) {
        for (C r : level.getRecipeManager().getAllRecipesFor(type)) {
            for (Ingredient ing : r.getIngredients()) {
                if (ing.test(new ItemStack(item))) return true;
            }
        }
        return false;
    }

    private static Item findSmeltResult(net.minecraft.world.level.Level level, Item item) {
        for (SmeltingRecipe r : level.getRecipeManager().getAllRecipesFor(RecipeType.SMELTING)) {
            for (Ingredient ing : r.getIngredients()) {
                if (ing.test(new ItemStack(item))) return r.getResultItem(level.registryAccess()).getItem();
            }
        }
        return null;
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

    /** 解析物品名：中英词典 → 注册ID → minecraft:前缀 → 英文path → 显示名包含匹配 */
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
        for (var e : ForgeRegistries.ITEMS.getEntries()) {
            String dn = e.getValue().getName(e.getValue().getDefaultInstance()).getString().toLowerCase();
            if (dn.contains(t)) return e.getValue();
        }
        return null;
    }
}
