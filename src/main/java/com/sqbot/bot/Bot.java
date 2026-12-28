package com.sqbot.bot;

import com.sqbot.item.ItemStacks;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.ContainerUser;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ContainerOpenersCounter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * 一个假人：原版 MANNEQUIN 实体（人形模型）+ 自带背包 + 简易直线移动。
 *
 * <p>假人实现 {@link ContainerUser}，所以调用容器的 startOpen/stopOpen
 * 就能让客户端播放原版开盖动画，不需要伪造 ServerPlayer。</p>
 */
public final class Bot implements ContainerUser {
	private static final double SPEED_PER_TICK = 0.34D;
	private static final double ARRIVE_DISTANCE = 0.8D;
	private static final int STUCK_LIMIT = 80;

	private final String name;
	private final ServerLevel level;
	private final Mannequin entity;
	private final SimpleContainer inventory;

	private BlockPos moveTarget;
	private boolean arrived;
	private int stuckTicks;

	private BlockPos currentBox;
	private BlockPos openedPos;
	private int openTicks;

	private Bot(String name, ServerLevel level, Mannequin entity, int slots) {
		this.name = name;
		this.level = level;
		this.entity = entity;
		this.inventory = new SimpleContainer(slots);
	}

	public static Bot spawn(String name, ServerLevel level, Vec3 pos, int slots) {
		Mannequin mannequin = EntityTypes.MANNEQUIN.create(level, EntitySpawnReason.COMMAND);
		if (mannequin == null) {
			return null;
		}
		mannequin.setPos(pos.x, pos.y, pos.z);
		mannequin.setCustomName(Component.literal(name));
		mannequin.setCustomNameVisible(true);
		mannequin.setPermanentlyInvulnerable(true);
		mannequin.setNoGravity(true);
		mannequin.setSilent(true);
		if (!level.addFreshEntity(mannequin)) {
			return null;
		}
		return new Bot(name, level, mannequin, slots);
	}

	public String name() {
		return name;
	}

	public Mannequin entity() {
		return entity;
	}

	public Container inventory() {
		return inventory;
	}

	public boolean isAlive() {
		return entity != null && !entity.isRemoved();
	}

	public void discard() {
		closeContainer();
		if (entity != null && !entity.isRemoved()) {
			entity.discard();
		}
	}

	public Vec3 position() {
		return new Vec3(entity.getX(), entity.getY(), entity.getZ());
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
			entity.setPos(target.x, target.y, target.z);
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
					entity.setPos(target.x, target.y, target.z);
					arrived = true;
				}
				return;
			}
		}

		entity.setPos(next.x, next.y, next.z);
		float yaw = (float) Math.toDegrees(Math.atan2(-direction.x, direction.z));
		entity.setYRot(yaw);
		entity.setYHeadRot(yaw);
	}

	private boolean isBlocked(BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		return !state.getCollisionShape(level, pos).isEmpty();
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
		float yaw = (float) Math.toDegrees(Math.atan2(-direction.x, direction.z));
		entity.setYRot(yaw);
		entity.setYHeadRot(yaw);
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
		if (!level.isLoaded(pos)) {
			return;
		}
		BlockEntity blockEntity = level.getBlockEntity(pos);
		if (blockEntity instanceof Container container) {
			container.startOpen(this);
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
		if (!level.isLoaded(pos)) {
			return;
		}
		BlockEntity blockEntity = level.getBlockEntity(pos);
		if (blockEntity instanceof Container container) {
			container.stopOpen(this);
		}
	}

	// ------------------------------------------------------------------
	// ContainerUser
	// ------------------------------------------------------------------

	@Override
	public boolean hasContainerOpen(ContainerOpenersCounter counter, BlockPos pos) {
		return false;
	}

	@Override
	public double getContainerInteractionRange() {
		return 4.0D;
	}

	@Override
	public LivingEntity getLivingEntity() {
		return entity;
	}

	// ------------------------------------------------------------------
	// 背包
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
}
