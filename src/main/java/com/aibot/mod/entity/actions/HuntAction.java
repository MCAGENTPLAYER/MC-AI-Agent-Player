package com.aibot.mod.entity.actions;

import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.SimpleContainer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.List;

/**
 * 打猎动作 — 击杀附近指定类型的动物 + 手动拾取掉落物。
 * <p>
 * 设计贴合 AI 工作流：AI 先用 search_vision 找到动物坐标并 goto 到附近，
 * 再调用 hunt——所以搜索半径小（12格），专注击杀和收集。
 * <p>
 * 参数：targetType（动物类型，null=任意）；killCount（杀够 N 只后收集，0=杀到没动物为止）
 */
public class HuntAction implements BotAction {
    private final AiBotEntity bot;
    private BlockPos targetPos = null;
    private LivingEntity targetAnimal = null;
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";

    private final String targetType;   // null = 任意动物
    private final int killCount;       // 0 = 不限数量，直到没动物
    private int killedCount = 0;
    private int collectedCount = 0;

    private static final int HUNT_RANGE = 12;
    private int navStuckTicks = 0;
    private double lastNavDist = 0;
    private static final int NAV_TIMEOUT = 120;
    private static final double GIVE_UP_DIST_SQ = 128.0 * 128.0; // 追丢 12 格以上换目标

    // 拾取阶段
    private boolean collecting = false;
    private int collectTicks = 0;
    private static final int COLLECT_RANGE = 12;
    private static final int COLLECT_TIMEOUT = 200; // 10 秒

    public HuntAction(AiBotEntity bot) {
        this(bot, null, 0);
    }

    public HuntAction(AiBotEntity bot, String targetType, int killCount) {
        this.bot = bot;
        this.targetType = (targetType == null || targetType.isBlank()) ? null : targetType.trim().toLowerCase();
        this.killCount = Math.max(0, killCount);
    }

    @Override
    public String getName() { return "hunt"; }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        failReason = "";
        targetPos = null;
        targetAnimal = null;
        navStuckTicks = 0;
        lastNavDist = 0;
        killedCount = 0;
        collectedCount = 0;
        collecting = false;
        collectTicks = 0;

        LivingEntity animal = findNearestAnimal();
        if (animal == null) {
            failed = true;
            failReason = "附近没有动物";
            return false;
        }
        targetAnimal = animal;
        targetPos = animal.blockPosition();
        selectBestWeapon();
        return true;
    }

    @Override
    public boolean tick(AiBotEntity bot) {
        if (completed || failed) return true;

        // 已杀够数量 → 进入收集掉落物阶段
        if (killCount > 0 && killedCount >= killCount) {
            return tickCollectDrops(bot);
        }

        if (targetAnimal == null || !targetAnimal.isAlive()) {
            LivingEntity next = findNearestAnimal();
            if (next == null) {
                // 附近没有更多目标动物
                if (killCount > 0 && killedCount < killCount) {
                    failed = true;
                    failReason = "只杀了 " + killedCount + " 只，附近没有更多目标动物了";
                    return true;
                }
                collecting = true;
                return tickCollectDrops(bot);
            }
            targetAnimal = next;
        }
        // 每 tick 同步到动物当前位置（动物会移动，用实时坐标追）
        targetPos = targetAnimal.blockPosition();

        double distSq = bot.distanceToSqr(targetAnimal.getX(), targetAnimal.getY(), targetAnimal.getZ());

        if (distSq > 3.0 * 3.0) {
            if (distSq > GIVE_UP_DIST_SQ) {
                // 追丢（动物跑太远/跳崖），换一个目标而不是直接失败
                navStuckTicks = 0;
                lastNavDist = 0;
                targetAnimal = findNearestAnimal();
                if (targetAnimal == null) {
                    if (killCount > 0 && killedCount < killCount) {
                        failed = true;
                        failReason = "只杀了 " + killedCount + " 只，目标动物跑丢了";
                        return true;
                    }
                    collecting = true;
                    return tickCollectDrops(bot);
                }
                return false;
            }
            boolean started = bot.getNavigation().moveTo(
                targetAnimal.getX(), targetAnimal.getY(), targetAnimal.getZ(), 1.0D);
            if (!started) {
                navStuckTicks++;
                if (navStuckTicks > 20) {
                    // 无法寻路：换目标
                    navStuckTicks = 0;
                    lastNavDist = 0;
                    targetAnimal = findNearestAnimal();
                    if (targetAnimal == null) {
                        failed = true;
                        failReason = "无法到达动物位置";
                        return true;
                    }
                    return false;
                }
                return false;
            }
            if (distSq < lastNavDist - 0.1) {
                navStuckTicks = 0;
            } else {
                navStuckTicks++;
                if (navStuckTicks > NAV_TIMEOUT) {
                    // 追逐卡死：换目标
                    navStuckTicks = 0;
                    lastNavDist = 0;
                    targetAnimal = findNearestAnimal();
                    if (targetAnimal == null) {
                        failed = true;
                        failReason = "追逐超时，目标动物丢失";
                        return true;
                    }
                    return false;
                }
            }
            lastNavDist = distSq;
            return false;
        }

        this.bot.getNavigation().stop();
        this.bot.doHurtTarget(targetAnimal);
        this.bot.swing(InteractionHand.MAIN_HAND);

        if (!targetAnimal.isAlive()) {
            killedCount++;
            targetAnimal = null;
            targetPos = null;
            navStuckTicks = 0;
            lastNavDist = 0;
        }
        return false;
    }

    /** 收集掉落物阶段：走到物品旁手动捡进背包（Mob 不会自动拾取） */
    private boolean tickCollectDrops(AiBotEntity bot) {
        collecting = true;
        collectTicks++;
        if (collectTicks > COLLECT_TIMEOUT) {
            completed = true;
            return true;
        }

        ItemEntity nearest = findNearestDrop();
        if (nearest == null) {
            completed = true;
            return true;
        }

        double distSq = bot.distanceToSqr(nearest.position());
        if (distSq > 2.0 * 2.0) {
            boolean started = bot.getNavigation().moveTo(nearest, 1.0D);
            if (!started) {
                // 无法导航到该物品，跳过
                ignoreDrop(nearest);
            }
            return false;
        }
        // 到达物品旁：手动捡进背包
        collectDrop(nearest);
        return false;
    }

    /** 把掉落物物品塞进背包，成功则销毁实体 */
    private void collectDrop(ItemEntity item) {
        ItemStack stack = item.getItem();
        ItemStack remaining = stack.copy();
        for (int j = 0; j < bot.getInventory().getContainerSize() && !remaining.isEmpty(); j++) {
            ItemStack slot = bot.getInventory().getItem(j);
            if (slot.isEmpty()) {
                bot.getInventory().setItem(j, remaining.copy());
                remaining.setCount(0);
            } else if (ItemStack.isSameItemSameTags(slot, remaining)) {
                int space = slot.getMaxStackSize() - slot.getCount();
                if (space > 0) {
                    int add = Math.min(space, remaining.getCount());
                    slot.grow(add);
                    remaining.shrink(add);
                }
            }
        }
        if (remaining.isEmpty()) {
            item.discard();
            collectedCount++;
        } else {
            // 背包放不下，忽略该物品
            ignoreDrop(item);
        }
    }

    private final java.util.Set<BlockPos> ignoredDrops = new java.util.HashSet<>();

    private ItemEntity findNearestDrop() {
        List<ItemEntity> items = bot.level().getEntitiesOfClass(ItemEntity.class,
                new AABB(bot.blockPosition()).inflate(COLLECT_RANGE, 6.0D, COLLECT_RANGE));
        ItemEntity nearest = null;
        double minDist = Double.MAX_VALUE;
        for (ItemEntity item : items) {
            if (item.isRemoved()) continue;
            if (ignoredDrops.contains(item.blockPosition())) continue;
            double dist = bot.distanceToSqr(item.position());
            if (dist < minDist) {
                minDist = dist;
                nearest = item;
            }
        }
        return nearest;
    }

    private void ignoreDrop(ItemEntity item) {
        ignoredDrops.add(item.blockPosition());
        if (ignoredDrops.size() > 50) ignoredDrops.clear();
    }

    @Override
    public void stop(AiBotEntity bot) {
        this.bot.getNavigation().stop();
    }

    @Override
    public boolean isCompleted() { return completed; }
    @Override
    public boolean isFailed() { return failed; }
    @Override
    public String getFailReason() { return failReason; }

    public int getKilledCount() { return killedCount; }
    public int getCollectedCount() { return collectedCount; }

    private LivingEntity findNearestAnimal() {
        List<Animal> animals = bot.level().getEntitiesOfClass(Animal.class,
                bot.getBoundingBox().inflate(HUNT_RANGE),
                e -> e.isAlive() && matchesTarget(e));
        LivingEntity nearest = null;
        double minDist = Double.MAX_VALUE;
        for (Animal animal : animals) {
            double dist = bot.distanceToSqr(animal);
            if (dist < minDist) {
                minDist = dist;
                nearest = animal;
            }
        }
        return nearest;
    }

    /** 目标类型过滤：targetType 为 null 时匹配任意动物 */
    private boolean matchesTarget(Animal animal) {
        if (targetType == null) return true;
        ResourceLocation typeId = ForgeRegistries.ENTITY_TYPES.getKey(animal.getType());
        if (typeId == null) return false;
        return typeId.getPath().equalsIgnoreCase(targetType)
                || typeId.toString().equalsIgnoreCase(targetType);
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
}
