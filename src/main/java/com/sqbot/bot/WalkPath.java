package com.sqbot.bot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 让假人像玩家一样走路的简易网格寻路（A*）。
 *
 * <p>只在「能站人的格子」之间走：4 个水平方向，允许上一格台阶（跳）和往下掉 1~3 格，
 * 不会穿墙、不会钻方块。找不到路就返回 null，由调用方兜底。</p>
 */
public final class WalkPath {
	/** 搜索节点上限，防止大仓库把主线程拖住。 */
	public static final int DEFAULT_MAX_NODES = 12000;
	/** 搜索范围（曼哈顿距离）超过这个就放弃。 */
	private static final int MAX_RANGE = 64;

	private static final int[][] HORIZONTAL = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };

	private WalkPath() {
	}

	/**
	 * 找一条从 {@code start} 所在格走到 {@code goal} 的路（不含起点，含终点）。
	 *
	 * @return 路线；找不到返回 {@code null}
	 */
	public static List<BlockPos> find(ServerLevel level, BlockPos start, BlockPos goal, int maxNodes) {
		BlockPos from = standCellAt(level, start);
		BlockPos to = standCellAt(level, goal);
		if (from == null || to == null) {
			return null;
		}
		if (from.equals(to)) {
			return new ArrayList<>();
		}
		if (manhattan(from, to) > MAX_RANGE * 2) {
			return null;
		}

		Map<BlockPos, Double> gScore = new HashMap<>();
		Map<BlockPos, BlockPos> cameFrom = new HashMap<>();
		Map<BlockPos, Double> fScore = new HashMap<>();
		PriorityQueue<BlockPos> open = new PriorityQueue<>(Comparator.comparingDouble(p -> fScore.getOrDefault(p, Double.MAX_VALUE)));

		gScore.put(from, 0.0D);
		fScore.put(from, heuristic(from, to));
		open.add(from);

		int visited = 0;
		while (!open.isEmpty() && visited < maxNodes) {
			BlockPos current = open.poll();
			visited++;
			if (current.equals(to)) {
				return buildPath(cameFrom, current);
			}
			double currentG = gScore.getOrDefault(current, Double.MAX_VALUE);
			for (Object[] move : neighbours(level, current, to)) {
				BlockPos next = (BlockPos) move[0];
				double step = (Double) move[1];
				double tentative = currentG + step;
				if (tentative >= gScore.getOrDefault(next, Double.MAX_VALUE)) {
					continue;
				}
				cameFrom.put(next, current);
				gScore.put(next, tentative);
				fScore.put(next, tentative + heuristic(next, to));
				if (!open.contains(next)) {
					open.add(next);
				}
			}
		}
		return null;
	}

	private static List<BlockPos> buildPath(Map<BlockPos, BlockPos> cameFrom, BlockPos end) {
		List<BlockPos> path = new ArrayList<>();
		BlockPos cursor = end;
		while (cursor != null) {
			path.add(cursor);
			cursor = cameFrom.get(cursor);
		}
		Collections.reverse(path);
		if (!path.isEmpty()) {
			path.remove(0);
		}
		return path;
	}

	private static List<Object[]> neighbours(ServerLevel level, BlockPos from, BlockPos goal) {
		List<Object[]> result = new ArrayList<>(4);
		for (int[] dir : HORIZONTAL) {
			BlockPos side = from.offset(dir[0], 0, dir[1]);

			// 同一层平地
			if (canStand(level, side)) {
				result.add(new Object[] { side, 1.0D });
				continue;
			}
			// 上一格台阶（需要跳）
			if (canStand(level, side.above()) && isClear(level, side.above(2))) {
				result.add(new Object[] { side.above(), 2.2D });
				continue;
			}
			// 往下掉 1~3 格
			for (int drop = 1; drop <= 3; drop++) {
				BlockPos below = side.below(drop);
				if (canStand(level, below)) {
					result.add(new Object[] { below, 1.0D + 0.4D * drop });
					break;
				}
			}
		}
		result.removeIf(o -> Math.abs(((BlockPos) o[0]).getY() - goal.getY()) > 6);
		return result;
	}

	private static double heuristic(BlockPos a, BlockPos b) {
		return Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ())
				+ Math.abs(a.getY() - b.getY()) * 1.6D;
	}

	private static int manhattan(BlockPos a, BlockPos b) {
		return Math.abs(a.getX() - b.getX()) + Math.abs(a.getY() - b.getY()) + Math.abs(a.getZ() - b.getZ());
	}

	/**
	 * 站在这里是否合理：脚下有实心方块，脚和头两格都能通过。
	 */
	public static boolean canStand(ServerLevel level, BlockPos feet) {
		if (feet.getY() < level.getMinY() || feet.getY() > level.getMaxY()) {
			return false;
		}
		if (!level.isLoaded(feet)) {
			return false;
		}
		if (!isClear(level, feet) || !isClear(level, feet.above())) {
			return false;
		}
		BlockPos below = feet.below();
		BlockState state = level.getBlockState(below);
		if (state.getCollisionShape(level, below).isEmpty()) {
			return false;
		}
		return state.isFaceSturdy(level, below, Direction.UP);
	}

	/**
	 * 把任意坐标归到「脚下那一格」：如果这里能站就用它，否则试着往下/往上找最近能站的地方。
	 */
	private static BlockPos standCellAt(ServerLevel level, BlockPos pos) {
		if (canStand(level, pos)) {
			return pos;
		}
		for (int drop = 1; drop <= 4; drop++) {
			if (canStand(level, pos.below(drop))) {
				return pos.below(drop);
			}
		}
		for (int up = 1; up <= 3; up++) {
			if (canStand(level, pos.above(up))) {
				return pos.above(up);
			}
		}
		return null;
	}

	private static boolean isClear(ServerLevel level, BlockPos pos) {
		return level.isLoaded(pos) && level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
	}
}
