package dev.transport.route;

import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The single source of truth for the waypoint network.
 *
 * <p>Both consumers read this: the map payload (display edges) and {@link RoutePlanner} (travel edges).
 * Keeping one builder is what removes the "manual link works, auto link doesn't (or the reverse)" seams -
 * the edges, their precedence and their direction rules are decided once.
 *
 * <p>Precedence: a recorded leg beats an automatic link. Automatic links only fill pairs with no explicit
 * connection in either direction. Sea links follow the directed nearest-neighbour rule for display, but
 * every edge is traversable both ways (a road is a road).
 */
public final class NetworkGraph {
	public enum Source {
		RECORDED,
		/** Frozen automatic edge, immune to rule changes. */
		LOCKED,
		SEA,
		AIR
	}

	/** One edge. {@code leg} is what the follower executes (recorded or synthetic direct). */
	public record Edge(String from, String to, RouteGraph.Leg leg, Source source, double weight) {
	}

	private record Pair(String a, String b) {
	}

	/** Maximum distance for any automatic waypoint link (sea straight-water / air corridor). */
	public static final double AUTO_LINK_RADIUS = 192.0;
	private static final double SEA_RADIUS = AUTO_LINK_RADIUS;
	private static final double AIR_RADIUS = AUTO_LINK_RADIUS;

	private static NetworkGraph cached;
	private static int cachedWaypointRevision = -1;
	private static int cachedRouteRevision = -1;
	/** Minimum ticks between rebuilds: bulk waypoint edits would otherwise rebuild the O(n^2) graph per tick. */
	private static final long REBUILD_INTERVAL = 10L;
	private static long lastBuildTick = Long.MIN_VALUE;

	private final List<Edge> display;
	private final List<Edge> travel;
	private final Map<String, Set<String>> displayNeighbours;
	private final Set<String> connected;

	private NetworkGraph(List<Edge> display, List<Edge> travel,
			Map<String, Set<String>> displayNeighbours, Set<String> connected) {
		this.display = display;
		this.travel = travel;
		this.displayNeighbours = displayNeighbours;
		this.connected = connected;
	}

	public static NetworkGraph get(MinecraftServer server) {
		WaypointData waypoints = WaypointData.get(server);
		RouteData routes = RouteData.get(server);
		boolean current = cached != null && waypoints.revision() == cachedWaypointRevision
				&& routes.revision() == cachedRouteRevision;
		if (current) {
			return cached;
		}
		NetworkGraph built = build(server, waypoints, routes);
		cached = built;
		cachedWaypointRevision = waypoints.revision();
		cachedRouteRevision = routes.revision();
		return built;
	}

	/** Edges as the map draws them: sea auto links are directed, recorded/air are symmetric. */
	public List<Edge> display() {
		return display;
	}

	/** Edges as navigation uses them: every edge traversable in both directions. */
	public List<Edge> travel() {
		return travel;
	}

	public Map<String, Set<String>> displayNeighbours() {
		return displayNeighbours;
	}

	public Set<String> connected() {
		return connected;
	}

	private static NetworkGraph build(MinecraftServer server, WaypointData waypoints, RouteData routes) {
		List<Edge> displayEdges = new ArrayList<>();
		Map<String, Set<String>> neighbours = new LinkedHashMap<>();
		Set<String> connected = new HashSet<>();
		Set<Pair> usedPairs = new HashSet<>();
		Set<String> waypointIds = new HashSet<>();
		for (WaypointData.Waypoint waypoint : waypoints.waypointList()) {
			waypointIds.add(waypoint.id());
		}

		// 1) Recorded legs first: they are approved and must win over anything automatic.
		for (RecordedRoute route : routes.routeList()) {
			double length = Math.max(1.0, route.totalBlocks());
			displayEdges.add(new Edge(route.fromPort(), route.toPort(),
					new RouteGraph.Leg(route.id(), false, route.fromPort(), route.toPort(), 0.0, length),
					Source.RECORDED, length));
			displayEdges.add(new Edge(route.toPort(), route.fromPort(),
					new RouteGraph.Leg(route.id(), true, route.toPort(), route.fromPort(), 0.0, length),
					Source.RECORDED, length));
			usedPairs.add(pair(route.fromPort(), route.toPort()));
			connected.add(route.fromPort());
			connected.add(route.toPort());
			if (waypointIds.contains(route.fromPort()) && waypointIds.contains(route.toPort())) {
				neighbours.computeIfAbsent(route.fromPort(), key -> new java.util.LinkedHashSet<>())
						.add(route.toPort());
				neighbours.computeIfAbsent(route.toPort(), key -> new java.util.LinkedHashSet<>())
						.add(route.fromPort());
			}
		}

		// 1b) Frozen edges: kept regardless of radius/rule changes.
		for (String key : waypoints.edgeKeys()) {
			String[] parts = key.split("\\|", 2);
			if (parts.length != 2) {
				continue;
			}
			WaypointData.Waypoint a = waypoints.byId(parts[0]).orElse(null);
			WaypointData.Waypoint b = waypoints.byId(parts[1]).orElse(null);
			if (a == null || b == null || a.kind() != WaypointData.Kind.SEA
					|| b.kind() != WaypointData.Kind.SEA) {
				continue;
			}
			double dx = a.x() - b.x();
			double dz = a.z() - b.z();
			double distance = Math.max(1.0, Math.sqrt(dx * dx + dz * dz));
			displayEdges.add(new Edge(a.id(), b.id(),
					new RouteGraph.Leg(DirectLegs.PREFIX + a.id() + ":" + b.id(), false, a.id(), b.id(),
							0.0, distance), Source.LOCKED, distance));
			displayEdges.add(new Edge(b.id(), a.id(),
					new RouteGraph.Leg(DirectLegs.PREFIX + b.id() + ":" + a.id(), false, b.id(), a.id(),
							0.0, distance), Source.LOCKED, distance));
			usedPairs.add(pair(a.id(), b.id()));
			neighbours.computeIfAbsent(a.id(), key2 -> new java.util.LinkedHashSet<>()).add(b.id());
			neighbours.computeIfAbsent(b.id(), key2 -> new java.util.LinkedHashSet<>()).add(a.id());
			connected.add(a.id());
			connected.add(b.id());
		}

		List<WaypointData.Waypoint> sea = new ArrayList<>();
		List<WaypointData.Waypoint> air = new ArrayList<>();
		for (WaypointData.Waypoint waypoint : waypoints.waypointList()) {
			if (waypoint.kind() == WaypointData.Kind.SEA) {
				sea.add(waypoint);
			} else {
				air.add(waypoint);
			}
		}

		// 2) Sea: every pair within range whose straight line is water joins the network. The map draws
		// each pair once; travel uses both directions.
		Set<Pair> seaPairs = new HashSet<>();
		for (int i = 0; i < sea.size(); i++) {
			for (int j = i + 1; j < sea.size(); j++) {
				WaypointData.Waypoint a = sea.get(i);
				WaypointData.Waypoint b = sea.get(j);
				if (!a.dimension().equals(b.dimension())) {
					continue;
				}
				if (usedPairs.contains(pair(a.id(), b.id()))) {
					continue;
				}
				double dx = a.x() - b.x();
				double dz = a.z() - b.z();
				double distance = Math.sqrt(dx * dx + dz * dz);
				if (distance > SEA_RADIUS) {
					continue;
				}
				var level = WaypointMapService.levelOf(server, a.dimension());
				if (level == null || !DirectLegs.visible(level, a, b)) {
					continue;
				}
				if (!seaPairs.add(pair(a.id(), b.id()))) {
					continue;
				}
				String id = DirectLegs.PREFIX + a.id() + ":" + b.id();
				displayEdges.add(new Edge(a.id(), b.id(),
						new RouteGraph.Leg(id, false, a.id(), b.id(), 0.0, distance), Source.SEA, distance));
				displayEdges.add(new Edge(b.id(), a.id(),
						new RouteGraph.Leg(DirectLegs.PREFIX + b.id() + ":" + a.id(), false, b.id(), a.id(),
								0.0, distance), Source.SEA, distance));
				neighbours.computeIfAbsent(a.id(), key -> new java.util.LinkedHashSet<>()).add(b.id());
				neighbours.computeIfAbsent(b.id(), key -> new java.util.LinkedHashSet<>()).add(a.id());
				connected.add(a.id());
				connected.add(b.id());
			}
		}
		// 3) Air: every pair within range joins the airport network (no recording, no water test).
		for (int i = 0; i < air.size(); i++) {
			for (int j = i + 1; j < air.size(); j++) {
				WaypointData.Waypoint a = air.get(i);
				WaypointData.Waypoint b = air.get(j);
				if (!a.dimension().equals(b.dimension())) {
					continue;
				}
				double dx = a.x() - b.x();
				double dz = a.z() - b.z();
				double distance = Math.sqrt(dx * dx + dz * dz);
				if (distance > AIR_RADIUS) {
					continue;
				}
				String id = DirectLegs.PREFIX + a.id() + ":" + b.id();
				displayEdges.add(new Edge(a.id(), b.id(),
						new RouteGraph.Leg(id, false, a.id(), b.id(), 0.0, distance), Source.AIR, distance));
				displayEdges.add(new Edge(b.id(), a.id(),
						new RouteGraph.Leg(DirectLegs.PREFIX + b.id() + ":" + a.id(), false, b.id(), a.id(),
								0.0, distance), Source.AIR, distance));
				neighbours.computeIfAbsent(a.id(), key -> new java.util.LinkedHashSet<>()).add(b.id());
				neighbours.computeIfAbsent(b.id(), key -> new java.util.LinkedHashSet<>()).add(a.id());
				connected.add(a.id());
				connected.add(b.id());
			}
		}

		// Travel view: symmetric closure, deduplicated by ordered pair.
		List<Edge> travelEdges = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (Edge edge : displayEdges) {
			if (seen.add(edge.from() + ">" + edge.to())) {
				travelEdges.add(edge);
			}
			if (seen.add(edge.to() + ">" + edge.from())) {
				RouteGraph.Leg reverse = new RouteGraph.Leg(
						edge.leg().routeId().startsWith(DirectLegs.PREFIX)
								? DirectLegs.PREFIX + edge.to() + ":" + edge.from()
								: edge.leg().routeId(),
						!edge.leg().reversed(), edge.to(), edge.from(), 0.0, edge.weight());
				travelEdges.add(new Edge(edge.to(), edge.from(), reverse, edge.source(), edge.weight()));
			}
		}
		return new NetworkGraph(List.copyOf(displayEdges), List.copyOf(travelEdges),
				Map.copyOf(neighbours), Set.copyOf(connected));
	}

	private static Pair pair(String a, String b) {
		return a.compareTo(b) <= 0 ? new Pair(a, b) : new Pair(b, a);
	}
}
