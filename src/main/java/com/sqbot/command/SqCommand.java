package com.sqbot.command;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.sqbot.SqBotMod;
import com.sqbot.bot.Bot;
import com.sqbot.bot.BotRegistry;
import com.sqbot.bot.FakePlayers;
import com.sqbot.config.BindingStore;
import com.sqbot.container.ContainerScanner;
import com.sqbot.region.RegionStore;
import com.sqbot.region.WarehouseRegion;
import com.sqbot.task.FetchRequest;
import com.sqbot.task.FetchManager;
import com.sqbot.util.Text;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Style;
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
				.executes(SqCommand::help)
				.then(Commands.literal("help")
						.executes(SqCommand::help))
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
				.then(Commands.literal("edit")
						.requires(admin())
						.then(Commands.argument("index", IntegerArgumentType.integer(1))
								.then(Commands.argument("a", BlockPosArgument.blockPos())
										.then(Commands.argument("b", BlockPosArgument.blockPos())
												.executes(SqCommand::editRegionKeepComment)
												.then(Commands.argument("comment", StringArgumentType.greedyString())
														.executes(SqCommand::editRegion))))))
				.then(Commands.literal("probe")
						.requires(admin())
						.executes(SqCommand::probeHere)
						.then(Commands.argument("pos", BlockPosArgument.blockPos())
								.executes(SqCommand::probeAt)))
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
						.then(Commands.argument("request", StringArgumentType.greedyString())
										.executes(SqCommand::debugFetch)))
				.then(Commands.literal("despawn")
						.requires(admin())
						.executes(SqCommand::despawnSqbot)
						.then(Commands.argument("name", StringArgumentType.word())
								.executes(SqCommand::despawnNamed)))
				.then(Commands.argument("request", StringArgumentType.greedyString())
								.executes(SqCommand::fetch)));
	}

	// ------------------------------------------------------------------

	/**
	 * /sq 或 /sq help：把模组的全部功能和注释列出来。
	 */
	private static int help(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();

		header(source, "SQ Bot —— 仓库拾取假人（所有假人都用 Carpet 的 /player 指令召唤）");
		entry(source, "版本", "服务端当前运行 sqbot " + com.sqbot.SqBotMod.VERSION);

		section(source, "【取货任务】");
		entry(source, "/sq <物品> <数量> [<物品> <数量> ...]", "发起拾取任务，可一次写多种物品，例如 /sq 石头 1 玻璃 1；物品直接写名字：不死图腾、钻石、橡木木板都行，也可以写 totem_of_undying。按书写顺序逐种取，整条任务由 sqbot 共用同一个出货假人连续收货");
		entry(source, "/sq stop", "终止自己的拾取任务，不用填名字");
		entry(source, "/sq stop <玩家名>", "[管理员] 终止指定玩家的任务");
		entry(source, "/sq stop all", "[管理员] 终止全部玩家的任务");

		section(source, "【专属出货假人】");
		entry(source, "/sq add <假人名字>", "只绑定不召唤：之后自己的任务由 sqbot 取货、装进这个假人，不在线时任务开始会自动用 /player 召唤");
		entry(source, "/sq add <假人名字> <玩家名>", "[管理员] 代某个玩家绑定专属出货假人");

		section(source, "【仓库区域】");
		entry(source, "/sq qx <x y z> <x1 y1 z1> <注释>", "[管理员] 圈选拾取区域，两端点坐标都包含，立即写入配置文件");
		entry(source, "/sq edit <序号> <x y z> <x1 y1 z1> [注释]", "[管理员] 改已圈选区域的坐标和大小（序号不变、注释不写就保留），可用 ~ 相对自己脚下，改完立刻报新范围里的容器数");
		entry(source, "/sq list", "查看已圈选区域：序号、对角坐标、注释，每个区域现在有多少箱子/木桶/潜影盒、区块加载情况");
		entry(source, "/sq delregion <序号>", "[管理员] 删除指定序号的区域，后面的序号自动前移");

		section(source, "【常驻拾取假人】");
		entry(source, "/sq spawn [名字] [坐标]", "[管理员] 用 Carpet 召唤/重召常驻拾取假人，缺省名字 sqbot、缺省坐标执行者脚下");
		entry(source, "/sq despawn [名字]", "[管理员] 让指定常驻拾取假人下线，缺省 sqbot");

		section(source, "【调试】");
		entry(source, "/sq debug <物品> <数量> [<物品> <数量> ...]", "[管理员] 用控制台身份跑一次任务，物品写法同上，也支持一次多种物品");
		entry(source, "/sq probe [坐标]", "[管理员] 体检某个方块：在不在区域里、区块加载没、是不是白名单容器、里面有什么物品；不填坐标就查自己脚下");
		entry(source, "/sq help", "显示这份帮助");

		section(source, "【说明】");
		entry(source, "取货流程", "常驻拾取假人 sqbot 走到箱子旁→播放原版开盖动画→一 tick 搬一格，逐格把货搬进自己背包");
		entry(source, "出货假人", "绑定了专属假人就把货装进它；没绑定就自动召唤 bot1、bot2……，一个装满就下线换下一个，最后一个在「拾取完毕」后 3 秒下线");
		entry(source, "数量不足/没找到", "有多少取多少并报告这种物品缺多少个，然后继续取后面的物品；整条结束的汇总也会列出缺少清单（1.2.42 起）");
		entry(source, "聊天提示", "任务进行中只发“已提交拾取任务”和“拾取完毕”两条；缺货、物品名不认识、任务无法继续等用红色提示（1.2.43 起，过程信息只写服务端日志）");
		entry(source, "取货方式", "模组只把货放进假人背包，玩家自己右键假人取（需服务端装 GCA 类插件）");
		return 1;
	}

	private static void header(CommandSourceStack source, String text) {
		Component line = Component.literal(text).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD);
		source.sendSuccess(() -> line, false);
	}

	private static void section(CommandSourceStack source, String text) {
		Component line = Component.literal(text).withStyle(ChatFormatting.AQUA);
		source.sendSuccess(() -> line, false);
	}

	private static void entry(CommandSourceStack source, String usage, String note) {
		Component line = Component.literal("  " + usage).withStyle(ChatFormatting.YELLOW)
				.append(Component.literal("  " + note).withStyle(ChatFormatting.GRAY));
		source.sendSuccess(() -> line, false);
	}

	private static final String FETCH_USAGE = "用法：/sq <物品> <数量> [<物品> <数量> ...]，例如 /sq 石头 1 玻璃 1";
	private static final String DEBUG_USAGE = "用法：/sq debug <物品> <数量> [<物品> <数量> ...]，例如 /sq debug 石头 1 玻璃 1";

	private record ParsedSuffix(List<FetchRequest> requests, String error) {
	}

	/** 宽松解析结果：requests 为 null 表示这一段无法按「名字 + 数量」完整拆开；known 是可识别物品数。 */
	private record LenientSuffix(List<FetchRequest> requests, int known) {
	}

	/**
	 * 把 "/sq 物品 数量 [物品 数量 ...]" 解析成按顺序的多种物品需求。
	 *
	 * <p>物品名可以带空格（如 redstone repeater），每个物品名后面跟一个纯数字数量。
	 * 解析时会用已注册的物品名去匹配，所以物品名本身含数字（如音乐唱片 13）也能正确拆开；
	 * 多个切分都可行时优先能让整串都解析成功的那个。解析失败抛出带中文说明的异常。</p>
	 */
	private static List<FetchRequest> parseRequests(String raw, String usage) {
		if (raw == null) {
			throw new IllegalArgumentException(usage);
		}
		String text = raw.trim();
		if (text.isEmpty()) {
			throw new IllegalArgumentException(usage);
		}
		String[] tokens = text.split("[\\s\\u3000]+");
		if (tokens.length < 2) {
			throw new IllegalArgumentException("缺少数量；" + usage);
		}
		ParsedSuffix parsed = parseSuffix(tokens, 0, new HashMap<>(), usage);
		if (parsed.requests == null) {
			// 严格解析失败（通常是某个物品名写错了）：再按“数量前面的名字”宽松拆一次，
			// 不认识的物品保留成 item=null 的请求，让同一个指令里其他能识别的物品照常执行；
			// 最终提交提示和总汇总会把未知物品标红。
			LenientSuffix lenient = parseLenientSuffix(tokens, 0, new HashMap<>());
			if (lenient.requests != null) {
				return lenient.requests;
			}
			throw new IllegalArgumentException(parsed.error == null ? usage : parsed.error);
		}
		return parsed.requests;
	}

	private static ParsedSuffix parseSuffix(String[] tokens, int start, Map<Integer, ParsedSuffix> memo, String usage) {
		ParsedSuffix cached = memo.get(start);
		if (cached != null) {
			return cached;
		}
		if (start == tokens.length) {
			ParsedSuffix ok = new ParsedSuffix(new ArrayList<>(), null);
			memo.put(start, ok);
			return ok;
		}
		String error = null;
		for (int amountIndex = start + 1; amountIndex < tokens.length; amountIndex++) {
			Integer amount = tryParseAmount(tokens[amountIndex]);
			if (amount == null) {
				continue;
			}
			String name = joinTokens(tokens, start, amountIndex);
			Item item = resolveItem(name);
			if (item == null) {
				continue;
			}
			if (amount <= 0 || amount > 1000000) {
				if (error == null) {
					error = "数量必须在 1 到 1000000 之间（" + name + " 后面的数字是 " + amount + "）；" + usage;
				}
				continue;
			}
			ParsedSuffix rest = parseSuffix(tokens, amountIndex + 1, memo, usage);
			if (rest.requests != null) {
				List<FetchRequest> result = new ArrayList<>();
				result.add(new FetchRequest(item, displayName(item), amount));
				result.addAll(rest.requests);
				ParsedSuffix ok = new ParsedSuffix(result, null);
				memo.put(start, ok);
				return ok;
			}
			if (error == null && rest.error != null) {
				error = rest.error;
			}
		}
		if (error == null) {
			error = diagnoseRequest(tokens, start, usage);
		}
		ParsedSuffix failed = new ParsedSuffix(null, error);
		memo.put(start, failed);
		return failed;
	}

	/**
	 * 宽松解析：允许物品名识别不出来（item 为 null，label 用玩家写的原文）。
	 * 仍然要求每一段都是「非空的物品名 + 合法数量」并完整覆盖整串；优先让尽量多的物品被正确识别，
	 * 同样可识别数量时取更早的数量位置（即更短的名字），所以 /sq 石头 1 发射机 1 会拆成
	 * 石头 ×1（有效）和 发射机 ×1（未知），而不是把“石头 1 发射机”当成一个未知物品。
	 */
	private static LenientSuffix parseLenientSuffix(String[] tokens, int start, Map<Integer, LenientSuffix> memo) {
		if (memo.containsKey(start)) {
			return memo.get(start);
		}
		if (start == tokens.length) {
			LenientSuffix empty = new LenientSuffix(new ArrayList<>(), 0);
			memo.put(start, empty);
			return empty;
		}
		LenientSuffix best = new LenientSuffix(null, -1);
		for (int amountIndex = start + 1; amountIndex < tokens.length; amountIndex++) {
			Integer amount = tryParseAmount(tokens[amountIndex]);
			if (amount == null || amount <= 0 || amount > 1000000) {
				continue;
			}
			String name = joinTokens(tokens, start, amountIndex);
			if (name.isEmpty()) {
				continue;
			}
			Item item = resolveItem(name);
			if (item == null && hasNumericToken(tokens, start, amountIndex)) {
				// 数字 token 已经被当作数量分隔，不能再被吞进未知物品名里（例如“石头 0 玻璃 1”不能被当成一个怪名字）
				continue;
			}
			LenientSuffix rest = parseLenientSuffix(tokens, amountIndex + 1, memo);
			if (rest.requests == null) {
				continue;
			}
			int known = (item != null ? 1 : 0) + rest.known;
			if (best.requests != null && known <= best.known) {
				continue;
			}
			List<FetchRequest> result = new ArrayList<>();
			result.add(new FetchRequest(item, item != null ? displayName(item) : name, amount));
			result.addAll(rest.requests);
			best = new LenientSuffix(result, known);
		}
		memo.put(start, best);
		return best;
	}

	private static boolean hasNumericToken(String[] tokens, int from, int to) {
		for (int i = from; i < to; i++) {
			if (tryParseAmount(tokens[i]) != null) {
				return true;
			}
		}
		return false;
	}

	private static Integer tryParseAmount(String token) {
		if (token == null || token.isEmpty()) {
			return null;
		}
		try {
			return Integer.valueOf(token);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static String joinTokens(String[] tokens, int from, int to) {
		StringBuilder text = new StringBuilder();
		for (int i = from; i < to; i++) {
			if (i > from) {
				text.append(' ');
			}
			text.append(tokens[i]);
		}
		return text.toString();
	}

	/** 解析失败时尽量指出是哪一段物品名不认识或哪一段缺了数量。 */
	private static String diagnoseRequest(String[] tokens, int start, String usage) {
		if (start >= tokens.length) {
			return usage;
		}
		int pos = start;
		boolean sawAmount = false;
		for (int i = start + 1; i < tokens.length; i++) {
			Integer amount = tryParseAmount(tokens[i]);
			if (amount == null) {
				continue;
			}
			String name = joinTokens(tokens, pos, i);
			Item item = resolveItem(name);
			if (item == null) {
				return "未知物品：" + name + "；" + usage;
			}
			if (amount <= 0 || amount > 1000000) {
				return "数量必须在 1 到 1000000 之间（" + name + " 后面的数字是 " + amount + "）；" + usage;
			}
			sawAmount = true;
			pos = i + 1;
		}
		if (pos < tokens.length) {
			String tail = joinTokens(tokens, pos, tokens.length);
			return (sawAmount ? "格式错误：" : "缺少数量：") + tail + "；" + usage;
		}
		return usage;
	}

	private static int fetch(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context)
			throws com.mojang.brigadier.exceptions.CommandSyntaxException {
		CommandSourceStack source = context.getSource();
		ServerPlayer player = source.getPlayerOrException();
		List<FetchRequest> requests;
		try {
			requests = parseRequests(StringArgumentType.getString(context, "request"), FETCH_USAGE);
		} catch (IllegalArgumentException e) {
			// 格式错误/物品名无法解析：红色提示
			source.sendFailure(Text.styled(Text.red(e.getMessage())));
			return 0;
		}
		if (!hasKnownItem(requests)) {
			source.sendFailure(Text.styled(Text.red("未知物品：" + unknownLabels(requests) + "，任务未提交；" + FETCH_USAGE)));
			return 0;
		}
		if (FetchManager.hasTask(player.getUUID())) {
			source.sendFailure(Component.literal("你已经有一个拾取任务在进行中，先用 /sq stop 终止"));
			return 0;
		}

		boolean queued = FetchManager.submit(source.getServer(), player, requests);
		if (!queued) {
			source.sendFailure(Component.literal("任务提交失败"));
			return 0;
		}

		String summary = requestSummary(requests);
		String cargo = BindingStore.cargoOf(player.getUUID());
		String cargoLabel = cargo != null ? "你绑定的出货假人【" + cargo + "】" : "出货假人 bot1（装满自动换 bot2、bot3……）";
		source.sendSuccess(() -> Text.styled("已提交拾取任务：" + summary
				+ "，由拾取假人【sqbot】取货，装进 " + cargoLabel), false);
		return 1;
	}

	private static String requestSummary(List<FetchRequest> requests) {
		StringBuilder summary = new StringBuilder();
		for (FetchRequest request : requests) {
			if (summary.length() > 0) {
				summary.append("、");
			}
			String piece = request.label() + " × " + request.amount();
			if (request.item() == null) {
				// 物品名无法识别：在提交提示里就标红，任务仍会继续处理其他能识别的物品
				summary.append(Text.red(piece + "（未知物品）"));
			} else {
				summary.append(Text.green(piece));
			}
		}
		return summary.toString();
	}

	private static boolean hasKnownItem(List<FetchRequest> requests) {
		for (FetchRequest request : requests) {
			if (request.item() != null) {
				return true;
			}
		}
		return false;
	}

	private static String unknownLabels(List<FetchRequest> requests) {
		StringBuilder labels = new StringBuilder();
		for (FetchRequest request : requests) {
			if (request.item() != null) {
				continue;
			}
			if (labels.length() > 0) {
				labels.append("、");
			}
			labels.append(request.label()).append(" × ").append(request.amount());
		}
		return labels.toString();
	}

	private static final java.util.Map<String, Item> NAME_INDEX = new java.util.HashMap<>();
	private static final java.util.List<java.util.Map.Entry<String, Item>> CHINESE_NAMES = new java.util.ArrayList<>();
	/** 物品 → 内置中文显示名（来自 zh_cn_items.json） */
	private static final java.util.Map<Item, String> ITEM_CHINESE = new java.util.HashMap<>();
	private static boolean indexBuilt;

	/**
	 * 解析玩家输入的物品名：支持中文名、中文名的一部分、英文名、物品 id 短名和完整 id。
	 */
	private static Item resolveItem(String raw) {
		if (raw == null) {
			return null;
		}
		String text = raw.trim();
		if (text.isEmpty()) {
			return null;
		}

		if (!text.contains(":")) {
			Identifier plain = Identifier.tryParse("minecraft:" + text);
			if (plain != null && BuiltInRegistries.ITEM.containsKey(plain)) {
				return BuiltInRegistries.ITEM.getValue(plain);
			}
		}
		Identifier id = Identifier.tryParse(text);
		if (id != null && BuiltInRegistries.ITEM.containsKey(id)) {
			return BuiltInRegistries.ITEM.getValue(id);
		}

		ensureItemIndex();
		String key = normalize(text);
		Item exact = NAME_INDEX.get(key);
		if (exact != null) {
			return exact;
		}
		return fuzzyMatch(key);
	}

	private static void ensureItemIndex() {
		if (indexBuilt) {
			return;
		}
		indexBuilt = true;
		java.util.Map<String, String> chinese = loadChineseNames();
		for (Item item : BuiltInRegistries.ITEM) {
			Identifier id = BuiltInRegistries.ITEM.getKey(item);
			if (id == null) {
				continue;
			}
			registerName(id.getPath(), item, false);
			String translationKey = item.getDescriptionId();
			String zh = chinese.get(translationKey);
			if (zh != null) {
				ITEM_CHINESE.put(item, zh);
				registerName(zh, item, true);
			}
			String en = Component.translatable(translationKey).getString();
			if (en != null && !en.isBlank() && !en.equals(translationKey)) {
				registerName(en, item, false);
			}
		}
	}

	private static void registerName(String name, Item item, boolean chinese) {
		String key = normalize(name);
		if (key.isEmpty()) {
			return;
		}
		NAME_INDEX.putIfAbsent(key, item);
		if (chinese) {
			CHINESE_NAMES.add(java.util.Map.entry(key, item));
		}
	}

	/**
	 * 任务提示/日志里显示物品用的名字：优先用内置 zh_cn 中文名（如「荧石粉」），
	 * 没有中文名时退回当前语言的原版显示名，最后才用物品 id。
	 */
	public static String displayName(Item item) {
		if (item == null) {
			return "?";
		}
		ensureItemIndex();
		String zh = ITEM_CHINESE.get(item);
		if (zh != null && !zh.isBlank()) {
			return zh;
		}
		String translated = Component.translatable(item.getDescriptionId()).getString();
		if (translated != null && !translated.isBlank() && !translated.equals(item.getDescriptionId())) {
			return translated;
		}
		Identifier id = BuiltInRegistries.ITEM.getKey(item);
		return id == null ? item.getDescriptionId() : id.toString();
	}

	/**
	 * 只输入了物品名的一部分时（比如「图腾」），取名字最短的那个唯一匹配。
	 */
	private static Item fuzzyMatch(String key) {
		if (key.isEmpty()) {
			return null;
		}
		Item best = null;
		String bestName = null;
		for (java.util.Map.Entry<String, Item> entry : CHINESE_NAMES) {
			String name = entry.getKey();
			if (!name.contains(key)) {
				continue;
			}
			if (best == null || name.length() < bestName.length()) {
				best = entry.getValue();
				bestName = name;
			} else if (name.length() == bestName.length() && entry.getValue() != best) {
				// 同样长度的不同物品都匹配，说明输入太笼统
				return null;
			}
		}
		return best;
	}

	private static String normalize(String text) {
		StringBuilder builder = new StringBuilder(text.length());
		for (int i = 0; i < text.length(); i++) {
			char ch = text.charAt(i);
			if (ch == ' ' || ch == '_' || ch == '-' || ch == '\'') {
				continue;
			}
			builder.append(Character.toLowerCase(ch));
		}
		return builder.toString();
	}

	private static java.util.Map<String, String> loadChineseNames() {
		java.util.Map<String, String> result = new java.util.HashMap<>();
		try (java.io.InputStream in = SqCommand.class.getResourceAsStream("/assets/sqbot/lang/zh_cn_items.json")) {
			if (in == null) {
				SqBotMod.LOGGER.warn("没找到内置中文物品名表，只能按英文 id 或英文名取货");
				return result;
			}
			com.google.gson.JsonObject root = com.google.gson.JsonParser
					.parseReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))
					.getAsJsonObject();
			for (String key : root.keySet()) {
				result.put(key, root.get(key).getAsString());
			}
		} catch (Throwable throwable) {
			SqBotMod.LOGGER.warn("加载中文物品名表失败：{}", throwable.toString());
		}
		return result;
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
	 * 给玩家绑定专属拾取假人：只记名字，不召唤。假人第一次被用到时（或管理员 /sq spawn）才通过 Carpet 召唤。
	 */
	private static int bind(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context,
			ServerPlayer player, String name) {
		CommandSourceStack source = context.getSource();
		if (!BindingStore.isValidBotName(name)) {
			source.sendFailure(Component.literal("假人名字不合法：只能用字母、数字、下划线，长度 1-16，且不能叫 sqbot"));
			return 0;
		}
		if (!BindingStore.set(player.getUUID(), name)) {
			source.sendFailure(Component.literal("绑定失败"));
			return 0;
		}

		String state;
		if (BotRegistry.exists(name)) {
			state = "（该假人当前在线）";
		} else if (BotRegistry.isPending(name)) {
			state = "（正在召唤中）";
		} else {
			state = "（该假人当前不在线，你下次做任务时会自动用 Carpet 的 /player 召唤它）";
		}
		source.sendSuccess(() -> Component.literal("玩家 " + player.getScoreboardName()
				+ " 的专属出货假人已绑定为【" + name + "】，之后任务由 sqbot 取货、装进它" + state), true);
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

		String dimension = source.getLevel().dimension().identifier().toString();
		source.sendSuccess(() -> Component.literal("共 " + regions.size() + " 个拾取区域："), false);

		for (int i = 0; i < regions.size(); i++) {
			int index = i + 1;
			WarehouseRegion region = regions.get(i);
			boolean here = region.sameDimension(dimension);

			// 序号：红色加粗
			Component indexText = Component.literal("  #" + index).withStyle(Style.EMPTY
					.withColor(ChatFormatting.RED)
					.withBold(true));

			Component head = Component.literal("  " + region.describe());
			Component line = Component.empty().append(indexText).append(head);
			source.sendSuccess(() -> line, false);

			if (!here) {
				Component other = Component.literal("      这个区域在 " + region.dimension()
						+ "，你当前在 " + dimension + "，数量统计不到").withStyle(ChatFormatting.GRAY);
				source.sendSuccess(() -> other, false);
				continue;
			}

			// 先把这个区域的区块加载起来再数，远处没人在的仓库也能数准
			int[] prep = ContainerScanner.prepare(source.getLevel(), region, 512);
			int[] stats = ContainerScanner.stats(source.getLevel(), region);
			int total = stats[2] + stats[3] + stats[4];

			StringBuilder counts = new StringBuilder("      可取货容器 ").append(total).append(" 个 ｜ 箱子 ")
					.append(stats[2]).append("、木桶 ").append(stats[3]).append("、潜影盒 ").append(stats[4]);
			Component countLine = Component.literal(counts.toString()).withStyle(ChatFormatting.WHITE);
			source.sendSuccess(() -> countLine, false);

			Component detail = Component.literal("      区块 " + stats[1] + "/" + stats[0] + " 已加载 ｜ 跳过 "
					+ stats[5] + " 个其它容器（漏斗/熔炉等，不取）").withStyle(ChatFormatting.GRAY);
			source.sendSuccess(() -> detail, false);

			if (prep[1] < 0) {
				Component warn = Component.literal("      注意：区域太大（" + prep[0]
						+ " 个区块，超过 512），只统计了已经加载的部分").withStyle(ChatFormatting.RED);
				source.sendSuccess(() -> warn, false);
			}
			if (stats[1] < stats[0]) {
				Component warn = Component.literal("      注意：还有 " + (stats[0] - stats[1])
						+ " 个区块没加载，里面的容器现在数不到；发任务时 sqbot 会把它们加载起来")
						.withStyle(ChatFormatting.RED);
				source.sendSuccess(() -> warn, false);
			}
			if (total == 0) {
				Component hint = Component.literal("      这个区域里一个箱子/木桶/潜影盒都没数到")
						.withStyle(ChatFormatting.RED);
				source.sendSuccess(() -> hint, false);
			}
		}
		return 1;
	}

	/**
	 * /sq edit &lt;序号&gt; &lt;x y z&gt; &lt;x1 y1 z1&gt;：只改坐标和大小，注释原样保留。
	 */
	private static int editRegionKeepComment(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		return editRegion(context, true);
	}

	/**
	 * /sq edit &lt;序号&gt; &lt;x y z&gt; &lt;x1 y1 z1&gt; &lt;注释&gt;：改坐标、大小，顺便改注释。
	 */
	private static int editRegion(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		return editRegion(context, false);
	}

	private static int editRegion(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context,
			boolean keepComment) {
		CommandSourceStack source = context.getSource();
		ServerLevel level = source.getLevel();
		int index = IntegerArgumentType.getInteger(context, "index");
		List<WarehouseRegion> regions = RegionStore.regions();

		if (index < 1 || index > regions.size()) {
			source.sendFailure(Component.literal("没有这个序号的区域：" + index + "（当前共 " + regions.size() + " 个）"));
			return 0;
		}

		WarehouseRegion old = regions.get(index - 1);
		BlockPos a = BlockPosArgument.getBlockPos(context, "a");
		BlockPos b = BlockPosArgument.getBlockPos(context, "b");
		String comment = keepComment ? old.comment() : StringArgumentType.getString(context, "comment");
		String dimension = level.dimension().identifier().toString();

		WarehouseRegion region = RegionStore.replaceAt(index - 1, a, b, comment, dimension);
		if (region == null) {
			source.sendFailure(Component.literal("更新区域失败"));
			return 0;
		}

		int sizeX = region.maxX() - region.minX() + 1;
		int sizeY = region.maxY() - region.minY() + 1;
		int sizeZ = region.maxZ() - region.minZ() + 1;
		String text = "已将区域 #" + index + " 更新为 " + region.describe() + "（" + sizeX + "×" + sizeY + "×" + sizeZ
				+ " 个方块，维度 " + dimension + "）";
		source.sendSuccess(() -> Component.literal(text), true);

		if (!old.sameDimension(dimension)) {
			String moved = "注意：这个区域原来在 " + old.dimension() + "，现在改到了 " + dimension + "，以后只会扫这个维度";
			source.sendSuccess(() -> Component.literal(moved).withStyle(ChatFormatting.RED), true);
		}

		// 改完立刻重新数一遍，方便直接看新范围里有多少箱子
		int[] prep = ContainerScanner.prepare(level, region, 512);
		int[] stats = ContainerScanner.stats(level, region);
		int total = stats[2] + stats[3] + stats[4];

		String counts = "      可取货容器 " + total + " 个 ｜ 箱子 " + stats[2] + "、木桶 " + stats[3]
				+ "、潜影盒 " + stats[4];
		String detail = "      区块 " + stats[1] + "/" + stats[0] + " 已加载 ｜ 跳过 " + stats[5]
				+ " 个其它容器（漏斗/熔炉等，不取）";
		source.sendSuccess(() -> Component.literal(counts).withStyle(ChatFormatting.WHITE), true);
		source.sendSuccess(() -> Component.literal(detail).withStyle(ChatFormatting.GRAY), true);

		if (prep[1] < 0) {
			String warn = "      注意：区域太大（" + prep[0] + " 个区块，超过 512），只数了已经加载的部分";
			source.sendSuccess(() -> Component.literal(warn).withStyle(ChatFormatting.RED), true);
		}
		if (total == 0 && prep[1] >= 0) {
			String hint = "      新范围里一个箱子/木桶/潜影盒都没数到，用 /sq edit " + index + " 重新框一下坐标";
			source.sendSuccess(() -> Component.literal(hint).withStyle(ChatFormatting.RED), true);
		}
		return 1;
	}

	private static int probeHere(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context)
			throws com.mojang.brigadier.exceptions.CommandSyntaxException {
		ServerPlayer player = context.getSource().getPlayerOrException();
		return probe(context.getSource(), player.blockPosition());
	}

	private static int probeAt(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		return probe(context.getSource(), BlockPosArgument.getBlockPos(context, "pos"));
	}

	/**
	 * /sq probe [坐标]：体检某一个方块，说清楚它到底为什么能被取货、或者为什么取不到。
	 */
	private static int probe(CommandSourceStack source, BlockPos pos) {
		ServerLevel level = source.getLevel();
		String dimension = level.dimension().identifier().toString();
		String where = pos.getX() + ", " + pos.getY() + ", " + pos.getZ();

		source.sendSuccess(() -> Component.literal("体检 " + where + "（" + dimension + "）")
				.withStyle(ChatFormatting.GOLD), false);

		// 1) 区域
		List<WarehouseRegion> all = RegionStore.regions();
		boolean inAny = false;
		StringBuilder hit = new StringBuilder();
		for (int i = 0; i < all.size(); i++) {
			WarehouseRegion region = all.get(i);
			if (!region.sameDimension(dimension)) {
				continue;
			}
			if (ContainerScanner.insideRegion(level, region, pos)) {
				inAny = true;
				if (hit.length() > 0) {
					hit.append("、");
				}
				hit.append("#").append(i + 1).append(" ").append(region.describe());
			}
		}
		if (inAny) {
			String text = "  区域：在 " + hit + " 里  ✓";
			source.sendSuccess(() -> Component.literal(text).withStyle(ChatFormatting.GREEN), false);
		} else {
			String text = "  区域：不在本维度的任何拾取区域里  ✗（本维度共 " + RegionStore.inDimension(dimension).size()
					+ " 个区域）";
			source.sendSuccess(() -> Component.literal(text).withStyle(ChatFormatting.RED), false);
		}

		// 2) 区块
		int chunkX = pos.getX() >> 4;
		int chunkZ = pos.getZ() >> 4;
		boolean loaded = level.getChunkSource().getChunkNow(chunkX, chunkZ) != null;
		String chunkText = "  区块：" + chunkX + ", " + chunkZ + (loaded ? " 已加载  ✓" : " 未加载  ✗");
		source.sendSuccess(() -> Component.literal(chunkText).withStyle(loaded ? ChatFormatting.GREEN : ChatFormatting.RED),
				false);

		// 3) 方块本身
		net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
		Identifier blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
		String blockText = "  方块：" + (blockId == null ? "未知" : blockId.toString());
		source.sendSuccess(() -> Component.literal(blockText).withStyle(ChatFormatting.WHITE), false);

		BlockPos partner = ContainerScanner.chestPartner(level, pos);
		if (partner != null) {
			boolean partnerIn = false;
			for (WarehouseRegion region : RegionStore.inDimension(dimension)) {
				if (region.contains(partner)) {
					partnerIn = true;
					break;
				}
			}
			String partnerText = "  大箱子另一半：" + partner.getX() + ", " + partner.getY() + ", " + partner.getZ()
					+ (partnerIn ? "（在区域内 ✓）" : "（不在区域内，但整箱按在区域内处理，照样会取）");
			source.sendSuccess(() -> Component.literal(partnerText).withStyle(ChatFormatting.GRAY), false);
		}

		// 4) 容器与内容
		net.minecraft.world.level.block.entity.BlockEntity blockEntity = level.getBlockEntity(pos);
		if (blockEntity == null) {
			source.sendSuccess(() -> Component.literal("  容器：这里没有方块实体，不是容器  ✗")
					.withStyle(ChatFormatting.RED), false);
			return 1;
		}
		if (!(blockEntity instanceof net.minecraft.world.Container container)) {
			source.sendSuccess(() -> Component.literal("  容器：这个方块实体不是容器  ✗")
					.withStyle(ChatFormatting.RED), false);
			return 1;
		}

		boolean allowed = ContainerScanner.isAllowed(blockEntity);
		String typeName = blockEntity.getClass().getSimpleName();
		String allowedText = "  白名单：" + (allowed ? "✓ 可以取货" : "✗ 不在白名单（只认箱子/木桶/潜影盒），永远不会打开它")
				+ "  ｜ 容器格数 " + container.getContainerSize() + "（" + typeName + "）";
		source.sendSuccess(() -> Component.literal(allowedText)
				.withStyle(allowed ? ChatFormatting.GREEN : ChatFormatting.RED), false);

		java.util.Map<Item, Integer> counts = new java.util.LinkedHashMap<>();
		for (int slot = 0; slot < container.getContainerSize(); slot++) {
			net.minecraft.world.item.ItemStack stack = container.getItem(slot);
			if (stack.isEmpty()) {
				continue;
			}
			counts.merge(stack.getItem(), stack.getCount(), Integer::sum);
		}
		if (counts.isEmpty()) {
			source.sendSuccess(() -> Component.literal("  物品：这个容器是空的").withStyle(ChatFormatting.GRAY), false);
		} else {
			net.minecraft.network.chat.MutableComponent items = Component.literal("  物品：")
					.withStyle(ChatFormatting.WHITE);
			int shown = 0;
			for (java.util.Map.Entry<Item, Integer> entry : counts.entrySet()) {
				if (shown >= 8) {
					items.append(Component.literal(" …").withStyle(ChatFormatting.WHITE));
					break;
				}
				if (shown > 0) {
					items.append(Component.literal("、").withStyle(ChatFormatting.WHITE));
				}
				items.append(Text.styled(Text.green(displayName(entry.getKey()) + " ×" + entry.getValue())));
				shown++;
			}
			source.sendSuccess(() -> items, false);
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
		return spawnNamedAt(context, BotRegistry.SQBOT, player.level(), player.position());
	}

	private static int spawnSqbotAt(com.mojang.brigadier.context.CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		BlockPos pos = BlockPosArgument.getBlockPos(context, "pos");
		return spawnNamedAt(context, BotRegistry.SQBOT, source.getLevel(), new net.minecraft.world.phys.Vec3(
				pos.getX() + 0.5D, pos.getY(), pos.getZ() + 0.5D));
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
		if (!FakePlayers.available(source.getServer())) {
			source.sendFailure(Component.literal("服务端没有 Carpet（缺少 /player 指令），无法召唤假人"));
			return 0;
		}
		BotRegistry.request(name, level, pos, source.getPlayer());
		String where = (int) pos.x + ", " + (int) pos.y + ", " + (int) pos.z;
		source.sendSuccess(() -> Component.literal("正在用 Carpet 的 /player 指令在 " + where
				+ " 召唤常驻拾取假人【" + name + "】，上线后会收到提示"), true);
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
		List<FetchRequest> requests;
		try {
			requests = parseRequests(StringArgumentType.getString(context, "request"), DEBUG_USAGE);
		} catch (IllegalArgumentException e) {
			source.sendFailure(Text.styled(Text.red(e.getMessage())));
			return 0;
		}
		if (!hasKnownItem(requests)) {
			source.sendFailure(Text.styled(Text.red("未知物品：" + unknownLabels(requests) + "，任务未提交；" + DEBUG_USAGE)));
			return 0;
		}
		FetchManager.submitConsole(source.getServer(), source.getLevel(), requests);
		String summary = requestSummary(requests);
		source.sendSuccess(() -> Text.styled("已提交控制台调试任务：" + summary), true);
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
