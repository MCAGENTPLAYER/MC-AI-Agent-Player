package com.aibot.mod.entity.actions;

import com.aibot.mod.AiBotMod;
import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FarmBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.common.IPlantable;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;

/**
 * 种田动作 — 支持三种模式：
 * plant   ：只种空耕地（可指定种子 seedItemId、最多种 maxPlantCount 块，0=不限）
 * harvest ：只收成熟作物（可指定作物 cropName）
 * all     ：先收后种（旧行为）
 * 不再清空背包（会扔光种子），种地无需背包空间；收获背包满时失败。
 */
public class FarmAction implements BotAction {
    private final AiBotEntity bot;
    private final String mode;        // "plant" / "harvest" / "all"
    private final String seedItemId;  // plant 模式指定种子（null=任意种子）
    private final int maxPlantCount;  // plant 模式最多种植数（0=不限）
    private final String cropName;    // harvest 模式指定作物（null=任意）

    private int farmlandTotal = 0;    // plant: 空耕地总数
    private int plantedCount = 0;     // plant: 已种植数
    private int harvestedCount = 0;   // harvest: 已收获数
    private boolean farmlandCounted = false;

    private BlockPos targetBlockPos = null;
    private int navStuckTicks = 0;
    private double lastNavDist = 0;
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";

    private static final int FARM_RANGE = 32;
    private static final int FARM_SCAN_Y_RANGE = 8; // 只扫±8格Y（耕地不可能在地下64格）

    public FarmAction(AiBotEntity bot, String mode, String seedItemId, int maxPlantCount, String cropName) {
        this.bot = bot;
        this.mode = (mode != null) ? mode : "all";
        this.seedItemId = seedItemId;
        this.maxPlantCount = Math.max(0, maxPlantCount);
        this.cropName = cropName;
    }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        failReason = "";
        farmlandTotal = 0;
        plantedCount = 0;
        harvestedCount = 0;
        farmlandCounted = false;
        targetBlockPos = null;
        navStuckTicks = 0;
        lastNavDist = 0;
        return true;
    }

    @Override
    public boolean tick(AiBotEntity bot) {
        if (completed || failed) return true;

        if (targetBlockPos == null) {
            // 指定种子但背包里没有 → 直接失败回报
            if (seedItemId != null && !hasSeedItem(seedItemId)) {
                failed = true;
                failReason = "背包里没有种子: " + seedItemId;
                return true;
            }
            // 没有任意种子且要种地 → 完成（回报没种子）
            if (isPlantMode() && seedItemId == null && !hasSeedsInInventory()) {
                bot.setStatus("没有种子，无法种植");
                completed = true;
                return true;
            }

            targetBlockPos = findNextFarmAction();
            if (targetBlockPos == null) {
                String reason;
                if (isHarvestMode()) {
                    reason = "附近没有成熟的" + (cropName != null ? cropName : "作物");
                } else {
                    reason = farmlandCounted
                        ? "所有空闲地都已种完（共" + farmlandTotal + "块）"
                        : "附近没有空闲耕地";
                }
                bot.setStatus(reason);
                completed = true;
                return true;
            }
        }

        BlockState targetState = bot.level().getBlockState(targetBlockPos);
        BlockPos below = targetBlockPos.below();
        BlockState belowState = bot.level().getBlockState(below);

        if (!targetState.isAir() && !isCropBlock(targetState)) {
            targetBlockPos = null;
            return false;
        }
        if (isCropBlock(targetState) && !isMatureCrop(targetState)) {
            targetBlockPos = null;
            return false;
        }
        if (targetState.isAir() && !isFarmland(belowState)) {
            targetBlockPos = null;
            return false;
        }

        double dist = bot.distanceToSqr(
            targetBlockPos.getX() + 0.5,
            targetBlockPos.getY() + 0.5,
            targetBlockPos.getZ() + 0.5);

        if (dist > 3.0 * 3.0) {
            if (dist > 64.0 * 64.0) {
                targetBlockPos = null;
                return false;
            }

            boolean started = bot.getNavigation().moveTo(
                targetBlockPos.getX() + 0.5,
                targetBlockPos.getY(),
                targetBlockPos.getZ() + 0.5,
                1.0D);

            if (!started) {
                navStuckTicks++;
                if (navStuckTicks > 20) {
                    targetBlockPos = null;
                    navStuckTicks = 0;
                }
                return false;
            }

            if (dist < lastNavDist - 0.1) {
                navStuckTicks = 0;
            } else {
                navStuckTicks++;
                if (navStuckTicks > 100) {
                    targetBlockPos = null;
                    navStuckTicks = 0;
                }
            }
            lastNavDist = dist;
            bot.setStatus("Moving to farm... " + (plantedCount + harvestedCount));
            return false;
        }

        navStuckTicks = 0;
        bot.getNavigation().stop();
        bot.getLookControl().setLookAt(
            targetBlockPos.getX() + 0.5,
            targetBlockPos.getY() + 0.5,
            targetBlockPos.getZ() + 0.5);

        if (targetState.isAir()) {
            if (!hasSeedsInInventory()) {
                completed = true;
                return true;
            }
            plantSeed(targetBlockPos);
            if (maxPlantCount > 0 && plantedCount >= maxPlantCount) {
                bot.setStatus("已种满 " + plantedCount + " 块（上限 " + maxPlantCount + "）");
                completed = true;
                return true;
            }
        } else if (isCropBlock(targetState) && isMatureCrop(targetState)) {
            harvestCrop(targetBlockPos);
            if (bot.isInventoryFull()) {
                bot.setStatus("背包满了，收获终止（已收 " + harvestedCount + " 个）");
                failed = true;
                failReason = "背包满了";
                return true;
            }
        }

        targetBlockPos = null;
        return false;
    }

    private boolean isPlantMode() {
        return "plant".equals(mode);
    }

    private boolean isHarvestMode() {
        return "harvest".equals(mode);
    }

    private boolean isFarmland(BlockState state) {
        return state.is(Blocks.FARMLAND) || state.getBlock() instanceof FarmBlock;
    }

    private boolean isCropBlock(BlockState state) {
        if (!(state.is(BlockTags.CROPS)
            || state.getBlock() instanceof CropBlock
            || state.getBlock() instanceof NetherWartBlock)) {
            return false;
        }
        // harvest 模式指定作物时按注册名过滤
        if (cropName != null && !cropName.isEmpty()) {
            String path = state.getBlock().getDescriptionId().toLowerCase();
            if (!path.contains(cropName.toLowerCase())) return false;
        }
        return true;
    }

    private boolean isMatureCrop(BlockState state) {
        var block = state.getBlock();
        if (block instanceof CropBlock crop) {
            return state.getValue(CropBlock.AGE) >= crop.getMaxAge();
        }
        if (block instanceof NetherWartBlock) {
            return state.getValue(NetherWartBlock.AGE) >= 3;
        }
        return false;
    }

    private boolean hasSeedsInInventory() {
        return !findSeedInInventory().isEmpty();
    }

    private boolean hasSeedItem(String seedId) {
        for (int i = 0; i < bot.getInventory().getContainerSize(); i++) {
            ItemStack stack = bot.getInventory().getItem(i);
            if (!stack.isEmpty()) {
                String id = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(stack.getItem()).toString();
                if (id.equals(seedId) || id.contains(seedId.toLowerCase())) return true;
            }
        }
        return false;
    }

    private boolean isSeedItem(Item item) {
        if (item instanceof BlockItem bi) {
            var block = bi.getBlock();
            return block instanceof CropBlock || block instanceof NetherWartBlock
                || block instanceof IPlantable;
        }
        return false;
    }

    private ItemStack findSeedInInventory() {
        for (int i = 0; i < bot.getInventory().getContainerSize(); i++) {
            ItemStack stack = bot.getInventory().getItem(i);
            if (stack.isEmpty() || !isSeedItem(stack.getItem())) continue;
            if (seedItemId != null) {
                String id = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(stack.getItem()).toString();
                if (!id.equals(seedItemId) && !id.contains(seedItemId.toLowerCase())) continue;
            }
            return stack;
        }
        return ItemStack.EMPTY;
    }

    private BlockState getCropForSeed(Item seedItem) {
        if (seedItem instanceof BlockItem bi) {
            var block = bi.getBlock();
            if (block instanceof IPlantable plantable) {
                return plantable.getPlant(bot.level(), BlockPos.ZERO);
            }
            if (block instanceof CropBlock || block instanceof NetherWartBlock) {
                return block.defaultBlockState();
            }
        }
        return null;
    }

    /** 找下一个目标：harvest/all 先扫成熟作物；plant/all 再扫空耕地 */
    private BlockPos findNextFarmAction() {
        BlockPos botPos = bot.blockPosition();
        boolean harvestFirst = !isPlantMode();
        boolean doHarvest = harvestFirst;
        boolean doPlant = !harvestFirst || "all".equals(mode);
        boolean hasSeeds = hasSeedsInInventory();

        for (int pass = 0; pass < 2; pass++) {
            boolean harvestPass = doHarvest && (pass == 0);
            boolean plantPass = doPlant && (pass == 1 - (doHarvest ? 0 : 1));
            if (!harvestPass && !plantPass) break;

            for (int dx = -FARM_RANGE; dx <= FARM_RANGE; dx++) {
                for (int dz = -FARM_RANGE; dz <= FARM_RANGE; dz++) {
                    for (int dy = -FARM_SCAN_Y_RANGE; dy <= FARM_SCAN_Y_RANGE; dy++) {
                        BlockPos pos = botPos.offset(dx, dy, dz);
                        BlockState state = bot.level().getBlockState(pos);
                        if (!isFarmland(state)) continue;

                        BlockPos above = pos.above();
                        BlockState aboveState = bot.level().getBlockState(above);

                        if (harvestPass) {
                            if (isCropBlock(aboveState) && isMatureCrop(aboveState)) {
                                return above;
                            }
                        } else if (plantPass) {
                            if (aboveState.isAir()) {
                                if (!farmlandCounted) farmlandTotal++;
                                return above;
                            }
                        }
                    }
                }
            }
            // plant 模式统计完空耕地总数
            if (plantPass && !farmlandCounted && !hasSeeds) {
                // 无种子时提前退出（避免重复扫描）
            }
        }
        if (isPlantMode() || "all".equals(mode)) farmlandCounted = true;
        return null;
    }

    private void plantSeed(BlockPos cropPos) {
        ItemStack seedStack = findSeedInInventory();
        if (seedStack.isEmpty()) {
            completed = true;
            return;
        }

        BlockPos farmlandPos = cropPos.below();
        if (!isFarmland(bot.level().getBlockState(farmlandPos))) {
            targetBlockPos = null;
            return;
        }

        BlockState cropState = getCropForSeed(seedStack.getItem());
        if (cropState == null) {
            targetBlockPos = null;
            return;
        }

        if (bot.level() instanceof ServerLevel serverLevel) {
            var fakePlayer = FakePlayerFactory.getMinecraft(serverLevel);
            fakePlayer.setPos(bot.getX(), bot.getY(), bot.getZ());
            fakePlayer.setItemInHand(InteractionHand.MAIN_HAND, seedStack.copy());

            BlockHitResult hitResult = new BlockHitResult(
                Vec3.atCenterOf(cropPos), Direction.UP, farmlandPos, false);
            fakePlayer.gameMode.useItemOn(fakePlayer, serverLevel,
                fakePlayer.getItemInHand(InteractionHand.MAIN_HAND),
                InteractionHand.MAIN_HAND, hitResult);
        }

        seedStack.shrink(1);
        bot.swing(InteractionHand.MAIN_HAND);
        plantedCount++;
        bot.setStatus("Planted! " + plantedCount);
    }

    private void harvestCrop(BlockPos cropPos) {
        if (bot.level() instanceof ServerLevel serverLevel) {
            var fakePlayer = FakePlayerFactory.getMinecraft(serverLevel);
            fakePlayer.setPos(bot.getX(), bot.getY(), bot.getZ());

            BlockHitResult hitResult = new BlockHitResult(
                Vec3.atCenterOf(cropPos), Direction.UP, cropPos, false);
            fakePlayer.gameMode.useItemOn(fakePlayer, serverLevel,
                fakePlayer.getItemInHand(InteractionHand.MAIN_HAND),
                InteractionHand.MAIN_HAND, hitResult);
        }
        bot.swing(InteractionHand.MAIN_HAND);
        harvestedCount++;
        bot.setStatus("Harvested! " + harvestedCount);
    }

    @Override
    public String getName() {
        return switch (mode) {
            case "plant" -> "种地";
            case "harvest" -> "收获";
            default -> "Farm";
        };
    }

    @Override
    public boolean isCompleted() {
        return completed;
    }

    @Override
    public boolean isFailed() {
        return failed;
    }

    @Override
    public String getFailReason() {
        return failReason;
    }

    @Override
    public void stop(AiBotEntity bot) {
        completed = true;
        bot.getNavigation().stop();
    }

    public int getFarmlandTotal() { return farmlandTotal; }
    public int getPlantedCount() { return plantedCount; }
    public int getHarvestedCount() { return harvestedCount; }
}
