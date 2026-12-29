package com.sqbot.bot;

import java.util.ArrayList;
import java.util.Comparator;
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
import net.minecraft.world.phys.AABB;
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
	/** 到达路点中心的水平阈值。取小一点：拐弯时人还贴着走廊中线，AABB 不会蹭到两侧方块/箱子。 */
	private static final double ARRIVE_DISTANCE = 0.15D;
	/** 连续这么多 tick 没有离当前路点更近，就认为被挡住了，重新找路。 */
	private static final int NO_PROGRESS_LIMIT = 30;
	/** 同一个目标最多重新找路几次，超过就放弃这个目标（由任务跳过这个箱子），绝不瞬移。 */
	private static final int MAX_REPLANS = 4;
	/** 离路点近了这么多才算“有进展”（格）。 */
	private static final double PROGRESS_EPSILON_SQR = 0.02D * 0.02D;
	/** 盖子开着没人管的兜底时间（20 秒），正常流程由任务显式 closeContainer 关。 */
	private static final int OPEN_SAFETY_TICKS = 400;

	/** 排查走路问题时的临时开关。 */
	public static boolean DEBUG_MOVE = false;
	private int debugTicks;

	private final ServerPlayer player;
	private final Container inventory;

	private BlockPos moveTarget;
	private boolean arrived;
	private boolean moveFailed;
	private int noProgressTicks;
	/** 本次寻路开始后，离当前路点最近到过多少（距离平方），用来判断有没有真的在往前走。 */
	private double bestWaypointDistSq = Double.MAX_VALUE;
	private int replans;
	private List<BlockPos> path = new ArrayList<>();
	private boolean pathPlanned;
	/** 起点悬空时等落地的 tick 数；超过 200 tick 仍没落地就不再等，按正常流程尝试寻路。 */
	private int landingWaitTicks;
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
		// 清掉飞行状态（例如玩家飞行时召唤/旧存档留下的 flying），否则会悬空不走重力
		player.getAbilities().flying = false;
		player.onUpdateAbilities();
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
		this.moveFailed = pos == null;
		this.noProgressTicks = 0;
		this.bestWaypointDistSq = Double.MAX_VALUE;
		this.replans = 0;
		this.path = new ArrayList<>();
		this.pathPlanned = false;
		this.landingWaitTicks = 0;
		this.verticalVelocity = 0.0D;
	}

	public boolean arrived() {
		return arrived;
	}

	/**
	 * 是否已经放弃前往当前目标（被挡死 / 没有可走的路线）。
	 * 失败时假人停在原地，绝不瞬移；由任务决定跳过这个箱子还是终止。
	 */
	public boolean moveFailed() {
		return moveFailed;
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
		this.moveFailed = false;
		this.noProgressTicks = 0;
		this.bestWaypointDistSq = Double.MAX_VALUE;
		this.replans = 0;
		this.path = new ArrayList<>();
		this.pathPlanned = false;
		this.landingWaitTicks = 0;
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
		if (moveTarget == null || arrived || moveFailed) {
			// 空闲/已到达/已放弃目标时也要按重力落地：被召在空中、脚下支撑被挖掉时不能一直浮着
			settleIdle();
		} else {
			moveOneTick();
		}
		// 位移完全由本模组自己算（带碰撞），把原版 tick 残留的速度清掉，避免速度翻倍或自己往下沉
		player.setDeltaMovement(Vec3.ZERO);
		player.fallDistance = 0.0D;
	}

	/** 没有要走的路线时，若悬空就只施加竖直重力，直到落地。 */
	private void settleIdle() {
		if (grounded()) {
			verticalVelocity = 0.0D;
			return;
		}
		verticalVelocity = Math.max(verticalVelocity - GRAVITY_PER_TICK, -MAX_FALL_SPEED);
		player.setOnGround(false);
		player.move(MoverType.SELF, new Vec3(0.0D, verticalVelocity, 0.0D));
		player.fallDistance = 0.0D;
		syncChunk();
	}

	/**
	 * 每 tick 走一小步：沿着 A* 找出来的路线，一步一个格子地走，遇台阶跳，遇坑掉，撞墙不穿过去。
	 *
	 * <p>被挡住时只重新找路，连续找 4 次都过不去就标记 {@link #moveFailed()} 放弃这个目标，
	 * <b>不会</b>再把假人 setPos 到目标点上（旧版会瞬移进箱子/箱子上面）。</p>
	 */
	private void moveOneTick() {
		if (moveTarget == null || arrived || moveFailed || !isAlive()) {
			return;
		}
		ServerLevel level = level();
		if (!pathPlanned) {
			if (!grounded() && landingWaitTicks < 200) {
				// 起点还在空中（被召在半空、从平台上掉下来等）：先按重力落地再寻路。
				// 否则 Find 的起点归不到可站立格，会被误判成“找不到路线”而放弃目标。
				landingWaitTicks++;
				settleIdle();
				return;
			}
			landingWaitTicks = 0;
			if (!planPath(level)) {
				failMove("找不到可走的路线");
				return;
			}
		}

		Vec3 feet = position();
		// 到了当前路点就换下一个
		boolean advanced = false;
		while (!path.isEmpty()) {
			BlockPos waypoint = path.get(0);
			double waypointFeet = WalkPath.standFeetY(level, waypoint);
			if (Double.isNaN(waypointFeet)) {
				// 路点所在方块变了（被放上/挖掉方块）：重新找路
				path.clear();
				break;
			}
			double dx = waypoint.getX() + 0.5D - feet.x;
			double dz = waypoint.getZ() + 0.5D - feet.z;
			double flat = Math.sqrt(dx * dx + dz * dz);
			// 用路点实际可站立的脚高判断（地毯/半砖/楼梯的脚高在格子内部）：
			// 往下的路点要等掉到离它 0.75 格以内再换，不能在还站在上层边缘时就急着切到下层路点。
			if (flat <= ARRIVE_DISTANCE && Math.abs(feet.y - waypointFeet) <= 0.75D) {
				path.remove(0);
				advanced = true;
				continue;
			}
			break;
		}
		if (advanced) {
			bestWaypointDistSq = Double.MAX_VALUE;
			noProgressTicks = 0;
		}

		if (path.isEmpty()) {
			double targetFeet = WalkPath.standFeetY(level, moveTarget);
			if (Double.isNaN(targetFeet)) {
				failMove("目标格已经不能站人");
				return;
			}
			double toCenterX = feet.x - (moveTarget.getX() + 0.5D);
			double toCenterZ = feet.z - (moveTarget.getZ() + 0.5D);
			double dy = feet.y - targetFeet;
			boolean inTargetColumn = toCenterX * toCenterX + toCenterZ * toCenterZ <= 0.55D * 0.55D && dy >= -0.2D;
			if (inTargetColumn) {
				if (grounded() && Math.abs(dy) <= 0.3D) {
					// 真的站到目标格上了
					verticalVelocity = 0.0D;
					arrived = true;
					noProgressTicks = 0;
					return;
				}
				if (grounded()) {
					// 站在目标列却不是目标脚高（被别的方块垫住/卡住）：重新找路或放弃
					replanOrFail(level, "到了目标位置但高度不对");
					return;
				}
				// 还在目标格上方（刚跳上台阶/刚走完台阶）：让它自然落地，不算卡住、不重新找路
				verticalVelocity = Math.max(verticalVelocity - GRAVITY_PER_TICK, -MAX_FALL_SPEED);
				player.move(MoverType.SELF, new Vec3(0.0D, verticalVelocity, 0.0D));
				player.fallDistance = 0.0D;
				syncChunk();
				return;
			}
			replanOrFail(level, "路走完了却没到目标格");
			return;
		}

		BlockPos waypoint = path.get(0);
		double waypointFeet = WalkPath.standFeetY(level, waypoint);
		if (Double.isNaN(waypointFeet)) {
			replanOrFail(level, "路点已经不能站人");
			return;
		}
		double dx = waypoint.getX() + 0.5D - feet.x;
		double dz = waypoint.getZ() + 0.5D - feet.z;
		double flat = Math.sqrt(dx * dx + dz * dz);
		// 0.5 以内的小台阶（地毯/半砖等）交给原版 move 的台阶判定自动走上去；
		// 超过 0.55 才起跳（留一点余量，避免踩在原版最大台阶高度 0.6 的边缘上被卡住）
		boolean wantJump = waypointFeet > feet.y + 0.55D;

		boolean standing = grounded();
		if (standing) {
			verticalVelocity = wantJump ? JUMP_VELOCITY : 0.0D;
		} else {
			verticalVelocity = Math.max(verticalVelocity - GRAVITY_PER_TICK, -MAX_FALL_SPEED);
		}

		double moveX = flat <= 1.0E-4D ? 0.0D : dx / flat * Math.min(SPEED_PER_TICK, flat);
		double moveZ = flat <= 1.0E-4D ? 0.0D : dz / flat * Math.min(SPEED_PER_TICK, flat);

		// 原版 Entity.collide 的 step-up 判定要求 onGround()==true 或正在下落；我们着地时 vy=0 且
		// 每 tick 把 deltaMovement 清零，原版 onGround 会被算成 false，地毯/半砖这类小台阶就迈不上去。
		// 这里把模组自己的落地判定同步给原版，让 step-up 能正常把 0.06~0.6 高的小台阶走上/走下。
		player.setOnGround(standing);
		// 交给原版实体运动处理：带方块碰撞、带台阶判定，穿不过箱子也穿不过墙
		player.move(MoverType.SELF, new Vec3(moveX, verticalVelocity, moveZ));
		player.fallDistance = 0.0D;
		syncChunk();

		if (flat > 1.0E-4D) {
			setRotation((float) Math.toDegrees(Math.atan2(-moveX, moveZ)));
		}

		// 掉出路线太远（走到空洞里、掉崖、掉虚空）：重新找路；找不到就放弃这个目标，绝不再瞬移
		if (position().y < waypoint.getY() - 6.0D) {
			replanOrFail(level, "偏离路线（掉得太深）");
			return;
		}

		if (DEBUG_MOVE && (debugTicks++ % 20) == 0) {
			com.sqbot.SqBotMod.LOGGER.info("[sq] move wp={} feet={} onGround={} vy={} wantJump={} pathLeft={} touched={}",
					waypoint, position(), player.onGround(), verticalVelocity, wantJump, path.size(),
					player.horizontalCollision);
		}

		// 用「有没有离当前路点更近」判断卡住：跳台阶时高度在变、会尽量靠近路点，不会被误判；
		// 被墙/箱子挡死或原地跳不上去时，离路点不再变近，累计到上限就重新找路。
		double remaining = position().distanceToSqr(Vec3.atBottomCenterOf(waypoint));
		if (remaining < bestWaypointDistSq - PROGRESS_EPSILON_SQR) {
			bestWaypointDistSq = remaining;
			noProgressTicks = 0;
		} else if (++noProgressTicks >= NO_PROGRESS_LIMIT) {
			noProgressTicks = 0;
			replanOrFail(level, "被挡住，走不过去");
		}
	}

	/**
	 * 重新找一条路；已经连续失败太多次就直接放弃这个目标（让任务换下一个箱子），不瞬移。
	 */
	private void replanOrFail(ServerLevel level, String reason) {
		logStuck(reason);
		replans++;
		if (replans > MAX_REPLANS || !planPath(level)) {
			failMove(reason);
		}
	}

	/** 卡住/重寻路时的现场日志：位置、所在方块、脚下方块、当前路点及其脚高，方便定位是哪一格过不去。 */
	private void logStuck(String reason) {
		BlockPos cell = player.blockPosition();
		BlockPos below = BlockPos.containing(player.getX(), player.getY() - 0.01D, player.getZ());
		String waypointText = "无";
		String waypointFeetText = "-";
		if (!path.isEmpty()) {
			BlockPos waypoint = path.get(0);
			double waypointFeet = WalkPath.standFeetY(level(), waypoint);
			waypointText = waypoint.toShortString();
			waypointFeetText = Double.isNaN(waypointFeet) ? "NaN" : String.format("%.2f", waypointFeet);
		}
		com.sqbot.SqBotMod.LOGGER.info(
				"[sq] {} 卡住/重寻路（{}）：位置 ({},{},{})，所在格 {}={}，脚下 {}={}，当前路点 {}（脚高 {}），剩余路点 {}，目标 {}，已重寻路 {} 次",
				name(), reason, String.format("%.2f", player.getX()), String.format("%.2f", player.getY()),
				String.format("%.2f", player.getZ()), cell.toShortString(),
				level().getBlockState(cell).getBlock().getName().getString(), below.toShortString(),
				level().getBlockState(below).getBlock().getName().getString(), waypointText, waypointFeetText,
				path.size(), moveTarget == null ? "?" : moveTarget.toShortString(), replans + 1);
	}

	private void failMove(String reason) {
		moveFailed = true;
		arrived = false;
		path.clear();
		pathPlanned = true;
		noProgressTicks = 0;
		bestWaypointDistSq = Double.MAX_VALUE;
		verticalVelocity = 0.0D;
		com.sqbot.SqBotMod.LOGGER.info("[sq] {} 放弃前往 {}：{}；当前位置 ({},{},{})，所在格 {}", name(),
				moveTarget == null ? "?" : moveTarget.toShortString(), reason,
				String.format("%.2f", player.getX()), String.format("%.2f", player.getY()),
				String.format("%.2f", player.getZ()), player.blockPosition().toShortString());
	}

	/**
	 * 自己判定有没有踩在地上：检查脚底正下方 2cm 内有没有真实碰撞体（支撑面）。
	 *
	 * <p>不能只看「脚下那一格有没有方块」：从箱子顶走到地毯上方时，脚下那一格是地毯方块
	 * （有碰撞体），但假人的脚还悬在地毯顶面以上约 0.94 格；那样会被误判成站地、竖直速度保持 0，
	 * 人就浮在半空走不下来。这里要求支撑面就在脚底，才会算站着。</p>
	 */
	private boolean grounded() {
		double half = 0.3D - 1.0E-4D;
		AABB support = new AABB(player.getX() - half, player.getY() - 0.02D, player.getZ() - half,
				player.getX() + half, player.getY(), player.getZ() + half);
		return !level().noCollision(support);
	}

	/** 脚底现在有没有真实支撑；没有就是悬空/正在下落，任务应等它落地再选站位。 */
	public boolean isGrounded() {
		return grounded();
	}

	private boolean planPath(ServerLevel level) {
		pathPlanned = true;
		bestWaypointDistSq = Double.MAX_VALUE;
		noProgressTicks = 0;
		if (moveTarget == null) {
			path = new ArrayList<>();
			return false;
		}
		List<BlockPos> found = WalkPath.find(level, player.blockPosition(), moveTarget, WalkPath.DEFAULT_MAX_NODES);
		if (found == null) {
			// 找不到路就标记失败，由任务决定跳过这个箱子；不再退化成“直奔目标、撞墙后瞬移”
			path = new ArrayList<>();
			return false;
		}
		path = new ArrayList<>(found);
		return true;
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
	 * 箱子旁边所有「真的站得进去、眼睛也看得见箱子」的候选站位，按优先级排好：
	 * 同一层的四个相邻格 → 下一层的四个相邻格（站在下方抬头取）→ 上一层的四个相邻格（站在上方取）
	 * → 同层水平距离 2~3 格的附近格（正前方被漏斗等占住时退一步站到过道里）
	 * → 再往下的 2~5 格（整面箱子墙时沿着旁边往下找地面）。同一优先级里离 {@code from} 近的在前。
	 *
	 * <p>找不到就返回空列表——<b>不会</b>再退回 {@code box.above()} 这种可能是箱子本身/
	 * 方块内部的格子（旧版会因此把假人塞进箱子里）。</p>
	 */
	public static List<BlockPos> standCandidatesNear(ServerLevel level, BlockPos box, Vec3 from) {
		List<BlockPos> result = new ArrayList<>();
		for (int tier = 0; tier <= 2; tier++) {
			List<BlockPos> sameTier = new ArrayList<>();
			for (Direction direction : Direction.Plane.HORIZONTAL) {
				BlockPos candidate = box.relative(direction);
				if (tier == 1) {
					candidate = candidate.below();
				} else if (tier == 2) {
					candidate = candidate.above();
				}
				// 不做视线采样：模组开盖用方块事件，不依赖真实射线点击；只要这格站得住、
				// 去得到，就能从这一面打开箱子（箱子正上方有箱子/前方有漏斗时也不会误判）
				if (isValidStand(level, candidate, box)) {
					sameTier.add(candidate);
				}
			}
			sameTier.sort(Comparator.comparingDouble(c -> from.distanceToSqr(Vec3.atBottomCenterOf(c))));
			result.addAll(sameTier);
		}
		// 四周同层相邻格都站不了（例如箱子正前方一格是漏斗，而漏斗格净空不够站人）：
		// 退一步站到箱子同层、水平距离 2~3 格的过道里，用方块事件打开箱子。
		for (int radius = 2; radius <= 3; radius++) {
			List<BlockPos> sameTier = new ArrayList<>();
			for (int dx = -radius; dx <= radius; dx++) {
				for (int dz = -radius; dz <= radius; dz++) {
					if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
						continue;
					}
					BlockPos candidate = box.offset(dx, 0, dz);
					if (isValidStand(level, candidate, box)) {
						sameTier.add(candidate);
					}
				}
			}
			sameTier.sort(Comparator.comparingDouble(c -> from.distanceToSqr(Vec3.atBottomCenterOf(c))));
			result.addAll(sameTier);
		}
		// 四周在箱子那一层、上一层、下一层都站不住（比如整面 5 层高的箱子墙）：
		// 沿着箱子旁边往下找，直到找到真正能站的地面，站在那儿抬头取
		for (int down = 2; down <= 5; down++) {
			List<BlockPos> sameTier = new ArrayList<>();
			for (Direction direction : Direction.Plane.HORIZONTAL) {
				BlockPos candidate = box.relative(direction).below(down);
				if (isValidStand(level, candidate, box)) {
					sameTier.add(candidate);
				}
			}
			sameTier.sort(Comparator.comparingDouble(c -> from.distanceToSqr(Vec3.atBottomCenterOf(c))));
			result.addAll(sameTier);
		}
		return result;
	}

	/** 最合适的站位；一个合格的都没有就返回 {@code null}（由任务跳过这个箱子）。 */
	public static BlockPos standPointNear(ServerLevel level, BlockPos box, Vec3 from) {
		List<BlockPos> candidates = standCandidatesNear(level, box, from);
		return candidates.isEmpty() ? null : candidates.get(0);
	}

	public static BlockPos standPointNear(ServerLevel level, BlockPos box) {
		return standPointNear(level, box, Vec3.atCenterOf(box));
	}

	/** 站得住、区块已加载，才算是能开这个箱子的站位（模组用方块事件开盖，不要求射线可见）。 */
	private static boolean isValidStand(ServerLevel level, BlockPos stand, BlockPos box) {
		if (stand.equals(box) || !level.isLoaded(box)) {
			return false;
		}
		return WalkPath.canStand(level, stand);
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
