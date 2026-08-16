package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 超短途寻路：BFS 连通空气域（带父指针回溯出路径）+ 服务器侧步进器沿路径走。
 * 用于 ≤12 格的中短途走位（建房/整地/农田），不调度 Baritone（免寻路开销与超时、不绕出领地）。
 * 步进器：每 tick 面向下一个节点 → 设水平速度 → 上1格自动跳 → 卡住检测。
 */
public final class LocalWalker {
    private static final int BFS_RADIUS = 12;
    private static final double ARRIVE_DIST = 0.45;
    private static final double WALK_SPEED = 0.12;
    private static final long WALK_TIMEOUT_MS = 12_000;
    private static final int STUCK_LIMIT = 60;

    private LocalWalker() {}

    /** 从玩家位置 BFS 出到目标附近最近可站立点的路径；找不到返回 null */
    public static List<BlockPos> findPath(ServerPlayer player, BlockPos target) {
        var level = player.serverLevel();
        BlockPos origin = player.blockPosition();
        Map<BlockPos, BlockPos> parent = new HashMap<>();
        Set<BlockPos> visited = new HashSet<>();
        Deque<BlockPos> queue = new ArrayDeque<>();
        queue.add(origin);
        visited.add(origin);
        int guard = 80000;
        while (!queue.isEmpty() && guard-- > 0) {
            BlockPos p = queue.poll();
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos n = p.relative(d);
                if (Math.abs(n.getX() - origin.getX()) > BFS_RADIUS
                        || Math.abs(n.getZ() - origin.getZ()) > BFS_RADIUS
                        || Math.abs(n.getY() - origin.getY()) > BFS_RADIUS) continue;
                if (!visited.add(n)) continue;
                if (canStep(level, p, n)) {
                    parent.put(n, p);
                    queue.add(n);
                }
            }
        }
        // 可达集里选离目标最近的可站立格
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos p : visited) {
            if (!isStandable(level, p)) continue;
            double dd = sqDist(p, target);
            if (dd < bestD) { bestD = dd; best = p; }
        }
        if (best == null) return null;
        // 回溯路径（不含起点，含目标格）
        List<BlockPos> path = new ArrayList<>();
        BlockPos cur = best;
        while (cur != null && !cur.equals(origin)) {
            path.add(0, cur);
            cur = parent.get(cur);
        }
        return path.isEmpty() ? null : path;
    }

    /** 沿路径走（输入注入步进器，阻塞直到到达/超时/卡住）；成功返回 true */
    public static boolean walk(ServerPlayer player, List<BlockPos> path) throws InterruptedException {
        if (path == null || path.isEmpty()) return false;
        MinecraftServer server = player.getServer();
        if (server == null) return false;
        final boolean[] done = new boolean[1];
        final boolean[] success = new boolean[1];
        final int[] idx = new int[1];
        final int[] stuckTicks = new int[1];
        final double[] lastX = new double[]{player.getX()};
        final double[] lastZ = new double[]{player.getZ()};
        // 跳跃计时：目标高1格且接近时按跳
        final boolean[] wantJump = new boolean[1];

        long deadline = System.currentTimeMillis() + WALK_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            server.execute(() -> {
                if (done[0]) return;
                if (idx[0] >= path.size()) {
                    done[0] = true;
                    success[0] = true;
                    return;
                }
                BlockPos node = path.get(idx[0]);
                double dx = node.getX() + 0.5 - player.getX();
                double dz = node.getZ() + 0.5 - player.getZ();
                double hd = Math.sqrt(dx * dx + dz * dz);
                if (hd <= ARRIVE_DIST) {
                    idx[0]++;
                    if (idx[0] >= path.size()) {
                        done[0] = true;
                        success[0] = true;
                        return;
                    }
                    node = path.get(idx[0]);
                    dx = node.getX() + 0.5 - player.getX();
                    dz = node.getZ() + 0.5 - player.getZ();
                    hd = Math.sqrt(dx * dx + dz * dz);
                }
                // 面向节点（前进方向=视线方向）
                LookHelper.lookAt(player, node);
                if (hd > 0.3) {
                    BaritoneDriver.setInput("MOVE_FORWARD", true);
                } else {
                    BaritoneDriver.setInput("MOVE_FORWARD", false);
                }
                // 上1格：接近节点时跳
                boolean needJump = node.getY() > player.getBlockY() && hd < 1.3;
                if (needJump && !wantJump[0]) {
                    BaritoneDriver.setInput("JUMP", true);
                    wantJump[0] = true;
                } else if (!needJump && wantJump[0]) {
                    BaritoneDriver.setInput("JUMP", false);
                    wantJump[0] = false;
                }
                // 卡住检测
                if (Math.abs(player.getX() - lastX[0]) < 0.005 && Math.abs(player.getZ() - lastZ[0]) < 0.005) {
                    stuckTicks[0]++;
                    if (stuckTicks[0] > 40) { done[0] = true; }
                } else {
                    stuckTicks[0] = 0;
                }
                lastX[0] = player.getX();
                lastZ[0] = player.getZ();
            });
            Thread.sleep(50);
            if (done[0]) break;
        }
        // 释放按键
        server.execute(() -> {
            BaritoneDriver.setInput("MOVE_FORWARD", false);
            BaritoneDriver.setInput("JUMP", false);
        });
        return success[0];
    }

    private static void lookAt(ServerPlayer player, BlockPos pos) {
        LookHelper.lookAt(player, pos);
    }

    // ---------- 连通/站立判定（与建房共用） ----------

    public static boolean isPassable(Level level, BlockPos p) {
        BlockState s = level.getBlockState(p);
        return !s.isSuffocating(level, p) && !level.getBlockState(p.above()).isSuffocating(level, p.above());
    }

    public static boolean canStep(Level level, BlockPos from, BlockPos to) {
        if (!isPassable(level, to)) return false;
        int dy = to.getY() - from.getY();
        if (dy == 0) return isPassable(level, from);
        if (dy == 1) return isPassable(level, from)
                && level.getBlockState(to.below()).isSolidRender(level, to.below());
        if (dy == -1 || dy == -2) return isPassable(level, from);
        return false;
    }

    public static boolean isStandable(Level level, BlockPos p) {
        return isPassable(level, p) && level.getBlockState(p.below()).isSolidRender(level, p.below());
    }

    private static double sqDist(BlockPos a, BlockPos b) {
        double dx = a.getX() + 0.5 - (b.getX() + 0.5);
        double dy = a.getY() - b.getY();
        double dz = a.getZ() + 0.5 - (b.getZ() + 0.5);
        return dx * dx + dy * dy + dz * dz;
    }
}
