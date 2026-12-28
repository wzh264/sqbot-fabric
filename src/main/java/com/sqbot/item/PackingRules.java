package com.sqbot.item;

import net.minecraft.world.item.Item;

/**
 * 是否启用潜影盒装箱的判定。
 *
 * <p>判定只看玩家指令里请求的总数量，不随任务进行中的剩余数量变化：
 * 可堆叠物品按“占用 10 个槽位”作为阈值，不可堆叠物品按“10 个”作为阈值。</p>
 */
public final class PackingRules {
	public static final int SLOT_THRESHOLD = 10;

	private PackingRules() {
	}

	public static int occupiedSlots(int amount, Item item) {
		return ItemStacks.occupiedSlots(amount, item);
	}

	/**
	 * 玩家请求 requestedAmount 个 item 时，是否需要装盒。
	 */
	public static boolean shouldPack(int requestedAmount, Item item) {
		return occupiedSlots(requestedAmount, item) >= SLOT_THRESHOLD;
	}

	public static int boxCapacity(Item item) {
		return ShulkerBoxes.capacity(item);
	}
}
