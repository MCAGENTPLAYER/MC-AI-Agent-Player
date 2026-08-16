package com.aibot.mod.entity.actions;

import com.aibot.mod.AiBotMod;
import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

import java.util.Random;
import java.util.Set;

public class FollowAction implements BotAction {
    private final AiBotEntity bot;
    private LivingEntity followTarget = null;
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";

    // 跟随距离参数
    private static final double STOP_DIST_SQ = 3.0 * 3.0;    // 距离≤3格，停
    private static final double MOVE_DIST_SQ = 6.0 * 6.0;    // 距离>6格，走
    private static final double TELEPORT_DIST_SQ = 15.0 * 15.0; // 距离>15格，传送

    private final Random random = new Random();
    private int teleportCooldown = 0;

    public FollowAction(AiBotEntity bot) {
        this.bot = bot;
    }

    public FollowAction(AiBotEntity bot, LivingEntity target) {
        this.bot = bot;
        this.followTarget = target;
    }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        failReason = "";
        teleportCooldown = 0;
        if (followTarget == null) {
            followTarget = findNearestPlayer();
        }
        return followTarget != null;
    }

    @Override
    public boolean tick(AiBotEntity bot) {
        if (completed || failed) return true;

        if (followTarget == null || !followTarget.isAlive()) {
            followTarget = findNearestPlayer();
            if (followTarget == null) {
                bot.setStatus("玩家不在64格内");
                failed = true;
                failReason = "玩家不在64格内，建议使用传送功能";
                return true;
            }
        }

        if (teleportCooldown > 0) teleportCooldown--;

        double distSq = bot.distanceToSqr(followTarget.position());

        // ===== 距离 > 15 格 → 传送 =====
        if (distSq > TELEPORT_DIST_SQ && teleportCooldown <= 0) {
            if (teleportToPlayer()) {
                bot.setStatus("Teleported to " + ((Player) followTarget).getName().getString());
                teleportCooldown = 60; // 3秒冷却
                return false;
            }
            // 传送失败，继续尝试导航
        }

        // ===== 距离 > 6 格 → 导航跟随 =====
        if (distSq > MOVE_DIST_SQ) {
            if (distSq > 64.0 * 64.0) {
                // 太远但没触发传送 → 尝试传送一次
                if (teleportToPlayer()) {
                    bot.setStatus("Teleported to " + ((Player) followTarget).getName().getString());
                    return false;
                }
                bot.setStatus("Target too far");
                failed = true;
                failReason = "玩家太远，建议使用传送功能";
                return true;
            }

            bot.getNavigation().moveTo(followTarget, 1.0D);
            bot.setStatus("Following " + ((Player) followTarget).getName().getString());
        } else if (distSq <= STOP_DIST_SQ) {
            // ===== 距离 ≤ 3 格 → 停 =====
            bot.getNavigation().stop();
            bot.setStatus("Near " + ((Player) followTarget).getName().getString());
        } else {
            // 3~6 格：已够近，停止导航，原地保持
            bot.getNavigation().stop();
        }

        return false;
    }

    /**
     * 传送到玩家 3 格半径范围内（支持跨维度）
     */
    private boolean teleportToPlayer() {
        try {
            if (followTarget == null) return false;

            ResourceKey<Level> currentDim = bot.level().dimension();
            ResourceKey<Level> targetDim = followTarget.level().dimension();

            // 偏移 1~3 格随机方向
            double offsetX = (random.nextDouble() * 4 + 1) * (random.nextBoolean() ? 1 : -1);
            double offsetZ = (random.nextDouble() * 4 + 1) * (random.nextBoolean() ? 1 : -1);

            double tx = followTarget.getX() + offsetX;
            double ty = followTarget.getY();
            double tz = followTarget.getZ() + offsetZ;

            // 下界↔主世界坐标转换
            if (currentDim == Level.NETHER && targetDim == Level.OVERWORLD) {
                tx *= 8;
                tz *= 8;
            } else if (currentDim == Level.OVERWORLD && targetDim == Level.NETHER) {
                tx /= 8;
                tz /= 8;
            }

            if (currentDim != targetDim && bot.getServer() != null) {
                ServerLevel targetLevel = bot.getServer().getLevel(targetDim);
                if (targetLevel != null) {
                    bot.teleportTo(targetLevel, tx, ty, tz, Set.of(), bot.getYRot(), bot.getXRot());
                } else {
                    return false;
                }
            } else {
                bot.teleportTo(tx, ty, tz);
            }

            return true;
        } catch (Exception e) {
            AiBotMod.LOGGER.error("[FollowAction] 传送失败: {}", e.getMessage());
            return false;
        }
    }

    private LivingEntity findNearestPlayer() {
        return bot.findNearestPlayer();
    }

    @Override
    public String getName() {
        return "Follow";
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

    public LivingEntity getFollowTarget() {
        return followTarget;
    }
}
