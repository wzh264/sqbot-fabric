package com.sqbot.region;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * 用红色粒子在世界上画出拾取区域的长方体边框。
 *
 * <p>纯视觉，不读写方块、不加载区块、不影响正在进行的任务；服务端发包，原版客户端就能看见。
 * 只在指定的观察者客户端上显示（点了 /sq list 里序号的那个人），显示若干秒后自动消失。</p>
 *
 * <p>注意原版限制：单个玩家发包时，距离超过 512 格（overrideLimiter 时的上限）服务端会直接丢弃。
 * 所以这里每 tick 都试一次，玩家走进 512 格内就会开始显示，不用重新点。</p>
 */
public final class RegionOutline {
	/** 纯红粒子，scale 越大颗粒越明显。 */
	private static final DustParticleOptions RED_DUST = new DustParticleOptions(0xFF2020, 1.4F);
	/** 每多少 tick 重撒一遍（粒子有寿命，需要刷）。 */
	private static final int REFRESH_INTERVAL = 4;
	/** 一条棱上撒多少个点（每格约 1.5 个），上下限。 */
	private static final double POINTS_PER_BLOCK = 1.5D;
	private static final int MIN_EDGE_POINTS = 6;
	private static final int MAX_EDGE_POINTS = 300;
	/** 同时最多保留几条边框。 */
	private static final int MAX_ACTIVE = 8;
	/** 原版单人发粒子的距离上限。 */
	public static final double MAX_VISIBLE_DISTANCE = 512.0D;

	private static final class Outline {
		private final ServerLevel level;
		private final WarehouseRegion region;
		private final ServerPlayer viewer;
		/** 12 条棱，每条 6 个数：ax, ay, az, bx, by, bz。 */
		private final List<double[]> edges;
		private final List<double[]> corners;
		private int ticksLeft;
		private int refreshTimer;

		private Outline(ServerLevel level, WarehouseRegion region, ServerPlayer viewer, List<double[]> edges,
				List<double[]> corners, int ticksLeft) {
			this.level = level;
			this.region = region;
			this.viewer = viewer;
			this.edges = edges;
			this.corners = corners;
			this.ticksLeft = ticksLeft;
			this.refreshTimer = 0;
		}
	}

	private static final List<Outline> ACTIVE = new ArrayList<>();

	private RegionOutline() {
	}

	/**
	 * 开始画边框。
	 *
	 * @param seconds 持续秒数（1-60）
	 */
	public static void start(ServerLevel level, WarehouseRegion region, ServerPlayer viewer, int seconds) {
		int ticks = Math.max(20, Math.min(60, seconds) * 20);
		// 同一个观察者只保留一条，避免叠加
		ACTIVE.removeIf(outline -> outline.viewer == viewer);
		if (ACTIVE.size() >= MAX_ACTIVE) {
			ACTIVE.remove(0);
		}
		List<double[]> edges = buildEdges(region);
		List<double[]> corners = buildCorners(region);
		Outline outline = new Outline(level, region, viewer, edges, corners, ticks);
		ACTIVE.add(outline);
		if (viewer != null) {
			double distance = distance(viewer, region);
			com.sqbot.SqBotMod.LOGGER.info("[sq] 画区域边框：观察者 {}，距离 {} 格，{} 秒，12 条棱 / 每 "
					+ REFRESH_INTERVAL + " tick 刷新{}", viewer.getGameProfile().name(), (int) distance, seconds,
					distance > MAX_VISIBLE_DISTANCE ? "（超过 512 格，原版会丢弃粒子，接近后自动出现）" : "");
		}
		// 立刻撒一遍，点完马上能看见
		draw(outline);
	}

	/**
	 * 观察者到区域中心的距离（给命令回显用）。
	 */
	public static double distance(ServerPlayer viewer, WarehouseRegion region) {
		double cx = (region.minX() + region.maxX() + 1.0D) / 2.0D;
		double cy = (region.minY() + region.maxY() + 1.0D) / 2.0D;
		double cz = (region.minZ() + region.maxZ() + 1.0D) / 2.0D;
		return viewer.position().distanceTo(new Vec3(cx, cy, cz));
	}

	public static void clear() {
		ACTIVE.clear();
	}

	public static void clearFor(ServerPlayer viewer) {
		ACTIVE.removeIf(outline -> outline.viewer == viewer);
	}

	/**
	 * 每 tick 推进，到时间自动结束。
	 */
	public static void tick() {
		if (ACTIVE.isEmpty()) {
			return;
		}
		for (int i = ACTIVE.size() - 1; i >= 0; i--) {
			Outline outline = ACTIVE.get(i);
			outline.ticksLeft--;
			if (outline.ticksLeft <= 0) {
				ACTIVE.remove(i);
				continue;
			}
			outline.refreshTimer--;
			if (outline.refreshTimer <= 0) {
				outline.refreshTimer = REFRESH_INTERVAL;
				draw(outline);
			}
		}
	}

	/**
	 * 撒一遍粒子。每一条棱只发一个包（粒子在棱上均匀铺开），12 条棱 + 8 个角，
	 * 一次刷新总共 20 个包，不会把客户端刷爆。
	 */
	private static void draw(Outline outline) {
		ServerPlayer viewer = outline.viewer;
		if (viewer != null && (viewer.isRemoved() || viewer.hasDisconnected())) {
			ACTIVE.remove(outline);
			return;
		}
		if (viewer == null) {
			// 控制台发起：广播给区域附近所有玩家
			for (double[] edge : outline.edges) {
				drawEdge(outline.level, null, edge);
			}
			return;
		}
		// 必须用观察者自己所在的 world 发包，否则原版直接丢弃
		ServerLevel viewerLevel = viewer.level();
		if (viewerLevel != outline.level) {
			return;
		}
		for (double[] edge : outline.edges) {
			drawEdge(viewerLevel, viewer, edge);
		}
		for (double[] corner : outline.corners) {
			// 每个角多撒几颗，远看也能看出拐角
			viewerLevel.sendParticles(viewer, RED_DUST, true, true, corner[0], corner[1], corner[2], 6,
					0.12D, 0.12D, 0.12D, 0.0D);
		}
	}

	/**
	 * 一条棱只发一个包：粒子在棱上均匀铺开（散布半径取半长）。
	 */
	private static void drawEdge(ServerLevel level, ServerPlayer viewer, double[] edge) {
		double ax = edge[0];
		double ay = edge[1];
		double az = edge[2];
		double bx = edge[3];
		double by = edge[4];
		double bz = edge[5];
		double length = Math.sqrt((bx - ax) * (bx - ax) + (by - ay) * (by - ay) + (bz - az) * (bz - az));
		if (length <= 0.0D) {
			return;
		}
		int count = (int) Math.round(length * POINTS_PER_BLOCK);
		count = Math.max(MIN_EDGE_POINTS, Math.min(MAX_EDGE_POINTS, count));
		double cx = (ax + bx) / 2.0D;
		double cy = (ay + by) / 2.0D;
		double cz = (az + bz) / 2.0D;
		double sx = Math.abs(bx - ax) / 2.0D;
		double sy = Math.abs(by - ay) / 2.0D;
		double sz = Math.abs(bz - az) / 2.0D;
		if (viewer != null) {
			level.sendParticles(viewer, RED_DUST, true, true, cx, cy, cz, count, sx, sy, sz, 0.0D);
		} else {
			level.sendParticles(RED_DUST, cx, cy, cz, count, sx, sy, sz, 0.0D);
		}
	}

	/**
	 * 长方体的 12 条棱（用整方块边界，也就是箱子外沿）。
	 */
	private static List<double[]> buildEdges(WarehouseRegion region) {
		double x0 = region.minX();
		double y0 = region.minY();
		double z0 = region.minZ();
		double x1 = region.maxX() + 1.0D;
		double y1 = region.maxY() + 1.0D;
		double z1 = region.maxZ() + 1.0D;

		List<double[]> edges = new ArrayList<>();
		// 下底面
		edges.add(new double[] { x0, y0, z0, x1, y0, z0 });
		edges.add(new double[] { x1, y0, z0, x1, y0, z1 });
		edges.add(new double[] { x1, y0, z1, x0, y0, z1 });
		edges.add(new double[] { x0, y0, z1, x0, y0, z0 });
		// 上底面
		edges.add(new double[] { x0, y1, z0, x1, y1, z0 });
		edges.add(new double[] { x1, y1, z0, x1, y1, z1 });
		edges.add(new double[] { x1, y1, z1, x0, y1, z1 });
		edges.add(new double[] { x0, y1, z1, x0, y1, z0 });
		// 四条竖棱
		edges.add(new double[] { x0, y0, z0, x0, y1, z0 });
		edges.add(new double[] { x1, y0, z0, x1, y1, z0 });
		edges.add(new double[] { x1, y0, z1, x1, y1, z1 });
		edges.add(new double[] { x0, y0, z1, x0, y1, z1 });
		return edges;
	}

	private static List<double[]> buildCorners(WarehouseRegion region) {
		double x0 = region.minX();
		double y0 = region.minY();
		double z0 = region.minZ();
		double x1 = region.maxX() + 1.0D;
		double y1 = region.maxY() + 1.0D;
		double z1 = region.maxZ() + 1.0D;
		List<double[]> corners = new ArrayList<>();
		for (double x : new double[] { x0, x1 }) {
			for (double y : new double[] { y0, y1 }) {
				for (double z : new double[] { z0, z1 }) {
					corners.add(new double[] { x, y, z });
				}
			}
		}
		return corners;
	}
}
