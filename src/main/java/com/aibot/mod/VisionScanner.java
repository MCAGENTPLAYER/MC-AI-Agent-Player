package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.*;

/**
 * 伪视觉搜索 — 模拟人类左右转头环顾四周找东西。
 *
 * 与 EnvironmentScanner（视野内汇总统计）不同：本工具按 AI 指定的目标定向搜索，
 * bot 左右转头（每个朝向短暂停留，游戏里能看到她在环顾），每个朝向扫描一个扇形视野，
 * 命中后返回精准世界坐标（x/y/z + 距离 + 方位），供后续 goto 直接使用。
 *
 * 这样"看"和"走"就连通了：她看到远处有树 → 拿到坐标 → 走过去砍。
 */
public class VisionScanner {

    /** 默认扫描半径（格） */
    public static final int DEFAULT_RADIUS = 40;
    /** 转头采样角度（相对当前朝向，度）—— 模拟左右转头环顾 */
    private static final float[] HEAD_TURNS = {-72, -54, -36, -18, 0, 18, 36, 54, 72};
    /** 每个朝向的扇形视野半角（度），与人眼有效视野相当 */
    private static final float SECTOR_HALF_FOV = 34f;
    /** 最多返回的命中数 */
    private static final int MAX_HITS = 8;

    /** 一次命中：显示名 + 精准世界坐标 + 距离/方位/相对偏角 */
    public static class Hit {
        public String name;
        public int x, y, z;
        public double dist;
        public String dir;
        public int relYaw;
    }

    @FunctionalInterface
    private interface Matcher {
        boolean matches(BlockState state, LivingEntity entity);
    }

    /** 主入口：bot 左右转头扫描找 target，返回命中（按距离升序，最多 MAX_HITS 个） */
    public static List<Hit> scan(Level level, LivingEntity bot, String target, int radius) {
        List<Hit> hits = new ArrayList<>();
        if (level == null || bot == null) return hits;
        int r = Math.max(8, Math.min(radius, 64));
        Matcher matcher = buildMatcher(target);
        if (matcher == null) return hits;

        BlockPos center = bot.blockPosition();
        float baseYaw = bot.getYRot();
        Set<Long> seen = new HashSet<>();

        // 服务器线程同步执行：不做 Thread.sleep（避免卡服务器），转头动作仅靠 setYRot 完成
        for (float off : HEAD_TURNS) {
            float yaw = normalizeYaw(baseYaw + off);
            bot.setYRot(yaw);                                   // 转头（扫描结束即恢复）
            scanSector(level, center, yaw, r, matcher, seen, hits, bot);
        }
        bot.setYRot(baseYaw);                                   // 扫完恢复朝向

        hits.sort(Comparator.comparingDouble(h -> h.dist));
        return hits.size() > MAX_HITS ? new ArrayList<>(hits.subList(0, MAX_HITS)) : hits;
    }

    /** 方块扫描最大半径（格）：超出部分只靠实体扫描（AABB 查询廉价），减少方块查询量 */
    private static final int MAX_BLOCK_SCAN_RADIUS = 32;
    /** 跳采半径（格）：更远处每 2 格采样一次 */
    private static final int COARSE_STEP_RADIUS = 24;
    /** 只扫地面及以上（树/露头矿），不扫地下 */
    private static final int SCAN_DY_MAX = 10;

    /** 扫描一个朝向的扇形视野：方块（只扫地面）+ 实体 */
    private static void scanSector(Level level, BlockPos center, float yaw, int radius,
                                   Matcher matcher, Set<Long> seen, List<Hit> hits,
                                   LivingEntity bot) {
        int cx = center.getX(), cy = center.getY(), cz = center.getZ();
        // 方块：水平半径（圆形视野，封顶）+ 垂直范围（地面以上，不扫地下）
        int blockR = Math.min(radius, MAX_BLOCK_SCAN_RADIUS);
        for (int dx = -blockR; dx <= blockR; dx++) {
            for (int dz = -blockR; dz <= blockR; dz++) {
                int d2 = dx * dx + dz * dz;
                if (d2 > blockR * blockR) continue;                     // 圆形视野
                if (d2 > COARSE_STEP_RADIUS * COARSE_STEP_RADIUS) {     // 远距离跳采：每 2 格取 1 个
                    if ((dx & 1) != 0 || (dz & 1) != 0) continue;
                }
                float ang = yawOf(dx, dz);
                if (Math.abs(angleDiff(ang, yaw)) > SECTOR_HALF_FOV) continue;     // 扇形过滤（转头才看得到）
                for (int dy = 0; dy <= SCAN_DY_MAX; dy++) {
                    int x = cx + dx, y = cy + dy, z = cz + dz;
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState st = level.getBlockState(pos);
                    if (st.isAir()) continue;
                    // 先匹配再视线检测：只有命中目标才做昂贵的射线检测（大量非目标方块不再射线）
                    if (!matcher.matches(st, null)) continue;
                    if (!EnvironmentScanner.hasLineOfSight(level, center, x, y, z)) continue; // 视线遮挡（不透视）
                    long key = ((long) (x + 128) << 20) ^ ((long) (y + 128) << 10) ^ (z + 128);
                    if (!seen.add(key)) continue;
                    hits.add(makeBlockHit(center, st, x, y, z, yaw));
                }
            }
        }
        // 实体（AABB 查询，廉价，不额外读方块）
        AABB box = new AABB(center).inflate(radius, 8, radius);
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, box,
                ent -> ent != bot && ent.isAlive() && matcher.matches(null, ent))) {
            double dx = e.getX() - (cx + 0.5), dz = e.getZ() - (cz + 0.5);
            if (Math.sqrt(dx * dx + dz * dz) > radius) continue;
            float ang = yawOf(dx, dz);
            if (Math.abs(angleDiff(ang, yaw)) > SECTOR_HALF_FOV) continue;
            if (!EnvironmentScanner.hasLineOfSightToEntity(level, center, e)) continue;
            if (!seen.add((long) e.getId())) continue;
            hits.add(makeEntityHit(center, e, yaw));
        }
    }

    private static Hit makeBlockHit(BlockPos center, BlockState st, int x, int y, int z, float yaw) {
        Hit h = new Hit();
        var id = ForgeRegistries.BLOCKS.getKey(st.getBlock());
        h.name = id == null ? "方块" : id.getPath().replace('_', ' ');
        h.x = x; h.y = y; h.z = z;
        h.dist = Math.round(Math.sqrt((x - center.getX()) * (x - center.getX())
                + (z - center.getZ()) * (z - center.getZ())));
        h.dir = directionName(x - center.getX(), z - center.getZ());
        h.relYaw = (int) Math.round(angleDiff(yawOf(x - center.getX(), z - center.getZ()), yaw));
        return h;
    }

    private static Hit makeEntityHit(BlockPos center, LivingEntity e, float yaw) {
        Hit h = new Hit();
        var id = ForgeRegistries.ENTITY_TYPES.getKey(e.getType());
        h.name = id == null ? "生物" : id.getPath();
        h.x = (int) Math.floor(e.getX()); h.y = (int) Math.floor(e.getY()); h.z = (int) Math.floor(e.getZ());
        double dx = e.getX() - (center.getX() + 0.5), dz = e.getZ() - (center.getZ() + 0.5);
        h.dist = Math.round(Math.sqrt(dx * dx + dz * dz));
        h.dir = directionName((int) Math.round(dx), (int) Math.round(dz));
        h.relYaw = (int) Math.round(angleDiff(yawOf(dx, dz), yaw));
        return h;
    }

    /** 目标别名 → 匹配器（方块或实体） */
    private static Matcher buildMatcher(String target) {
        String t = (target == null ? "" : target).trim().toLowerCase();
        if (t.isEmpty()) return null;
        // 树 / 原木
        if (containsAny(t, "树", "木", "log", "tree", "原木")) {
            return (s, e) -> s != null && s.is(BlockTags.LOGS);
        }
        // 矿石
        if (containsAny(t, "铁", "iron")) return (s, e) -> s != null && s.is(BlockTags.IRON_ORES);
        if (containsAny(t, "煤", "coal")) return (s, e) -> s != null && s.is(BlockTags.COAL_ORES);
        if (containsAny(t, "钻石", "diamond")) return (s, e) -> s != null && s.is(BlockTags.DIAMOND_ORES);
        if (containsAny(t, "金", "gold")) return (s, e) -> s != null && s.is(BlockTags.GOLD_ORES);
        if (containsAny(t, "红石", "redstone")) return (s, e) -> s != null && s.is(BlockTags.REDSTONE_ORES);
        if (containsAny(t, "铜", "copper")) return (s, e) -> s != null && s.is(BlockTags.COPPER_ORES);
        if (containsAny(t, "青金石", "lapis")) return (s, e) -> s != null && s.is(BlockTags.LAPIS_ORES);
        if (containsAny(t, "绿宝石", "emerald")) return (s, e) -> s != null && s.is(BlockTags.EMERALD_ORES);
        // 石头
        if (containsAny(t, "石头", "stone")) return (s, e) -> s != null && s.is(BlockTags.BASE_STONE_OVERWORLD);
        // 水源
        if (containsAny(t, "水", "water", "湖", "河")) {
            return (s, e) -> s != null && !s.getFluidState().isEmpty() && !s.getFluidState().is(Fluids.LAVA);
        }
        // 床
        if (containsAny(t, "床", "bed")) return (s, e) -> s != null && s.getBlock() instanceof BedBlock;
        // 动物
        if (containsAny(t, "动物", "animal", "牲")) return (s, e) -> e instanceof Animal;
        if (containsAny(t, "牛", "cow")) return (s, e) -> e != null && entityPath(e).contains("cow");
        if (containsAny(t, "猪", "pig")) return (s, e) -> e != null && entityPath(e).contains("pig");
        if (containsAny(t, "羊", "sheep")) return (s, e) -> e != null && entityPath(e).contains("sheep");
        if (containsAny(t, "鸡", "chicken")) return (s, e) -> e != null && entityPath(e).contains("chicken");
        // 怪物
        if (containsAny(t, "僵尸", "zombie")) return (s, e) -> e != null && entityPath(e).contains("zombie");
        if (containsAny(t, "苦力怕", "creeper")) return (s, e) -> e != null && entityPath(e).contains("creeper");
        if (containsAny(t, "骷髅", "skeleton")) return (s, e) -> e != null && entityPath(e).contains("skeleton");
        if (containsAny(t, "怪物", "怪", "monster")) return (s, e) -> e instanceof Enemy;
        return null;
    }

    private static String entityPath(LivingEntity e) {
        var id = ForgeRegistries.ENTITY_TYPES.getKey(e.getType());
        return id == null ? "" : id.getPath();
    }

    private static boolean containsAny(String t, String... keys) {
        for (String k : keys) if (t.contains(k)) return true;
        return false;
    }

    // === 角度换算（MC yaw：0=南/+Z，90=西/-X，±180=北，-90=东/+X） ===

    private static float normalizeYaw(float yaw) {
        float y = yaw % 360f;
        if (y > 180f) y -= 360f;
        if (y < -180f) y += 360f;
        return y;
    }

    /** 相对位移 (dx, dz) 对应的 yaw 角 */
    private static float yawOf(double dx, double dz) {
        return (float) Math.toDegrees(Math.atan2(-dx, dz));
    }

    /** 两个 yaw 的有符号夹角 */
    private static float angleDiff(float a, float b) {
        return normalizeYaw(a - b);
    }

    /** 相对位移的 8 方位名称 */
    private static String directionName(int dx, int dz) {
        if (Math.abs(dx) > Math.abs(dz) * 2.4) return dx > 0 ? "东" : "西";
        if (Math.abs(dz) > Math.abs(dx) * 2.4) return dz > 0 ? "南" : "北";
        return (dz > 0 ? "南" : "北") + (dx > 0 ? "东" : "西");
    }
}
