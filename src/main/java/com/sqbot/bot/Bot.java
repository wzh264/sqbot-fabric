package com.sqbot.bot;

import java.util.ArrayList;
import java.util.List;

import com.sqbot.item.ItemStacks;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;

/**
 * 一个假人的运行期封装：底层是 Carpet 假人玩家（{@link ServerPlayer}），
 * 这里只额外提供背包视图、直线移动和开箱动画。
 *
 * <p>因为底层就是玩家，调用容器的 {@code startOpen(player)} 直接就能播放原版开盖动画。</p>
 */
public final class Bot {
	/** 原版走路速度大约 0.215 格/tick（4.3 格/秒），这里取接近值，看起来就是在走。 */
	private static final double SPEED_PER_TICK = 0.215D;
	private static final double GRAVITY_PER_TICK = 0.08D;
	private static final double JUMP_VELOCITY = 0.42D;
	private static final double MAX_FALL_SPEED = 1.6D;
	private static final double ARRIVE_DISTANCE = 0.45D;
	private static final int STUCK_LIMIT = 40;
	private static final int MAX_REPLANS = 3;
	/** 盖子开着没人管的兜底时间（20 秒），正常流程由任务显式 closeContainer 关。 */
	private static final int OPEN_SAFETY_TICKS = 400;

	/** 排查走路问题时的临时开关。 */
	public static boolean DEBUG_MOVE = false;
	private int debugTicks;

	private final ServerPlayer player;
	private final Container inventory;

	private BlockPos moveTarget;
	private boolean arrived;
	private int stuckTicks;
	private int replans;
	private List<BlockPos> path = new ArrayList<>();
	private boolean pathPlanned;
	/** 自己维护的竖直速度（跳起来、掉下去都靠它），不从实体上去读，避免和原版 tick 打架。 */
	private double verticalVelocity;

	private BlockPos currentBox;
	private BlockPos openedPos;
	private int openTicks;
	private long lastChunk = Long.MIN_VALUE;

	private Bot(ServerPlayer player) {
		this.player = player;
		this.inventory = new MainInventory(player.getInventory());
		// 重力、跳跃、落地全部由本类自己算（见 moveOneTick），关掉原版重力避免「双重重力」把跳跃吃掉；
		// 位移一律走 move()，照样有方块碰撞，不会飘也不会穿墙。
		player.setNoGravity(true);
		player.fallDistance = 0.0D;
		player.setDeltaMovement(Vec3.ZERO);
	}

	public static Bot of(ServerPlayer player) {
		return player == null ? null : new Bot(player);
	}

	public String name() {
		return player.getScoreboardName();
	}

	public ServerPlayer player() {
		return player;
	}

	public ServerLevel level() {
		return (ServerLevel) player.level();
	}

	public Container inventory() {
		return inventory;
	}

	public boolean isAlive() {
		return player != null && !player.isRemoved() && player.isAlive();
	}

	public Vec3 position() {
		return player.position();
	}

	// ------------------------------------------------------------------
	// 移动
	// ------------------------------------------------------------------

	public void setMoveTarget(BlockPos pos) {
		this.moveTarget = pos;
		this.arrived = false;
		this.stuckTicks = 0;
		this.replans = 0;
		this.path = new ArrayList<>();
		this.pathPlanned = false;
		this.verticalVelocity = 0.0D;
	}

	public boolean arrived() {
		return arrived;
	}

	public BlockPos moveTarget() {
		return moveTarget;
	}

	public BlockPos currentBox() {
		return currentBox;
	}

	public void setCurrentBox(BlockPos pos) {
		this.currentBox = pos;
	}

	public void stopMoving() {
		this.moveTarget = null;
		this.arrived = false;
		this.stuckTicks = 0;
		this.path = new ArrayList<>();
		this.pathPlanned = false;
		this.verticalVelocity = 0.0D;
	}

	public void tick() {
		if (!isAlive()) {
			return;
		}
		if (openTicks > 0) {
			openTicks--;
			if (openTicks == 0) {
				closeContainer();
			}
		}
		moveOneTick();
		// 位移完全由本模组自己算（带碰撞），把原版 tick 残留的速度清掉，避免速度翻倍或自己往下沉
		player.setDeltaMovement(Vec3.ZERO);
		player.fallDistance = 0.0D;
	}

	/**
	 * 每 tick 走一小步：沿着 A* 找出来的路线，一步一个格子地走，遇台阶跳，遇坑掉，撞墙不穿过去。
	 */
	private void moveOneTick() {
		if (moveTarget == null || arrived || !isAlive()) {
			return;
		}
		ServerLevel level = level();
		if (!pathPlanned) {
			planPath(level);
		}

		Vec3 feet = position();
		// 到了当前路点就换下一个
		while (!path.isEmpty()) {
			BlockPos waypoint = path.get(0);
			double dx = waypoint.getX() + 0.5D - feet.x;
			double dz = waypoint.getZ() + 0.5D - feet.z;
			double flat = Math.sqrt(dx * dx + dz * dz);
			if (flat <= ARRIVE_DISTANCE && Math.abs(waypoint.getY() - feet.y) <= 0.75D) {
				path.remove(0);
				continue;
			}
			break;
		}

		if (path.isEmpty()) {
			Vec3 goal = new Vec3(moveTarget.getX() + 0.5D, moveTarget.getY(), moveTarget.getZ() + 0.5D);
			if (position().distanceTo(goal) <= 1.05D) {
				verticalVelocity = grounded() ? 0.0D : Math.max(verticalVelocity - GRAVITY_PER_TICK, -MAX_FALL_SPEED);
				arrived = true;
			}
			return;
		}

		BlockPos waypoint = path.get(0);
		double dx = waypoint.getX() + 0.5D - feet.x;
		double dz = waypoint.getZ() + 0.5D - feet.z;
		double flat = Math.sqrt(dx * dx + dz * dz);
		boolean wantJump = waypoint.getY() > feet.y + 0.25D;

		if (grounded()) {
			verticalVelocity = wantJump ? JUMP_VELOCITY : 0.0D;
		} else {
			verticalVelocity = Math.max(verticalVelocity - GRAVITY_PER_TICK, -MAX_FALL_SPEED);
		}

		double moveX = flat <= 1.0E-4D ? 0.0D : dx / flat * Math.min(SPEED_PER_TICK, flat);
		double moveZ = flat <= 1.0E-4D ? 0.0D : dz / flat * Math.min(SPEED_PER_TICK, flat);

		// 交给原版实体运动处理：带方块碰撞、带台阶判定，穿不过箱子也穿不过墙
		player.move(MoverType.SELF, new Vec3(moveX, verticalVelocity, moveZ));
		player.fallDistance = 0.0D;
		syncChunk();

		if (flat > 1.0E-4D) {
			setRotation((float) Math.toDegrees(Math.atan2(-moveX, moveZ)));
		}

		// 掉出路线太远（走到空洞里、掉崖、掉虚空）：重新找路；实在找不到就把人拉回目标旁，免得一直往下掉
		if (position().y < waypoint.getY() - 6.0D) {
			replans++;
			if (replans > MAX_REPLANS) {
				applyPos(new Vec3(moveTarget.getX() + 0.5D, moveTarget.getY(), moveTarget.getZ() + 0.5D));
				arrived = true;
			} else {
				pathPlanned = false;
			}
			return;
		}

		boolean blocked = player.horizontalCollision && flat > 1.0E-4D;
		if (DEBUG_MOVE && (debugTicks++ % 20) == 0) {
			com.sqbot.SqBotMod.LOGGER.info("[sq] move wp=" + waypoint + " feet=" + position() + " onGround="
					+ player.onGround() + " vy=" + verticalVelocity + " wantJump=" + wantJump + " pathLeft="
					+ path.size() + " blocked=" + blocked);
		}
		if (blocked) {
			stuckTicks++;
			if (stuckTicks >= STUCK_LIMIT) {
				stuckTicks = 0;
				replans++;
				if (replans > MAX_REPLANS) {
					// 实在过不去（门锁了、被围死）：兜底直接落到目标点
					applyPos(new Vec3(moveTarget.getX() + 0.5D, moveTarget.getY(), moveTarget.getZ() + 0.5D));
					arrived = true;
					path.clear();
					return;
				}
				planPath(level);
			}
		} else {
			stuckTicks = 0;
		}
	}

	/**
	 * 自己判定有没有踩在地上：脚下那一格有碰撞就算站着。
	 * （原版的 onGround 会被原版 tick 每帧重置，靠不住。）
	 */
	private boolean grounded() {
		ServerLevel level = level();
		BlockPos below = BlockPos.containing(player.getX(), player.getY() - 1.0E-3D, player.getZ());
		return !level.getBlockState(below).getCollisionShape(level, below).isEmpty();
	}

	private void planPath(ServerLevel level) {		pathPlanned = true;
		if (moveTarget == null) {
			path = new ArrayList<>();
			return;
		}
		List<BlockPos> found = WalkPath.find(level, player.blockPosition(), moveTarget, WalkPath.DEFAULT_MAX_NODES);
		if (found == null || found.isEmpty()) {
			// 找不到路就退化成「直奔目标」，撞墙后由 replan 逻辑兜底
			path = new ArrayList<>();
			path.add(moveTarget);
			return;
		}
		path = new ArrayList<>(found);
	}

	/**
	 * 直接把假人挪到目标位置。走的是玩家实体，位置变化会被客户端追踪同步。
	 */
	private void applyPos(Vec3 pos) {
		player.setPos(pos.x, pos.y, pos.z);
		player.setDeltaMovement(Vec3.ZERO);
		player.fallDistance = 0.0D;
		syncChunk();
	}

	private void syncChunk() {
		BlockPos pos = player.blockPosition();
		long chunk = ((long) (pos.getX() >> 4) << 32) ^ ((pos.getZ() >> 4) & 0xFFFFFFFFL);
		if (chunk != lastChunk) {
			lastChunk = chunk;
			level().getChunkSource().move(player);
		}
	}

	private void setRotation(float yaw) {
		player.setYRot(yaw);
		player.setYHeadRot(yaw);
		player.setYBodyRot(yaw);
	}

	/**
	 * 让假人面向某个位置：水平角（yaw）和俯仰角（pitch）都算，箱子在头顶就抬头看。
	 */
	public void faceTowards(Vec3 target) {
		Vec3 eye = position().add(0.0D, player.getEyeHeight(), 0.0D);
		Vec3 direction = target.subtract(eye);
		double horizontal = Math.sqrt(direction.x * direction.x + direction.z * direction.z);
		if (direction.lengthSqr() < 1.0E-4D) {
			return;
		}
		setRotation((float) Math.toDegrees(Math.atan2(-direction.x, direction.z)));
		float pitch = (float) -Math.toDegrees(Math.atan2(direction.y, horizontal));
		pitch = Math.max(-90.0F, Math.min(90.0F, pitch));
		player.setXRot(pitch);
	}

	/**
	 * 箱子旁边找一个能站的位置，从 {@code from} 最近的开始挑。
	 *
	 * <p>优先级：同一层的四个水平相邻格 → 下一层的四个相邻格（箱子在地板/半砖上时，站在下方抬头取）
	 * → 上一层的四个相邻格（站在箱子顶上往下取）。**绝不**返回站不进去的格子
	 * （旧版找不到位置时会退回 {@code box.above()}，那个格子本身可能是箱子，假人就被硬推进方块里）。
	 */
	public static BlockPos standPointNear(ServerLevel level, BlockPos box, Vec3 from) {
		BlockPos best = null;
		double bestScore = Double.MAX_VALUE;
		for (int level_ = 0; level_ <= 2; level_++) {
			for (Direction direction : Direction.Plane.HORIZONTAL) {
				BlockPos candidate = box.relative(direction);
				if (level_ == 1) {
					candidate = candidate.below();
				} else if (level_ == 2) {
					candidate = candidate.above();
				}
				if (!canStandAt(level, candidate)) {
					continue;
				}
				if (!eyesCanSee(level, candidate, box)) {
					continue;
				}
				double distance = from.distanceToSqr(Vec3.atBottomCenterOf(candidate));
				// 同层最优先，其次下层（抬头取），最后上层
				double score = distance + level_ * 8.0D;
				if (score < bestScore) {
					bestScore = score;
					best = candidate;
				}
			}
			if (best != null) {
				break;
			}
		}
		if (best != null) {
			return best;
		}
		// 四周在箱子那一层、上一层、下一层都站不住（比如整面 5 层高的箱子墙）：
		// 沿着箱子旁边往下找，直到找到真正能站的地面，站在那儿抬头取
		for (int down = 2; down <= 5; down++) {
			for (Direction direction : Direction.Plane.HORIZONTAL) {
				BlockPos candidate = box.relative(direction).below(down);
				if (!canStandAt(level, candidate) || !eyesCanSee(level, candidate, box)) {
					continue;
				}
				double score = from.distanceToSqr(Vec3.atBottomCenterOf(candidate));
				if (score < bestScore) {
					bestScore = score;
					best = candidate;
				}
			}
			if (best != null) {
				return best;
			}
		}
		return box.above();
	}

	public static BlockPos standPointNear(ServerLevel level, BlockPos box) {
		return standPointNear(level, box, Vec3.atCenterOf(box));
	}

	/** 站位的眼睛到箱子的直线上没有被别的实心方块挡住。 */
	private static boolean eyesCanSee(ServerLevel level, BlockPos stand, BlockPos box) {
		Vec3 eye = Vec3.atBottomCenterOf(stand).add(0.0D, PLAYER_EYE_HEIGHT, 0.0D);
		Vec3 target = Vec3.atCenterOf(box);
		// 只沿着视线采样中间点，避免依赖 clip 的具体签名
		for (int step = 1; step <= 3; step++) {
			double t = step / 4.0D;
			Vec3 point = eye.lerp(target, t);
			BlockPos pos = BlockPos.containing(point);
			if (pos.equals(box)) {
				return true;
			}
			if (!level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) {
				return false;
			}
		}
		return true;
	}

	/** 玩家眼睛高度（原版 Player 的站立眼高）。 */
	private static final double PLAYER_EYE_HEIGHT = 1.62D;

	private static boolean canStandAt(ServerLevel level, BlockPos pos) {
		BlockState below = level.getBlockState(pos.below());
		if (below.getCollisionShape(level, pos.below()).isEmpty()) {
			return false;
		}
		if (!level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) {
			return false;
		}
		return level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty();
	}

	// ------------------------------------------------------------------
	// 开箱观感
	// ------------------------------------------------------------------

	public void openContainerAt(BlockPos pos) {
		closeContainer();
		ServerLevel level = level();
		if (!level.isLoaded(pos)) {
			return;
		}
		BlockEntity blockEntity = level.getBlockEntity(pos);
		if (blockEntity instanceof Container) {
			this.openedPos = pos;
			this.openTicks = OPEN_SAFETY_TICKS;
			// 盖子开关走「方块事件」而不是 openersCounter：
			// 计数器会被原版的 recheckOpeners 按真实打开的菜单重算，假人没有真实菜单，
			// 计数一旦对不上，开盖事件收不到 value=0，盖子就一直开着关不掉。
			level.playSound(null, pos, SoundEvents.CHEST_OPEN, SoundSource.BLOCKS, 0.6F,
					0.9F + level.getRandom().nextFloat() * 0.1F);
			level.gameEvent(player, GameEvent.CONTAINER_OPEN, pos);
			setLid(pos, true);
		}
	}

	public void closeContainer() {
		if (openedPos == null) {
			return;
		}
		BlockPos pos = openedPos;
		openedPos = null;
		openTicks = 0;
		ServerLevel level = level();
		if (!level.isLoaded(pos)) {
			return;
		}
		BlockEntity blockEntity = level.getBlockEntity(pos);
		if (blockEntity instanceof Container) {
			level.playSound(null, pos, SoundEvents.CHEST_CLOSE, SoundSource.BLOCKS, 0.6F,
					0.9F + level.getRandom().nextFloat() * 0.1F);
			level.gameEvent(player, GameEvent.CONTAINER_CLOSE, pos);
			setLid(pos, false);
		}
	}

	/**
	 * 用原版方块事件（id=1，value>0 开 / <=0 关）驱动客户端的盖子动画，不依赖开箱计数。
	 * 大箱子两个半格各发一次，整箱一起开合。
	 */
	private void setLid(BlockPos pos, boolean open) {
		ServerLevel level = level();
		BlockState state = level.getBlockState(pos);
		level.blockEvent(pos, state.getBlock(), 1, open ? 1 : 0);
		if (DEBUG_MOVE) {
			com.sqbot.SqBotMod.LOGGER.info("[sq] lid {} at {} value={}", open ? "open" : "close", pos.toShortString(),
					open ? 1 : 0);
		}
		if (state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
			BlockPos partner = ChestBlock.getConnectedBlockPos(pos, state);
			if (level.isLoaded(partner)) {
				BlockState partnerState = level.getBlockState(partner);
				if (partnerState.getBlock() instanceof ChestBlock) {
					level.blockEvent(partner, partnerState.getBlock(), 1, open ? 1 : 0);
				}
			}
		}
	}

	// ------------------------------------------------------------------
	// 背包（只暴露主背包 0-35 格）
	// ------------------------------------------------------------------

	public int insert(ItemStack stack) {
		return ItemStacks.insert(inventory, stack);
	}

	public boolean isEmpty() {
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			if (!inventory.getItem(i).isEmpty()) {
				return false;
			}
		}
		return true;
	}

	/**
	 * 清空主背包（不清盔甲和副手）。
	 */
	public void clearInventory() {
		for (int slot = 0; slot < FakePlayers.MAIN_SLOTS; slot++) {
			player.getInventory().setItem(slot, ItemStack.EMPTY);
		}
		player.getInventory().setChanged();
	}

	private static final class MainInventory implements Container {
		private final Inventory backing;

		MainInventory(Inventory backing) {
			this.backing = backing;
		}

		@Override
		public int getContainerSize() {
			return FakePlayers.MAIN_SLOTS;
		}

		@Override
		public boolean isEmpty() {
			for (int slot = 0; slot < FakePlayers.MAIN_SLOTS; slot++) {
				if (!backing.getItem(slot).isEmpty()) {
					return false;
				}
			}
			return true;
		}

		@Override
		public ItemStack getItem(int slot) {
			return backing.getItem(slot);
		}

		@Override
		public ItemStack removeItem(int slot, int amount) {
			return backing.removeItem(slot, amount);
		}

		@Override
		public ItemStack removeItemNoUpdate(int slot) {
			return backing.removeItemNoUpdate(slot);
		}

		@Override
		public void setItem(int slot, ItemStack stack) {
			backing.setItem(slot, stack);
		}

		@Override
		public void setChanged() {
			backing.setChanged();
		}

		@Override
		public void clearContent() {
			for (int slot = 0; slot < FakePlayers.MAIN_SLOTS; slot++) {
				backing.setItem(slot, ItemStack.EMPTY);
			}
		}

		@Override
		public boolean stillValid(Player player) {
			return true;
		}

		@Override
		public int getMaxStackSize() {
			return backing.getMaxStackSize();
		}
	}
}




