package com.sqbot.item;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.Container;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;

/**
 * 潜影盒物品（不是方块实体）内部库存的读写。
 *
 * <p>箱子里的潜影盒是一个 ItemStack，内部 27 个槽位存放在
 * {@code DataComponents.CONTAINER} 里。这里统一做读取、统计、取出、放入。</p>
 */
public final class ShulkerBoxes {
	public static final int SLOTS = 27;

	private ShulkerBoxes() {
	}

	public static boolean isShulkerBox(ItemStack stack) {
		if (stack.isEmpty()) {
			return false;
		}
		return stack.getItem() instanceof BlockItem blockItem && blockItem.getBlock() instanceof ShulkerBoxBlock;
	}

	/** 这个物品本身是不是潜影盒（任意颜色）。 */
	public static boolean isShulkerBoxItem(Item item) {
		return item instanceof BlockItem blockItem && blockItem.getBlock() instanceof ShulkerBoxBlock;
	}

	/**
	 * 一堆潜影盒里有几个盒子。
	 *
	 * <p>服务器上常装「潜影盒可堆叠」的插件/数据包，一个槽位里可能是 16 个甚至 64 个空盒。
	 * 这时 {@code stack.getCount()} 才是盒子个数，只数槽位会严重低估。</p>
	 */
	public static int boxCount(ItemStack stack) {
		return isShulkerBox(stack) ? stack.getCount() : 0;
	}

	public static List<ItemStack> contents(ItemStack box) {
		List<ItemStack> out = new ArrayList<>();
		ItemContainerContents contents = box.get(DataComponents.CONTAINER);
		if (contents == null) {
			return out;
		}
		contents.itemCopies().forEach(stack -> {
			if (!stack.isEmpty()) {
				out.add(stack);
			}
		});
		return out;
	}

	public static void setContents(ItemStack box, List<ItemStack> items) {
		List<ItemStack> cleaned = new ArrayList<>();
		for (ItemStack stack : items) {
			if (!stack.isEmpty()) {
				cleaned.add(stack);
			}
		}
		if (cleaned.isEmpty()) {
			box.remove(DataComponents.CONTAINER);
		} else {
			box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(cleaned));
		}
	}

	public static boolean isEmpty(ItemStack box) {
		return contents(box).isEmpty();
	}

	/**
	 * 单盒可容纳的目标物品数量：27 格 × 该物品的堆叠上限。
	 */
	public static int capacity(Item item) {
		return SLOTS * Math.max(1, item.getDefaultMaxStackSize());
	}

	/** 容器里有没有空潜影盒（堆叠时也算有）。 */
	public static boolean hasEmptyBox(Container inv) {
		for (int slot = 0; slot < inv.getContainerSize(); slot++) {
			ItemStack stack = inv.getItem(slot);
			if (isShulkerBox(stack) && isEmpty(stack)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 从容器里拆出 1 个空潜影盒（盒子堆叠时只拆走 1 个，剩下的留在原槽位）。
	 *
	 * @return 拆出来的空盒；容器里没有空盒时返回 {@link ItemStack#EMPTY}
	 */
	public static ItemStack takeOneEmptyBox(Container inv) {
		return takeEmptyBoxes(inv, 1);
	}

	/**
	 * 从容器里拆出最多 {@code want} 个空潜影盒（盒子堆叠时按个数拆，不会整堆搬走）。
	 *
	 * @return 拆出来的那堆空盒；容器里没有空盒时返回 {@link ItemStack#EMPTY}
	 */
	public static ItemStack takeEmptyBoxes(Container inv, int want) {
		if (want <= 0) {
			return ItemStack.EMPTY;
		}
		for (int slot = 0; slot < inv.getContainerSize(); slot++) {
			ItemStack stack = inv.getItem(slot);
			if (!isShulkerBox(stack) || !isEmpty(stack)) {
				continue;
			}
			int take = Math.min(stack.getCount(), want);
			ItemStack out = stack.copyWithCount(take);
			stack.shrink(take);
			inv.setItem(slot, stack.isEmpty() ? ItemStack.EMPTY : stack);
			inv.setChanged();
			return out;
		}
		return ItemStack.EMPTY;
	}

	public static int countItem(ItemStack box, Item item) {
		int total = 0;
		for (ItemStack inside : contents(box)) {
			if (inside.getItem() == item) {
				total += inside.getCount();
			}
		}
		return total;
	}

	/**
	 * 是否“只装了目标物品且装满”，这种盒子可以整盒搬走。
	 */
	public static boolean isPureFull(ItemStack box, Item item) {
		List<ItemStack> inside = contents(box);
		if (inside.isEmpty()) {
			return false;
		}
		int count = 0;
		for (ItemStack stack : inside) {
			if (stack.getItem() != item) {
				return false;
			}
			count += stack.getCount();
		}
		return count >= capacity(item);
	}

	/**
	 * 从潜影盒里取出指定物品，返回取出的物品栈（保留原有数据组件）。盒子本身保留。
	 */
	public static List<ItemStack> extractStacks(ItemStack box, Item item, int want) {
		List<ItemStack> out = new ArrayList<>();
		if (want <= 0) {
			return out;
		}
		List<ItemStack> inside = contents(box);
		int remaining = want;
		boolean changed = false;

		for (int i = 0; i < inside.size() && remaining > 0; i++) {
			ItemStack stack = inside.get(i);
			if (stack.getItem() != item) {
				continue;
			}
			int take = Math.min(stack.getCount(), remaining);
			out.add(stack.copyWithCount(take));
			stack.shrink(take);
			remaining -= take;
			changed = true;
			if (stack.isEmpty()) {
				inside.remove(i);
				i--;
			}
		}

		if (changed) {
			setContents(box, inside);
		}
		return out;
	}

	/**
	 * 从潜影盒里取出指定物品，返回实际取出数量。盒子本身保留。
	 */
	public static int takeItem(ItemStack box, Item item, int want) {
		int total = 0;
		for (ItemStack taken : extractStacks(box, item, want)) {
			total += taken.getCount();
		}
		return total;
	}

	/**
	 * 把目标物品放进潜影盒（先合并同类，再占空槽），返回实际放入数量。
	 */
	public static int insertItem(ItemStack box, Item item, int amount) {
		if (amount <= 0) {
			return 0;
		}
		if (box.getCount() > 1) {
			// 潜影盒可堆叠时一堆盒子共用同一份内容组件，往整堆里装等于把 N 个盒都塞满（物品凭空变多）。
			// 必须先 splitBox 拆出 1 个再装。
			return 0;
		}
		List<ItemStack> inside = contents(box);
		int remaining = amount;
		int moved = 0;
		int maxStack = Math.max(1, item.getDefaultMaxStackSize());

		for (ItemStack stack : inside) {
			if (remaining <= 0) {
				break;
			}
			if (stack.getItem() != item) {
				continue;
			}
			int space = maxStack - stack.getCount();
			if (space <= 0) {
				continue;
			}
			int add = Math.min(space, remaining);
			stack.grow(add);
			remaining -= add;
			moved += add;
		}

		while (remaining > 0 && inside.size() < SLOTS) {
			int add = Math.min(maxStack, remaining);
			inside.add(new ItemStack(item, add));
			remaining -= add;
			moved += add;
		}

		if (moved > 0) {
			setContents(box, inside);
		}
		return moved;
	}
}
