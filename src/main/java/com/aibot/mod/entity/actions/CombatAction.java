package com.aibot.mod.entity.actions;

import com.aibot.mod.AiBotMod;
import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;

import java.util.*;

public class CombatAction implements BotAction {
    private final AiBotEntity bot;
    private LivingEntity target = null;
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";

    // 状态机
    private enum State { SCANNING, APPROACHING, ATTACKING, FLEEING, EATING, GOING_HOME }
    private State state = State.SCANNING;

    // 参数
    private static final int SCAN_RANGE = 32;
    private final int maxAttacks;
    private int killCount = 0;
    private static final double HEALTH_FLEE_RATIO = 0.30;
    private static final double HEALTH_SAFE_RATIO = 0.80;

    // 导航
    private int navStuckTicks = 0;
    private double lastNavDist = 0;
    private static final int NAV_TIMEOUT = 100;

    // 攻击冷却
    private int attackCooldown = 0;
    private static final int ATTACK_COOLDOWN_TICKS = 10;

    // 回家相关
    private BlockPos bedPos = null;

    // 失败目标冷却（UUID → 剩余 tick）
    private final Map<UUID, Integer> failedTargetCooldowns = new HashMap<>();

    public CombatAction(AiBotEntity bot) {
        this.bot = bot;
        this.maxAttacks = 27;
    }

    public CombatAction(AiBotEntity bot, int maxAttacks) {
        this.bot = bot;
        this.maxAttacks = maxAttacks;
    }

    @Override
    public String getName() { return "combat"; }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        failReason = "";
        target = null;
        state = State.SCANNING;
        killCount = 0;
        navStuckTicks = 0;
        lastNavDist = 0;
        attackCooldown = 0;
        bedPos = null;
        failedTargetCooldowns.clear();
        selectBestWeapon();
        return true;
    }

    @Override
    public boolean tick(AiBotEntity bot) {
        if (completed || failed) return true;
        if (attackCooldown > 0) attackCooldown--;

        // 清理过期的冷却目标
        failedTargetCooldowns.entrySet().removeIf(e -> e.getValue() <= 1);
        failedTargetCooldowns.replaceAll((k, v) -> v - 1);

        // === 血量管理 ===
        float health = bot.getHealth();
        float maxHealth = bot.getMaxHealth();
        float healthRatio = health / maxHealth;

        if (healthRatio < HEALTH_FLEE_RATIO && state != State.GOING_HOME) {
            if (state != State.FLEEING && state != State.EATING) {
                state = State.FLEEING;
                bot.getNavigation().stop();
            }
        }

        switch (state) {
            case FLEEING -> { return handleFlee(healthRatio); }
            case EATING -> { return handleEat(healthRatio); }
            case GOING_HOME -> { return handleGoHome(); }
            case SCANNING -> {
                LivingEntity mob = findNearestHostileMob();
                if (mob == null) {
                    completed = true;
                    return true;
                }
                target = mob;
                state = State.APPROACHING;
                return false;
            }
            case APPROACHING -> {
                if (target == null || !target.isAlive()) {
                    state = State.SCANNING;
                    target = null;
                    return false;
                }
                return handleApproach();
            }
            case ATTACKING -> {
                if (target == null || !target.isAlive()) {
                    killCount++;
                    state = State.SCANNING;
                    target = null;
                    if (killCount >= maxAttacks) {
                        completed = true;
                        return true;
                    }
                    return false;
                }
                return handleAttack();
            }
        }
        return false;
    }

    // ===== 逃跑 =====
    private boolean handleFlee(float healthRatio) {
        if (target != null) {
            double dx = bot.getX() - target.getX();
            double dz = bot.getZ() - target.getZ();
            double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 0) {
                BlockPos fleePos = bot.blockPosition().offset(
                    (int)(dx / len * 10 + (Math.random() - 0.5) * 5),
                    0,
                    (int)(dz / len * 10 + (Math.random() - 0.5) * 5));
                bot.getNavigation().moveTo(fleePos.getX(), fleePos.getY(), fleePos.getZ(), 1.2D);
            }
        }

        boolean hasFood = hasFoodInInventory();
        if (hasFood) {
            state = State.EATING;
            bot.setStatus("Low health, eating to heal...");
        } else {
            state = State.GOING_HOME;
            bot.setStatus("No food, going home...");
        }
        return false;
    }

    // ===== 进食回血 =====
    private boolean handleEat(float healthRatio) {
        if (target != null && target.isAlive()) {
            double distSq = bot.distanceToSqr(target);
            if (distSq < 8.0 * 8.0) {
                double dx = bot.getX() - target.getX();
                double dz = bot.getZ() - target.getZ();
                double len = Math.sqrt(dx * dx + dz * dz);
                if (len > 0) {
                    BlockPos fleePos = bot.blockPosition().offset(
                        (int)(dx / len * 8), 0, (int)(dz / len * 8));
                    bot.getNavigation().moveTo(fleePos.getX(), fleePos.getY(), fleePos.getZ(), 1.2D);
                }
                return false;
            }
        }

        bot.getNavigation().stop();
        if (bot.eatFood()) {
            bot.setStatus("Ate food to heal");
        }

        float newHealth = bot.getHealth();
        float newMaxHealth = bot.getMaxHealth();
        if (newHealth / newMaxHealth >= HEALTH_SAFE_RATIO) {
            state = State.SCANNING;
            bot.setStatus("Healed up, back to combat!");
            selectBestWeapon();
            return false;
        }

        if (hasFoodInInventory()) {
            return false;
        }

        state = State.GOING_HOME;
        bot.setStatus("No food left, going home...");
        return false;
    }

    // ===== 回家 =====
    private boolean handleGoHome() {
        if (bedPos == null) {
            bedPos = findNearestBed();
            if (bedPos == null) {
                if (bot.getHomePos() != null) {
                    bedPos = bot.getHomePos();
                } else {
                    failed = true;
                    failReason = "No bed or home found";
                    return true;
                }
            }
        }

        BlockState bedState = bot.level().getBlockState(bedPos);
        if (!bedState.is(BlockTags.BEDS)) {
            bedPos = findNearestBed();
            if (bedPos == null) {
                failed = true;
                failReason = "Bed destroyed, no bed found";
                return true;
            }
        }

        double dist = bot.distanceToSqr(bedPos.getX() + 0.5, bedPos.getY() + 0.5, bedPos.getZ() + 0.5);
        if (dist > 2.5 * 2.5) {
            boolean started = bot.getNavigation().moveTo(bedPos.getX() + 0.5, bedPos.getY(), bedPos.getZ() + 0.5, 1.0D);
            if (!started) {
                navStuckTicks++;
                if (navStuckTicks > 20) { bedPos = null; navStuckTicks = 0; }
                return false;
            }
            if (dist < lastNavDist - 0.1) { navStuckTicks = 0; }
            else { navStuckTicks++; if (navStuckTicks > NAV_TIMEOUT) { bedPos = null; navStuckTicks = 0; } }
            lastNavDist = dist;
            bot.setStatus("Going home to sleep...");
            return false;
        }

        navStuckTicks = 0;
        bot.getNavigation().stop();
        if (bot.isSleeping()) {
            if (bot.level().isDay()) {
                bot.stopSleeping();
                bot.setStatus("Good morning! Back to combat!");
                state = State.SCANNING;
                selectBestWeapon();
                return false;
            }
            return false;
        }

        bot.startSleeping(bedPos);
        bot.setStatus("Sleeping... Zzz (healing)");
        return false;
    }

    // ===== 接近目标 =====
    private boolean handleApproach() {
        if (target == null) { state = State.SCANNING; return false; }

        double distSq = bot.distanceToSqr(target);
        if (distSq <= 3.0 * 3.0) {
            bot.getNavigation().stop();
            state = State.ATTACKING;
            return false;
        }

        if (distSq > 64.0 * 64.0) {
            // 太远，放入冷却
            addFailedTarget(target.getUUID());
            state = State.SCANNING;
            target = null;
            return false;
        }

        boolean started = bot.getNavigation().moveTo(target, 1.2D);
        if (!started) {
            navStuckTicks++;
            if (navStuckTicks > 20) {
                // 导航失败 → 加入冷却，下次扫描跳过它
                addFailedTarget(target.getUUID());
                state = State.SCANNING;
                target = null;
                navStuckTicks = 0;
            }
            return false;
        }

        if (distSq < lastNavDist - 0.1) { navStuckTicks = 0; }
        else { navStuckTicks++; if (navStuckTicks > NAV_TIMEOUT) {
            addFailedTarget(target.getUUID());
            state = State.SCANNING;
            target = null;
            navStuckTicks = 0;
        }}
        lastNavDist = distSq;

        bot.setStatus("Approaching " + target.getName().getString());
        return false;
    }

    // ===== 攻击 =====
    private boolean handleAttack() {
        if (target == null || !target.isAlive()) {
            killCount++;
            state = State.SCANNING;
            target = null;
            if (killCount >= maxAttacks) {
                completed = true;
                return true;
            }
            return false;
        }

        float healthRatio = bot.getHealth() / bot.getMaxHealth();
        if (healthRatio < HEALTH_FLEE_RATIO) {
            state = State.FLEEING;
            bot.getNavigation().stop();
            return false;
        }

        double distSq = bot.distanceToSqr(target);
        if (distSq > 4.0 * 4.0) {
            state = State.APPROACHING;
            return false;
        }

        if (attackCooldown > 0) return false;

        bot.getLookControl().setLookAt(target, 30.0F, 30.0F);
        bot.doHurtTarget(target);
        bot.swing(InteractionHand.MAIN_HAND);
        attackCooldown = ATTACK_COOLDOWN_TICKS;

        bot.setStatus("Attacked " + target.getName().getString());
        return false;
    }

    // ===== 工具方法 =====

    /** 将导航失败的目标加入冷却，防止立刻重新锁定 */
    private void addFailedTarget(UUID uuid) {
        failedTargetCooldowns.put(uuid, 200); // 冷却 200 tick = 10 秒
    }

    /** 判断怪物是否在地表（不在墙里/地下），可被寻路到达 */
    private boolean isMonsterReachable(Monster mob) {
        if (mob == null || !mob.isAlive()) return false;

        BlockPos mobPos = mob.blockPosition();

        // 检查怪物身体位置（脚 + 头）是否都不在实心方块内
        BlockState feetBlock = bot.level().getBlockState(mobPos);
        BlockState bodyBlock = bot.level().getBlockState(mobPos.above());

        boolean feetInSolid = feetBlock.isSolid();
        boolean bodyInSolid = bodyBlock.isSolid();

        // 如果怪物身体卡在实心方块里 → 说明在地下/墙里，不可达
        if (feetInSolid && bodyInSolid) return false;

        // 如果怪物身体绝大部分在实心方块中 → 地下
        int solidCount = 0;
        for (int dy = 0; dy <= 2; dy++) {
            if (bot.level().getBlockState(mobPos.above(dy)).isSolid()) solidCount++;
        }
        if (solidCount >= 2) return false;

        return true;
    }

    /** 寻找最近的在地表的敌对生物 */
    private LivingEntity findNearestHostileMob() {
        List<Monster> mobs = bot.level().getEntitiesOfClass(Monster.class,
                bot.getBoundingBox().inflate(SCAN_RANGE),
                e -> e.isAlive() && e instanceof Mob);

        LivingEntity nearest = null;
        double minDist = Double.MAX_VALUE;

        for (Monster mob : mobs) {
            // 跳过幻翼
            if (mob.getType().getDescriptionId().contains("phantom")) continue;

            // 跳过冷却中的目标（之前导航失败过）
            if (failedTargetCooldowns.containsKey(mob.getUUID())) continue;

            // 跳过地下的怪物（卡在实心方块里的）
            if (!isMonsterReachable(mob)) continue;

            double dist = bot.distanceToSqr(mob);
            if (dist < minDist) {
                minDist = dist;
                nearest = mob;
            }
        }
        return nearest;
    }

    private boolean hasFoodInInventory() {
        SimpleContainer inv = bot.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.getItem().isEdible()) {
                return true;
            }
        }
        return false;
    }

    private BlockPos findNearestBed() {
        BlockPos botPos = bot.blockPosition();
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        int range = 32;

        for (int dx = -range; dx <= range; dx++) {
            for (int dy = -5; dy <= 5; dy++) {
                for (int dz = -range; dz <= range; dz++) {
                    BlockPos pos = botPos.offset(dx, dy, dz);
                    BlockState bs = bot.level().getBlockState(pos);
                    if (bs.is(BlockTags.BEDS)) {
                        double dist = pos.distSqr(botPos);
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

    private void selectBestWeapon() {
        SimpleContainer inv = bot.getInventory();
        int selectedSlot = bot.getSelectedSlot();
        int bestSlot = -1;
        double bestDamage = 1.0;

        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            double dmg = getAttackDamage(stack);
            if (dmg > bestDamage) {
                bestDamage = dmg;
                bestSlot = i;
            }
        }
        if (bestSlot < 0) return;

        if (bestSlot > 8) {
            ItemStack weapon = inv.getItem(bestSlot);
            ItemStack current = inv.getItem(selectedSlot);
            inv.setItem(bestSlot, current);
            inv.setItem(selectedSlot, weapon);
        }
        bot.setItemSlot(EquipmentSlot.MAINHAND, inv.getItem(selectedSlot).copy());
    }

    private double getAttackDamage(ItemStack stack) {
        var attribs = stack.getAttributeModifiers(EquipmentSlot.MAINHAND);
        for (var entry : attribs.entries()) {
            if (entry.getKey() == Attributes.ATTACK_DAMAGE) {
                return entry.getValue().getAmount();
            }
        }
        return 1.0;
    }

    @Override
    public void stop(AiBotEntity bot) {
        completed = true;
        bot.getNavigation().stop();
    }

    @Override
    public boolean isCompleted() { return completed; }
    @Override
    public boolean isFailed() { return failed; }
    @Override
    public String getFailReason() { return failReason; }
}
