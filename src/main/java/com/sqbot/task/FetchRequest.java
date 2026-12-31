package com.sqbot.task;

import net.minecraft.world.item.Item;

/**
 * 一次拾取任务里的一种物品需求。
 *
 * <p>{@code label} 是显示给玩家看的中文名（由指令层解析好传进来）。
 * {@code item} 为 {@code null} 表示玩家写的物品名无法识别（打错/不存在），
 * 这种请求不会扫描仓库，直接按缺货处理并在聊天里标红，其他请求照常执行。</p>
 */
public record FetchRequest(Item item, String label, int amount) {
}
