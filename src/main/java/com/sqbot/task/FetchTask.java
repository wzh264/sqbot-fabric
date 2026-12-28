package com.sqbot.task;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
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
 * 单个玩家的拾取任务。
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
	private final Item item;
	private final String itemLabel;
	private final int needTotal;
	private final boolean packMode;
	/** 之前每 tick 最多检查几个容器槽位，决定开箱取货的节奏（1 = 一 tick 一格）。 */
	private static final int SLOTS_PER_TICK = 1;
	/** 每个区域扫描前最多强制加载多少个区块，超过就不强行加载。 */
	private static final int MAX_CHUNKS_TO_LOAD = 1024;
	/** 每 tick 最多往出货假人身上搬几格。 */
	private static final int TRANSFER_SLOTS_PER_TICK = 4;
	/** 自动换出货假人名字时最多试到 bot 多少号（bot1…bot20）。 */
	private static final int MAX_CARGO_NAMES = 20;

	private final String cargoBase = "bot";
	/** 取货固定由常驻拾取假人 sqbot 完成。 */
	private final String pickerName = BotRegistry.SQBOT;
	/** 玩家绑定的专属出货假人；没绑定就是 null，用 bot1、bot2……。 */
	private final String boundCargo;
	private boolean boundUsed;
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
	private int botSeq = 1;
	private String cargoName;
	private int cargoWait;
	private int pickerWait;
	private boolean pendingTransfer;
	private int rotateCount;
	private Phase phase = Phase.TRAVEL;
	private int waitTicks;
	private int finishTicks = -1;
	/** 因为周围没有可站的位置 / 走不到而跳过的箱子数。 */
	private int skippedBoxes;
	private boolean done;
	private boolean cancelled;

	public FetchTask(MinecraftServer server, ServerPlayer requester, ServerLevel level, Item item, String itemLabel, int needTotal) {
		this(server, requester.getUUID(), requester.getScoreboardName(), level, item, itemLabel, needTotal);
	}

	public FetchTask(MinecraftServer server, UUID requesterId, String requesterName, ServerLevel level, Item item,
			String itemLabel, int needTotal) {
		this.server = server;
		this.requesterId = requesterId;
		this.requesterName = requesterName;
		this.level = level;
		this.item = item;
		this.itemLabel = itemLabel;
		this.needTotal = needTotal;
		this.packMode = PackingRules.shouldPack(needTotal, item);
		this.boundCargo = BindingStore.cargoOf(requesterId);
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
	 * 拾取假人的召唤位置：玩家就在仓库附近时直接召唤在玩家脚下（能看见它走过去），
	 * 玩家离得太远就召唤在第一个有合格站位的箱子旁边，免得走一大段路；
	 * 不会把假人直接塞进箱子方块里，也不会召在悬空的玩家脚下。
	 */
	private Vec3 pickerSpawnPoint() {
		return pickerSpawnPoint(true);
	}

	/**
	 * @param preferRequester true：玩家就在仓库旁且站在实地上时召在玩家脚下；
	 *                        false：必须召在箱子旁验证过的合格站位上（重召远处的 sqbot 时用）。
	 */
	private Vec3 pickerSpawnPoint(boolean preferRequester) {
		ServerPlayer requester = server.getPlayerList().getPlayer(requesterId);
		Vec3 nearBox = null;
		for (BlockPos box : boxes) {
			List<BlockPos> candidates = Bot.standCandidatesNear(level, box, Vec3.atCenterOf(box));
			if (!candidates.isEmpty()) {
				BlockPos stand = candidates.get(0);
				double standFeetY = WalkPath.standFeetY(level, stand);
				if (Double.isNaN(standFeetY)) {
					continue;
				}
				nearBox = new Vec3(stand.getX() + 0.5D, standFeetY, stand.getZ() + 0.5D);
				break;
			}
		}
		if (preferRequester && requester != null && requester.level() == level
				&& isStandingAt(level, requester.position())
				&& (nearBox == null || (requester.position().distanceToSqr(nearBox) <= 64.0D * 64.0D
						&& Math.abs(requester.getY() - nearBox.y) <= 8.0D))) {
			return requester.position();
		}
		if (nearBox != null) {
			return nearBox;
		}
		if (preferRequester && requester != null && requester.level() == level) {
			return requester.position();
		}
		return boxes.isEmpty() ? Vec3.atCenterOf(BlockPos.ZERO.above(64))
				: Vec3.atBottomCenterOf(boxes.get(0)).add(0.0D, 1.0D, 0.0D);
	}

	/** 脚下 1e-3 处有碰撞方块，才算是站在实地上（不是悬空/飞行）。 */
	private boolean isStandingAt(ServerLevel level, Vec3 pos) {
		BlockPos below = BlockPos.containing(pos.x, pos.y - 1.0E-3D, pos.z);
		return !level.getBlockState(below).getCollisionShape(level, below).isEmpty();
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

		scan();
		if (done) {
			return;
		}

		// 所有箱子都找不到能站人的位置（四周被围死、箱子上方也是方块等）：直接说明原因，
		// 不再把假人硬塞进/塞到箱子上（旧版会退回到 box.above() 并瞬移过去）。
		if (!anyStandCandidate()) {
			fail("区域内找到 " + boxes.size() + " 个目标容器，但它们周围没有能站人的位置（被方块/其它箱子围死），任务终止");
			return;
		}

		Bot picker = picker();
		ServerPlayer requester = server.getPlayerList().getPlayer(requesterId);
		if (picker != null && !pickerCanReachAnyBox(picker)) {
			// 在线的 sqbot 可能在另一个仓库、卡在走不到的地方或落在可走网格之外：
			// 它相对新任务来说是“失联”的，重新用同一个名字召唤到目标仓库旁的合格站位上，
			// 而不是把每个箱子都当成走不到直接跳过（旧版则会直线冲过去再瞬移）。
			SqBotMod.LOGGER.warn("[sq] 拾取假人 {} 当前在 {}（所在格 {}）走不到任何目标箱子，重新召唤到仓库旁",
					pickerName, picker.position(), picker.player().blockPosition().toShortString());
			message(requesterName + " 拾取假人【" + pickerName + "】离目标仓库太远或走不过来，重新召唤到仓库旁");
			BotRegistry.request(pickerName, level, pickerSpawnPoint(false), requester);
			picker = null;
		}
		if (picker != null) {
			if (!picker.isEmpty()) {
				flushLeftovers = true;
				SqBotMod.LOGGER.warn("[sq] {} 背包里有上次任务残留的物品，先塞给出货假人", pickerName);
			}
		} else {
			if (!BotRegistry.isPending(pickerName)) {
				BotRegistry.request(pickerName, level, pickerSpawnPoint(), requester);
				message(requesterName + " 拾取假人【" + pickerName + "】不在线，正在用 Carpet 召唤它");
			}
			pickerWait = 60;
		}

		// 出货假人不在这里召唤：等 sqbot 真的把物品取到手、需要往外倒的时候再召唤，
		// 免得一开始就跟着一起跑到箱子旁边（玩家反馈：应该先取货再召唤出货假人）。
		if (flushLeftovers) {
			pendingTransfer = true;
		}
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
	 * 当前在线的拾取假人是否能走到任意一个目标箱子的任意一个合格站位。
	 * 返回 false 时（距离/高度超出寻路范围、不在可站网格上、被隔开）任务会把它重新召唤到仓库旁。
	 */
	private boolean pickerCanReachAnyBox(Bot picker) {
		BlockPos start = picker.player().blockPosition();
		if (WalkPath.standCellAt(level, start) == null) {
			return false;
		}
		int tries = 0;
		for (BlockPos box : boxes) {
			for (BlockPos candidate : Bot.standCandidatesNear(level, box, picker.position())) {
				// 正常情况下第一个箱子最近的候选就能走通；这里最多试 12 次，避免大仓库里为“重召判断”
				// 连跑几十次 A*。超出的候选留给 TRAVEL 阶段逐个“走不到就跳过”处理。
				if (++tries > 12) {
					return true;
				}
				if (WalkPath.find(level, start, candidate, WalkPath.DEFAULT_MAX_NODES) != null) {
					return true;
				}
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
				fail("区域内箱子/木桶/潜影盒里没有 " + itemLabel + "，但另外 " + ignoredContainers + " 个被跳过的容器（漏斗、发射器、投掷器、熔炉等）里有 "
						+ ignoredItems + " 个；这些容器不在白名单里，要取的话得先让管理员放开");
			} else {
				fail("区域内没有找到 " + itemLabel + "，任务终止");
			}
			return;
		}
		if (estimated < needTotal) {
			String hint = ignoredItems > 0
					? "；另外 " + ignoredContainers + " 个被跳过的容器里还有 " + ignoredItems + " 个"
					: "";
			fail("区域内 " + itemLabel + " 数量不足，预计只有 " + estimated + " 个" + hint + "，任务终止");
			return;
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
	 * 发起出货假人的召唤（Carpet 会延迟一个 tick 才真正登录，所以这里只发指令）。
	 */
	private boolean requestCargo() {
		boolean useBound = !boundUsed && boundCargo != null;
		String candidate = useBound ? boundCargo : cargoBase + botSeq;

		ServerPlayer existing = FakePlayers.find(server, candidate);
		if (existing != null) {
			if (useBound) {
				// 玩家绑定的假人正好在线，直接拿来当出货假人
				this.cargoName = candidate;
				this.cargoWait = 1;
				boundUsed = true;
				SqBotMod.LOGGER.info("出货假人【{}】已在线，直接使用", candidate);
				return true;
			}
			// 这个名字已经有假人在线（很可能是玩家自己 /player bot1 spawn 出来取旧货，还没取完）：
			// 不能把它踢下线（里面有货），也不该因此把整个任务判死，直接换下一个名字
			SqBotMod.LOGGER.warn("[sq] 出货假人名字 {} 已有玩家在线，自动改用下一个名字", candidate);
			message(requesterName + " 出货假人【" + candidate + "】已经在线（可能你自己召唤出来取货），换个名字继续装");
			if (botSeq >= MAX_CARGO_NAMES) {
				fail("连续 " + MAX_CARGO_NAMES + " 个出货假人名字都被占用，任务终止");
				return false;
			}
			botSeq++;
			cargoName = null;
			return requestCargo();
		}

		Bot picker = picker();
		Vec3 spawn = picker != null
				? picker.position().add(1.0D, 0.0D, 0.0D)
				: Vec3.atCenterOf(boxes.get(0)).add(1.0D, 0.0D, 0.0D);

		this.cargoName = candidate;
		this.cargoWait = 60;
		if (useBound) {
			boundUsed = true;
		}
		FakePlayers.request(server, level, candidate, spawn);
		SqBotMod.LOGGER.info("已请求召唤出货假人 {}，位置 {}", candidate, spawn);
		if (gotTotal <= 0) {
			message(requesterName + " 先召唤出货假人【" + candidate + "】，把拾取假人背包里的东西倒出来");
		} else {
			message(requesterName + " 已取出 " + gotTotal + " 个 " + itemLabel + "，现在召唤出货假人【" + candidate
					+ "】来收货");
		}
		return true;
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
				pendingTransfer = true;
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
			boolean bound = cargoName != null && cargoName.equalsIgnoreCase(boundCargo);
			if (!bound && !FakePlayers.mainEmpty(fake)) {
				// Carpet 假人同名时会把旧存档（旧背包）加载回来，说明这个名字还存着别人的货：
				// 不动它的东西，直接换下一个名字（bot2、bot3……），不要因此把整个任务判死
				FakePlayers.logout(server, fake);
				SqBotMod.LOGGER.warn("[sq] 出货假人名字 {} 里还存着旧货，自动改用下一个名字", cargoName);
				message(requesterName + " 出货假人【" + cargoName + "】里还有旧货，换个名字继续装");
				if (botSeq >= MAX_CARGO_NAMES) {
					fail("连续 " + MAX_CARGO_NAMES + " 个出货假人名字都存着旧货，任务终止");
					return;
				}
				botSeq++;
				cargoName = null;
				requestCargo();
				return;
			}
			message(requesterName + " 出货假人【" + cargoName + "】已上线，开始收货");
			SqBotMod.LOGGER.info("出货假人 {} 已上线", cargoName);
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
			fail("区域内 " + itemLabel + " 已取完，实际取得 " + gotTotal + " 个");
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
						// 真的走不过去（被挡死/路线走不通）：不瞬移，跳过这个箱子看下一个
						SqBotMod.LOGGER.warn("[sq] 拾取假人 {} 走不到箱子 {}，跳过", pickerName, box.toShortString());
						skippedBoxes++;
						picker.stopMoving();
						picker.setCurrentBox(null);
						cursor++;
						if (cursor >= boxes.size()) {
							fail("区域内剩余的箱子都走不到（被挡住或没有可站的位置），实际取得 " + gotTotal + " 个 " + itemLabel);
						}
						return;
					}
				} else {
					picker.stopMoving();
					picker.setCurrentBox(box);
					BlockPos stand = chooseReachableStand(picker, box);
					if (stand == null) {
						// 这个箱子旁边没有能站的位置，或站位都走不到：跳过它，接着找下一个箱子
						SqBotMod.LOGGER.warn("[sq] 拾取假人 {} 无法到达箱子 {}（没有可站且可达的位置），跳过", pickerName,
								box.toShortString());
						skippedBoxes++;
						picker.setCurrentBox(null);
						cursor++;
						if (cursor >= boxes.size()) {
							fail("区域内剩余的箱子都走不到（被挡住或没有可站的位置），实际取得 " + gotTotal + " 个 " + itemLabel);
						}
						return;
					}
					picker.setMoveTarget(stand);
					SqBotMod.LOGGER.info("[sq] 拾取假人 {} 前往第 {}/{} 个箱子 {}，站位 {}", pickerName, cursor + 1,
							boxes.size(), box.toShortString(), stand.toShortString());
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
	 * 在箱子旁边挑「第一个从假人当前位置真的走得到」的合格站位。
	 * 找不到就返回 {@code null}（这个箱子跳过），绝不返回站不进去的格子。
	 */
	private BlockPos chooseReachableStand(Bot picker, BlockPos box) {
		List<BlockPos> candidates = Bot.standCandidatesNear(level, box, picker.position());
		if (candidates.isEmpty()) {
			SqBotMod.LOGGER.warn("[sq] 箱子 {} 周围没有合格站位（被方块/其它箱子围死，或箱子被上方方块挡住）：{}",
					box.toShortString(), describeStandCells(box));
			return null;
		}
		BlockPos start = picker.player().blockPosition();
		BlockPos startCell = WalkPath.standCellAt(level, start);
		if (startCell == null) {
			SqBotMod.LOGGER.warn("[sq] 拾取假人当前格 {}（脚高 {}）归不到可站立格上，无法寻路", start.toShortString(),
					picker.position().y);
			return null;
		}
		for (BlockPos candidate : candidates) {
			if (WalkPath.find(level, start, candidate, WalkPath.DEFAULT_MAX_NODES) != null) {
				return candidate;
			}
		}
		SqBotMod.LOGGER.warn("[sq] 箱子 {} 有 {} 个候选站位，但从 {}（格 {}）都走不到（距离/高度超出寻路范围或被隔开），距离 {} 格",
				box.toShortString(), candidates.size(), picker.position(), startCell.toShortString(),
				String.format("%.1f", Math.sqrt(picker.position().distanceToSqr(Vec3.atCenterOf(box)))));
		return null;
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
				fail("拾取假人【" + pickerName + "】背包已满，装不进 " + itemLabel + "，任务终止");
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
		ServerPlayer cargo = currentCargo();
		if (cargo == null) {
			if (cargoName == null) {
				requestCargo();
			}
			return false;
		}

		int budget = TRANSFER_SLOTS_PER_TICK;
		boolean hasMore = false;
		for (int slot = 0; slot < source.getContainerSize(); slot++) {
			ItemStack stack = source.getItem(slot);
			if (stack.isEmpty()) {
				continue;
			}
			boolean target = stack.getItem() == item;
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

	private boolean rotateCargo() {
		if (++rotateCount > 200) {
			fail("出货假人已连续装满 200 个仍未把物品放下，任务终止");
			return false;
		}
		logoutCargo();
		botSeq++;
		return requestCargo();
	}

	private void logoutCargo() {
		if (cargoName == null) {
			return;
		}
		ServerPlayer fake = FakePlayers.find(server, cargoName);
		if (fake != null) {
			FakePlayers.logout(server, fake);
			SqBotMod.LOGGER.info("出货假人 {} 已下线", cargoName);
		}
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
		SqBotMod.LOGGER.info("[sq] 任务完成：{} 需求 {} 个，实际取得 {} 个，出货假人 {} 占用 {} 格，装盒 {} 个（{} 个盒），用时 {} 秒",
				itemLabel, needTotal, gotTotal, cargoName, cargoSlots, packedItems, packedBoxes, seconds);

		String packNote = "";
		if (packMode && packedItems > 0) {
			packNote = "，其中 " + packedItems + " 个装进了 " + packedBoxes + " 个潜影盒";
		}
		String skipNote = skippedBoxes > 0 ? "，中途跳过了 " + skippedBoxes + " 个走不到的箱子" : "";
		message(requesterName + " 拾取完毕" + (cargoName == null ? "" : "，货在【" + cargoName + "】背包里") + packNote
				+ skipNote);
		phase = Phase.FINISHING;
		finishTicks = 60;
	}

	private void fail(String reason) {
		message(requesterName + " " + reason);
		cleanup();
	}

	public void cancel(String reason) {
		this.cancelled = true;
		if (reason != null && !reason.isBlank()) {
			message(requesterName + " " + reason);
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
		Component component = Component.literal(text);
		ServerPlayer player = server.getPlayerList().getPlayer(requesterId);
		if (player != null) {
			player.sendSystemMessage(component);
		}
		SqBotMod.LOGGER.info("[sq] {}", text);
	}
}
