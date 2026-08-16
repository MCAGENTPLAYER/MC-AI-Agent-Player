package com.aibot.mod;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.lwjgl.glfw.GLFW;

@OnlyIn(Dist.CLIENT)
public class GameControlHandler {
    private static final Minecraft mc = Minecraft.getInstance();
    private static final long PLAYER_IDLE_DELAY_MS = 3000L;
    private static boolean wasBotMode = false;
    private static long lastManualInputAt = System.currentTimeMillis();
    private static int tickCounter = 0;

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        if (mc.player == null) return;

        try {
            updatePlayerActivity();
            PlayerControlService.tick();

            // 方块坐标库附近核验（每100 tick，32格内）
            tickCounter++;
            if (tickCounter % 100 == 0 && mc.player != null) {
                try {
                    BlockMemory.verifyNearby(mc.player.blockPosition(), 32.0 * 32.0);
                } catch (Throwable t) {
                    AiBotMod.LOGGER.warn("[GameControl] 方块核验失败: {}", t.getMessage());
                }
            }

            // 安全保护：Bot 视角中若 Bot 死亡/消失，自动恢复玩家视角，避免卡在虚空视角
            if (SpectateService.isSpectating()) {
                var cam = mc.getCameraEntity();
                if (cam == null || (cam instanceof com.aibot.mod.entity.AiBotEntity && !cam.isAlive())) {
                    SpectateService.restore();
                }
            }

            if (!mc.player.isAlive() && mc.screen instanceof DeathScreen) {
                mc.player.respawn();
            }

            if (BotMode.isActive() && mc.screen instanceof PauseScreen) {
                mc.setScreen(null);
                releaseMouse();
            }

            if (BotMode.isActive() && !wasBotMode) {
                releaseMouse();
            }
            wasBotMode = BotMode.isActive();
        } catch (Throwable t) {
            AiBotMod.LOGGER.warn("[GameControl] Tick error: {}", t.getMessage());
        }
    }

    private void updatePlayerActivity() {
        long window = mc.getWindow().getWindow();
        boolean manualInput = GLFW.glfwGetKey(window, GLFW.GLFW_KEY_W) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(window, GLFW.GLFW_KEY_S) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(window, GLFW.GLFW_KEY_A) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(window, GLFW.GLFW_KEY_D) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(window, GLFW.GLFW_KEY_SPACE) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(window, GLFW.GLFW_KEY_LEFT_SHIFT) == GLFW.GLFW_PRESS
                || GLFW.glfwGetMouseButton(window, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS
                || GLFW.glfwGetMouseButton(window, GLFW.GLFW_MOUSE_BUTTON_RIGHT) == GLFW.GLFW_PRESS;
        if (manualInput) lastManualInputAt = System.currentTimeMillis();
        BotMode.setPlayerBusy(System.currentTimeMillis() - lastManualInputAt < PLAYER_IDLE_DELAY_MS);
    }

    private void releaseMouse() {
        try {
            long windowHandle = mc.getWindow().getWindow();
            if (windowHandle != 0) {
                GLFW.glfwSetInputMode(windowHandle, GLFW.GLFW_CURSOR, GLFW.GLFW_CURSOR_NORMAL);
            }
        } catch (Throwable t) {
            AiBotMod.LOGGER.warn("[GameControl] Failed to release mouse: {}", t.getMessage());
        }
    }
}
