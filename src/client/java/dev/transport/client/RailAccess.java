package dev.transport.client;

import dev.transport.net.RailLinesPayload;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 客户端“可前往”判定：V 键线路图与 Xaero 地图叠加层共用同一套规则，
 * 也与服务端 {@code railQuickGo} / {@code railLineStationGoto} 的方向判断保持一致。
 *
 * <p>规则：
 * <ul>
 *     <li>玩家 16 格内最近的线路是“当前线路”，它与双向绑定的伙伴线一起算可前往线路；</li>
 *     <li>坐矿车/站在铁轨上时优先按脚下铁轨方块匹配线路，双线并行时不会因为“最近点”抖动选错轨道；
 *     走动时再按行进方向消除歧义；</li>
 *     <li>没站在铁轨上、也没坐矿车时进入“常态”：界面不再把线路变灰，所有线路按各自原色显示、
 *     站点按正常颜色显示（{@link #neutral()}）；</li>
 *     <li>没坐矿车时，当前线路的所有站点都当作可点击（服务端会提示先上车）；</li>
 *     <li>坐在矿车上时，只算矿车前方（沿当前线路方向）的站点；环线可以沿运行方向绕到任意站。
 *     绑定伙伴线不再放行反方向站点，所以 V 键/M 键不会再出现“还能点逆向站”的情况；</li>
 *     <li>{@link #currentStationName()} 给出当前线路离玩家最近的站点（“所在站”），供线路图标注和导航起点使用。</li>
 * </ul>
 */
public final class RailAccess {
	private static final double NEAR_BLOCKS = 16.0;
	/** 与 {@code RailFollower.railLineDirection} 一致：铁轨方块与折线点的最大距离。 */
	private static final double TRACK_MATCH_BLOCKS = 2.5;

	private static final RailAccess EMPTY = new RailAccess(null, Set.of(), Set.of(), false, null);

	private final String currentLineId;
	private final Set<String> reachableLines;
	/** 可前往站点名（小写；与 V 键线路图一致，不区分大小写）。 */
	private final Set<String> reachableStations;
	/** 没站在铁轨上且没坐矿车：界面按“常态”显示各线路原色、不把不可前往线路变灰。 */
	private final boolean neutral;
	/** 当前线路离玩家最近的站点名（所在站）；没有当前线路或线路无站点时为 null。 */
	private final String currentStationName;

	private RailAccess(String currentLineId, Set<String> reachableLines,
			Set<String> reachableStations, boolean neutral, String currentStationName) {
		this.currentLineId = currentLineId;
		this.reachableLines = reachableLines;
		this.reachableStations = reachableStations;
		this.neutral = neutral;
		this.currentStationName = currentStationName;
	}

	/** 什么线路都够不着时的结果（所有线路与站点都按“不可前往”变暗）。 */
	public static RailAccess empty() {
		return EMPTY;
	}

	/**
	 * 按玩家当前位置和线路数据计算可前往的线路与站点。
	 *
	 * @param lines 线路列表（会按玩家所在维度自动过滤）
	 */
	public static RailAccess compute(Player player, List<RailLinesPayload.Entry> lines) {
		if (player == null || lines == null) {
			return EMPTY;
		}
		boolean inCart = player.getVehicle() instanceof AbstractMinecart;
		// 没站铁轨、也没坐矿车时不按可前往规则变灰：线路一律按原色显示（站点也保持正常颜色）。
		boolean neutral = !inCart && !standingOnRail(player);
		String dimension = player.level().dimension().identifier().toString();
		double px = player.getX();
		double py = player.getY();
		double pz = player.getZ();
		double moveX = 0.0;
		double moveZ = 0.0;
		boolean moving = false;
		Vec3 look = player.getLookAngle();
		double lookX = look.x;
		double lookZ = look.z;
		double lookLength = Math.hypot(lookX, lookZ);
		if (lookLength > 0.05) {
			lookX /= lookLength;
			lookZ /= lookLength;
		} else {
			lookX = 0.0;
			lookZ = 0.0;
		}
		if (inCart) {
			var cart = player.getVehicle();
			px = cart.getX();
			py = cart.getY();
			pz = cart.getZ();
			Vec3 velocity = cart.getDeltaMovement();
			double speed = Math.hypot(velocity.x, velocity.z);
			if (speed > 0.05) {
				moving = true;
				moveX = velocity.x / speed;
				moveZ = velocity.z / speed;
			} else if (lookLength > 0.05) {
				// 矿车停着时按玩家朝向判断前进方向（与站立在铁轨上一致）。
				moving = true;
				moveX = lookX;
				moveZ = lookZ;
			}
		} else if (lookLength > 0.05) {
			// 站在铁轨上或步行时没有矿车速度，用玩家朝向决定哪边是“前方”。
			moving = true;
			moveX = lookX;
			moveZ = lookZ;
		}
		// 双线并行时，用脚下/车下的铁轨方块精准匹配线路（与 RailFollower 的线路方向判定一致）。
		BlockPos railBlock = null;
		if (inCart || standingOnRail(player)) {
			var level = player.level();
			BlockPos base = inCart ? BlockPos.containing(px, py, pz) : player.blockPosition();
			for (int dy = 0; dy >= -2; dy--) {
				BlockPos candidate = base.offset(0, dy, 0);
				if (level.getBlockState(candidate).getBlock() instanceof BaseRailBlock) {
					railBlock = candidate;
					break;
				}
			}
		}
		RailLinesPayload.Entry nearest = null;
		if (railBlock != null) {
			double best = TRACK_MATCH_BLOCKS * TRACK_MATCH_BLOCKS;
			double bestAligned = Double.MAX_VALUE;
			RailLinesPayload.Entry aligned = null;
			for (RailLinesPayload.Entry line : lines) {
				if (!line.dimension().equals(dimension)) {
					continue;
				}
				Probe probe = probeTrack(line, railBlock);
				if (probe == null) {
					continue;
				}
				if (moving && probe.aligned(moveX, moveZ)) {
					if (probe.distSq() < bestAligned) {
						bestAligned = probe.distSq();
						aligned = line;
					}
				}
				if (probe.distSq() < best) {
					best = probe.distSq();
					nearest = line;
				}
			}
			if (aligned != null) {
				nearest = aligned;
			}
		}
		if (nearest == null) {
			double best = NEAR_BLOCKS * NEAR_BLOCKS;
			double bestAligned = Double.MAX_VALUE;
			RailLinesPayload.Entry aligned = null;
			for (RailLinesPayload.Entry line : lines) {
				if (!line.dimension().equals(dimension)) {
					continue;
				}
				Probe probe = probeLine(line.points(), px, pz, line.reversed());
				if (probe.distSq() > best) {
					continue;
				}
				if (moving && probe.aligned(moveX, moveZ)) {
					if (probe.distSq() < bestAligned) {
						bestAligned = probe.distSq();
						aligned = line;
					}
				}
				if (probe.distSq() < best) {
					best = probe.distSq();
					nearest = line;
				}
			}
			if (aligned != null) {
				nearest = aligned;
			}
		}
		if (nearest == null) {
			return neutral ? new RailAccess(null, Set.of(), Set.of(), true, null) : EMPTY;
		}
		Set<String> reachableLines = new HashSet<>();
		Set<String> reachableStations = new HashSet<>();
		reachableLines.add(nearest.id());
		RailLinesPayload.Entry partner = resolvePartner(lines, nearest);
		if (partner != null) {
			reachableLines.add(partner.id());
		}
		String currentStation = nearestStation(nearest, px, pz);
		if (neutral) {
			// 没在铁轨上也没坐矿车（例如步行靠近线路）：保持线路原色，站点都按正常颜色显示。
			for (RailLinesPayload.Station station : nearest.stations()) {
				reachableStations.add(lower(station.name()));
			}
			return new RailAccess(nearest.id(), reachableLines, reachableStations, neutral,
					currentStation);
		}
		Probe direction = railBlock != null ? probeTrack(nearest, railBlock) : null;
		if (direction == null) {
			direction = probeLine(nearest.points(), px, pz, nearest.reversed());
		}
		boolean opposite = false;
		if (moving && direction != null) {
			opposite = moveX * direction.dirX + moveZ * direction.dirZ < -0.3;
		}
		int playerIndex = nearestIndex(nearest.points(), px, pz);
		boolean loop = isLoop(nearest);
		for (RailLinesPayload.Station station : nearest.stations()) {
			int stationIndex = nearestIndex(nearest.points(), station.x() + 0.5, station.z() + 0.5);
			boolean ahead = nearest.reversed() ? stationIndex < playerIndex : stationIndex > playerIndex;
			if (opposite) {
				ahead = !ahead;
			}
			if (!ahead && loop) {
				ahead = true;
			}
			if (ahead) {
				reachableStations.add(lower(station.name()));
			}
		}
		return new RailAccess(nearest.id(), reachableLines, reachableStations, neutral,
				currentStation);
	}

	/** 当前线路离玩家最近的站点名（所在站）；没有当前线路或线路没有站点时为 null。 */
	public String currentStationName() {
		return currentStationName;
	}

	/**
	 * 是否处于“常态”（没站在铁轨方块上且没坐矿车）。
	 *
	 * <p>常态下界面不把线路变灰：所有线路按自己的颜色显示，站点也按正常颜色显示。
	 */
	public boolean neutral() {
		return neutral;
	}

	/** 当前线路 id（16 格内最近线路）；没有则 null。 */
	public String currentLineId() {
		return currentLineId;
	}

	/** 这条线路是否可前往（当前线路或它的绑定伙伴线）。 */
	public boolean lineReachable(String lineId) {
		return lineId != null && reachableLines.contains(lineId);
	}

	/** 该线路上的这个站名是否可前往（线路可前往且站名在当前线/伙伴线的可达站里）。 */
	public boolean stationReachable(String lineId, String stationName) {
		return lineReachable(lineId) && stationNameReachable(stationName);
	}

	/** 这个站名（任意可前往线路）是否可前往。 */
	public boolean stationNameReachable(String stationName) {
		return stationName != null && reachableStations.contains(lower(stationName));
	}

	public Set<String> reachableLines() {
		return Set.copyOf(reachableLines);
	}

	public Set<String> reachableStations() {
		return Set.copyOf(reachableStations);
	}

	private static boolean standingOnRail(Player player) {
		var level = player.level();
		var pos = player.blockPosition();
		return level.getBlockState(pos).getBlock() instanceof BaseRailBlock
				|| level.getBlockState(pos.below()).getBlock() instanceof BaseRailBlock;
	}

	private static String nearestStation(RailLinesPayload.Entry line, double x, double z) {
		String bestName = null;
		double bestDistance = Double.MAX_VALUE;
		for (RailLinesPayload.Station station : line.stations()) {
			double dx = station.x() + 0.5 - x;
			double dz = station.z() + 0.5 - z;
			double distance = dx * dx + dz * dz;
			if (distance < bestDistance) {
				bestDistance = distance;
				bestName = station.name();
			}
		}
		return bestName;
	}

	/** 线段探测结果：距离平方 + 该线段的前进方向（已考虑 reversed）。 */
	private record Probe(double distSq, double dirX, double dirZ) {
		boolean aligned(double moveX, double moveZ) {
			return dirX != 0.0 || dirZ != 0.0 ? moveX * dirX + moveZ * dirZ > 0.3 : false;
		}
	}

	/** 折线点到连续折线的最近距离（按线段投影，而不是只看顶点）。 */
	private static Probe probeLine(List<RailLinesPayload.Point> points, double x, double z,
			boolean reversed) {
		if (points == null || points.isEmpty()) {
			return new Probe(Double.MAX_VALUE, 0.0, 0.0);
		}
		if (points.size() == 1) {
			var point = points.get(0);
			double dx = point.x() + 0.5 - x;
			double dz = point.z() + 0.5 - z;
			return new Probe(dx * dx + dz * dz, 0.0, 0.0);
		}
		double best = Double.MAX_VALUE;
		double bestDirX = 0.0;
		double bestDirZ = 0.0;
		for (int i = 0; i + 1 < points.size(); i++) {
			var a = points.get(i);
			var b = points.get(i + 1);
			double ax = a.x() + 0.5;
			double az = a.z() + 0.5;
			double sx = b.x() - a.x();
			double sz = b.z() - a.z();
			double lengthSq = sx * sx + sz * sz;
			double t = lengthSq < 1.0e-9 ? 0.0
					: Math.max(0.0, Math.min(1.0, ((x - ax) * sx + (z - az) * sz) / lengthSq));
			double qx = ax + sx * t;
			double qz = az + sz * t;
			double dx = x - qx;
			double dz = z - qz;
			double distance = dx * dx + dz * dz;
			if (distance < best) {
				best = distance;
				double length = Math.sqrt(lengthSq);
				if (length > 1.0e-9) {
					bestDirX = sx / length;
					bestDirZ = sz / length;
				} else {
					bestDirX = 0.0;
					bestDirZ = 0.0;
				}
			}
		}
		if (reversed) {
			bestDirX = -bestDirX;
			bestDirZ = -bestDirZ;
		}
		return new Probe(best, bestDirX, bestDirZ);
	}

	/** 脚下/车下铁轨方块到线路点的最近距离（平面；网络包只带 x/z，≤2.5 格才算这条轨道）。 */
	private static Probe probeTrack(RailLinesPayload.Entry line, BlockPos rail) {
		double best = TRACK_MATCH_BLOCKS * TRACK_MATCH_BLOCKS;
		double bestDirX = 0.0;
		double bestDirZ = 0.0;
		var points = line.points();
		for (int i = 0; i < points.size(); i++) {
			var point = points.get(i);
			double dx = point.x() - rail.getX();
			double dz = point.z() - rail.getZ();
			double distance = dx * dx + dz * dz;
			if (distance <= best) {
				best = distance;
				// 取相邻点的方向（与 RailFollower.railLineDirection 一致），reversed 时取反。
				if (i + 1 < points.size()) {
					var next = points.get(i + 1);
					bestDirX = next.x() - point.x();
					bestDirZ = next.z() - point.z();
				} else if (i > 0) {
					var previous = points.get(i - 1);
					bestDirX = point.x() - previous.x();
					bestDirZ = point.z() - previous.z();
				} else {
					bestDirX = 0.0;
					bestDirZ = 0.0;
				}
			}
		}
		if (best > TRACK_MATCH_BLOCKS * TRACK_MATCH_BLOCKS) {
			return null;
		}
		double length = Math.hypot(bestDirX, bestDirZ);
		if (length > 1.0e-9) {
			bestDirX /= length;
			bestDirZ /= length;
			if (line.reversed()) {
				bestDirX = -bestDirX;
				bestDirZ = -bestDirZ;
			}
		} else {
			bestDirX = 0.0;
			bestDirZ = 0.0;
		}
		return new Probe(best, bestDirX, bestDirZ);
	}

	private static RailLinesPayload.Entry resolvePartner(List<RailLinesPayload.Entry> lines,
			RailLinesPayload.Entry line) {
		String token = line.linkOrEmpty();
		if (token == null || token.isBlank()) {
			return null;
		}
		// 只在同维度的线路里找伙伴线。
		for (RailLinesPayload.Entry candidate : lines) {
			if (candidate.id().equals(token) && candidate.dimension().equals(line.dimension())) {
				return candidate;
			}
		}
		for (RailLinesPayload.Entry candidate : lines) {
			if (candidate.dimension().equals(line.dimension())
					&& candidate.displayName().equalsIgnoreCase(token)) {
				return candidate;
			}
		}
		for (RailLinesPayload.Entry candidate : lines) {
			if (candidate.dimension().equals(line.dimension())
					&& !candidate.aliasOrEmpty().isBlank()
					&& candidate.aliasOrEmpty().equalsIgnoreCase(token)) {
				return candidate;
			}
		}
		return null;
	}

	private static boolean isLoop(RailLinesPayload.Entry line) {
		var points = line.points();
		if (points.size() < 8) {
			return false;
		}
		var first = points.get(0);
		var last = points.get(points.size() - 1);
		return Math.hypot((first.x() + 0.5) - (last.x() + 0.5), (first.z() + 0.5) - (last.z() + 0.5)) <= 3.0;
	}

	private static int nearestIndex(List<RailLinesPayload.Point> points, double x, double z) {
		int best = -1;
		double bestDistance = Double.MAX_VALUE;
		for (int i = 0; i < points.size(); i++) {
			RailLinesPayload.Point point = points.get(i);
			double dx = point.x() + 0.5 - x;
			double dz = point.z() + 0.5 - z;
			double distance = dx * dx + dz * dz;
			if (distance < bestDistance) {
				bestDistance = distance;
				best = i;
			}
		}
		return best;
	}

	private static String lower(String value) {
		return value == null ? "" : value.toLowerCase(Locale.ROOT);
	}
}
