package com.aibot.mod;

import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.GameType;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

/**
 * 视角切换服务：把玩家视角切到 Bot 身上（第一人称旁观并接管 Bot 控制）。
 *
 * 原理：
 *  1. 保存当前相机实体与游戏模式
 *  2. mc.setCameraEntity(bot)：相机绑定 Bot（第一人称看到 Bot 的视角）
 *  3. 切换到旁观者模式：MC 的旁观者机制会让输入控制相机绑定的实体
 *     —— 玩家的 WASD/鼠标从此控制 Bot 移动，等于"第一人称玩 Bot"
 * 恢复：还原相机实体与游戏模式。
 */
@OnlyIn(Dist.CLIENT)
public class SpectateService {
    private static final Minecraft mc = Minecraft.getInstance();
    private static Entity lastCamera = null;
    private static GameType lastGameType = null;
    private static boolean spectating = false;

    public static boolean isSpectating() {
        return spectating;
    }

    /** 进入 Bot 视角：相机绑定 Bot + 旁观者模式（输入接管 Bot）。已在视角中则直接返回 true */
    public static synchronized boolean spectate(AiBotEntity bot) {
        if (mc.player == null || mc.gameMode == null || bot == null) return false;
        if (spectating) return true;
        lastCamera = mc.getCameraEntity();
        lastGameType = mc.gameMode.getPlayerMode();
        mc.setCameraEntity(bot);
        // 旁观者模式：输入控制相机绑定实体（= Bot 第一人称）
        mc.gameMode.setLocalMode(GameType.SPECTATOR);
        spectating = true;
        AiBotMod.LOGGER.info("[Spectate] 视角已切换到 Bot（第一人称），输入接管。相机: {}",
                bot.getDisplayName().getString());
        return true;
    }

    /** 退出 Bot 视角：恢复玩家自己的视角与游戏模式 */
    public static synchronized void restore() {
        if (!spectating) return;
        try {
            mc.setCameraEntity(lastCamera != null ? lastCamera : mc.player);
        } catch (Exception e) {
            mc.setCameraEntity(mc.player);
        }
        if (lastGameType != null && mc.gameMode != null) {
            try {
                mc.gameMode.setLocalMode(lastGameType);
            } catch (Exception ignored) {
            }
        }
        lastCamera = null;
        lastGameType = null;
        spectating = false;
        AiBotMod.LOGGER.info("[Spectate] 已恢复玩家视角");
    }
}
