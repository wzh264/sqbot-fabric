package com.sqbot.bot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.sqbot.SqBotMod;

import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * 常驻拾取假人表。所有假人都是 Carpet 假人，召唤走 {@code /player <名字> spawn}，
 * 因为 Carpet 延迟一个 tick 才登录，召唤请求先挂起，由 {@link #tick(MinecraftServer)} 轮询确认。
 *
 * <p>只记名字，不写配置文件；重启后由任务在需要时按需召唤，或用 {@code /sq spawn} 手动召唤。</p>
 */
public final class BotRegistry {
	public static final String SQBOT = "sqbot";

	private static final Map<String, Bot> BOTS = new LinkedHashMap<>();
	private static final List<Pending> PENDING = new ArrayList<>();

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
		PENDING.add(new Pending(name, requester == null ? null : requester.getUUID(), 60));
		FakePlayers.request(server, level, name, pos);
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
				notify(pending.requester, "常驻拾取假人【" + player.getScoreboardName() + "】已上线");
			} else if (--pending.ticks <= 0) {
				iterator.remove();
				notify(pending.requester, "召唤常驻拾取假人【" + pending.name + "】失败，服务端可能没装 Carpet 或名字不合法");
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
	}

	private static void notify(UUID requester, String text) {
		SqBotMod.LOGGER.info(text);
		MinecraftServer server = SqBotMod.server();
		if (requester == null || server == null) {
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
		private int ticks;

		private Pending(String name, UUID requester, int ticks) {
			this.name = name;
			this.requester = requester;
			this.ticks = ticks;
		}
	}
}
