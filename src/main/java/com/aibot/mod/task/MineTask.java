package com.aibot.mod.task;

import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;

/**
 * 挖矿任务 — 通过 coordinator 执行
 * 只走 MineOreAction（矿洞露头矿采掘：扫描视野内露出的矿石挖取，不挖矿道）。
 * 挖矿道模式已废弃（AI 记不住矿道位置，改为玩家找天然矿洞 + AI 采露头矿）。
 */
public class MineTask extends BaseTask {
    private final int count;
    private boolean started = false;
    private int tickSinceStart = 0;

    public MineTask(int count) {
        this.count = Math.max(1, count);
    }

    @Override
    public String getName() {
        return "挖矿石 x" + count;
    }

    @Override
    public void tick(AiBotEntity bot) {
        if (state != State.RUNNING) return;
        tickCount++;

        if (!started) {
            started = true;
            tickSinceStart = tickCount;
            setStatus(bot, getName());
            if (!bot.coordinator.start("mine_ore", new String[]{String.valueOf(count)}, bot)) {
                fail("无法开始挖矿（附近没有露出的矿石）");
                ConversationLogger.logBotCommand("MineTask 启动失败");
            } else {
                ConversationLogger.logBotCommand("MineTask 启动: 挖矿石 " + count);
            }
            return;
        }

        ActionResult result = bot.coordinator.tick(bot);
        if (result != null) {
            if (result.isSuccess()) {
                complete();
                ConversationLogger.logBotCommand("MineTask 完成");
            } else {
                fail(result.message);
                ConversationLogger.logBotCommand("MineTask 失败: " + result.message);
            }
        } else if (tickCount - tickSinceStart > 6000) {
            bot.coordinator.stop(bot);
            fail("挖矿超时（5分钟）");
        }
    }
}
