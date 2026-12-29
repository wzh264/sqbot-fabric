package com.sqbot.task;

import net.minecraft.world.item.Item;

/**
 * 一次拾取任务里的一种物品需求。
 *
 * <p>{@code label} 是显示给玩家看的中文名（由指令层解析好传进来）。</p>
 */
public record FetchRequest(Item item, String label, int amount) {
}
