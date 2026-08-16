package com.aibot.mod.entity.actions;

import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * 容器动作 — 导航到容器（箱子/桶等）→ 存入或取出物品
 * 
 * 参数: args[0] = 操作类型 ("store" 存入 / "retrieve" 取出)
 *       args[1] = 物品名（如 "oak_log"，"store" 时必填，"retrieve" 时可选）
 *       args[2] = 数量（可选，默认1）
 */
public class ContainerAction implements BotAction {
    private final AiBotEntity bot;
    private final String operation; // "store" or "retrieve"
    private final String itemName;
    private final int count;

    private int phase = 0; // 0=init, 1=navigate, 2=operate, 3=done
    private BlockPos containerPos = null;
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";

    public ContainerAction(AiBotEntity bot, String operation, String itemName, int count) {
        this.bot = bot;
        this.operation = operation;
        this.itemName = itemName;
        this.count = count > 0 ? count : 1;
    }

    @Override
    public String getName() { return "container"; }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        phase = 0;
        containerPos = null;

        if (!operation.equals("store") && !operation.equals("retrieve")) {
            failed = true;
            failReason = "操作类型必须是 store 或 retrieve";
            return false;
        }
        if (operation.equals("store") && (itemName == null || itemName.isEmpty())) {
            failed = true;
            failReason = "存入操作必须指定物品名";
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
            case 2 -> tickOperate();
            case 3 -> { return true; }
        }
        return false;
    }

    private void tickInit() {
        if (!(bot.level() instanceof ServerLevel sl)) {
            failed = true;
            failReason = "非服务端世界";
            phase = 3;
            return;
        }

        // 扫描附近的容器
        containerPos = findContainer(sl);
        if (containerPos == null) {
            failed = true;
            failReason = "找不到容器";
            phase = 3;
            return;
        }
        phase = 1;
    }

    private void tickNavigate() {
        if (containerPos == null) {
            failed = true;
            failReason = "容器位置丢失";
            phase = 3;
            return;
        }

        double dist = bot.distanceToSqr(
            containerPos.getX() + 0.5, containerPos.getY() + 0.5, containerPos.getZ() + 0.5);

        if (dist > 2.5 * 2.5) {
            bot.getNavigation().moveTo(
                containerPos.getX() + 0.5, containerPos.getY(), containerPos.getZ() + 0.5, 1.0D);
            return;
        }

        bot.getNavigation().stop();
        phase = 2;
    }

    private void tickOperate() {
        if (!(bot.level() instanceof ServerLevel sl)) {
            failed = true;
            failReason = "非服务端世界";
            phase = 3;
            return;
        }

        BlockEntity be = sl.getBlockEntity(containerPos);
        if (!(be instanceof Container container)) {
            failed = true;
            failReason = "不是容器";
            phase = 3;
            return;
        }

        if (operation.equals("store")) {
            operateStore(container);
        } else {
            operateRetrieve(container);
        }

        phase = 3;
    }

    private void operateStore(Container container) {
        // 从背包找物品并存入容器
        ItemStack item = findItemInInventory(itemName);
        if (item.isEmpty()) {
            failed = true;
            failReason = "背包中没有: " + itemName;
            return;
        }

        int toStore = Math.min(count, item.getCount());
        ItemStack toInsert = item.copy();
        toInsert.setCount(toStore);

        // 尝试存入容器
        boolean inserted = false;
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack slot = container.getItem(i);
            if (slot.isEmpty()) {
                container.setItem(i, toInsert.copy());
                inserted = true;
                break;
            } else if (ItemStack.isSameItem(slot, toInsert) && slot.getCount() < slot.getMaxStackSize()) {
                int canInsert = Math.min(toInsert.getCount(), slot.getMaxStackSize() - slot.getCount());
                slot.grow(canInsert);
                toInsert.shrink(canInsert);
                if (toInsert.isEmpty()) {
                    inserted = true;
                    break;
                }
            }
        }

        if (!inserted) {
            failed = true;
            failReason = "容器已满";
            return;
        }

        // 消耗背包中的物品
        item.shrink(toStore);
        completed = true;
    }

    private void operateRetrieve(Container container) {
        // 从容器取物品到背包
        ItemStack found = ItemStack.EMPTY;
        int foundSlot = -1;

        // 如果指定了物品名，找特定物品
        if (itemName != null && !itemName.isEmpty()) {
            for (int i = 0; i < container.getContainerSize(); i++) {
                ItemStack slot = container.getItem(i);
                if (!slot.isEmpty()) {
                    var key = ForgeRegistries.ITEMS.getKey(slot.getItem());
                    if (key != null) {
                        String path = key.getPath();
                        if (path.equalsIgnoreCase(itemName) || path.contains(itemName)) {
                            found = slot;
                            foundSlot = i;
                            break;
                        }
                    }
                }
            }
        } else {
            // 没指定物品名，取第一个非空槽位
            for (int i = 0; i < container.getContainerSize(); i++) {
                ItemStack slot = container.getItem(i);
                if (!slot.isEmpty()) {
                    found = slot;
                    foundSlot = i;
                    break;
                }
            }
        }

        if (found.isEmpty() || foundSlot < 0) {
            failed = true;
            failReason = "容器中没有" + (itemName != null ? itemName : "物品");
            return;
        }

        int toRetrieve = Math.min(count, found.getCount());
        ItemStack toExtract = found.copy();
        toExtract.setCount(toRetrieve);

        // 尝试放入背包
        boolean inserted = insertToInventory(toExtract);
        if (!inserted) {
            failed = true;
            failReason = "背包已满";
            return;
        }

        // 从容器消耗物品
        found.shrink(toRetrieve);
        completed = true;
    }

    @Override
    public void stop(AiBotEntity bot) {
        bot.getNavigation().stop();
        phase = 3;
    }

    @Override
    public boolean isCompleted() { return completed; }
    @Override
    public boolean isFailed() { return failed; }
    @Override
    public String getFailReason() { return failReason; }

    // ========== 辅助方法 ==========

    private BlockPos findContainer(ServerLevel sl) {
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
                        // 查找箱子、桶等容器
                        if (path.contains("chest") || path.contains("barrel") || 
                            path.contains("shulker_box") || path.contains("hopper")) {
                            BlockEntity be = sl.getBlockEntity(pos);
                            if (be instanceof Container) {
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
