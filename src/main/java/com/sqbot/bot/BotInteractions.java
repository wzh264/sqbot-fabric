package com.sqbot.bot;

import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MenuType;

/**
 * 右键假人打开它的 36 格背包，用原版箱子界面，不需要任何附属 Mod。
 *
 * <p>默认对所有玩家开放：常驻拾取假人和临时出货假人都能被右键打开。</p>
 */
public final class BotInteractions {
	private BotInteractions() {
	}

	public static void register() {
		UseEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
			if (hand != InteractionHand.MAIN_HAND) {
				return InteractionResult.PASS;
			}
			if (!(entity instanceof Mannequin)) {
				return InteractionResult.PASS;
			}
			Bot bot = BotRegistry.byEntity(entity);
			if (bot == null) {
				return InteractionResult.PASS;
			}
			if (world.isClientSide()) {
				return InteractionResult.SUCCESS;
			}
			if (player instanceof ServerPlayer serverPlayer && !serverPlayer.isSpectator()) {
				serverPlayer.openMenu(new SimpleMenuProvider(
						(id, inventory, p) -> new ChestMenu(MenuType.GENERIC_9x4, id, inventory, bot.inventory(), 4),
						Component.literal(bot.name() + " 的背包")));
			}
			return InteractionResult.SUCCESS;
		});
	}
}
