package com.aibot.mod.task;

import com.aibot.mod.AiBotMod;
import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.inventory.InfiniteInventory;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.HashMap;
import java.util.Map;

public class MinerModeTask extends BaseTask {

    private enum Phase {
        CONFIRM,
        PREPARING,
        MINING,
        SORTING,
        COMPLETED,
        CANCELLED
    }

    private Phase phase = Phase.CONFIRM;
    private int confirmTimer = 0;
    private boolean playerConfirmed = false;

    private BlockPos chunkMin;
    private BlockPos chunkMax;
    private int currentY;
    private int startY;
    private int targetY = -64;

    private InfiniteInventory minerInventory;
    private Map<String, Integer> miningStats = new HashMap<>();

    private int blocksThisSecond = 0;
    private int lastSecondBlocks = 0;
    private int tickCounter = 0;

    private static final int CONFIRM_DELAY_TICKS = 100;
    private static final int BLOCKS_PER_TICK = 16;

    private BlockPos nearestChest = null;

    public MinerModeTask() {}

    @Override
    public String getName() {
        return "矿机模式";
    }

    @Override
    public void tick(AiBotEntity bot) {
        if (!(bot.level() instanceof net.minecraft.server.level.ServerLevel)) return;

        tickCounter++;

        switch (phase) {
            case CONFIRM -> handleConfirm(bot);
            case PREPARING -> handlePreparing(bot);
            case MINING -> handleMining(bot);
            case SORTING -> handleSorting(bot);
        }
    }

    private void handleConfirm(AiBotEntity bot) {
        confirmTimer++;

        if (confirmTimer == 5) {
            say(bot, "⚠️ 矿机模式启动确认 ⚠️");
            say(bot, "将挖掘当前位置一个区块（16×16）范围内，从 Y=" + bot.blockPosition().getY() + " 垂直向下到基岩层");
            say(bot, "请在5秒内回复 '确认' 或 '取消'");
            ConversationLogger.logBotCommand("MinerModeTask 等待玩家确认");
        }

        if (confirmTimer >= CONFIRM_DELAY_TICKS) {
            if (playerConfirmed) {
                phase = Phase.PREPARING;
                confirmTimer = 0;
                say(bot, "确认！开始准备矿机模式...");
            } else {
                fail("玩家未确认，矿机模式已取消");
                say(bot, "矿机模式已取消");
                phase = Phase.CANCELLED;
            }
        }
    }

    public void confirm() {
        playerConfirmed = true;
    }

    public void cancel() {
        playerConfirmed = false;
        phase = Phase.CANCELLED;
    }

    private void handlePreparing(AiBotEntity bot) {
        BlockPos pos = bot.blockPosition();
        int chunkX = pos.getX() & ~15;
        int chunkZ = pos.getZ() & ~15;

        chunkMin = new BlockPos(chunkX, pos.getY(), chunkZ);
        chunkMax = new BlockPos(chunkX + 15, pos.getY(), chunkZ + 15);
        startY = pos.getY();
        currentY = startY;

        minerInventory = new InfiniteInventory();
        bot.enterMinerMode();

        nearestChest = findNearestChest(bot);
        if (nearestChest != null) {
            say(bot, "已找到附近箱子: [" + nearestChest.getX() + ", " + nearestChest.getY() + ", " + nearestChest.getZ() + "]");
        } else {
            say(bot, "警告：附近未找到箱子，挖掘完成后将在当前位置放置掉落物");
        }

        say(bot, "矿机模式准备完成！");
        say(bot, "挖掘范围: X=" + chunkX + "~" + (chunkX + 15) + ", Z=" + chunkZ + "~" + (chunkZ + 15));
        say(bot, "垂直范围: Y=" + startY + " ~ Y=" + targetY + " (" + (startY - targetY + 1) + "层)");
        say(bot, "开始挖掘！");

        phase = Phase.MINING;
        ConversationLogger.logBotCommand("MinerModeTask 开始挖掘");
    }

    private void handleMining(AiBotEntity bot) {
        if (currentY < targetY) {
            phase = Phase.SORTING;
            say(bot, "已到达基岩层！");
            say(bot, "开始整理物品...");
            return;
        }

        for (int i = 0; i < BLOCKS_PER_TICK; i++) {
            boolean foundBlock = mineNextBlock(bot);
            if (!foundBlock) {
                currentY--;
                blocksThisSecond = 0;
                if (currentY >= targetY) {
                    say(bot, String.format("正在挖掘 Y=%d (%d/%d层)", currentY, startY - currentY, startY - targetY));
                }
                break;
            }
        }

        if (tickCounter % 20 == 0) {
            lastSecondBlocks = blocksThisSecond;
            blocksThisSecond = 0;
        }

        setStatus(bot, String.format("矿机模式 Y=%d | 速度: %d/秒", currentY, lastSecondBlocks));
    }

    private boolean mineNextBlock(AiBotEntity bot) {
        for (int x = chunkMin.getX(); x <= chunkMax.getX(); x++) {
            for (int z = chunkMin.getZ(); z <= chunkMax.getZ(); z++) {
                BlockPos pos = new BlockPos(x, currentY, z);
                BlockState state = bot.level().getBlockState(pos);
                Block block = state.getBlock();

                if (block == Blocks.AIR || block == Blocks.VOID_AIR || block == Blocks.CAVE_AIR) {
                    continue;
                }

                if (block == Blocks.BEDROCK) {
                    continue;
                }

                if (isLiquid(state)) {
                    continue;
                }

                Item item = block.asItem();
                if (item != net.minecraft.world.item.Items.AIR) {
                    minerInventory.addItem(item, 1);

                    String blockName = ForgeRegistries.BLOCKS.getKey(block).getPath();
                    miningStats.merge(blockName, 1, Integer::sum);
                }

                bot.level().destroyBlock(pos, false);
                blocksThisSecond++;

                return true;
            }
        }
        return false;
    }

    private boolean isLiquid(BlockState state) {
        return !state.getFluidState().isEmpty();
    }

    private void handleSorting(AiBotEntity bot) {
        say(bot, "开始整理物品...");

        if (nearestChest == null) {
            nearestChest = findNearestChest(bot);
        }

        int oresStored = 0;
        int commonStored = 0;
        int destroyed = 0;

        for (Map.Entry<Item, Long> entry : minerInventory.getAllItems().entrySet()) {
            Item item = entry.getKey();
            long count = entry.getValue();

            if (isOreItem(item)) {
                if (nearestChest != null) {
                    storeToChest(bot, nearestChest, item, count);
                } else {
                    dropItems(bot, item, count);
                }
                oresStored += count;
            } else {
                long keep = Math.min(count, 2 * 64);
                long destroy = count - keep;

                if (keep > 0) {
                    if (nearestChest != null) {
                        storeToChest(bot, nearestChest, item, keep);
                    } else {
                        dropItems(bot, item, keep);
                    }
                    commonStored += keep;
                }

                if (destroy > 0) {
                    destroyed += destroy;
                }
            }
        }

        say(bot, String.format("整理完成！"));
        say(bot, String.format("矿石存入: %d 个", oresStored));
        say(bot, String.format("常用物品保留: %d 个", commonStored));
        say(bot, String.format("销毁: %d 个", destroyed));

        printStats(bot);

        bot.exitMinerMode();

        complete();
        phase = Phase.COMPLETED;
        ConversationLogger.logBotCommand("MinerModeTask 完成");
    }

    private boolean isOreItem(Item item) {
        Block block = Block.byItem(item);
        if (block == null) return false;

        BlockState state = block.defaultBlockState();
        return state.is(BlockTags.COAL_ORES) ||
               state.is(BlockTags.IRON_ORES) ||
               state.is(BlockTags.COPPER_ORES) ||
               state.is(BlockTags.GOLD_ORES) ||
               state.is(BlockTags.LAPIS_ORES) ||
               state.is(BlockTags.REDSTONE_ORES) ||
               state.is(BlockTags.DIAMOND_ORES) ||
               state.is(BlockTags.EMERALD_ORES) ||
               state.is(net.minecraftforge.common.Tags.Blocks.ORES) ||
               block == Blocks.DEEPSLATE ||
               block == Blocks.ANCIENT_DEBRIS;
    }

    private void storeToChest(AiBotEntity bot, BlockPos chestPos, Item item, long count) {
        BlockEntity be = bot.level().getBlockEntity(chestPos);
        if (!(be instanceof Container chest)) return;

        long remaining = count;
        while (remaining > 0) {
            int stackSize = Math.min((int) remaining, 64);

            boolean stored = false;
            for (int i = 0; i < chest.getContainerSize() && remaining > 0; i++) {
                ItemStack slot = chest.getItem(i);
                if (slot.isEmpty()) {
                    chest.setItem(i, new ItemStack(item, stackSize));
                    chest.setChanged();
                    remaining -= stackSize;
                    stored = true;
                    break;
                } else if (slot.is(item) && slot.getCount() < slot.getMaxStackSize()) {
                    int space = slot.getMaxStackSize() - slot.getCount();
                    int add = Math.min(space, (int) remaining);
                    slot.grow(add);
                    chest.setChanged();
                    remaining -= add;
                    stored = true;
                }
            }

            if (!stored) break;
        }
    }

    private void dropItems(AiBotEntity bot, Item item, long count) {
        long remaining = count;
        while (remaining > 0) {
            int stackSize = Math.min((int) remaining, 64);
            ItemStack stack = new ItemStack(item, stackSize);
            bot.spawnAtLocation(stack, 1.0f);
            remaining -= stackSize;
        }
    }

    private BlockPos findNearestChest(AiBotEntity bot) {
        BlockPos center = bot.blockPosition();
        int range = 64;
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;

        for (int dx = -range; dx <= range; dx++) {
            for (int dy = -range; dy <= range; dy++) {
                for (int dz = -range; dz <= range; dz++) {
                    BlockPos pos = center.offset(dx, dy, dz);
                    BlockEntity be = bot.level().getBlockEntity(pos);
                    if (be instanceof Container) {
                        double dist = pos.distSqr(center);
                        if (dist < minDist) {
                            minDist = dist;
                            nearest = pos;
                        }
                    }
                }
            }
        }
        return nearest;
    }

    private void printStats(AiBotEntity bot) {
        say(bot, "========== 矿机模式统计 ==========");
        say(bot, "挖掘层数: " + (startY - targetY + 1));

        if (!miningStats.isEmpty()) {
            say(bot, "挖掘物品统计:");
            miningStats.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(10)
                .forEach(entry -> {
                    say(bot, "  - " + entry.getKey() + ": " + entry.getValue());
                });
        }

        say(bot, "==================================");
    }

    @Override
    protected void complete() {
        state = State.COMPLETED;
    }

    @Override
    protected void fail(String reason) {
        state = State.FAILED;
        failReason = reason;
    }
}