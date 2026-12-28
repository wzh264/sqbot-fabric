package com.sqbot.bot;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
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

	private FakePlayers() {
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
