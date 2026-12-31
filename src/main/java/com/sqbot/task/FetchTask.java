package com.sqbot.task;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.sqbot.SqBotMod;
import com.sqbot.bot.Bot;
import com.sqbot.bot.BotRegistry;
import com.sqbot.bot.FakePlayers;
import com.sqbot.bot.WalkPath;
import com.sqbot.config.BindingStore;
import com.sqbot.container.ContainerScanner;
import com.sqbot.container.ContainerTaker;
import com.sqbot.item.ItemStacks;
import com.sqbot.item.PackingRules;
import com.sqbot.item.ShulkerBoxes;
import com.sqbot.region.RegionStore;
import com.sqbot.util.Text;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;

/**
 * 单个玩家的拾取任务（一条指令可以包含多种物品，按书写顺序逐种取）。
 *
 * <p>流程：扫描区域 → 排序箱子 → 拾取假人走到箱子旁 → 模拟开箱 → 直接读取容器取货
 * → 装盒 → 转移给 Carpet 出货假人 → 出货假人满就下线换下一个
 * → 全部完成发消息，最后一个假人延时 3 秒下线。</p>
 */
public final class FetchTask {
	private enum Phase {
		TRAVEL,
		OPENING,
		TAKING,
		FINISHING
	}

	private final MinecraftServer server;
	private final UUID requesterId;
	private final String requesterName;
	/**
	 * 任务实际执行的维度：跟着拾取假人走（它在主世界就在主世界取货），
	 * 发起任务的玩家在哪个维度都无所谓——以前要求玩家和假人同维度，玩家去皮界就发不了任务。
	 */
	private ServerLevel level;
	/** 这条任务要取的全部物品，按玩家书写的顺序依次执行。 */
	private final List<FetchRequest> requests;
	/** 已经成功取完的物品结果；全部结束后用于汇总提示。 */
	private final List<ItemResult> results = new ArrayList<>();
	/** 当前取到第几种物品（0 起）。 */
	private int requestIndex;
	private Item item;
	private String itemLabel;
	private int needTotal;
	private boolean packMode;
	/** 当前物品在区域里完全没找到/没有可站位置时的详细说明，用于缺货提示。 */
	private String shortfallReason;
	/** 这条任务里真正用过、收过货的出货假人名字（按顺序去重），最后提示货在哪些假人身上。 */
	private final Set<String> usedCargoNames = new LinkedHashSet<>();
	/** 之前每 tick 最多检查几个容器槽位，决定开箱取货的节奏（1 = 一 tick 一格）。 */
	private static final int SLOTS_PER_TICK = 1;
	/** 每个区域扫描前最多强制加载多少个区块，超过就不强行加载。 */
	private static final int MAX_CHUNKS_TO_LOAD = 1024;
	/** 每 tick 最多往出货假人身上搬几格。 */
	private static final int TRANSFER_SLOTS_PER_TICK = 4;
	/** 出货假人名字最多尝试 20 个：bot1…bot20，或绑定名 sf、sf1…sf19。 */
	private static final int MAX_CARGO_NAMES = 20;
	/** 出货假人必须离 sqbot 在这个距离内才允许移交物品（格）。 */
	private static final double CARGO_NEAR_DISTANCE = 5.0D;
	private final String cargoBase = "bot";
	/** 取货固定由常驻拾取假人 sqbot 完成。 */
	private final String pickerName = BotRegistry.SQBOT;
	/** 玩家绑定的专属出货假人；没绑定就是 null，用 bot1、bot2……。 */
	private final String boundCargo;
	private int slotCursor;
	private int boxTaken;
	/** 拾取假人背包里有上次任务残留时，先把它们塞给出货假人，不删物品。 */
	private boolean flushLeftovers;
	/** 已经装进潜影盒的物品数量 / 用到的盒子数。 */
	private int packedItems;
	private int packedBoxes;
	/** 装盒模式下仓库里没有空潜影盒时，只提示一次。 */
	private boolean boxShortageWarned;
	private final long startedAt = System.currentTimeMillis();

	private final List<BlockPos> boxes = new ArrayList<>();
	private int cursor;
	private int gotTotal;
	/** 出货假人候选序号：绑定模式 0=绑定名、1=绑定名1…；未绑定模式 0=bot1、1=bot2…。 */
	private int cargoSeq;
	private String cargoName;
	private int cargoWait;
	/** 召唤出货假人时要求它出现的位置；登录后位置对得上，才认它是模组自己召唤的那一只。 */
	private Vec3 cargoSpawnPos;
	private int pickerWait;
	private boolean pendingTransfer;
	private int rotateCount;
	private Phase phase = Phase.TRAVEL;
	private int waitTicks;
	/** 拾取假人悬空时等它落地已累计的 tick（最长等 200 tick，避免在梯子/水里等永远“悬空”的情况卡死）。 */
	private int landingWaitTicks;
	private int finishTicks = -1;
	/** 因为周围没有可站的位置 / 走不到而跳过的箱子数。 */
	private int skippedBoxes;
	/** 当前箱子的候选站位（按优先级排序）以及正在尝试的下标。 */
	private List<BlockPos> standCandidates = new ArrayList<>();
	private int standIndex = -1;
	private boolean done;
	private boolean cancelled;

	public FetchTask(MinecraftServer server, ServerPlayer requester, ServerLevel level, Item item, String itemLabel, int needTotal) {
		this(server, requester, level, List.of(new FetchRequest(item, itemLabel, needTotal)));
	}

	public FetchTask(MinecraftServer server, ServerPlayer requester, ServerLevel level, List<FetchRequest> requests) {
		this(server, requester.getUUID(), requester.getScoreboardName(), level, requests);
	}

	public FetchTask(MinecraftServer server, UUID requesterId, String requesterName, ServerLevel level, Item item,
			String itemLabel, int needTotal) {
		this(server, requesterId, requesterName, level, List.of(new FetchRequest(item, itemLabel, needTotal)));
	}

	public FetchTask(MinecraftServer server, UUID requesterId, String requesterName, ServerLevel level,
			List<FetchRequest> requests) {
		if (requests == null || requests.isEmpty()) {
			throw new IllegalArgumentException("至少需要一种物品");
		}
		this.server = server;
		this.requesterId = requesterId;
		this.requesterName = requesterName;
		this.level = level;
		this.requests = List.copyOf(requests);
		this.boundCargo = BindingStore.cargoOf(requesterId);
		prepareRequest(0);
	}

	/**
	 * 切到第 {@code index} 种物品并清掉上一种物品的拾取现场状态。
	 * 出货假人的选择状态（cargoName / cargoSeq）、拾取假人、已用盒子等跨物品状态**不重置**，
	 * 所以一条多物品指令只会用一个出货假人连续收货，装满才顺延下一个名字。
	 */
	private void prepareRequest(int index) {
		FetchRequest request = requests.get(index);
		this.requestIndex = index;
		this.item = request.item();
		this.itemLabel = request.label();
		this.needTotal = request.amount();
		// 目标本身就是潜影盒时没有“装盒”可言（盒子不能再装进盒子），只按个数取空盒
		this.packMode = item != null && !ShulkerBoxes.isShulkerBoxItem(item) && PackingRules.shouldPack(needTotal, item);
		shortfallReason = null;
		boxes.clear();
		cursor = 0;
		gotTotal = 0;
		slotCursor = 0;
		boxTaken = 0;
		skippedBoxes = 0;
		packedItems = 0;
		packedBoxes = 0;
		boxShortageWarned = false;
		phase = Phase.TRAVEL;
		waitTicks = 0;
		landingWaitTicks = 0;
		standCandidates = new ArrayList<>();
		standIndex = -1;
		pendingTransfer = false;
	}

	public UUID requesterId() {
		return requesterId;
	}

	public String requesterName() {
		return requesterName;
	}

	public boolean isDone() {
		return done;
	}

	public Item item() {
		return item;
	}

	public int needTotal() {
		return needTotal;
	}

	public int gotTotal() {
		return gotTotal;
	}

	public boolean packMode() {
		return packMode;
	}

	/**
	 * 本任务使用的拾取假人：优先玩家绑定的专属假人，没绑定就是 sqbot。
	 */
	private Bot picker() {
		return BotRegistry.get(pickerName);
	}

	/**
	 * 拾取假人的召唤位置（只在它不在线时使用）：
	 * 发起任务的人就在这个维度时，优先召在发起者附近的可站立位置（脚下、头顶、或正下方最多 64 格的地面），
	 * 让它从玩家身边走过去，而不是直接出现在箱子旁；
	 * 只有发起者不在这个维度（或控制台任务）才退回到箱子旁。
	 */
	private Vec3 pickerSpawnPoint() {
		ServerPlayer requester = server.getPlayerList().getPlayer(requesterId);
		if (requester != null && requester.level() == level) {
			BlockPos stand = WalkPath.standCellAt(level, requester.blockPosition(), 64, 3);
			if (stand != null) {
				double feet = WalkPath.standFeetY(level, stand);
				if (!Double.isNaN(feet)) {
					return new Vec3(stand.getX() + 0.5D, feet, stand.getZ() + 0.5D);
				}
			}
			return requester.position();
		}
		return boxSideSpawnPoint();
	}

	/** 发起者不在这个维度（或控制台任务）时的兜底：召在第一个有合格站位的箱子旁。 */
	private Vec3 boxSideSpawnPoint() {
		for (BlockPos box : boxes) {
			List<BlockPos> candidates = Bot.standCandidatesNear(level, box, Vec3.atCenterOf(box));
			if (!candidates.isEmpty()) {
				BlockPos stand = candidates.get(0);
				double standFeetY = WalkPath.standFeetY(level, stand);
				if (Double.isNaN(standFeetY)) {
					continue;
				}
				return new Vec3(stand.getX() + 0.5D, standFeetY, stand.getZ() + 0.5D);
			}
		}
		return boxes.isEmpty() ? Vec3.atCenterOf(BlockPos.ZERO.above(64))
				: Vec3.atBottomCenterOf(boxes.get(0)).add(0.0D, 1.0D, 0.0D);
	}

	// ------------------------------------------------------------------
	// 启动
	// ------------------------------------------------------------------

	public void start() {
		if (cancelled) {
			done = true;
			return;
		}
		if (!resolveWorkLevel()) {
			return;
		}
		if (!FakePlayers.available(server)) {
			fail("服务端没有 Carpet（缺少 /player 指令），无法召唤假人，任务终止");
			return;
		}

		// 逐种找当前真正有箱子且能站人的物品；完全没找到/够不到的物品先记为缺货，继续后面的物品。
		while (true) {
			scan();
			if (done) {
				return;
			}
			if (boxes.isEmpty()) {
				finishUnavailableRequest();
				if (!advanceRequest()) {
					finishAllRequests();
					return;
				}
				continue;
			}
			if (!anyStandCandidate()) {
				shortfallReason = "区域内找到 " + boxes.size() + " 个 " + Text.green(itemLabel)
						+ " 的目标容器，但它们周围没有能站人的位置（被方块/其它箱子围死）";
				finishUnavailableRequest();
				if (!advanceRequest()) {
					finishAllRequests();
					return;
				}
				continue;
			}
			break;
		}

		Bot picker = picker();
		ServerPlayer requester = server.getPlayerList().getPlayer(requesterId);
		if (picker != null) {
			// 新任务开始：如果 sqbot 正在走回初始召唤点，先停下回程（之后 TRAVEL 会设置新的目标）
			picker.stopMoving();
			picker.setCurrentBox(null);
			if (!picker.isEmpty()) {
				flushLeftovers = true;
				SqBotMod.LOGGER.warn("[sq] {} 背包里有上次任务残留的物品，先塞给出货假人", pickerName);
			}
		} else {
			BotRegistry.quietPending(pickerName);
			if (!BotRegistry.isPending(pickerName)) {
				// 任务触发的自动召唤：不要在聊天里刷“假人已上线”，只写日志；玩家只看到提交提示和最终汇总
				BotRegistry.requestQuiet(pickerName, level, pickerSpawnPoint(), requester);
				message(requesterName + " 拾取假人【" + pickerName + "】不在线，正在用 Carpet 召唤它");
			}
			pickerWait = 60;
		}

		// 出货假人不在这里召唤：残留物品也先留在 sqbot 背包里，等这次真正取到物品、
		// 需要往外倒的时候再和刚取到的货一起移交（1.2.36 起不再在任务开始时空背包召唤出货假人）。
	}

	private boolean anyStandCandidate() {
		for (BlockPos box : boxes) {
			if (!Bot.standCandidatesNear(level, box, Vec3.atCenterOf(box)).isEmpty()) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 决定这次任务在哪个维度干活：
	 * <ol>
	 *   <li>拾取假人已经在线 → 就跟着它所在的维度（它常驻主世界，玩家在别处也照样能下单）；</li>
	 *   <li>拾取假人没在线 → 先用发起者所在维度（那里圈了区域的话），否则用第一个圈过区域的维度。</li>
	 * </ol>
	 * 选定的维度里必须圈过区域，否则直接报错。
	 */
	private boolean resolveWorkLevel() {
		Bot picker = picker();
		ServerLevel working = null;
		if (picker != null) {
			working = picker.level();
		}
		if (working == null) {
			ServerLevel requesterLevel = null;
			ServerPlayer requester = server.getPlayerList().getPlayer(requesterId);
			if (requester != null) {
				requesterLevel = requester.level();
			}
			if (requesterLevel != null && !RegionStore.inDimension(dimensionOf(requesterLevel)).isEmpty()) {
				working = requesterLevel;
			} else {
				for (ServerLevel candidate : server.getAllLevels()) {
					if (!RegionStore.inDimension(dimensionOf(candidate)).isEmpty()) {
						working = candidate;
						break;
					}
				}
			}
		}
		if (working == null) {
			fail("没有圈选过拾取区域的维度，先用 /sq qx 圈一个，任务终止");
			return false;
		}
		if (RegionStore.inDimension(dimensionOf(working)).isEmpty()) {
			fail("拾取假人所在的维度（" + dimensionOf(working) + "）还没有圈选拾取区域，任务终止");
			return false;
		}
		this.level = working;
		ServerPlayer requester = server.getPlayerList().getPlayer(requesterId);
		if (requester != null && requester.level() != working) {
			message(requesterName + " 你在 " + dimensionOf(requester.level()) + "，拾取假人在 " + dimensionOf(working)
					+ "，任务会在拾取假人那边执行");
		}
		return true;
	}

	private static String dimensionOf(ServerLevel level) {
		return level.dimension().identifier().toString();
	}

	private void scan() {
		long startedAt = System.nanoTime();
		shortfallReason = null;
		if (item == null) {
			// 指令里写了无法识别的物品名：不扫描，按“完全没有”记 0 个，交给后面的缺货汇总提示（红色）
			shortfallReason = "未知物品：" + Text.green(itemLabel);
			SqBotMod.LOGGER.info("[sq] {}", Text.plain(shortfallReason));
			return;
		}

		// 先按区域把区块加载起来，再去扫，避免“远处仓库没人、区块没加载 → 一个容器都扫不到”
		java.util.Set<BlockPos> candidates = new java.util.LinkedHashSet<>();
		List<com.sqbot.region.WarehouseRegion> regions = com.sqbot.region.RegionStore
				.inDimension(level.dimension().identifier().toString());
		if (regions.isEmpty()) {
			fail("当前维度还没有圈选拾取区域，先用 /sq qx 圈一个，任务终止");
			return;
		}
		for (int i = 0; i < regions.size(); i++) {
			com.sqbot.region.WarehouseRegion region = regions.get(i);
			int[] prep = ContainerScanner.prepare(level, region, MAX_CHUNKS_TO_LOAD);
			if (prep[1] < 0) {
				SqBotMod.LOGGER.warn("[sq] 区域 #{} {} 覆盖 {} 个区块，超过上限 {}，不强制加载，只扫已加载的部分",
						i + 1, region.describe(), prep[0], MAX_CHUNKS_TO_LOAD);
			}
			List<BlockPos> inRegion = ContainerScanner.scanRegion(level, region);
			SqBotMod.LOGGER.info("[sq] 区域 #{} {}：候选容器 {} 个", i + 1, region.describe(), inRegion.size());
			candidates.addAll(inRegion);
		}

		int estimated = 0;
		int emptyBoxes = 0;
		boolean targetIsShulker = ShulkerBoxes.isShulkerBoxItem(item);
		// 装盒时"去哪儿拿空盒"：含空潜影盒的容器，按够用的数量收进来，取货前先去补齐
		List<BlockPos> boxSources = new ArrayList<>();
		int boxesNeeded = packMode ? (int) Math.ceil(needTotal / (double) ShulkerBoxes.capacity(item)) : 0;

		for (BlockPos pos : candidates) {
			BlockEntity blockEntity = level.getBlockEntity(pos);
			if (!(blockEntity instanceof Container container)) {
				continue;
			}
			int count = ItemStacks.countWithShulkers(container, item);
			if (count > 0) {
				boxes.add(pos);
				estimated += count;
			}
			if (packMode && emptyBoxes < boxesNeeded) {
				for (int slot = 0; slot < container.getContainerSize(); slot++) {
					ItemStack stack = container.getItem(slot);
					if (ShulkerBoxes.isShulkerBox(stack) && ShulkerBoxes.isEmpty(stack)) {
						emptyBoxes += stack.getCount();
						if (!boxSources.contains(pos)) {
							boxSources.add(pos);
						}
						if (emptyBoxes >= boxesNeeded) {
							break;
						}
					}
				}
			}
		}

		if (packMode) {
			SqBotMod.LOGGER.info("[sq] 装盒模式：区域里找到空潜影盒 {} 个", emptyBoxes);
			if (emptyBoxes == 0) {
				boxShortageWarned = true;
				message(requesterName + " 装盒模式：区域里一个空潜影盒都没有，货只能散装倒给出货假人（想装盒就往仓库里放几个空潜影盒）");
			}
		}
		if (targetIsShulker) {
			SqBotMod.LOGGER.info("[sq] 目标物品是潜影盒：只统计/拿取空的同类潜影盒，装有物品的盒子不动，也不启用装盒模式");
		}

		long millis = (System.nanoTime() - startedAt) / 1_000_000L;
		boolean insufficient = boxes.isEmpty() || estimated < needTotal;

		int ignoredContainers = 0;
		int ignoredItems = 0;
		if (insufficient) {
			// 数量不够时顺手统计一下被白名单跳过的容器，把失败原因说清楚
			int[] ignored = ContainerScanner.countIgnored(level, item);
			ignoredContainers = ignored[0];
			ignoredItems = ignored[1];
		}

		SqBotMod.LOGGER.info("[sq] 扫描完成：候选容器 " + candidates.size() + " 个，含目标物品 " + boxes.size()
				+ " 个，预计 " + estimated + " 个，耗时 " + millis + " ms"
				+ (insufficient ? "；另有 " + ignoredContainers + " 个非白名单容器（漏斗/发射器/投掷器/熔炉等）里有 "
						+ ignoredItems + " 个目标物品，未计入" : ""));

		if (boxes.isEmpty()) {
			if (ignoredItems > 0) {
				shortfallReason = "区域内箱子/木桶/潜影盒里没有 " + Text.green(itemLabel) + "，但另外 " + ignoredContainers
						+ " 个被跳过的容器（漏斗、发射器、投掷器、熔炉等）里有 " + Text.green(ignoredItems + " 个")
						+ "；这些容器不在白名单里，要取的话得先让管理员放开";
			} else if (targetIsShulker) {
				shortfallReason = "区域内没有找到空的 " + Text.green(itemLabel) + "（装有物品的潜影盒不会被取走）";
			} else {
				shortfallReason = "区域内没有找到 " + Text.green(itemLabel);
			}
			SqBotMod.LOGGER.info("[sq] {}", Text.plain(shortfallReason));
			return;
		}
		if (estimated < needTotal) {
			SqBotMod.LOGGER.info("[sq] 区域内 {} 预计只有 {} 个（需要 {} 个），将先取现有的，最后按实际取得数量报告缺货",
					itemLabel, estimated, needTotal);
			message(requesterName + " 区域内 " + Text.green(itemLabel) + " 预计只有 " + Text.green(estimated + " 个")
					+ "（需要 " + needTotal + " 个，缺 " + Text.green((needTotal - estimated) + " 个") + "），先取现有的");
		}

		Bot picker = picker();
		Vec3 base = picker != null ? picker.position() : Vec3.atCenterOf(boxes.get(0));
		boxes.sort(Comparator.comparingDouble(pos -> base.distanceToSqr(Vec3.atCenterOf(pos))));

		// 装盒模式：先去含空潜影盒的容器把盒子拿到手，再按顺序取货。
		// 这些容器可能一件目标物品都没有（空盒单独存放），不排到前面就永远走不到，等于一盒都装不成。
		if (packMode && !boxSources.isEmpty()) {
			List<BlockPos> ordered = new ArrayList<>(boxSources);
			for (BlockPos pos : boxes) {
				if (!ordered.contains(pos)) {
					ordered.add(pos);
				}
			}
			boxes.clear();
			boxes.addAll(ordered);
			SqBotMod.LOGGER.info("[sq] 装盒模式：先去 {} 个容器补空潜影盒，再取货", boxSources.size());
		}
	}

	/**
	 * 当前要尝试的出货假人名字：绑定了专属假人时按 sf、sf1、sf2……顺延；
	 * 没绑定按 bot1、bot2……顺延。
	 */
	private String cargoCandidateName() {
		if (boundCargo != null) {
			return cargoSeq == 0 ? boundCargo : boundCargo + cargoSeq;
		}
		return cargoBase + (cargoSeq + 1);
	}

	/**
	 * 发起出货假人的召唤/切换（Carpet 延迟一个 tick 才真正登录，这里只发指令）。
	 *
	 * <p>只复用模组自己召唤、并且还有空位的出货假人（里面已有旧物品也继续用；距离不限）；
	 * 玩家自己召唤的同名假人一律不碰。当前假人再也放不进物品时才顺延到下一个名字
	 * （sf→sf1→…、bot1→bot2→…）。</p>
	 */
	private boolean requestCargo() {
		Bot picker = picker();
		while (cargoSeq < MAX_CARGO_NAMES) {
			String candidate = cargoCandidateName();
			ServerPlayer existing = FakePlayers.find(server, candidate);
			if (existing != null) {
				boolean owned = FakePlayers.isOwned(existing);
				if (owned && FakePlayers.hasRoomFor(existing, item)) {
					// 模组自己召唤的出货假人还有空位（里面已有旧物品也行、离 sqbot 多远都行）：直接接着装
					this.cargoName = candidate;
					this.cargoWait = 1;
					SqBotMod.LOGGER.info("出货假人【{}】是模组召唤的且还有空位，直接复用（原有物品：{}）", candidate,
							FakePlayers.mainEmpty(existing) ? "无" : "有");
					return true;
				}
				SqBotMod.LOGGER.warn("[sq] 出货假人名字 {} 不可用（{}），不踢它，顺延到下一个名字", candidate,
						owned ? "模组召唤且已经没有空位" : "玩家自己召唤的假人");
				message(requesterName + " 出货假人【" + candidate + "】"
						+ (owned ? "已经满了" : "是你自己召唤的假人") + "，不占用它，换个名字继续装");
				cargoSeq++;
				cargoName = null;
				continue;
			}

			Vec3 spawn = cargoSpawnPoint(picker);
			this.cargoName = candidate;
			this.cargoWait = 60;
			this.cargoSpawnPos = spawn;
			FakePlayers.request(server, level, candidate, spawn);
			SqBotMod.LOGGER.info("已请求召唤出货假人 {}，位置 {}", candidate, spawn);
			if (gotTotal <= 0) {
				message(requesterName + " 先召唤出货假人【" + candidate + "】，把拾取假人背包里的东西倒出来");
			} else {
				message(requesterName + " 已取出 " + Text.green(gotTotal + " 个 " + itemLabel) + "，现在召唤出货假人【"
						+ candidate + "】来收货");
			}
			return true;
		}
		fail("连续 " + MAX_CARGO_NAMES + " 个出货假人名字都不可用（被玩家自己的假人占用、已经满了或存着旧货），任务终止");
		return false;
	}

	/** 出货假人在 sqbot 旁边的落脚点：优先同层相邻的能站格，其次 sqbot 自己所在格。 */
	private Vec3 cargoSpawnPoint(Bot picker) {
		if (picker == null) {
			return Vec3.atCenterOf(boxes.get(0)).add(1.0D, 0.0D, 0.0D);
		}
		BlockPos base = picker.player().blockPosition();
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		for (Direction direction : Direction.Plane.HORIZONTAL) {
			BlockPos cell = base.relative(direction);
			double feet = WalkPath.standFeetY(level, cell);
			if (Double.isNaN(feet)) {
				continue;
			}
			double dist = picker.position().distanceToSqr(cell.getX() + 0.5D, feet, cell.getZ() + 0.5D);
			if (dist < bestDist) {
				bestDist = dist;
				best = cell;
			}
		}
		if (best == null) {
			double baseFeet = WalkPath.standFeetY(level, base);
			if (!Double.isNaN(baseFeet)) {
				return new Vec3(base.getX() + 0.5D, baseFeet, base.getZ() + 0.5D);
			}
			return picker.position().add(1.0D, 0.0D, 0.0D);
		}
		double feet = WalkPath.standFeetY(level, best);
		return new Vec3(best.getX() + 0.5D, feet, best.getZ() + 0.5D);
	}

	private ServerPlayer currentCargo() {
		if (cargoName == null) {
			return null;
		}
		ServerPlayer fake = FakePlayers.find(server, cargoName);
		return fake != null && !fake.isRemoved() ? fake : null;
	}

	// ------------------------------------------------------------------
	// 每 tick 推进
	// ------------------------------------------------------------------

	public void tick() {
		if (done) {
			return;
		}
		if (cancelled) {
			cleanup();
			return;
		}

		if (phase == Phase.FINISHING) {
			finishTicks--;
			if (finishTicks <= 0) {
				logoutCargo();
				done = true;
			}
			return;
		}

		if (pickerWait > 0) {
			Bot picker = picker();
			if (picker == null) {
				pickerWait--;
				if (pickerWait <= 0) {
					fail("拾取假人【" + pickerName + "】召唤超时，任务终止");
				}
				return;
			}
			pickerWait = 0;
			ServerLevel pickerLevel = picker.level();
			if (pickerLevel != level && !RegionStore.inDimension(dimensionOf(pickerLevel)).isEmpty()) {
				// 假人实际落在别的维度（比如玩家刚把它召唤到主世界），就跟着它走
				level = pickerLevel;
			}
			if (!picker.isEmpty()) {
				flushLeftovers = true;
				SqBotMod.LOGGER.warn("[sq] {} 背包里有上次任务残留的物品，先塞给出货假人", pickerName);
			}
			message(requesterName + " 拾取假人【" + pickerName + "】已上线，开始取货");
		}

		if (cargoWait > 0) {
			ServerPlayer fake = currentCargo();
			if (fake == null) {
				cargoWait--;
				if (cargoWait <= 0) {
					fail("出货假人【" + cargoName + "】召唤超时，任务终止");
				}
				return;
			}
			cargoWait = 0;
			if (!FakePlayers.isOwned(fake)) {
				// 刚召唤的假人要先确认它出现在模组要求的位置；同名但位置不符的，是玩家自己召的假人
				Vec3 expected = cargoSpawnPos;
				// 容差 8 格：模组召唤的假人可能因重力/落脚点偏移几格；玩家自己召的假人通常不会正好落在这里
				if (expected == null || fake.position().distanceToSqr(expected) > 64.0D) {
					SqBotMod.LOGGER.warn("[sq] 出货假人【{}】不是模组这次召唤出来的（在 {}，预期 {}），不碰它，顺延到下一个名字",
							cargoName, fake.position(), expected);
					message(requesterName + " 出货假人【" + cargoName + "】是别处来的同名假人，不碰它，换个名字继续装");
					cargoName = null;
					cargoSeq++;
					requestCargo();
					return;
				}
				FakePlayers.markOwned(fake);
			}
			// 模组自己的出货假人：清掉旧存档/玩家操作留下的 NoGravity/飞行状态，让它在空中会自然下坠
			FakePlayers.resetPhysics(fake);
			boolean hasOldGoods = !FakePlayers.mainEmpty(fake);
			if (!FakePlayers.hasRoomFor(fake, item)) {
				// 再也没有空位/堆叠空间：模组自己的假人正常下线（背包存档），换下一个名字
				FakePlayers.logout(server, fake);
				FakePlayers.forgetOwned(cargoName);
				SqBotMod.LOGGER.warn("[sq] 出货假人【{}】已经没有空位，正常下线换下一个名字", cargoName);
				message(requesterName + " 出货假人【" + cargoName + "】已经满了，换下一个名字继续装");
				cargoName = null;
				cargoSeq++;
				requestCargo();
				return;
			}
			// 只要还有空位就继续用这只假人（里面已有旧物品也继续接着装）
			usedCargoNames.add(cargoName);
			message(requesterName + " 出货假人【" + cargoName + "】已上线，开始收货"
					+ (hasOldGoods ? "（继续使用已有的物品）" : ""));
			SqBotMod.LOGGER.info("出货假人 {} 已上线（模组召唤；原有物品：{}；还有空位）", cargoName,
					hasOldGoods ? "有" : "无");
		}

		if (pendingTransfer) {
			Bot owner = picker();
			if (owner == null) {
				if (BotRegistry.SQBOT.equals(pickerName)) {
					fail("常驻拾取假人 sqbot 不存在了，任务终止");
				} else {
					fail("拾取假人【" + pickerName + "】不存在了，任务终止");
				}
				return;
			}
			if (!transferToCargo(owner)) {
				return;
			}
			pendingTransfer = false;
		}

		if (gotTotal >= needTotal) {
			complete();
			return;
		}

		if (cursor >= boxes.size()) {
			// 箱子都看完/跳过了但还没凑够：先把 sqbot 背包里已取到的货交给出货假人，再按实际取得数量结算缺货。
			Bot currentPicker = picker();
			if (currentPicker != null && hasCargoPayload(currentPicker, currentPicker.inventory())) {
				pendingTransfer = true;
				return;
			}
			complete();
			return;
		}

		Bot picker = picker();
		if (picker == null) {
			if (BotRegistry.SQBOT.equals(pickerName)) {
				fail("常驻拾取假人 sqbot 不存在了，任务终止");
			} else {
				fail("拾取假人【" + pickerName + "】不存在了，任务终止");
			}
			return;
		}

		BlockPos box = boxes.get(cursor);

		if (waitTicks > 0) {
			waitTicks--;
			if (waitTicks == 0) {
				beginTaking(picker, box);
			}
			return;
		}

		switch (phase) {
			case TRAVEL -> {
				if (box.equals(picker.currentBox())) {
					if (picker.moveFailed()) {
						if (!picker.isGrounded() && landingWaitTicks < 200) {
							// 在空中判定走不到（例如刚被召唤在半空）：先别跳过箱子，停掉旧目标让 Bot 受重力落地，
							// 落地后下一 tick 会重新从当前位置选站位
							landingWaitTicks++;
							picker.stopMoving();
							picker.setCurrentBox(null);
							return;
						}
						landingWaitTicks = 0;
						// 当前的站位真的走不过去：先试这个箱子的下一个候选站位，都不行再跳过这个箱子
						SqBotMod.LOGGER.warn("[sq] 拾取假人 {} 走到箱子 {} 的站位 {} 被挡住，尝试下一个候选站位",
								pickerName, box.toShortString(),
								standIndex >= 0 && standIndex < standCandidates.size()
										? standCandidates.get(standIndex).toShortString() : "?");
						picker.stopMoving();
						if (tryNextStand(picker, box)) {
							return;
						}
						SqBotMod.LOGGER.warn("[sq] 拾取假人 {} 走不到箱子 {}，跳过", pickerName, box.toShortString());
						skippedBoxes++;
						picker.setCurrentBox(null);
						cursor++;
						return;
					}
				} else {
					if (!picker.isGrounded() && landingWaitTicks < 200) {
						// 拾取假人还悬在空中（被召唤/驻留恢复在半空，或刚从高处掉下来）：先让 Bot 的重力把它落回地面，
						// 再选站位、再寻路。不要因为“起点悬空归不到可站立格”就直接跳过这个箱子。
						landingWaitTicks++;
						if (picker.moveTarget() != null) {
							picker.stopMoving();
						}
						return;
					}
					landingWaitTicks = 0;
					picker.stopMoving();
					picker.setCurrentBox(box);
					standCandidates = new ArrayList<>(Bot.standCandidatesNear(level, box, picker.position()));
					standIndex = -1;
					if (!tryNextStand(picker, box)) {
						// 这个箱子旁边没有能站的位置，或站位都走不到：跳过它，接着找下一个箱子
						SqBotMod.LOGGER.warn("[sq] 拾取假人 {} 无法到达箱子 {}（没有可站且可达的位置），跳过", pickerName,
								box.toShortString());
						skippedBoxes++;
						picker.setCurrentBox(null);
						cursor++;
						return;
					}
				}
				if (picker.arrived()) {
					picker.faceTowards(Vec3.atCenterOf(box));
					picker.openContainerAt(box);
					phase = Phase.OPENING;
					waitTicks = 8;
				}
			}
			case OPENING -> {
				// 等待开盖动画，由 waitTicks 推进
			}
			case TAKING -> takeNextStep(picker, box);
			default -> {
			}
		}
	}

	/**
	 * 从 {@code standIndex + 1} 开始，挑下一个「从假人当前位置真的走得到」的候选站位并设为移动目标。
	 * 找不到返回 {@code false}（这个箱子跳过），绝不返回站不进去的格子。
	 */
	private boolean tryNextStand(Bot picker, BlockPos box) {
		if (standCandidates.isEmpty()) {
			SqBotMod.LOGGER.warn("[sq] 箱子 {} 周围没有合格站位（被方块/其它箱子围死，或箱子被上方方块挡住）：{}",
					box.toShortString(), describeStandCells(box));
			return false;
		}
		BlockPos start = picker.player().blockPosition();
		BlockPos startCell = WalkPath.standCellAt(level, start);
		if (startCell == null) {
			SqBotMod.LOGGER.warn("[sq] 拾取假人当前格 {}（脚高 {}）归不到可站立格上，无法寻路", start.toShortString(),
					picker.position().y);
			return false;
		}
		for (int i = standIndex + 1; i < standCandidates.size(); i++) {
			BlockPos candidate = standCandidates.get(i);
			if (WalkPath.find(level, start, candidate, WalkPath.DEFAULT_MAX_NODES) != null) {
				standIndex = i;
				picker.setMoveTarget(candidate);
				SqBotMod.LOGGER.info("[sq] 拾取假人 {} 前往第 {}/{} 个箱子 {}，站位 {}{}", pickerName, cursor + 1,
						boxes.size(), box.toShortString(), candidate.toShortString(),
						i > 0 ? "（第 " + (i + 1) + " 个候选站位）" : "");
				return true;
			}
		}
		SqBotMod.LOGGER.warn("[sq] 箱子 {} 有 {} 个候选站位，但从 {}（格 {}）都走不到（距离/高度超出寻路范围或被隔开），距离 {} 格",
				box.toShortString(), standCandidates.size(), picker.position(), startCell.toShortString(),
				String.format("%.1f", Math.sqrt(picker.position().distanceToSqr(Vec3.atCenterOf(box)))));
		return false;
	}

	/** 选位失败时的现场描述：箱子上方方块 + 同层四邻各是什么方块、能不能站。 */
	private String describeStandCells(BlockPos box) {
		StringBuilder text = new StringBuilder("箱子上方=")
				.append(level.getBlockState(box.above()).getBlock().getName().getString());
		for (Direction direction : Direction.Plane.HORIZONTAL) {
			BlockPos cell = box.relative(direction);
			double feet = WalkPath.standFeetY(level, cell);
			text.append("；").append(direction.getName()).append(" ").append(cell.toShortString()).append("=")
					.append(level.getBlockState(cell).getBlock().getName().getString())
					.append(Double.isNaN(feet) ? " 站不了" : String.format(" 可站(脚高%.2f)", feet));
		}
		return text.toString();
	}

	/**
	 * 开箱后的取货：每 tick 只推进一个槽位，游戏里能看到逐格往外搬，而不是瞬间搬空。
	 */
	private void beginTaking(Bot picker, BlockPos box) {
		slotCursor = 0;
		boxTaken = 0;
		phase = Phase.TAKING;
		BlockEntity blockEntity = level.getBlockEntity(box);
		boolean hasTarget = blockEntity instanceof Container container
				&& ItemStacks.countWithShulkers(container, item) > 0;
		if (hasTarget) {
			SqBotMod.LOGGER.info("[sq] 已打开箱子 {}，开始逐格取货", box.toShortString());
		} else {
			SqBotMod.LOGGER.info("[sq] 已打开箱子 {}，这一箱没有 {}，只补空潜影盒", box.toShortString(), itemLabel);
		}
	}

	/** 取货主循环：每 tick 推进一个槽位。 */
	private void takeNextStep(Bot picker, BlockPos box) {
		if (gotTotal >= needTotal) {
			finishBox(picker);
			return;
		}
		int need = needTotal - gotTotal;
		ContainerTaker.Result result = ContainerTaker.takeStep(level, box, item, need, picker.inventory(),
				packMode, slotCursor, SLOTS_PER_TICK);
		gotTotal += result.taken;
		boxTaken += result.taken;
		slotCursor = result.nextSlot;

		if (result.finished) {
			finishBox(picker);
			return;
		}
		if (result.taken <= 0) {
			if (!result.blocked) {
				// 这一格是空的或者是别的物品：正常跳过，下一 tick 继续，别误判成"背包塞不下"
				return;
			}
			// 真的塞不进去了：先把散件装盒，再看看背包里是不是有上次任务的东西挡着
			packIntoBoxes(picker);
			if (picker.isEmpty()) {
				fail("拾取假人【" + pickerName + "】背包已满，装不进 " + Text.green(itemLabel) + "，任务终止");
				return;
			}
			if (ItemStacks.countWithShulkers(picker.inventory(), item) <= 0) {
				// 背包里全是别的杂物，整包倒给出货假人再继续
				flushLeftovers = true;
				message(requesterName + " 拾取假人背包里没有空位，先把背包里的东西倒给出货假人再继续");
			}
			pendingTransfer = true;
		}
	}

	private void finishBox(Bot picker) {
		BlockPos box = boxes.get(cursor);
		SqBotMod.LOGGER.info("[sq] 箱子 {} 共取出 {} 个 {}（累计 {}/{}）", box.toShortString(), boxTaken, itemLabel,
				gotTotal, needTotal);
		picker.closeContainer();
		cursor++;
		slotCursor = 0;
		phase = Phase.TRAVEL;
		picker.stopMoving();
		picker.setCurrentBox(null);
		packIntoBoxes(picker);
		// 不再每取完一个箱子就倒给出货假人：货留在拾取假人背包里才能继续攒成一整盒，
		// 只有背包快满、或者这是最后一个箱子 / 已经取够，才真正倒货
		if (shouldDump(picker)) {
			pendingTransfer = true;
		}
	}

	/** 拾取假人现在该不该把货倒给出货假人。 */
	private boolean shouldDump(Bot picker) {
		if (gotTotal >= needTotal || cursor >= boxes.size()) {
			return true;
		}
		Container inventory = picker.inventory();
		int free = 0;
		for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
			if (inventory.getItem(slot).isEmpty()) {
				free++;
			}
		}
		return free <= 2;
	}

	// ------------------------------------------------------------------
	// 装盒 / 转移
	// ------------------------------------------------------------------

	/**
	 * 把拾取假人背包里的散件目标物品装进空潜影盒。
	 *
	 * <p>这里**不再**要求散件先占满 10 格：仓库里货物分散时（一个箱子只取到几个），
	 * 每取完一个箱子时背包里的散件都凑不满 10 格，旧逻辑会一直跳过，
	 * 结果 700 个也一盒都不装。现在只要有散件、背包里又有空潜影盒，就顺手装进去。</p>
	 *
	 * @return 本次装进盒子的物品数量
	 */
	private int packIntoBoxes(Bot picker) {
		if (!packMode) {
			return 0;
		}
		Container inventory = picker.inventory();
		int loose = ItemStacks.countPlain(inventory, item);
		if (loose <= 0) {
			return 0;
		}
		if (findOpenBox(inventory) < 0 && !ShulkerBoxes.hasEmptyBox(inventory)) {
			// 空盒在别的箱子里、这一箱还没去拿：静默跳过，不打扰玩家（区域里有没有空盒，扫描时已经报过）
			return 0;
		}

		List<ItemStack> pending = new ArrayList<>();
		for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
			ItemStack stack = inventory.getItem(slot);
			if (stack.isEmpty() || stack.getItem() != item) {
				continue;
			}
			pending.add(stack.copy());
			inventory.setItem(slot, ItemStack.EMPTY);
		}
		if (pending.isEmpty()) {
			return 0;
		}

		int capacity = ShulkerBoxes.capacity(item);
		int packed = 0;
		while (!pending.isEmpty()) {
			// 先接着装「已经装了货但没装满」的盒子：仓库分散时每个箱子都开新盒，会攒一堆半盒
			ItemStack box = takeOpenBox(inventory);
			if (box.isEmpty()) {
				// 服务器开了潜影盒堆叠时，一格空盒是 N 个：每次只拆 1 个出来装，
				// 否则往整堆里装会把 N 个盒一起「装满」，物品凭空变多。
				box = ShulkerBoxes.takeOneEmptyBox(inventory);
			}
			if (box.isEmpty()) {
				break;
			}
			int boxBefore = ShulkerBoxes.countItem(box, item);
			for (Iterator<ItemStack> iterator = pending.iterator(); iterator.hasNext(); ) {
				ItemStack stack = iterator.next();
				int moved = ShulkerBoxes.insertItem(box, item, stack.getCount());
				if (moved > 0) {
					stack.shrink(moved);
					packed += moved;
				}
				if (stack.isEmpty()) {
					iterator.remove();
				}
				if (ShulkerBoxes.countItem(box, item) >= capacity) {
					break;
				}
			}
			boolean newBox = boxBefore == 0 && ShulkerBoxes.countItem(box, item) > 0;
			if (newBox) {
				packedBoxes++;
			}
			// 装过货的盒子和空盒内容不同，占单独一格；正常情况下散件腾出的空槽一定放得下
			if (ItemStacks.insert(inventory, box) <= 0) {
				List<ItemStack> back = ShulkerBoxes.extractStacks(box, item, ShulkerBoxes.countItem(box, item));
				for (ItemStack one : back) {
					packed -= one.getCount();
					pending.add(one);
				}
				if (newBox) {
					packedBoxes--;
				}
				break;
			}
		}

		for (ItemStack stack : pending) {
			ItemStacks.insert(inventory, stack);
		}
		inventory.setChanged();
		if (packed > 0) {
			packedItems += packed;
			SqBotMod.LOGGER.info("[sq] 已把 {} 个 {} 装进潜影盒（累计装盒 {} 个，用到 {} 个盒）", packed, itemLabel,
					packedItems, packedBoxes);
		}
		return packed;
	}

	/**
	 * 背包里「只装了本物品、但还没装满」的盒子所在槽位；没有就返回 -1。
	 * 堆叠成一堆的盒子不参与复用（一堆共用一份内容，动它会牵连整堆）。
	 */
	private int findOpenBox(Container inventory) {
		for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
			ItemStack stack = inventory.getItem(slot);
			if (!ShulkerBoxes.isShulkerBox(stack) || stack.getCount() != 1 || ShulkerBoxes.isEmpty(stack)) {
				continue;
			}
			int count = 0;
			boolean onlyTarget = true;
			for (ItemStack inside : ShulkerBoxes.contents(stack)) {
				if (inside.getItem() != item) {
					onlyTarget = false;
					break;
				}
				count += inside.getCount();
			}
			if (onlyTarget && count > 0 && count < ShulkerBoxes.capacity(item)) {
				return slot;
			}
		}
		return -1;
	}

	/** 把没装满的盒子从背包里取出来接着装；没有就返回空。 */
	private ItemStack takeOpenBox(Container inventory) {
		int slot = findOpenBox(inventory);
		if (slot < 0) {
			return ItemStack.EMPTY;
		}
		ItemStack box = inventory.getItem(slot);
		inventory.setItem(slot, ItemStack.EMPTY);
		return box;
	}

	/**
	 * 把拾取假人背包里的东西塞进当前出货假人。每 tick 最多搬几格，
	 * 假人还没上线、或已满需要换人时返回 false，等下一 tick 继续。
	 *
	 * @return true 表示拾取假人背包里已经没有要搬的东西了
	 */
	private boolean transferToCargo(Bot picker) {
		Container source = picker.inventory();
		if (!hasCargoPayload(picker, source)) {
			// 只有 sqbot 真正有物品可移交（从箱子里取到的东西，或倒残留时背包里的东西）才需要出货假人
			return true;
		}
		ServerPlayer cargo = currentCargo();
		if (cargo == null) {
			if (cargoName == null) {
				requestCargo();
			}
			return false;
		}
		if (!FakePlayers.isOwned(cargo)) {
			// 名字对上了但实体不是模组召唤的那只（例如玩家把同名假人重新召了出来）：绝不碰它
			SqBotMod.LOGGER.warn("[sq] 出货假人【{}】不是模组自己召唤的假人，不移交物品，顺延到下一个名字", cargoName);
			message(requesterName + " 出货假人【" + cargoName + "】已被玩家自己的假人占用，不碰它，换个名字继续装");
			cargoName = null;
			cargoSeq++;
			requestCargo();
			return false;
		}
		if (cargo.position().distanceToSqr(picker.position()) > CARGO_NEAR_DISTANCE * CARGO_NEAR_DISTANCE) {
			// 不能超远距离配货：把模组自己召唤的这只出货假人用同一名字重新召唤到 sqbot 旁边
			// （背包数据保留），等它上线后再移交；不换名字、不往远处塞物品。
			relocateCargoNearPicker(cargo);
			return false;
		}
		int budget = TRANSFER_SLOTS_PER_TICK;
		boolean hasMore = false;
		for (int slot = 0; slot < source.getContainerSize(); slot++) {
			ItemStack stack = source.getItem(slot);
			if (stack.isEmpty()) {
				continue;
			}
			boolean target = ItemStacks.isTarget(stack, item);
			boolean box = ShulkerBoxes.isShulkerBox(stack);
			// 空潜影盒留在拾取假人身上继续用来装箱，不跟着货一起给出货假人
			if (!flushLeftovers && !target && (!box || ShulkerBoxes.isEmpty(stack))) {
				continue;
			}
			if (budget <= 0) {
				hasMore = true;
				break;
			}

			int moved = FakePlayers.insertMain(cargo, stack);
			if (moved <= 0) {
				// 这个假人装满了，下线换下一个，物品留着下一 tick 再放
				rotateCargo();
				return false;
			}
			stack.shrink(moved);
			source.setItem(slot, stack.isEmpty() ? ItemStack.EMPTY : stack);
			budget--;
			if (!stack.isEmpty()) {
				hasMore = true;
				break;
			}
		}
		source.setChanged();
		if (!hasMore && flushLeftovers) {
			flushLeftovers = false;
			SqBotMod.LOGGER.info("[sq] 上次任务的残留物品已全部塞给 {}", cargoName);
		}
		return !hasMore;
	}

	/** sqbot 背包里有没有需要移交给出货假人的东西：目标物品、非空潜影盒，或倒残留模式下的任意物品。 */
	private boolean hasCargoPayload(Bot picker, Container source) {
		for (int slot = 0; slot < source.getContainerSize(); slot++) {
			ItemStack stack = source.getItem(slot);
			if (stack.isEmpty()) {
				continue;
			}
			boolean target = ItemStacks.isTarget(stack, item);
			boolean box = ShulkerBoxes.isShulkerBox(stack);
			if (flushLeftovers || target || (box && !ShulkerBoxes.isEmpty(stack))) {
				return true;
			}
		}
		return false;
	}

	/** 把模组自己的出货假人（同一个名字）重新召唤到 sqbot 旁边，背包随 playerdata 保留。 */
	private void relocateCargoNearPicker(ServerPlayer cargo) {
		Bot picker = picker();
		if (picker == null || cargoName == null) {
			return;
		}
		String name = cargoName;
		double distance = Math.sqrt(cargo.position().distanceToSqr(picker.position()));
		SqBotMod.LOGGER.info("[sq] 出货假人【{}】离 sqbot 有 {} 格（超过 {} 格），不远程移交；重新召唤到 sqbot 旁边再放入",
				name, String.format("%.1f", distance), String.format("%.1f", CARGO_NEAR_DISTANCE));
		message(requesterName + " 出货假人【" + name + "】离 sqbot 太远，不能远程配货；先把它召到 sqbot 旁边（背包保留）再继续装");
		FakePlayers.logout(server, cargo);
		FakePlayers.forgetOwned(name);
		Vec3 spawn = cargoSpawnPoint(picker);
		cargoSpawnPos = spawn;
		cargoWait = 60;
		FakePlayers.request(server, level, name, spawn);
	}

	private boolean rotateCargo() {
		if (++rotateCount > 200) {
			fail("出货假人已连续装满 200 个仍未把物品放下，任务终止");
			return false;
		}
		logoutCargo();
		cargoSeq++;
		return requestCargo();
	}

	private void logoutCargo() {
		if (cargoName == null) {
			return;
		}
		ServerPlayer fake = FakePlayers.find(server, cargoName);
		if (fake != null && FakePlayers.isOwned(fake)) {
			FakePlayers.logout(server, fake);
			SqBotMod.LOGGER.info("出货假人 {} 已下线", cargoName);
		} else if (fake != null) {
			SqBotMod.LOGGER.warn("[sq] 出货假人【{}】不是模组自己召唤的假人，不下线它", cargoName);
		}
		FakePlayers.forgetOwned(cargoName);
		cargoName = null;
	}

	// ------------------------------------------------------------------
	// 结束
	// ------------------------------------------------------------------

	private void complete() {
		Bot picker = picker();
		if (picker != null) {
			picker.closeContainer();
			picker.stopMoving();
			picker.setCurrentBox(null);
		}

		finishCurrentRequest();

		// 当前物品已经取够，或者箱子用完只能取到这么多：接着处理后面的物品。
		// 完全没找到/没有可站位置的物品记为缺货后继续；找到可取的箱子就留给下一 tick 开始寻路。
		while (advanceRequest()) {
			scan();
			if (done) {
				return;
			}
			if (boxes.isEmpty()) {
				finishUnavailableRequest();
				continue;
			}
			if (!anyStandCandidate()) {
				shortfallReason = "区域内找到 " + boxes.size() + " 个 " + Text.green(itemLabel)
						+ " 的目标容器，但它们周围没有能站人的位置（被方块/其它箱子围死）";
				finishUnavailableRequest();
				continue;
			}
			return;
		}
		finishAllRequests();
	}

	/** 记录当前物品的结果，并在缺货/还有下一种时发一条针对该物品的提示。 */
	private void finishCurrentRequest() {
		results.add(new ItemResult(itemLabel, needTotal, gotTotal, packedItems, packedBoxes, skippedBoxes));
		int shortage = Math.max(0, needTotal - gotTotal);
		boolean hasNext = requestIndex + 1 < requests.size();
		if (shortage > 0) {
			message(requesterName + " " + shortageMessage(shortage) + (hasNext ? "，继续取后面的物品" : ""));
			SqBotMod.LOGGER.warn("[sq] {} 实际取得 {} 个，缺 {} 个（需求 {}）{}", itemLabel, gotTotal, shortage, needTotal,
					skippedBoxes > 0 ? "，跳过了 " + skippedBoxes + " 个走不到的箱子" : "");
		} else if (hasNext) {
			FetchRequest next = requests.get(requestIndex + 1);
			message(requesterName + " 已取完 " + Text.green(itemLabel + " × " + gotTotal) + "，接着取 "
					+ Text.green(next.label() + " × " + next.amount()));
		}
	}

	/** 当前物品在区域里完全没有找到 / 完全没有能站的位置：直接记为缺货，不调用任何假人。 */
	private void finishUnavailableRequest() {
		results.add(new ItemResult(itemLabel, needTotal, 0, 0, 0, 0));
		boolean hasNext = requestIndex + 1 < requests.size();
		String reason = shortfallReason != null ? shortfallReason : "没有取到 " + Text.green(itemLabel);
		message(requesterName + " " + reason + "，缺 " + Text.green(needTotal + " 个")
				+ (hasNext ? "，继续取后面的物品" : ""));
		SqBotMod.LOGGER.warn("[sq] {} 当前无可取，缺 {} 个（{}）", itemLabel, needTotal, Text.plain(reason));
	}

	/** 当前物品缺货时给玩家的说明（包含缺多少个）。 */
	private String shortageMessage(int shortage) {
		String shortText = Text.green(shortage + " 个");
		if (gotTotal <= 0) {
			String reason = shortfallReason;
			if (reason == null && skippedBoxes > 0) {
				reason = "找到的 " + Text.green(itemLabel) + " 有 " + skippedBoxes + " 个箱子走不到";
			}
			if (reason == null) {
				reason = "没有取到 " + Text.green(itemLabel);
			}
			return reason + "，缺 " + shortText;
		}
		StringBuilder text = new StringBuilder();
		text.append(Text.green(itemLabel)).append(" 实际取得 ").append(Text.green(gotTotal + " 个"))
				.append("，缺 ").append(shortText);
		if (skippedBoxes > 0) {
			text.append("（有 ").append(skippedBoxes).append(" 个箱子走不到）");
		} else if (shortfallReason != null) {
			text.append("（").append(shortfallReason).append("）");
		}
		return text.toString();
	}

	/** 切到下一种物品（只重置当前物品现场，不扫描）；没有下一种返回 false。 */
	private boolean advanceRequest() {
		if (requestIndex + 1 >= requests.size()) {
			return false;
		}
		prepareRequest(requestIndex + 1);
		return true;
	}

	/** 所有物品都处理完（有的取够、有的缺货/没找到）：发最终汇总，交接过货的最后一个出货假人延时下线。 */
	private void finishAllRequests() {
		Bot picker = picker();
		if (picker != null) {
			picker.closeContainer();
			picker.stopMoving();
			picker.setCurrentBox(null);
		}
		int cargoSlots = 0;
		ServerPlayer cargo = currentCargo();
		if (cargo != null) {
			for (int slot = 0; slot < FakePlayers.MAIN_SLOTS; slot++) {
				if (!cargo.getInventory().getItem(slot).isEmpty()) {
					cargoSlots++;
				}
			}
		}
		long seconds = (System.currentTimeMillis() - startedAt) / 1000L;
		int totalNeed = 0;
		int totalGot = 0;
		int totalPacked = 0;
		int totalBoxes = 0;
		int totalSkipped = 0;
		StringBuilder plainAll = new StringBuilder();
		StringBuilder styledAll = new StringBuilder();
		StringBuilder missingPlain = new StringBuilder();
		for (ItemResult result : results) {
			totalNeed += result.need();
			totalGot += result.got();
			totalPacked += result.packedItems();
			totalBoxes += result.packedBoxes();
			totalSkipped += result.skippedBoxes();
			if (plainAll.length() > 0) {
				plainAll.append("、");
				styledAll.append("、");
			}
			plainAll.append(result.label()).append(" × ").append(result.got());
			int missing = Math.max(0, result.need() - result.got());
			String piece = result.label() + " × " + result.got();
			styledAll.append(missing > 0 ? Text.red(piece) : Text.green(piece));
			if (missing > 0) {
				if (missingPlain.length() > 0) {
					missingPlain.append("、");
				}
				missingPlain.append(result.label()).append(" 缺 ").append(missing).append(" 个");
			}
		}
		String cargoNames = String.join("、", usedCargoNames);
		SqBotMod.LOGGER.info(
				"[sq] 任务完成：{}，共 {} 种物品，需求 {} 个，实际取得 {} 个{}，出货假人 {} 占用 {} 格（当前），装盒 {} 个（{} 个盒），用时 {} 秒",
				plainAll, results.size(), totalNeed, totalGot,
				missingPlain.length() > 0 ? "，缺货：" + missingPlain : "", cargoNames.isEmpty() ? "无" : cargoNames,
				cargoSlots, totalPacked, totalBoxes, seconds);

		String packNote = totalPacked > 0
				? "，其中 " + Text.green(totalPacked + " 个") + "装进了 " + Text.green(totalBoxes + " 个潜影盒")
				: "";
		String skipNote = totalSkipped > 0 ? "，中途跳过了 " + totalSkipped + " 个走不到的箱子" : "";
		String cargoNote = cargoNames.isEmpty() ? "" : "，货在【" + cargoNames + "】背包里";
		String missingNote = missingPlain.length() > 0 ? Text.red("；缺少：" + missingPlain) : "";
		sendChat(requesterName + " 拾取完毕：" + styledAll + missingNote + cargoNote + packNote + skipNote);
		if (usedCargoNames.isEmpty() && cargoName == null) {
			// 一件货都没交接过，不需要等出货假人下线，直接结束
			done = true;
		} else {
			phase = Phase.FINISHING;
			finishTicks = 60;
		}
	}

	private void fail(String reason) {
		StringBuilder text = new StringBuilder(reason);
		if (requests.size() > 1) {
			StringBuilder done = new StringBuilder();
			for (ItemResult result : results) {
				if (done.length() > 0) {
					done.append("、");
				}
				done.append(result.label()).append(" × ").append(result.got());
			}
			text.append(done.length() == 0 ? "（尚未取完任何物品，后面的物品不再继续）"
					: "（已取完并交接：" + done + "，后面的物品不再继续）");
		}
		// 任务无法继续时只发这一条红色提示（提交时的那条不算）
		sendRed(requesterName + " " + text);
		cleanup();
	}

	public void cancel(String reason) {
		this.cancelled = true;
		if (reason != null && !reason.isBlank()) {
			sendChat(requesterName + " " + reason);
		}
	}

	private void cleanup() {
		logoutCargo();
		Bot picker = picker();
		if (picker != null) {
			picker.closeContainer();
			picker.stopMoving();
			picker.setCurrentBox(null);
		}
		done = true;
	}

	private void message(String text) {
		// 过程消息只写控制台日志，不刷屏；玩家只看到提交提示和最终汇总（缺货/失败用红色）
		SqBotMod.LOGGER.info("[sq] {}", Text.plain(text));
	}

	/** 发一条聊天消息并写日志（只用于最终汇总、取消提示和错误提示）。 */
	private void sendChat(String text) {
		Component component = Text.styled(text);
		ServerPlayer player = server.getPlayerList().getPlayer(requesterId);
		if (player != null) {
			player.sendSystemMessage(component);
		}
		SqBotMod.LOGGER.info("[sq] {}", Text.plain(text));
	}

	/** 整条消息显示为红色（缺货/未知物品/任务无法继续等提示）。 */
	private void sendRed(String text) {
		sendChat(Text.red(Text.plain(text)));
	}

	/** 一种物品成功取完后的结果，给多物品任务的最终汇总用。 */
	private record ItemResult(String label, int need, int got, int packedItems, int packedBoxes, int skippedBoxes) {
	}
}
