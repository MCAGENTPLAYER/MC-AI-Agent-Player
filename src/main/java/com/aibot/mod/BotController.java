package com.aibot.mod;

import com.aibot.mod.network.ServerAction;
import com.aibot.mod.agent.Tool;
import com.aibot.mod.agent.ToolResult;
import com.aibot.mod.script.ScriptEngine;
import com.aibot.mod.script.ScriptRunner;
import com.aibot.mod.ai.AIProvider;
import net.minecraft.server.level.ServerPlayer;
import com.aibot.mod.ai.RemoteAIProvider;
import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.BlockPos;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraft.world.phys.HitResult;
import net.minecraftforge.common.MinecraftForge;
import org.apache.logging.log4j.Logger;

import java.util.Optional;

import com.aibot.mod.task.BaseTask;
import com.aibot.mod.task.BuildTask;
import com.aibot.mod.task.ChopTask;
import com.aibot.mod.task.CookTask;
import com.aibot.mod.task.CraftTask;
import com.aibot.mod.task.EatTask;
import com.aibot.mod.task.FarmTask;
import com.aibot.mod.task.FollowTask;
import com.aibot.mod.task.GotoTask;
import com.aibot.mod.task.HuntTask;
import com.aibot.mod.task.ChestSorterTask;
import com.aibot.mod.task.CombatTask;
import com.aibot.mod.task.InteractTask;
import com.aibot.mod.task.MineStoneTask;
import com.aibot.mod.task.MineTask;
import com.aibot.mod.task.MineDigTask;
import com.aibot.mod.task.MinerModeTask;
import com.aibot.mod.task.SleepTask;
import com.aibot.mod.task.TaskChain;
import com.aibot.mod.task.TaskChainExecutor;
import com.aibot.mod.task.TaskQuestSystem;
import com.aibot.mod.task.BaseTask;
import com.aibot.mod.entity.AiBotEntity;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import java.util.*;
import java.util.concurrent.*;
import java.nio.file.Path;
import java.util.function.Function;

public class BotController {
    private static final Logger LOGGER = AiBotMod.LOGGER;

    /** 常见物品中英词典（lookup_item 兜底：语言文件拿不到中文时也能命中中文名） */
    private static final Map<String, String> ITEM_CN = new LinkedHashMap<>();
    static {
        ITEM_CN.put("铁镐", "minecraft:iron_pickaxe");
        ITEM_CN.put("石镐", "minecraft:stone_pickaxe");
        ITEM_CN.put("木镐", "minecraft:wooden_pickaxe");
        ITEM_CN.put("钻石镐", "minecraft:diamond_pickaxe");
        ITEM_CN.put("铁剑", "minecraft:iron_sword");
        ITEM_CN.put("石剑", "minecraft:stone_sword");
        ITEM_CN.put("木剑", "minecraft:wooden_sword");
        ITEM_CN.put("铁斧", "minecraft:iron_axe");
        ITEM_CN.put("火把", "minecraft:torch");
        ITEM_CN.put("工作台", "minecraft:crafting_table");
        ITEM_CN.put("熔炉", "minecraft:furnace");
        ITEM_CN.put("箱子", "minecraft:chest");
        ITEM_CN.put("床", "minecraft:red_bed");
        ITEM_CN.put("铁锭", "minecraft:iron_ingot");
        ITEM_CN.put("金锭", "minecraft:gold_ingot");
        ITEM_CN.put("铜锭", "minecraft:copper_ingot");
        ITEM_CN.put("钻石", "minecraft:diamond");
        ITEM_CN.put("绿宝石", "minecraft:emerald");
        ITEM_CN.put("煤炭", "minecraft:coal");
        ITEM_CN.put("铁矿石", "minecraft:iron_ore");
        ITEM_CN.put("煤炭矿石", "minecraft:coal_ore");
        ITEM_CN.put("钻石矿石", "minecraft:diamond_ore");
        ITEM_CN.put("橡木原木", "minecraft:oak_log");
        ITEM_CN.put("原木", "minecraft:oak_log");
        ITEM_CN.put("橡木木板", "minecraft:oak_planks");
        ITEM_CN.put("木板", "minecraft:oak_planks");
        ITEM_CN.put("木棍", "minecraft:stick");
        ITEM_CN.put("面包", "minecraft:bread");
        ITEM_CN.put("苹果", "minecraft:apple");
        ITEM_CN.put("牛肉", "minecraft:beef");
        ITEM_CN.put("生猪排", "minecraft:porkchop");
        ITEM_CN.put("鸡肉", "minecraft:chicken");
        ITEM_CN.put("熟牛排", "minecraft:cooked_beef");
        ITEM_CN.put("熟猪排", "minecraft:cooked_porkchop");
        ITEM_CN.put("烤鸡", "minecraft:cooked_chicken");
        ITEM_CN.put("羊毛", "minecraft:white_wool");
        ITEM_CN.put("玻璃", "minecraft:glass");
        ITEM_CN.put("泥土", "minecraft:dirt");
        ITEM_CN.put("石头", "minecraft:stone");
        ITEM_CN.put("圆石", "minecraft:cobblestone");
        ITEM_CN.put("沙子", "minecraft:sand");
        ITEM_CN.put("水桶", "minecraft:water_bucket");
        ITEM_CN.put("船", "minecraft:oak_boat");
    }
    private static final long AI_TIMEOUT_MS = 30000;
    private static final int MAX_QUEUE_SIZE = 20;
    /** Agent 循环最大迭代次数，防止无限工具调用递归 */
    private static final int MAX_AGENT_ITERATIONS = 8;

    /** 消息队列链式处理：保证每条消息的完整 agent 循环结束后才处理下一条 */
    private CompletableFuture<Void> processingChain = CompletableFuture.completedFuture(null);

    private final Map<String, Tool> tools = new ConcurrentHashMap<>();
    private final BlockingQueue<ChatMessage> messageQueue = new LinkedBlockingQueue<>();
    private final ExecutorService aiExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AI-Bot-Processor");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean isProcessing = false;
    private ChatHandler chatHandler;

    /** 任务系统 */
    private final TaskQuestSystem taskQuestSystem = new TaskQuestSystem();

    /** 任务链执行引擎 */
    private final TaskChainExecutor chainExecutor = new TaskChainExecutor(getMindSaveDir());

    /** AI 提供器（唯一通道：外接 aicore-lite） */
    private AIProvider aiProvider;
    private RemoteAIProvider remoteAIProvider;
    
    /** 连接重试相关 */
    private int connectionRetryTicks = 0;
    private static final int RETRY_INTERVAL_TICKS = 100; // 5秒 = 100 ticks
    private boolean hasShownConnectionError = false;

    /** 状态上报间隔（ticks）：基础状态每 5 秒，环境扫描每 15 秒 */
    private int stateUpdateTicks = 0;
    private int envScanTicks = 0;
    private static final int STATE_UPDATE_INTERVAL = 100;     // 5 秒
    private static final int ENV_SCAN_INTERVAL = 300;          // 15 秒
    private EnvironmentScanner.ScanResult lastEnvScan = null;

    public BotController() {
        TranslationDictionary.init();
        buildTools();
        taskQuestSystem.load();
        initAIProviders();
    }

    /** 初始化唯一的 AI 通道：外接 aicore-lite（游戏内不再内置任何 AI） */
    private void initAIProviders() {
        remoteAIProvider = new RemoteAIProvider();
        // 服务端主动推送（自主生活）回调：bot 直接说话 + 执行动作
        remoteAIProvider.setProactiveHandlers(this::say, this::executeProactiveActions);
        remoteAIProvider.setQueryHandler(this::handleQuery);
        aiProvider = remoteAIProvider;
        // 任务完成/失败 → 回传结果给 aicore-lite（含 actionId 贯穿全链路）
        BaseTask.setResultReporter((result) -> {
            if (remoteAIProvider != null) {
                remoteAIProvider.sendActionResult(result);
            }
        });
        PlayerControlService.setResultReporter((result) -> {
            if (remoteAIProvider != null) {
                remoteAIProvider.sendActionResult(result);
            }
        });
        // 即时游戏事件（死亡等）→ aicore-lite 事件通道
        AiBotEntity.gameEventSender = (event) -> remoteAIProvider.sendGameEvent(event);
        remoteAIProvider.connect();
    }

    /**
     * 客户端 tick 事件驱动任务链执行。
     * 每 tick 调用一次 TaskChainExecutor，驱动链中的步骤按顺序执行。
     */
    @net.minecraftforge.eventbus.api.SubscribeEvent
    public void onClientTick(net.minecraftforge.event.TickEvent.ClientTickEvent event) {
        if (event.phase != net.minecraftforge.event.TickEvent.Phase.END) return;
        if (chainExecutor.hasActiveChain()) {
            AiBotEntity bot = findBot();
            if (bot != null) {
                chainExecutor.tick(bot);
            }
        }
        
        // 外接模式（唯一模式）：处理服务器连接和重连
        if (remoteAIProvider != null) {
            remoteAIProvider.tick();
            
            if (!remoteAIProvider.isConnected()) {
                connectionRetryTicks++;
                if (connectionRetryTicks >= RETRY_INTERVAL_TICKS) {
                    connectionRetryTicks = 0;
                    if (!hasShownConnectionError) {
                        sayToPublic("§c[AI Bot] 连接后端失败，5秒后自动重试...");
                        hasShownConnectionError = true;
                    }
                    remoteAIProvider.connect();
                    LOGGER.warn("[AI Bot] 尝试重新连接后端服务器...");
                }
            } else {
                if (hasShownConnectionError) {
                    sayToPublic("§a[AI Bot] 已成功连接到后端服务器！");
                    hasShownConnectionError = false;
                }
                connectionRetryTicks = 0;
                // 只在玩家已进入世界后上报状态和扫描环境。
                var mc = Minecraft.getInstance();
                if (mc.player == null || mc.level == null) {
                    stateUpdateTicks = 0;
                    envScanTicks = 0;
                    return;
                }
                stateUpdateTicks++;
                if (stateUpdateTicks >= STATE_UPDATE_INTERVAL) {
                    stateUpdateTicks = 0;
                    sendStateUpdateToServer();
                }
                envScanTicks++;
                if (envScanTicks >= ENV_SCAN_INTERVAL) {
                    envScanTicks = 0;
                    updateEnvironmentScan();
                }
            }
        }
    }

    private Path getMindSaveDir() {
        return Path.of(net.minecraft.client.Minecraft.getInstance().gameDirectory.getAbsolutePath(), "ai_bot", "mind");
    }

    private void buildTools() {
        // === 引擎任务（统一通过 Task 系统执行） ===
        tools.put("chop_tree", toolDef("chop_tree",
                "砍树获取木头。引擎自动寻找树木并砍伐，用户说砍树/砍木头/伐木时使用此工具。",
                Map.of("count", "数量，默认64"),
                args -> {
                    int count = parseIntArg(args, 0, 64);
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new ChopTask(count));
                    return ToolResult.success("开始砍树 x" + count + "，引擎自动执行。");
                }));

        tools.put("mine_block", toolDef("mine_block",
                "挖掘矿石/石头等方块。引擎自动执行，用户说挖矿/挖掘时使用此工具。",
                Map.of("count", "数量，默认64"),
                args -> {
                    int count = parseIntArg(args, 0, 64);
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new MineTask(count));
                    return ToolResult.success("开始挖掘 x" + count + "，引擎自动执行。");
                }));

        tools.put("mine_stone", toolDef("mine_stone",
                "挖石头/圆石。引擎自动扫描视野内露出的石头挖取（不穿墙不挖矿道），挖完自动拾取掉落。需要圆石/石头（石镐/熔炉/石墙等建材）时使用此工具。",
                Map.of("count", "数量，默认3"),
                args -> {
                    int count = parseIntArg(args, 0, 3);
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new MineStoneTask(count));
                    return ToolResult.success("开始挖石头 x" + count + "，引擎自动执行。");
                }));

        tools.put("mine_dig", toolDef("mine_dig",
                "定点挖掘指定方块（零散获取，不挖矿道）。在附近找指定方块（如石头/圆石/原木）挖够数量，挖完自动拾取掉落。AI 需要'几块石头'这类零散材料时使用此工具（挖矿道用 mine_block）。",
                Map.of("target", "目标方块名，如 stone/cobblestone/oak_log", "count", "数量，默认1"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要指定目标方块");
                    String target = args[0];
                    int count = 1;
                    if (args.length >= 2) {
                        try { count = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
                    }
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new MineDigTask(target, count));
                    return ToolResult.success("开始定点挖掘 " + target + " x" + count + "，引擎自动执行。");
                }));

        tools.put("miner_mode", toolDef("miner_mode",
                "启动AI矿机模式：暴力挖掘当前位置一个区块（16×16）范围内从当前高度到基岩层的所有方块。需要玩家确认后才会执行。挖掘完成后自动整理：矿石全部存入附近箱子，泥土/石头等普通方块仅保留2组，其余销毁。",
                Map.of(),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new MinerModeTask());
                    return ToolResult.success("矿机模式已启动，请在5秒内回复'确认'开始挖掘，或回复'取消'终止操作。");
                }));

        tools.put("organize_chests", toolDef("organize_chests",
                "整理附近箱子中的物品。执行合并同类物（同种物品放到同一个箱子）和分类整理（按食物、盔甲、工具、材料分类到不同箱子）。",
                Map.of(),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new ChestSorterTask());
                    return ToolResult.success("开始整理附近箱子...");
                }));

        tools.put("follow", toolDef("follow",
                "让AI Bot跟随你或移动到玩家身边。引擎自动执行，玩家说'过来'/'来'/'跟'等指令时使用此工具。",
                Map.of(),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new FollowTask());
                    return ToolResult.success("开始跟随玩家，引擎自动执行。");
                }));

        tools.put("goto", toolDef("goto",
                "让AI Bot移动到指定坐标。",
                Map.of("x", "X坐标", "y", "Y坐标", "z", "Z坐标"),
                args -> {
                    if (args.length < 3) return ToolResult.error("需要 x y z 三个坐标参数");
                    try {
                        double x = Double.parseDouble(args[0]);
                        double y = Double.parseDouble(args[1]);
                        double z = Double.parseDouble(args[2]);
                        AiBotEntity bot = findBot();
                        if (bot == null) return ToolResult.error("未找到Bot实体");
                        bot.setTask(new GotoTask(x, y, z));
                        return ToolResult.success("开始移动到目标位置，引擎自动执行。");
                    } catch (NumberFormatException e) {
                        return ToolResult.error("坐标参数无效");
                    }
                }));

        tools.put("stop", toolDef("stop",
                "停止AI Bot当前正在执行的所有动作。用户说停止/停下时使用此工具。",
                Map.of(),
                args -> {
                    sendBotCmd("stop");
                    return ToolResult.success("已向AI Bot发送停止命令");
                }));

        tools.put("spectate", toolDef("spectate",
                "把玩家视角切换到AI Bot身上（第一人称旁观，输入接管Bot移动，等于第一人称玩Bot）。想以Bot的视角看世界/跟Bot走时使用。",
                Map.of(),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    return SpectateService.spectate(bot)
                            ? ToolResult.success("视角已切换到Bot（第一人称），输入接管。输入 !spectate off 或 !unspectate 恢复。")
                            : ToolResult.error("切换失败（游戏未就绪）");
                }));

        tools.put("unspectate", toolDef("unspectate",
                "恢复玩家自己的视角（退出Bot第一人称旁观）。",
                Map.of(),
                args -> {
                    SpectateService.restore();
                    return ToolResult.success("已恢复玩家视角");
                }));

        tools.put("teleport_to_player", toolDef("teleport_to_player",
                "让AI Bot直接传送到指定玩家身边（不填玩家名则传送到最近的玩家）。支持跨维度传送（主世界/下界/末地）。用户说传送/过来/到我身边时使用此工具。",
                Map.of("player", "目标玩家名（可选），不填则传送到最近的玩家"),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    
                    net.minecraft.world.entity.LivingEntity target;
                    if (args.length >= 1 && !args[0].isBlank()) {
                        String playerName = args[0].trim();
                        var server = currentServerPlayer().getServer();
                        if (server != null) target = server.getPlayerList().getPlayerByName(playerName);
                        else target = null;
                        if (target == null) return ToolResult.error("未找到玩家: " + playerName);
                    } else {
                        target = bot.findNearestPlayer();
                        if (target == null) return ToolResult.error("附近没有玩家");
                    }
                    
                    // 跨维度传送
                    var currentDim = bot.level().dimension();
                    var targetDim = target.level().dimension();
                    
                    if (currentDim != targetDim) {
                        // 下界↔主世界坐标转换
                        double tx = target.getX();
                        double tz = target.getZ();
                        if (currentDim == net.minecraft.world.level.Level.NETHER && 
                            targetDim == net.minecraft.world.level.Level.OVERWORLD) {
                            tx *= 8; tz *= 8;
                        } else if (currentDim == net.minecraft.world.level.Level.OVERWORLD && 
                                   targetDim == net.minecraft.world.level.Level.NETHER) {
                            tx /= 8; tz /= 8;
                        }
                        if (bot.getServer() != null) {
                            var targetLevel = bot.getServer().getLevel(targetDim);
                            if (targetLevel != null) {
                                 bot.teleportTo(targetLevel, tx, target.getY(), tz, java.util.Set.of(), bot.getYRot(), bot.getXRot());
                                 return ToolResult.success("已跨维度传送至玩家身边");
                            }
                        }
                    }
                    
                    bot.teleportTo(target.getX(), target.getY(), target.getZ());
                    return ToolResult.success("已传送至玩家身边");
                }));

        // === 玩家命令 ===
        tools.put("sethome", toolDef("sethome",
                "设置AI Bot的家坐标。!sethome 使用玩家当前位置，!sethome x y z 使用指定坐标。可重复执行以更新家坐标。",
                Map.of(),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    
                    net.minecraft.core.BlockPos homePos;
                    
                    if (args.length == 0) {
                        // 使用玩家当前位置
                        var mc = Minecraft.getInstance();
                        if (mc.player == null) return ToolResult.error("未找到玩家");
                        homePos = mc.player.blockPosition();
                    } else if (args.length == 3) {
                        // 使用指定坐标
                        try {
                            int x = Integer.parseInt(args[0]);
                            int y = Integer.parseInt(args[1]);
                            int z = Integer.parseInt(args[2]);
                            homePos = new net.minecraft.core.BlockPos(x, y, z);
                        } catch (NumberFormatException e) {
                            return ToolResult.error("坐标格式错误，请使用整数");
                        }
                    } else {
                        return ToolResult.error("用法: !sethome 或 !sethome x y z");
                    }
                    
                    bot.setHomePos(homePos);
                    return ToolResult.success("家坐标已设置为: [" + homePos.getX() + ", " + homePos.getY() + ", " + homePos.getZ() + "]");
                }));

        // === 任务链系统（核心） ===
        tools.put("plan_tasks", toolDef("plan_tasks",
                "【核心】创建并执行一个多步骤任务链。用于需要按顺序做多件事的场景，如：合成多个物品后传送到玩家身边、先挖矿后合成装备、\n"
                + "多步合成（先合成木板，再合成木棍，再合成木镐）等。\n"
                + "参数格式：name=任务名称;steps=[步骤JSON数组]\n"
                + "步骤类型说明：\n"
                + "  CRAFT: 合成物品 {\"type\":\"CRAFT\",\"params\":{\"item\":\"minecraft:iron_pickaxe\",\"count\":1}}\n"
                + "  MINE: 挖掘 {\"type\":\"MINE\",\"params\":{\"mode\":\"mine\",\"count\":64}}\n"
                + "  CHOP: 砍树 {\"type\":\"CHOP\",\"params\":{\"count\":16}}\n"
                + "  GOTO: 移动 {\"type\":\"GOTO\",\"params\":{\"x\":\"0\",\"y\":\"64\",\"z\":\"0\"}}\n"
                + "  TELEPORT: 传送到玩家身边 {\"type\":\"TELEPORT\",\"params\":{}}\n"
                + "  GIVE: 给玩家物品 {\"type\":\"GIVE\",\"params\":{\"item\":\"minecraft:iron_ingot\",\"count\":3}}\n"
                + "  FOLLOW: 跟随 {\"type\":\"FOLLOW\",\"params\":{}}\n"
                + "  SLEEP: 睡觉 {\"type\":\"SLEEP\",\"params\":{}}\n"
                + "  EAT: 进食 {\"type\":\"EAT\",\"params\":{}}\n"
                + "  WAIT: 等待 {\"type\":\"WAIT\",\"params\":{\"ticks\":\"20\"}}\n\n"
                + "示例：\"name=给我物品;steps=[{\\\"type\\\":\\\"CRAFT\\\",\\\"params\\\":{\\\"item\\\":\\\"minecraft:iron_pickaxe\\\",\\\"count\\\":1}},"
                + "{\\\"type\\\":\\\"TELEPORT\\\",\\\"params\\\":{}},"
                + "{\\\"type\\\":\\\"GIVE\\\",\\\"params\\\":{\\\"item\\\":\\\"minecraft:iron_pickaxe\\\",\\\"count\\\":1}}]\"",
                Map.of(
                    "name", "任务名称，如\"给我铁镐和铁甲\"",
                    "steps", "JSON数组，定义每个步骤"
                ),
                args -> {
                    if (args.length < 2) return ToolResult.error("需要 name 和 steps 参数");
                    String name = args[0];
                    String stepsJson = args[1];
                    
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    
                    try {
                        var stepsArray = com.google.gson.JsonParser.parseString(stepsJson).getAsJsonArray();
                        TaskChain chain = new TaskChain().setName(name);
                        
                        for (var element : stepsArray) {
                            var obj = element.getAsJsonObject();
                            String typeStr = obj.get("type").getAsString();
                            var paramsObj = obj.getAsJsonObject("params");
                            java.util.Map<String, String> params = new java.util.HashMap<>();
                            for (var key : paramsObj.keySet()) {
                                params.put(key, paramsObj.get(key).getAsString());
                            }
                            TaskChain.StepType type = TaskChain.StepType.valueOf(typeStr);
                            chain.addStep(new TaskChain.Step(type, params));
                        }
                        
                        chainExecutor.startChain(chain, bot);
                        return ToolResult.success("已创建任务链: " + name + "（共" + chain.getSteps().size() + "步）");
                    } catch (Exception e) {
                        AiBotMod.LOGGER.error("[BotController] plan_tasks 解析失败: {}", e.getMessage());
                        return ToolResult.error("任务链格式错误: " + e.getMessage());
                    }
                }));

        tools.put("check_chain", toolDef("check_chain",
                "查看当前任务链的执行进度和状态。",
                Map.of(),
                args -> {
                    if (!chainExecutor.hasActiveChain()) return ToolResult.success("当前没有正在执行的任务链");
                    String progress = chainExecutor.getChainProgressText();
                    return ToolResult.success(progress);
                }));

        tools.put("cancel_chain", toolDef("cancel_chain",
                "取消当前正在执行的任务链。AI 主动放弃任务链时或者用户说取消任务时使用。",
                Map.of(),
                args -> {
                    if (!chainExecutor.hasActiveChain()) return ToolResult.success("当前没有任务链需要取消");
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    chainExecutor.cancelChain(bot);
                    return ToolResult.success("已取消当前任务链");
                }));

        tools.put("skip_step", toolDef("skip_step",
                "跳过任务链中的当前步骤。如果某步骤失败或不需要继续执行时使用。",
                Map.of(),
                args -> {
                    if (!chainExecutor.hasActiveChain()) return ToolResult.success("当前没有正在执行的任务链");
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    chainExecutor.skipCurrentStep(bot);
                    return ToolResult.success("已跳过当前步骤");
                }));

        tools.put("resume_chain", toolDef("resume_chain",
                "恢复执行已失败的任务链，从失败步骤重新尝试。当任务链因某步骤失败而中断后，玩家说重试/继续时使用此工具。",
                Map.of(),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    chainExecutor.resumeChain(bot);
                    return ToolResult.success("已恢复任务链执行");
                }));

        tools.put("check_connection", toolDef("check_connection",
                "检查AI服务连接状态。",
                Map.of(),
                args -> {
                    boolean connected = aiProvider != null && aiProvider.isConnected();
                    String mode = "外接模式（aicore-lite）";
                    return ToolResult.success("连接状态: " + (connected ? "已连接" : "未连接") + " | 模式: " + mode);
                }));

        tools.put("farm", toolDef("farm",
                "种地/ farming。引擎自动寻找附近32格内的耕地进行种植或收割。",
                Map.of(),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new FarmTask("all", "", 64, ""));
                    return ToolResult.success("开始种地，引擎自动执行。");
                }));

        tools.put("sleep", toolDef("sleep",
                "睡觉。引擎自动寻找附近32格内的床并躺下睡觉。",
                Map.of(),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new SleepTask());
                    return ToolResult.success("开始睡觉，引擎自动执行。");
                }));

        tools.put("eat", toolDef("eat",
                "吃东西。从背包中找到食物并吃掉回血。",
                Map.of(),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new EatTask());
                    return ToolResult.success("开始吃东西，引擎自动执行。");
                }));

        // === 合成引擎（CraftTask，自动解析配方+收集材料+执行合成） ===
        tools.put("craft_item", toolDef("craft_item",
                "合成物品。引擎会自动检查背包和附近箱子找材料、解析配方树逐级合成。用户说合成/做/制造时使用此工具。\n注意：item 参数请使用英文注册名，如 minecraft:stone_pickaxe 或 stone_pickaxe，不要用中文名。",
                Map.of("item", "物品注册名，如 minecraft:stone_pickaxe", "count", "数量，默认1"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要指定物品名称");
                    String item = args[0];
                    int count = parseIntArg(args, 1, 1);
                    if (!item.contains(":")) item = "minecraft:" + item;
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new CraftTask(item, count));
                    return ToolResult.success("开始合成 " + item + " x" + count + "，引擎自动执行。");
                }));

        // === 交互（对任意方块/实体执行右键操作） ===
        tools.put("interact_block", toolDef("interact_block",
                "对指定的方块或实体执行右键操作。比如给花瓶插花、把物品放盔甲架上、按按钮、拉拉杆、喂动物等。\n注意：target 和 item 参数请使用英文注册名。",
                Map.of("target", "目标方块注册名或实体名，如 flower_pot", "item", "手持物品注册名（可选），如 dandelion"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要指定目标");
                    String target = args[0];
                    String item = args.length >= 2 ? args[1] : null;
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new InteractTask(target, item));
                    return ToolResult.success("开始交互 " + target + (item != null ? " + " + item : "") + "，引擎自动执行。");
                }));

        // === 家 & 设置（仍走命令转发） ===
        tools.put("set_home", toolDef("set_home",
                "设置AI Bot的家坐标。用户说设家/设置家/回家时使用。",
                Map.of("x", "X坐标（不填则设为当前位置）", "y", "Y坐标", "z", "Z坐标"),
                args -> {
                    if (args.length >= 3) {
                        sendBotCmd("sethome " + args[0] + " " + args[1] + " " + args[2]);
                    } else {
                        sendBotCmd("sethome");
                    }
                    return ToolResult.success("已设置Bot的家坐标");
                }));

        tools.put("home_mode", toolDef("home_mode",
                "切换AI Bot的住家模式开关。开启后Bot不会离开家的48格范围。用户说住家模式/在家时使用。",
                Map.of(),
                args -> {
                    sendBotCmd("homemode");
                    return ToolResult.success("已切换Bot住家模式");
                }));

        tools.put("hunt", toolDef("hunt",
                "打猎。自动寻找附近24格内的动物并攻击获取食物/掉落物，杀完自动拾取掉落物。可用 target 指定动物类型（sheep/cow/pig/chicken/rabbit），count 指定杀够数量。用户说打猎/打羊/杀羊取毛时使用此工具。",
                Map.of("target", "目标动物类型（可选）：sheep/cow/pig/chicken/rabbit，不填则任意动物", "count", "杀够数量（可选），默认不限"),
                args -> {
                    String target = args.length >= 1 && !args[0].isBlank() ? args[0] : null;
                    int count = 0;
                    if (args.length >= 2) {
                        try { count = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
                    }
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new HuntTask(target, count));
                    String desc = target != null ? "打猎 " + target + (count > 0 ? " x" + count : "") : "开始打猎";
                    return ToolResult.success(desc + "，引擎自动执行，杀完自动拾取掉落物。");
                }));

        tools.put("kill_monster", toolDef("kill_monster",
                "打怪/战斗。引擎自动寻找附近32格内的敌对生物（僵尸/骷髅/苦力怕等）并攻击。自动管理血量：残血时逃跑→进食回血→没食物就回家睡觉恢复。用户说打怪/战斗/打僵尸时使用此工具。",
                Map.of("count", "击杀数量，默认27"),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.setTask(new CombatTask());
                    return ToolResult.success("开始打怪模式，引擎自动执行，残血自动逃跑/进食/回家。");
                }));

        // === P0 新增功能：放置方块、熔炉、容器 ===
        tools.put("place_block", toolDef("place_block",
                "放置方块。从背包中取出指定方块并放置到指定位置。用户说放方块/建造时使用此工具。",
                Map.of("block", "方块名称（如 oak_planks, stone）", "x", "X坐标", "y", "Y坐标", "z", "Z坐标"),
                args -> {
                    if (args.length < 4) return ToolResult.error("需要 block x y z 四个参数");
                    String block = args[0];
                    int x, y, z;
                    try {
                        x = Integer.parseInt(args[1]);
                        y = Integer.parseInt(args[2]);
                        z = Integer.parseInt(args[3]);
                    } catch (NumberFormatException e) {
                        return ToolResult.error("坐标格式错误");
                    }
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.coordinator.start("place_block", new String[]{block, String.valueOf(x), String.valueOf(y), String.valueOf(z)}, bot);
                    return ToolResult.success("开始放置方块 " + block + " 到 [" + x + "," + y + "," + z + "]");
                }));

        tools.put("furnace", toolDef("furnace",
                "使用熔炉。导航到附近熔炉，放入原料和燃料，等待烧炼完成后取出产物。用户说烧炼/熔炉/炼铁时使用此工具。",
                Map.of("input", "原料名称（如 iron_ore, raw_iron）", "fuel", "燃料名称（如 coal, charcoal）", "count", "数量，默认1"),
                args -> {
                    if (args.length < 2) return ToolResult.error("需要 input fuel 两个参数");
                    String input = args[0];
                    String fuel = args[1];
                    int count = 1;
                    if (args.length >= 3) {
                        try { count = Integer.parseInt(args[2]); } catch (NumberFormatException ignored) {}
                    }
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    bot.coordinator.start("furnace", new String[]{input, fuel, String.valueOf(count)}, bot);
                    return ToolResult.success("开始使用熔炉烧炼 " + input + " x" + count + "，燃料：" + fuel);
                }));

        tools.put("container", toolDef("container",
                "操作容器（箱子/桶等）。存入或取出物品。用户说存箱子/取箱子/整理背包时使用此工具。",
                Map.of("operation", "操作类型：store（存入）或 retrieve（取出）", "item", "物品名称（store 时必填，retrieve 时可选）", "count", "数量，默认1"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要 operation 参数");
                    String operation = args[0];
                    String item = args.length >= 2 ? args[1] : null;
                    int count = 1;
                    if (args.length >= 3) {
                        try { count = Integer.parseInt(args[2]); } catch (NumberFormatException ignored) {}
                    }
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");
                    String[] actionArgs = item != null ? new String[]{operation, item, String.valueOf(count)} : new String[]{operation, String.valueOf(count)};
                    bot.coordinator.start("container", actionArgs, bot);
                    return ToolResult.success("开始" + (operation.equals("store") ? "存入" : "取出") + "物品" + (item != null ? "：" + item : "") + " x" + count);
                }));

        // === 本地执行的工具 ===
        tools.put("say", toolDef("say",
                "在聊天框说话。",
                Map.of("message", "要说的内容"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要消息内容");
                    String message = String.join(" ", args);
                    sayToPublic(message);
                    return ToolResult.success("已发送消息");
                }));

        tools.put("check_inventory", toolDef("check_inventory",
                "检查AI Bot自己的背包物品。仅当用户明确问背包/物品时使用。",
                Map.of(),
                args -> {
                    var level = Minecraft.getInstance().level;
                    if (level == null) return ToolResult.error("世界未加载");
                    // 查找世界中的 Bot 实体
                    AiBotEntity bot = null;
                    for (Entity e : level.entitiesForRendering()) {
                        if (e instanceof AiBotEntity) {
                            bot = (AiBotEntity) e;
                            break;
                        }
                    }
                    if (bot == null) return ToolResult.error("Bot未找到，请先生成Bot");

                    // 读取背包数据：优先从集成服务端读取真实数据（单机模式），
                    // 因为客户端的 SimpleContainer 不会自动同步服务端的变更
                    SimpleContainer inv;
                    try {
                        var mc = Minecraft.getInstance();
                        var server = mc.getSingleplayerServer();
                        if (server != null) {
                            var serverLevel = server.getLevel(level.dimension());
                            if (serverLevel != null) {
                                var serverEntity = serverLevel.getEntity(bot.getId());
                                if (serverEntity instanceof AiBotEntity serverBot) {
                                    inv = serverBot.getInventory();
                                } else {
                                    inv = bot.getInventory();
                                }
                            } else {
                                inv = bot.getInventory();
                            }
                        } else {
                            inv = bot.getInventory();
                        }
                    } catch (Exception e) {
                        inv = bot.getInventory();
                    }

                    int empty = 0;
                    StringBuilder hotbar = new StringBuilder();
                    StringBuilder storage = new StringBuilder();
                    int size = inv.getContainerSize();
                    for (int i = 0; i < size; i++) {
                        ItemStack stack = inv.getItem(i);
                        if (stack.isEmpty()) { empty++; }
                        else {
                            String name = stack.getHoverName().getString();
                            String entry = name + "x" + stack.getCount();
                            if (i < 9) {
                                if (hotbar.length() > 0) hotbar.append(",");
                                hotbar.append(entry);
                            } else {
                                if (storage.length() > 0) storage.append(",");
                                storage.append(entry);
                            }
                        }
                    }
                    Map<String, Object> data = new HashMap<>();
                    data.put("total_slots", size);
                    data.put("empty_slots", empty);
                    String desc = empty + "/" + size + "空";
                    if (hotbar.length() > 0) desc += " 快捷栏:" + hotbar;
                    if (storage.length() > 0) desc += " | 背包:" + storage;
                    return ToolResult.success(desc, data);
                }));

        tools.put("check_status", toolDef("check_status",
                "检查生命值和饥饿值。仅当用户明确问血量/状态时使用。",
                Map.of(),
                args -> {
                    var player = Minecraft.getInstance().player;
                    if (player == null) return ToolResult.error("玩家未就绪");
                    Map<String, Object> data = new HashMap<>();
                    // 读取 Bot 自身状态（Bot 才是 AI 在游戏里的化身），而不是玩家状态
                    AiBotEntity bot = findBot();
                    if (bot != null) {
                        data.put("health", (int) bot.getHealth());
                        data.put("max_health", (int) bot.getMaxHealth());
                        data.put("x", (int) bot.getX());
                        data.put("y", (int) bot.getY());
                        data.put("z", (int) bot.getZ());
                        data.put("dimension", bot.level().dimension().location().toString());
                        // Bot 真实饥饿值（PathfinderMob 无 FoodData，由 AiBotEntity 自定义维护）
                        data.put("hunger", bot.getHunger());
                        data.put("saturation", (int) bot.getSaturation());
                        return ToolResult.success("生命值：" + (int) bot.getHealth() + "/" + (int) bot.getMaxHealth()
                                + " 位置：" + (int) bot.getX() + "," + (int) bot.getY() + "," + (int) bot.getZ()
                                + " 饥饿值：" + bot.getHunger(), data);
                    }
                    // 没找到 Bot 时用玩家数据兜底
                    data.put("health", (int) player.getHealth());
                    data.put("max_health", (int) player.getMaxHealth());
                    data.put("hunger", player.getFoodData().getFoodLevel());
                    data.put("saturation", (int) player.getFoodData().getSaturationLevel());
                    data.put("x", (int) player.getX());
                    data.put("y", (int) player.getY());
                    data.put("z", (int) player.getZ());
                    data.put("dimension", player.level().dimension().location().toString());
                    return ToolResult.success("生命值：" + (int) player.getHealth() + "/" + (int) player.getMaxHealth()
                            + " 饥饿值：" + player.getFoodData().getFoodLevel(), data);
                }));

        tools.put("get_position", toolDef("get_position",
                "获取AI Bot当前的坐标位置（X，Y，Z）和所在维度。用户问'你在哪'或需要知道坐标时使用。",
                Map.of(),
                args -> {
                    var level = Minecraft.getInstance().level;
                    if (level == null) return ToolResult.error("世界未加载");
                    AiBotEntity bot = null;
                    for (Entity e : level.entitiesForRendering()) {
                        if (e instanceof AiBotEntity) {
                            bot = (AiBotEntity) e;
                            break;
                        }
                    }
                    if (bot == null) return ToolResult.error("Bot未找到，请先生成Bot");
                    var pos = bot.blockPosition();
                    String dim = level.dimension().location().toString();
                    String desc = String.format("维度: %s 坐标: [%d, %d, %d]", dim, pos.getX(), pos.getY(), pos.getZ());
                    Map<String, Object> data = new HashMap<>();
                    data.put("x", pos.getX());
                    data.put("y", pos.getY());
                    data.put("z", pos.getZ());
                    data.put("dimension", dim);
                    return ToolResult.success(desc, data);
                }));

        tools.put("translate", toolDef("translate",
                "查询物品/方块的中英文名称。用户问'xxx的英文是什么'或'怎么用英文说xxx'时使用。也可用于验证名称是否正确。",
                Map.of("name", "中文名称或英文注册名，如'花盆'或'flower_pot'"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要指定名称");
                    String query = String.join(" ", args);
                    String blockId = TranslationDictionary.translateBlock(query);
                    String itemId = TranslationDictionary.translateItem(query);
                    String blockCN = TranslationDictionary.getBlockCN(query);
                    String itemCN = TranslationDictionary.getItemCN(query);

                    StringBuilder result = new StringBuilder();
                    if (blockId != null) {
                        result.append("方块: ").append(blockId).append("\n");
                    }
                    if (itemId != null) {
                        result.append("物品: ").append(itemId).append("\n");
                    }
                    if (blockCN != null) {
                        result.append("中文名: ").append(blockCN).append(" (").append(query).append(")\n");
                    }
                    if (itemCN != null) {
                        result.append("中文名: ").append(itemCN).append(" (").append(query).append(")\n");
                    }
                    if (result.length() == 0) {
                        List<String> suggestions = TranslationDictionary.suggest(query);
                        if (!suggestions.isEmpty()) {
                            result.append("未找到精确匹配，以下是相似结果:\n");
                            for (String s : suggestions) {
                                result.append("  - ").append(s).append("\n");
                            }
                        } else {
                            return ToolResult.success("未找到匹配的物品或方块：" + query);
                        }
                    }
                    return ToolResult.success(result.toString());
                }));

        // === 查配方（解决大模型对 MC 合成表记忆不可靠：AI 不知道怎么造时主动查） ===
        tools.put("query_recipe", toolDef("query_recipe",
                "查询物品的合成配方。输入物品名（中文/英文/注册名均可），返回该物品需要什么材料、各需要多少，以及子材料是否还能再合成。AI 不确定某物品怎么获得、怎么造时使用此工具。",
                Map.of("item", "物品名，如 bed/床/minecraft:bed"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要指定物品名称");
                    String item = String.join(" ", args);
                    var level = Minecraft.getInstance().level;
                    if (level == null) return ToolResult.error("世界未加载");
                    String text = com.aibot.mod.task.RecipeQuery.query(level, item);
                    return ToolResult.success(text);
                }));

        // === 知识 & 学习 ===
        tools.put("ask", toolDef("ask",
                "向玩家提出问题，等待玩家回答。当遇到不了解的方块、不确定怎么做、需要玩家指导时使用。",
                Map.of("question", "要问的问题"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要问题内容");
                    String question = String.join(" ", args);
                    sayToPublic("❓ " + question + " （请告诉我答案~）");
                    return ToolResult.success("已向玩家提问，等待回答");
                }));

        tools.put("need", toolDef("need",
                "向玩家请求物品。当需要某个物品但没有时，走到玩家面前告诉玩家需要什么。",
                Map.of("item", "需要的物品名称"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要物品名");
                    String item = String.join(" ", args);
                    sayToPublic("我需要 " + item + "，能丢给我吗？");
                    sendBotCmd("need");
                    return ToolResult.success("已向玩家请求物品: " + item);
                }));

        tools.put("identify", toolDef("identify",
                "识别玩家视线正对着的方块/物品。查看玩家在看什么，返回方块名称、注册名等信息。",
                Map.of(),
                args -> {
                    var mc = Minecraft.getInstance();
                    var player = mc.player;
                    if (player == null) return ToolResult.error("玩家未就绪");

                    var hitResult = mc.hitResult;
                    if (hitResult == null) return ToolResult.error("玩家没有看着任何方块");

                    if (hitResult.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK) {
                        var blockHit = (net.minecraft.world.phys.BlockHitResult) hitResult;
                        var pos = blockHit.getBlockPos();
                        var state = player.level().getBlockState(pos);
                        var block = state.getBlock();
                        var registryName = net.minecraftforge.registries.ForgeRegistries.BLOCKS.getKey(block);
                        var displayName = block.getName().getString();

                        StringBuilder info = new StringBuilder();
                        info.append("方块: ").append(displayName);
                        info.append(" (").append(registryName).append(")");
                        info.append("\n坐标: ").append(pos.getX()).append(", ").append(pos.getY()).append(", ").append(pos.getZ());
                        return ToolResult.success(info.toString());
                    } else {
                        return ToolResult.error("玩家没有看着方块");
                    }
                }));

        // === 模组配方扫描 ===
        tools.put("scan_recipes", toolDef("scan_recipes",
                "扫描已安装模组的配方（森罗物语等），将配方加入知识库。用户说扫描配方/看看有什么菜谱时使用。",
                Map.of("mod", "模组ID，如 kaleidoscope_cookery，不填则扫描全部已知模组"),
                args -> {
                    String modFilter = args.length > 0 ? args[0] : "";
                    List<RecipeScanner.ScannedRecipe> allRecipes = RecipeScanner.scanAll();
                    List<RecipeScanner.ScannedRecipe> filtered;
                    if (modFilter != null && !modFilter.isEmpty()) {
                        String f = modFilter;
                        filtered = new ArrayList<>();
                        for (var r : allRecipes) {
                            if (r.id.startsWith(f + ":")) filtered.add(r);
                        }
                    } else {
                        filtered = allRecipes;
                    }
                    if (filtered.isEmpty()) {
                        return ToolResult.success("没有扫描到模组配方。" + (modFilter.isEmpty() ? "" : " 模组: " + modFilter));
                    }
                    // 导入到知识库
                    String knowledge = RecipeScanner.toKnowledgeText(filtered);
                    // 也缓存到文件
                    Path logDir = Path.of(Minecraft.getInstance().gameDirectory.getAbsolutePath(), "ai_bot", "logs");
                    RecipeScanner.saveCache(filtered, logDir.resolve("scanned_recipes.json"));
                    return ToolResult.success("扫描到 " + filtered.size() + " 个配方，已加入知识库。类型: " +
                            filtered.stream().map(r -> r.type).distinct().toList());
                }));

        // === 任务书扫描 + 任务系统分析 ===
        tools.put("scan_quests", toolDef("scan_quests",
                "扫描 FTB Quests 任务书并进行可行性分析，获取所有任务的详细信息和需求。用户说任务书/任务/看任务/扫描任务时使用。返回可做/需条件/受阻任务分类。",
                Map.of(),
                args -> {
                    String result = taskQuestSystem.scanAndAnalyze();
                    if (result.startsWith("未检测到")) {
                        return ToolResult.success(result);
                    }
                    // 更新动态上下文，让 AI 知道任务状态
                    updateDynamicContext("tasks", taskQuestSystem.getContextForAI());
                    return ToolResult.success(result);
                }));

        tools.put("check_quests", toolDef("check_quests",
                "查看已扫描的任务书详情。用户说查看任务/任务列表/当前任务时使用。需要先调用 scan_quests 扫描任务书。",
                Map.of(),
                args -> {
                    var mc = net.minecraft.client.Minecraft.getInstance();
                    var cachePath = java.nio.file.Path.of(mc.gameDirectory.getAbsolutePath(), "ai_bot", "quests_cache.json");
                    var data = QuestScanner.loadCache(cachePath);
                    if (data == null || data.chapters.isEmpty()) {
                        return ToolResult.success("暂无任务数据，请先调用 scan_quests 扫描任务书。");
                    }
                    return ToolResult.success(QuestScanner.formatForAI(data));
                }));

        // === 任务系统（分析+执行+追踪） ===
        tools.put("do_task", toolDef("do_task",
                "开始执行指定任务。用户说做任务/去做/执行任务时使用。需要先调用 scan_quests 扫描任务书。参数 quest 是任务标题，精确匹配。",
                Map.of("quest", "任务标题，如\"收集64个圆石\""),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要指定任务标题");
                    String title = String.join(" ", args).trim();
                    String result = taskQuestSystem.startTask(title);
                    if (result == null) return ToolResult.error("找不到任务: " + title);
                    // 更新动态上下文，让 AI 知道当前执行状态
                    updateDynamicContext("tasks", taskQuestSystem.getContextForAI());
                    return ToolResult.success(result);
                }));

        tools.put("check_tasks", toolDef("check_tasks",
                "查看任务系统状态。用户问任务怎么样了/进度/完成了吗/还有什么任务时使用。返回当前可做任务列表、受阻任务和正在执行的任务进度。",
                Map.of(),
                args -> {
                    String summary = taskQuestSystem.formatSummaryForAI();
                    if (summary.isEmpty()) {
                        return ToolResult.success("暂无任务数据，请先调用 scan_quests 扫描任务书。");
                    }
                    return ToolResult.success(summary);
                }));

        tools.put("get_next_doable", toolDef("get_next_doable",
                "获取当前可做的下一个任务。用户说有什么我能做的/下个任务/推荐任务时使用。返回优先级最高的可做任务和建议。",
                Map.of(),
                args -> {
                    String names = taskQuestSystem.getDoableNames();
                    if (names.isEmpty()) {
                        return ToolResult.success("当前没有可做的任务。可能有任务受阻或等待完成。使用 check_tasks 查看详情。");
                    }
                    int count = taskQuestSystem.getDoableCount();
                    String first = names.split("[、，]")[0];
                    return ToolResult.success("有 " + count + " 个任务可以做。推荐: " + first + "。执行 do_task 命令并指定任务标题即可。可做任务: " + names);
                }));

        // === 环境扫描 ===
        tools.put("scan_environment", toolDef("scan_environment",
                "扫描 Bot 周围的地表环境。用户问周围环境/附近有什么/周围有什么/当前在哪时使用。返回群系、时间、天气、树木、裸露矿石、作物、建筑、动物、怪物等信息。",
                Map.of("radius", "扫描半径（可选，默认20，范围5-50）"),
                args -> {
                    AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("Bot 不存在，请先召唤 Bot");
                    int radius = EnvironmentScanner.DEFAULT_RADIUS;
                    if (args.length > 0 && !args[0].isEmpty()) {
                        try {
                            radius = Math.max(5, Math.min(50, Integer.parseInt(args[0])));
                        } catch (NumberFormatException ignored) {}
                    }
                    var result = EnvironmentScanner.scan(bot.level(), bot.blockPosition(), radius);
                    updateDynamicContext("environment", EnvironmentScanner.formatForAI(result));
                    return ToolResult.success("环境已更新，我已了解当前周围的情况。");
                }));

        // === 烹饪引擎 ===
        tools.put("cook", toolDef("cook",
                "烹饪食物。用户说做饭/炒菜/烹饪/做菜/煮汤时使用。引擎会自动检查背包和附近箱子找材料、找炉灶、点火、放锅、倒油、下料、翻炒、盛出。如果背包里没有材料，会自动搜索附近的箱子；如果箱子也没有，才会问玩家。所以即使你看不到背包里有材料，也直接调用 cook。",
                Map.of("recipe", "配方名称（如青椒炒肉），或食物名称"),
                args -> {
                    String recipeName = args.length > 0 ? args[0] : "";
                    if (recipeName.isEmpty()) return ToolResult.error("请指定要做的菜名");

                    // 从扫描缓存查找配方
                    Path logDir = Path.of(Minecraft.getInstance().gameDirectory.getAbsolutePath(), "ai_bot", "logs");
                    List<RecipeScanner.ScannedRecipe> scanned = RecipeScanner.loadCache(logDir.resolve("scanned_recipes.json"));

                    // 重新扫描以获得中文名（缓存只保存英文ID，中文名需运行时获取）
                    if (!scanned.isEmpty() && (scanned.get(0).cnOutput == null || scanned.get(0).cnOutput.isEmpty())) {
                        List<RecipeScanner.ScannedRecipe> fresh = RecipeScanner.scanAll();
                        if (!fresh.isEmpty()) {
                            RecipeScanner.saveCache(fresh, logDir.resolve("scanned_recipes.json"));
                            scanned = fresh;
                        }
                    }

                    // 收集所有匹配的配方（所有烹具类型）
                    String query = recipeName.toLowerCase();
                    List<RecipeScanner.ScannedRecipe> allMatches = new ArrayList<>();
                    for (var sr : scanned) {
                        // 只处理我们支持的类型：pot（炒锅）、stockpot（炖锅）、chopping_board（砧板）
                        if (!"pot".equals(sr.type) && !"flex_pot".equals(sr.type) && !"oil_pot".equals(sr.type)
                            && !"stockpot".equals(sr.type) && !"flex_stockpot".equals(sr.type)
                            && !"chopping_board".equals(sr.type))
                            continue;
                        String cn = sr.cnDisplay().toLowerCase();
                        String search = sr.searchText();
                        if (cn.contains(query) || search.contains(query)
                            || sr.id.toLowerCase().contains(query)
                            || sr.shortName.toLowerCase().contains(query)) {
                            allMatches.add(sr);
                        }
                    }

                    // 如果没有全字匹配，尝试部分匹配
                    if (allMatches.isEmpty() && query.length() >= 2) {
                        for (var sr : scanned) {
                            String search = sr.searchText();
                            for (int i = 0; i <= query.length() - 2; i++) {
                                if (search.contains(query.substring(i, i + 2))) {
                                    allMatches.add(sr);
                                    break;
                                }
                            }
                        }
                    }

                    // 从多个匹配中选最优：原料越多越好，避免选到成品组装配方
                    RecipeScanner.ScannedRecipe matched = null;
                    if (!allMatches.isEmpty()) {
                        // 去重（同一配方可能多次匹配）
                        allMatches = new ArrayList<>(new LinkedHashSet<>(allMatches));
                        // 按原料数量降序排列（烹饪配方原料多，组装配方原料少）
                        allMatches.sort((a, b) -> {
                            // 优先：原料多的
                            int cmp = Integer.compare(b.ingredients.size(), a.ingredients.size());
                            if (cmp != 0) return cmp;
                            // 其次：ID短的（去掉饭/面等后缀）
                            return Integer.compare(a.id.length(), b.id.length());
                        });
                        matched = allMatches.get(0);
                        // 如果最优匹配的原料都是成品，跳过
                        if (matched.ingredients.size() <= 2) {
                            boolean allFinished = matched.ingredients.stream().allMatch(id ->
                                id.contains("stir_fried") || id.contains("cooked") || id.contains("roasted")
                                || id.contains("fried") || id.contains("rice_bowl") || id.contains("rice"));
                            if (allFinished && allMatches.size() > 1) {
                                // 尝试下一个配方
                                for (int i = 1; i < allMatches.size(); i++) {
                                    var alt = allMatches.get(i);
                                    if (alt.ingredients.size() > matched.ingredients.size()) {
                                        matched = alt;
                                        break;
                                    }
                                }
                            }
                        }
                    }

                    if (matched == null) {
                        // 列出可用的pot类型配方供参考
                        var potRecipes = scanned.stream()
                            .filter(r -> "pot".equals(r.type))
                            .map(r -> r.cnOutput.isEmpty() ? r.shortName : r.cnOutput)
                            .limit(10).toList();
                        return ToolResult.success("未找到配方: " + recipeName
                            + "。可用的锅配方: " + potRecipes
                            + "。请用 scan_recipes 重新扫描，或指定精确名称。");
                    }

                    List<String> ingredients = new ArrayList<>(matched.ingredients);

                    // 确定烹具类型
                    com.aibot.mod.task.CookTask.CookwareType cookwareType = switch (matched.type) {
                        case "stockpot", "flex_stockpot" -> com.aibot.mod.task.CookTask.CookwareType.STOCKPOT;
                        case "chopping_board" -> com.aibot.mod.task.CookTask.CookwareType.CHOPPING;
                        default -> com.aibot.mod.task.CookTask.CookwareType.POT;
                    };

                    // 创建烹饪任务并分配给 Bot
                    com.aibot.mod.entity.AiBotEntity bot = findBot();
                    if (bot == null) return ToolResult.error("未找到Bot实体");

                    CookTask task = new CookTask(matched.cnOutput.isEmpty() ? recipeName : matched.cnOutput, ingredients,
                        matched.output, matched.carrier, cookwareType);
                    bot.setTask(task);

                    return ToolResult.success("开始烹饪 " + (matched.cnOutput.isEmpty() ? recipeName : matched.cnOutput)
                        + "，材料: " + ingredients + "，引擎自动执行。");
                }));

        tools.put("give_item", toolDef("give_item",
                "把身上的指定物品丢给玩家。当玩家说\"把xxx给我\"、\"给我xxx\"等索要物品时使用。必须先确认背包装了该物品。",
                Map.of("item", "物品ID或中文名，如 minecraft:diamond 或 钻石", "count", "数量，默认1"),
                args -> {
                    if (args.length < 1) return ToolResult.error("需要指定物品名称");
                    String itemName = args[0];
                    int count = parseIntArg(args, 1, 1);

                    // 尝试解析物品ID：如果没带冒号则尝试模糊匹配
                    String itemId = itemName;
                    if (!itemId.contains(":")) {
                        String lower = itemId.toLowerCase();
                        for (var entry : ForgeRegistries.ITEMS.getEntries()) {
                            String key = entry.getKey().location().toString();
                            String path = entry.getKey().location().getPath();
                            if (key.equalsIgnoreCase(itemId) || path.equalsIgnoreCase(itemId)
                                    || path.contains(lower)) {
                                itemId = key;
                                break;
                            }
                        }
                    }

                    // 在客户端检查 bot 是否有该物品（先验证再发命令）
                    var bot = findBot();
                    if (bot == null) return ToolResult.error("未找到附近的AI Bot");

                    // 读取真实背包数据（优先服务端）
                    SimpleContainer inv;
                    try {
                        var mc = Minecraft.getInstance();
                        var server = mc.getSingleplayerServer();
                        if (server != null) {
                            var serverLevel = server.getLevel(mc.level.dimension());
                            if (serverLevel != null) {
                                var serverEntity = serverLevel.getEntity(bot.getId());
                                if (serverEntity instanceof AiBotEntity serverBot) {
                                    inv = serverBot.getInventory();
                                } else {
                                    inv = bot.getInventory();
                                }
                            } else {
                                inv = bot.getInventory();
                            }
                        } else {
                            inv = bot.getInventory();
                        }
                    } catch (Exception e) {
                        inv = bot.getInventory();
                    }

                    int totalCount = 0;
                    String matchedId = itemId;
                    // 先用注册名匹配
                    for (int i = 0; i < inv.getContainerSize(); i++) {
                        ItemStack stack = inv.getItem(i);
                        if (!stack.isEmpty()) {
                            String regName = ForgeRegistries.ITEMS.getKey(stack.getItem()).toString();
                            if (regName.equals(itemId)) {
                                totalCount += stack.getCount();
                            }
                        }
                    }
                    // 如果注册名没匹配到，尝试用物品显示名（中文名）匹配
                    if (totalCount == 0) {
                        for (int i = 0; i < inv.getContainerSize(); i++) {
                            ItemStack stack = inv.getItem(i);
                            if (!stack.isEmpty()) {
                                String displayName = stack.getHoverName().getString();
                                if (displayName.contains(itemName) || itemName.contains(displayName)) {
                                    totalCount += stack.getCount();
                                    if (matchedId.equals(itemId)) {
                                        matchedId = ForgeRegistries.ITEMS.getKey(stack.getItem()).toString();
                                    }
                                }
                            }
                        }
                    }

                    if (totalCount == 0) {
                        return ToolResult.error("我身上没有 " + itemName + " (ID: " + itemId + ")");
                    }

                    int giveCount = Math.min(count, totalCount);
                    sendBotCmd("give " + matchedId + " " + giveCount);
                    return ToolResult.success("已把 " + giveCount + " 个 " + itemName + " 放入你的背包~");
                }));

        // === 脚本 ===
        ScriptEngine.reload();
        for (var entry : ScriptEngine.getAll().entrySet()) {
            tools.put(entry.getKey().toLowerCase(), new ScriptRunner(entry.getValue()));
        }

        // === 设置页面 ===
        tools.put("!settings", toolDef("!settings", "", Map.of(), args -> {
            Minecraft.getInstance().execute(() ->
                Minecraft.getInstance().setScreen(new com.aibot.mod.client.AiBotSettingsScreen()));
            return ToolResult.success("");
        }));

        tools.put("!drive_goto", toolDef("!drive_goto",
                "Baritone寻路到坐标：!drive_goto x y z", Map.of(), args -> {
            if (args.length < 3) return ToolResult.error("用法: !drive_goto x y z");
            try {
                double x = Double.parseDouble(args[0]);
                double y = Double.parseDouble(args[1]);
                double z = Double.parseDouble(args[2]);
                Minecraft.getInstance().execute(() -> say(BaritoneDriver.gotoPos(x, y, z)));
                return ToolResult.success("");
            } catch (NumberFormatException e) {
                return ToolResult.error("坐标格式错误");
            }
        }));

        tools.put("!drive_mine", toolDef("!drive_mine",
                "Baritone挖指定方块N个：!drive_mine 方块ID 数量", Map.of(), args -> {
            String block = args.length > 0 ? args[0] : "";
            int count = 16;
            if (args.length > 1) {
                try { count = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
            }
            final int fcount = count;
            Minecraft.getInstance().execute(() -> say(BaritoneDriver.mine(block, fcount)));
            return ToolResult.success("");
        }));

        tools.put("!drive_stop", toolDef("!drive_stop", "停止Baritone一切动作", Map.of(), args -> {
            Minecraft.getInstance().execute(() -> say(BaritoneDriver.stop()));
            return ToolResult.success("");
        }));

        tools.put("!drive_command", toolDef("!drive_command",
                "执行任意Baritone命令：!drive_command 命令", Map.of(), args -> {
            String cmd = String.join(" ", args);
            Minecraft.getInstance().execute(() -> say(BaritoneDriver.executeCommand(cmd)));
            return ToolResult.success("");
        }));

        tools.put("!drive_store", toolDef("!drive_store",
                "存物品到最近箱子：!drive_store 物品ID 数量（数量不填=全部）", Map.of(), args -> {
            String item = args.length > 0 ? args[0] : "";
            int count = 0;
            if (args.length > 1) {
                try { count = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
            }
            final int fcount = count;
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> ChestService.store(sp, item, fcount, msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始存入 " + item + (fcount > 0 ? " x" + fcount : "（全部）"));
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!drive_take", toolDef("!drive_take",
                "从最近箱子取物品：!drive_take 物品ID 数量（数量不填=全部）", Map.of(), args -> {
            String item = args.length > 0 ? args[0] : "";
            int count = 0;
            if (args.length > 1) {
                try { count = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
            }
            final int fcount = count;
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> ChestService.take(sp, item, fcount, msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始取出 " + item + (fcount > 0 ? " x" + fcount : "（全部）"));
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!drive_smelt", toolDef("!drive_smelt",
                "烧炼物品：!drive_smelt 材料 数量（数量不填=全部；自动选高炉/烟熏炉/熔炉，烧完自动取并提示）", Map.of(), args -> {
            String item = args.length > 0 ? args[0] : "";
            int count = 0;
            if (args.length > 1) {
                try { count = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
            }
            final int fcount = count;
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> SmeltService.smelt(sp, item, fcount, msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始烧炼 " + item + (fcount > 0 ? " x" + fcount : "（全部）") + "，烧完会提示");
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!drive_farm", toolDef("!drive_farm",
                "种地/收获：!drive_farm harvest 收获成熟作物（自动补种）/ plant 种地（自动找种子）/ all 先收后种（默认）。可加 作物 限定（wheat/小麦等）", Map.of(), args -> {
            String mode = args.length > 0 ? args[0] : "all";
            String crop = args.length > 1 ? args[1] : "";
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> FarmService.farm(sp, mode, "", crop, 0, msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始处理农田: " + mode + (crop.isEmpty() ? "" : "（" + crop + "）"));
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!drive_base_set", toolDef("!drive_base_set",
                "划定基地：!drive_base_set x z [y]——以该坐标为中心划 21×21 基地（1 区=左上角建房子），之后 drive_build 指定区建建筑", Map.of(), args -> {
            if (args.length < 2) return ToolResult.error("用法: !drive_base_set x z [y]");
            try {
                int x = Integer.parseInt(args[0]);
                int z = Integer.parseInt(args[1]);
                int y = args.length > 2 ? Integer.parseInt(args[2]) : 64;
                var server = Minecraft.getInstance().getSingleplayerServer();
                var sp = currentServerPlayer();
                if (server != null && sp != null) {
                    final int fx = x, fy = y, fz = z;
                    server.execute(() -> BlueprintService.baseSet(sp, fx, fy, fz,
                            msg -> {}, msg -> Minecraft.getInstance().execute(() -> say(msg))));
                    return ToolResult.success("开始划定基地 (" + x + "," + y + "," + z + ")");
                }
                return ToolResult.error("无法获取服务端玩家");
            } catch (NumberFormatException e) {
                return ToolResult.error("坐标格式错误");
            }
        }));

        tools.put("!drive_build", toolDef("!drive_build",
                "基地建造：!drive_build 建筑名 [区号]——home=在1区建房子，farm=建农田（不填区号自动找空区）", Map.of(), args -> {
            String building = args.length > 0 ? args[0] : "";
            int cell = args.length > 1 ? Integer.parseInt(args[1]) : 0;
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> BlueprintService.buildBase(sp, building, cell,
                        msg -> Minecraft.getInstance().execute(() -> say(msg)),
                        msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始建造 " + building + (cell > 0 ? "（" + cell + " 区）" : ""));
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!drive_farm_build", toolDef("!drive_farm_build",
                "建造农田（自动选址）：每次只建一块——脚本从领地 2 区开始找第一个空余格子建 7×7 农田（中心挖坑放水+锄地），需要锄头和水桶", Map.of(), args -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> BlueprintService.buildFarm(sp, 0,
                        msg -> Minecraft.getInstance().execute(() -> say(msg)),
                        msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始建造农田（自动选址）");
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!drive_territory_restore", toolDef("!drive_territory_restore",
                "区域还原：!drive_territory_restore 格子编号（1~9）——把该 7×7 区域恢复成整平后的泥土平面（凸起挖掉、凹陷垫土、耕地/水/草全清），改建前用它清场", Map.of(), args -> {
            int cell = args.length > 0 ? Integer.parseInt(args[0]) : 2;
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> BlueprintService.restoreRegion(sp, cell,
                        msg -> Minecraft.getInstance().execute(() -> say(msg)),
                        msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始还原区域 " + cell);
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!drive_place", toolDef("!drive_place",
                "放置方块：!drive_place 方块 x y z（自动走过去、手持、找支撑面、放置）", Map.of(), args -> {
            if (args.length < 4) return ToolResult.error("用法: !drive_place 方块 x y z");
            try {
                String block = args[0];
                int x = Integer.parseInt(args[1]);
                int y = Integer.parseInt(args[2]);
                int z = Integer.parseInt(args[3]);
                var server = Minecraft.getInstance().getSingleplayerServer();
                var sp = currentServerPlayer();
                if (server != null && sp != null) {
                    server.execute(() -> PlaceService.place(sp, block, x, y, z, msg -> Minecraft.getInstance().execute(() -> say(msg))));
                    return ToolResult.success("开始放置 " + block + " 到 (" + x + "," + y + "," + z + ")");
                }
                return ToolResult.error("无法获取服务端玩家");
            } catch (NumberFormatException e) {
                return ToolResult.error("坐标格式错误");
            }
        }));

        tools.put("!blueprint_materials", toolDef("!blueprint_materials",
                "查蓝图需要的材料清单（不建房）：!blueprint_materials 名字", Map.of(), args -> {
            String name = args.length > 0 ? args[0] : "";
            if (name.isBlank()) return ToolResult.error("用法: !blueprint_materials 名字");
            say(BlueprintService.materials(name));
            return ToolResult.success("");
        }));

        tools.put("!blueprint_save", toolDef("!blueprint_save",
                "保存预制房蓝图：站在房子中间执行 !blueprint_save 名字 [宽 高 深]（默认 11 9 11，扫描非空气方块）", Map.of(), args -> {
            if (args.length < 1) return ToolResult.error("用法: !blueprint_save 名字 [宽 高 深]");
            String name = args[0];
            int w = 11, h = 9, d = 11;
            if (args.length >= 4) {
                try {
                    w = Integer.parseInt(args[1]);
                    h = Integer.parseInt(args[2]);
                    d = Integer.parseInt(args[3]);
                } catch (NumberFormatException ignored) {}
            }
            var sp = currentServerPlayer();
            if (sp != null) {
                say(BlueprintService.save(sp, name, w, h, d));
                return ToolResult.success("");
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!territory_level", toolDef("!territory_level",
                "领地整平：把 21×21 领地用泥土填成一个大平面（避开房子区域），完成后自动保存领地蓝图", Map.of(), args -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> BlueprintService.territoryLevel(sp, n -> {},
                        msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始整平领地…");
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!territory_info", toolDef("!territory_info",
                "查看领地信息：21×21 范围、整平状态、维护蓝图名", Map.of(), args -> {
            say(TerritoryMemory.info(Minecraft.getInstance().getSingleplayerServer()));
            return ToolResult.success("");
        }));

        tools.put("!build_house", toolDef("!build_house",
                "算法建房（外壳）：!build_house x y z [宽 深 高] [材料] [门朝向north/south/east/west]。锚点=地面方块坐标，门与地齐平，默认7x7x7木板朝南", Map.of(), args -> {
            if (args.length < 3) return ToolResult.error("用法: !build_house x y z [宽 深 高] [材料] [朝向]");
            try {
                int x = Integer.parseInt(args[0]);
                int y = Integer.parseInt(args[1]);
                int z = Integer.parseInt(args[2]);
                int w = 7, d = 7, h = 5;
                String material = "";
                String facing = "";
                if (args.length >= 6) {
                    w = Integer.parseInt(args[3]);
                    d = Integer.parseInt(args[4]);
                    h = Integer.parseInt(args[5]);
                    if (args.length >= 7) material = args[6];
                    if (args.length >= 8) facing = args[7];
                }
                final int fw = w, fd = d, fh = h;
                final String fmat = material;
                final String ffacing = facing;
                var server = Minecraft.getInstance().getSingleplayerServer();
                var sp = currentServerPlayer();
                if (server != null && sp != null) {
                    server.execute(() -> BlueprintService.buildHouse(sp, x, y, z, fw, fd, fh, fmat, ffacing,
                            msg -> Minecraft.getInstance().execute(() -> say(msg)),
                            msg -> Minecraft.getInstance().execute(() -> say(msg))));
                    return ToolResult.success("开始建算法房 " + fw + "x" + fd + "x" + fh + " @ (" + x + "," + y + "," + z + ")");
                }
                return ToolResult.error("无法获取服务端玩家");
            } catch (NumberFormatException e) {
                return ToolResult.error("参数格式错误");
            }
        }));

        tools.put("!blueprint_build", toolDef("!blueprint_build",
                "回放预制房蓝图：!blueprint_build 名字 x y z [shell|all] [材料]。shell=只建外壳过夜；可指定材料替换（如 圆石）", Map.of(), args -> {
            if (args.length < 4) return ToolResult.error("用法: !blueprint_build 名字 x y z [shell|all] [材料]");
            try {
                String name = args[0];
                int x = Integer.parseInt(args[1]);
                int y = Integer.parseInt(args[2]);
                int z = Integer.parseInt(args[3]);
                String phase = args.length > 4 ? args[4] : "all";
                String material = args.length > 5 ? args[5] : "";
                var server = Minecraft.getInstance().getSingleplayerServer();
                var sp = currentServerPlayer();
                if (server != null && sp != null) {
                    server.execute(() -> BlueprintService.build(sp, name, x, y, z, phase, material,
                            msg -> Minecraft.getInstance().execute(() -> say(msg)),
                            msg -> Minecraft.getInstance().execute(() -> say(msg))));
                    return ToolResult.success("开始回放蓝图 " + name + " 到 (" + x + "," + y + "," + z + ")"
                            + (phase.equals("shell") ? "（外壳模式）" : "") + (material.isEmpty() ? "" : "（材料:" + material + "）"));
                }
                return ToolResult.error("无法获取服务端玩家");
            } catch (NumberFormatException e) {
                return ToolResult.error("坐标格式错误");
            }
        }));

        tools.put("!drive_eat", toolDef("!drive_eat",
                "吃东西：自动从背包找最好的食物吃到饱（饥饿≥15）", Map.of(), args -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> EatService.eat(sp, msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始进食…");
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!drive_hunt", toolDef("!drive_hunt",
                "猎杀动物：!drive_hunt 动物 数量（羊/牛/猪/鸡，自动装备武器、追击、收集掉落）", Map.of(), args -> {
            String target = args.length > 0 ? args[0] : "";
            int count = 0;
            if (args.length > 1) {
                try { count = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
            }
            final int fcount = count;
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> HuntService.hunt(sp, target, fcount, msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("开始猎杀" + (target.isEmpty() ? "附近动物" : target)
                        + (fcount > 0 ? " x" + fcount : ""));
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!home_info", toolDef("!home_info",
                "查看家的坐标（门/内部空间/蓝图），建房完成后自动设置", Map.of(), args -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            if (server != null) {
                server.execute(() -> say(HomeMemory.info(server)));
                return ToolResult.success("");
            }
            return ToolResult.error("无法获取服务器");
        }));

        tools.put("!drive_sleep", toolDef("!drive_sleep",
                "睡觉：从坐标库找床→走过去→右键上床→顺手关门", Map.of(), args -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            var sp = currentServerPlayer();
            if (server != null && sp != null) {
                server.execute(() -> SleepService.sleep(sp, msg -> Minecraft.getInstance().execute(() -> say(msg))));
                return ToolResult.success("去找床睡觉…");
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!block_list", toolDef("!block_list",
                "查看AI放置的可交互方块坐标库（自动核验删除被挖走的）：!block_list [类型]", Map.of(), args -> {
            String type = args.length > 0 ? args[0] : "";
            var server = Minecraft.getInstance().getSingleplayerServer();
            if (server != null) {
                server.execute(() -> say(BlockMemory.list(type, server)));
                return ToolResult.success("");
            }
            return ToolResult.error("无法获取服务器");
        }));

        tools.put("!drive_craft", toolDef("!drive_craft",
                "合成物品（直接执行，不走AI）：!drive_craft 物品ID 数量。如 !drive_craft minecraft:oak_planks 1",
                Map.of(), args -> {
            String item = args.length > 0 ? args[0] : "";
            int count = 1;
            if (args.length > 1) {
                try { count = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
            }
            final int fcount = count;
            var server = Minecraft.getInstance().getSingleplayerServer();
            if (server != null && Minecraft.getInstance().player != null) {
                var sp = server.getPlayerList().getPlayerByName(
                        Minecraft.getInstance().player.getGameProfile().getName());
                if (sp != null) {
                    final ServerPlayer fsp = sp;
                    server.execute(() -> CraftingService.craftAsync(fsp, item, fcount,
                            msg -> Minecraft.getInstance().execute(() -> say(msg))));
                    return ToolResult.success("开始合成 " + item + " x" + fcount);
                }
            }
            return ToolResult.error("无法获取服务端玩家");
        }));

        tools.put("!reload_dict", toolDef("!reload_dict", "", Map.of(), args -> {
            TranslationDictionary.reload();
            return ToolResult.success("已重新加载物品/方块名称对照表");
        }));

        tools.put("!export_items", toolDef("!export_items", "", Map.of(), args -> {
            String result = TranslationDictionary.exportToJson();
            return ToolResult.success(result);
        }));
        // AI 工具
        tools.put("open_settings", toolDef("open_settings",
            "打开AI Bot的设置页面。用户说设置/设置页面/配置时使用。",
            Map.of(),
            args -> {
                Minecraft.getInstance().execute(() ->
                    Minecraft.getInstance().setScreen(new com.aibot.mod.client.AiBotSettingsScreen()));
                return ToolResult.success("已打开设置页面");
            }));
    }

    private Tool toolDef(String name, String desc, Map<String, String> params, Function<String[], ToolResult> handler) {
        return new Tool() {
            @Override public String getName() { return name; }
            @Override public String getDescription() { return desc; }
            @Override public Map<String, String> getParameters() { return params; }
            @Override public ToolResult execute(String[] args) { return handler.apply(args); }
        };
    }

    private int parseIntArg(String[] args, int index, int defaultValue) {
        if (args == null || index >= args.length) return defaultValue;
        try {
            String cleaned = args[index].replaceAll("[^0-9]", "");
            return cleaned.isEmpty() ? defaultValue : Integer.parseInt(cleaned);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** 通过静态 pendingCommands 向 Bot 发送命令 */
    private void sendBotCmd(String command) {
        AiBotEntity bot = findBot();
        if (bot != null) {
            AiBotEntity.sendCommand(bot.getId(), command);
        }
    }

    // === 消息处理 ===

    public void processMessage(String sender, String message) {
        if (sender == null || message == null || message.isEmpty()) return;
        ConversationLogger.logUser(sender, message);

        // 矿机模式确认：玩家回复"确认"或"取消"直接处理
        AiBotEntity bot = findBot();
        if (bot != null && bot.getCurrentTask() instanceof MinerModeTask) {
            String lowerMsg = message.toLowerCase().trim();
            if (lowerMsg.equals("确认") || lowerMsg.equals("confirm")) {
                sendBotCmd("confirm");
                return;
            } else if (lowerMsg.equals("取消") || lowerMsg.equals("cancel")) {
                sendBotCmd("cancel");
                return;
            }
        }

        if (messageQueue.size() >= MAX_QUEUE_SIZE) {
            LOGGER.warn("[AI Bot] Queue full, dropping message from {}", sender);
            say("Busy, message dropped");
            return;
        }
        boolean accepted = messageQueue.offer(new ChatMessage(sender, message));
        if (accepted && !isProcessing) {
            startProcessing();
        }
    }

    public void executeCommand(String commandLine) {
        if (commandLine == null || commandLine.isEmpty()) return;
        String[] parts = commandLine.trim().split("\\s+");
        if (parts.length == 0) return;
        String actionName = parts[0].toLowerCase();
        String[] args = new String[parts.length - 1];
        System.arraycopy(parts, 1, args, 0, args.length);

        // 先精确匹配（!myfarm 等脚本名字自带 !），再尝试去掉 ! 前缀（!stop → stop）
        Tool tool = tools.get(actionName);
        if (tool == null && actionName.startsWith("!")) {
            tool = tools.get(actionName.substring(1));
        }
        if (tool == null) {
            LOGGER.warn("[AI Bot] Unknown command: {}", actionName);
            say("Unknown command: " + actionName);
            return;
        }

        LOGGER.info("[AI Bot] Executing local command: {}", commandLine);
        ToolResult result = tool.execute(args);
        if (!result.isSuccess()) {
            say(result.getMessage());
        }
    }

    private void startProcessing() {
        isProcessing = true;
        aiExecutor.submit(this::processQueueLoop);
    }

    private void processQueueLoop() {
        try {
            isProcessing = true;
            while (!Thread.currentThread().isInterrupted()) {
                ChatMessage msg = messageQueue.poll(100, TimeUnit.MILLISECONDS);
                if (msg == null) {
                    if (messageQueue.isEmpty()) {
                        isProcessing = false;
                        return;
                    }
                    continue;
                }
                // 链式处理：上一条消息的 agent 循环完全结束后才处理下一条
                final ChatMessage currentMsg = msg;
                processingChain = processingChain
                    .thenCompose(v -> processOne(currentMsg))
                    .exceptionally(e -> {
                        LOGGER.error("[AI Bot] Processing chain error: {}", e.getMessage());
                        return null;
                    });
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            isProcessing = false;
        }
    }

    /**
     * 处理单条消息（异步），返回的 CompletableFuture 在完整 agent 循环结束后完成。
     */
    private CompletableFuture<Void> processOne(ChatMessage msg) {
        String userMessage = msg.message;
        ConversationLogger.logSystem("Processing message from " + msg.sender + ": " + userMessage);

        if (aiProvider == null) {
            sayToPublic("§c[AI Bot] AI提供器未初始化");
            LOGGER.warn("[AI Bot] Cannot process message: AI provider not initialized");
            return CompletableFuture.completedFuture(null);
        }

        if (!aiProvider.isConnected()) {
            sayToPublic("§c[AI Bot] 后端服务器未连接，无法处理消息");
            LOGGER.warn("[AI Bot] Cannot process message: backend not connected");
            return CompletableFuture.completedFuture(null);
        }

        try {
            Map<String, Object> gameState = new HashMap<>();
            
            if (BotMode.getEffectiveTarget() == BotMode.ControlTarget.PLAYER) {
                var player = Minecraft.getInstance().player;
                if (player != null) {
                    gameState.put("x", player.getX());
                    gameState.put("y", player.getY());
                    gameState.put("z", player.getZ());
                    gameState.put("health", player.getHealth());
                    gameState.put("max_health", player.getMaxHealth());
                    gameState.put("control_target", "player");
                }
            } else {
                AiBotEntity bot = findBot();
                if (bot != null) {
                    gameState.put("x", bot.getX());
                    gameState.put("y", bot.getY());
                    gameState.put("z", bot.getZ());
                    gameState.put("health", bot.getHealth());
                    gameState.put("max_health", bot.getMaxHealth());
                    gameState.put("control_target", "bot");
                }
            }

            // 情绪/性格状态由 aicore-lite（眠眠）全权管理，mod 只上报身体状态
            Map<String, Object> emotionState = new HashMap<>();
            Map<String, Object> personalityState = new HashMap<>();
            
            ConversationLogger.logSystem("Message sent to AI provider");
            
            return aiProvider.chat(msg.sender, userMessage, gameState, emotionState, personalityState)
                .thenCompose(response -> runAgentLoop(response, 0))
                .exceptionally(e -> {
                    LOGGER.error("[AI Bot] AI request failed: {}", e.getMessage());
                    sayToPublic("§c[AI Bot] AI请求失败: " + e.getMessage());
                    return null;
                });
            
        } catch (Exception e) {
            LOGGER.error("[AI Bot] Failed to send message to AI: {}", e.getMessage());
            sayToPublic("§c[AI Bot] 发送消息到AI失败: " + e.getMessage());
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * ReAct Agent 循环：AI 回复 → 有工具调用 → 执行 → 结果喂回 → 继续
     * 直到 AI 给出纯文本回复或达到最大迭代次数
     */
    private CompletableFuture<Void> runAgentLoop(AIProvider.AIResponse response, int iteration) {
        if (!response.success) {
            LOGGER.error("[AI Bot] AI response error: {}", response.reply);
            sayToPublic("§c[AI Bot] AI错误: " + response.reply);
            return CompletableFuture.completedFuture(null);
        }

        // 有文本就说话
        if (!response.reply.isEmpty()) {
            say(response.reply);
            ConversationLogger.logAIChat(response.reply);
        }

        // 没有工具调用 → 本轮结束
        if (response.actions.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        // 达到最大迭代次数 → 强制结束
        if (iteration >= MAX_AGENT_ITERATIONS) {
            LOGGER.warn("[AI Bot] Agent loop reached max iterations ({})", MAX_AGENT_ITERATIONS);
            say("我思考了太多次，还是先这样吧。");
            return CompletableFuture.completedFuture(null);
        }

        // 执行所有工具，收集结果；tools 表里没有的动作（chop/mine/craft...）转异步任务执行
        List<AIProvider.ToolResult> toolResults = new ArrayList<>();
        List<AIProvider.ActionStep> asyncActions = new ArrayList<>();
        for (AIProvider.ActionStep action : response.actions) {
            String toolName = action.type;
            Map<String, Object> params = action.params;
            
            Tool tool = tools.get(toolName);
            if (tool == null) {
                // 服务端动作类型（chop/mine/craft 等）→ 异步任务，任务完成后再回传结果
                asyncActions.add(action);
                continue;
            }

            try {
                List<String> argList = new ArrayList<>();
                for (var entry : tool.getParameters().entrySet()) {
                    Object val = params.get(entry.getKey());
                    argList.add(val != null ? val.toString() : "");
                }
                String[] args = argList.toArray(new String[0]);
                ToolResult result = tool.execute(args);

                // 构建带有 tool_call_id 的结果，用于 continueChat
                String resultMsg = result.isSuccess() ? result.getMessage() : "失败: " + result.getMessage();
                toolResults.add(new AIProvider.ToolResult(
                    action.toolCallId != null ? action.toolCallId : toolName,
                    resultMsg
                ));

                if (!result.isSuccess()) {
                    LOGGER.warn("[AI Bot] Tool {} failed: {}", toolName, result.getMessage());
                }
            } catch (Exception e) {
                LOGGER.error("[AI Bot] Failed to execute tool {}: {}", toolName, e.getMessage());
                toolResults.add(new AIProvider.ToolResult(
                    action.toolCallId != null ? action.toolCallId : toolName,
                    "执行异常: " + e.getMessage()
                ));
            }
        }

        // 异步任务动作：交给 executeProactiveActions（在服务器线程执行，完成时回传结果）
        if (!asyncActions.isEmpty()) {
            executeProactiveActions(asyncActions);
        }

        // 全部转异步任务了 → 本轮结束，等任务完成回传结果
        if (toolResults.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        // 将工具执行结果喂回 AI，继续下一轮
        return aiProvider.continueChat(toolResults)
            .thenCompose(nextResponse -> runAgentLoop(nextResponse, iteration + 1));
    }

    /** 将工具调用返回的 JSON 参数转为按工具定义顺序排列的 String[] */
    private String[] jsonToOrderedArgs(String jsonArgs, Map<String, String> paramDefs) {
        if (jsonArgs == null || jsonArgs.isBlank()) return new String[0];
        if (paramDefs.isEmpty()) return new String[0];
        try {
            com.google.gson.JsonObject obj = JsonParser.parseString(jsonArgs).getAsJsonObject();
            List<String> result = new java.util.ArrayList<>();
            // 按 JSON 对象自身的键顺序（AI API 按 schema 定义顺序返回）提取参数，
            // 不依赖 Map.of 的迭代顺序（Java 9+ 不保证顺序）
            for (var entry : obj.entrySet()) {
                if (paramDefs.containsKey(entry.getKey())) {
                    var val = entry.getValue();
                    result.add(val.isJsonNull() ? "" : val.getAsString());
                }
            }
            return result.toArray(new String[0]);
        } catch (Exception e) {
            // 如果不是合法 JSON，回退：整段当 args[0]
            return new String[]{jsonArgs};
        }
    }

    /** 保存任务数据。Bot 死亡或关闭时调用。 */
    public void saveMindData() {
        chainExecutor.save();
        taskQuestSystem.save();
    }
    public TaskQuestSystem getTaskQuestSystem() { return taskQuestSystem; }

    // === 消息发送 ===

    public void say(String message) {
        if (!isConnectedToServer()) return;
        String sanitized = sanitizeChat(message);
        if (sanitized.isEmpty()) return;
        if (chatHandler != null) chatHandler.markOwnMessage(sanitized);
        Minecraft.getInstance().execute(() -> {
            var player = Minecraft.getInstance().player;
            if (player != null && player.connection != null) {
                player.connection.sendCommand("say " + sanitized);
            }
        });
        ConversationLogger.logSystem("Say: " + message);
    }

    public void sayToPublic(String message) {
        if (!isConnectedToServer()) return;
        String sanitized = sanitizeChat(message);
        if (sanitized.isEmpty()) return;
        String botName = Config.getBotName();
        String formattedMessage = "[" + botName + "] " + sanitized;
        if (chatHandler != null) chatHandler.markOwnMessage(formattedMessage);
        Minecraft.getInstance().execute(() -> {
            var player = Minecraft.getInstance().player;
            if (player != null && player.connection != null) {
                player.connection.sendCommand("say " + formattedMessage);
            }
        });
    }

    private boolean isConnectedToServer() {
        var mc = Minecraft.getInstance();
        return mc.getConnection() != null && mc.getConnection().getConnection().isConnected();
    }

    private String sanitizeChat(String message) {
        if (message == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : message.toCharArray()) {
            if (c >= 0x20 && c <= 0x7E || 
                Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN ||
                c == '　' ||
                // CJK 符号和标点（。、〃等）
                (c >= 0x3000 && c <= 0x303F) ||
                // 全角 ASCII 变体（，！？；：等）
                (c >= 0xFF00 && c <= 0xFFEF)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private String sanitizeForStatus(String message) {
        if (message == null) return "unknown";
        StringBuilder sb = new StringBuilder();
        for (char c : message.toCharArray()) {
            if (c >= 0x20 && c < 0x7F) {
                sb.append(c);
            }
            if (sb.length() >= 64) break;
        }
        return sb.toString();
    }

    /** 类型到动态上下文的映射，每次 setDynamicContext 后合并注入 */
    private final Map<String, String> dynamicContexts = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 更新某类动态上下文（如 environment / quests / status）。
     * 动态上下文会在下次发送到后端时包含。
     */
    public void updateDynamicContext(String type, String data) {
        if (data == null || data.isEmpty()) {
            dynamicContexts.remove(type);
        } else {
            dynamicContexts.put(type, data);
        }
    }

    public void setChatHandler(ChatHandler handler) { this.chatHandler = handler; }

    public void shutdown() {
        saveMindData();
        chainExecutor.save();
        if (aiProvider != null) {
            aiProvider.disconnect();
        }
        aiExecutor.shutdownNow();
    }

    /** 在世界中找到 AiBotEntity */
    private AiBotEntity findBot() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return null;
        }
        return mc.level.getEntitiesOfClass(
            AiBotEntity.class,
            new net.minecraft.world.phys.AABB(mc.player.blockPosition()).inflate(128)
        ).stream().findFirst().orElse(null);
    }

    private record ChatMessage(String sender, String message) {}

    // === 远程 AI 服务器集成 ===

    private void onServerMessage(String message) {
        say(message);
        AiBotMod.LOGGER.info("[RemoteAI] Received message: {}", message);
    }

    private void onServerActions(ServerAction[] actions) {
        var mc = net.minecraft.client.Minecraft.getInstance();
        var server = mc.getSingleplayerServer();
        if (server != null) {
            server.execute(() -> {
                AiBotMod.LOGGER.info("[RemoteAI] Executing {} actions on server thread", actions.length);
                AiBotEntity bot = findServerBot(); // 可能为 null：老工具需要，drive_*/查询类不需要
                for (ServerAction action : actions) {
                    executeServerAction(bot, action);
                }
            });
        } else {
            AiBotMod.LOGGER.error("[RemoteAI] No integrated server available");
        }
    }

    private AiBotEntity findServerBot() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        var server = mc.getSingleplayerServer();
        if (server == null) return null;
        // 在整个世界各维度里找 Bot（不限玩家附近 128 格，保证跨距离动作可用）
        for (net.minecraft.server.level.ServerLevel lvl : server.getAllLevels()) {
            AiBotEntity found = lvl.getEntitiesOfClass(
                AiBotEntity.class,
                new net.minecraft.world.phys.AABB(-30000000.0D, -30000000.0D, -30000000.0D,
                        30000000.0D, 30000000.0D, 30000000.0D)
            ).stream().findFirst().orElse(null);
            if (found != null) return found;
        }
        return null;
    }

    private boolean executePlayerAction(ServerAction action) {
        String type = action.type;
        java.util.Map<String, Object> params = action.params;
        if ("goto".equals(type)) {
            double x = toDouble(params, "x", 0);
            double y = toDouble(params, "y", 64);
            double z = toDouble(params, "z", 0);
            boolean started = PlayerControlService.navigateTo(x, y, z, action.actionId);
            if (!started && remoteAIProvider != null) {
                remoteAIProvider.sendActionResult(ActionResult.failed(
                        action.actionId, "goto", "Baritone不可用，无法控制玩家寻路"));
            }
            return true;
        }
        if ("stop".equals(type)) {
            PlayerControlService.stop();
            if (remoteAIProvider != null) {
                remoteAIProvider.sendActionResult(ActionResult.success(
                        action.actionId, "stop", "玩家寻路已停止"));
            }
            return true;
        }
        return false;
    }

    private void executeServerAction(AiBotEntity bot, ServerAction action) {
        String type = action.type;
        java.util.Map<String, Object> params = action.params;
        AiBotMod.LOGGER.info("[RemoteAI] Executing action type: {}", type);
        // 老工具依赖 bot 实体（已从 AI 清单移除，仅兜底防 NPE）：无 bot 时明确失败
        if (bot == null && ("chop".equals(type) || "mine".equals(type) || "mine_stone".equals(type)
                || "craft".equals(type) || "farm".equals(type) || "hunt".equals(type)
                || "follow".equals(type) || "sleep".equals(type) || "eat".equals(type)
                || "goto".equals(type) || "build".equals(type))) {
            remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, type,
                    "该动作依赖 Bot 实体（已废弃），请使用 drive_* 系列工具"));
            return;
        }

        try {
            switch (type) {
                case "say" -> {
                    // 已通过 onServerMessage 处理，避免重复
                }
                case "chop" -> {
                    int count = toInt(params, "count", 10);
                    ChopTask task = new ChopTask(count);
                    task.setActionId(action.actionId);
                    bot.setTask(task);
                    AiBotMod.LOGGER.info("[RemoteAI] Action chop set with count={}", count);
                }
                case "mine" -> {
                    int count = toInt(params, "count", 64);
                    MineTask task = new MineTask(count);
                    task.setActionId(action.actionId);
                    bot.setTask(task);
                    AiBotMod.LOGGER.info("[RemoteAI] Action mine set with count={}", count);
                }
                case "mine_stone" -> {
                    int count = toInt(params, "count", 3);
                    MineStoneTask task = new MineStoneTask(count);
                    task.setActionId(action.actionId);
                    bot.setTask(task);
                    AiBotMod.LOGGER.info("[RemoteAI] Action mine_stone set with count={}", count);
                }
                case "craft" -> {
                    String item = params != null ? String.valueOf(params.getOrDefault("item", "")) : "";
                    int count = toInt(params, "count", 1);
                    if (!item.isEmpty()) {
                        CraftTask task = new CraftTask(item, count);
                        task.setActionId(action.actionId);
                        bot.setTask(task);
                        AiBotMod.LOGGER.info("[RemoteAI] Action craft set: {} x{}", item, count);
                    }
                }
                case "farm" -> {
                    String mode = params != null ? String.valueOf(params.getOrDefault("mode", "all")) : "all";
                    String seed = params != null ? String.valueOf(params.getOrDefault("seed", "")) : "";
                    int count = toInt(params, "count", 0);
                    String crop = params != null ? String.valueOf(params.getOrDefault("crop", "")) : "";
                    FarmTask task = new FarmTask(mode, seed, count, crop);
                    task.setActionId(action.actionId);
                    bot.setTask(task);
                    AiBotMod.LOGGER.info("[RemoteAI] Action farm set mode={} seed={} count={} crop={}", mode, seed, count, crop);
                }
                case "hunt" -> {
                    String target = params != null ? String.valueOf(params.getOrDefault("target", "")) : "";
                    int count = toInt(params, "count", 0);
                    HuntTask task = new HuntTask(
                            (target == null || target.isBlank() || "null".equals(target)) ? null : target,
                            count);
                    task.setActionId(action.actionId);
                    bot.setTask(task);
                    AiBotMod.LOGGER.info("[RemoteAI] Action hunt set target={} count={}", target, count);
                }
                case "follow" -> {
                    FollowTask task = new FollowTask();
                    task.setActionId(action.actionId);
                    bot.setTask(task);
                    AiBotMod.LOGGER.info("[RemoteAI] Action follow set");
                }
                case "sleep" -> {
                    SleepTask task = new SleepTask();
                    task.setActionId(action.actionId);
                    bot.setTask(task);
                    AiBotMod.LOGGER.info("[RemoteAI] Action sleep set");
                }
                case "eat" -> {
                    EatTask task = new EatTask();
                    task.setActionId(action.actionId);
                    bot.setTask(task);
                    AiBotMod.LOGGER.info("[RemoteAI] Action eat set");
                }
                case "teleport" -> {
                    AiBotMod.LOGGER.info("[RemoteAI] Executing direct teleport on server thread");
                    String playerName = params != null ? String.valueOf(params.getOrDefault("player", "")) : "";
                    net.minecraft.world.entity.LivingEntity target = null;
                    if (playerName != null && !playerName.isBlank()) {
                        var server = currentServerPlayer().getServer();
                        if (server != null) target = server.getPlayerList().getPlayerByName(playerName.trim());
                        if (target == null) {
                            remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "teleport", "未找到玩家: " + playerName.trim()));
                            break;
                        }
                    } else {
                        target = bot.findNearestPlayer();
                    }
                    if (target != null) {
                        var currentDim = bot.level().dimension();
                        var targetDim = target.level().dimension();
                        if (currentDim != targetDim) {
                            double tx = target.getX();
                            double tz = target.getZ();
                            if (currentDim == net.minecraft.world.level.Level.NETHER &&
                                targetDim == net.minecraft.world.level.Level.OVERWORLD) {
                                tx *= 8; tz *= 8;
                            } else if (currentDim == net.minecraft.world.level.Level.OVERWORLD &&
                                       targetDim == net.minecraft.world.level.Level.NETHER) {
                                tx /= 8; tz /= 8;
                            }
                            if (bot.getServer() != null) {
                                var targetLevel = bot.getServer().getLevel(targetDim);
                                if (targetLevel != null) {
                                    bot.teleportTo(targetLevel, tx, target.getY(), tz, java.util.Set.of(), bot.getYRot(), bot.getXRot());
                                    AiBotMod.LOGGER.info("[RemoteAI] Direct teleport (cross-dim) completed");
                                    remoteAIProvider.sendActionResult(ActionResult.success(action.actionId, "teleport", "跨维度传送完成"));
                                } else {
                                    remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "teleport", "目标维度不存在"));
                                }
                            } else {
                                remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "teleport", "服务器不可用"));
                            }
                        } else {
                            bot.teleportTo(target.getX(), target.getY(), target.getZ());
                            AiBotMod.LOGGER.info("[RemoteAI] Direct teleport completed");
                            remoteAIProvider.sendActionResult(ActionResult.success(action.actionId, "teleport", "传送完成"));
                        }
                    } else {
                        AiBotMod.LOGGER.warn("[RemoteAI] No nearest player found for teleport");
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "teleport", "未找到最近的玩家"));
                    }
                }
                case "search_vision" -> {
                    // 伪视觉搜索：bot 左右转头环顾四周，按目标找方块/生物，返回精准坐标
                    String target = String.valueOf(params != null ? params.get("target") : "");
                    if (target == null || target.trim().isEmpty()) target = "树";
                    int radius = toInt(params, "radius", VisionScanner.DEFAULT_RADIUS);
                    AiBotMod.LOGGER.info("[RemoteAI] Executing search_vision: target={} radius={}", target, radius);
                    ServerPlayer svSp = currentServerPlayer();
                    if (svSp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "search_vision", "无法获取服务端玩家"));
                        break;
                    }
                    List<VisionScanner.Hit> hits = VisionScanner.scan(svSp.serverLevel(), svSp, target, radius);
                    if (hits.isEmpty()) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "search_vision",
                                "周围 " + radius + " 格内没看到" + target + "（可能有遮挡，或换个方向/位置再找）"));
                        break;
                    }
                    List<Map<String, Object>> results = new ArrayList<>();
                    for (VisionScanner.Hit h : hits) {
                        Map<String, Object> m = new java.util.LinkedHashMap<>();
                        m.put("name", h.name);
                        m.put("x", h.x); m.put("y", h.y); m.put("z", h.z);
                        m.put("dist", (int) h.dist);
                        m.put("dir", h.dir);
                        m.put("relYaw", h.relYaw);
                        results.add(m);
                    }
                    Map<String, Object> worldChanges = new java.util.LinkedHashMap<>();
                    worldChanges.put("target", target);
                    worldChanges.put("count", hits.size());
                    worldChanges.put("results", results);
                    VisionScanner.Hit nearest = hits.get(0);
                    String msg = "找到 " + hits.size() + " 处" + target + "，最近的在" + nearest.dir
                            + "方向约 " + (int) nearest.dist + " 格（坐标 " + nearest.x + "," + nearest.y + "," + nearest.z + "）";
                    ActionResult ar = ActionResult.success(action.actionId, "search_vision", msg);
                    ar.worldChanges = worldChanges;
                    remoteAIProvider.sendActionResult(ar);
                }
                case "lookup_item" -> {
                    // 物品名称查询：AI 输入中文名/ID 关键词 → 返回真实物品 ID + 显示名
                    // 防止 AI 想合成/交付时不知道物品 ID（铁镐 → minecraft:iron_pickaxe）
                    String query = String.valueOf(params != null ? params.get("query") : "");
                    query = query == null ? "" : query.trim().toLowerCase();
                    if (query.isEmpty()) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "lookup_item", "查询内容为空"));
                        break;
                    }
                    List<Map<String, Object>> results = new ArrayList<>();
                    // 1. 注册表遍历：ID path / 完整 ID / 显示名 包含关键词
                    for (net.minecraft.world.item.Item it : net.minecraftforge.registries.ForgeRegistries.ITEMS) {
                        if (results.size() >= 10) break;
                        var id = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(it);
                        if (id == null) continue;
                        String idStr = id.toString();
                        String path = id.getPath().toLowerCase();
                        String displayName = path;
                        try {
                            displayName = it.getName(it.getDefaultInstance()).getString().toLowerCase();
                        } catch (Exception ignored) {}
                        if (!path.contains(query) && !idStr.contains(query) && !displayName.contains(query)) continue;
                        Map<String, Object> m = new java.util.LinkedHashMap<>();
                        m.put("id", idStr);
                        m.put("name", it.getName(it.getDefaultInstance()).getString());
                        results.add(m);
                    }
                    // 2. 内置中英词典兜底（常见物品，语言文件拿不到中文时也能命中）
                    if (results.isEmpty()) {
                        for (Map.Entry<String, String> e : ITEM_CN.entrySet()) {
                            if (e.getKey().contains(query) || query.contains(e.getKey())) {
                                Map<String, Object> m = new java.util.LinkedHashMap<>();
                                m.put("id", e.getValue());
                                m.put("name", e.getKey());
                                results.add(m);
                                if (results.size() >= 10) break;
                            }
                        }
                    }
                    if (results.isEmpty()) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "lookup_item",
                                "没找到与「" + query + "」相关的物品，试试更常见的中文名（如 铁镐/火把/工作台）或物品ID（如 iron_pickaxe）"));
                        break;
                    }
                    Map<String, Object> wc = new java.util.LinkedHashMap<>();
                    wc.put("query", query);
                    wc.put("count", results.size());
                    wc.put("results", results);
                    StringBuilder msg = new StringBuilder("找到 " + results.size() + " 个相关物品：");
                    for (int i = 0; i < Math.min(3, results.size()); i++) {
                        Map<String, Object> m = results.get(i);
                        msg.append(m.get("name")).append(" = ").append(m.get("id")).append("；");
                    }
                    ActionResult ar = ActionResult.success(action.actionId, "lookup_item", msg.toString());
                    ar.worldChanges = wc;
                    remoteAIProvider.sendActionResult(ar);
                }
                case "player_target" -> {
                    // 玩家正看着的物体：返回物体名称 + 精准坐标
                    // 用玩家眼睛位置 + 视线方向做射线检测（方块和实体都查）
                    int range = toInt(params, "range", 32);
                    if (bot == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "player_target", "Bot 实体不存在"));
                        break;
                    }
                    Level lvl = bot.level();
                    net.minecraft.world.entity.player.Player player = lvl.getNearestPlayer(bot, 128.0);
                    if (player == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "player_target", "附近没找到玩家"));
                        break;
                    }
                    Vec3 eye = player.getEyePosition(1.0F);
                    Vec3 look = player.getViewVector(1.0F);
                    Vec3 end = eye.add(look.x * range, look.y * range, look.z * range);
                    // 1. 实体命中优先（比方块更近的才算"正在看"）
                    net.minecraft.world.entity.Entity hitEntity = null;
                    double bestDist = Double.MAX_VALUE;
                    AABB search = player.getBoundingBox().expandTowards(look.scale(range)).inflate(2.0);
                    for (net.minecraft.world.entity.Entity e : lvl.getEntities(player, search)) {
                        if (!e.isPickable() || !e.isAlive()) continue;
                        Optional<Vec3> clip = e.getBoundingBox().inflate(e.getPickRadius()).clip(eye, end);
                        if (clip.isPresent()) {
                            double d = clip.get().distanceToSqr(player.getEyePosition(1.0F));
                            if (d < bestDist) { bestDist = d; hitEntity = e; }
                        }
                    }
                    if (hitEntity != null) {
                        var eid = ForgeRegistries.ENTITY_TYPES.getKey(hitEntity.getType());
                        String name = eid == null ? "未知生物" : eid.getPath();
                        try { name = net.minecraft.network.chat.Component.translatable(hitEntity.getType().getDescriptionId()).getString(); } catch (Exception ignored) {}
                        Map<String, Object> wc = new java.util.LinkedHashMap<>();
                        wc.put("kind", "entity"); wc.put("name", name);
                        wc.put("x", (int) Math.floor(hitEntity.getX()));
                        wc.put("y", (int) Math.floor(hitEntity.getY()));
                        wc.put("z", (int) Math.floor(hitEntity.getZ()));
                        wc.put("dist", (int) Math.sqrt(hitEntity.distanceToSqr(player)));
                        ActionResult ar = ActionResult.success(action.actionId, "player_target",
                                "玩家正在看：" + name + "，坐标 (" + wc.get("x") + "," + wc.get("y") + "," + wc.get("z") + ")");
                        ar.worldChanges = wc;
                        remoteAIProvider.sendActionResult(ar);
                        break;
                    }
                    // 2. 方块命中
                    BlockHitResult bhr = lvl.clip(new ClipContext(eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
                    if (bhr.getType() == BlockHitResult.Type.BLOCK) {
                        BlockPos pos = bhr.getBlockPos();
                        BlockState st = lvl.getBlockState(pos);
                        var bid = ForgeRegistries.BLOCKS.getKey(st.getBlock());
                        String name = bid == null ? "未知方块" : bid.getPath().replace('_', ' ');
                        try { name = st.getBlock().getName().getString(); } catch (Exception ignored) {}
                        Map<String, Object> wc = new java.util.LinkedHashMap<>();
                        wc.put("kind", "block"); wc.put("name", name);
                        wc.put("x", pos.getX()); wc.put("y", pos.getY()); wc.put("z", pos.getZ());
                        wc.put("dist", (int) Math.sqrt(eye.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)));
                        ActionResult ar = ActionResult.success(action.actionId, "player_target",
                                "玩家正在看：" + name + "，坐标 (" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ")");
                        ar.worldChanges = wc;
                        remoteAIProvider.sendActionResult(ar);
                        break;
                    }
                    remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "player_target", "玩家正在看远处天空，没有具体物体"));
                }
                case "spectate" -> {
                    // 玩家视角切到 Bot（第一人称旁观+输入接管）；mode=off 恢复
                    boolean on = !"off".equalsIgnoreCase(String.valueOf(params != null ? params.get("mode") : ""));
                    AiBotMod.LOGGER.info("[RemoteAI] Executing spectate: {}", on ? "on" : "off");
                    var mcl = net.minecraft.client.Minecraft.getInstance();
                    if (on) {
                        mcl.execute(() -> {
                            AiBotEntity b = findBot();
                            if (b == null) {
                                remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "spectate", "未找到Bot实体"));
                                return;
                            }
                            boolean ok = SpectateService.spectate(b);
                            remoteAIProvider.sendActionResult(ok
                                    ? ActionResult.success(action.actionId, "spectate", "视角已切换到Bot（第一人称）")
                                    : ActionResult.failed(action.actionId, "spectate", "切换失败（游戏未就绪）"));
                        });
                    } else {
                        mcl.execute(() -> {
                            SpectateService.restore();
                            remoteAIProvider.sendActionResult(ActionResult.success(action.actionId, "spectate", "已恢复玩家视角"));
                        });
                    }
                }
                case "give" -> {
                    String item = params != null ? String.valueOf(params.getOrDefault("item", "")) : "";
                    int count = toInt(params, "count", 1);
                    String giveActionId = action.actionId;
                    AiBotMod.LOGGER.info("[RemoteAI] Executing give action: {} x{}", item, count);
                    Tool tool = tools.get("give_item");
                    if (tool == null) {
                        AiBotMod.LOGGER.error("[RemoteAI] give_item tool not found!");
                        remoteAIProvider.sendActionResult(ActionResult.failed(giveActionId, "give", "give_item 工具不存在"));
                    } else {
                        ToolResult result = tool.execute(new String[]{item, String.valueOf(count)});
                        AiBotMod.LOGGER.info("[RemoteAI] give_item result: {}", result.getMessage());
                        ActionResult ar = result.isSuccess()
                            ? ActionResult.success(giveActionId, "give", result.getMessage())
                            : ActionResult.failed(giveActionId, "give", result.getMessage());
                        remoteAIProvider.sendActionResult(ar);
                    }
                }
                case "goto" -> {
                    double x = toDouble(params, "x", Double.NaN);
                    double y = toDouble(params, "y", 64);
                    double z = toDouble(params, "z", Double.NaN);
                    // 缺 x/z 坐标绝不用默认值乱传（否则 Bot 会被送到 (0,64,0)）：
                    // 直接回执失败，提示 AI 先 look 拿坐标
                    if (Double.isNaN(x) || Double.isNaN(z)) {
                        AiBotMod.LOGGER.warn("[RemoteAI] goto 缺坐标参数: {}", params);
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "goto",
                                "goto 需要 x/y/z 数值坐标（当前参数: " + params + "）。请先调用 look 查看自己的坐标，再填具体数字坐标"));
                        break;
                    }
                    GotoTask task = new GotoTask(x, y, z);
                    task.setActionId(action.actionId);
                    bot.setTask(task);
                }
                // ==== Baritone 驾驶台（AI 驱动真实玩家）====
                // Baritone API 必须在客户端主线程调用，故用 MC.execute 包裹并在线程内回报
                case "drive_goto" -> {
                    double x = toDouble(params, "x", Double.NaN);
                    double y = toDouble(params, "y", 64);
                    double z = toDouble(params, "z", Double.NaN);
                    if (Double.isNaN(x) || Double.isNaN(z)) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_goto",
                                "drive_goto 需要 x/y/z 数值坐标，请先 look 拿坐标"));
                        break;
                    }
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_goto",
                                "无法获取服务端玩家"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final double fx = x, fy = y, fz = z;
                    final String aid = action.actionId;
                    // 互斥：一次只允许一个 drive_goto（防止 AI 连续下发互相抢 Baritone 导致乱跑）
                    if (!BlueprintService.tryBeginMove()) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(aid, "drive_goto",
                                "移动进行中，等当前移动完成再试"));
                        break;
                    }
                    // 阻塞式走到位再回报（本地寻路优先，Baritone 最长 60 秒）
                    new Thread(() -> {
                        try {
                            String msg = BlueprintService.driveGoto(fsp, fx, fy, fz);
                            remoteAIProvider.sendActionResult(msg.startsWith("已到达")
                                    ? ActionResult.success(aid, "drive_goto", msg)
                                    : ActionResult.failed(aid, "drive_goto", msg));
                        } catch (InterruptedException e) {
                            remoteAIProvider.sendActionResult(ActionResult.failed(aid, "drive_goto",
                                    "移动中断（玩家死亡/离线）"));
                        } catch (Exception e) {
                            AiBotMod.LOGGER.error("[RemoteAI] drive_goto 异常", e);
                            remoteAIProvider.sendActionResult(ActionResult.failed(aid, "drive_goto",
                                    "移动异常：" + e.getMessage()));
                        } finally {
                            BlueprintService.endMove();
                        }
                    }, "drive-goto").start();
                }
                case "drive_mine" -> {
                    String block = String.valueOf(params != null ? params.getOrDefault("block", "") : "");
                    int count = toInt(params, "count", 16);
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_mine",
                                "无法获取服务端玩家"));
                        break;
                    }
                    if (!BlueprintService.tryBeginMove()) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_mine",
                                "移动/挖掘进行中，等当前动作完成再试"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String fblock = block;
                    final int fcount = count;
                    final String aid = action.actionId;
                    // 阻塞式挖掘：背包物品数达标才回报（最多 120 秒）
                    new Thread(() -> {
                        try {
                            String msg = BlueprintService.driveMine(fsp, fblock, fcount);
                            remoteAIProvider.sendActionResult(msg.startsWith("挖到")
                                    ? ActionResult.success(aid, "drive_mine", msg)
                                    : ActionResult.failed(aid, "drive_mine", msg));
                        } catch (InterruptedException e) {
                            remoteAIProvider.sendActionResult(ActionResult.failed(aid, "drive_mine",
                                    "挖掘中断（玩家死亡/离线）"));
                        } catch (Exception e) {
                            AiBotMod.LOGGER.error("[RemoteAI] drive_mine 异常", e);
                            remoteAIProvider.sendActionResult(ActionResult.failed(aid, "drive_mine",
                                    "挖掘异常：" + e.getMessage()));
                        } finally {
                            BlueprintService.endMove();
                        }
                    }, "drive-mine").start();
                }
                case "drive_explore" -> {
                    double ox = toDouble(params, "x", Double.NaN);
                    double oz = toDouble(params, "z", Double.NaN);
                    final double fox = Double.isNaN(ox) ? (bot == null ? 0 : bot.getX()) : ox;
                    final double foz = Double.isNaN(oz) ? (bot == null ? 0 : bot.getZ()) : oz;
                    final String aid = action.actionId;
                    net.minecraft.client.Minecraft.getInstance().execute(() -> {
                        String msg = BaritoneDriver.explore((int) fox, (int) foz);
                        remoteAIProvider.sendActionResult(msg.startsWith("开始")
                                ? ActionResult.success(aid, "drive_explore", msg)
                                : ActionResult.failed(aid, "drive_explore", msg));
                    });
                }
                case "drive_follow" -> {
                    String target = String.valueOf(params != null ? params.getOrDefault("target", "player") : "player");
                    final String aid = action.actionId;
                    net.minecraft.client.Minecraft.getInstance().execute(() -> {
                        String msg = "player".equalsIgnoreCase(target.trim())
                                ? BaritoneDriver.followPlayer()
                                : BaritoneDriver.followMonster();
                        remoteAIProvider.sendActionResult(msg.startsWith("正在")
                                ? ActionResult.success(aid, "drive_follow", msg)
                                : ActionResult.failed(aid, "drive_follow", msg));
                    });
                }
                case "drive_attack" -> {
                    final String aid = action.actionId;
                    net.minecraft.client.Minecraft.getInstance().execute(() -> {
                        String msg = BaritoneDriver.attack();
                        remoteAIProvider.sendActionResult(msg.startsWith("已") || msg.contains("attack")
                                ? ActionResult.success(aid, "drive_attack", msg)
                                : ActionResult.failed(aid, "drive_attack", msg));
                    });
                }
                case "drive_command" -> {
                    String cmd = String.valueOf(params != null ? params.getOrDefault("command", "") : "");
                    final String fcmd = cmd;
                    final String aid = action.actionId;
                    net.minecraft.client.Minecraft.getInstance().execute(() -> {
                        String msg = BaritoneDriver.executeCommand(fcmd);
                        remoteAIProvider.sendActionResult(msg.startsWith("已")
                                ? ActionResult.success(aid, "drive_command", msg)
                                : ActionResult.failed(aid, "drive_command", msg));
                    });
                }
                case "drive_stop" -> {
                    final String aid = action.actionId;
                    BlueprintService.endMove(); // 释放移动锁（否则后续 goto/mine 全被拒）
                    net.minecraft.client.Minecraft.getInstance().execute(() -> {
                        String msg = BaritoneDriver.stop();
                        remoteAIProvider.sendActionResult(msg.startsWith("已")
                                ? ActionResult.success(aid, "drive_stop", msg)
                                : ActionResult.failed(aid, "drive_stop", msg));
                    });
                }
                case "drive_craft" -> {
                    String item = String.valueOf(params != null ? params.getOrDefault("item", "") : "");
                    int count = toInt(params, "count", 1);
                    // 合成必须在服务端线程用 ServerPlayer 权威点击（executeServerAction 本身就在服务端线程）
                    var server = net.minecraft.client.Minecraft.getInstance().getSingleplayerServer();
                    ServerPlayer sp = null;
                    if (server != null && net.minecraft.client.Minecraft.getInstance().player != null) {
                        sp = server.getPlayerList().getPlayerByName(
                                net.minecraft.client.Minecraft.getInstance().player.getGameProfile().getName());
                    }
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_craft",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    // 异步分步执行（能看过程），完成后回报
                    CraftingService.craftAsync(fsp, item, count, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("第") || msg.startsWith("未知") || msg.startsWith("没有")
                                ? ActionResult.failed(aid, "drive_craft", msg)
                                : ActionResult.success(aid, "drive_craft", msg)));
                }
                case "drive_store" -> {
                    String item = String.valueOf(params != null ? params.getOrDefault("item", "") : "");
                    int count = toInt(params, "count", 0);
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_store",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    ChestService.store(fsp, item, count, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("未知") || msg.startsWith("背包") || msg.startsWith("附近")
                                        || msg.startsWith("最近") || msg.startsWith("该方块") || msg.startsWith("没有")
                                ? ActionResult.failed(aid, "drive_store", msg)
                                : ActionResult.success(aid, "drive_store", msg)));
                }
                case "drive_take" -> {
                    String item = String.valueOf(params != null ? params.getOrDefault("item", "") : "");
                    int count = toInt(params, "count", 0);
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_take",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    ChestService.take(fsp, item, count, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("未知") || msg.startsWith("箱子") || msg.startsWith("附近")
                                        || msg.startsWith("最近") || msg.startsWith("该方块") || msg.startsWith("没有")
                                ? ActionResult.failed(aid, "drive_take", msg)
                                : ActionResult.success(aid, "drive_take", msg)));
                }
                case "drive_smelt" -> {
                    String item = String.valueOf(params != null ? params.getOrDefault("item", "") : "");
                    int count = toInt(params, "count", 0);
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_smelt",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    SmeltService.smelt(fsp, item, count, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("未知") || msg.startsWith("不能") || msg.startsWith("找不到")
                                        || msg.startsWith("附近") || msg.startsWith("炉子") || msg.startsWith("背包")
                                        || msg.startsWith("没有") || msg.startsWith("烧炼超时") || msg.startsWith("烧炼完成，但")
                                ? ActionResult.failed(aid, "drive_smelt", msg)
                                : ActionResult.success(aid, "drive_smelt", msg)));
                }
                case "drive_farm" -> {
                    String mode = String.valueOf(params != null ? params.getOrDefault("mode", "all") : "all");
                    String seed = String.valueOf(params != null ? params.getOrDefault("seed", "") : "");
                    String crop = String.valueOf(params != null ? params.getOrDefault("crop", "") : "");
                    int count = toInt(params, "count", 0);
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_farm",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    FarmService.farm(fsp, mode, seed, crop, count, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("附近") || msg.startsWith("背包")
                                        || msg.startsWith("没有") || msg.startsWith("玩家") || msg.startsWith("未知")
                                ? ActionResult.failed(aid, "drive_farm", msg)
                                : ActionResult.success(aid, "drive_farm", msg)));
                }
                case "drive_place" -> {
                    String block = String.valueOf(params != null ? params.getOrDefault("block", "") : "");
                    double x = toDouble(params, "x", Double.NaN);
                    double y = toDouble(params, "y", Double.NaN);
                    double z = toDouble(params, "z", Double.NaN);
                    if (Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(z)) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_place",
                                "drive_place 需要 block + x/y/z 坐标（AI 决定放置点）"));
                        break;
                    }
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_place",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    PlaceService.place(fsp, block, (int) x, (int) y, (int) z, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("未知") || msg.startsWith("背包")
                                        || msg.startsWith("目标") || msg.startsWith("放置失败") || msg.startsWith("玩家")
                                ? ActionResult.failed(aid, "drive_place", msg)
                                : ActionResult.success(aid, "drive_place", msg)));
                }
                case "territory_level" -> {
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "territory_level",
                                "无法获取服务端玩家"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    BlueprintService.territoryLevel(fsp, msg -> {
                        // 整平前的通知（缺泥土等）
                    }, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("玩家") || msg.startsWith("还没有")
                                        || msg.startsWith("领地整平中断")
                                ? ActionResult.failed(aid, "territory_level", msg)
                                : ActionResult.success(aid, "territory_level", msg)));
                }
                case "drive_base_set" -> {
                    int x = toInt(params, "x", Integer.MIN_VALUE);
                    int y = toInt(params, "y", Integer.MIN_VALUE);
                    int z = toInt(params, "z", Integer.MIN_VALUE);
                    if (x == Integer.MIN_VALUE || z == Integer.MIN_VALUE) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_base_set",
                                "drive_base_set 需要 x/z 坐标（基地中心）"));
                        break;
                    }
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_base_set",
                                "无法获取服务端玩家"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final int fx = x, fy = y == Integer.MIN_VALUE ? (int) sp.getBlockY() : y, fz = z;
                    final String aid = action.actionId;
                    BlueprintService.baseSet(fsp, fx, fy, fz, msg -> {}, msg ->
                        remoteAIProvider.sendActionResult(ActionResult.success(aid, "drive_base_set", msg)));
                }
                case "drive_build" -> {
                    String building = String.valueOf(params != null ? params.getOrDefault("building", "") : "");
                    int cell = toInt(params, "cell", 0);
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_build",
                                "无法获取服务端玩家"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String fbuilding = building;
                    final int fcell = cell;
                    final String aid = action.actionId;
                    BlueprintService.buildBase(fsp, fbuilding, fcell,
                            msg -> Minecraft.getInstance().execute(() -> say(msg)),
                            msg -> remoteAIProvider.sendActionResult(msg.startsWith("未知") || msg.startsWith("还没有")
                                            || msg.startsWith("农田建造中断") || msg.startsWith("农田建造异常")
                                            || msg.startsWith("农田建造进行中") || msg.startsWith("建房进行中")
                                            || msg.startsWith("尺寸") || msg.startsWith("缺材料")
                                            || msg.startsWith("玩家") || msg.startsWith("建房中断")
                                    ? ActionResult.failed(aid, "drive_build", msg)
                                    : ActionResult.success(aid, "drive_build", msg)));
                }
                case "drive_farm_build" -> {
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_farm_build",
                                "无法获取服务端玩家"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    BlueprintService.buildFarm(fsp, 0, msg -> {
                        // 进度消息也发到聊天（AI 端可见施工过程）
                        Minecraft.getInstance().execute(() -> say(msg));
                    }, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("还没有") || msg.startsWith("背包")
                                        || msg.startsWith("农田建造中断") || msg.startsWith("农田建造异常")
                                        || msg.startsWith("农田建造进行中")
                                ? ActionResult.failed(aid, "drive_farm_build", msg)
                                : ActionResult.success(aid, "drive_farm_build", msg)));
                }
                case "drive_territory_restore" -> {
                    int cell = toInt(params, "cell", 2);
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_territory_restore",
                                "无法获取服务端玩家"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    BlueprintService.restoreRegion(fsp, cell,
                            msg -> Minecraft.getInstance().execute(() -> say(msg)),
                            msg -> remoteAIProvider.sendActionResult(msg.startsWith("还没有") || msg.startsWith("格子编号")
                                            || msg.startsWith("区域还原中断") || msg.startsWith("区域还原异常")
                                    ? ActionResult.failed(aid, "drive_territory_restore", msg)
                                    : ActionResult.success(aid, "drive_territory_restore", msg)));
                }
                case "territory_info" -> {
                    final String aid = action.actionId;
                    String msg = TerritoryMemory.info(net.minecraft.client.Minecraft.getInstance().getSingleplayerServer());
                    remoteAIProvider.sendActionResult(msg.startsWith("还没有")
                            ? ActionResult.failed(aid, "territory_info", msg)
                            : ActionResult.success(aid, "territory_info", msg));
                }
                case "drive_build_house" -> {
                    double x = toDouble(params, "x", Double.NaN);
                    double y = toDouble(params, "y", Double.NaN);
                    double z = toDouble(params, "z", Double.NaN);
                    int w = toInt(params, "width", 7);
                    int d = toInt(params, "depth", 7);
                    int h = toInt(params, "height", 5);
                    String material = String.valueOf(params != null ? params.getOrDefault("material", "") : "");
                    String facing = String.valueOf(params != null ? params.getOrDefault("facing", "") : "");
                    if (Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(z)) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_build_house",
                                "drive_build_house 需要 x/y/z 坐标（可选 width/depth/height 默认7、material 材料、facing 门朝向）"));
                        break;
                    }
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_build_house",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    BlueprintService.buildHouse(fsp, (int) x, (int) y, (int) z, w, d, h, material, facing,
                            msg -> remoteAIProvider.sendActionResult(ActionResult.success(action.actionId, "drive_build_house", msg)),
                            msg -> remoteAIProvider.sendActionResult(msg.startsWith("尺寸") || msg.startsWith("未知")
                                    || msg.startsWith("玩家") || msg.startsWith("缺材料") || msg.startsWith("建房进行中")
                                    ? ActionResult.failed(aid, "drive_build_house", msg)
                                    : ActionResult.success(aid, "drive_build_house", msg)));
                }
                case "drive_build_blueprint" -> {
                    String name = String.valueOf(params != null ? params.getOrDefault("name", "") : "");
                    String phase = String.valueOf(params != null ? params.getOrDefault("phase", "all") : "all");
                    String material = String.valueOf(params != null ? params.getOrDefault("material", "") : "");
                    double x = toDouble(params, "x", Double.NaN);
                    double y = toDouble(params, "y", Double.NaN);
                    double z = toDouble(params, "z", Double.NaN);
                    if (name.isBlank() || Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(z)) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_build_blueprint",
                                "drive_build_blueprint 需要 name + x/y/z 锚点坐标（可选 phase=shell|all、material=材料）"));
                        break;
                    }
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_build_blueprint",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    BlueprintService.build(fsp, name, (int) x, (int) y, (int) z, phase, material,
                            msg -> remoteAIProvider.sendActionResult(ActionResult.success(action.actionId, "drive_build_blueprint", msg)),
                            msg -> remoteAIProvider.sendActionResult(msg.startsWith("没有") || msg.startsWith("玩家")
                                    || msg.startsWith("未知") || msg.startsWith("缺材料")
                                    || msg.startsWith("建房进行中")
                            ? ActionResult.failed(aid, "drive_build_blueprint", msg)
                            : ActionResult.success(aid, "drive_build_blueprint", msg)));
                }
                case "blueprint_save" -> {
                    String name = String.valueOf(params != null ? params.getOrDefault("name", "") : "");
                    int w = toInt(params, "width", 11);
                    int h = toInt(params, "height", 9);
                    int d = toInt(params, "depth", 11);
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "blueprint_save",
                                "无法获取服务端玩家"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    String msg = BlueprintService.save(fsp, name, w, h, d);
                    remoteAIProvider.sendActionResult(msg.startsWith("已保存")
                            ? ActionResult.success(aid, "blueprint_save", msg)
                            : ActionResult.failed(aid, "blueprint_save", msg));
                }
                case "drive_eat" -> {
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_eat",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    EatService.eat(fsp, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("玩家") || msg.startsWith("没有")
                                ? ActionResult.failed(aid, "drive_eat", msg)
                                : ActionResult.success(aid, "drive_eat", msg)));
                }
                case "drive_hunt" -> {
                    String target = String.valueOf(params != null ? params.getOrDefault("target", "") : "");
                    int count = toInt(params, "count", 0);
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_hunt",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    HuntService.hunt(fsp, target, count, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("玩家") || msg.startsWith("附近")
                                        || msg.startsWith("血量")
                                ? ActionResult.failed(aid, "drive_hunt", msg)
                                : ActionResult.success(aid, "drive_hunt", msg)));
                }
                case "blueprint_materials" -> {
                    String name = String.valueOf(params != null ? params.getOrDefault("name", "") : "");
                    final String aid = action.actionId;
                    String msg = BlueprintService.materials(name);
                    remoteAIProvider.sendActionResult(msg.startsWith("没有")
                            ? ActionResult.failed(aid, "blueprint_materials", msg)
                            : ActionResult.success(aid, "blueprint_materials", msg));
                }
                case "home_info" -> {
                    var server = net.minecraft.client.Minecraft.getInstance().getSingleplayerServer();
                    final String aid = action.actionId;
                    if (server == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(aid, "home_info", "无法获取服务器"));
                        break;
                    }
                    server.execute(() -> {
                        String msg = HomeMemory.info(server);
                        remoteAIProvider.sendActionResult(msg.startsWith("还没有")
                                ? ActionResult.failed(aid, "home_info", msg)
                                : ActionResult.success(aid, "home_info", msg));
                    });
                }
                case "drive_sleep" -> {
                    ServerPlayer sp = currentServerPlayer();
                    if (sp == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "drive_sleep",
                                "无法获取服务端玩家（单机才有此能力）"));
                        break;
                    }
                    final ServerPlayer fsp = sp;
                    final String aid = action.actionId;
                    SleepService.sleep(fsp, msg ->
                        remoteAIProvider.sendActionResult(msg.startsWith("坐标库") || msg.startsWith("玩家")
                                ? ActionResult.failed(aid, "drive_sleep", msg)
                                : ActionResult.success(aid, "drive_sleep", msg)));
                }
                case "block_list" -> {
                    String filterType = String.valueOf(params != null ? params.getOrDefault("type", "") : "");
                    var server = net.minecraft.client.Minecraft.getInstance().getSingleplayerServer();
                    final String aid = action.actionId;
                    final String ftype = filterType;
                    if (server == null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(aid, "block_list", "无法获取服务器"));
                        break;
                    }
                    server.execute(() -> {
                        String msg = BlockMemory.list(ftype, server);
                        remoteAIProvider.sendActionResult(msg.startsWith("坐标库")
                                ? ActionResult.success(aid, "block_list", msg)
                                : ActionResult.failed(aid, "block_list", msg));
                    });
                }
                case "build" -> {
                    // 建筑蓝图：blocks = [{block, x, y, z}, ...] 按顺序放置
                    java.util.List<com.aibot.mod.entity.actions.BuildAction.PlaceTarget> targets = new java.util.ArrayList<>();
                    Object blocks = params != null ? params.get("blocks") : null;
                    if (blocks instanceof java.util.List<?> blockList) {
                        for (Object o : blockList) {
                            if (o instanceof java.util.Map<?, ?> m) {
                                Object blockObj = m.get("block");
                                String block = blockObj != null ? String.valueOf(blockObj) : "";
                                try {
                                    int x = (int) Double.parseDouble(String.valueOf(m.get("x")));
                                    int y = (int) Double.parseDouble(String.valueOf(m.get("y")));
                                    int z = (int) Double.parseDouble(String.valueOf(m.get("z")));
                                    targets.add(new com.aibot.mod.entity.actions.BuildAction.PlaceTarget(
                                        block, new net.minecraft.core.BlockPos(x, y, z)));
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                    if (!targets.isEmpty()) {
                        BuildTask task = new BuildTask(targets);
                        task.setActionId(action.actionId);
                        bot.setTask(task);
                        AiBotMod.LOGGER.info("[RemoteAI] Action build set: {} blocks", targets.size());
                    } else {
                        AiBotMod.LOGGER.warn("[RemoteAI] build action with empty blocks");
                    }
                }
                case "stop" -> {
                    AiBotEntity.sendCommand(bot.getId(), "stop");
                    AiBotMod.LOGGER.info("[RemoteAI] Bot stop command sent");
                    remoteAIProvider.sendActionResult(ActionResult.success(action.actionId, "stop", "已停止当前动作"));
                }
                case "command" -> {
                    String cmd = params != null ? String.valueOf(params.getOrDefault("command", "")) : "";
                    if (!cmd.isEmpty()) {
                        AiBotEntity.sendCommand(bot.getId(), cmd);
                        AiBotMod.LOGGER.info("[RemoteAI] Sent command to bot: {}", cmd);
                        remoteAIProvider.sendActionResult(ActionResult.success(action.actionId, "command", "已发送命令: " + cmd));
                    } else {
                        remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, "command", "命令内容为空"));
                    }
                }
                default -> {
                    AiBotMod.LOGGER.warn("[RemoteAI] Unknown action type: {}", type);
                    say("抱歉，我还不会做 " + type + " 这个动作");
                    remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, type, "未知动作类型: " + type));
                }
            }
        } catch (Exception e) {
            AiBotMod.LOGGER.error("[RemoteAI] Failed to execute action {}: {}", type, e.getMessage());
            remoteAIProvider.sendActionResult(ActionResult.failed(action.actionId, type,
                    "动作执行异常: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())));
        }
    }

    /** 单机集成服务器里对应的服务端玩家 */
    private static ServerPlayer currentServerPlayer() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        var server = mc.getSingleplayerServer();
        if (server == null || mc.player == null) return null;
        return server.getPlayerList().getPlayerByName(mc.player.getGameProfile().getName());
    }

    /** 按当前控制模式分发主动动作；未迁移的玩家动作继续由 Bot 实体执行。 */
    private void executeProactiveActions(List<AIProvider.ActionStep> actions) {
        if (actions == null || actions.isEmpty()) return;
        var mc = net.minecraft.client.Minecraft.getInstance();
        List<ServerAction> botActions = new ArrayList<>();

        mc.execute(() -> {
            for (AIProvider.ActionStep step : actions) {
                ServerAction action = new ServerAction();
                action.type = step.type;
                action.params = step.params;
                action.actionId = step.actionId;
                boolean playerHandled = BotMode.getEffectiveTarget() == BotMode.ControlTarget.PLAYER
                        && executePlayerAction(action);
                if (!playerHandled) botActions.add(action);
            }

            if (botActions.isEmpty()) return;
            var server = mc.getSingleplayerServer();
            if (server == null) {
                LOGGER.error("[RemoteAI] Bot fallback requires an integrated server");
                for (ServerAction action : botActions) {
                    if (remoteAIProvider != null) {
                        remoteAIProvider.sendActionResult(ActionResult.failed(
                                action.actionId, action.type, "当前动作尚未支持玩家模式，且多人服无法直接控制Bot实体"));
                    }
                }
                return;
            }

            server.execute(() -> {
                // bot 可能为 null：drive_*/查询类不需要 bot（executeServerAction 内已防护老工具）
                AiBotEntity bot = findServerBot();
                for (ServerAction action : botActions) {
                    executeServerAction(bot, action);
                }
            });
        });
    }

    /** 从动作参数里取 int：兼容 Number 与 String（云端 function calling 常传字符串数字） */
    private static int toInt(java.util.Map<String, Object> params, String key, int def) {
        if (params == null || !params.containsKey(key) || params.get(key) == null) return def;
        Object v = params.get(key);
        if (v instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return def; }
    }

    /** 从动作参数里取 double：兼容 Number 与 String */
    private static double toDouble(java.util.Map<String, Object> params, String key, double def) {
        if (params == null || !params.containsKey(key) || params.get(key) == null) return def;
        Object v = params.get(key);
        if (v instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (Exception e) { return def; }
    }

    /** 处理后端 query 请求：执行扫描/查询并返回结果 */
    private java.util.Map<String, Object> handleQuery(String action, java.util.Map<String, Object> params) {
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        try {
            var mc = Minecraft.getInstance();
            ServerPlayer sp = currentServerPlayer();
            if (sp == null) {
                result.put("error", "玩家不存在");
                return result;
            }
            switch (action) {
                case "scan_environment" -> {
                    var scan = EnvironmentScanner.scan(sp.serverLevel(), sp.blockPosition(),
                            params.containsKey("radius") ? ((Number) params.get("radius")).intValue() : EnvironmentScanner.DEFAULT_RADIUS);
                    result.put("biome", scan.biome);
                    result.put("animals", scan.animals);
                    result.put("monsters", scan.monsters);
                    result.put("trees", scan.trees);
                    result.put("exposed_ores", scan.exposedOres);
                    result.put("has_water", scan.hasWater);
                    result.put("has_cave_entrance", scan.hasCaveEntrance);
                }
                case "check_inventory" -> {
                    var inv = sp.getInventory();
                    java.util.List<String> items = new java.util.ArrayList<>();
                    for (int i = 0; i < inv.getContainerSize(); i++) {
                        var stack = inv.getItem(i);
                        if (!stack.isEmpty()) {
                            String displayName = stack.getHoverName().getString();
                            items.add(displayName + "x" + stack.getCount());
                        }
                    }
                    result.put("inventory", items);
                }
                case "check_health" -> {
                    result.put("health", sp.getHealth());
                    result.put("max_health", sp.getMaxHealth());
                    result.put("hunger", sp.getFoodData().getFoodLevel());
                    result.put("pos", java.util.List.of((int) sp.getX(), (int) sp.getY(), (int) sp.getZ()));
                }
                default -> result.put("error", "未知查询: " + action);
            }
        } catch (Exception e) {
            result.put("error", "查询失败: " + e.getMessage());
            LOGGER.warn("[BotController] 查询失败: {}", e.getMessage());
        }
        return result;
    }

    /** 发送状态更新到远程服务器 */

    private java.util.Map<String, Object> getGameStateForServer() {
        var mc = Minecraft.getInstance();
        var player = mc.player;
        if (player == null) return null;

        java.util.Map<String, Object> state = new java.util.HashMap<>();
        state.put("connected", true);
        state.put("dimension", player.level().dimension().location().toString());

        // 玩家就是 AI 在游戏里的化身（帽子架构）：全部使用玩家数据
        state.put("x", player.getX());
        state.put("y", player.getY());
        state.put("z", player.getZ());
        state.put("health", player.getHealth());
        state.put("max_health", player.getMaxHealth());
        state.put("hunger", player.getFoodData().getFoodLevel());
        state.put("saturation", player.getFoodData().getSaturationLevel());
        // 玩家背包
        java.util.List<String> inventory = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
                ItemStack stack = player.getInventory().getItem(i);
                if (!stack.isEmpty()) {
                    inventory.add(stack.getHoverName().getString() + "x" + stack.getCount());
                }
            }
        } catch (Exception e) {
            // 读取背包失败时留空
        }
        state.put("inventory", inventory);
        // 装备（护甲 + 副手）：AI 需要知道自己穿了什么，避免编造
        try {
            java.util.List<String> armor = new java.util.ArrayList<>();
            for (ItemStack stack : player.getArmorSlots()) {
                if (!stack.isEmpty()) armor.add(stack.getHoverName().getString());
            }
            ItemStack offhand = player.getOffhandItem();
            if (!offhand.isEmpty()) armor.add("副手:" + offhand.getHoverName().getString());
            state.put("armor", armor);
        } catch (Exception ignored) {}
        // 家坐标（死亡回家复活用，也让 AI 知道自己家在哪）
        var home = HomeMemory.get(net.minecraft.client.Minecraft.getInstance().getSingleplayerServer());
        if (home != null) {
            state.put("home_pos", java.util.List.of(home.anchorX, home.anchorY, home.anchorZ));
        }

        // 环境信息（从 level 获取，低成本）
        var level = player.level();
        long dayTime = level.getDayTime() % 24000;
        state.put("time_of_day", dayTime < 13000 ? "白天" : "夜晚");
        state.put("is_night", dayTime >= 13000);
        if (level.isThundering()) state.put("weather", "雷暴");
        else if (level.isRaining()) state.put("weather", "下雨");
        else state.put("weather", "晴天");

        // 群系
        var biome = level.getBiome(player.blockPosition()).value();
        state.put("biome", EnvironmentScanner.getBiomeName(biome));

        // 环境扫描结果（如果有的话）
        if (lastEnvScan != null) {
            // 附近实体
            java.util.Map<String, Object> nearby = new java.util.HashMap<>();
            if (!lastEnvScan.animals.isEmpty()) {
                nearby.put("animals", lastEnvScan.animals);
            }
            if (!lastEnvScan.monsters.isEmpty()) {
                nearby.put("monsters", lastEnvScan.monsters);
            }
            if (!nearby.isEmpty()) {
                state.put("nearby_entities", nearby);
            }
            // 附近方块
            java.util.Map<String, Object> blocks = new java.util.HashMap<>();
            if (!lastEnvScan.trees.isEmpty()) blocks.put("trees", lastEnvScan.trees);
            if (!lastEnvScan.exposedOres.isEmpty()) blocks.put("exposed_ores", lastEnvScan.exposedOres);
            blocks.put("water", lastEnvScan.hasWater);
            blocks.put("cave_entrance", lastEnvScan.hasCaveEntrance);
            state.put("nearby_blocks", blocks);
        }

        return state;
    }

    /** 定期扫描环境（在客户端 tick 线程调用，异步执行扫描避免卡顿） */
    private void updateEnvironmentScan() {
        AiBotEntity bot = findBot();
        if (bot == null) return;
        try {
            lastEnvScan = EnvironmentScanner.scan(bot.level(), bot.blockPosition(), EnvironmentScanner.DEFAULT_RADIUS);
        } catch (Exception e) {
            LOGGER.warn("[BotController] 环境扫描失败: {}", e.getMessage());
        }
    }

    /** 发送状态更新到服务器（心智状态由 aicore-lite 全权管理，mod 只上报身体状态） */
    public void sendStateUpdateToServer() {
        if (remoteAIProvider != null && remoteAIProvider.isConnected()) {
            var gameState = getGameStateForServer();
            remoteAIProvider.sendStateUpdate(gameState, new java.util.HashMap<>(), new java.util.HashMap<>());
        }
    }
}
