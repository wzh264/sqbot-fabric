package com.sqbot.region;

import net.minecraft.core.BlockPos;

/**
 * 一个由 /sq qx 圈选出来的拾取区域（长方体，两端点均包含）。
 */
public final class WarehouseRegion {
	private final int x1;
	private final int y1;
	private final int z1;
	private final int x2;
	private final int y2;
	private final int z2;
	private final String comment;
	private final String dimension;

	public WarehouseRegion(BlockPos a, BlockPos b, String comment, String dimension) {
		this.x1 = Math.min(a.getX(), b.getX());
		this.y1 = Math.min(a.getY(), b.getY());
		this.z1 = Math.min(a.getZ(), b.getZ());
		this.x2 = Math.max(a.getX(), b.getX());
		this.y2 = Math.max(a.getY(), b.getY());
		this.z2 = Math.max(a.getZ(), b.getZ());
		this.comment = comment == null ? "" : comment;
		this.dimension = dimension == null ? "" : dimension;
	}

	public WarehouseRegion(int x1, int y1, int z1, int x2, int y2, int z2, String comment, String dimension) {
		this(new BlockPos(x1, y1, z1), new BlockPos(x2, y2, z2), comment, dimension);
	}

	public String dimension() {
		return dimension;
	}

	public String comment() {
		return comment;
	}

	public int minX() {
		return x1;
	}

	public int minY() {
		return y1;
	}

	public int minZ() {
		return z1;
	}

	public int maxX() {
		return x2;
	}

	public int maxY() {
		return y2;
	}

	public int maxZ() {
		return z2;
	}

	public boolean contains(BlockPos pos) {
		return pos.getX() >= x1 && pos.getX() <= x2
				&& pos.getY() >= y1 && pos.getY() <= y2
				&& pos.getZ() >= z1 && pos.getZ() <= z2;
	}

	public boolean sameDimension(String other) {
		return dimension.equals(other);
	}

	public String describe() {
		return "[" + x1 + ", " + y1 + ", " + z1 + "] ~ [" + x2 + ", " + y2 + ", " + z2 + "]  " + comment;
	}
}
