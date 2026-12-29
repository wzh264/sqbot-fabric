package com.sqbot.item;

import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * 背包/容器层面的物品搬运辅助方法。
 */
public final class ItemStacks {
	private ItemStacks() {
	}

	public static boolean is(ItemStack stack, Item item) {
		return !stack.isEmpty() && stack.getItem() == item;
	}

	/**
	 * 这一格算不算玩家要的“目标物品”。
	 *
	 * <p>普通物品按物品 id 匹配。**目标本身就是潜影盒时只认空的潜影盒**：装了东西的盒子
	 * 内容属于别人，玩家要的是能用来装货的空盒，不能把整盒东西一起搬走（1.2.40 起）。</p>
	 */
	public static boolean isTarget(ItemStack stack, Item item) {
		if (stack.isEmpty() || item == null || stack.getItem() != item) {
			return false;
		}
		if (ShulkerBoxes.isShulkerBoxItem(item)) {
			return ShulkerBoxes.isEmpty(stack);
		}
		return true;
	}

	/**
	 * 把 stack 尽量塞进 inv：先合并同类同组件，再占空槽。
	 *
	 * @return 实际放进去的数量；stack 本身不会被修改
	 */
	public static int insert(Container inv, ItemStack stack) {
		if (stack.isEmpty()) {
			return 0;
		}
		int total = stack.getCount();
		int remaining = total;

		for (int i = 0; i < inv.getContainerSize() && remaining > 0; i++) {
			ItemStack slot = inv.getItem(i);
			if (slot.isEmpty() || !ItemStack.isSameItemSameComponents(slot, stack)) {
				continue;
			}
			int max = Math.max(1, Math.min(slot.getMaxStackSize(), stack.getMaxStackSize()));
			int space = max - slot.getCount();
			if (space <= 0) {
				continue;
			}
			int add = Math.min(space, remaining);
			slot.grow(add);
			remaining -= add;
			inv.setItem(i, slot);
		}

		for (int i = 0; i < inv.getContainerSize() && remaining > 0; i++) {
			if (!inv.getItem(i).isEmpty()) {
				continue;
			}
			int add = Math.min(remaining, Math.max(1, stack.getMaxStackSize()));
			inv.setItem(i, stack.copyWithCount(add));
			remaining -= add;
		}

		if (remaining != total) {
			inv.setChanged();
		}
		return total - remaining;
	}

	/**
	 * 容器内（含箱子里的潜影盒内部）目标物品总数。
	 */
	public static int countWithShulkers(Container container, Item item) {
		int total = 0;
		boolean targetIsShulker = ShulkerBoxes.isShulkerBoxItem(item);
		for (int i = 0; i < container.getContainerSize(); i++) {
			ItemStack stack = container.getItem(i);
			if (stack.isEmpty()) {
				continue;
			}
			if (targetIsShulker) {
				// 要潜影盒只数**直接放着的空盒**：装了东西的同类盒子不算，盒子里面套的盒子也不算
				if (isTarget(stack, item)) {
					total += stack.getCount();
				}
				continue;
			}
			if (stack.getItem() == item) {
				total += stack.getCount();
			} else if (ShulkerBoxes.isShulkerBox(stack)) {
				// 潜影盒可堆叠时，一格里的 N 个盒共用同一份内容，实际是 N 份
				total += ShulkerBoxes.countItem(stack, item) * stack.getCount();
			}
		}
		return total;
	}

	public static int countPlain(Container container, Item item) {
		int total = 0;
		for (int i = 0; i < container.getContainerSize(); i++) {
			ItemStack stack = container.getItem(i);
			if (is(stack, item)) {
				total += stack.getCount();
			}
		}
		return total;
	}

	/**
	 * 玩家请求数量占用的槽位数。可堆叠按向上取整，不可堆叠一件一格。
	 */
	public static int occupiedSlots(int amount, Item item) {
		if (amount <= 0) {
			return 0;
		}
		int maxStack = Math.max(1, item.getDefaultMaxStackSize());
		if (maxStack <= 1) {
			return amount;
		}
		return (amount + maxStack - 1) / maxStack;
	}
}
