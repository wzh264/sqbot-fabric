package com.sqbot.bot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.sqbot.SqBotMod;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.phys.Vec3;

/**
 * 运行时假人表。只记录名字 -> 假人实例，不写进配置文件，服务器重启后需要重新 /sq spawn。
 */
public final class BotRegistry {
	public static final String SQBOT = "sqbot";
	public static final int SQBOT_SLOTS = 36;
	public static final int CARGO_SLOTS = 36;

	private static final Map<String, Bot> BOTS = new LinkedHashMap<>();

	private BotRegistry() {
	}

	public static Bot get(String name) {
		return name == null ? null : BOTS.get(name);
	}

	/**
	 * 按实体反查假人，供右键打开背包用。
	 */
	public static Bot byEntity(net.minecraft.world.entity.Entity entity) {
		for (Bot bot : BOTS.values()) {
			if (bot.entity() == entity) {
				return bot;
			}
		}
		return null;
	}

	public static boolean exists(String name) {
		return name != null && BOTS.containsKey(name);
	}

	public static Collection<Bot> all() {
		return BOTS.values();
	}

	public static void register(Bot bot) {
		BOTS.put(bot.name(), bot);
	}

	public static Bot remove(String name) {
		if (name == null) {
			return null;
		}
		return BOTS.remove(name);
	}

	public static Bot sqbot() {
		Bot bot = BOTS.get(SQBOT);
		if (bot == null || !bot.isAlive()) {
			return null;
		}
		return bot;
	}

	/**
	 * 世界里是否已经有同名的假人实体（重启后残留、或被别的途径召唤出来的）。
	 */
	public static boolean worldHasMannequin(ServerLevel level, String name) {
		for (Entity entity : level.getAllEntities()) {
			if (!(entity instanceof Mannequin mannequin)) {
				continue;
			}
			if (named(mannequin, name)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 清掉世界里所有同名假人实体，避免重启后残留的旧假人重复存在。
	 */
	public static int clearWorldMannequins(ServerLevel level, String name) {
		List<Entity> doomed = new ArrayList<>();
		for (Entity entity : level.getAllEntities()) {
			if (entity instanceof Mannequin mannequin && named(mannequin, name)) {
				doomed.add(mannequin);
			}
		}
		for (Entity entity : doomed) {
			entity.discard();
		}
		return doomed.size();
	}

	private static boolean named(Mannequin mannequin, String name) {
		if (name == null) {
			return false;
		}
		Component custom = mannequin.getCustomName();
		return custom != null && name.equals(custom.getString());
	}

	public static Bot spawnSqbot(ServerLevel level, Vec3 pos) {
		return spawnNamed(SQBOT, level, pos);
	}

	/**
	 * 召唤/重召一个具名常驻拾取假人（sqbot 或玩家专属的 sqbot2 之类）。
	 */
	public static Bot spawnNamed(String name, ServerLevel level, Vec3 pos) {
		despawn(name);
		clearWorldMannequins(level, name);
		Bot bot = Bot.spawn(name, level, pos, SQBOT_SLOTS);
		if (bot != null) {
			register(bot);
			SqBotMod.LOGGER.info("已召唤常驻拾取假人 {} @ {}", name, pos);
		}
		return bot;
	}

	public static boolean despawn(String name) {
		Bot bot = remove(name);
		if (bot == null) {
			return false;
		}
		bot.discard();
		return true;
	}

	public static boolean despawnSqbot() {
		return despawn(SQBOT);
	}

	public static Bot spawnCargo(String name, ServerLevel level, Vec3 pos) {
		Bot bot = Bot.spawn(name, level, pos, CARGO_SLOTS);
		if (bot != null) {
			register(bot);
			SqBotMod.LOGGER.info("已召唤出货假人 {} @ {}", name, pos);
		}
		return bot;
	}

	public static void discardAll() {
		for (Bot bot : BOTS.values()) {
			bot.discard();
		}
		BOTS.clear();
	}

	/**
	 * 服务器停止或任务全部终止时，只清掉临时出货假人，保留 sqbot。
	 */
	public static void discardCargoBots() {
		BOTS.entrySet().removeIf(entry -> {
			if (SQBOT.equals(entry.getKey())) {
				return false;
			}
			entry.getValue().discard();
			return true;
		});
	}
}
