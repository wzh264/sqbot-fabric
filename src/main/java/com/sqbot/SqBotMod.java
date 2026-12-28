package com.sqbot;

import com.sqbot.command.SqCommand;
import com.sqbot.config.BindingStore;
import com.sqbot.region.RegionOutline;
import com.sqbot.region.RegionStore;
import com.sqbot.task.FetchManager;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SqBotMod implements ModInitializer {
	public static final String MOD_ID = "sqbot";
	public static final Logger LOGGER = LoggerFactory.getLogger("sqbot");

	private static MinecraftServer server;

	public static MinecraftServer server() {
		return server;
	}

	@Override
	public void onInitialize() {
		ServerLifecycleEvents.SERVER_STARTED.register(s -> {
			server = s;
			RegionStore.load();
			BindingStore.load();
			LOGGER.info("SQ Bot 已加载：{} 个拾取区域", RegionStore.regions().size());
		});

		ServerLifecycleEvents.SERVER_STOPPING.register(s -> {
			FetchManager.clearAll();
			RegionOutline.clear();
			RegionStore.save();
			BindingStore.save();
			server = null;
		});

		ServerTickEvents.END_SERVER_TICK.register(s -> {
			FetchManager.tick(s);
			RegionOutline.tick();
		});

		CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) -> SqCommand.register(dispatcher));

		LOGGER.info("SQ Bot 初始化完成（Minecraft 26.3 / Fabric）");
	}
}
