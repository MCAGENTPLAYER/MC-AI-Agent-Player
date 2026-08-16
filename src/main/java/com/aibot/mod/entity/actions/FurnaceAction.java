package com.aibot.mod.entity.actions;

import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * 熔炉动作 — 导航到熔炉 → 放入原料和燃料 → 等待烧炼完成 → 取出产物
 * 
 * 参数: args[0] = 原料名（如 "iron_ore"）, args[1] = 燃料名（如 "coal"）, args[2] = 数量（可选，默认1）
 */
public class FurnaceAction implements BotAction {
    private final AiBotEntity bot;
    private final String inputItem;
    private final String fuelItem;
    private final int count;

    private int phase = 0; // 0=init, 1=navigate, 2=insert, 3=wait, 4=extract, 5=done
    private BlockPos furnacePos = null;
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";
    private int waitTicks = 0;
    private static final int MAX_WAIT_TICKS = 20 * 60 * 5; // 5分钟超时

    public FurnaceAction(AiBotEntity bot, String inputItem, String fuelItem, int count) {
        this.bot = bot;
        this.inputItem = inputItem;
        this.fuelItem = fuelItem;
        this.count = count > 0 ? count : 1;
    }

    @Override
    public String getName() { return "furnace"; }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        phase = 0;
        furnacePos = null;
        waitTicks = 0;

        if (inputItem == null || inputItem.isEmpty()) {
            failed = true;
            failReason = "未指定原料";
            return false;
        }
        if (fuelItem == null || fuelItem.isEmpty()) {
            failed = true;
            failReason = "未指定燃料";
            return false;
        }
        return true;
    }

    @Override
    public boolean tick(AiBotEntity bot) {
        if (completed || failed) return true;

        switch (phase) {
            case 0 -> tickInit();
            case 1 -> tickNavigate();
            case 2 -> tickInsert();
            case 3 -> tickWait();
            case 4 -> tickExtract();
            case 5 -> { return true; }
        }
        return false;
    }

    private void tickInit() {
        if (!(bot.level() instanceof ServerLevel sl)) {
            failed = true;
            failReason = "非服务端世界";
            phase = 5;
            return;
        }

        // 扫描附近的熔炉
        furnacePos = findFurnace(sl);
        if (furnacePos == null) {
            failed = true;
            failReason = "找不到熔炉";
            phase = 5;
            return;
        }
        phase = 1;
    }

    private void tickNavigate() {
        if (furnacePos == null) {
            failed = true;
            failReason = "熔炉位置丢失";
            phase = 5;
            return;
        }

        double dist = bot.distanceToSqr(
            furnacePos.getX() + 0.5, furnacePos.getY() + 0.5, furnacePos.getZ() + 0.5);

        if (dist > 2.5 * 2.5) {
            bot.getNavigation().moveTo(
                furnacePos.getX() + 0.5, furnacePos.getY(), furnacePos.getZ() + 0.5, 1.0D);
            return;
        }

        bot.getNavigation().stop();
        phase = 2;
    }

    private void tickInsert() {
        if (!(bot.level() instanceof ServerLevel sl)) {
            failed = true;
            failReason = "非服务端世界";
            phase = 5;
            return;
        }

        BlockEntity be = sl.getBlockEntity(furnacePos);
        if (!(be instanceof AbstractFurnaceBlockEntity furnace)) {
            failed = true;
            failReason = "不是熔炉";
            phase = 5;
            return;
        }

        // 放入原料（slot 0）
        ItemStack input = findItemInInventory(inputItem);
        if (input.isEmpty()) {
            failed = true;
            failReason = "背包中没有原料: " + inputItem;
            phase = 5;
            return;
        }

        ItemStack inputToInsert = input.copy();
        inputToInsert.setCount(Math.min(count, input.getCount()));
        furnace.setItem(0, inputToInsert);

        // 消耗背包中的原料
        input.shrink(inputToInsert.getCount());

        // 放入燃料（slot 1）
        ItemStack fuel = findItemInInventory(fuelItem);
        if (fuel.isEmpty()) {
            failed = true;
            failReason = "背包中没有燃料: " + fuelItem;
            phase = 5;
            return;
        }

        ItemStack fuelToInsert = fuel.copy();
        fuelToInsert.setCount(Math.min(1, fuel.getCount())); // 先放1个燃料
        furnace.setItem(1, fuelToInsert);
        fuel.shrink(fuelToInsert.getCount());

        phase = 3;
    }

    private void tickWait() {
        if (!(bot.level() instanceof ServerLevel sl)) {
            failed = true;
            failReason = "非服务端世界";
            phase = 5;
            return;
        }

        waitTicks++;
        if (waitTicks > MAX_WAIT_TICKS) {
            failed = true;
            failReason = "烧炼超时";
            phase = 5;
            return;
        }

        BlockEntity be = sl.getBlockEntity(furnacePos);
        if (!(be instanceof AbstractFurnaceBlockEntity furnace)) {
            failed = true;
            failReason = "熔炉丢失";
            phase = 5;
            return;
        }

        // 检查是否烧炼完成（产物槽有物品）
        ItemStack output = furnace.getItem(2);
        if (!output.isEmpty()) {
            phase = 4;
        }
    }

    private void tickExtract() {
        if (!(bot.level() instanceof ServerLevel sl)) {
            failed = true;
            failReason = "非服务端世界";
            phase = 5;
            return;
        }

        BlockEntity be = sl.getBlockEntity(furnacePos);
        if (!(be instanceof AbstractFurnaceBlockEntity furnace)) {
            failed = true;
            failReason = "熔炉丢失";
            phase = 5;
            return;
        }

        // 取出产物（slot 2）
        ItemStack output = furnace.getItem(2);
        if (output.isEmpty()) {
            failed = true;
            failReason = "没有产物";
            phase = 5;
            return;
        }

        // 尝试放入背包
        ItemStack toInsert = output.copy();
        boolean inserted = insertToInventory(toInsert);
        if (!inserted) {
            failed = true;
            failReason = "背包已满";
            phase = 5;
            return;
        }

        furnace.setItem(2, ItemStack.EMPTY);
        completed = true;
        phase = 5;
    }

    @Override
    public void stop(AiBotEntity bot) {
        bot.getNavigation().stop();
        phase = 5;
    }

    @Override
    public boolean isCompleted() { return completed; }
    @Override
    public boolean isFailed() { return failed; }
    @Override
    public String getFailReason() { return failReason; }

    // ========== 辅助方法 ==========

    private BlockPos findFurnace(ServerLevel sl) {
        BlockPos botPos = bot.blockPosition();
        BlockPos closest = null;
        double minDist = Double.MAX_VALUE;

        for (int dx = -16; dx <= 16; dx++) {
            for (int dy = -5; dy <= 5; dy++) {
                for (int dz = -16; dz <= 16; dz++) {
                    BlockPos pos = botPos.offset(dx, dy, dz);
                    BlockState state = sl.getBlockState(pos);
                    var key = ForgeRegistries.BLOCKS.getKey(state.getBlock());
                    if (key != null) {
                        String path = key.getPath();
                        if (path.contains("furnace") && !path.contains("blast") && !path.contains("smoker")) {
                            BlockEntity be = sl.getBlockEntity(pos);
                            if (be instanceof AbstractFurnaceBlockEntity) {
                                double dist = bot.distanceToSqr(pos.getX(), pos.getY(), pos.getZ());
                                if (dist < minDist) {
                                    minDist = dist;
                                    closest = pos.immutable();
                                }
                            }
                        }
                    }
                }
            }
        }
        return closest;
    }

    private ItemStack findItemInInventory(String itemName) {
        var inv = bot.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) {
                var key = ForgeRegistries.ITEMS.getKey(stack.getItem());
                if (key != null) {
                    String path = key.getPath();
                    if (path.equalsIgnoreCase(itemName) || path.contains(itemName)) {
                        return stack;
                    }
                }
            }
        }
        return ItemStack.EMPTY;
    }

    private boolean insertToInventory(ItemStack stack) {
        var inv = bot.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack slot = inv.getItem(i);
            if (slot.isEmpty()) {
                inv.setItem(i, stack.copy());
                return true;
            } else if (ItemStack.isSameItem(slot, stack) && slot.getCount() < slot.getMaxStackSize()) {
                int canInsert = Math.min(stack.getCount(), slot.getMaxStackSize() - slot.getCount());
                slot.grow(canInsert);
                stack.shrink(canInsert);
                if (stack.isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }
}
