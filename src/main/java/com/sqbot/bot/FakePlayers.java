package com.sqbot.bot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.sqbot.SqBotMod;
import com.sqbot.config.BindingStore;
import com.sqbot.util.Json;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/**
 * Carpet 假人工具：本模组的所有假人（常驻拾取假人、专属拾取假人、出货假人）都是 Carpet 假人玩家，
 * 一律用 Carpet 的 {@code /player <名字> spawn} 召唤、用正常登出下线，不自己造实体。
 *
 * <p>物品只往假人主背包（0-35 格）放，不碰盔甲和副手。假人下线时走正常登出流程，
 * 背包会存进 playerdata，所以物品留在假人身上，不会消失。</p>
 */
public final class FakePlayers {
	/** 主背包格数，不含盔甲和副手。 */
	public static final int MAIN_SLOTS = 36;
	/**
	 * 模组本次运行里自己召唤出来的假人：小写名字 -> 实体 id。
	 *
	 * <p>同名假人可能是玩家自己用 /player 召的；只有实体 id 对得上，才说明是模组这次召唤的那一只，
	 * 才允许往它背包里放物品、才允许把它下线。</p>
	 */
	private static final Map<String, Integer> OWNED = new HashMap<>();
	/** 服务器重启前被模组接管、这轮启动后等待“驻留假人上线”再认领的名字（小写）。 */
	private static final Set<String> RESTORABLE = new HashSet<>();
	/** 启动后等待驻留假人上线的最长时间（tick）：5 分钟。 */
	private static final int ADOPT_GRACE_TICKS = 6000;
	private static int adoptGraceTicks;
	/** 首次升级到带持久化归属的版本时（sq_owned.json 还没有记录），按绑定名/botN 规则兼容认领一次。 */
	private static boolean legacyAdoption;

	private FakePlayers() {
	}

	/** 登记一只由模组召唤/确认归属的假人。 */
	public static void markOwned(ServerPlayer player) {
		if (player != null) {
			OWNED.put(key(player.getScoreboardName()), player.getId());
			RESTORABLE.remove(key(player.getScoreboardName()));
			saveOwned();
		}
	}

	/**
	 * 清掉假人从玩家操作/旧存档继承来的物理状态：恢复重力、退出飞行、速度与落距清零。
	 * 出货假人不走 {@code Bot} 的自定义物理，由原版 tick 的重力/碰撞决定下落。
	 */
	public static void resetPhysics(ServerPlayer player) {
		if (player == null) {
			return;
		}
		player.setNoGravity(false);
		player.setDeltaMovement(Vec3.ZERO);
		player.fallDistance = 0.0D;
		player.getAbilities().flying = false;
		player.onUpdateAbilities();
	}

	/** 这只在线假人是不是模组自己召唤出来的那一只（名字 + 实体 id 都要对上）。 */
	public static boolean isOwned(ServerPlayer player) {
		if (player == null) {
			return false;
		}
		Integer id = OWNED.get(key(player.getScoreboardName()));
		return id != null && id == player.getId();
	}

	/** 模组把某只自己召唤的假人下线后，忘掉它的归属登记。 */
	public static void forgetOwned(String name) {
		if (name != null) {
			OWNED.remove(key(name));
			saveOwned();
		}
	}

	public static void clearOwned() {
		OWNED.clear();
		RESTORABLE.clear();
		adoptGraceTicks = 0;
		legacyAdoption = false;
	}

	/** 重启后在线假人是否还是 Carpet 假人（按类名识别，不依赖编译期 Carpet API）。 */
	public static boolean isFakePlayer(ServerPlayer player) {
		if (player == null) {
			return false;
		}
		for (Class<?> type = player.getClass(); type != null && type != ServerPlayer.class;
				type = type.getSuperclass()) {
			String name = type.getName();
			if (name.contains("EntityPlayerMPFake") || name.contains("FakePlayer") || name.startsWith("carpet.patches.")) {
				return true;
			}
		}
		return false;
	}

	private static java.nio.file.Path ownedFile() {
		return Json.configFile("sq_owned.json");
	}

	/** 把当前模组接管的出货假人名字写入 sq_owned.json（服务器重启后被驻留恢复时用来认领）。 */
	private static void saveOwned() {
		JsonObject root = new JsonObject();
		JsonArray names = new JsonArray();
		List<String> sorted = new ArrayList<>(OWNED.keySet());
		sorted.sort(String::compareTo);
		for (String name : sorted) {
			names.add(name);
		}
		root.add("names", names);
		Json.write(ownedFile(), root);
	}

	/** 服务器启动时读上次的归属名单，等这些假人随驻留上线后自动认领。 */
	public static void loadOwned() {
		OWNED.clear();
		RESTORABLE.clear();
		adoptGraceTicks = ADOPT_GRACE_TICKS;
		JsonObject root = Json.read(ownedFile());
		JsonElement names = root.get("names");
		if (names != null && names.isJsonArray()) {
			for (JsonElement element : names.getAsJsonArray()) {
				try {
					String name = element.getAsString();
					if (name != null && !name.isBlank()) {
						RESTORABLE.add(key(name));
					}
				} catch (Exception ignored) {
					// 单个坏条目跳过
				}
			}
		}
		if (!RESTORABLE.isEmpty()) {
			SqBotMod.LOGGER.info("[sq] 读取到上次被模组接管的出货假人 {} 个，等待驻留假人上线后自动认领",
					RESTORABLE.size());
		}
		// 没有历史归属文件（老版本升级上来）：这轮启动按“绑定名 + 后缀数字 / botN”兼容认领在线假人一次
		legacyAdoption = RESTORABLE.isEmpty();
		if (legacyAdoption) {
			SqBotMod.LOGGER.info("[sq] 没有出货假人归属记录，本轮启动将按绑定名/botN 规则兼容认领已在线的模组出货假人");
		}
	}

	/**
	 * 每 tick 调用：服务器重启后，驻留/恢复出来的同名假人上线时自动认领为模组自己的出货假人，
	 * 不用管理员再 /sq spawn 或重新指定位置。
	 */
	public static void adoptOwned(MinecraftServer server) {
		if (server == null) {
			return;
		}
		if (adoptGraceTicks > 0) {
			adoptGraceTicks--;
		}
		boolean legacyWindow = legacyAdoption && adoptGraceTicks > 0;
		if (RESTORABLE.isEmpty() && !legacyWindow) {
			return;
		}
		List<String> adopted = new ArrayList<>();
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			String k = key(player.getScoreboardName());
			boolean known = RESTORABLE.contains(k);
			boolean legacyMatch = legacyWindow && isLegacyCargoName(k);
			if ((!known && !legacyMatch) || !isFakePlayer(player)) {
				continue;
			}
			Integer already = OWNED.get(k);
			if (already != null && already == player.getId()) {
				continue;
			}
			OWNED.put(k, player.getId());
			adopted.add(k);
			resetPhysics(player);
			SqBotMod.LOGGER.info("[sq] 重启后识别到已在线的出货假人【{}】（{}），自动接管，无需重新召唤",
					player.getScoreboardName(), legacyMatch && !known ? "按绑定名/编号规则兼容认领" : "按上次归属名单认领");
		}
		if (!adopted.isEmpty()) {
			RESTORABLE.removeAll(adopted);
			saveOwned();
		}
		if (adoptGraceTicks <= 0) {
			if (!RESTORABLE.isEmpty()) {
				SqBotMod.LOGGER.info("[sq] 上次记录的 {} 个出货假人没有随服务器恢复上线，不再等待自动接管",
						RESTORABLE.size());
				RESTORABLE.clear();
				saveOwned();
			}
			legacyAdoption = false;
		}
	}

	/** 首次兼容认领：名字是 bot<数字>，或某个绑定出货假人名字本身/加数字后缀（sf、sf1、sf2…）。 */
	private static boolean isLegacyCargoName(String lowerName) {
		if (lowerName == null || lowerName.isEmpty()) {
			return false;
		}
		if (lowerName.startsWith("bot") && lowerName.length() > 3 && allDigits(lowerName.substring(3))) {
			return true;
		}
		for (String bound : BindingStore.boundCargoNames()) {
			if (lowerName.equals(bound)) {
				return true;
			}
			if (lowerName.startsWith(bound) && lowerName.length() > bound.length()
					&& allDigits(lowerName.substring(bound.length()))) {
				return true;
			}
		}
		return false;
	}

	private static boolean allDigits(String text) {
		if (text.isEmpty()) {
			return false;
		}
		for (int i = 0; i < text.length(); i++) {
			if (!Character.isDigit(text.charAt(i))) {
				return false;
			}
		}
		return true;
	}

	private static String key(String name) {
		return name == null ? "" : name.toLowerCase(Locale.ROOT);
	}

	/**
	 * 服务端是否装了 Carpet（有 /player 指令）。
	 */
	public static boolean available(MinecraftServer server) {
		return server != null && server.getCommands().getDispatcher().getRoot().getChild("player") != null;
	}

	/**
	 * 按名字找在线假人。Carpet 会把首字母大写（sqbot → Sqbot），所以这里忽略大小写。
	 */
	public static ServerPlayer find(MinecraftServer server, String name) {
		if (server == null || name == null) {
			return null;
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (player.getScoreboardName().equalsIgnoreCase(name)) {
				return player;
			}
		}
		return null;
	}

	/**
	 * 发指令让 Carpet 召唤假人。Carpet 是延迟到后续 tick 才真正登录，所以调用后不要立刻查找，应该轮询。
	 */
	public static void request(MinecraftServer server, ServerLevel level, String name, Vec3 pos) {
		if (!available(server)) {
			return;
		}
		CommandSourceStack source = server.createCommandSourceStack()
				.withLevel(level)
				.withPosition(pos)
				.withSuppressedOutput();
		try {
			server.getCommands().performPrefixedCommand(source, "player " + name + " spawn");
		} catch (Throwable throwable) {
			// 离线服务器上 Carpet 会去 Mojang 查档案，查不到就抛 404；假人照样能登录，这里只记一笔。
			com.sqbot.SqBotMod.LOGGER.warn("召唤假人 {} 时 Carpet 抛了异常（离线服务器查不到正版档案属正常）：{}",
					name, throwable.toString());
		}
	}

	/**
	 * 让假人下线：走正常登出流程，玩家数据（含背包）会被保存。
	 */
	public static void logout(MinecraftServer server, ServerPlayer fake) {
		if (fake == null || fake.isRemoved()) {
			return;
		}
		try {
			fake.connection.onDisconnect(new DisconnectionDetails(Component.literal("SQ Bot: 下线")));
		} catch (Throwable throwable) {
			server.getPlayerList().remove(fake);
		}
	}

	public static boolean mainEmpty(ServerPlayer fake) {
		Inventory inventory = fake.getInventory();
		for (int slot = 0; slot < MAIN_SLOTS; slot++) {
			if (!inventory.getItem(slot).isEmpty()) {
				return false;
			}
		}
		return true;
	}

	/**
	 * 这只假人的主背包还能不能至少再放进一个 {@code item}：
	 * 有空槽位，或者有同类物品的未满堆叠。
	 */
	public static boolean hasRoomFor(ServerPlayer fake, Item item) {
		if (fake == null || item == null) {
			return false;
		}
		Inventory inventory = fake.getInventory();
		for (int slot = 0; slot < MAIN_SLOTS; slot++) {
			ItemStack stack = inventory.getItem(slot);
			if (stack.isEmpty()) {
				return true;
			}
			if (stack.getItem() == item && stack.getCount() < Math.max(1, stack.getMaxStackSize())) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 把物品放进假人的主背包，返回实际放入数量。
	 */
	public static int insertMain(ServerPlayer fake, ItemStack stack) {
		if (stack.isEmpty()) {
			return 0;
		}
		Inventory inventory = fake.getInventory();
		int total = stack.getCount();
		int remaining = total;

		for (int slot = 0; slot < MAIN_SLOTS && remaining > 0; slot++) {
			ItemStack existing = inventory.getItem(slot);
			if (existing.isEmpty() || !ItemStack.isSameItemSameComponents(existing, stack)) {
				continue;
			}
			int max = Math.max(1, Math.min(existing.getMaxStackSize(), stack.getMaxStackSize()));
			int space = max - existing.getCount();
			if (space <= 0) {
				continue;
			}
			int add = Math.min(space, remaining);
			existing.grow(add);
			remaining -= add;
			inventory.setItem(slot, existing);
		}

		for (int slot = 0; slot < MAIN_SLOTS && remaining > 0; slot++) {
			if (!inventory.getItem(slot).isEmpty()) {
				continue;
			}
			int add = Math.min(remaining, Math.max(1, stack.getMaxStackSize()));
			inventory.setItem(slot, stack.copyWithCount(add));
			remaining -= add;
		}

		int moved = total - remaining;
		if (moved > 0) {
			inventory.setChanged();
		}
		return moved;
	}
}
