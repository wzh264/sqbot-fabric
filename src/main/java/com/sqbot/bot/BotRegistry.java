package com.sqbot.bot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.sqbot.SqBotMod;
import com.sqbot.util.Json;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * 常驻拾取假人表。所有假人都是 Carpet 假人，召唤走 {@code /player <名字> spawn}，
 * 因为 Carpet 延迟一个 tick 才登录，召唤请求先挂起，由 {@link #tick(MinecraftServer)} 轮询确认。
 *
 * <p>初始召唤点写入 config/sqbot/sq_homes.json；服务器重启后如果驻留的假人已经在线，
 * 会在 tick 里自动登记接管为常驻拾取假人，不需要管理员再 {@code /sq spawn}。</p>
 */
public final class BotRegistry {
	public static final String SQBOT = "sqbot";

	private static final Map<String, Bot> BOTS = new LinkedHashMap<>();
	private static final List<Pending> PENDING = new ArrayList<>();
	/** 每只常驻假人被召唤时的初始位置（维度 + 坐标），只记在内存里。 */
	private static final Map<String, Home> HOMES = new HashMap<>();

	private record Home(ResourceKey<Level> dimension, Vec3 pos) {
	}

	private BotRegistry() {
	}

	private static String key(String name) {
		return name == null ? null : name.toLowerCase(Locale.ROOT);
	}

	public static Bot get(String name) {
		String key = key(name);
		if (key == null) {
			return null;
		}
		Bot bot = BOTS.get(key);
		if (bot == null) {
			return null;
		}
		if (!bot.isAlive()) {
			BOTS.remove(key);
			return null;
		}
		return bot;
	}

	public static boolean exists(String name) {
		return get(name) != null;
	}

	public static Collection<Bot> all() {
		return new ArrayList<>(BOTS.values());
	}

	public static Bot sqbot() {
		return get(SQBOT);
	}

	/**
	 * 用 Carpet 指令召唤一个常驻拾取假人；同名已在线的会先下线再重召。
	 * 结果在 {@link #tick(MinecraftServer)} 里确认，成功后会自动登记。
	 */
	public static boolean request(String name, ServerLevel level, Vec3 pos, ServerPlayer requester) {
		return request(name, level, pos, requester, true);
	}

	/**
	 * 任务流程触发的召唤：成功/失败只写日志，不向玩家刷“假人已上线”之类的过程提示。
	 * （玩家只看到任务提交提示和最终汇总；任务自己的超时/失败会用红色提示。）
	 */
	public static boolean requestQuiet(String name, ServerLevel level, Vec3 pos, ServerPlayer requester) {
		return request(name, level, pos, requester, false);
	}

	private static boolean request(String name, ServerLevel level, Vec3 pos, ServerPlayer requester, boolean notifyChat) {
		MinecraftServer server = SqBotMod.server();
		if (name == null || name.isBlank()) {
			return false;
		}
		if (!FakePlayers.available(server)) {
			return false;
		}
		ServerPlayer existing = FakePlayers.find(server, name);
		if (existing != null) {
			FakePlayers.logout(server, existing);
			BOTS.remove(key(name));
		}
		String lower = key(name);
		PENDING.removeIf(pending -> key(pending.name).equals(lower));
		PENDING.add(new Pending(name, requester == null ? null : requester.getUUID(), 60, notifyChat));
		HOMES.put(lower, new Home(level.dimension(), pos));
		saveHomes();
		FakePlayers.request(server, level, name, pos);
		return true;
	}

	private static java.nio.file.Path homeFile() {
		return Json.configFile("sq_homes.json");
	}

	/** 服务器启动时读入常驻假人的初始召唤点（重启后回初始点仍有效）。 */
	public static void loadHomes() {
		HOMES.clear();
		JsonObject root = Json.read(homeFile());
		JsonElement homes = root.get("homes");
		if (homes == null || !homes.isJsonObject()) {
			return;
		}
		for (Map.Entry<String, JsonElement> entry : homes.getAsJsonObject().entrySet()) {
			try {
				JsonObject obj = entry.getValue().getAsJsonObject();
				Identifier id = Identifier.parse(obj.get("dimension").getAsString());
				ResourceKey<Level> dimension = ResourceKey.create(Registries.DIMENSION, id);
				Vec3 pos = new Vec3(obj.get("x").getAsDouble(), obj.get("y").getAsDouble(),
						obj.get("z").getAsDouble());
				HOMES.put(entry.getKey().toLowerCase(Locale.ROOT), new Home(dimension, pos));
			} catch (Exception e) {
				SqBotMod.LOGGER.warn("[sq] 跳过一个无效的常驻假人初始点 {}: {}", entry.getKey(), e.toString());
			}
		}
	}

	private static void saveHomes() {
		JsonObject root = new JsonObject();
		JsonObject homes = new JsonObject();
		for (Map.Entry<String, Home> entry : HOMES.entrySet()) {
			JsonObject obj = new JsonObject();
			obj.addProperty("dimension", entry.getValue().dimension().identifier().toString());
			obj.addProperty("x", entry.getValue().pos().x);
			obj.addProperty("y", entry.getValue().pos().y);
			obj.addProperty("z", entry.getValue().pos().z);
			homes.add(entry.getKey(), obj);
		}
		root.add("homes", homes);
		Json.write(homeFile(), root);
	}

	/**
	 * 每 tick 调用：服务器重启后，驻留/恢复出来的常驻假人（名字是 sqbot，或 sq_homes.json 里记过的名字）
	 * 已经在线的，自动登记成常驻拾取假人；sqbot 没有记录时把当前位置记为初始召唤点。
	 */
	public static void adoptExisting(MinecraftServer server) {
		if (server == null) {
			return;
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (!FakePlayers.isFakePlayer(player)) {
				continue;
			}
			String lower = key(player.getScoreboardName());
			if (lower == null || lower.isEmpty() || isPending(lower)) {
				continue;
			}
			Bot current = get(player.getScoreboardName());
			if (current != null && current.player() == player) {
				continue;
			}
			boolean designated = SQBOT.equals(lower) || HOMES.containsKey(lower);
			if (!designated) {
				continue;
			}
			register(Bot.of(player));
			if (!HOMES.containsKey(lower)) {
				HOMES.put(lower, new Home(player.level().dimension(), player.position()));
				saveHomes();
			}
			SqBotMod.LOGGER.info("[sq] 重启后识别到已在线的常驻拾取假人【{}】（维度 {}），自动接管，无需重新 /sq spawn",
					player.getScoreboardName(), player.level().dimension().identifier());
		}
	}

	/**
	 * 所有玩家排队的拾取任务都处理完后调用：让常驻拾取假人 sqbot 走回它被召唤时的初始位置。
	 * 维度不同、初始点附近站不了、或寻路走不到时只记日志，不会瞬移。
	 */
	public static boolean sendSqbotHome() {
		Bot bot = get(SQBOT);
		if (bot == null) {
			return false;
		}
		Home home = HOMES.get(key(SQBOT));
		if (home == null) {
			return false;
		}
		ServerLevel level = bot.level();
		if (!level.dimension().equals(home.dimension())) {
			SqBotMod.LOGGER.warn("[sq] sqbot 当前维度 {} 与初始召唤点维度 {} 不同，不回初始点",
					level.dimension().identifier(), home.dimension().identifier());
			return false;
		}
		BlockPos anchor = BlockPos.containing(home.pos());
		BlockPos stand = WalkPath.standCellAt(level, anchor, 16, 8);
		if (stand == null) {
			SqBotMod.LOGGER.warn("[sq] sqbot 初始召唤点 ({}, {}, {}) 附近没有可站立的位置，无法走回",
					String.format("%.1f", home.pos().x), String.format("%.1f", home.pos().y),
					String.format("%.1f", home.pos().z));
			return false;
		}
		bot.stopMoving();
		bot.setMoveTarget(stand);
		SqBotMod.LOGGER.info("[sq] 所有拾取任务已结束，sqbot 返回初始召唤点 ({}, {}, {})，站位 {}", 
				String.format("%.1f", home.pos().x), String.format("%.1f", home.pos().y),
				String.format("%.1f", home.pos().z), stand.toShortString());
		return true;
	}

	public static boolean isPending(String name) {
		String lower = key(name);
		for (Pending pending : PENDING) {
			if (key(pending.name).equals(lower)) {
				return true;
			}
		}
		return false;
	}

	/** 让某个还在等待上线的召唤请求不再向玩家发“已上线/召唤失败”聊天提示（任务流程用）。 */
	public static void quietPending(String name) {
		String lower = key(name);
		for (Pending pending : PENDING) {
			if (key(pending.name).equals(lower)) {
				pending.notifyChat = false;
			}
		}
	}

	/**
	 * 每 tick 处理召唤请求，并清理已下线的假人。
	 */
	public static void tick(MinecraftServer server) {
		BOTS.values().removeIf(bot -> !bot.isAlive());
		if (PENDING.isEmpty() || server == null) {
			return;
		}
		Iterator<Pending> iterator = PENDING.iterator();
		while (iterator.hasNext()) {
			Pending pending = iterator.next();
			ServerPlayer player = FakePlayers.find(server, pending.name);
			if (player != null) {
				register(Bot.of(player));
				iterator.remove();
				notify(pending.requester, "常驻拾取假人【" + player.getScoreboardName() + "】已上线", pending.notifyChat);
			} else if (--pending.ticks <= 0) {
				iterator.remove();
				notify(pending.requester, "召唤常驻拾取假人【" + pending.name + "】失败，服务端可能没装 Carpet 或名字不合法",
						pending.notifyChat);
			}
		}
	}

	public static void register(Bot bot) {
		if (bot != null) {
			BOTS.put(key(bot.name()), bot);
		}
	}

	public static boolean despawn(String name) {
		MinecraftServer server = SqBotMod.server();
		String lower = key(name);
		PENDING.removeIf(pending -> key(pending.name).equals(lower));
		BOTS.remove(lower);
		HOMES.remove(lower);
		saveHomes();
		ServerPlayer player = FakePlayers.find(server, name);
		if (player == null) {
			return false;
		}
		FakePlayers.logout(server, player);
		return true;
	}

	public static boolean despawnSqbot() {
		return despawn(SQBOT);
	}

	public static void discardAll() {
		BOTS.clear();
		PENDING.clear();
		HOMES.clear();
	}

	private static void notify(UUID requester, String text, boolean notifyChat) {
		SqBotMod.LOGGER.info(text);
		MinecraftServer server = SqBotMod.server();
		if (!notifyChat || requester == null || server == null) {
			return;
		}
		ServerPlayer player = server.getPlayerList().getPlayer(requester);
		if (player != null) {
			player.sendSystemMessage(Component.literal(text));
		}
	}

	private static final class Pending {
		private final String name;
		private final UUID requester;
		private boolean notifyChat;
		private int ticks;

		private Pending(String name, UUID requester, int ticks, boolean notifyChat) {
			this.name = name;
			this.requester = requester;
			this.ticks = ticks;
			this.notifyChat = notifyChat;
		}
	}
}
