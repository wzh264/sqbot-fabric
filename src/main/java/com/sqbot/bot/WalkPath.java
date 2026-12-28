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
 * 不会穿墙、不会钻方块。找不到路就返回 null，由调用方决定跳过该目标或等待，
 * 绝不会把假人瞬移过去。</p>
 */
public final class WalkPath {
	/** 搜索节点上限，防止大仓库把主线程拖住。 */
	public static final int DEFAULT_MAX_NODES = 12000;
	/** 搜索范围：水平方向（曼哈顿距离）上限。 */
	private static final int MAX_HORIZONTAL_RANGE = 96;
	/** 搜索范围：竖直高度差上限。 */
	private static final int MAX_VERTICAL_RANGE = 24;
	/** 最多往下掉几格（假人落地不受摔落伤害，多层货架也能直接下来）。 */
	private static final int MAX_FALL = 6;

	private static final int[][] HORIZONTAL = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
	private static final double WALK_COST = 1.0D;
	private static final double STEP_UP_COST = 2.2D;
	private static final double DROP_COST_PER_BLOCK = 0.4D;

	private WalkPath() {
	}

	/** 待展开的候选路线：到达 {@code pos} 的实际代价 {@code g}，以及估价 {@code f = g + h}。 */
	private record Open(BlockPos pos, double g, double f) {
	}

	private record Neighbour(BlockPos pos, double cost) {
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
		if (Math.abs(from.getX() - to.getX()) + Math.abs(from.getZ() - to.getZ()) > MAX_HORIZONTAL_RANGE
				|| Math.abs(from.getY() - to.getY()) > MAX_VERTICAL_RANGE) {
			return null;
		}

		Map<BlockPos, Double> gScore = new HashMap<>();
		Map<BlockPos, BlockPos> cameFrom = new HashMap<>();
		// 不直接改写队列里的节点分数：找到更优路线时重新入队一条记录，poll 时丢弃过期的旧记录。
		PriorityQueue<Open> open = new PriorityQueue<>(Comparator.comparingDouble(Open::f));
		gScore.put(from, 0.0D);
		open.add(new Open(from, 0.0D, heuristic(from, to)));

		int visited = 0;
		while (!open.isEmpty() && visited < maxNodes) {
			Open current = open.poll();
			double best = gScore.getOrDefault(current.pos(), Double.MAX_VALUE);
			if (current.g() > best + 1.0E-9D) {
				// 这个格子已经有更优路线了，队列里这条是旧记录
				continue;
			}
			visited++;
			if (current.pos().equals(to)) {
				return buildPath(cameFrom, current.pos());
			}
			for (Neighbour neighbour : neighbours(level, current.pos(), to)) {
				double tentative = best + neighbour.cost();
				if (tentative >= gScore.getOrDefault(neighbour.pos(), Double.MAX_VALUE)) {
					continue;
				}
				cameFrom.put(neighbour.pos(), current.pos());
				gScore.put(neighbour.pos(), tentative);
				open.add(new Open(neighbour.pos(), tentative, tentative + heuristic(neighbour.pos(), to)));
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

	private static List<Neighbour> neighbours(ServerLevel level, BlockPos from, BlockPos goal) {
		List<Neighbour> result = new ArrayList<>(4);
		for (int[] dir : HORIZONTAL) {
			BlockPos side = from.offset(dir[0], 0, dir[1]);
			if (!level.isLoaded(side)) {
				continue;
			}

			// 1) 同一层平地
			if (canStand(level, side)) {
				result.add(new Neighbour(side, WALK_COST));
				continue;
			}

			// 2) 上一格台阶（需要跳）：起跳处头顶要有空间，落点要站得住
			if (canStand(level, side.above()) && isClear(level, from.above(2)) && isClear(level, side.above(2))) {
				result.add(new Neighbour(side.above(), STEP_UP_COST));
				continue;
			}

			// 3) 往下掉 1~3 格：侧面这一列的身体通道必须真的能过去，不能隔着墙/箱子“掉下去”
			if (!isClear(level, side)) {
				continue;
			}
			for (int drop = 1; drop <= MAX_FALL; drop++) {
				BlockPos below = side.below(drop);
				if (!level.isLoaded(below)) {
					break;
				}
				if (!canStand(level, below)) {
					continue;
				}
				boolean columnClear = true;
				for (int y = 0; y < drop; y++) {
					if (!isClear(level, side.below(y))) {
						columnClear = false;
						break;
					}
				}
				if (!columnClear) {
					break;
				}
				result.add(new Neighbour(below, WALK_COST + DROP_COST_PER_BLOCK * drop));
				break;
			}
		}
		result.removeIf(option -> Math.abs(option.pos().getY() - goal.getY()) > 8);
		return result;
	}

	private static double heuristic(BlockPos a, BlockPos b) {
		return Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ())
				+ Math.abs(a.getY() - b.getY());
	}

	/**
	 * 站在这里是否合理：脚下有实心方块（上表面能站住），脚和头两格都能通过，区块已加载。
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
	public static BlockPos standCellAt(ServerLevel level, BlockPos pos) {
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
