package dev.transport.route;

import dev.transport.port.Port;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The recorded-route graph: nodes are harbours, relay nodes and junction points, edges are stretches of
 * recordings.
 *
 * <p>This is what lets a voyage change routes at a relay mid-channel. A route A→B with a relay marked at
 * arc 111 is not one edge but two: A→relay and relay→B. Sailing A→C therefore becomes "follow A→relay,
 * then follow the relay→C recording" - which is exactly what the player sees: the boat reaches the relay
 * and switches onto the other line instead of sailing on to B.
 */
public final class RouteGraph {
	/**
	 * One hop: follow {@code routeId} from {@code startArc} to {@code stopArc}.
	 *
	 * @param reversed true when the stretch runs against the recorded direction
	 */
	public record Leg(String routeId, boolean reversed, String fromNode, String toNode,
			double startArc, double stopArc) {
	}

	/** A relay this close to a recording counts as joined to it, no explicit mark required. */
	private static final double JUNCTION_RADIUS = 16.0;

	private RouteGraph() {
	}

	/**
	 * Arc lengths where relays touch a route.
	 *
	 * <p>Marking junctions by hand turned out to be a trap in practice: the mark has to be executed while
	 * the recording is running, and a missed one silently leaves a relay floating (the graph then says
	 * "no route", even though the relay visibly sits on the line). Detecting the touch geometrically
	 * removes that failure mode; an explicit mark still wins when present.
	 */
	private static Map<String, Double> junctionsWith(RouteData data, RecordedRoute route) {
		Map<String, Double> junctions = new java.util.LinkedHashMap<>();
		route.junctions().forEach((nodeId, arc) -> junctions.put(node(data, nodeId), arc));
		for (RouteData.Relay relay : data.relayList()) {
			if (relay.dimension() != null && !relay.dimension().equals("minecraft:overworld")) {
				continue;
			}
			double arc = closestArc(route, relay);
			if (arc >= 0.0 && junctions.values().stream().noneMatch(existing -> Math.abs(existing - arc) < 2.0)) {
				String nodeId = relayNode(relay.name());
				junctions.putIfAbsent(nodeId, arc);
			}
		}
		return junctions;
	}

	/** Arc length at which the route passes closest to the relay, or -1 when it never comes near. */
	private static double closestArc(RecordedRoute route, RouteData.Relay relay) {
		net.minecraft.world.phys.Vec3 cursor = route.start();
		double arc = 0.0;
		double best = Double.MAX_VALUE;
		double bestArc = -1.0;
		for (RecordedRoute.RouteStep step : route.steps()) {
			net.minecraft.world.phys.Vec3 forward =
					dev.transport.ship.NavMath.forward(step.yaw());
			double remaining = step.blocks();
			while (remaining > 0.0) {
				double run = Math.min(1.0, remaining);
				cursor = cursor.add(forward.scale(run));
				arc += run;
				remaining -= run;
				double dx = cursor.x - relay.x();
				double dz = cursor.z - relay.z();
				double distance = Math.sqrt(dx * dx + dz * dz);
				if (distance < best) {
					best = distance;
					bestArc = arc;
				}
			}
		}
		return best <= JUNCTION_RADIUS ? bestArc : -1.0;
	}

	public static String node(String id) {
		return id.startsWith("#") ? id : Port.normalizeId(id);
	}

	/**
	 * Data-aware node normalisation.
	 *
	 * <p>Without this, a recording made before relay names were sigil-aware stores {@code midbc} while the
	 * junction on another route stores {@code #midbc}; the two never match and the graph silently has two
	 * disconnected nodes with the same name - which is exactly "bf can reach midbc, but not df".
	 */
	public static String node(RouteData data, String id) {
		String bare = id.startsWith("#") ? id.substring(1) : id;
		if (data.relay(bare).isPresent()) {
			return "#" + bare;
		}
		return Port.normalizeId(id);
	}

	public static String relayNode(String name) {
		return "#" + name;
	}

	/**
	 * BFS from a set of starts to a set of targets, returning the first chain found.
	 *
	 * <p>Needed for the waypoint model: a harbour is not a node any more, it links to one or more
	 * waypoints (several entrances), and the destination is likewise a set. Trying every pair would repeat
	 * the whole adjacency build, so this does one multi-source BFS instead.
	 */
	public static List<Leg> findPathAny(RouteData data, java.util.Collection<String> startNodes,
			java.util.Collection<String> targetNodes) {
		Map<String, List<Leg>> adjacency = build(data);
		Map<String, Leg> cameFrom = new HashMap<>();
		Map<String, Boolean> seen = new HashMap<>();
		ArrayDeque<String> queue = new ArrayDeque<>();
		for (String raw : startNodes) {
			String start = resolve(adjacency, node(data, raw));
			if (adjacency.containsKey(start) && seen.put(start, true) == null) {
				queue.add(start);
			}
		}
		java.util.Set<String> targets = new java.util.HashSet<>();
		for (String raw : targetNodes) {
			targets.add(resolve(adjacency, node(data, raw)));
		}
		if (queue.isEmpty() || targets.isEmpty()) {
			return List.of();
		}
		while (!queue.isEmpty()) {
			String current = queue.poll();
			if (targets.contains(current)) {
				return reconstructFrom(cameFrom, current);
			}
			for (Leg leg : adjacency.getOrDefault(current, List.of())) {
				if (seen.containsKey(leg.toNode())) {
					continue;
				}
				seen.put(leg.toNode(), true);
				cameFrom.put(leg.toNode(), leg);
				queue.add(leg.toNode());
			}
		}
		return List.of();
	}

	/** Walks {@code cameFrom} back to the BFS root (the node with no incoming leg). */
	private static List<Leg> reconstructFrom(Map<String, Leg> cameFrom, String target) {
		List<Leg> legs = new ArrayList<>();
		String cursor = target;
		while (true) {
			Leg leg = cameFrom.get(cursor);
			if (leg == null) {
				break;
			}
			legs.add(leg);
			cursor = leg.fromNode();
		}
		Collections.reverse(legs);
		return legs;
	}

	/**
	 * Shortest chain of stretches from {@code startNode} to {@code targetPort}.
	 *
	 * <p>Breadth-first: each stretch costs one hop regardless of length, because a voyage is a sequence of
	 * approved recordings rather than a distance.
	 */
	public static List<Leg> findPath(RouteData data, String startNode, String targetPort) {
		Map<String, List<Leg>> adjacency = build(data);
		String start = resolve(adjacency, node(data, startNode));
		String target = resolve(adjacency, node(data, targetPort));
		if (!adjacency.containsKey(start)) {
			return List.of();
		}
		Map<String, Leg> cameFrom = new HashMap<>();
		Map<String, Boolean> seen = new HashMap<>();
		ArrayDeque<String> queue = new ArrayDeque<>();
		seen.put(start, true);
		queue.add(start);
		while (!queue.isEmpty()) {
			String current = queue.poll();
			if (current.equals(target)) {
				return reconstruct(cameFrom, start, target);
			}
			for (Leg leg : adjacency.getOrDefault(current, List.of())) {
				if (seen.containsKey(leg.toNode())) {
					continue;
				}
				seen.put(leg.toNode(), true);
				cameFrom.put(leg.toNode(), leg);
				queue.add(leg.toNode());
			}
		}
		return List.of();
	}

	/**
	 * Accepts either spelling of a node that exists under only one of them.
	 *
	 * <p>A harbour and a relay can carry the same name - "C" the port and "C" the relay that marks where
	 * its branch joins the main line. The graph stores whichever one was used at recording time, while
	 * {@code nav} names the harbour. Without this, C→A works (the start resolves to the relay, which is a
	 * real node) but A→C does not (the target resolves to the harbour, which has no edges) - the exact
	 * asymmetry reported in game. Exact matches always win, so a genuine pair of nodes with two different
	 * spellings is never redirected.
	 */
	private static String resolve(Map<String, List<Leg>> adjacency, String node) {
		if (adjacency.containsKey(node)) {
			return node;
		}
		String alternate = node.startsWith("#") ? node.substring(1) : "#" + node;
		return adjacency.containsKey(alternate) ? alternate : node;
	}

	/**
	 * Node for a relay close to a point, or null.
	 *
	 * <p>Used as a fallback when a harbour is not itself a node of the graph: only relays and explicit
	 * marks become junctions, so a harbour that merely sits on a relay of the line has no edges of its own.
	 */
	public static String relayNodeNear(RouteData data, String dimension, double x, double z, double radius) {
		return data.relayNear(dimension, x, z, radius)
				.map(relay -> relayNode(relay.name()))
				.orElse(null);
	}

	/** Builds the adjacency map: each recording contributes one edge per segment between its nodes. */
	private static Map<String, List<Leg>> build(RouteData data) {
		Map<String, List<Leg>> adjacency = new HashMap<>();
		for (RecordedRoute route : data.routeList()) {
			String a = node(data, route.fromPort());
			String b = node(data, route.toPort());
			double total = route.totalBlocks();

			// Points along the route that other recordings can connect to, sorted by arc.
			List<Map.Entry<String, Double>> stops = new ArrayList<>();
			junctionsWith(data, route).forEach((nodeId, arc) -> stops.add(Map.entry(nodeId, arc)));
			stops.sort(Map.Entry.comparingByValue());

			String cursorNode = a;
			double cursorArc = 0.0;
			for (Map.Entry<String, Double> stop : stops) {
				if (stop.getValue() <= cursorArc + 1.0 || stop.getValue() >= total - 1.0) {
					continue;
				}
				addEdge(adjacency, new Leg(route.id(), false, cursorNode, stop.getKey(), cursorArc,
						stop.getValue()));
				addEdge(adjacency, new Leg(route.id(), true, stop.getKey(), cursorNode,
						total - stop.getValue(), total - cursorArc));
				cursorNode = stop.getKey();
				cursorArc = stop.getValue();
			}
			addEdge(adjacency, new Leg(route.id(), false, cursorNode, b, cursorArc, total));
			addEdge(adjacency, new Leg(route.id(), true, b, cursorNode, 0.0, total - cursorArc));
		}
		return adjacency;
	}

	private static void addEdge(Map<String, List<Leg>> adjacency, Leg leg) {
		adjacency.computeIfAbsent(leg.fromNode(), key -> new ArrayList<>()).add(leg);
	}

	private static List<Leg> reconstruct(Map<String, Leg> cameFrom, String start, String target) {
		List<Leg> legs = new ArrayList<>();
		String cursor = target;
		while (!cursor.equals(start)) {
			Leg leg = cameFrom.get(cursor);
			if (leg == null) {
				return List.of();
			}
			legs.add(leg);
			cursor = leg.fromNode();
		}
		Collections.reverse(legs);
		return legs;
	}

	/** The recording for a leg, already reversed when the leg runs against the recorded direction. */
	public static Optional<RecordedRoute> routeFor(RouteData data, Leg leg) {
		return data.byId(leg.routeId()).map(route -> leg.reversed() ? route.reversed() : route);
	}
}
