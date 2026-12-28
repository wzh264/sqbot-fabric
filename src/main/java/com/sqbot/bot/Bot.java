package com.sqbot.bot;

import com.sqbot.item.ItemStacks;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * 一个假人的运行期封装：底层是 Carpet 假人玩家（{@link ServerPlayer}），
 * 这里只额外提供背包视图、直线移动和开箱动画。
 *
 * <p>因为底层就是玩家，调用容器的 {@code startOpen(player)} 直接就能播放原版开盖动画。</p>
 */
public final class Bot {
	private static final double SPEED_PER_TICK = 0.34D;
	private static final double ARRIVE_DISTANCE = 0.8D;
	private static final int STUCK_LIMIT = 80;

	private final ServerPlayer player;
	private final Container inventory;

	private BlockPos moveTarget;
	private boolean arrived;
	private int stuckTicks;

	private BlockPos currentBox;
	private BlockPos openedPos;
	private int openTicks;
	private long lastChunk = Long.MIN_VALUE;

	private Bot(ServerPlayer player) {
		this.player = player;
		this.inventory = new MainInventory(player.getInventory());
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
	}

	public void tick() {
		if (!isAlive()) {
			return;
		}
		player.setDeltaMovement(Vec3.ZERO);
		if (openTicks > 0) {
			openTicks--;
			if (openTicks == 0) {
				closeContainer();
			}
		}
		moveOneTick();
	}

	private void moveOneTick() {
		if (moveTarget == null || arrived) {
			return;
		}
		Vec3 current = position();
		Vec3 target = new Vec3(moveTarget.getX() + 0.5D, moveTarget.getY(), moveTarget.getZ() + 0.5D);
		double distance = current.distanceTo(target);

		if (distance <= ARRIVE_DISTANCE) {
			applyPos(target);
			arrived = true;
			return;
		}

		Vec3 direction = target.subtract(current).normalize();
		double step = Math.min(SPEED_PER_TICK, distance);
		Vec3 next = current.add(direction.scale(step));
		BlockPos nextPos = BlockPos.containing(next.x, next.y + 0.1D, next.z);

		if (isBlocked(nextPos)) {
			BlockPos raised = nextPos.above();
			if (!isBlocked(raised)) {
				next = new Vec3(next.x, raised.getY(), next.z);
			} else {
				stuckTicks++;
				if (stuckTicks > STUCK_LIMIT) {
					// 兜底：直接落到目标点，避免假人永久卡住
					applyPos(target);
					arrived = true;
				}
				return;
			}
		}

		applyPos(next);
		float yaw = (float) Math.toDegrees(Math.atan2(-direction.x, direction.z));
		setRotation(yaw);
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

	private boolean isBlocked(BlockPos pos) {
		BlockState state = player.level().getBlockState(pos);
		return !state.getCollisionShape(player.level(), pos).isEmpty();
	}

	/**
	 * 让假人面向某个位置。
	 */
	public void faceTowards(Vec3 target) {
		Vec3 current = position();
		Vec3 direction = target.subtract(current);
		if (direction.lengthSqr() < 1.0E-4D) {
			return;
		}
		direction = direction.normalize();
		setRotation((float) Math.toDegrees(Math.atan2(-direction.x, direction.z)));
	}

	/**
	 * 箱子正前方找一个能站的位置。
	 */
	public static BlockPos standPointNear(ServerLevel level, BlockPos box) {
		for (Direction direction : Direction.Plane.HORIZONTAL) {
			BlockPos candidate = box.relative(direction);
			if (canStandAt(level, candidate)) {
				return candidate;
			}
		}
		return box.above();
	}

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
		if (blockEntity instanceof Container container) {
			container.startOpen(player);
			this.openedPos = pos;
			this.openTicks = 15;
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
		if (blockEntity instanceof Container container) {
			container.stopOpen(player);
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
