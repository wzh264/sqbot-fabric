package com.sqbot.command;

import java.util.List;
import java.util.function.Predicate;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.sqbot.bot.Bot;
import com.sqbot.bot.BotRegistry;
import com.sqbot.config.BindingStore;
import com.sqbot.region.RegionStore;
import com.sqbot.region.WarehouseRegion;
import com.sqbot.task.FetchManager;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;

/**
 * /sq 指令树。
 */
public final class SqCommand {
	private SqCommand() {
	}

	private static Predicate<CommandSourceStack> admin() {
		return Commands.<CommandSourceStack>hasPermission(Commands.LEVEL_GAMEMASTERS);
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("sq")
				.then(Commands.literal("fetch")
						.then(Commands.argument("item", StringArgumentType.word())
								.then(Commands.argument("count", IntegerArgumentType.integer(1))
										.executes(SqCommand::fetch))))
				.then(Commands.literal("add")
						.then(Commands.argument("name", StringArgumentType.word())
								.executes(SqCommand::bindSelf)
								.then(Commands.argument("player", StringArgumentType.word())
										.requires(admin())
										.executes(SqCommand::bindOther))))
				.then(Commands.literal("stop")
						.executes(SqCommand::stopSelf)
						.then(Commands.literal("all")
								.requires(admin())
								.executes(SqCommand::stopAll))
						.then(Commands.argument("player", StringArgumentType.word())
								.requires(admin())
								.executes(SqCommand::stopPlayer)))
				.then(Commands.literal("qx")
						.requires(admin())
						.then(Commands.argument("a", BlockPosArgument.blockPos())
								.then(Commands.argument("b", BlockPosArgument.blockPos())
										.then(Commands.argument("comment", StringArgumentType.greedyString())
												.executes(SqCommand::addRegion)))))
				.then(Commands.literal("list")
						.executes(SqCommand::listRegions))
				.then(Commands.literal("delregion")
						.requires(admin())
						.then(Commands.argument("index", IntegerArgumentType.integer(1))
								.executes(SqCommand::delRegion)))
				.then(Commands.literal("spawn")
						.requires(admin())
						.executes(SqCommand::spawnSqbot)
						.then(Commands.argument("pos", BlockPosArgument.blockPos())
								.executes(SqCommand::spawnSqbotAt))
						.then(Commands.argument("name", StringArgumentType.word())
								.executes(SqCommand::spawnNamedHere)
								.then(Commands.argument("pos", BlockPosArgument.blockPos())
										.executes(SqCommand::spawnNamedAt))))
				.then(Commands.literal("debug")
						.requires(admin())
						.then(Commands.argument("item", StringArgumentType.word())
								.then(Commands.argument("count", IntegerArgumentType.integer(1))
										.executes(SqCommand::debugFetch))))
				.then(Commands.literal("despawn")
						.requires(admin())
						.executes(SqCommand::despawnSqbot)
						.then(Commands.argument("name", StringArgumentType.word())
								.executes(SqCommand::despawnNamed))));
	}

	// ------------------------------------------------------------------

	private static int fetch(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context)
			throws com.mojang.brigadier.exceptions.CommandSyntaxException {
		CommandSourceStack source = context.getSource();
		ServerPlayer player = source.getPlayerOrException();
		String raw = StringArgumentType.getString(context, "item");
		int amount = IntegerArgumentType.getInteger(context, "count");

		Item item = resolveItem(raw);
		if (item == null) {
			source.sendFailure(Component.literal("未知物品：" + raw));
			return 0;
		}
		if (amount <= 0) {
			source.sendFailure(Component.literal("数量必须大于 0"));
			return 0;
		}
		if (FetchManager.hasTask(player.getUUID())) {
			source.sendFailure(Component.literal("你已经有一个拾取任务在进行中，先用 /sq stop 终止"));
			return 0;
		}

		Identifier id = BuiltInRegistries.ITEM.getKey(item);
		String label = id == null ? raw : id.toString();
		boolean queued = FetchManager.submit(source.getServer(), player, item, label, amount);
		if (!queued) {
			source.sendFailure(Component.literal("任务提交失败"));
			return 0;
		}

		String pickerName = BindingStore.pickerOf(player.getUUID());
		source.sendSuccess(() -> Component.literal("已提交拾取任务：" + label + " × " + amount
				+ "，由拾取假人【" + pickerName + "】执行"), false);
		return 1;
	}

	private static Item resolveItem(String raw) {
		String text = raw.contains(":") ? raw : "minecraft:" + raw;
		Identifier id = Identifier.tryParse(text);
		if (id == null) {
			return null;
		}
		if (!BuiltInRegistries.ITEM.containsKey(id)) {
			return null;
		}
		return BuiltInRegistries.ITEM.getValue(id);
	}

	private static int bindSelf(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context)
			throws com.mojang.brigadier.exceptions.CommandSyntaxException {
		ServerPlayer player = context.getSource().getPlayerOrException();
		String name = StringArgumentType.getString(context, "name");
		return bind(context, player, name);
	}

	private static int bindOther(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		String name = StringArgumentType.getString(context, "name");
		String target = StringArgumentType.getString(context, "player");
		ServerPlayer player = source.getServer().getPlayerList().getPlayerByName(target);
		if (player == null) {
			source.sendFailure(Component.literal("找不到在线玩家：" + target));
			return 0;
		}
		return bind(context, player, name);
	}

	/**
	 * 给玩家绑定专属拾取假人；假人不存在就在玩家脚下召唤一个同名的常驻假人。
	 */
	private static int bind(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context,
			ServerPlayer player, String name) {
		CommandSourceStack source = context.getSource();
		if (!BindingStore.isValidBotName(name)) {
			source.sendFailure(Component.literal("假人名字不合法：只能用字母、数字、下划线，长度 1-16，且不能叫 sqbot"));
			return 0;
		}

		Bot bot = BotRegistry.get(name);
		if (bot == null || !bot.isAlive()) {
			bot = BotRegistry.spawnNamed(name, player.level(), player.position());
			if (bot == null) {
				source.sendFailure(Component.literal("召唤专属拾取假人【" + name + "】失败"));
				return 0;
			}
		}
		if (!BindingStore.set(player.getUUID(), name)) {
			source.sendFailure(Component.literal("绑定失败"));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("玩家 " + player.getScoreboardName()
				+ " 的专属拾取假人已绑定为【" + name + "】，之后他的拾取任务都由它执行"), true);
		return 1;
	}

	private static int stopSelf(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context)
			throws com.mojang.brigadier.exceptions.CommandSyntaxException {
		CommandSourceStack source = context.getSource();
		ServerPlayer player = source.getPlayerOrException();

		if (!FetchManager.stopSelf(player.getUUID())) {
			source.sendFailure(Component.literal("你当前没有正在进行的拾取任务"));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("已终止你的拾取任务"), false);
		return 1;
	}

	private static int stopPlayer(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		String name = StringArgumentType.getString(context, "player");

		if (!FetchManager.stopByRequesterName(source.getServer(), name)) {
			source.sendFailure(Component.literal("找不到该玩家，或该玩家没有进行中的任务：" + name));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("已终止玩家 " + name + " 的拾取任务"), true);
		return 1;
	}

	private static int stopAll(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		int count = FetchManager.stopAll();
		source.sendSuccess(() -> Component.literal("已终止全部拾取任务，共 " + count + " 个"), true);
		return 1;
	}

	private static int addRegion(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		ServerLevel level = source.getLevel();
		BlockPos a = BlockPosArgument.getBlockPos(context, "a");
		BlockPos b = BlockPosArgument.getBlockPos(context, "b");
		String comment = StringArgumentType.getString(context, "comment");

		WarehouseRegion region = RegionStore.add(a, b, comment, level.dimension().identifier().toString());
		int index = RegionStore.regions().size();

		source.sendSuccess(() -> Component.literal("已添加拾取区域 #" + index + "：" + region.describe()), true);
		return 1;
	}

	private static int listRegions(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		List<WarehouseRegion> regions = RegionStore.regions();

		if (regions.isEmpty()) {
			source.sendSuccess(() -> Component.literal("还没有圈选任何拾取区域，用 /sq qx 添加"), false);
			return 1;
		}

		source.sendSuccess(() -> Component.literal("共 " + regions.size() + " 个拾取区域："), false);
		for (int i = 0; i < regions.size(); i++) {
			int index = i + 1;
			WarehouseRegion region = regions.get(i);
			source.sendSuccess(() -> Component.literal("  #" + index + "  " + region.describe()), false);
		}
		return 1;
	}

	private static int delRegion(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		int index = IntegerArgumentType.getInteger(context, "index");

		WarehouseRegion removed = RegionStore.removeAt(index - 1);
		if (removed == null) {
			source.sendFailure(Component.literal("没有这个序号的区域：" + index));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("已删除区域 #" + index + "：" + removed.describe()), true);
		return 1;
	}

	private static int spawnSqbot(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context)
			throws com.mojang.brigadier.exceptions.CommandSyntaxException {
		CommandSourceStack source = context.getSource();
		ServerPlayer player = source.getPlayerOrException();
		ServerLevel level = player.level();

		Bot bot = BotRegistry.spawnSqbot(level, player.position());
		if (bot == null) {
			source.sendFailure(Component.literal("sqbot 召唤失败"));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("已在当前位置召唤常驻拾取假人 sqbot"), true);
		return 1;
	}

	private static int spawnSqbotAt(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		ServerLevel level = source.getLevel();
		BlockPos pos = BlockPosArgument.getBlockPos(context, "pos");

		Bot bot = BotRegistry.spawnSqbot(level, new net.minecraft.world.phys.Vec3(
				pos.getX() + 0.5D, pos.getY(), pos.getZ() + 0.5D));
		if (bot == null) {
			source.sendFailure(Component.literal("sqbot 召唤失败"));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("已在 " + pos.toShortString() + " 召唤常驻拾取假人 sqbot"), true);
		return 1;
	}

	private static int spawnNamedHere(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context)
			throws com.mojang.brigadier.exceptions.CommandSyntaxException {
		ServerPlayer player = context.getSource().getPlayerOrException();
		String name = StringArgumentType.getString(context, "name");
		return spawnNamedAt(context, name, player.level(), player.position());
	}

	private static int spawnNamedAt(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		String name = StringArgumentType.getString(context, "name");
		BlockPos pos = BlockPosArgument.getBlockPos(context, "pos");
		return spawnNamedAt(context, name, source.getLevel(), new net.minecraft.world.phys.Vec3(
				pos.getX() + 0.5D, pos.getY(), pos.getZ() + 0.5D));
	}

	private static int spawnNamedAt(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context,
			String name, ServerLevel level, net.minecraft.world.phys.Vec3 pos) {
		CommandSourceStack source = context.getSource();
		if (!BotRegistry.SQBOT.equals(name) && !BindingStore.isValidBotName(name)) {
			source.sendFailure(Component.literal("假人名字不合法：只能用字母、数字、下划线，长度 1-16"));
			return 0;
		}
		Bot bot = BotRegistry.spawnNamed(name, level, pos);
		if (bot == null) {
			source.sendFailure(Component.literal("召唤常驻拾取假人【" + name + "】失败"));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("已在 " + (int) pos.x + ", " + (int) pos.y + ", " + (int) pos.z
				+ " 召唤常驻拾取假人【" + name + "】"), true);
		return 1;
	}

	private static int despawnNamed(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		String name = StringArgumentType.getString(context, "name");
		if (!BotRegistry.despawn(name)) {
			source.sendFailure(Component.literal("当前没有名为【" + name + "】的拾取假人"));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("已移除拾取假人【" + name + "】"), true);
		return 1;
	}

	private static int debugFetch(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		String raw = StringArgumentType.getString(context, "item");
		int amount = IntegerArgumentType.getInteger(context, "count");

		Item target = resolveItem(raw);
		if (target == null) {
			source.sendFailure(Component.literal("未知物品：" + raw));
			return 0;
		}
		Identifier key = BuiltInRegistries.ITEM.getKey(target);
		FetchManager.submitConsole(source.getServer(), source.getLevel(), target,
				key == null ? raw : key.toString(), amount);
		source.sendSuccess(() -> Component.literal("已提交控制台调试任务：" + raw + " × " + amount), true);
		return 1;
	}

	private static int despawnSqbot(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		boolean removed = BotRegistry.despawnSqbot();
		if (!removed) {
			source.sendFailure(Component.literal("当前没有 sqbot"));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("已移除 sqbot"), true);
		return 1;
	}
}
