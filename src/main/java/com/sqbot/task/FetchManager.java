package com.sqbot.task;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.sqbot.SqBotMod;
import com.sqbot.bot.Bot;
import com.sqbot.bot.BotRegistry;
import com.sqbot.bot.FakePlayers;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;

/**
 * 任务队列与单任务调度。同一时间只有 sqbot 在执行一个任务，其余任务排队。
 */
public final class FetchManager {
	private static final Deque<FetchTask> QUEUE = new ArrayDeque<>();
	private static final Map<UUID, FetchTask> BY_PLAYER = new HashMap<>();
	private static FetchTask active;

	private FetchManager() {
	}

	public static boolean submit(MinecraftServer server, ServerPlayer player, Item item, String label, int amount) {
		return submit(server, player, List.of(new FetchRequest(item, label, amount)));
	}

	/** 提交一条任务，里面可以按顺序包含多种物品（同一条指令里的物品一起执行、共用一个出货假人）。 */
	public static boolean submit(MinecraftServer server, ServerPlayer player, List<FetchRequest> requests) {
		UUID id = player.getUUID();
		if (BY_PLAYER.containsKey(id)) {
			return false;
		}
		ServerLevel level = player.level();
		FetchTask task = new FetchTask(server, player, level, requests);
		BY_PLAYER.put(id, task);
		QUEUE.add(task);
		return true;
	}

	public static boolean hasTask(UUID playerId) {
		return BY_PLAYER.containsKey(playerId);
	}

	/**
	 * 仅供管理员调试：用控制台身份跑一个任务。
	 */
	public static void submitConsole(MinecraftServer server, ServerLevel level, Item item, String label, int amount) {
		submitConsole(server, level, List.of(new FetchRequest(item, label, amount)));
	}

	public static void submitConsole(MinecraftServer server, ServerLevel level, List<FetchRequest> requests) {
		StringBuilder key = new StringBuilder("sqbot-console:");
		for (FetchRequest request : requests) {
			key.append(request.item()).append('x').append(request.amount()).append(';');
		}
		UUID id = UUID.nameUUIDFromBytes(key.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
		FetchTask task = new FetchTask(server, id, "CONSOLE", level, requests);
		BY_PLAYER.put(id, task);
		QUEUE.add(task);
	}

	public static boolean stopSelf(UUID playerId) {
		FetchTask task = BY_PLAYER.get(playerId);
		if (task == null) {
			return false;
		}
		task.cancel("任务已被你终止");
		return true;
	}

	public static boolean stopPlayer(UUID playerId) {
		return stopSelf(playerId);
	}

	public static int stopAll() {
		int count = 0;
		for (FetchTask task : new ArrayList<>(BY_PLAYER.values())) {
			task.cancel("任务已被管理员终止");
			count++;
		}
		QUEUE.clear();
		BY_PLAYER.clear();
		return count;
	}

	public static boolean stopByRequesterName(MinecraftServer server, String name) {
		ServerPlayer player = server.getPlayerList().getPlayerByName(name);
		if (player == null) {
			return false;
		}
		return stopSelf(player.getUUID());
	}

	public static void tick(MinecraftServer server) {
		// 重启后驻留/恢复出来的假人已经在线：先自动认领（sqbot 常驻拾取假人、模组自己的出货假人），
		// 不需要管理员再 /sq spawn 或重新指定位置。
		BotRegistry.adoptExisting(server);
		FakePlayers.adoptOwned(server);
		BotRegistry.tick(server);

		for (Bot bot : new ArrayList<>(BotRegistry.all())) {
			bot.tick();
		}

		if (active == null && !QUEUE.isEmpty()) {
			active = QUEUE.poll();
			if (active != null) {
				active.start();
			}
		}

		if (active == null) {
			return;
		}

		active.tick();

		if (active.isDone()) {
			BY_PLAYER.remove(active.requesterId());
			active = null;
			if (QUEUE.isEmpty()) {
				// 所有玩家排队的任务都处理完了，才让 sqbot 走回它被召唤时的初始位置；
				// 有新任务时 start()/TRAVEL 会重新设置移动目标，自动打断回程。
				BotRegistry.sendSqbotHome();
			}
		}
	}

	public static void clearAll() {
		for (FetchTask task : new ArrayList<>(BY_PLAYER.values())) {
			task.cancel(null);
		}
		QUEUE.clear();
		BY_PLAYER.clear();
		active = null;
		BotRegistry.discardAll();
		FakePlayers.clearOwned();
		SqBotMod.LOGGER.info("[sq] 已清空所有任务和假人");
	}
}
