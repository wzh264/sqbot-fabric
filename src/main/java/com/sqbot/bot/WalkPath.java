package com.sqbot.bot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * 让假人像玩家一样走路的简易网格寻路（A*）。
 *
 * <p>只在「能站人的格子」之间走：4 个水平方向，允许上一格台阶（跳）和往下掉 1~6 格，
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
	/** 玩家碰撞箱：宽 0.6、高 1.8；各缩一点，避免刚好贴着方块边界时被误判碰撞。 */
	private static final double PLAYER_HALF_WIDTH = 0.3D - 1.0E-4D;
	private static final double PLAYER_HEIGHT = 1.8D - 1.0E-3D;
	/** 支撑探测盒的厚度。 */
	private static final double SUPPORT_DEPTH = 0.02D;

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
		// 同一次搜索里格子状态不会变：可站立脚高按格子缓存，避免同一格反复做碰撞查询
		Map<BlockPos, Double> feetCache = new HashMap<>();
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
			for (Neighbour neighbour : neighbours(level, current.pos(), to, feetCache)) {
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

	private static List<Neighbour> neighbours(ServerLevel level, BlockPos from, BlockPos goal,
			Map<BlockPos, Double> feetCache) {
		List<Neighbour> result = new ArrayList<>(4);
		for (int[] dir : HORIZONTAL) {
			BlockPos side = from.offset(dir[0], 0, dir[1]);
			if (!level.isLoaded(side)) {
				continue;
			}

			// 1) 同一层平地
			if (canStand(level, side, feetCache)) {
				result.add(new Neighbour(side, WALK_COST));
				continue;
			}

			// 2) 上一格台阶（需要跳）：起跳处头顶要有空间，落点要站得住
			if (canStand(level, side.above(), feetCache) && isClear(level, from.above(2))
					&& isClear(level, side.above(2))) {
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
				if (!canStand(level, below, feetCache)) {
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
	 * 站在 {@code cell} 这个「脚所在的方块格」（也就是 {@code player.blockPosition()}）时，
	 * 脚底的实际高度；站不了返回 {@code NaN}。
	 *
	 * <p>判定基于真实碰撞体而不是「脚下必须是完整实心方块」：
	 * 优先看格底（正下方方块的顶面，包括上半砖、楼梯上半级的顶面等）；
	 * 否则看格子内部本身有半高/薄片方块的情况（下半个台阶、楼梯底级、地毯、雪层等），
	 * 取脚底范围内碰撞体的最高顶面。两种都要求 0.6×1.8 的玩家碰撞箱没有碰撞。</p>
	 */
	public static double standFeetY(ServerLevel level, BlockPos cell) {
		if (cell.getY() < level.getMinY() || cell.getY() > level.getMaxY()) {
			return Double.NaN;
		}
		if (!level.isLoaded(cell)) {
			return Double.NaN;
		}
		double x = cell.getX() + 0.5D;
		double z = cell.getZ() + 0.5D;

		// 1) 脚踩在格底（正下方方块 / 同格上半部分的顶面，例如上半砖、楼梯顶面）
		double feet = cell.getY();
		if (hasSupport(level, x, feet, z) && bodyClear(level, x, feet, z)) {
			return feet;
		}

		// 2) 格子内部本身是半高/薄片方块：站在它的顶面上（脚高落在格子内部）
		double top = highestTopInFootprint(level, cell);
		if (top > 1.0E-4D && top < 1.0D - 1.0E-4D) {
			feet = cell.getY() + top;
			if (hasSupport(level, x, feet, z) && bodyClear(level, x, feet, z)) {
				return feet;
			}
		}
		return Double.NaN;
	}

	/**
	 * 站在这里是否合理：玩家碰撞箱放得下、脚下有真实支撑（楼梯/台阶/地毯等薄地面也算）。
	 */
	public static boolean canStand(ServerLevel level, BlockPos feet) {
		return !Double.isNaN(standFeetY(level, feet));
	}

	private static boolean canStand(ServerLevel level, BlockPos feet, Map<BlockPos, Double> feetCache) {
		return !Double.isNaN(cachedFeetY(level, feet, feetCache));
	}

	private static double cachedFeetY(ServerLevel level, BlockPos cell, Map<BlockPos, Double> feetCache) {
		Double cached = feetCache.get(cell);
		if (cached != null) {
			return cached;
		}
		double value = standFeetY(level, cell);
		feetCache.put(cell, value);
		return value;
	}

	/** 脚底正下方 2 厘米范围内有没有碰撞体（任何形状的顶面都算支撑）。 */
	private static boolean hasSupport(ServerLevel level, double x, double feetY, double z) {
		AABB support = new AABB(x - PLAYER_HALF_WIDTH, feetY - SUPPORT_DEPTH, z - PLAYER_HALF_WIDTH,
				x + PLAYER_HALF_WIDTH, feetY, z + PLAYER_HALF_WIDTH);
		return !level.noCollision(support);
	}

	/** 从脚底往上 1.8 格高的玩家碰撞箱没有被方块挡住。 */
	private static boolean bodyClear(ServerLevel level, double x, double feetY, double z) {
		AABB body = new AABB(x - PLAYER_HALF_WIDTH, feetY + 1.0E-4D, z - PLAYER_HALF_WIDTH,
				x + PLAYER_HALF_WIDTH, feetY + PLAYER_HEIGHT, z + PLAYER_HALF_WIDTH);
		return level.noCollision(body);
	}

	/**
	 * 格子自身碰撞体在玩家脚底范围（格子中央 0.6×0.6）内的最高顶面（0~1，相对格子底部）。
	 * 楼梯之类的最高顶面通常是 1.0，这类由「站在上面一格」的格底支撑路径处理。
	 */
	private static double highestTopInFootprint(ServerLevel level, BlockPos cell) {
		BlockState state = level.getBlockState(cell);
		VoxelShape shape = state.getCollisionShape(level, cell);
		if (shape.isEmpty()) {
			return 0.0D;
		}
		double top = 0.0D;
		double minX = 0.5D - PLAYER_HALF_WIDTH;
		double maxX = 0.5D + PLAYER_HALF_WIDTH;
		for (AABB box : shape.toAabbs()) {
			if (box.maxX > minX && box.minX < maxX && box.maxZ > minX && box.minZ < maxX) {
				top = Math.max(top, box.maxY);
			}
		}
		return top;
	}

	/**
	 * 把任意坐标归到「脚下那一格」：如果这里能站就用它，否则试着往下/往上找最近能站的地方。
	 */
	public static BlockPos standCellAt(ServerLevel level, BlockPos pos) {
		return standCellAt(level, pos, 4, 3);
	}

	/**
	 * 在竖直方向上找最近的可站立格：先看自己，再往下 {@code maxDown} 格，最后往上 {@code maxUp} 格。
	 * 给“假人不在线时召在玩家附近”用（玩家飞得较高时沿正下方找地面）。
	 */
	public static BlockPos standCellAt(ServerLevel level, BlockPos pos, int maxDown, int maxUp) {
		if (canStand(level, pos)) {
			return pos;
		}
		for (int drop = 1; drop <= maxDown; drop++) {
			if (canStand(level, pos.below(drop))) {
				return pos.below(drop);
			}
		}
		for (int up = 1; up <= maxUp; up++) {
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
