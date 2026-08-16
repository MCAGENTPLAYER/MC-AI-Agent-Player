package com.aibot.mod.entity.actions;

import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * 威胁检测器 — 检测Bot附近的敌对生物
 * 
 * 用于任务中断机制：当Bot在执行任务时，检测到威胁则暂停任务进入战斗状态
 */
public class ThreatDetector {
    
    /** 威胁检测范围（格） */
    public static final double THREAT_RANGE = 8.0;
    
    /** 紧急威胁范围（格）- 必须立即中断任务 */
    public static final double URGENT_THREAT_RANGE = 4.0;
    
    /**
     * 检测Bot附近的威胁
     * 
     * @param bot Bot实体
     * @return 威胁信息，null表示无威胁
     */
    public static ThreatInfo detectThreat(AiBotEntity bot) {
        if (bot == null || bot.level().isClientSide) {
            return null;
        }
        
        Level level = bot.level();
        BlockPos botPos = bot.blockPosition();
        
        // 扫描范围内的敌对生物
        AABB scanBox = new AABB(
            botPos.getX() - THREAT_RANGE, botPos.getY() - THREAT_RANGE, botPos.getZ() - THREAT_RANGE,
            botPos.getX() + THREAT_RANGE, botPos.getY() + THREAT_RANGE, botPos.getZ() + THREAT_RANGE
        );
        
        List<Monster> monsters = level.getEntitiesOfClass(Monster.class, scanBox, 
            m -> m != null && m.isAlive() && m.isAlive());
        
        if (monsters.isEmpty()) {
            return null;
        }
        
        // 找到最近的威胁
        Monster nearestThreat = null;
        double nearestDist = Double.MAX_VALUE;
        
        for (Monster monster : monsters) {
            double dist = bot.distanceTo(monster);
            
            // 只考虑视线可达的威胁（简单判断：同一高度层或上方）
            int heightDiff = monster.blockPosition().getY() - botPos.getY();
            if (heightDiff > 3) {
                // 太高的怪物不算威胁（比如在屋顶上）
                continue;
            }
            
            if (dist < nearestDist) {
                nearestDist = dist;
                nearestThreat = monster;
            }
        }
        
        if (nearestThreat == null) {
            return null;
        }
        
        // 判断威胁等级
        ThreatLevel level2;
        if (nearestDist <= URGENT_THREAT_RANGE) {
            level2 = ThreatLevel.URGENT;
        } else if (nearestDist <= THREAT_RANGE) {
            level2 = ThreatLevel.NORMAL;
        } else {
            return null;
        }
        
        return new ThreatInfo(nearestThreat, nearestDist, level2);
    }
    
    /**
     * 威胁等级
     */
    public enum ThreatLevel {
        /** 普通威胁 - 可以完成当前动作后再处理 */
        NORMAL,
        /** 紧急威胁 - 必须立即中断任务 */
        URGENT
    }
    
    /**
     * 威胁信息
     */
    public static class ThreatInfo {
        public final Monster threat;
        public final double distance;
        public final ThreatLevel level;
        
        public ThreatInfo(Monster threat, double distance, ThreatLevel level) {
            this.threat = threat;
            this.distance = distance;
            this.level = level;
        }
        
        public boolean isUrgent() {
            return level == ThreatLevel.URGENT;
        }
        
        @Override
        public String toString() {
            return String.format("Threat[%s, dist=%.1f, level=%s]", 
                threat.getName().getString(), distance, level);
        }
    }
}
