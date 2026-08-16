package com.aibot.mod;

import com.aibot.mod.entity.actions.ActionResult;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.lang.reflect.Method;
import java.util.function.Consumer;

/**
 * 玩家控制服务：通过 Baritone 控制真实玩家寻路。
 * 全部 Baritone 调用都被调度到客户端主线程执行；
 * 未安装 Baritone 时 isAvailable() 返回 false，上层自动回退到 Bot 实体模式。
 */
public final class PlayerControlService {
    private static final long PATH_TIMEOUT_MS = 5 * 60 * 1000L;
    private static final Minecraft MC = Minecraft.getInstance();

    private static Consumer<ActionResult> resultReporter;
    private static boolean availabilityChecked;
    private static boolean available;
    private static BlockPos target;
    private static String actionId;
    private static long pathStartedAt;

    private PlayerControlService() {}

    public static void setResultReporter(Consumer<ActionResult> reporter) {
        resultReporter = reporter;
    }

    public static boolean isAvailable() {
        if (!availabilityChecked) {
            availabilityChecked = true;
            try {
                Class.forName("baritone.api.BaritoneAPI");
                available = getPrimaryBaritone() != null;
            } catch (Throwable t) {
                available = false;
                AiBotMod.LOGGER.warn("[PlayerControl] Baritone API is unavailable: {}", t.getMessage());
            }
        }
        return available;
    }

    /** 请求寻路。返回值仅表示请求是否被受理；实际启动在主线程执行，失败通过 resultReporter 回传。 */
    public static boolean navigateTo(double x, double y, double z, String requestedActionId) {
        if (!isAvailable() || MC.player == null) return false;
        Runnable task = () -> navigateToOnClientThread(x, y, z, requestedActionId);
        if (MC.isSameThread()) {
            task.run();
        } else {
            MC.execute(task);
        }
        return true;
    }

    public static void stop() {
        Runnable task = () -> {
            try {
                Object baritone = getPrimaryBaritone();
                if (baritone != null) {
                    Class<?> baritoneClass = Class.forName("baritone.api.IBaritone");
                    Object pathing = baritoneClass.getMethod("getPathingBehavior").invoke(baritone);
                    Class<?> pathingClass = Class.forName("baritone.api.behavior.IPathingBehavior");
                    pathingClass.getMethod("cancelEverything").invoke(pathing);
                }
            } catch (Throwable t) {
                AiBotMod.LOGGER.warn("[PlayerControl] Failed to stop Baritone: {}", t.getMessage());
            } finally {
                clearPath();
            }
        };
        if (MC.isSameThread()) {
            task.run();
        } else {
            MC.execute(task);
        }
    }

    public static void tick() {
        if (target == null || MC.player == null) return;

        double distance = MC.player.position().distanceTo(target.getCenter());
        if (distance <= 1.75D) {
            String completedActionId = actionId;
            BlockPos completedTarget = target;
            stop();
            report(ActionResult.success(completedActionId, "goto", "玩家已到达 " + completedTarget.toShortString()));
            return;
        }

        if (System.currentTimeMillis() - pathStartedAt > PATH_TIMEOUT_MS) {
            String failedActionId = actionId;
            stop();
            report(ActionResult.failed(failedActionId, "goto", "Baritone 寻路超时"));
        }
    }

    /** 必须在客户端主线程调用。 */
    private static void navigateToOnClientThread(double x, double y, double z, String requestedActionId) {
        try {
            Object baritone = getPrimaryBaritone();
            Class<?> baritoneClass = Class.forName("baritone.api.IBaritone");
            Object process = baritoneClass.getMethod("getCustomGoalProcess").invoke(baritone);
            Class<?> processClass = Class.forName("baritone.api.process.ICustomGoalProcess");
            Class<?> goalClass = Class.forName("baritone.api.pathing.goals.Goal");
            Class<?> goalBlockClass = Class.forName("baritone.api.pathing.goals.GoalBlock");
            target = BlockPos.containing(x, y, z);
            Object goal = goalBlockClass.getConstructor(int.class, int.class, int.class)
                    .newInstance(target.getX(), target.getY(), target.getZ());
            processClass.getMethod("setGoalAndPath", goalClass).invoke(process, goal);
            actionId = requestedActionId;
            pathStartedAt = System.currentTimeMillis();
            AiBotMod.LOGGER.info("[PlayerControl] Baritone navigating player to {}", target);
        } catch (Throwable t) {
            AiBotMod.LOGGER.error("[PlayerControl] Failed to start Baritone path: {}", t.getMessage(), t);
            clearPath();
            report(ActionResult.failed(requestedActionId, "goto", "Baritone 寻路启动失败: " + t.getMessage()));
        }
    }

    private static Object getPrimaryBaritone() throws Exception {
        Class<?> apiClass = Class.forName("baritone.api.BaritoneAPI");
        Object provider = apiClass.getMethod("getProvider").invoke(null);
        Class<?> providerClass = Class.forName("baritone.api.IBaritoneProvider");
        Method getter = providerClass.getMethod("getPrimaryBaritone");
        return getter.invoke(provider);
    }

    private static void report(ActionResult result) {
        // 本地命令（!goto）没有 actionId，不需要向后端回传
        if (resultReporter == null || result.actionId == null) return;
        resultReporter.accept(result);
    }

    private static void clearPath() {
        target = null;
        actionId = null;
        pathStartedAt = 0L;
    }
}
