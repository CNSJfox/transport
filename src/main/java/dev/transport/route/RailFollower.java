package dev.transport.route;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.PoweredRailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Rail-follow autopilot: while a player rides a minecart the cart is driven block by block along the
 * rails, so curves and slopes are not bound by the vanilla 8 blocks/s switching limit.
 */
public final class RailFollower {
	private record State(BlockPos rail, BlockPos target) {
	}

	private static final Map<Integer, State> STATES = new HashMap<>();
	/** Last real travel direction, so a cart starting from standstill never picks the block behind. */
	private static final Map<Integer, Vec3> LAST_DIR = new HashMap<>();
	/** 播报"真实移速"用的采样：{x, y, z, tick}，每 10 tick 换一次。 */
	private static final Map<Integer, double[]> SPEED_SAMPLE = new HashMap<>();
	/** 斜轨上交给原版物理时给的水平速度（格/tick）；够冲上坡又不会脱轨。 */
	private static final double CLIMB_SPEED = 0.45;
	/** 上一 tick 的车位置：到站判定要按"这一 tick 走过的线段"算，否则高速时会直接穿过站点。 */
	private static final Map<Integer, Vec3> PREV_POS = new HashMap<>();
	/** 上一次看到的线路方向：用来检测"方向被反转"（R / dir / 终点站折返）。 */
	private static final Map<Integer, Vec3> LAST_LINE_DIR = new HashMap<>();
	/** 方向反转后的"稳车"倒计时：先停几 tick 再走，避免在终点站来回抽搐。 */
	private static final Map<Integer, Integer> REVERSAL_HOLD = new HashMap<>();

	/** 线路 id → 站点在折线上的下标；stamp 变化（点数/站点数变了）时重算。 */
	private static final Map<String, int[]> STATION_INDEX = new HashMap<>();
	private static final Map<String, Long> STATION_INDEX_STAMP = new HashMap<>();

	/**
	 * 到站判定的水平距离（格）。
	 *
	 * <p>配合进站软刹（速度按剩余距离线性压到 0）一起工作：真正停在站点方块中心附近，
	 * 不再是以前那样离站 2 格就急停（看起来像永远差 2 格没进站）。
	 */
	private static final double ARRIVE_RADIUS = 0.15;

	/**
	 * 本次驾驶的目的地站点（"跨站不停车"）：只有被选中的站点才停车，沿途站点直接通过。
	 *
	 * <p>由 {@code /Transport drawing railline station goto <线路> <站点>} 设置，运行时有效（不落盘）。
	 */
	private record Destination(String lineId, String stationName, int x, int y, int z,
			boolean backwards) {
	}

	private static final Map<Integer, Destination> DESTINATIONS = new HashMap<>();
	/** 连续下坡 tick 数：只有"长下坡 + 超速"才允许冲出轨道。 */
	private static final Map<Integer, Integer> DOWNHILL_RUN = new HashMap<>();
	/** 已到站、停住不动的车 → 站点名；解除前不驱动，等玩家下车或执行 station resume。 */
	private static final Map<Integer, String> HOLD = new HashMap<>();
	/**
	 * 到站/发车后临时"豁免站点停车"的位置：车辆离开这个点 6 格内不再被未通电动力轨锁停，
	 * 否则 resume 之后下一 tick 又会被同一个站点锁回去，永远开不走。
	 */
	private static final Map<Integer, BlockPos> STATION_GRACE = new HashMap<>();

	private RailFollower() {
	}

	/**
	 * 给"玩家正坐着的矿车"设置目的站点。
	 *
	 * <p>目的站默认必须是**运行方向前方**的站点；只有车已经到终点站（前方没有站）时，
	 * 指令层才允许反方向发车（{@code backwards=true}），相当于终点站折返。
	 *
	 * @return 失败原因；成功返回 {@code ""}
	 */
	public static String setDestination(ServerPlayer player, RailLineData.RailLine line,
			RailLineData.Station station, boolean backwards) {
		if (!(player.getVehicle() instanceof AbstractMinecart cart)) {
			return "need_cart";
		}
		if (!dev.transport.TransportConfig.get().railFollow) {
			return "autopilot_off";
		}
		DESTINATIONS.put(cart.getId(), new Destination(line.id(), station.name(), station.x(),
				station.y(), station.z(), backwards));
		HOLD.remove(cart.getId());
		STATES.remove(cart.getId());
		return "";
	}

	/** 让停住的车继续走（玩家下车后自动失效）。 */
	public static boolean resume(ServerPlayer player) {
		if (!(player.getVehicle() instanceof AbstractMinecart cart)) {
			return false;
		}
		boolean resumed = HOLD.remove(cart.getId()) != null;
		if (resumed) {
			// 发车后先豁免"未通电动力轨站点停车"，等车开出去 6 格再恢复判定。
			STATION_GRACE.put(cart.getId(), cart.blockPosition());
		}
		return resumed;
	}

	/** 车是否还在"刚发车/刚到达"的豁免范围内（离开 6 格后自动清除）。 */
	private static boolean insideStationGrace(AbstractMinecart cart) {
		BlockPos grace = STATION_GRACE.get(cart.getId());
		if (grace == null) {
			return false;
		}
		if (grace.distSqr(cart.blockPosition()) > 36.0) {
			STATION_GRACE.remove(cart.getId());
			return false;
		}
		return true;
	}

	/** 取消本次驾驶的目的地（车继续沿线路方向走，不停站）。 */
	public static boolean cancelDestination(ServerPlayer player) {
		if (!(player.getVehicle() instanceof AbstractMinecart cart)) {
			return false;
		}
		HOLD.remove(cart.getId());
		return DESTINATIONS.remove(cart.getId()) != null;
	}

	/** 当前车停靠的站点名；没停靠时返回 null。 */
	public static String heldStation(ServerPlayer player) {
		if (!(player.getVehicle() instanceof AbstractMinecart cart)) {
			return null;
		}
		return HOLD.get(cart.getId());
	}

	/** 缓存每条线路"站点 → 折线下标"，避免每 10 tick 做 点数×站点数 的扫描。 */
	private static int[] stationIndices(RailLineData.RailLine line) {
		long stamp = line.points().size() * 31L + line.stationsOrEmpty().size();
		Long cached = STATION_INDEX_STAMP.get(line.id());
		if (cached != null && cached == stamp) {
			return STATION_INDEX.get(line.id());
		}
		int[] indices = new int[line.stationsOrEmpty().size()];
		for (int s = 0; s < indices.length; s++) {
			var station = line.stationsOrEmpty().get(s);
			int found = -1;
			for (int i = 0; i < line.points().size(); i++) {
				var point = line.points().get(i);
				if (point.x() == station.x() && point.y() == station.y()
						&& point.z() == station.z()) {
					found = i;
					break;
				}
			}
			indices[s] = found;
		}
		STATION_INDEX.put(line.id(), indices);
		STATION_INDEX_STAMP.put(line.id(), stamp);
		return indices;
	}

	/** 水平面上，点 (px,pz) 到线段 (ax,az)-(bx,bz) 的最近距离。 */
	private static double distanceToSegment(double ax, double az, double bx, double bz, double px,
			double pz) {
		double dx = bx - ax;
		double dz = bz - az;
		double lengthSqr = dx * dx + dz * dz;
		double t = lengthSqr < 1.0E-9 ? 0.0 : ((px - ax) * dx + (pz - az) * dz) / lengthSqr;
		t = Math.max(0.0, Math.min(1.0, t));
		return Math.hypot(px - (ax + dx * t), pz - (az + dz * t));
	}

	/** 到站：就地停车（不传送，避免同名站/绑定复线把车吸到另一站台）、清零速度，进入 HOLD。 */
	private static void arrive(ServerPlayer player, AbstractMinecart cart, Destination destination) {
		cart.setDeltaMovement(0.0, 0.0, 0.0);
		cart.hurtMarked = true;
		sync(player, cart);
		PREV_POS.remove(cart.getId());
		DESTINATIONS.remove(cart.getId());
		HOLD.put(cart.getId(), destination.stationName());
		STATION_GRACE.put(cart.getId(), cart.blockPosition());
		STATES.remove(cart.getId());
		SPEED_SAMPLE.remove(cart.getId());
		dev.transport.util.Localizer.actionBar(player, Component.translatable(
				"transport.railline.station_arrived", destination.stationName()));
		// 停掉行驶音：行驶中每 30 tick 会把矿车行驶声重新发给玩家，不主动发停止包的话
		// 到站后声音还会一直响到自然结束，听起来像"到站了还在开"。
		player.connection.send(new ClientboundStopSoundPacket(
				SoundEvents.MINECART_INSIDE.location(), SoundSource.NEUTRAL));
		// 到站提示音（只放给本人，音高稍低）
		player.level().playSound(null, player.blockPosition(),
				net.minecraft.sounds.SoundEvents.NOTE_BLOCK_BELL.value(), net.minecraft.sounds.SoundSource.NEUTRAL,
				2.0f, 0.8f);
	}

	/**
	 * 到站距离：**同名站点全部算数**。
	 *
	 * <p>绑定复线时两条线各自有同名站点（坐标吸附到各自轨道上，可能相差几格），
	 * 以前只拿目的站那一份坐标比 2 格，车走在另一条线上就永远"到站不停"。
	 */
	private static double arrivalDistance(ServerLevel level, AbstractMinecart cart,
			Destination destination, Vec3 previous) {
		double cx = cart.getX();
		double cz = cart.getZ();
		double best = Double.MAX_VALUE;
		var server = level.getServer();
		if (server != null) {
			String dimension = level.dimension().identifier().toString();
			for (RailLineData.RailLine line : RailLineData.get(server).lines()) {
				if (!line.dimension().equals(dimension)) {
					continue;
				}
				for (RailLineData.Station station : line.stationsOrEmpty()) {
					if (!station.name().equals(destination.stationName())) {
						continue;
					}
					double distance = previous == null
							? Math.hypot(cx - (station.x() + 0.5), cz - (station.z() + 0.5))
							: distanceToSegment(previous.x, previous.z, cx, cz, station.x() + 0.5,
									station.z() + 0.5);
					best = Math.min(best, distance);
				}
			}
		}
		if (best == Double.MAX_VALUE) {
			best = previous == null
					? Math.hypot(cx - (destination.x() + 0.5), cz - (destination.z() + 0.5))
					: distanceToSegment(previous.x, previous.z, cx, cz, destination.x() + 0.5,
							destination.z() + 0.5);
		}
		return best;
	}

	/**
	 * 线段 from→to（水平）是否经过目的站同名站；命中时返回"车应该停在的"站点中心（y 用 to.y）。
	 *
	 * <p>平轨一 tick 往往要跨好几格，还可能在一个 tick 内拐弯（多段折线合成一条直线段）。
	 * 只在 tick 之间用直线段判到站会漏掉拐角站点和终点最后一段，这里改成每一步都查。
	 */
	private static Vec3 stationHit(ServerLevel level, Destination destination, Vec3 from, Vec3 to) {
		double best = Double.MAX_VALUE;
		Vec3 hit = null;
		var server = level.getServer();
		if (server != null) {
			String dimension = level.dimension().identifier().toString();
			for (RailLineData.RailLine line : RailLineData.get(server).lines()) {
				if (!line.dimension().equals(dimension)) {
					continue;
				}
				for (RailLineData.Station station : line.stationsOrEmpty()) {
					if (!station.name().equals(destination.stationName())) {
						continue;
					}
					double distance = distanceToSegment(from.x, from.z, to.x, to.z,
							station.x() + 0.5, station.z() + 0.5);
					if (distance <= ARRIVE_RADIUS && distance < best) {
						best = distance;
						hit = new Vec3(station.x() + 0.5, to.y, station.z() + 0.5);
					}
				}
			}
		}
		if (hit == null) {
			double distance = distanceToSegment(from.x, from.z, to.x, to.z,
					destination.x() + 0.5, destination.z() + 0.5);
			if (distance <= ARRIVE_RADIUS) {
				hit = new Vec3(destination.x() + 0.5, to.y, destination.z() + 0.5);
			}
		}
		return hit;
	}

	/** 玩家个人自动驾驶速度上限（格/秒）；外加上限永远是服务器配置。 */
	private static final Map<java.util.UUID, Double> PLAYER_SPEED = new HashMap<>();

	/** 玩家实际可用速度：min(个人设置, 服务器 maxMinecartSpeed)。 */
	public static double speedFor(java.util.UUID player) {
		double server = Math.max(0.05, dev.transport.TransportConfig.get().maxMinecartSpeed);
		return Math.max(0.05, Math.min(PLAYER_SPEED.getOrDefault(player, server), server));
	}

	/** 清除个人速度 → 自动跟随服务器速度。 */
	public static void clearPlayerSpeed(java.util.UUID player) {
		PLAYER_SPEED.remove(player);
	}

	/** 设置个人速度（自动夹到服务器上限内）。 */
	public static void setPlayerSpeed(java.util.UUID player, double blocksPerSecond) {
		double server = Math.max(0.05, dev.transport.TransportConfig.get().maxMinecartSpeed);
		PLAYER_SPEED.put(player, Math.max(1.0, Math.min(blocksPerSecond, server)));
	}

	/** 关掉自动驾驶的玩家；只影响这个人自己坐的车，不影响别人。 */
	private static final java.util.Set<java.util.UUID> DISABLED = new java.util.HashSet<>();

	/** 这辆矿车当前是否由自动驾驶驱动（决定要不要放宽原版限速）。 */
	public static boolean isDriven(int cartId) {
		return STATES.containsKey(cartId) || HOLD.containsKey(cartId);
	}

	/** 玩家自己开关铁路自动驾驶；关掉后他的车不再被驱动（原版物理照常，可手动推）。 */
	public static boolean isEnabled(java.util.UUID player) {
		return !DISABLED.contains(player);
	}

	/** 返回 true 表示这次是"打开"，false 表示"关掉"。 */
	public static boolean toggle(java.util.UUID player, boolean enabled) {
		if (enabled) {
			DISABLED.remove(player);
		} else {
			DISABLED.add(player);
		}
		return enabled;
	}

	public static void tick(MinecraftServer server) {
		if (!dev.transport.TransportConfig.get().railFollow) {
			STATES.clear();
			LAST_DIR.clear();
			SPEED_SAMPLE.clear();
			DESTINATIONS.clear();
			HOLD.clear();
			STATION_GRACE.clear();
			LAST_LINE_DIR.clear();
			REVERSAL_HOLD.clear();
			PREV_POS.clear();
			return;
		}
		// 只保留"还坐在车上"的运行时状态，玩家下车后目的地/停车状态自动失效。
		java.util.Set<Integer> riding = new java.util.HashSet<>();
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (player.getVehicle() instanceof AbstractMinecart cart) {
				riding.add(cart.getId());
				if (!isEnabled(player.getUUID())) {
					// 玩家关掉了自动驾驶：这辆车不驱动，只清掉旧状态（原地可手动推）。
					STATES.remove(cart.getId());
					DESTINATIONS.remove(player.getUUID());
					HOLD.remove(cart.getId());
					continue;
				}
				follow(player, cart);
			}
		}
		DESTINATIONS.keySet().retainAll(riding);
		HOLD.keySet().retainAll(riding);
		STATION_GRACE.keySet().retainAll(riding);
		LAST_LINE_DIR.keySet().retainAll(riding);
		REVERSAL_HOLD.keySet().retainAll(riding);
		PREV_POS.keySet().retainAll(riding);
	}

	private static void follow(ServerPlayer player, AbstractMinecart cart) {
		ServerLevel level = (ServerLevel) cart.level();
		BlockPos rail = findRail(cart);
		if (rail == null) {
			STATES.remove(cart.getId());
			return;
		}
		// 到站后停住：不驱动、只保持速度为零，等玩家下车或 station resume。
		if (HOLD.containsKey(cart.getId())) {
			cart.setDeltaMovement(0.0, 0.0, 0.0);
			sync(player, cart);
			return;
		}
		Destination destination = DESTINATIONS.get(cart.getId());
		// 没指定目的站就不发车（默认行为）：玩家一上车车自己跑起来，会被当成 bug。
		// 想恢复"上车即沿线路方向开"，把 config 里 railDriveWithoutDestination 设为 true。
		if (destination == null && !dev.transport.TransportConfig.get().railDriveWithoutDestination) {
			// 开着自动驾驶但还没设目的地：**不接管车**，玩家可以照常手动推/乘。
			STATES.remove(cart.getId());
			if (cart.tickCount % 40 == 0) {
				dev.transport.util.Localizer.actionBar(player, Component.translatable(
						"transport.railline.station_need_destination"));
			}
			return;
		}
		// 到站判定不能只看"当前点"：平轨一 tick 可以跨好几格（maxMinecartSpeed/20），
		// 高速时采样点会整个跳过站点半径，表现就是"到站不停、一路开到终点站"。
		// 这里改成算"上一 tick → 现在 这条线段"到站点的最近距离。
		Vec3 previous = PREV_POS.get(cart.getId());
		if (destination != null) {
			double distance = arrivalDistance(level, cart, destination, previous);
			if (distance <= ARRIVE_RADIUS) {
				arrive(player, cart, destination);
				return;
			}
		}
		PREV_POS.put(cart.getId(), cart.position());
		var station = stationCentre(cart);
		// 站点停车只在明确开启 stopAtUnpoweredRail 时才生效。
		// 以前这里只看"铁路自动驾驶开着"，于是一排没通电的动力轨（矿车坡道最常见做法）会被当成车站，
		// 车一上去就被锁在中心——表现就是"上坡上不去"。
		//
		// 两个"直接跳过"的例外：
		//   1) 本次驾驶设了目的站（跨站不停车）：沿途的未通电动力轨一律不停，只有目的站会停；
		//   2) 刚刚从站点发车/到站后的 6 格内：否则 resume 之后下一 tick 又被同一个站点锁回去。
		if (destination == null && station != null
				&& dev.transport.TransportConfig.get().stopAtUnpoweredRail
				&& !insideStationGrace(cart)) {
			// Autopilot honours station rails: park in the middle of the unpowered run.
			cart.setPos(station.x, cart.getY(), station.z);
			cart.setDeltaMovement(0.0, 0.0, 0.0);
			sync(player, cart);
			return;
		}
		State state = STATES.get(cart.getId());
		if (state == null || !state.rail().equals(rail)) {
			state = new State(rail, null);
		}
		Vec3 pos = cart.position();
		Vec3 motion = cart.getDeltaMovement();
		Vec3 flatMotion = new Vec3(motion.x, 0.0, motion.z);
		if (flatMotion.lengthSqr() > 1.0E-4) {
			LAST_DIR.put(cart.getId(), flatMotion.normalize());
		}
		Vec3 direction = flatMotion.lengthSqr() > 1.0E-4 ? flatMotion.normalize()
				: LAST_DIR.getOrDefault(cart.getId(), Vec3.ZERO);
		// 这条轨道属于某条铁路线时，线路方向优先：岔路口按 R 设的方向走，而不是按"当前惯性"。
		Vec3 lineDirection = railLineDirection(level, rail);
		// 终点站折返：这趟车按相反方向开（只影响本次驾驶，不改存档里的 reversed）。
		if (lineDirection != null && destination != null && destination.backwards()) {
			lineDirection = lineDirection.scale(-1.0);
		}
		// 方向反转保护：R / dir / 终点站折返会让线路方向突然掉头。
		// 这时如果继续按旧目标和旧惯性走，车会在两格之间来回"抽搐"（每 tick 换一个目标）。
		// 做法：检测到掉头 → 清零速度、丢掉旧目标，静止 6 tick 后按新方向重新起步。
		if (lineDirection != null) {
			Vec3 previousLineDir = LAST_LINE_DIR.put(cart.getId(), lineDirection);
			if (previousLineDir != null && previousLineDir.dot(lineDirection) < -0.5
					&& !REVERSAL_HOLD.containsKey(cart.getId())) {
				REVERSAL_HOLD.put(cart.getId(), 6);
				STATES.remove(cart.getId());
				// 关键：不要清空方向再"重新猜"，否则在尽头（只有一个邻居）时会在前后两格之间来回。
				// 直接把行驶方向设成新的线路方向，next() 的评分就有确定的偏好。
				LAST_DIR.put(cart.getId(), lineDirection);
			}
		}
		Integer holdTicks = REVERSAL_HOLD.get(cart.getId());
		if (holdTicks != null) {
			if (holdTicks <= 1) {
				REVERSAL_HOLD.remove(cart.getId());
			} else {
				REVERSAL_HOLD.put(cart.getId(), holdTicks - 1);
			}
			cart.setDeltaMovement(0.0, 0.0, 0.0);
			cart.hurtMarked = true;
			sync(player, cart);
			return;
		}
		if (lineDirection != null && direction == Vec3.ZERO) {
			direction = lineDirection;
		}

		BlockPos target = state.target();
		if (target == null || pos.distanceTo(center(target)) < 0.35) {
			target = next(level, rail, direction, lineDirection);
			if (target == null) {
				STATES.put(cart.getId(), new State(rail, null));
				return;
			}
		}
		Vec3 aim = center(target);
		double speed = Math.max(0.05, speedFor(player.getUUID()) / 20.0);
		// 斜轨（或者下一格与当前高度不同）：**不要**摆位置，只给水平速度，让原版 moveAlongTrack
		// 把车沿着斜面推上去。我们自己的"摆位置"是在方块中心之间跳跃，而斜轨的车必须贴着轨道表面
		// 走：摆高一点车会悬空再被重力拉下来（表现为"冲上一格又慢慢掉回来"），摆平一点又会被坡道
		// 下方的实心方块顶住（表现为"坡脚完全不动"）。坡道只能交给物理。
		if (isSlopeSegment(level, rail, pos, aim)) {
			climbByPhysics(cart, player, rail, target, pos, aim);
			return;
		}
		// 平轨：一 tick 允许跨多格。maxMinecartSpeed 是"格/秒"，除以 20 是每 tick 的预算；
		// 旧实现每 tick 只走到"下一格中心"就停（最多约 1 格/tick = 20 格/秒），所以永远到不了
		// 配置的 64 格/秒。这里把预算花完为止，一格一格往前推进。
		double budget = speed;
		// 进站平滑减速：快到目的站时按剩余距离线性压速度，到站刚好为 0。
		// 所有速度下都生效（以前 ≤20 格/秒不刹，靠 2 格判定急停，结果停在站前 2 格）。
		Destination brakeDestination = DESTINATIONS.get(cart.getId());
		if (brakeDestination != null && dev.transport.TransportConfig.get().railSoftBrake) {
			// 同名站都算（绑定复线各有一份坐标）：只按目的站那一份坐标算的话，
			// 车开在另一条线上时进站减速会失效，高速冲过终点站。
			double distance = arrivalDistance(level, cart, brakeDestination, null);
			double speedPerSecond = speed * 20.0;
			double brakeStart = Math.max(2.5, Math.min(20.0, speedPerSecond * 0.4));
			if (distance < brakeStart) {
				budget = Math.min(budget, Math.max(0.02, speed * (distance / brakeStart)));
			}
		}
		// 高速转弯会出轨：在拐角前**减速**。看两步——当前段方向与下一段方向的夹角，
		// 夹角越大限速越低（90° 弯压到 0.55 格/tick，斜 45° 弯压到 0.9）。
		double turnScale = turnSpeedScale(level, rail, target, direction, lineDirection);
		if (turnScale < 1.0) {
			// 正常行驶（平轨/弯道）**绝不**出轨：只在长下坡超速时才放开车（见 climbByPhysics）。
			budget = Math.max(0.25, Math.min(budget, speed * turnScale));
		}
		Vec3 cursor = pos;
		BlockPos railCursor = rail;
		BlockPos targetCursor = target;
		Vec3 total = Vec3.ZERO;
		int guard = 96;
		boolean slopeAhead = false;
		while (budget > 1.0E-4 && guard-- > 0) {
			if (targetCursor == null) {
				Vec3 preferred = railCursor.equals(rail) ? lineDirection
						: railLineDirection(level, railCursor);
				targetCursor = next(level, railCursor, direction, preferred);
				if (targetCursor == null) {
					break;
				}
				if (isSlopeSegment(level, railCursor, cursor, center(targetCursor))) {
					// 前面是坡道：本 tick 就走到这里，下一 tick 再交给物理。
					slopeAhead = true;
					break;
				}
			}
			Vec3 legAim = center(targetCursor);
			double dx = legAim.x - cursor.x;
			double dz = legAim.z - cursor.z;
			double horizontal = Math.hypot(dx, dz);
			if (horizontal <= 1.0E-4) {
				railCursor = targetCursor;
				targetCursor = null;
				continue;
			}
			double step = Math.min(budget, horizontal);
			Vec3 nextCursor = new Vec3(cursor.x + dx / horizontal * step, cursor.y,
					cursor.z + dz / horizontal * step);
			if (destination != null) {
				Vec3 hit = stationHit(level, destination, cursor, nextCursor);
				if (hit != null) {
					// 走到站点中心再停：以前在 tick 边界用直线段判，跨格/拐弯时会漏掉终点站。
					cart.setPos(hit.x, hit.y, hit.z);
					arrive(player, cart, destination);
					return;
				}
			}
			total = total.add(nextCursor.subtract(cursor));
			cursor = nextCursor;
			budget -= step;
			if (step + 1.0E-4 >= horizontal) {
				// 到达这一格的中心：接着看下一格。
				railCursor = targetCursor;
				targetCursor = null;
			}
		}
		if (cursor.distanceToSqr(pos) < 1.0E-8) {
			// 一点都没挪（比如被卡住）：不要无限重试，交给下一 tick 重新判断。
			STATES.put(cart.getId(), new State(rail, target));
			return;
		}
		cart.setPos(cursor.x, cursor.y, cursor.z);
		if (total.lengthSqr() > 1.0E-6) {
			// 平轨：纵向速度保持原样（坡道分支已经把控制权交给物理了）。
			Vec3 unit = total.normalize();
			// 位置已经由 setPos 推进了 budget 格；如果这里再把速度设成 speed，
		// 原版实体 tick 会按速度再移动一次 → 实际速度约为目标的两倍（"设 70 却跑 100"）。
		// 所以只保留垂直分量，水平速度清零，位移完全由上面的 setPos 决定。
		cart.setDeltaMovement(0.0, cart.getDeltaMovement().y, 0.0);
			if (Math.hypot(unit.x, unit.z) > 1.0E-4) {
				LAST_DIR.put(cart.getId(), new Vec3(unit.x, 0.0, unit.z).normalize());
			}
		}
		sync(player, cart);
		double actualSpeed = showSpeed(player, cart, speed);
		playRunningSound(player, cart, actualSpeed);
		// 车组：车头移动完，把后面的空矿车沿同一条折线按固定间距摆过去。
		driveConvoy(level, cart);
		// targetCursor != null 表示"已经走到某个方块中心但还没到下一个"，下一 tick 继续。
		STATES.put(cart.getId(), new State(railCursor, targetCursor));
	}

	/** 车组上限：1 辆头车 + 3 辆挂车。 */
	private static final int CONVOY_SIZE = 4;
	/** 挂车间距（格）。 */
	private static final double CONVOY_SPACING = 2.0;

	/**
	 * 车组（方案 B）：车头沿折线走得快，挂车按"折线上落后 N 格的点"逐个摆过去。
	 *
	 * <p>只拉**空矿车**（车里有玩家的车自己会被单独驱动，避免互相抢控制权）；
	 * 找车头附近 12 格内、同一条线路上、位于车头**后方**的矿车，按距离从近到远排成挂车。
	 */
	private static void driveConvoy(ServerLevel level, AbstractMinecart leader) {
		String dimension = level.dimension().identifier().toString();
		var data = RailLineData.get(level.getServer());
		var candidates = RailLineIndex.candidates(data, dimension, leader.blockPosition());
		if (candidates.isEmpty()) {
			return;
		}
		// 找车头所在线路 + 折线下标
		RailLineData.RailLine line = null;
		int leaderIndex = -1;
		double best = 4.0 * 4.0;
		for (RailLineData.RailLine candidate : candidates) {
			var points = candidate.points();
			for (int i = 0; i < points.size(); i++) {
				var point = points.get(i);
				double distance = leader.blockPosition()
						.distSqr(new BlockPos(point.x(), point.y(), point.z()));
				if (distance < best) {
					best = distance;
					line = candidate;
					leaderIndex = i;
				}
			}
		}
		if (line == null || leaderIndex < 0) {
			return;
		}
		// 后方的空矿车（最多 3 辆），按距离车头的远近排序
		var followers = level.getEntitiesOfClass(AbstractMinecart.class,
				leader.getBoundingBox().inflate(12.0),
				cart -> cart != leader && cart.getPassengers().isEmpty());
		followers.sort(java.util.Comparator.comparingDouble(cart -> cart.distanceToSqr(leader)));
		int step = line.reversed() ? 1 : -1;
		int target = leaderIndex;
		int placed = 0;
		for (AbstractMinecart cart : followers) {
			if (placed >= CONVOY_SIZE - 1) {
				break;
			}
			// 折线上落后 spacing 的点（每点≈1 格）
			int offset = (int) Math.round(CONVOY_SPACING);
			target += step * offset;
			if (target < 0 || target >= line.points().size()) {
				break;
			}
			var point = line.points().get(target);
			cart.setPos(point.x() + 0.5, point.y() + 0.0625, point.z() + 0.5);
			cart.setDeltaMovement(0.0, 0.0, 0.0);
			cart.hurtMarked = true;
			placed++;
		}
	}

	/**
	 * 斜轨交给原版物理：只给水平速度，不摆位置。
	 *
	 * <p>（这是 0.20.2 起的做法；0.20.0/0.20.1 的"摆位置爬坡"分别表现为"坡脚卡死"和"冲一格又掉回来"。）
	 *
	 * <p>速度以前写死 {@code CLIMB_SPEED = 0.45}（9 格/秒），所以一上坡就比平轨（可达 64 格/秒）
	 * 明显掉速、下坡也被这个上限卡住。现在按配置的 {@code maxMinecartSpeed} 给坡道限速：
	 * 平轨预算的一半、最高 1.4 格/tick，并且**保留已有水平速度**（下坡/惯性不会被打回低速）。
	 */
	private static void climbByPhysics(AbstractMinecart cart, ServerPlayer player, BlockPos rail,
			BlockPos target, Vec3 pos, Vec3 aim) {
		double flatSpeed = Math.max(0.05, speedFor(player.getUUID()) / 20.0);
		// 坡道上水平速度给平轨的一半，最高 1.4 格/tick（28 格/秒）：再高就容易被原版坡道物理甩出轨。
		double slopeSpeed = Math.max(CLIMB_SPEED, Math.min(flatSpeed * 0.5, 1.4));
		// 下坡不再单独压到 0.9：拐角已有统一的限速（turnSpeedScale），这里保持坡道正常速度。
		boolean downhill = aim.y < pos.y - 1.0E-3;
		if (downhill) {
			int run = DOWNHILL_RUN.merge(cart.getId(), 1, Integer::sum);
			double current = Math.hypot(cart.getDeltaMovement().x, cart.getDeltaMovement().z);
			// 长下坡（>=40 tick ≈ 2 秒）且速度 > 1.5 格/tick → 冲出轨道（作为特性保留）。
			if (dev.transport.TransportConfig.get().railAllowDerail && run >= 40 && current > 1.5) {
				Vec3 flat2 = new Vec3(aim.x - pos.x, 0.0, aim.z - pos.z);
				if (flat2.lengthSqr() > 1.0E-6) {
					Vec3 unit = flat2.normalize();
					double launch = Math.max(current, 1.6);
					cart.setDeltaMovement(unit.x * launch, cart.getDeltaMovement().y, unit.z * launch);
				}
				DOWNHILL_RUN.remove(cart.getId());
				STATES.remove(cart.getId());
				DESTINATIONS.remove(player.getUUID());
				HOLD.remove(cart.getId());
				dev.transport.util.Localizer.send(player,
						net.minecraft.network.chat.Component.translatable("transport.railline.derail"));
				return;
			}
		} else {
			DOWNHILL_RUN.remove(cart.getId());
		}
		Vec3 flat = new Vec3(aim.x - pos.x, 0.0, aim.z - pos.z);
		if (flat.lengthSqr() > 1.0E-4) {
			Vec3 dir = flat.normalize();
			double current = Math.hypot(cart.getDeltaMovement().x, cart.getDeltaMovement().z);
			// 上/下坡都保留一点惯性，只夹在坡道速度的 1.25 倍以内（不再对下坡单独降速）。
			double speed = Math.min(Math.max(slopeSpeed, current), slopeSpeed * 1.25);
			cart.setDeltaMovement(dir.x * speed, cart.getDeltaMovement().y, dir.z * speed);
			LAST_DIR.put(cart.getId(), dir);
		}
		clampSpeed(cart, player);
		sync(player, cart);
		showSpeed(player, cart, slopeSpeed);
		STATES.put(cart.getId(), new State(rail, target));
	}

	/**
	 * 拐角限速系数：1.0 = 直行，越小弯越急。
	 *
	 * <p>做法是看"当前段"和"下一段"的方向夹角：90° 弯给 0.2 倍速（约 0.55 格/tick），
	 * 45° 弯给 0.45 倍，直行 1.0。高速时原版矿车在急弯会被甩出轨道，这一项就是把它压住。
	 */
	private static double turnSpeedScale(ServerLevel level, BlockPos rail, BlockPos target,
			Vec3 direction, Vec3 lineDirection) {
		if (target == null) {
			return 1.0;
		}
		Vec3 first = new Vec3(target.getX() + 0.5 - (rail.getX() + 0.5), 0.0,
				target.getZ() + 0.5 - (rail.getZ() + 0.5));
		if (first.lengthSqr() < 1.0E-6) {
			return 1.0;
		}
		BlockPos nextTarget = next(level, target, first.normalize(),
				lineDirection == null ? first.normalize() : lineDirection);
		if (nextTarget == null || nextTarget.equals(rail)) {
			return 1.0;
		}
		Vec3 second = new Vec3(nextTarget.getX() + 0.5 - target.getX() - 0.5, 0.0,
				nextTarget.getZ() + 0.5 - target.getZ() - 0.5);
		if (second.lengthSqr() < 1.0E-6) {
			return 1.0;
		}
		double cosine = Math.max(-1.0, Math.min(1.0, first.normalize().dot(second.normalize())));
		if (cosine > 0.95) {
			return 1.0;
		}
		if (cosine > 0.7) {
			return 0.45;
		}
		return 0.2;
	}

	/** 把水平速度夹到 maxMinecartSpeed 对应的格/tick（防止任何来源的超速）。 */
	private static void clampSpeed(AbstractMinecart cart, ServerPlayer player) {
		double limit = Math.max(0.05, speedFor(player.getUUID()) / 20.0);
		var motion = cart.getDeltaMovement();
		double horizontal = Math.hypot(motion.x, motion.z);
		if (horizontal > limit * 1.05) {
			double scale = (limit * 1.05) / horizontal;
			cart.setDeltaMovement(motion.x * scale, motion.y, motion.z * scale);
		}
	}

	/** 每 10 tick 播一次"真实移速" + 下一个站点：按这 10 tick 的实际位移算，不是配置里的目标速度。 */
	private static double showSpeed(ServerPlayer player, AbstractMinecart cart, double targetSpeed) {
		if (cart.tickCount % 10 != 0) {
			return -1.0;
		}
		double[] sample = SPEED_SAMPLE.get(cart.getId());
		double actual = 0.0;
		if (sample != null) {
			double ticks = Math.max(1.0, cart.tickCount - sample[3]);
			actual = Math.hypot(cart.getX() - sample[0], cart.getZ() - sample[2]) / ticks * 20.0;
		}
		SPEED_SAMPLE.put(cart.getId(), new double[] {cart.getX(), cart.getY(), cart.getZ(), cart.tickCount});
		var text = Component.translatable("transport.railline.hud_speed", String.format("%.1f", actual));
		String next = nextStationName((ServerLevel) cart.level(), cart);
		if (next != null) {
			text = text.copy().append(Component.translatable("transport.railline.next_station_suffix", next));
		}
		Destination destination = DESTINATIONS.get(cart.getId());
		if (destination != null) {
			text = text.copy().append(Component.translatable("transport.railline.hud_dest",
					destination.stationName()));
		}
		dev.transport.util.Localizer.actionBar(player, text);
		return actual;
	}

	/**
	 * 平轨高速行驶声（只发给乘坐者本人）。
	 *
	 * <p>平轨位移由 {@code setPos} 完成、水平速度每 tick 被清零，原版的
	 * {@code RidingMinecartSoundInstance} 按 {@code getDeltaMovement} 计算音量，
	 * 所以一直是静音——高速（70 格/秒）也听不到任何行驶声。这里按实际移速补一层单次
	 * {@code MINECART_INSIDE}：低于 15 格/秒不响，音量/音高随速度抬升，每约 1.5 秒一次
	 * （与音效时长同量级，不会叠成一堆声音）；只发给乘坐者，不影响旁人。
	 */
	private static void playRunningSound(ServerPlayer player, AbstractMinecart cart, double actualSpeed) {
		if (actualSpeed < 15.0 || cart.tickCount % 30 != 0) {
			return;
		}
		float volume = (float) Math.min(0.6, Math.max(0.0, (actualSpeed - 15.0) / 120.0));
		float pitch = (float) Math.min(1.2, Math.max(0.7, 0.8 + actualSpeed / 300.0));
		player.connection.send(new ClientboundSoundPacket(
				BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.MINECART_INSIDE),
				SoundSource.NEUTRAL, cart.getX(), cart.getY(), cart.getZ(), volume, pitch,
				player.getRandom().nextLong()));
	}

	/**
	 * 车前方（按当前行驶方向）最近的一个**命名站点**。
	 *
	 * <p>用途：坐上车时在行动条上告诉玩家"接下来会去哪个站"。设了目的站时按目的站的方向算，
	 * 否则按线路的 `reversed` 方向算。
	 */
	private static String nextStationName(ServerLevel level, AbstractMinecart cart) {
		var server = level.getServer();
		if (server == null) {
			return null;
		}
		String dimension = level.dimension().identifier().toString();
		RailLineData.RailLine best = null;
		int cartIndex = -1;
		double bestDistance = 4.0 * 4.0;
		// 报站优先锁定"本次目的地所在线路"：复线/并行线路靠得很近时，按最近点跨线取点会报错站。
		Destination currentDestination = DESTINATIONS.get(cart.getId());
		RailLineData.RailLine lockedLine = null;
		if (currentDestination != null) {
			for (RailLineData.RailLine candidate : RailLineData.get(server).lines()) {
				if (candidate.id().equals(currentDestination.lineId())) {
					lockedLine = candidate;
					break;
				}
			}
		}
		if (lockedLine != null) {
			double lockedBest = 12.0 * 12.0;
			int lockedIndex = -1;
			var lockedPoints = lockedLine.points();
			for (int i = 0; i < lockedPoints.size(); i++) {
				var point = lockedPoints.get(i);
				double distance = cart.blockPosition()
						.distSqr(new BlockPos(point.x(), point.y(), point.z()));
				if (distance <= lockedBest) {
					lockedBest = distance;
					lockedIndex = i;
				}
			}
			if (lockedIndex >= 0) {
				best = lockedLine;
				cartIndex = lockedIndex;
			} else {
				// 目的地线路不在附近：别锁死，回退全局搜索。
				lockedLine = null;
			}
		}
		for (RailLineData.RailLine line : RailLineData.get(server).lines()) {
			if (lockedLine != null || !line.dimension().equals(dimension)
					|| line.stationsOrEmpty().isEmpty()) {
				continue;
			}
			var points = line.points();
			for (int i = 0; i < points.size(); i++) {
				var point = points.get(i);
				double distance = cart.blockPosition()
						.distSqr(new BlockPos(point.x(), point.y(), point.z()));
				if (distance <= bestDistance) {
					bestDistance = distance;
					best = line;
					cartIndex = i;
				}
			}
		}
		if (best == null || cartIndex < 0) {
			return null;
		}
		// 报站方向：优先按"车实际从哪里来、现在往哪走"判断，避免和设定方向不一致时串向。
		Destination destination = DESTINATIONS.get(cart.getId());
		boolean forward = destination != null ? !destination.backwards() : !best.reversed();
		Vec3 previousPosition = PREV_POS.get(cart.getId());
		if (previousPosition != null) {
			int previousIndex = -1;
			double previousBest = 9.0 * 9.0;
			for (int i = 0; i < best.points().size(); i++) {
				var point = best.points().get(i);
				double dx = point.x() + 0.5 - previousPosition.x;
				double dz = point.z() + 0.5 - previousPosition.z;
				double squared = dx * dx + dz * dz;
				if (squared < previousBest) {
					previousBest = squared;
					previousIndex = i;
				}
			}
			if (previousIndex >= 0 && previousIndex != cartIndex
					&& Math.abs(previousIndex - cartIndex) <= 12) {
				forward = cartIndex > previousIndex;
			}
		}
		String next = null;
		int bestGap = Integer.MAX_VALUE;
		var points = best.points();
		int[] stationIndices = stationIndices(best);
		for (int s = 0; s < best.stationsOrEmpty().size(); s++) {
			var station = best.stationsOrEmpty().get(s);
			int index = s < stationIndices.length ? stationIndices[s] : -1;
			if (index < 0) {
				continue;
			}
			int gap = forward ? index - cartIndex : cartIndex - index;
			// gap<=2 表示车还在刚出站的那几格上，不要把它报成"下一站"。
			if (gap > 2 && gap < bestGap) {
				bestGap = gap;
				next = station.name();
			}
		}
		if (next == null && isLoop(best)) {
			// 环线：前方没有站（已经绕回起点附近）时就取环上"第一站"，避免报不出下一站。
			int smallest = Integer.MAX_VALUE;
			for (RailLineData.Station station : best.stationsOrEmpty()) {
				int index = -1;
				for (int i = 0; i < points.size(); i++) {
					var point = points.get(i);
					if (point.x() == station.x() && point.y() == station.y()
							&& point.z() == station.z()) {
						index = i;
						break;
					}
				}
				if (index >= 0 && index < smallest) {
					smallest = index;
					next = station.name();
				}
			}
		}
		return next;
	}

	/** 折线首尾相接（≤3 格）且足够长，视为环形线路。 */
	public static boolean isLoop(RailLineData.RailLine line) {
		var points = line.points();
		if (points.size() < 8) {
			return false;
		}
		var first = points.get(0);
		var last = points.get(points.size() - 1);
		return Math.hypot(first.x() - last.x(), first.z() - last.z()) <= 3.0;
	}

	/**
	 * 这一段是不是"要爬/下台阶"：当前所在轨道是斜轨，或目标方块在另一层高度。
	 *
	 * <p>命中时由原版物理接管，{@link #stepToward} 的摆位置逻辑必须让开（原因见调用处注释）。
	 */
	private static boolean isSlopeSegment(net.minecraft.world.level.Level level, BlockPos rail,
			Vec3 pos, Vec3 aim) {
		if (Math.abs(aim.y - pos.y) > 0.02) {
			return true;
		}
		var state = level.getBlockState(rail);
		if (state.getBlock() instanceof BaseRailBlock block
				&& state.getValue(block.getShapeProperty()).isSlope()) {
			return true;
		}
		return false;
	}

	/**
	 * 朝目标点走一步（只用于平轨）。
	 *
	 * <p>平轨上车可以在方块中心之间直接摆位置；坡道由原版物理驱动，不走这里。
	 */
	private static Vec3 stepToward(Vec3 pos, Vec3 aim, double speed) {
		double dx = aim.x - pos.x;
		double dz = aim.z - pos.z;
		double horizontal = Math.hypot(dx, dz);
		if (horizontal < 1.0E-4) {
			return aim;
		}
		double step = Math.min(speed, horizontal);
		return new Vec3(pos.x + dx / horizontal * step, pos.y, pos.z + dz / horizontal * step);
	}

	private static void sync(ServerPlayer player, AbstractMinecart cart) {
		cart.hurtMarked = true;
		if (player.connection != null) {
			player.connection.send(ClientboundMoveVehiclePacket.fromEntity(cart));
		}
	}

	/** Centre of the contiguous unpowered powered-rail run under the cart, or null. */
	private static Vec3 stationCentre(AbstractMinecart cart) {
		BlockPos railPos = findRail(cart);
		if (railPos == null) {
			return null;
		}
		BlockState state = cart.level().getBlockState(railPos);
		if (!(state.getBlock() instanceof PoweredRailBlock rail)
				|| state.getValue(PoweredRailBlock.POWERED)) {
			return null;
		}
		RailShape shape = state.getValue(rail.getShapeProperty());
		int dx = shape == RailShape.EAST_WEST ? 1 : 0;
		int dz = shape == RailShape.NORTH_SOUTH ? 1 : 0;
		if (dx == 0 && dz == 0) {
			return center(railPos);
		}
		BlockPos min = railPos;
		BlockPos max = railPos;
		for (int step = 1; step <= 64; step++) {
			BlockPos nextPos = railPos.offset(dx * step, 0, dz * step);
			if (!unpoweredStraight(cart, nextPos)) {
				break;
			}
			max = nextPos;
		}
		for (int step = 1; step <= 64; step++) {
			BlockPos nextPos = railPos.offset(-dx * step, 0, -dz * step);
			if (!unpoweredStraight(cart, nextPos)) {
				break;
			}
			min = nextPos;
		}
		return new Vec3((min.getX() + max.getX()) / 2.0 + 0.5, railPos.getY(),
				(min.getZ() + max.getZ()) / 2.0 + 0.5);
	}

	private static boolean unpoweredStraight(AbstractMinecart cart, BlockPos pos) {
		BlockState state = cart.level().getBlockState(pos);
		if (!(state.getBlock() instanceof PoweredRailBlock rail)
				|| state.getValue(PoweredRailBlock.POWERED)) {
			return false;
		}
		RailShape shape = state.getValue(rail.getShapeProperty());
		return shape == RailShape.EAST_WEST || shape == RailShape.NORTH_SOUTH;
	}

	private static Vec3 center(BlockPos pos) {
		return new Vec3(pos.getX() + 0.5, pos.getY() + 0.0625, pos.getZ() + 0.5);
	}

	private static BlockPos findRail(AbstractMinecart cart) {
		BlockPos base = cart.blockPosition();
		for (int dy = 0; dy >= -2; dy--) {
			BlockPos pos = base.offset(0, dy, 0);
			if (cart.level().getBlockState(pos).getBlock() instanceof BaseRailBlock) {
				return pos;
			}
		}
		return null;
	}

	/**
	 * 这条轨道所属铁路线的行进方向（已考虑 `reversed`）；不在任何线路上时返回 null。
	 *
	 * <p>折线点是"沿线路顺序"的（扫描时做过 {@code orderAlongTrack} 排序），所以取当前点相邻的
	 * 下一个点就是线路方向。距离超过 2.5 格视为不属于该线（避免相邻平行轨道误判）。
	 */
	private static Vec3 railLineDirection(net.minecraft.server.level.ServerLevel level,
			BlockPos rail) {
		var server = level.getServer();
		if (server == null) {
			return null;
		}
		String dimension = level.dimension().identifier().toString();
		RailLineData.RailLine best = null;
		int bestIndex = -1;
		double bestDistance = 2.5 * 2.5;
		// 先按区块拿候选线路（通常 1~2 条），避免每 tick 遍历所有线路的所有点。
		var data = RailLineData.get(server);
		List<RailLineData.RailLine> candidates = RailLineIndex.candidates(data, dimension, rail);
		for (RailLineData.RailLine line : candidates) {
			List<RailLineData.Point> points = line.points();
			for (int i = 0; i < points.size(); i++) {
				RailLineData.Point point = points.get(i);
				double distance = rail.distSqr(new BlockPos(point.x(), point.y(), point.z()));
				if (distance <= bestDistance) {
					bestDistance = distance;
					best = line;
					bestIndex = i;
				}
			}
		}
		if (best == null) {
			return null;
		}
		List<RailLineData.Point> points = best.points();
		double dx;
		double dz;
		if (bestIndex + 1 < points.size()) {
			dx = points.get(bestIndex + 1).x() - points.get(bestIndex).x();
			dz = points.get(bestIndex + 1).z() - points.get(bestIndex).z();
		} else if (bestIndex > 0) {
			dx = points.get(bestIndex).x() - points.get(bestIndex - 1).x();
			dz = points.get(bestIndex).z() - points.get(bestIndex - 1).z();
		} else {
			return null;
		}
		if (best.reversed()) {
			dx = -dx;
			dz = -dz;
		}
		double length = Math.hypot(dx, dz);
		if (length < 1.0E-4) {
			return null;
		}
		return new Vec3(dx / length, 0.0, dz / length);
	}

	/**
	 * Picks the neighbouring rail that best continues the travel direction.
	 *
	 * @param preferred 铁路线的行进方向；非 null 时以它为主（权重 2 倍），这样岔路口会"严格按线路方向"走
	 */
	private static BlockPos next(net.minecraft.world.level.Level level, BlockPos rail, Vec3 direction,
			Vec3 preferred) {
		BlockPos best = null;
		double bestScore = -Double.MAX_VALUE;
		int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		for (int[] offset : offsets) {
			for (int dy : new int[]{0, 1, -1}) {
				BlockPos candidate = rail.offset(offset[0], dy, offset[1]);
				if (!(level.getBlockState(candidate).getBlock() instanceof BaseRailBlock)) {
					continue;
				}
				Vec3 toCandidate = center(candidate).subtract(center(rail));
				double horizontal = Math.hypot(toCandidate.x, toCandidate.z);
				if (horizontal < 1.0E-4) {
					continue;
				}
				double towardsX = toCandidate.x / horizontal;
				double towardsZ = toCandidate.z / horizontal;
				double score = direction == Vec3.ZERO ? -Math.abs(dy)
						: towardsX * direction.x + towardsZ * direction.z - Math.abs(dy) * 0.5;
				if (preferred != null) {
					// 线路方向权重更高：宁可放弃惯性，也要按设定方向走。
					score += 2.0 * (towardsX * preferred.x + towardsZ * preferred.z);
				}
				if (score > bestScore) {
					bestScore = score;
					best = candidate;
				}
			}
		}
		return best;
	}
}
