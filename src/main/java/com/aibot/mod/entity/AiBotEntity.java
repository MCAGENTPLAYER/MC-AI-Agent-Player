package com.aibot.mod.entity;

import com.aibot.mod.AiBotMod;
import com.aibot.mod.Config;
import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.actions.ActionCoordinator;
import com.aibot.mod.entity.actions.BuildAction;
import com.aibot.mod.entity.actions.ChopTreeAction;
import com.aibot.mod.entity.actions.MineOreAction;
import com.aibot.mod.entity.actions.MineStoneAction;
import com.aibot.mod.entity.actions.FarmAction;
import com.aibot.mod.entity.actions.SleepAction;
import com.aibot.mod.entity.actions.FollowAction;
import com.aibot.mod.entity.actions.GotoAction;
import com.aibot.mod.entity.actions.HuntAction;
import com.aibot.mod.entity.actions.MineDigAction;
import com.aibot.mod.entity.actions.CombatAction;
import com.aibot.mod.entity.actions.InteractAction;
import com.aibot.mod.entity.actions.PlaceBlockAction;
import com.aibot.mod.entity.actions.FurnaceAction;
import com.aibot.mod.entity.actions.ContainerAction;
import com.aibot.mod.task.BaseTask;
import com.aibot.mod.inventory.InfiniteInventory;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.OpenDoorGoal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FarmBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.IPlantable;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.item.Item;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.registries.ForgeRegistries;
import com.google.gson.Gson;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

public class AiBotEntity extends PathfinderMob {
    private static final EntityDataAccessor<String> DATA_STATUS =
            SynchedEntityData.defineId(AiBotEntity.class, EntityDataSerializers.STRING);

    private static final int DEFAULT_MAX_CHOP = 27;
    private static final int DEFAULT_MAX_MINE = 64;

    // ===== 真实饥饿系统（PathfinderMob 无 FoodData，自定义，参照玩家机制简化） =====
    private int hunger = 20;                 // 饥饿值 0-20
    private float saturation = 5.0f;         // 饱和度 0-20，先耗饱和再耗饥饿
    private int foodTickCounter = 0;         // 饥饿衰减计时
    private int starveTickCounter = 0;       // 饥饿掉血计时
    private int regenTickCounter = 0;        // 吃饱回血计时

    private final SimpleContainer inventory = new SimpleContainer(36);
    private int selectedSlot = 0;                           // 当前选中的快捷栏格子 (0-8)，控制主手显示
    private LivingEntity followTarget = null;               // 跟随目标玩家

    // ===== 本地引擎任务系统 =====
    private static final java.util.concurrent.ConcurrentHashMap<Integer, com.aibot.mod.task.BaseTask> pendingTasks = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Integer, String> pendingCommands = new java.util.concurrent.ConcurrentHashMap<>();
    private com.aibot.mod.task.BaseTask currentTask = null;

    // ===== 行为模式 =====
    private boolean homeMode = false;
    private BlockPos homePos = null;
    private static final int HOME_RADIUS = 48;

    // ===== 矿机模式 =====
    private boolean minerMode = false;
    private InfiniteInventory minerInventory = null;

    // === 玩家绑定 ===
    private String ownerUuid = null;
    private String ownerName = null;

    // === 注视玩家 ===
    private int lookAtPlayerTimer = 0;
    private int lookAtPlayerCooldown = 0;

    // === 动作总控 ===
    public final ActionCoordinator coordinator = new ActionCoordinator();

    /** 游戏事件上报器（BotController 注入：死亡等即时事件直接推给 aicore-lite，不等轮询） */
    public static java.util.function.Consumer<java.util.Map<String, Object>> gameEventSender;

    // ===== 状态管理 =====

    /** 复活后无敌剩余 tick（避免复活在水里立刻再溺死，形成抽搐死循环） */
    private int respawnInvulnTicks = 0;
    /** 死亡后等待复活倒计时（ticks）：死亡动画完整播放完再复活，避免抽搐感 */
    private int respawnDelayTicks = 0;
    /** 死亡时计算的复活点（有家 → 家；无家 → 死亡位置） */
    private BlockPos pendingRespawnPos = null;

    public AiBotEntity(EntityType<? extends PathfinderMob> pEntityType, Level pLevel) {
        super(pEntityType, pLevel);
        // 自定义移动控制：水中接管（游泳/上浮/跳上岸），替换陆生默认的弱水中行为
        this.moveControl = new AiBotMoveControl(this);
    }

    /** 水中主动跳跃（AiBotMoveControl 调用）：jumpFromGround 是 protected，这里开公共口 */
    public void jumpInWater() {
        this.jumpFromGround();
    }

    @Override
    public void onAddedToWorld() {
        super.onAddedToWorld();
        if (!this.level().isClientSide) {
            initCoordinator();
            // 允许游泳浮水：AI 掉水里会浮到水面，不会沉底溺死
            if (this.getNavigation() instanceof GroundPathNavigation gpn) {
                gpn.setCanFloat(true);
            }
        }
    }

    private void initCoordinator() {
        // 注册所有动作工具
        coordinator.register("chop", (bot, args) -> {
            int count = DEFAULT_MAX_CHOP;
            if (args.length >= 1) try { count = Integer.parseInt(args[0]); } catch (NumberFormatException ignored) {}
            return new ChopTreeAction(bot, count);
        });
        // 矿洞露头矿采掘：不挖矿道，扫描视野内露出的矿石挖取（适合 AI 找坐标→过去→挖）
        coordinator.register("mine_ore", (bot, args) -> {
            int count = DEFAULT_MAX_MINE;
            if (args.length >= 1) try { count = Integer.parseInt(args[0]); } catch (NumberFormatException ignored) {}
            return new MineOreAction(bot, count);
        });
        // 露天挖石头：扫描视野内露出的石头挖取（不透视、不穿墙挖）
        coordinator.register("mine_stone", (bot, args) -> {
            int count = 3;
            if (args.length >= 1) try { count = Integer.parseInt(args[0]); } catch (NumberFormatException ignored) {}
            return new MineStoneAction(bot, count);
        });
        // 定点挖掘（零散获取）：args[0]=方块名, args[1]=数量
        coordinator.register("mine_dig", (bot, args) -> {
            if (args.length < 1) return null;
            int count = 1;
            if (args.length >= 2) try { count = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
            return new MineDigAction(bot, args[0], count);
        });
        coordinator.register("farm", (bot, args) -> {
            String mode = "all";
            String seed = null;
            int maxPlant = 0;
            String crop = null;
            if (args.length >= 1 && !args[0].isEmpty()) mode = args[0];
            if (args.length >= 2 && !args[1].isEmpty()) seed = args[1];
            if (args.length >= 3) try { maxPlant = Integer.parseInt(args[2]); } catch (NumberFormatException ignored) {}
            if (args.length >= 4 && !args[3].isEmpty()) crop = args[3];
            return new FarmAction(bot, mode, seed, maxPlant, crop);
        });
        coordinator.register("sleep", (bot, args) -> new SleepAction(bot));
        coordinator.register("follow", (bot, args) -> new FollowAction(bot));
        coordinator.register("goto", (bot, args) -> {
            if (args.length >= 3) {
                try {
                    int x = Integer.parseInt(args[0]);
                    int y = Integer.parseInt(args[1]);
                    int z = Integer.parseInt(args[2]);
                    return new GotoAction(bot, new BlockPos(x, y, z));
                } catch (NumberFormatException ignored) {}
            }
            return null;
        });
        coordinator.register("hunt", (bot, args) -> {
            String targetType = args.length >= 1 ? args[0] : null;
            int killCount = 0;
            if (args.length >= 2) try { killCount = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
            return new HuntAction(bot, targetType, killCount);
        });
        coordinator.register("combat", (bot, args) -> new CombatAction(bot));
        coordinator.register("interact", (bot, args) -> {
            String target = args.length >= 1 ? args[0] : "";
            String item = args.length >= 2 ? args[1] : null;
            return new InteractAction(bot, target, item);
        });
        
        // P0 新增动作
        coordinator.register("place_block", (bot, args) -> {
            if (args.length >= 4) {
                try {
                    String blockName = args[0];
                    int x = Integer.parseInt(args[1]);
                    int y = Integer.parseInt(args[2]);
                    int z = Integer.parseInt(args[3]);
                    return new PlaceBlockAction(bot, blockName, new BlockPos(x, y, z));
                } catch (NumberFormatException ignored) {}
            }
            return null;
        });
        
        coordinator.register("furnace", (bot, args) -> {
            if (args.length >= 2) {
                String inputItem = args[0];
                String fuelItem = args[1];
                int count = 1;
                if (args.length >= 3) {
                    try { count = Integer.parseInt(args[2]); } catch (NumberFormatException ignored) {}
                }
                return new FurnaceAction(bot, inputItem, fuelItem, count);
            }
            return null;
        });
        
        coordinator.register("container", (bot, args) -> {
            if (args.length >= 1) {
                String operation = args[0]; // "store" or "retrieve"
                String itemName = args.length >= 2 ? args[1] : null;
                int count = 1;
                if (args.length >= 3) {
                    try { count = Integer.parseInt(args[2]); } catch (NumberFormatException ignored) {}
                }
                return new ContainerAction(bot, operation, itemName, count);
            }
            return null;
        });
        
        // 建筑蓝图：每个 args 元素为 "blockName x y z"，按顺序放置
        coordinator.register("build", (bot, args) -> {
            java.util.List<BuildAction.PlaceTarget> targets = new java.util.ArrayList<>();
            for (String arg : args) {
                String[] parts = arg.trim().split("\\s+");
                if (parts.length < 4) continue;
                String block = parts[0];
                try {
                    int x = Integer.parseInt(parts[1]);
                    int y = Integer.parseInt(parts[2]);
                    int z = Integer.parseInt(parts[3]);
                    targets.add(new BuildAction.PlaceTarget(block, new BlockPos(x, y, z)));
                } catch (NumberFormatException ignored) {}
            }
            if (targets.isEmpty()) return null;
            return new BuildAction(bot, targets);
        });
    }

    public static AttributeSupplier.Builder createAttributes() {
        return Mob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 20.0D)
                .add(Attributes.MOVEMENT_SPEED, 0.7D)
                .add(Attributes.ATTACK_DAMAGE, 1.0D)
                .add(Attributes.FOLLOW_RANGE, 64.0D);
    }

    @Override
    protected void defineSynchedData() {
        super.defineSynchedData();
        this.entityData.define(DATA_STATUS, "Idle");
    }

    /** 防止玩家远离时自然清除 */
    @Override
    public boolean removeWhenFarAway(double distance) {
        return false;
    }

    @Override
    protected void registerGoals() {
        this.goalSelector.addGoal(0, new OpenDoorGoal(this, true));
        this.goalSelector.addGoal(1, new AiBotActionGoal(this));
        this.goalSelector.addGoal(2, new AiBotPickupGoal(this));
        this.goalSelector.addGoal(3, new AiBotWanderGoal(this));
    }

    @Override
    public InteractionResult interactAt(Player pPlayer, Vec3 pVec3, InteractionHand pHand) {
        if (pPlayer instanceof ServerPlayer serverPlayer) {
            net.minecraftforge.network.NetworkHooks.openScreen(serverPlayer, new AiBotMenuProvider(this), buf -> buf.writeInt(this.getId()));
        }
        return InteractionResult.SUCCESS;
    }

    /** 主动注视附近的玩家，类似村民行为 */
    @Override
    public void customServerAiStep() {
        super.customServerAiStep();

        if (lookAtPlayerCooldown > 0) {
            lookAtPlayerCooldown--;
            return;
        }

        Player nearest = this.level().getNearestPlayer(this, 3.0D);
        if (nearest != null && nearest.isAlive()) {
            this.getLookControl().setLookAt(nearest, 30.0F, 30.0F);

            if (lookAtPlayerTimer <= 0) {
                lookAtPlayerTimer = 20 + this.random.nextInt(40); // 1~3 秒（20~60 ticks）
            }

            lookAtPlayerTimer--;
            if (lookAtPlayerTimer <= 0) {
                lookAtPlayerCooldown = 100 + this.random.nextInt(500); // 5~30 秒冷却
            }
        } else {
            lookAtPlayerTimer = 0;
        }
    }

    public SimpleContainer getInventory() {
        return inventory;
    }

    public int getSelectedSlot() { return selectedSlot; }

    /** 切换快捷栏选中格 (0-8)，主手自动同步 */
    public void setSelectedSlot(int slot) {
        if (slot >= 0 && slot < 9) {
            this.selectedSlot = slot;
        }
    }

    /** 同步主手显示 = 当前选中快捷栏物品 */
    private void syncSelectedSlot() {
        ItemStack held = inventory.getItem(selectedSlot);
        this.setItemSlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND, held.isEmpty() ? ItemStack.EMPTY : held.copy());
    }

    @Override
    public void tick() {
        super.tick();
        // 客户端：服务端已复活（血量>0）但客户端的死亡状态/动画帧没有重置机制
        // （原版不存在"死亡后复活"），dead 标志是粘性的、deathTime 只增不减，
        // 不手动恢复就会一直侧躺 + 模型红色移动。
        // isDeadOrDying() 只看血量：死亡期间（health<=0）保持动画，复活后（health>0）恢复。
        if (this.level().isClientSide && !this.isDeadOrDying()) {
            if (this.dead || this.deathTime > 0) {
                this.dead = false;
                this.deathTime = 0;
            }
            if (this.hurtTime > 0) {
                this.hurtTime = 0;
                this.hurtDuration = 0;
            }
        }
    }

    @Override
    public void aiStep() {
        super.aiStep();
        if (!this.level().isClientSide) {
            // 死亡等待复活：5 秒倒计时，期间只播死亡动画，不执行其他行为
            if (this.dead) {
                if (respawnDelayTicks > 0) {
                    respawnDelayTicks--;
                    if (respawnDelayTicks == 0 && pendingRespawnPos != null) {
                        respawnAfterDeath(pendingRespawnPos);
                    }
                }
                return;
            }

            tickHunger();

            com.aibot.mod.AiBotMod.LOGGER.debug("[Entity] aiStep running, tickCount={}, hasTask={}, pendingTask={}",
                this.tickCount, currentTask != null, pendingTasks.containsKey(this.getId()));
            pickUpItemsNearby();

            // 复活无敌倒计时（到期自动关闭，防止 AI 永久无敌）
            if (respawnInvulnTicks > 0) {
                respawnInvulnTicks--;
                if (respawnInvulnTicks == 0) {
                    this.setInvulnerable(false);
                }
            }

            if (this.tickCount % 40 == 0) {
                autoEquip();
            }

            // 处理内部命令（由工具通过 sendCommand 发送）
            String cmd = pendingCommands.remove(this.getId());
            if (cmd != null) {
                handleInternalCommand(cmd);
            }

            // 处理引擎任务（由工具通过 setTask 发送）
            BaseTask pending = pendingTasks.remove(this.getId());
            if (pending != null) {
                com.aibot.mod.AiBotMod.LOGGER.info("[Entity] Task picked up: {}", pending.getName());
                if (currentTask != null && !currentTask.isDone()) {
                    // 旧任务被新任务打断：回执 CANCELLED 终态（防止后端永久等待超时）
                    ConversationLogger.logBotCommand("打断当前任务: " + currentTask.getName());
                    currentTask.cancel("被新任务打断: " + pending.getName());
                }
                coordinator.stop(this);
                currentTask = pending;
                ConversationLogger.logBotCommand("引擎任务开始: " + currentTask.getName());
            }
            
            // 处理暂停任务的恢复检测
            if (currentTask != null && currentTask.isPaused()) {
                // 检查是否可以恢复（威胁已清除）
                if (currentTask.canResumeTask(this)) {
                    // 停止战斗动作
                    coordinator.stop(this);
                    // 恢复原任务
                    currentTask.resumeTask(this);
                    ConversationLogger.logBotCommand("Task 恢复: " + currentTask.getName());
                } else {
                    // 威胁还在，继续战斗
                    if (coordinator.isIdle()) {
                        // 战斗动作结束了，重新启动
                        coordinator.start("combat", new String[]{}, this);
                    }
                    // tick战斗动作
                    coordinator.tick(this);
                    return;
                }
            }
            
            if (currentTask != null && !currentTask.isDone()) {
                com.aibot.mod.AiBotMod.LOGGER.info("[Entity] Ticking task: {} (done={}, success={}, paused={})",
                    currentTask.getName(), currentTask.isDone(), currentTask.isSuccess(), currentTask.isPaused());
                currentTask.tick(this);
                
                // 检查任务是否被暂停（检测到威胁）
                if (currentTask.isPaused()) {
                    ConversationLogger.logBotCommand("Task 暂停: " + currentTask.getName() + " (检测到威胁)");
                    // 启动战斗动作
                    coordinator.start("combat", new String[]{}, this);
                    return;
                }
                
                if (currentTask.isDone()) {
                    ConversationLogger.logBotCommand("Task " + currentTask.getName()
                        + (currentTask.isSuccess() ? " 完成" : " 失败: " + currentTask.getFailReason()));
                    currentTask = null;
                }
                return;
            }

            syncSelectedSlot();
        }
    }

    /** 在 64 格范围内找到最近的玩家 */
    public LivingEntity findNearestPlayer() {
        List<Player> players = this.level().getEntitiesOfClass(Player.class,
                this.getBoundingBox().inflate(64.0D));
        LivingEntity nearest = null;
        double minDist = Double.MAX_VALUE;
        for (Player p : players) {
            double dist = this.distanceToSqr(p);
            if (dist < minDist) {
                minDist = dist;
                nearest = p;
            }
        }
        return nearest;
    }
    
    @Override
    public int getMaxFallDistance() {
        return 3; // Allow pathfinding through 3-block drops
    }

    @Override
    protected PathNavigation createNavigation(Level level) {
        GroundPathNavigation nav = new GroundPathNavigation(this, level);
        // 允许路径穿过水域（游泳），配合 AiBotMoveControl 在水里移动/上岸
        nav.setCanFloat(true);
        nav.setCanOpenDoors(true);
        return nav;
    }

    private void pickUpItemsNearby() {
        List<ItemEntity> items = this.level().getEntitiesOfClass(ItemEntity.class,
                new AABB(this.blockPosition()).inflate(3.0D, 3.0D, 3.0D));
        
        for (ItemEntity item : items) {
            if (item.isAlive() && !item.hasPickUpDelay()) {
                ItemStack stack = item.getItem();
                if (addToInventory(stack.copy())) {
                    stack.shrink(stack.getCount());
                    if (stack.isEmpty()) {
                        item.discard();
                    } else {
                        item.setItem(stack);
                    }
                }
            }
        }
    }

    private boolean addToInventory(ItemStack stack) {
        if (stack.isEmpty()) return false;
        
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot.isEmpty()) {
                inventory.setItem(i, stack);
                return true;
            }
            if (ItemStack.isSameItemSameTags(slot, stack) && slot.getCount() < slot.getMaxStackSize()) {
                int space = slot.getMaxStackSize() - slot.getCount();
                int toAdd = Math.min(space, stack.getCount());
                slot.grow(toAdd);
                stack.shrink(toAdd);
                if (stack.isEmpty()) return true;
            }
        }
        return false;
    }

    private int getInventoryCount() {
        int count = 0;
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            count += inventory.getItem(i).getCount();
        }
        return count;
    }

    public boolean isInventoryFull() {
        int occupied = 0;
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            if (!inventory.getItem(i).isEmpty()) occupied++;
        }
        return occupied >= 36; // 36+ occupied slots = full
    }

    /** 由客户端工具调用，通过静态 ConcurrentHashMap 传到服务端 */
    public static void sendCommand(int entityId, String command) {
        if (command != null && !command.isEmpty()) {
            pendingCommands.put(entityId, command.toLowerCase());
        }
    }

    /** 分配引擎任务（由 BotController 在客户端调用，通过 pendingTasks 传到服务端） */
    public void setTask(com.aibot.mod.task.BaseTask task) {
        if (task != null) {
            pendingTasks.put(this.getId(), task);
            ConversationLogger.logBotCommand("分配引擎任务(客户端): " + task.getName());
        }
    }

    public com.aibot.mod.task.BaseTask getCurrentTask() { return currentTask; }

    /** 内部命令处理（仅配置/管理类命令，不处理动作类命令） */
    private void handleInternalCommand(String command) {
        String[] parts = command.trim().split("\\s+");
        if (parts.length == 0) return;

        String action = parts[0];
        String[] args = new String[parts.length - 1];
        System.arraycopy(parts, 1, args, 0, args.length);

        switch (action) {
            case "停止", "stop" -> {
                coordinator.stop(this);
                currentTask = null;
                setStatus("Idle");
            }
            case "confirm" -> {
                if (currentTask instanceof com.aibot.mod.task.MinerModeTask minerTask) {
                    minerTask.confirm();
                    setStatus("Miner Mode: Confirmed");
                }
            }
            case "cancel" -> {
                if (currentTask instanceof com.aibot.mod.task.MinerModeTask minerTask) {
                    minerTask.cancel();
                    setStatus("Miner Mode: Cancelled");
                    currentTask = null;
                }
            }
            case "sethome" -> {
                if (args.length >= 3) {
                    try {
                        int x = Integer.parseInt(args[0]);
                        int y = Integer.parseInt(args[1]);
                        int z = Integer.parseInt(args[2]);
                        homePos = new BlockPos(x, y, z);
                        setStatus("Home set to " + x + "," + y + "," + z);
                    } catch (NumberFormatException e) {
                        setStatus("Invalid coordinates for sethome");
                    }
                } else {
                    homePos = this.blockPosition();
                    setStatus("Home set to current position");
                }
            }
            case "homemode" -> {
                homeMode = !homeMode;
                if (homeMode && homePos == null) {
                    homePos = this.blockPosition();
                }
                setStatus(homeMode ? "Home mode ON (radius " + HOME_RADIUS + ")" : "Home mode OFF");
            }
            case "bind" -> {
                LivingEntity player = findNearestPlayer();
                if (player instanceof Player p) {
                    this.ownerUuid = p.getUUID().toString();
                    this.ownerName = p.getName().getString();
                    setStatus("Bound to " + this.ownerName);
                } else {
                    setStatus("No player nearby to bind");
                }
            }
            case "unbind" -> {
                this.ownerUuid = null;
                this.ownerName = null;
                setStatus("Unbound");
            }
            case "give" -> {
                // give <itemId> <count>
                // 从背包取出指定物品，丢到最近玩家脚边（或自己脚边）
                if (args.length < 1) {
                    setStatus("Give: missing item");
                    break;
                }
                String giveItemId = args[0];
                int giveCount = 1;
                if (args.length >= 2) {
                    try { giveCount = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
                }
                if (giveCount <= 0) giveCount = 1;

                // 在背包中找匹配物品
                String matchedId = null;
                int totalInInv = 0;
                var inv = getInventory();
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    var stack = inv.getItem(i);
                    if (!stack.isEmpty()) {
                        String regName = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(stack.getItem()).toString();
                        if (regName.equals(giveItemId) || regName.equalsIgnoreCase(giveItemId)) {
                            totalInInv += stack.getCount();
                            matchedId = regName;
                        }
                    }
                }
                if (matchedId == null) {
                    setStatus("Give: don't have " + giveItemId);
                    break;
                }
                int actualGive = Math.min(giveCount, totalInInv);

                // 先确认玩家在附近（避免扣了物品却没给到）
                var target = findNearestPlayer();
                if (!(target instanceof net.minecraft.world.entity.player.Player player)) {
                    setStatus("Give: 附近没有玩家，无法给");
                    break;
                }

                // 从背包取出
                int remaining = actualGive;
                for (int i = 0; i < inv.getContainerSize() && remaining > 0; i++) {
                    var stack = inv.getItem(i);
                    if (!stack.isEmpty()) {
                        String regName = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(stack.getItem()).toString();
                        if (regName.equals(matchedId)) {
                            int take = Math.min(remaining, stack.getCount());
                            stack.shrink(take);
                            remaining -= take;
                        }
                    }
                }

                // 优先放入玩家背包，满则丢脚边
                int dropped = actualGive - remaining;
                var itemStack = new net.minecraft.world.item.ItemStack(
                    net.minecraftforge.registries.ForgeRegistries.ITEMS.getValue(
                        net.minecraft.resources.ResourceLocation.parse(matchedId)),
                    dropped);
                if (player.getInventory().add(itemStack.copy())) {
                    setStatus("Give: " + dropped + "x " + matchedId + " to " + player.getName().getString() + " (背包)");
                } else {
                    // 玩家背包满，丢脚边
                    player.spawnAtLocation(itemStack.copy(), 0.0F);
                    setStatus("Give: " + dropped + "x " + matchedId + " to " + player.getName().getString() + " (脚边, 背包满)");
                }
            }
            default -> setStatus("Unknown command: " + action);
        }
    }

    // breakLeavesAround, findNearestLog, destroyTreeChain removed — replaced by ActionCoordinator/ChopTreeAction

    // findNearestTreeBase removed — replaced by ActionCoordinator/ChopTreeAction

    // findNearestOre, isLogBlock, isOreBlock, isStoneBlock, canReachBlock removed — replaced by ActionCoordinator/MineOreAction/MineStoneAction

    // chopTree removed — replaced by ActionCoordinator/ChopTreeAction

    // ========== 矿道挖掘系统 removed — replaced by ActionCoordinator/MineTunnelAction ==========

    // navigateToPos, scanForOresOnSameLevel, calcHorizontalTunnelBlocks, 露天挖掘系统(scanSurfaceBlock/breakSurfaceBlock/simpleMineStone/simpleMineOre) removed — replaced by ActionCoordinator

    public ItemStack findAndRemoveTool(net.minecraft.world.item.Item... tools) {
        for (net.minecraft.world.item.Item tool : tools) {
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                ItemStack slot = inventory.getItem(i);
                if (!slot.isEmpty() && slot.is(tool)) {
                    ItemStack toolStack = slot.split(1);
                    return toolStack;
                }
            }
        }
        return ItemStack.EMPTY;
    }

    /** 自动穿戴：背包里可穿戴的物品（盔甲/头盔/鞘翅等）自动穿到对应槽位 */
    private void autoEquip() {
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) continue;

            EquipmentSlot slot = Mob.getEquipmentSlotForItem(stack);
            if (slot.getType() != EquipmentSlot.Type.ARMOR) continue;

            ItemStack current = this.getItemBySlot(slot);

            // 槽位空→直接穿；有东西→用防御值比较，都0防御（装饰品）就不替换
            if (current.isEmpty()) {
                this.setItemSlot(slot, stack.copy());
                stack.setCount(0);
                inventory.setItem(i, ItemStack.EMPTY);
            } else {
                int newDef = getArmorDefense(stack);
                int curDef = getArmorDefense(current);
                if (newDef > curDef) {
                    addToInventory(current);
                    this.setItemSlot(slot, stack.copy());
                    stack.setCount(0);
                    inventory.setItem(i, ItemStack.EMPTY);
                }
            }
        }
    }

    private int getArmorDefense(ItemStack stack) {
        if (stack.getItem() instanceof ArmorItem armor) {
            return armor.getDefense();
        }
        return 0;
    }

    // gotoPosition removed — replaced by ActionCoordinator/GotoAction

    public void setStatus(String status) {
        this.entityData.set(DATA_STATUS, status);
    }

    public String getStatus() {
        return this.entityData.get(DATA_STATUS);
    }

    /** 当前执行中的动作名（供渲染层显示）：优先引擎任务名，其次 coordinator 动作名 */
    public String getCurrentAction() {
        if (currentTask != null && !currentTask.isDone()) {
            return currentTask.getName();
        }
        return coordinator.getCurrentActionName();
    }

    public boolean isIdle() {
        return (currentTask == null || currentTask.isDone()) && coordinator.isIdle();
    }

    // === 玩家绑定 ===
    public String getOwnerUuid() { return ownerUuid; }
    public String getOwnerName() { return ownerName; }
    public boolean hasOwner() { return ownerUuid != null; }
    public boolean isOwnedBy(Player player) { return ownerUuid != null && ownerUuid.equals(player.getUUID().toString()); }
    public void setOwner(String uuid, String name) { this.ownerUuid = uuid; this.ownerName = name; }
    public void clearOwner() { this.ownerUuid = null; this.ownerName = null; }

    public BlockPos getHomePos() {
        return homePos;
    }

    public void setHomePos(BlockPos pos) {
        this.homePos = pos;
    }

    public void say(String message) {
        if (this.level() instanceof ServerLevel serverLevel) {
            net.minecraft.network.chat.Component component = net.minecraft.network.chat.Component.literal(message);
            serverLevel.getServer().getPlayerList().broadcastSystemMessage(component, false);
            AiBotMod.LOGGER.info("[AI Bot] Says: {}", message);
        }
    }

    // ===== 矿机模式方法 =====
    public void enterMinerMode() {
        minerMode = true;
        minerInventory = new InfiniteInventory();
        setStatus("Miner Mode: Active");
    }

    public void exitMinerMode() {
        minerMode = false;
        minerInventory = null;
        setStatus("Miner Mode: Exited");
    }

    public boolean isMinerMode() {
        return minerMode;
    }

    public InfiniteInventory getMinerInventory() {
        return minerInventory;
    }

    @Override
    public void die(net.minecraft.world.damagesource.DamageSource source) {
        boolean hasHome = homePos != null;
        boolean overworld = this.level().dimension() == net.minecraft.world.level.Level.OVERWORLD;

        // 上报死亡事件（即时通道：aicore-lite 拿到后记忆 + 节目效果发言）
        String cause = source != null ? source.getMsgId() : "unknown";
        java.util.Map<String, Object> ev = new java.util.LinkedHashMap<>();
        ev.put("type", "death");
        ev.put("cause", cause);
        // 凶手信息：玩家 → player:名字；怪物 → mob:类型。供关系层记仇
        net.minecraft.world.entity.Entity killer = source != null ? source.getEntity() : null;
        if (killer == null && source != null) {
            killer = source.getDirectEntity();
        }
        if (killer != null) {
            if (killer instanceof net.minecraft.world.entity.player.Player) {
                ev.put("killer_type", "player");
                ev.put("killer_name", ((net.minecraft.world.entity.player.Player) killer).getName().getString());
            } else {
                var key = net.minecraftforge.registries.ForgeRegistries.ENTITY_TYPES.getKey(killer.getType());
                ev.put("killer_type", "mob");
                ev.put("killer_name", key != null ? key.getPath() : killer.getType().getDescriptionId());
            }
        }
        ev.put("x", this.getX());
        ev.put("y", this.getY());
        ev.put("z", this.getZ());
        ev.put("dimension", this.level().dimension().location().toString());
        ev.put("respawned", true);
        if (gameEventSender != null) {
            try {
                gameEventSender.accept(ev);
            } catch (Exception ignored) {}
        }

        super.die(source);

        // 死亡复活闭环：有家 → 回主世界家里的坐标；无家 → 死亡位置（findSafeRespawn 兜底安全点）
        // 死亡不掉落：背包/装备保留（见 dropAllDeathLoot / shouldDropLoot 覆写）
        // 延迟 5 秒复活（100 ticks）：等死亡动画完整播放完，避免玩家视角看到"抽搐"
        this.pendingRespawnPos = (hasHome && overworld) ? homePos : this.blockPosition();
        this.respawnDelayTicks = 100;
    }

    /** 覆写死亡动画推进：播完 20 tick 后不自动移除，等 respawnDelayTicks 归零复活 */
    @Override
    protected void tickDeath() {
        if (this.deathTime < 20) {
            ++this.deathTime;
            if (this.deathTime == 20) {
                this.level().broadcastEntityEvent(this, (byte) 60);
                // 5 秒等待复活期间不 remove；异常情况下（倒计时为 0 且仍死亡）按原版移除兜底
                if (this.respawnDelayTicks <= 0) {
                    this.remove(Entity.RemovalReason.KILLED);
                }
            }
        }
    }

    /** 死亡后等待 5 秒再复活：恢复血量、清除死亡状态、传送到安全位置（由 aiStep 倒计时触发） */
    private void respawnAfterDeath(BlockPos respawn) {
        if (this.isRemoved() || !this.dead) return;
        BlockPos safe = findSafeRespawn(respawn);
        this.dead = false;
        this.setHealth(this.getMaxHealth());
        this.hurtTime = 0;
        this.hurtDuration = 0;
        this.deathTime = 0;
        this.setLastHurtByMob(null);
        this.setLastHurtByPlayer(null);
        // 重置空气值：否则复活点在水里会立刻继续溺死（溺死死循环→抽搐）
        this.setAirSupply(this.getMaxAirSupply());
        // 清火：复活点可能还在岩浆/火焰附近，不灭火会继续烧
        this.clearFire();
        this.teleportTo(safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5);
        // 短暂无敌（2 秒），给 AI 时间脱离危险区域，打破"复活→又死"死循环
        this.setInvulnerable(true);
        this.respawnInvulnTicks = 40;
        this.respawnDelayTicks = 0;
        this.pendingRespawnPos = null;
        this.setStatus("复活(" + safe.toShortString() + ")");
    }

    /** 找安全落点：避开液体（水/岩浆），优先目标位置原地，其次向上（浮出水面），再向下 */
    private BlockPos findSafeRespawn(BlockPos preferred) {
        net.minecraft.world.level.Level lv = this.level();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        if (isStandable(lv, pos.set(preferred))) {
            return preferred;
        }
        // 向上找（可能在液体里：浮到水面/岸边）
        for (int dy = 1; dy <= 20; dy++) {
            pos.set(preferred.getX(), preferred.getY() + dy, preferred.getZ());
            if (isStandable(lv, pos)) {
                return pos.immutable();
            }
        }
        // 向下找（可能悬空）
        for (int dy = 1; dy <= 20; dy++) {
            pos.set(preferred.getX(), preferred.getY() - dy, preferred.getZ());
            if (isStandable(lv, pos)) {
                return pos.immutable();
            }
        }
        // 兜底：主世界出生点
        if (this.level() instanceof ServerLevel sl && sl.getServer() != null) {
            var spawn = sl.getServer().overworld().getSharedSpawnPos();
            return new BlockPos(spawn.getX(), spawn.getY(), spawn.getZ());
        }
        return preferred;
    }

    /** 判断某位置是否可站立复活：脚下是实体方块（非液体），自身不在液体里，头顶有空间 */
    private boolean isStandable(net.minecraft.world.level.Level lv, BlockPos pos) {
        BlockState below = lv.getBlockState(pos.below());
        BlockState at = lv.getBlockState(pos);
        if (below.isAir()
                || below.getFluidState().is(net.minecraft.tags.FluidTags.WATER)
                || below.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)) {
            return false;
        }
        if (at.getFluidState().is(net.minecraft.tags.FluidTags.WATER)
                || at.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)) {
            return false;
        }
        return at.isAir() && lv.getBlockState(pos.above()).isAir();
    }

    // ===== 死亡不掉落：AI 的背包和装备不会爆一地（死亡闭环配套） =====
    @Override
    protected void dropAllDeathLoot(net.minecraft.world.damagesource.DamageSource pDamageSource) {
        // 不掉落任何物品（背包保留，死亡回家继续用）
    }

    @Override
    protected boolean shouldDropLoot() {
        return false;
    }

    @Override
    public boolean shouldDropExperience() {
        return false;
    }

    @Override
    public void addAdditionalSaveData(CompoundTag tag) {
        super.addAdditionalSaveData(tag);
        CompoundTag invTag = new CompoundTag();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty()) {
                invTag.put(String.valueOf(i), stack.save(new CompoundTag()));
            }
        }
        tag.put("Inventory", invTag);
        if (ownerUuid != null) {
            tag.putString("OwnerUuid", ownerUuid);
            tag.putString("OwnerName", ownerName);
        }
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        super.readAdditionalSaveData(tag);
        if (tag.contains("Inventory")) {
            CompoundTag invTag = tag.getCompound("Inventory");
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                if (invTag.contains(String.valueOf(i))) {
                    inventory.setItem(i, ItemStack.of(invTag.getCompound(String.valueOf(i))));
                }
            }
        }
        if (tag.contains("OwnerUuid")) {
            ownerUuid = tag.getString("OwnerUuid");
            ownerName = tag.getString("OwnerName");
        }
    }

    // ========== 种地系统 ==========

    /** 检查方块是否为耕地 */
    private boolean isFarmland(BlockState state) {
        return state.is(Blocks.FARMLAND) || state.getBlock() instanceof FarmBlock;
    }

    /** 检查方块是否为作物（支持所有 CropBlock + NetherWartBlock + BlockTags.CROPS） */
    private boolean isCropBlock(BlockState state) {
        return state.is(BlockTags.CROPS)
            || state.getBlock() instanceof CropBlock
            || state.getBlock() instanceof NetherWartBlock;
    }

    /** 检查作物是否成熟（通用：取最大年龄对比） */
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

    /** 检查背包中是否有种子 */
    private boolean hasSeedsInInventory() {
        return !findSeedInInventory().isEmpty();
    }

    /** 判断物品是否为种子类（CropBlock / IPlantable / NetherWartBlock） */
    private boolean isSeedItem(Item item) {
        if (item instanceof BlockItem bi) {
            var block = bi.getBlock();
            return block instanceof CropBlock || block instanceof NetherWartBlock
                || block instanceof IPlantable;
        }
        return false;
    }

    /** 在背包中查找一个种子 */
    private ItemStack findSeedInInventory() {
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty() && isSeedItem(stack.getItem())) {
                return stack;
            }
        }
        return ItemStack.EMPTY;
    }

    /** 根据种子获取作物方块状态（通用：IPlantable / CropBlock / NetherWartBlock） */
    private BlockState getCropForSeed(Item seedItem) {
        if (seedItem instanceof BlockItem bi) {
            var block = bi.getBlock();
            if (block instanceof IPlantable plantable) {
                return plantable.getPlant(this.level(), BlockPos.ZERO);
            }
            if (block instanceof CropBlock || block instanceof NetherWartBlock) {
                return block.defaultBlockState();
            }
        }
        return null;
    }

    // findNextFarmAction removed — replaced by ActionCoordinator/FarmAction

    // plantSeed removed — replaced by ActionCoordinator/FarmAction

    // harvestCrop removed — replaced by ActionCoordinator/FarmAction

    // farmAction removed — replaced by ActionCoordinator/FarmAction

    // hasMatureCropsNearby removed — replaced by ActionCoordinator/FarmAction

    // ========== 睡觉系统 ==========

    /** 检查方块是否为床 */
    private boolean isBed(BlockState state) {
        return state.is(BlockTags.BEDS);
    }

    /** 寻找 32 格范围内最近的床 */
    private BlockPos findNearestBed() {
        BlockPos botPos = this.blockPosition();
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        int range = 32;

        for (int dx = -range; dx <= range; dx++) {
            for (int dy = -5; dy <= 5; dy++) {
                for (int dz = -range; dz <= range; dz++) {
                    BlockPos pos = botPos.offset(dx, dy, dz);
                    BlockState state = this.level().getBlockState(pos);
                    if (state.is(BlockTags.BEDS)) {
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

    // sleepAction removed — replaced by ActionCoordinator/SleepAction

    // ========== 任务列表执行器 removed — 旧 plan 任务线，由引擎任务(BaseTask)+ActionCoordinator 取代 ==========

    // ========== 吃东西 ==========

    /** 饥饿值 getter（BotController 状态上报用） */
    public int getHunger() { return hunger; }

    /** 饱和度 getter（BotController 状态上报用） */
    public float getSaturation() { return saturation; }

    /** 真实饥饿衰减（服务器侧每 tick 调用）：随时间/活动衰减→饿到 0 掉血→吃饱回血 */
    private void tickHunger() {
        if (this.isSleeping()) return; // 睡觉不耗饥饿
        foodTickCounter++;
        // 衰减间隔：吃太饱衰减快（10tick≈0.5秒/点，原版机制），正常时慢（80tick≈4秒/点）
        int interval = hunger > 17 ? 10 : 80;
        // 活动（寻路/移动/奔跑）时衰减 10 倍
        boolean active = this.getNavigation().isInProgress()
                || this.getDeltaMovement().horizontalDistanceSqr() > 0.005;
        if (foodTickCounter >= (active ? Math.max(1, interval / 10) : interval)) {
            foodTickCounter = 0;
            if (saturation > 0) {
                saturation = Math.max(0, saturation - 0.5f);
            } else if (hunger > 0) {
                hunger--;
            }
        }
        // 饥饿归零掉血（原版：每 4 秒掉 1 血；血量低于 10 不再掉，防止反复饿死）
        if (hunger == 0 && this.getHealth() > 10) {
            starveTickCounter++;
            if (starveTickCounter >= 80) {
                starveTickCounter = 0;
                this.hurt(this.damageSources().starve(), 1.0F);
            }
        } else {
            starveTickCounter = 0;
        }
        // 吃饱回血：饥饿>=18 每 4 秒回 1 血（消耗 1 饥饿，参照原版机制）
        if (hunger >= 18 && this.getHealth() < this.getMaxHealth()) {
            regenTickCounter++;
            if (regenTickCounter >= 80) {
                regenTickCounter = 0;
                this.heal(1.0F);
                hunger--;
            }
        } else {
            regenTickCounter = 0;
        }
    }

    /** 吃背包里的食物：消耗物品，按食物营养值真实恢复饥饿值/饱和度 */
    public boolean eatFood() {
        if (hunger >= 20 && saturation >= 20) {
            setStatus("I'm full, no need to eat");
            return true;
        }
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) continue;
            if (stack.getItem().isEdible()) {
                FoodProperties food = stack.getFoodProperties(this);
                String foodName = stack.getItem().getName(stack).getString();
                // 消耗一个食物
                stack.shrink(1);
                if (stack.isEmpty()) inventory.setItem(i, ItemStack.EMPTY);
                // 恢复饥饿：营养值 + 饱和度
                int nutrition = food != null ? food.getNutrition() : 4;
                float satMod = food != null ? food.getSaturationModifier() : 0.3f;
                this.hunger = Math.min(20, this.hunger + nutrition);
                this.saturation = Math.min(20, this.saturation + nutrition * satMod * 2.0f);
                // 吃食物动画
                this.swing(InteractionHand.MAIN_HAND);
                setStatus("Ate " + foodName + " (hunger " + hunger + "/20)");
                return true;
            }
        }
        setStatus("No food to eat");
        return true; // 没食物也跳过（让任务完成，AI 自行处理）
    }

    // ========== 合成系统 removed — 旧实体侧合成状态机，由引擎任务 CraftTask + coordinator 取代 ==========

    // ========== 交互系统 removed — 旧实体侧交互状态机，由 coordinator 的 InteractAction 取代 ==========

    // ========== 自主模式系统 removed — 无人调用（autoStore 等），旧任务线附属，已由引擎任务+coordinator 取代 ==========

    class AiBotActionGoal extends Goal {
        private final AiBotEntity bot;

        public AiBotActionGoal(AiBotEntity bot) {
            this.bot = bot;
            this.setFlags(EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK));
        }

        /**
         * 只驱动"由工具直接启动、没有引擎任务包裹"的 coordinator 动作（如 place_block/furnace/container）。
         * 引擎任务（BaseTask）自己 tick coordinator，本 goal 不参与，避免双 tick。
         */
        @Override
        public boolean canUse() {
            return (currentTask == null || currentTask.isDone()) && !coordinator.isIdle();
        }

        @Override
        public void start() {
        }

        @Override
        public void tick() {
            if (coordinator.isIdle()) return;
            coordinator.tick(AiBotEntity.this);
        }

        @Override
        public boolean canContinueToUse() {
            return !coordinator.isIdle();
        }
    }

    class AiBotPickupGoal extends Goal {
        private final AiBotEntity bot;

        public AiBotPickupGoal(AiBotEntity bot) {
            this.bot = bot;
            this.setFlags(EnumSet.of(Goal.Flag.MOVE));
        }

        @Override
        public boolean canUse() {
            if (isInventoryFull()) return false;
            // 有引擎任务执行时不拾取，避免导航冲突
            if (currentTask != null && !currentTask.isDone()) return false;
            if (!coordinator.isIdle()) return false;
            List<ItemEntity> items = bot.level().getEntitiesOfClass(ItemEntity.class,
                    new AABB(bot.blockPosition()).inflate(10.0D, 6.0D, 10.0D));
            return !items.isEmpty();
        }

        @Override
        public void start() {
            List<ItemEntity> items = bot.level().getEntitiesOfClass(ItemEntity.class,
                    new AABB(bot.blockPosition()).inflate(8.0D));
            
            if (!items.isEmpty()) {
                ItemEntity nearest = items.get(0);
                double minDist = bot.distanceToSqr(nearest.position());
                
                for (ItemEntity item : items) {
                    double dist = bot.distanceToSqr(item.position());
                    if (dist < minDist) {
                        minDist = dist;
                        nearest = item;
                    }
                }
                
                bot.getNavigation().moveTo(nearest, 0.8D);
                setStatus("Picking up...");
            }
        }

        @Override
        public boolean canContinueToUse() {
            if (currentTask != null && !currentTask.isDone()) return false;
            if (!coordinator.isIdle()) return false;
            return !isInventoryFull() && bot.getNavigation().isInProgress();
        }
    }

    class AiBotWanderGoal extends Goal {
        private final AiBotEntity bot;

        public AiBotWanderGoal(AiBotEntity bot) {
            this.bot = bot;
            this.setFlags(EnumSet.of(Goal.Flag.MOVE));
        }

        @Override
        public boolean canUse() {
            return (currentTask == null || currentTask.isDone()) && coordinator.isIdle()
                && !bot.getNavigation().isInProgress() && bot.getRandom().nextInt(100) == 0;
        }

        @Override
        public void start() {
            BlockPos wanderTarget;
            if (homeMode && homePos != null) {
                // 在家范围内闲逛
                int rx = bot.getRandom().nextInt(10) - 5;
                int rz = bot.getRandom().nextInt(10) - 5;
                wanderTarget = homePos.offset(rx, 0, rz);
            } else {
                wanderTarget = bot.blockPosition().offset(
                        bot.getRandom().nextInt(10) - 5,
                        0,
                        bot.getRandom().nextInt(10) - 5);
            }
            bot.getNavigation().moveTo(wanderTarget.getX() + 0.5, wanderTarget.getY() + 0.5, wanderTarget.getZ() + 0.5, 1.0D);
        }
    }
}
