package dev.transport.route;

import dev.transport.ship.NavMath;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Straight-line legs between waypoints, used when no recording connects them.
 *
 * <p>The point of the waypoint model is that a channel only needs recording where it is not obvious: two
 * waypoints on the same open stretch of water should simply be joined by a straight line. This checks the
 * line is actually water (sampling every two blocks, allowing the water to sit a couple of blocks below
 * the waypoints, because a waypoint is often placed from a pier or a bridge) and then synthesises a
 * one-step route for the follower to sail.
 *
 * <p>Legs get the synthetic id {@code direct:<from>:<to>}; {@link #route} rebuilds the geometry on demand,
 * so nothing is persisted and the map keeps showing only real recordings.
 */
public final class DirectLegs {
	/** Synthetic route id prefix; never stored as a SavedData entry. */
	public static final String PREFIX = "direct:";

	/** How far above/below the waypoint Y the water may sit. */
	private static final int VERTICAL_SLACK = 3;
	/** Sample spacing along the line, in blocks. */
	private static final double STEP = 2.0;
	/** Verdict plus the tick it was computed at. */
	private record Cached(boolean visible, long at) {
	}

	/** Cleared straight-line results, keyed by revision + pair, so planning a chain stays cheap. */
	private static final java.util.Map<String, Cached> VISIBILITY = new java.util.HashMap<>();
	/** Visibility is recomputed after this many ticks even without a waypoint edit: water gets built on. */
	private static final long VISIBILITY_TTL = 600L;
	private static int cachedRevision = -1;

	private DirectLegs() {
	}

	/** Cached {@link #clear}; invalidated by waypoint edits or by age (terrain changes). */
	public static boolean visible(ServerLevel level, WaypointData.Waypoint from,
			WaypointData.Waypoint to) {
		WaypointData data = WaypointData.get(level.getServer());
		long now = level.getGameTime();
		if (data.revision() != cachedRevision) {
			VISIBILITY.clear();
			cachedRevision = data.revision();
		}
		String key = from.id() + "|" + to.id();
		Cached cached = VISIBILITY.get(key);
		if (cached != null && now - cached.at() < VISIBILITY_TTL) {
			return cached.visible();
		}
		Boolean result = probe(level, from, to);
		if (result == null) {
			// Chunk not loaded: keep the previous verdict instead of pretending the link is broken.
			return cached != null && cached.visible();
		}
		VISIBILITY.put(key, new Cached(result, now));
		return result;
	}

	/** One clear line between any start waypoint and any target waypoint, as a single leg. */
	public static Optional<RouteGraph.Leg> find(ServerLevel level, Collection<String> startNodes,
			Collection<String> targetNodes) {
		WaypointData data = WaypointData.get(level.getServer());
		String dimension = level.dimension().identifier().toString();
		for (String startId : startNodes) {
			var start = data.byId(startId).orElse(null);
			if (start == null || !start.dimension().equals(dimension)) {
				continue;
			}
			for (String targetId : targetNodes) {
				if (startId.equals(targetId)) {
					continue;
				}
				var target = data.byId(targetId).orElse(null);
				if (target == null || !target.dimension().equals(dimension)) {
					continue;
				}
				if (!clear(level, start, target)) {
					continue;
				}
				RecordedRoute route = straightRoute(level, start, target);
				return Optional.of(new RouteGraph.Leg(PREFIX + start.id() + ":" + target.id(), false,
						start.id(), target.id(), 0.0, route.totalBlocks()));
			}
		}
		return Optional.empty();
	}

	/** Rebuilds the straight route for a synthetic leg, or empty when its waypoints are gone. */
	public static Optional<RecordedRoute> route(ServerLevel level, RouteGraph.Leg leg) {
		if (!leg.routeId().startsWith(PREFIX)) {
			return Optional.empty();
		}
		WaypointData data = WaypointData.get(level.getServer());
		var from = data.byId(leg.fromNode()).orElse(null);
		var to = data.byId(leg.toNode()).orElse(null);
		if (from == null || to == null) {
			return Optional.empty();
		}
		return Optional.of(straightRoute(level, from, to));
	}

	public static boolean isSynthetic(RouteGraph.Leg leg) {
		return leg.routeId().startsWith(PREFIX);
	}

	/** True when the straight line between the two waypoints is water all the way. */
	public static boolean clear(ServerLevel level, WaypointData.Waypoint from,
			WaypointData.Waypoint to) {
		return Boolean.TRUE.equals(probe(level, from, to));
	}

	/** TRUE/FALSE when every sample was inspected, null when a chunk was not loaded. */
	private static Boolean probe(ServerLevel level, WaypointData.Waypoint from,
			WaypointData.Waypoint to) {
		double dx = to.x() - from.x();
		double dz = to.z() - from.z();
		double distance = Math.sqrt(dx * dx + dz * dz);
		if (distance < 1.0) {
			return Boolean.FALSE;
		}
		int samples = (int) Math.ceil(distance / STEP);
		double minY = Math.min(from.y(), to.y());
		double maxY = Math.max(from.y(), to.y());
		for (int i = 0; i <= samples; i++) {
			double t = (double) i / samples;
			double x = from.x() + dx * t;
			double z = from.z() + dz * t;
			var block = net.minecraft.core.BlockPos.containing(x, minY, z);
			if (!level.hasChunkAt(block)) {
				// Unknown, not blocked: the caller keeps the previous verdict.
				return null;
			}
			boolean water = false;
			for (double y = minY - VERTICAL_SLACK; y <= maxY + 1.0; y += 1.0) {
				if (NavMath.navigable(level, x, y, z)) {
					water = true;
					break;
				}
			}
			if (!water) {
				return Boolean.FALSE;
			}
		}
		return Boolean.TRUE;
	}

	private static RecordedRoute straightRoute(ServerLevel level, WaypointData.Waypoint from,
			WaypointData.Waypoint to) {
		double dx = to.x() - from.x();
		double dz = to.z() - from.z();
		float yaw = (float) NavMath.wrapDegrees(Math.toDegrees(Math.atan2(-dx, dz)));
		double distance = Math.sqrt(dx * dx + dz * dz);
		// Step-based route: a straight line needs no absolute samples, and the follower keeps the boat's
		// own Y (the water surface under the boat), which is what a waypoint on a pier cannot provide.
		List<RecordedRoute.RouteStep> steps = List.of(new RecordedRoute.RouteStep(yaw, distance));
		return new RecordedRoute(PREFIX + from.id() + ":" + to.id(), from.id(), to.id(), steps,
				"straight", new Vec3(from.x(), from.y(), from.z()), java.util.Map.of(), List.of());
	}
}
