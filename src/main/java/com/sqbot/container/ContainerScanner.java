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
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * 扫描 /sq qx 区域内、已经加载出来的容器方块。
 *
 * <p>只遍历区域覆盖到的已加载区块里的方块实体，不会逐个方块判断，
 * 也不会去加载新区块。</p>
 */
public final class ContainerScanner {
	private ContainerScanner() {
	}

	public static List<BlockPos> scan(ServerLevel level) {
		String dimension = level.dimension().identifier().toString();
		Set<BlockPos> found = new LinkedHashSet<>();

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
						if (!(blockEntity instanceof Container)) {
							continue;
						}
						BlockPos pos = blockEntity.getBlockPos();
						if (region.contains(pos)) {
							found.add(pos.immutable());
						}
					}
				}
			}
		}

		return new ArrayList<>(found);
	}
}
