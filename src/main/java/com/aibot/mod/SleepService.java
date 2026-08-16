package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.function.Consumer;

/**
 * 睡觉服务：从坐标库查床 → 导航到床旁 → 右键上床 → 顺手关掉附近开着的门。
 * 床的位置来自 AI 自己放置的记忆（drive_place 放的床自动进 BlockMemory）。
 */
public final class SleepService {
    private static final double WALK_DIST = 3.0;
    private static final int DOOR_RADIUS = 6;

    private SleepService() {}

    public static void sleep(ServerPlayer player, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }
        BlockPos bed = BlockMemory.findNearestOfType("床", player.blockPosition(), player.getServer());
        if (bed == null) {
            var home = HomeMemory.get(player.getServer());
            if (home != null) {
                done.accept("坐标库没有床的记录。家在 (" + home.doorX + "," + home.doorY + "," + home.doorZ
                        + ")（内部空间 x[" + home.minX + "," + home.maxX + "] y[" + home.minY + "," + home.maxY
                        + "] z[" + home.minZ + "," + home.maxZ + "]），先回家用 drive_place 放个床");
            } else {
                done.accept("坐标库没有床的记录（先用 drive_place 放个床，AI 会自动记住位置）");
            }
            return;
        }
        final MinecraftServer server = player.getServer();
        final BlockPos fbed = bed;

        Thread th = new Thread(() -> {
            walkTo(player, fbed);
            server.execute(() -> {
                var level = player.serverLevel();
                // 右键床
                BlockHitResult bhr = new BlockHitResult(
                        new Vec3(fbed.getX() + 0.5, fbed.getY() + 0.5, fbed.getZ() + 0.5),
                        Direction.UP, fbed, false);
                player.gameMode.useItemOn(player, level, player.getMainHandItem(),
                        InteractionHand.MAIN_HAND, bhr);
                // 顺手关门（开着的门/栅栏门/活板门）
                int closed = closeOpenDoors(player);
                if (player.isSleeping()) {
                    done.accept("已上床睡觉" + (closed > 0 ? "，顺手关了 " + closed + " 扇门" : ""));
                } else {
                    done.accept("点了床但没入睡（可能不是夜晚，或床被挡/被占用）"
                            + (closed > 0 ? "；顺手关了 " + closed + " 扇门" : ""));
                }
            });
        });
        th.setDaemon(true);
        th.start();
    }

    /** 关掉附近所有开着的门（右键点击；门/栅栏门/活板门共用 OPEN 属性） */
    private static int closeOpenDoors(ServerPlayer player) {
        var level = player.serverLevel();
        BlockPos origin = player.blockPosition();
        int closed = 0;
        for (int dx = -DOOR_RADIUS; dx <= DOOR_RADIUS; dx++)
            for (int dy = -DOOR_RADIUS; dy <= DOOR_RADIUS; dy++)
                for (int dz = -DOOR_RADIUS; dz <= DOOR_RADIUS; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    BlockState st = level.getBlockState(pos);
                    if (!st.hasProperty(BlockStateProperties.OPEN)) continue;
                    if (!st.getValue(BlockStateProperties.OPEN)) continue;
                    BlockHitResult bhr = new BlockHitResult(
                            new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5),
                            Direction.UP, pos, false);
                    player.gameMode.useItemOn(player, level, player.getMainHandItem(),
                            InteractionHand.MAIN_HAND, bhr);
                    closed++;
                }
        return closed;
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
}
