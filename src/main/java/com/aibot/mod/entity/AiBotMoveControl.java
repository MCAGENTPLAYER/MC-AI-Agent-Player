package com.aibot.mod.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.ai.control.MoveControl;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 自定义移动控制：接管 bot 在水中（水/岩浆）的移动。
 *
 * 陆生生物默认的 GroundBasedMoveControl 在水中速度只有 0.02、跳跃触发条件苛刻，
 * 导致 bot 走进 1 格深的水就上不了岸。这里在水里完全接管，按深浅分两种模式：
 *
 * 浅水（水 <= 2 格深，脚能触底）：
 * - 当陆地走，水平推进速度与陆地相当
 * - 触底周期性起跳、被岸/方块挡住时强制跳：冲出浅水、跳上 1 格高的岸边
 * - 不持续上浮（否则 bot 悬在水面无法触底，永远上不了岸）
 *
 * 深水（水 > 2 格深）：
 * - 朝导航目标水平推进
 * - 持续上浮，头部露出水面，不会沉底溺死
 */
public class AiBotMoveControl extends MoveControl {
    private final AiBotEntity bot;
    private static final float WATER_SPEED = 0.7F;

    public AiBotMoveControl(AiBotEntity bot) {
        super(bot);
        this.bot = bot;
    }

    /**
     * 浅水判定：看头部位置是否在水下。
     * 头部在水面之上 → 浅水（1 格浅水、站水底头能露出），当陆地走 + 起跳上岸；
     * 头部在水下 → 深水，需要持续上浮游泳（相当于玩家按住空格）。
     */
    private boolean isShallowWater() {
        double headY = this.bot.getY() + this.bot.getBbHeight() - 0.1;
        BlockPos headPos = BlockPos.containing(this.bot.getX(), headY, this.bot.getZ());
        return !this.bot.level().getBlockState(headPos).getFluidState().is(FluidTags.WATER);
    }

    @Override
    public void tick() {
        if (!this.bot.isInWater()) {
            super.tick();   // 陆地：走原版逻辑
            return;
        }

        boolean shallow = this.isShallowWater();

        // 没有导航目标：浅水保持站立；深水只上浮漂浮，不胡乱游动
        if (this.operation != Operation.MOVE_TO) {
            if (!shallow && this.bot.getFluidHeight(FluidTags.WATER) > this.bot.getFluidJumpThreshold()) {
                this.bot.setDeltaMovement(this.bot.getDeltaMovement().x, 0.1, this.bot.getDeltaMovement().z);
            }
            return;
        }

        double dx = this.getWantedX() - this.bot.getX();
        double dz = this.getWantedZ() - this.bot.getZ();
        double distSq = dx * dx + dz * dz;
        if (distSq < 2.5000003E-7F) return;

        // 朝向目标方向
        float yRot = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
        this.bot.setYRot(this.rotlerp(this.bot.getYRot(), yRot, 90.0F));
        this.bot.setYHeadRot(this.bot.getYRot());

        if (shallow) {
            // ===== 浅水：当陆地走，积极起跳冲出水面/跳上岸 =====
            this.bot.setZza(1.0F);
            this.bot.setSpeed(WATER_SPEED);

            boolean blocked = this.bot.horizontalCollision;   // 前方被岸边/方块挡住
            boolean grounded = this.bot.onGround();           // 触底可起跳

            if (blocked) {
                // 被岸挡住：强制跳（力度比普通跳大，确保能跳上 1 格岸）
                if (this.bot.getDeltaMovement().y <= 0.05 && this.bot.getRandom().nextInt(2) == 0) {
                    this.bot.setDeltaMovement(this.bot.getDeltaMovement().x, 0.5, this.bot.getDeltaMovement().z);
                }
            } else if (grounded && this.bot.getRandom().nextInt(4) == 0) {
                // 触底周期跳，避免爬坡/上坎时卡住
                this.bot.jumpInWater();
            }
        } else {
            // ===== 深水：水平推进 + 持续上浮 =====
            this.bot.setZza(1.0F);
            this.bot.setSpeed(WATER_SPEED);

            if (this.bot.getFluidHeight(FluidTags.WATER) > this.bot.getFluidJumpThreshold()) {
                this.bot.setDeltaMovement(this.bot.getDeltaMovement().add(0.0, 0.15, 0.0));
            } else if (this.bot.getDeltaMovement().y < -0.15) {
                this.bot.setDeltaMovement(this.bot.getDeltaMovement().x,
                        this.bot.getDeltaMovement().y * 0.6, this.bot.getDeltaMovement().z);
            }

            // 深水中触底（游到浅滩）也跳，帮助脱困
            if (this.bot.onGround() && this.bot.getRandom().nextInt(6) == 0) {
                this.bot.jumpInWater();
            }
        }
    }
}
