package com.sqbot.container;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.sqbot.region.RegionStore;
import com.sqbot.region.WarehouseRegion;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * 扫描 /sq qx 区域内、已经加载出来的容器方块。
 *
 * <p>只认箱子（含大箱子的两半）、木桶、潜影盒三类容器；熔炉、漏斗、发射器、投掷器、
 * 合成器、酿造台等其它 Container 一律跳过，模组不会去碰它们。</p>
 *
 * <p>只遍历区域覆盖到的已加载区块里的方块实体，不会逐个方块判断，也不会去加载新区块。</p>
 */
public final class ContainerScanner {
	private ContainerScanner() {
	}

	/**
	 * 这个容器是否允许被拾取假人打开。只放行箱子、木桶、潜影盒。
	 */
	public static boolean isAllowed(BlockEntity blockEntity) {
		return blockEntity instanceof ChestBlockEntity
				|| blockEntity instanceof BarrelBlockEntity
				|| blockEntity instanceof ShulkerBoxBlockEntity;
	}

	public static List<BlockPos> scan(ServerLevel level) {
		String dimension = level.dimension().identifier().toString();
		Set<BlockPos> found = new LinkedHashSet<>();
		for (WarehouseRegion region : RegionStore.inDimension(dimension)) {
			found.addAll(scanRegion(level, region));
		}
		return new ArrayList<>(found);
	}

	/**
	 * 大箱子的另一半在哪；不是大箱子（单箱、木桶、潜影盒）就返回 null。
	 */
	public static BlockPos chestPartner(ServerLevel level, BlockPos pos) {
		net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
		if (!(state.getBlock() instanceof net.minecraft.world.level.block.ChestBlock)) {
			return null;
		}
		if (state.getValue(net.minecraft.world.level.block.ChestBlock.TYPE)
				== net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
			return null;
		}
		BlockPos partner = net.minecraft.world.level.block.ChestBlock.getConnectedBlockPos(pos, state);
		net.minecraft.world.level.block.state.BlockState other = level.getBlockState(partner);
		if (other.getBlock() instanceof net.minecraft.world.level.block.ChestBlock
				&& other.getValue(net.minecraft.world.level.block.ChestBlock.TYPE)
						!= net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
			return partner;
		}
		return null;
	}

	/**
	 * 这个方块算不算「在区域里」。
	 *
	 * <p>大箱子是一个整体，只要**任意一半**在区域内就整箱算在区域内——否则区域边界正好切在大箱子缝上时，
	 * 另一半里的物品会永远扫不到、也取不到。</p>
	 */
	public static boolean insideRegion(ServerLevel level, WarehouseRegion region, BlockPos pos) {
		if (region.contains(pos)) {
			return true;
		}
		BlockPos partner = chestPartner(level, pos);
		return partner != null && region.contains(partner);
	}

	/**
	 * 这个位置的容器是否落在当前维度的任一拾取区域里（大箱子按整箱判断）。
	 */
	public static boolean reachable(ServerLevel level, BlockPos pos) {
		String dimension = level.dimension().identifier().toString();
		for (WarehouseRegion region : RegionStore.inDimension(dimension)) {
			if (insideRegion(level, region, pos)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 扫描单个区域里已加载的容器方块。
	 */
	public static List<BlockPos> scanRegion(ServerLevel level, WarehouseRegion region) {
		Set<BlockPos> found = new LinkedHashSet<>();
		for (int chunkX = region.minX() >> 4; chunkX <= region.maxX() >> 4; chunkX++) {
			for (int chunkZ = region.minZ() >> 4; chunkZ <= region.maxZ() >> 4; chunkZ++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
				if (chunk == null) {
					continue;
				}
				for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
					if (!(blockEntity instanceof Container) || !isAllowed(blockEntity)) {
						continue;
					}
					BlockPos pos = blockEntity.getBlockPos();
					if (insideRegion(level, region, pos)) {
						found.add(pos.immutable());
					}
				}
			}
		}
		return new ArrayList<>(found);
	}

	/**
	 * 扫描前先把这个区域覆盖的区块加载起来，这样远处没人在的仓库也能被看见。
	 *
	 * @param maxChunks 最多允许加载多少个区块，超了就整体不动，避免拖垮主线程
	 * @return {@code [区域区块总数, 已加载/触发的区块数（超限为 -1）]}
	 */
	public static int[] prepare(ServerLevel level, WarehouseRegion region, int maxChunks) {
		int chunkCountX = (region.maxX() >> 4) - (region.minX() >> 4) + 1;
		int chunkCountZ = (region.maxZ() >> 4) - (region.minZ() >> 4) + 1;
		int total = chunkCountX * chunkCountZ;
		if (total > maxChunks) {
			return new int[] { total, -1 };
		}

		int loaded = 0;
		for (int chunkX = region.minX() >> 4; chunkX <= region.maxX() >> 4; chunkX++) {
			for (int chunkZ = region.minZ() >> 4; chunkZ <= region.maxZ() >> 4; chunkZ++) {
				try {
					level.getChunk(chunkX, chunkZ);
					loaded++;
				} catch (Throwable ignored) {
					// 单个区块加载失败不影响其它区块
				}
			}
		}
		return new int[] { total, loaded };
	}

	/**
	 * 统计区域内“被白名单排除”的容器，以及它们里面有多少目标物品。
	 * 只用于把失败原因说清楚，不参与取货。
	 *
	 * @return {@code [被跳过的容器数, 这些容器里的目标物品总数]}
	 */
	public static int[] countIgnored(ServerLevel level, net.minecraft.world.item.Item item) {
		String dimension = level.dimension().identifier().toString();
		Set<BlockPos> found = new LinkedHashSet<>();
		int total = 0;

		for (WarehouseRegion region : RegionStore.inDimension(dimension)) {
			int minChunkX = region.minX() >> 4;
			int maxChunkX = region.maxX() >> 4;
			int minChunkZ = region.minZ() >> 4;
			int maxChunkZ = region.maxZ() >> 4;

			for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
				for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
					LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
					if (chunk == null) {
						continue;
					}
					for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
						if (!(blockEntity instanceof Container container) || isAllowed(blockEntity)) {
							continue;
						}
						if (!insideRegion(level, region, blockEntity.getBlockPos())) {
							continue;
						}
						found.add(blockEntity.getBlockPos().immutable());
						total += com.sqbot.item.ItemStacks.countWithShulkers(container, item);
					}
				}
			}
		}

		return new int[] { found.size(), total };
	}

	/**
	 * 单个区域的体检数据，给 {@code /sq list} 用：看这个区域到底有没有被扫到。
	 *
	 * @return {@code [总区块数, 已加载区块数, 箱子数, 木桶数, 潜影盒数, 其它容器数]}
	 */
	public static int[] stats(ServerLevel level, WarehouseRegion region) {
		int chunks = 0;
		int loaded = 0;
		int chests = 0;
		int barrels = 0;
		int shulkers = 0;
		int others = 0;

		for (int chunkX = region.minX() >> 4; chunkX <= region.maxX() >> 4; chunkX++) {
			for (int chunkZ = region.minZ() >> 4; chunkZ <= region.maxZ() >> 4; chunkZ++) {
				chunks++;
				LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
				if (chunk == null) {
					continue;
				}
				loaded++;
				for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
					if (!(blockEntity instanceof Container) || !insideRegion(level, region, blockEntity.getBlockPos())) {
						continue;
					}
					if (blockEntity instanceof ChestBlockEntity) {
						chests++;
					} else if (blockEntity instanceof BarrelBlockEntity) {
						barrels++;
					} else if (blockEntity instanceof ShulkerBoxBlockEntity) {
						shulkers++;
					} else {
						others++;
					}
				}
			}
		}

		return new int[] { chunks, loaded, chests, barrels, shulkers, others };
	}
}
