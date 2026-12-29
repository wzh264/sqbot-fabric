package com.sqbot.container;

import java.util.List;

import com.sqbot.item.ItemStacks;
import com.sqbot.item.ShulkerBoxes;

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
 *
 * <p>{@link #takeStep} 一次只处理有限个槽位，由调用方每 tick 推进一点，
 * 这样开箱取货在游戏里是看得见的逐格过程，而不是一瞬间搬空。
 */
public final class ContainerTaker {
	private ContainerTaker() {
	}

	public static final class Result {
		public int taken;
		public int boxes;
		public int containersTouched;
		public boolean stillHasTarget;
		/** 下一 tick 从哪个槽位继续。 */
		public int nextSlot;
		/** true 表示背包塞不下、这一格没搬完（需要先倒货，而不是"这格没东西"）。 */
		public boolean blocked;
		/** true 表示这个容器已经处理完（取够了或槽位扫完）。 */
		public boolean finished = true;
	}

	/**
	 * 一次性取够（内部按槽位循环推进），保留给不需要节奏控制的调用方。
	 */
	public static Result take(ServerLevel level, BlockPos pos, Item item, int want, Container dest, boolean packMode) {
		Result total = new Result();
		int slot = 0;
		for (int guard = 0; guard < 200; guard++) {
			Result step = takeStep(level, pos, item, want - total.taken, dest, packMode, slot, 64);
			total.taken += step.taken;
			total.boxes += step.boxes;
			total.containersTouched = Math.max(total.containersTouched, step.containersTouched);
			total.stillHasTarget = step.stillHasTarget;
			total.nextSlot = step.nextSlot;
			total.finished = step.finished;
			if (step.finished || step.nextSlot <= slot) {
				break;
			}
			slot = step.nextSlot;
		}
		return total;
	}

	/**
	 * 从 {@code fromSlot} 开始，最多检查 {@code maxSlots} 个槽位，把目标物品往 {@code dest} 里搬。
	 *
	 * @return {@code nextSlot} 是下一 tick 的起点，{@code finished} 表示这个容器已经不用再看了
	 */
	public static Result takeStep(ServerLevel level, BlockPos pos, Item item, int want, Container dest,
			boolean packMode, int fromSlot, int maxSlots) {
		Result result = new Result();
		result.nextSlot = Math.max(0, fromSlot);
		if (want <= 0) {
			return result;
		}

		if (!ContainerScanner.reachable(level, pos) || !level.isLoaded(pos)) {
			return result;
		}
		BlockEntity blockEntity = level.getBlockEntity(pos);
		if (!(blockEntity instanceof Container container) || !ContainerScanner.isAllowed(blockEntity)) {
			return result;
		}

		result.containersTouched = 1;
		int capacity = ShulkerBoxes.capacity(item);
		int remaining = want;
		int needBoxes = (int) Math.ceil(remaining / (double) capacity);
		int size = container.getContainerSize();
		int slot = Math.max(0, fromSlot);
		int budget = Math.max(1, maxSlots);
		boolean blocked = false;

		// 0) 装盒模式：进入这个箱子时先把空潜影盒补足（不受"一 tick 一格"的预算限制），
		//    否则目标物品在盒子前面就被取完，永远走不到搬盒那一步，结果一个盒都装不成
		if (packMode && needBoxes > 0) {
			int shortage = needBoxes - countEmptyBoxes(dest);
			for (int i = 0; i < size && shortage > 0; i++) {
				ItemStack stack = container.getItem(i);
				if (!ShulkerBoxes.isShulkerBox(stack) || !ShulkerBoxes.isEmpty(stack)) {
					continue;
				}
				// 服务器可能开了潜影盒堆叠，一格里有 N 个空盒：只拿够用的几个，不整堆搬
				int use = Math.min(stack.getCount(), shortage);
				int moved = ItemStacks.insert(dest, stack.copyWithCount(use));
				stack.shrink(moved);
				container.setItem(i, stack.isEmpty() ? ItemStack.EMPTY : stack);
				result.boxes += moved;
				shortage -= moved;
				if (moved <= 0) {
					break;
				}
			}
		}

		while (slot < size && budget > 0 && remaining > 0 && !blocked) {
			budget--;
			ItemStack stack = container.getItem(slot);

			if (stack.isEmpty()) {
				slot++;
				continue;
			}

			// 1) 纯目标且装满的潜影盒：还差的数量够一盒就整盒搬走
			//    （盒子可堆叠时一格可能是 N 个同样装满的盒，按 N 个算）
			int boxStack = ShulkerBoxes.boxCount(stack);
			if (packMode && boxStack > 0 && remaining >= capacity * boxStack
					&& ShulkerBoxes.isPureFull(stack, item)) {
				int moved = ItemStacks.insert(dest, stack.copy());
				stack.shrink(moved);
				container.setItem(slot, stack.isEmpty() ? ItemStack.EMPTY : stack);
				result.taken += capacity * moved;
				result.boxes += moved;
				remaining -= capacity * moved;
				if (!stack.isEmpty()) {
					// 背包只塞得下其中几个盒：剩下的留在原处，下个 tick 接着搬
					blocked = true;
					break;
				}
				slot++;
				continue;
			}

			// 2) 直接放着的目标物品（目标本身是潜影盒时只认空盒，见 ItemStacks.isTarget）
			if (ItemStacks.isTarget(stack, item)) {
				int take = Math.min(stack.getCount(), remaining);
				int moved = ItemStacks.insert(dest, stack.copyWithCount(take));
				if (moved <= 0) {
					blocked = true;
					break;
				}
				stack.shrink(moved);
				container.setItem(slot, stack.isEmpty() ? ItemStack.EMPTY : stack);
				result.taken += moved;
				remaining -= moved;
				if (!stack.isEmpty()) {
					// 这一格还没搬空（背包塞不下了），下一 tick 接着搬同一格
					blocked = true;
					break;
				}
				slot++;
				continue;
			}

			// 要的就是潜影盒时：装有东西的盒子一律不动，也不去掏别的潜影盒里面套着的盒子
			if (ShulkerBoxes.isShulkerBoxItem(item)) {
				slot++;
				continue;
			}

			// 3) 混装潜影盒：只把目标物品掏出来，盒子留在原处
			if (!ShulkerBoxes.isShulkerBox(stack)) {
				slot++;
				continue;
			}

			int boxesInStack = stack.getCount();
			ItemStack work = stack;
			if (boxesInStack > 1) {
				// 潜影盒可堆叠：一整堆共用同一份内容组件，直接掏会连带减少 N 个盒的内容（物品凭空消失）。
				// 先只掏其中 1 个，掏完把「1 个掏过的」和「剩下 N-1 个」分别放回箱子。
				if (!hasFreeSlot(container, slot)) {
					slot++;
					continue;
				}
				work = stack.copyWithCount(1);
			}

			List<ItemStack> extracted = ShulkerBoxes.extractStacks(work, item, remaining);
			if (extracted.isEmpty()) {
				slot++;
				continue;
			}
			int movedTotal = 0;
			boolean partial = false;
			for (ItemStack one : extracted) {
				int moved = ItemStacks.insert(dest, one);
				movedTotal += moved;
				if (moved < one.getCount()) {
					// 背包塞不下的部分放回盒里，避免物品凭空消失
					ShulkerBoxes.insertItem(work, item, one.getCount() - moved);
					partial = true;
					break;
				}
			}
			if (boxesInStack > 1) {
				ItemStack rest = stack.copyWithCount(boxesInStack - 1);
				container.setItem(slot, rest);
				// 掏过的那 1 个内容和剩下的不同，塞到别的空槽位去
				ItemStacks.insert(container, work);
			} else {
				container.setItem(slot, work);
			}
			result.taken += movedTotal;
			remaining -= movedTotal;
			if (partial) {
				blocked = true;
				break;
			}
			if (boxesInStack > 1) {
				// 拆过的盒子被挪到了别的槽位，剩下的那堆还在原槽位：从头再扫一遍，别丢掉后半截
				slot = 0;
				continue;
			}
			slot++;
		}

		container.setChanged();
		result.nextSlot = slot;
		result.blocked = blocked;
		result.finished = remaining <= 0 || slot >= size;
		result.stillHasTarget = ItemStacks.countWithShulkers(container, item) > 0;
		return result;
	}

	/** 背包（含潜影盒内部）里已经有多少个空潜影盒。盒子可堆叠时按个数算，不按槽位算。 */
	private static int countEmptyBoxes(Container dest) {
		int total = 0;
		for (int i = 0; i < dest.getContainerSize(); i++) {
			ItemStack stack = dest.getItem(i);
			if (ShulkerBoxes.isShulkerBox(stack) && ShulkerBoxes.isEmpty(stack)) {
				total += stack.getCount();
			}
		}
		return total;
	}

	/** 容器里除 {@code exceptSlot} 之外还有没有空槽位。 */
	private static boolean hasFreeSlot(Container container, int exceptSlot) {
		for (int i = 0; i < container.getContainerSize(); i++) {
			if (i != exceptSlot && container.getItem(i).isEmpty()) {
				return true;
			}
		}
		return false;
	}
}
