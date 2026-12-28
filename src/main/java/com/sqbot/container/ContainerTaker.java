package com.sqbot.container;

import java.util.List;

import com.sqbot.item.ItemStacks;
import com.sqbot.item.ShulkerBoxes;
import com.sqbot.region.RegionStore;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * 真正从箱子里取物品：每次都重新读取方块实体，不依赖任何事先缓存。
 *
 * <p>取货规则：
 * <ol>
 *   <li>装盒模式且还差的数量够一盒 → 优先整盒搬走纯目标且装满的潜影盒；</li>
 *   <li>潜影盒里混装其他物品时，只取出目标物品，盒子留在原处；</li>
 *   <li>普通槽位里的目标物品按剩余数量取。</li>
 * </ol>
 */
public final class ContainerTaker {
	private ContainerTaker() {
	}

	public static final class Result {
		public int taken;
		public int boxes;
		public int containersTouched;
		public boolean stillHasTarget;
	}

	public static Result take(ServerLevel level, BlockPos pos, Item item, int want, Container dest, boolean packMode) {
		Result result = new Result();
		if (want <= 0) {
			return result;
		}

		String dimension = level.dimension().identifier().toString();
		if (!RegionStore.containsAny(pos, dimension)) {
			return result;
		}
		if (!level.isLoaded(pos)) {
			return result;
		}
		BlockEntity blockEntity = level.getBlockEntity(pos);
		if (!(blockEntity instanceof Container container)) {
			return result;
		}

		if (!ContainerScanner.isAllowed(blockEntity)) {
			return result;
		}

		result.containersTouched = 1;
		int capacity = ShulkerBoxes.capacity(item);
		int remaining = want;

		// 0) 装盒模式下先把箱子里的空潜影盒搬进 sqbot 背包，后面用来装箱
		if (packMode) {
			int needBoxes = (int) Math.ceil(remaining / (double) capacity);
			for (int slot = 0; slot < container.getContainerSize() && needBoxes > 0; slot++) {
				ItemStack stack = container.getItem(slot);
				if (stack.isEmpty() || !ShulkerBoxes.isShulkerBox(stack) || !ShulkerBoxes.isEmpty(stack)) {
					continue;
				}
				int moved = ItemStacks.insert(dest, stack.copy());
				if (moved <= 0) {
					break;
				}
				container.setItem(slot, ItemStack.EMPTY);
				needBoxes--;
				result.boxes++;
			}
		}

		// 1) 整盒优先
		if (packMode && remaining >= capacity) {
			for (int slot = 0; slot < container.getContainerSize() && remaining >= capacity; slot++) {
				ItemStack stack = container.getItem(slot);
				if (stack.isEmpty() || !ShulkerBoxes.isShulkerBox(stack)) {
					continue;
				}
				if (!ShulkerBoxes.isPureFull(stack, item)) {
					continue;
				}
				int moved = ItemStacks.insert(dest, stack.copy());
				if (moved <= 0) {
					break;
				}
				container.setItem(slot, ItemStack.EMPTY);
				result.taken += capacity;
				result.boxes++;
				remaining -= capacity;
			}
		}

		// 2) 混装盒只取目标物品；3) 普通槽位散件
		for (int slot = 0; slot < container.getContainerSize() && remaining > 0; slot++) {
			ItemStack stack = container.getItem(slot);
			if (stack.isEmpty()) {
				continue;
			}

			if (stack.getItem() == item) {
				int take = Math.min(stack.getCount(), remaining);
				int moved = ItemStacks.insert(dest, stack.copyWithCount(take));
				if (moved <= 0) {
					break;
				}
				stack.shrink(moved);
				container.setItem(slot, stack.isEmpty() ? ItemStack.EMPTY : stack);
				result.taken += moved;
				remaining -= moved;
				continue;
			}

			if (!ShulkerBoxes.isShulkerBox(stack)) {
				continue;
			}

			List<ItemStack> extracted = ShulkerBoxes.extractStacks(stack, item, remaining);
			if (extracted.isEmpty()) {
				continue;
			}
			int movedTotal = 0;
			for (ItemStack one : extracted) {
				int moved = ItemStacks.insert(dest, one);
				movedTotal += moved;
				if (moved < one.getCount()) {
					// 背包塞不下的部分放回盒里，避免物品凭空消失
					ShulkerBoxes.insertItem(stack, item, one.getCount() - moved);
					container.setItem(slot, stack);
					break;
				}
			}
			container.setItem(slot, stack);
			result.taken += movedTotal;
			remaining -= movedTotal;
		}

		container.setChanged();
		result.stillHasTarget = ItemStacks.countWithShulkers(container, item) > 0;
		return result;
	}
}
