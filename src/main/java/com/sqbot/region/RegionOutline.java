package com.sqbot.region;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * 用红色粒子在世界上画出拾取区域的长方体边框。
 *
 * <p>纯视觉，不读写方块、不加载区块、不影响正在进行的任务；服务端发包，原版客户端就能看见。
 * 只在指定的观察者客户端上显示（点了 /sq list 里序号的那个人），显示若干秒后自动消失。</p>
 */
public final class RegionOutline {
	/** 纯红粒子，scale 越大颗粒越明显。 */
	private static final DustParticleOptions RED_DUST = new DustParticleOptions(0xE01B1B, 2.0F);
	/** 每多少 tick 重撒一遍（粒子有寿命，需要刷）。 */
	private static final int REFRESH_INTERVAL = 3;
	/** 一条边框上最多撒多少个点，大区域自动拉稀。 */
	private static final int MAX_POINTS = 900;
	/** 同时最多保留几条边框。 */
	private static final int MAX_ACTIVE = 8;

	private static final class Outline {
		private final ServerLevel level;
		private final WarehouseRegion region;
		private final ServerPlayer viewer;
		private final List<double[]> points;
		private int ticksLeft;
		private int refreshTimer;

		private Outline(ServerLevel level, WarehouseRegion region, ServerPlayer viewer, List<double[]> points,
				int ticksLeft) {
			this.level = level;
			this.region = region;
			this.viewer = viewer;
			this.points = points;
			this.ticksLeft = ticksLeft;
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
		ACTIVE.add(new Outline(level, region, viewer, buildPoints(region), ticks));
		// 立刻撒一遍，点完马上能看见
		draw(ACTIVE.get(ACTIVE.size() - 1));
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

	private static void draw(Outline outline) {
		if (outline.viewer != null && (outline.viewer.isRemoved() || outline.viewer.hasDisconnected())) {
			ACTIVE.remove(outline);
			return;
		}
		for (double[] point : outline.points) {
			if (outline.viewer != null) {
				// 只发给点序号的那个人，而且不受 32 格距离限制：站在区域外面也能看到整个框
				outline.level.sendParticles(outline.viewer, RED_DUST, true, true,
						point[0], point[1], point[2], 1, 0.0D, 0.0D, 0.0D, 0.0D);
			} else {
				// 控制台发起的就广播给附近玩家
				outline.level.sendParticles(RED_DUST, point[0], point[1], point[2], 1,
						0.0D, 0.0D, 0.0D, 0.0D);
			}
		}
	}

	/**
	 * 把一个长方体的 12 条棱拆成一串采样点（用整方块边界，也就是箱子外沿）。
	 */
	private static List<double[]> buildPoints(WarehouseRegion region) {
		double x0 = region.minX();
		double y0 = region.minY();
		double z0 = region.minZ();
		double x1 = region.maxX() + 1.0D;
		double y1 = region.maxY() + 1.0D;
		double z1 = region.maxZ() + 1.0D;

		List<double[]> points = new ArrayList<>();
		double perimeter = 4.0D * ((x1 - x0) + (y1 - y0) + (z1 - z0));
		double step = Math.max(1.0D, perimeter / (double) MAX_POINTS);

		// 上下两个矩形
		line(points, x0, y0, z0, x1, y0, z0, step);
		line(points, x1, y0, z0, x1, y0, z1, step);
		line(points, x1, y0, z1, x0, y0, z1, step);
		line(points, x0, y0, z1, x0, y0, z0, step);

		line(points, x0, y1, z0, x1, y1, z0, step);
		line(points, x1, y1, z0, x1, y1, z1, step);
		line(points, x1, y1, z1, x0, y1, z1, step);
		line(points, x0, y1, z1, x0, y1, z0, step);

		// 四条竖棱
		line(points, x0, y0, z0, x0, y1, z0, step);
		line(points, x1, y0, z0, x1, y1, z0, step);
		line(points, x1, y0, z1, x1, y1, z1, step);
		line(points, x0, y0, z1, x0, y1, z1, step);

		return points;
	}

	private static void line(List<double[]> points, double ax, double ay, double az,
			double bx, double by, double bz, double step) {
		double dx = bx - ax;
		double dy = by - ay;
		double dz = bz - az;
		double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (length <= 0.0D) {
			return;
		}
		int count = Math.max(1, (int) Math.round(length / step));
		for (int i = 0; i <= count; i++) {
			double t = (double) i / (double) count;
			points.add(new double[] { ax + dx * t, ay + dy * t, az + dz * t });
		}
	}
}
