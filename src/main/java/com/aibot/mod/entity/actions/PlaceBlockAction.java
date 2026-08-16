package com.aibot.mod.entity.actions;

import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * 放置方块动作 — 从背包取指定方块 → 导航到目标位置 → 放置
 * 
 * 参数: args[0] = 方块名（如 "oak_planks"）, args[1] = x, args[2] = y, args[3] = z
 *       或 args[0] = 方块名, args[1] = "near", args[2] = 距离（在 Bot 附近放置）
 */
public class PlaceBlockAction implements BotAction {
    private final AiBotEntity bot;
    private final String blockName;
    private final BlockPos targetPos;

    private int phase = 0; // 0=init, 1=navigate, 2=place, 3=done
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";
    private int placeAttempts = 0;
    private static final int MAX_PLACE_ATTEMPTS = 10;

    public PlaceBlockAction(AiBotEntity bot, String blockName, BlockPos targetPos) {
        this.bot = bot;
        this.blockName = blockName;
        this.targetPos = targetPos;
    }

    @Override
    public String getName() { return "place_block"; }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        phase = 0;
        placeAttempts = 0;

        if (blockName == null || blockName.isEmpty()) {
            failed = true;
            failReason = "未指定方块名";
            return false;
        }
        if (targetPos == null) {
            failed = true;
            failReason = "未指定放置位置";
            return false;
        }
        // 检查背包是否有该方块
        if (!hasBlockInInventory()) {
            failed = true;
            failReason = "背包中没有 " + blockName;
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
            case 2 -> tickPlace();
            case 3 -> { return true; }
        }
        return false;
    }

    private void tickInit() {
        phase = 1;
    }

    private void tickNavigate() {
        double dist = bot.distanceToSqr(
            targetPos.getX() + 0.5, targetPos.getY() + 0.5, targetPos.getZ() + 0.5);

        // 需要在目标旁边（2格内），不能站在目标上
        if (dist > 2.5 * 2.5) {
            // 导航到目标旁边的一个可站立位置
            BlockPos standPos = findStandPosition();
            if (standPos != null) {
                bot.getNavigation().moveTo(
                    standPos.getX() + 0.5, standPos.getY(), standPos.getZ() + 0.5, 1.0D);
            } else {
                bot.getNavigation().moveTo(
                    targetPos.getX() + 0.5, targetPos.getY(), targetPos.getZ() + 0.5, 1.0D);
            }
            return;
        }

        bot.getNavigation().stop();
        phase = 2;
    }

    private void tickPlace() {
        if (!(bot.level() instanceof ServerLevel sl)) {
            failed = true;
            failReason = "非服务端世界";
            phase = 3;
            return;
        }

        // 检查目标位置是否可以放置
        BlockState currentState = sl.getBlockState(targetPos);
        if (!currentState.canBeReplaced()) {
            // 目标位置不是可替换的方块
            failed = true;
            failReason = "目标位置已被占据: " + targetPos.toShortString();
            phase = 3;
            return;
        }

        // 装备方块
        equipBlock();

        // 尝试放置
        placeAttempts++;
        if (placeAttempts > MAX_PLACE_ATTEMPTS) {
            failed = true;
            failReason = "放置失败，尝试次数过多";
            phase = 3;
            return;
        }

        boolean success = false;
        try {
            FakePlayer fp = FakePlayerFactory.getMinecraft(sl);
            ItemStack held = bot.getMainHandItem().copy();
            fp.setItemInHand(InteractionHand.MAIN_HAND, held);
            fp.setPos(bot.getX(), bot.getY(), bot.getZ());

            // 找一个可以依附的面（相邻的实体方块）
            Direction attachFace = findAttachFace(sl);
            if (attachFace == null) {
                failReason = "找不到可以依附的面";
                phase = 3;
                return;
            }

            BlockPos neighborPos = targetPos.relative(attachFace.getOpposite());
            Vec3 hitVec = Vec3.atCenterOf(targetPos);
            BlockHitResult hit = new BlockHitResult(hitVec, attachFace, neighborPos, false);

            success = fp.gameMode.useItemOn(
                fp, sl, fp.getItemInHand(InteractionHand.MAIN_HAND),
                InteractionHand.MAIN_HAND, hit).consumesAction();

            if (success) {
                // 从背包消耗方块
                consumeBlock();
                completed = true;
                phase = 3;
            }
        } catch (Exception e) {
            failReason = "放置异常: " + e.getMessage();
            phase = 3;
        }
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

    private boolean hasBlockInInventory() {
        var inv = bot.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.getItem() instanceof BlockItem bi) {
                var key = ForgeRegistries.ITEMS.getKey(stack.getItem());
                if (key != null) {
                    String path = key.getPath().toLowerCase();
                    if (path.equals(blockName.toLowerCase()) || path.contains(blockName.toLowerCase())) {
                        return true;
                    }
                }
                // 也检查方块显示名
                String displayName = bi.getBlock().getName().getString().toLowerCase();
                if (displayName.contains(blockName.toLowerCase())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void equipBlock() {
        var inv = bot.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.getItem() instanceof BlockItem) {
                var key = ForgeRegistries.ITEMS.getKey(stack.getItem());
                if (key != null) {
                    String path = key.getPath().toLowerCase();
                    if (path.equals(blockName.toLowerCase()) || path.contains(blockName.toLowerCase())) {
                        if (i < 9) {
                            // 在快捷栏，直接设置主手
                            bot.setItemSlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND, stack.copy());
                        } else {
                            // 不在快捷栏，交换到快捷栏第0格
                            ItemStack current = inv.getItem(0);
                            inv.setItem(0, stack.copy());
                            inv.setItem(i, current.isEmpty() ? ItemStack.EMPTY : current.copy());
                            bot.setItemSlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND, inv.getItem(0).copy());
                        }
                        return;
                    }
                }
            }
        }
    }

    private void consumeBlock() {
        ItemStack mainHand = bot.getMainHandItem();
        if (!mainHand.isEmpty()) {
            mainHand.shrink(1);
            if (mainHand.isEmpty()) {
                bot.setItemSlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND, ItemStack.EMPTY);
            }
        }
    }

    /** 找到目标位置旁边一个可以站立的位置 */
    private BlockPos findStandPosition() {
        BlockPos closest = null;
        double minDist = Double.MAX_VALUE;
        for (Direction dir : Direction.values()) {
            if (dir == Direction.UP || dir == Direction.DOWN) continue;
            BlockPos adj = targetPos.relative(dir);
            // 检查这个位置是否可以站立（脚下有方块，上方两格是空气）
            if (canStandAt(adj)) {
                double dist = bot.distanceToSqr(adj.getX() + 0.5, adj.getY(), adj.getZ() + 0.5);
                if (dist < minDist) {
                    minDist = dist;
                    closest = adj;
                }
            }
        }
        return closest;
    }

    private boolean canStandAt(BlockPos pos) {
        BlockState below = bot.level().getBlockState(pos.below());
        BlockState at = bot.level().getBlockState(pos);
        BlockState above = bot.level().getBlockState(pos.above());
        return !below.canBeReplaced() && at.canBeReplaced() && above.canBeReplaced();
    }

    /** 找到目标位置旁边一个实体方块的面，用于依附放置 */
    private Direction findAttachFace(ServerLevel sl) {
        for (Direction dir : Direction.values()) {
            BlockPos neighbor = targetPos.relative(dir);
            BlockState neighborState = sl.getBlockState(neighbor);
            if (!neighborState.canBeReplaced() && neighborState.getShape(sl, neighbor).isEmpty() == false) {
                return dir.getOpposite();
            }
        }
        // 如果没有相邻实体方块，尝试从下方放置
        BlockPos below = targetPos.below();
        BlockState belowState = sl.getBlockState(below);
        if (!belowState.canBeReplaced()) {
            return Direction.UP;
        }
        return null;
    }
}
