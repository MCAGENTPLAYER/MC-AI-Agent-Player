package com.aibot.mod;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public class BotMode {
    public enum ControlTarget {
        AUTO,
        PLAYER,
        BOT
    }

    private static final AtomicBoolean active = new AtomicBoolean(false);
    private static final AtomicBoolean playerBusy = new AtomicBoolean(false);
    private static final AtomicReference<ControlTarget> controlTarget = new AtomicReference<>(ControlTarget.AUTO);
    private static final AtomicLong toggleTime = new AtomicLong(0);

    public static boolean isActive() {
        return active.get();
    }

    public static void toggle() {
        boolean newValue = !active.get();
        active.set(newValue);
        toggleTime.set(System.currentTimeMillis());
        if (!newValue) PlayerControlService.stop();
        AiBotMod.LOGGER.info("[BotMode] AI control: {}", newValue ? "ON" : "OFF");
    }

    public static void setActive(boolean value) {
        active.set(value);
        toggleTime.set(System.currentTimeMillis());
        if (!value) PlayerControlService.stop();
    }

    public static ControlTarget getControlTarget() {
        return controlTarget.get();
    }

    public static void setControlTarget(ControlTarget target) {
        ControlTarget previous = controlTarget.getAndSet(target);
        toggleTime.set(System.currentTimeMillis());
        if (previous == ControlTarget.PLAYER && target != ControlTarget.PLAYER) {
            PlayerControlService.stop();
        }
        AiBotMod.LOGGER.info("[BotMode] Control target: {}", target);
    }

    public static boolean setControlTarget(String value) {
        try {
            setControlTarget(ControlTarget.valueOf(value.trim().toUpperCase(Locale.ROOT)));
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static ControlTarget getEffectiveTarget() {
        ControlTarget selected = controlTarget.get();
        if (selected != ControlTarget.AUTO) return selected;
        return !playerBusy.get() && PlayerControlService.isAvailable()
                ? ControlTarget.PLAYER
                : ControlTarget.BOT;
    }

    public static void setPlayerBusy(boolean busy) {
        playerBusy.set(busy);
    }

    public static boolean isPlayerBusy() {
        return playerBusy.get();
    }

    public static long getToggleTime() {
        return toggleTime.get();
    }
}
