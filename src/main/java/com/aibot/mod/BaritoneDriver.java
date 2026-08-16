package com.aibot.mod;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Player;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Baritone 手动驾驶台驱动：通过反射调用 Baritone API，操控真实玩家。
 * 全部调用必须在客户端主线程执行（GUI 按钮天然满足）。
 * Baritone 未安装时所有方法返回错误信息，不影响 mod 加载。
 */
public final class BaritoneDriver {
    private static final Minecraft MC = Minecraft.getInstance();
    private static boolean configured;

    private BaritoneDriver() {}

    /**
     * 首次使用时配置 Baritone 行为：
     * freeLook=false → 走路时视角跟随前进方向（否则镜头停在原地一直低头）。
     */
    private static void configure() {
        if (configured) return;
        try {
            Class<?> apiClass = Class.forName("baritone.api.BaritoneAPI");
            Object settings = apiClass.getMethod("getSettings").invoke(null);
            // freeLook=false → 走路时视角跟随前进方向（否则镜头停在原地一直低头）
            setBoolSetting(settings, "freeLook", false);
            // 关掉寻路路线高亮和目标信标
            setBoolSetting(settings, "renderPath", false);
            setBoolSetting(settings, "renderGoal", false);
            configured = true;
            AiBotMod.LOGGER.info("[BaritoneDriver] 已配置: freeLook=false, renderPath=false, renderGoal=false");
        } catch (Throwable t) {
            AiBotMod.LOGGER.warn("[BaritoneDriver] 配置 Baritone 失败: {}", t.getMessage());
        }
    }

    /** 建房期间控制：禁止 Baritone 破坏/放置方块（绕路走，不拆建筑）；freeLook=true 让它别抢转向 */
    public static void setBuildMode(boolean buildMode) {
        try {
            Class<?> apiClass = Class.forName("baritone.api.BaritoneAPI");
            Object settings = apiClass.getMethod("getSettings").invoke(null);
            setBoolSetting(settings, "allowBreak", !buildMode);
            setBoolSetting(settings, "allowPlace", !buildMode);
            // 建房/整地期间：freeLook=true（Baritone 只移动不转向，避免和我们的 lookAt 打架转圈）
            setBoolSetting(settings, "freeLook", buildMode);
        } catch (Throwable t) {
            AiBotMod.LOGGER.warn("[BaritoneDriver] 设置 allowBreak 失败: {}", t.getMessage());
        }
    }

    /** 通过反射设置一个布尔型 Baritone 设置（如 freeLook / renderPath） */
    private static void setBoolSetting(Object settings, String name, boolean value) throws Exception {
        Field field = settings.getClass().getField(name);
        Object setting = field.get(settings);
        Field valueField = setting.getClass().getField("value");
        valueField.set(setting, value);
    }

    /** Baritone API 是否可用（复用 PlayerControlService 的检测） */
    public static boolean isAvailable() {
        return PlayerControlService.isAvailable();
    }

    /** 在缓存世界里列出 Baritone 注册的全部命令名 */
    public static String listCommands() {
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object cmdManager = ibarClass.getMethod("getCommandManager").invoke(baritone);
            Class<?> cmClass = Class.forName("baritone.api.command.manager.ICommandManager");
            Object registry = cmClass.getMethod("getRegistry").invoke(cmdManager);
            Field entriesField = Class.forName("baritone.api.command.registry.Registry").getField("entries");
            Collection<?> entries = (Collection<?>) entriesField.get(registry);
            Class<?> cmdClass = Class.forName("baritone.api.command.ICommand");
            Method getNames = cmdClass.getMethod("getNames");
            List<String> names = new ArrayList<>();
            for (Object entry : entries) {
                Object ns = getNames.invoke(entry);
                if (ns instanceof List<?> nsl) {
                    for (Object n : nsl) names.add(String.valueOf(n));
                }
            }
            return "Baritone 命令 " + names.size() + " 个: " + String.join(" ", names);
        } catch (Throwable t) {
            return "列出命令失败: " + t.getMessage();
        }
    }

    /** 自由执行任意 Baritone 命令（如 goto 100 64 200 / mine iron_ore 32 / explore / click） */
    public static String executeCommand(String cmd) {
        if (cmd == null || cmd.isBlank()) return "命令为空";
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object cmdManager = ibarClass.getMethod("getCommandManager").invoke(baritone);
            Class<?> cmClass = Class.forName("baritone.api.command.manager.ICommandManager");
            Object ok = cmClass.getMethod("execute", String.class).invoke(cmdManager, cmd.trim());
            return Boolean.TRUE.equals(ok)
                    ? "已执行: " + cmd.trim()
                    : "命令失败或参数错误: " + cmd.trim() + "（试试 列出命令 看可用命令）";
        } catch (Throwable t) {
            return "命令异常: " + t.getMessage();
        }
    }

    /** 寻路到指定坐标 */
    public static String gotoPos(double x, double y, double z) {
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object process = ibarClass.getMethod("getCustomGoalProcess").invoke(baritone);
            Class<?> processClass = Class.forName("baritone.api.process.ICustomGoalProcess");
            Class<?> goalClass = Class.forName("baritone.api.pathing.goals.Goal");
            Class<?> goalBlockClass = Class.forName("baritone.api.pathing.goals.GoalBlock");
            Object goal = goalBlockClass.getConstructor(int.class, int.class, int.class)
                    .newInstance((int) x, (int) y, (int) z);
            processClass.getMethod("setGoalAndPath", goalClass).invoke(process, goal);
            return "正在寻路到 (" + (int) x + ", " + (int) y + ", " + (int) z + ")";
        } catch (Throwable t) {
            return "goto 失败: " + t.getMessage();
        }
    }

    /** 挖指定方块 N 个（自动找矿、自动换工具、捡掉落） */
    public static String mine(String block, int count) {
        if (block == null || block.isBlank()) return "未指定要挖的方块";
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object mineProc = ibarClass.getMethod("getMineProcess").invoke(baritone);
            Class<?> mineClass = Class.forName("baritone.api.process.IMineProcess");
            mineClass.getMethod("mineByName", int.class, String[].class)
                    .invoke(mineProc, Math.max(1, count), (Object) new String[]{block.trim()});
            return "开始挖 " + block + " x" + Math.max(1, count);
        } catch (Throwable t) {
            return "mine 失败: " + t.getMessage();
        }
    }

    /** 从指定原点开始探索未探索区块 */
    public static String explore(int originX, int originZ) {
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object exploreProc = ibarClass.getMethod("getExploreProcess").invoke(baritone);
            Class<?> exploreClass = Class.forName("baritone.api.process.IExploreProcess");
            exploreClass.getMethod("explore", int.class, int.class).invoke(exploreProc, originX, originZ);
            return "开始探索 (原点 " + originX + ", " + originZ + ")";
        } catch (Throwable t) {
            return "explore 失败: " + t.getMessage();
        }
    }

    /** 跟随玩家（自己除外） */
    public static String followPlayer() {
        Predicate<Entity> predicate = e -> e instanceof Player && e != MC.player;
        return follow(predicate, "玩家");
    }

    /** 跟随最近的敌对怪物 */
    public static String followMonster() {
        Predicate<Entity> predicate = e -> e instanceof Monster && e.isAlive();
        return follow(predicate, "怪物");
    }

    private static String follow(Predicate<Entity> predicate, String target) {
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object followProc = ibarClass.getMethod("getFollowProcess").invoke(baritone);
            Class<?> followClass = Class.forName("baritone.api.process.IFollowProcess");
            followClass.getMethod("follow", Predicate.class).invoke(followProc, predicate);
            return "正在跟随" + target;
        } catch (Throwable t) {
            return "follow 失败: " + t.getMessage();
        }
    }

    /** 用 Baritone 命令尝试攻击（无战斗 API，走 #attack 命令） */
    public static String attack() {
        return executeCommand("attack");
    }

    /** 让视线朝向指定角度 */
    public static String lookAt(float yaw, float pitch) {
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object look = ibarClass.getMethod("getLookBehavior").invoke(baritone);
            Class<?> rotationClass = Class.forName("baritone.api.utils.Rotation");
            Object rotation = rotationClass.getConstructor(float.class, float.class).newInstance(yaw, pitch);
            Class<?> lookClass = Class.forName("baritone.api.behavior.ILookBehavior");
            lookClass.getMethod("updateTarget", rotationClass, boolean.class).invoke(look, rotation, true);
            return "视线朝向 yaw=" + (int) yaw + " pitch=" + (int) pitch;
        } catch (Throwable t) {
            return "look 失败: " + t.getMessage();
        }
    }

    /** 强制按住/松开某个输入键（W/A/S/D/空格/左右键…） */
    public static String forceInput(String inputName, boolean down) {
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object ioh = ibarClass.getMethod("getInputOverrideHandler").invoke(baritone);
            Class<?> inputClass = Class.forName("baritone.api.utils.input.Input");
            Object inputEnum = Enum.valueOf((Class<Enum>) inputClass, inputName.trim().toUpperCase());
            Class<?> iohClass = Class.forName("baritone.api.utils.IInputOverrideHandler");
            iohClass.getMethod("setInputForceState", inputClass, boolean.class).invoke(ioh, inputEnum, down);
            return (down ? "按住 " : "松开 ") + inputName;
        } catch (Throwable t) {
            return "按键注入失败: " + t.getMessage() + "（可用: MOVE_FORWARD/MOVE_BACK/MOVE_LEFT/MOVE_RIGHT/JUMP/SNEAK/CLICK_LEFT/CLICK_RIGHT/SPRINT）";
        }
    }

    /** 单独设置某个输入键（无日志版，供本地步进器高频调用） */
    public static void setInput(String inputName, boolean down) {
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object ioh = ibarClass.getMethod("getInputOverrideHandler").invoke(baritone);
            Class<?> inputClass = Class.forName("baritone.api.utils.input.Input");
            Object inputEnum = Enum.valueOf((Class<Enum>) inputClass, inputName.trim().toUpperCase());
            Class<?> iohClass = Class.forName("baritone.api.utils.IInputOverrideHandler");
            iohClass.getMethod("setInputForceState", inputClass, boolean.class).invoke(ioh, inputEnum, down);
        } catch (Throwable ignored) {}
    }

    /** 松开所有被强制按住的键 */
    public static String clearInputs() {
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object ioh = ibarClass.getMethod("getInputOverrideHandler").invoke(baritone);
            Class<?> iohClass = Class.forName("baritone.api.utils.IInputOverrideHandler");
            iohClass.getMethod("clearAllKeys").invoke(ioh);
            return "已松开所有按键";
        } catch (Throwable t) {
            return "清按键失败: " + t.getMessage();
        }
    }

    /** 停止一切 Baritone 动作 */
    public static String stop() {
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object pathing = ibarClass.getMethod("getPathingBehavior").invoke(baritone);
            Class<?> pathingClass = Class.forName("baritone.api.behavior.IPathingBehavior");
            pathingClass.getMethod("cancelEverything").invoke(pathing);
            return "已停止所有 Baritone 动作";
        } catch (Throwable t) {
            return "停止失败: " + t.getMessage();
        }
    }

    /** 当前正在运行的进程名（没有则"空闲"） */
    public static String status() {
        if (MC.player == null) return "无玩家";
        try {
            Object baritone = primary();
            Class<?> ibarClass = Class.forName("baritone.api.IBaritone");
            Object pcm = ibarClass.getMethod("getPathingControlManager").invoke(baritone);
            Class<?> pcmClass = Class.forName("baritone.api.pathing.calc.IPathingControlManager");
            Object opt = pcmClass.getMethod("mostRecentInControl").invoke(pcm);
            Optional<?> o = (Optional<?>) opt;
            String proc = "空闲";
            if (o.isPresent()) {
                try {
                    Object p = o.get();
                    Class<?> procClass = Class.forName("baritone.api.process.IBaritoneProcess");
                    proc = String.valueOf(procClass.getMethod("getName").invoke(p));
                } catch (Throwable ignored) {
                    proc = String.valueOf(o.get());
                }
            }
            return String.format("玩家(%.0f,%.0f,%.0f) 当前进程: %s",
                    MC.player.getX(), MC.player.getY(), MC.player.getZ(), proc);
        } catch (Throwable t) {
            return "状态查询失败: " + t.getMessage();
        }
    }

    private static Object primary() throws Exception {
        configure();
        Class<?> apiClass = Class.forName("baritone.api.BaritoneAPI");
        Object provider = apiClass.getMethod("getProvider").invoke(null);
        Class<?> providerClass = Class.forName("baritone.api.IBaritoneProvider");
        return providerClass.getMethod("getPrimaryBaritone").invoke(provider);
    }
}
