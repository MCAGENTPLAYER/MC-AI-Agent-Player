package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;

/**
 * 视角工具：让玩家看向某方块/某方向。
 * 同时设置服务端旋转（权威同步）和客户端旋转（即时生效）。
 */
public final class LookHelper {

    private LookHelper() {}

    public static void lookAt(ServerPlayer player, BlockPos pos) {
        lookAt(player, pos, null);
    }

    public static void lookAt(ServerPlayer player, BlockPos pos, Direction facing) {
        float yaw;
        float pitch;
        if (facing != null) {
            yaw = switch (facing) {
                case NORTH -> 180f;
                case SOUTH -> 0f;
                case EAST -> -90f;
                default -> 90f; // WEST
            };
            pitch = 0f;
        } else {
            double dx = pos.getX() + 0.5 - player.getX();
            double dy = pos.getY() + 0.5 - (player.getY() + player.getEyeHeight());
            double dz = pos.getZ() + 0.5 - player.getZ();
            yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            pitch = (float) (-Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz))));
        }
        // 服务端权威（同步回客户端，防弹回）
        player.setYRot(yaw);
        player.setXRot(pitch);
        // 客户端即时生效
        final float fyaw = yaw;
        final float fpitch = pitch;
        var mc = net.minecraft.client.Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.setYRot(fyaw);
                mc.player.setXRot(fpitch);
            }
        });
    }
}
