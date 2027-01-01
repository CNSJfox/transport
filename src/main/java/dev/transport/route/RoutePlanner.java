package dev.transport.route;

import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Weighted route planning over the waypoint network.
 *
 * <p>Reads {@link NetworkGraph#travel()}: recorded legs cost their sailed length, automatic sea links cost
 * their straight distance with a small penalty (so an approved recording wins ties). Edges already exist
 * in both directions there, so this is a plain Dijkstra over the same graph the map draws.
 */
public final class RoutePlanner {
	/** Automatic sea links cost 15% more than their length, so recordings win ties. */
	private static final double SEA_PENALTY = 1.15;

	private record Edge(RouteGraph.Leg leg, double weight) {
	}

	private record Node(String id, double distance) {
	}

	private RoutePlanner() {
	}

	public static List<RouteGraph.Leg> plan(ServerLevel level, Collection<String> starts,
			Collection<String> targets) {
		Map<String, List<Edge>> adjacency = new HashMap<>();
		for (NetworkGraph.Edge edge : NetworkGraph.get(level.getServer()).travel()) {
			if (edge.source() == NetworkGraph.Source.AIR) {
				// Sea voyages only; air corridors are a separate network.
				continue;
			}
			double weight = edge.weight() * (edge.source() == NetworkGraph.Source.SEA ? SEA_PENALTY : 1.0);
			adjacency.computeIfAbsent(edge.from(), key -> new ArrayList<>())
					.add(new Edge(edge.leg(), weight));
		}

		Map<String, Double> best = new HashMap<>();
		Map<String, RouteGraph.Leg> cameFrom = new HashMap<>();
		PriorityQueue<Node> queue = new PriorityQueue<>(Comparator.comparingDouble(Node::distance));
		for (String start : starts) {
			if (best.containsKey(start)) {
				continue;
			}
			best.put(start, 0.0);
			queue.add(new Node(start, 0.0));
		}
		Set<String> targetSet = new HashSet<>(targets);
		while (!queue.isEmpty()) {
			Node current = queue.poll();
			if (current.distance() > best.getOrDefault(current.id(), Double.MAX_VALUE)) {
				continue;
			}
			if (targetSet.contains(current.id())) {
				return reconstruct(cameFrom, current.id());
			}
			for (Edge edge : adjacency.getOrDefault(current.id(), List.of())) {
				double next = current.distance() + edge.weight();
				if (next < best.getOrDefault(edge.leg().toNode(), Double.MAX_VALUE)) {
					best.put(edge.leg().toNode(), next);
					cameFrom.put(edge.leg().toNode(), edge.leg());
					queue.add(new Node(edge.leg().toNode(), next));
				}
			}
		}
		return List.of();
	}

	private static List<RouteGraph.Leg> reconstruct(Map<String, RouteGraph.Leg> cameFrom, String target) {
		List<RouteGraph.Leg> legs = new ArrayList<>();
		String cursor = target;
		while (true) {
			RouteGraph.Leg leg = cameFrom.get(cursor);
			if (leg == null) {
				break;
			}
			legs.add(leg);
			cursor = leg.fromNode();
		}
		java.util.Collections.reverse(legs);
		return legs;
	}
}
