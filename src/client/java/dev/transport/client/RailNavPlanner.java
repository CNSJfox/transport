package dev.transport.client;

import dev.transport.net.RailLinesPayload;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 线路图导航：只根据客户端已有的线路与站点数据，在“站名-线路”图上找一条
 * 尽量少换乘、尽量短的路线。
 *
 * <p>建图规则：
 * <ul>
 *     <li>每条线路按自己的运行方向（{@code reversed} 决定）把站点排序，相邻站之间连一条有向边；</li>
 *     <li>环线（首尾 ≤3 格且至少 8 个点）最后一段绕回首站；</li>
 *     <li>同名站点自动视为换乘点，可以从一条线免费换到另一条线（但换乘权重要算，避免无意义的换线）。</li>
 * </ul>
 * 只在客户端计算，不需要服务端参与；出行仍走 {@code /Transport method rail go <站名>}。
 */
public final class RailNavPlanner {
	private static final double TRANSFER_COST = 30.0;

	private RailNavPlanner() {
	}

	/** 一段同线路行程。 */
	public record Leg(String lineId, String lineName, int color, String from, String to,
			int stations, double distance) {
	}

	/** 完整路线：从起点站到终点站（可能多段换乘）。 */
	public record Plan(String from, String to, List<Leg> legs, int stations, double distance) {
	}

	private record StationOnLine(String normalized, String display, int pointIndex, double routePos) {
	}

	private static final class LineInfo {
		final RailLinesPayload.Entry entry;
		final double totalLength;
		final boolean loop;
		final List<StationOnLine> stations = new ArrayList<>();
		final Map<String, StationOnLine> byName = new HashMap<>();

		LineInfo(RailLinesPayload.Entry entry, double totalLength, boolean loop) {
			this.entry = entry;
			this.totalLength = totalLength;
			this.loop = loop;
		}
	}

	private record MoveEdge(String lineId, String fromNorm, String fromName, String toNorm,
			String toName, double distance) {
	}

	private record TransferEdge(String fromLine, String toLine, String stationNorm) {
	}

	private record Prev(String prevKey, MoveEdge move, TransferEdge transfer) {
	}

	private record State(String lineId, String stationNorm) {
	}

	private record QueueItem(double cost, String key, State state) {
	}

	/**
	 * 计算从 {@code fromStation} 到 {@code toStation} 的路线；找不到路线返回 null。
	 * 起点与终点同一个站时返回空 legs 的 Plan。
	 */
	public static Plan plan(List<RailLinesPayload.Entry> lines, String fromStation,
			String toStation) {
		if (lines == null || fromStation == null || toStation == null) {
			return null;
		}
		String fromNorm = normalize(fromStation);
		String toNorm = normalize(toStation);
		if (fromNorm.isEmpty() || toNorm.isEmpty()) {
			return null;
		}
		Map<String, LineInfo> infos = new LinkedHashMap<>();
		Map<String, Set<String>> linesAtStation = new LinkedHashMap<>();
		Map<String, String> displayNames = new HashMap<>();
		for (RailLinesPayload.Entry entry : lines) {
			if (entry == null || entry.removed()) {
				continue;
			}
			LineInfo info = buildLine(entry, displayNames);
			if (info == null || info.stations.isEmpty()) {
				continue;
			}
			infos.put(entry.id(), info);
			for (StationOnLine station : info.stations) {
				linesAtStation.computeIfAbsent(station.normalized(), k -> new java.util.LinkedHashSet<>())
						.add(entry.id());
			}
		}
		if (!linesAtStation.containsKey(fromNorm) || !linesAtStation.containsKey(toNorm)) {
			return null;
		}
		if (fromNorm.equals(toNorm)) {
			return new Plan(fromStation, toStation, List.of(), 0, 0.0);
		}
		// “从起点站可上车的线路”都作为起点，避免先换乘一次才能开始。
		Map<String, Double> distance = new HashMap<>();
		Map<String, Prev> prev = new HashMap<>();
		PriorityQueue<QueueItem> queue = new PriorityQueue<>(Comparator.comparingDouble(QueueItem::cost));
		for (String lineId : linesAtStation.get(fromNorm)) {
			State state = new State(lineId, fromNorm);
			String key = key(state);
			distance.put(key, 0.0);
			queue.add(new QueueItem(0.0, key, state));
		}
		State goal = null;
		while (!queue.isEmpty()) {
			QueueItem item = queue.poll();
			Double known = distance.get(item.key());
			if (known == null || item.cost() > known + 1.0e-9) {
				continue;
			}
			State state = item.state();
			if (state.stationNorm().equals(toNorm)) {
				goal = state;
				break;
			}
			LineInfo info = infos.get(state.lineId());
			if (info == null) {
				continue;
			}
			StationOnLine current = info.byName.get(state.stationNorm());
			if (current == null) {
				continue;
			}
			// 同线路前进一站。
			int index = info.stations.indexOf(current);
			int next = -1;
			double stepDistance = 0.0;
			if (index >= 0 && index + 1 < info.stations.size()) {
				next = index + 1;
				stepDistance = info.stations.get(next).routePos() - current.routePos();
			} else if (index >= 0 && info.loop && info.stations.size() > 1) {
				next = 0;
				stepDistance = info.totalLength - current.routePos()
						+ info.stations.get(0).routePos();
			}
			if (next >= 0) {
				StationOnLine target = info.stations.get(next);
				State nextState = new State(state.lineId(), target.normalized());
				double newCost = item.cost() + Math.max(0.01, stepDistance);
				relax(queue, distance, prev, nextState, newCost,
						new MoveEdge(state.lineId(), current.normalized(), current.display(),
								target.normalized(), target.display(), Math.max(0.01, stepDistance)),
						null, item.key());
			}
			// 同名站换乘到其它线路。
			for (String otherLineId : linesAtStation.getOrDefault(state.stationNorm(), Set.of())) {
				if (otherLineId.equals(state.lineId())) {
					continue;
				}
				LineInfo other = infos.get(otherLineId);
				if (other == null || !other.byName.containsKey(state.stationNorm())) {
					continue;
				}
				State nextState = new State(otherLineId, state.stationNorm());
				relax(queue, distance, prev, nextState, item.cost() + TRANSFER_COST, null,
						new TransferEdge(state.lineId(), otherLineId, state.stationNorm()), item.key());
			}
		}
		if (goal == null) {
			return null;
		}
		List<Prev> steps = new ArrayList<>();
		String key = key(goal);
		while (prev.containsKey(key)) {
			Prev step = prev.get(key);
			steps.add(step);
			key = step.prevKey();
		}
		java.util.Collections.reverse(steps);
		List<Leg> legs = new ArrayList<>();
		String legLine = null;
		String legFromNorm = null;
		String legToNorm = null;
		int legStations = 0;
		double legDistance = 0.0;
		for (Prev step : steps) {
			if (step.transfer() != null) {
				if (legLine != null) {
					legs.add(leg(infos, legLine, legFromNorm, legToNorm, legStations, legDistance));
				}
				// 换乘后必须让下一条 MoveEdge 重新开启一段 leg：若提前设置 legLine，
				// 下一段会走 else 分支而 legFromNorm 保持 null，面板显示 “null → 站名”，
				// 导航高亮也会因为 from=null 找不到站点而只画第一段。
				legLine = null;
				legFromNorm = null;
				legToNorm = null;
				legStations = 0;
				legDistance = 0.0;
				continue;
			}
			MoveEdge move = step.move();
			if (move == null) {
				continue;
			}
			if (legLine == null || !legLine.equals(move.lineId())) {
				if (legLine != null) {
					legs.add(leg(infos, legLine, legFromNorm, legToNorm, legStations, legDistance));
				}
				legLine = move.lineId();
				legFromNorm = move.fromNorm();
				legToNorm = move.toNorm();
				legStations = 1;
				legDistance = move.distance();
			} else {
				legToNorm = move.toNorm();
				legStations++;
				legDistance += move.distance();
			}
		}
		if (legLine != null) {
			legs.add(leg(infos, legLine, legFromNorm, legToNorm, legStations, legDistance));
		}
		if (legs.isEmpty()) {
			return null;
		}
		int stations = legs.stream().mapToInt(Leg::stations).sum();
		double total = legs.stream().mapToDouble(Leg::distance).sum();
		return new Plan(fromStation, toStation, legs, stations, total);
	}

	private static Leg leg(Map<String, LineInfo> infos, String lineId, String fromNorm,
			String toNorm, int stations, double distance) {
		LineInfo info = infos.get(lineId);
		String lineName = info == null ? lineId : info.entry.displayName();
		int color = info == null ? 0 : info.entry.colorOrZero();
		String from = fromNorm;
		String to = toNorm;
		if (info != null) {
			StationOnLine f = info.byName.get(fromNorm);
			StationOnLine t = info.byName.get(toNorm);
			if (f != null) {
				from = f.display();
			}
			if (t != null) {
				to = t.display();
			}
		}
		return new Leg(lineId, lineName, color, from, to, stations, distance);
	}

	private static void relax(PriorityQueue<QueueItem> queue, Map<String, Double> distance,
			Map<String, Prev> prev, State state, double newCost, MoveEdge move,
			TransferEdge transfer, String fromKey) {
		String key = key(state);
		Double known = distance.get(key);
		if (known != null && newCost >= known - 1.0e-9) {
			return;
		}
		distance.put(key, newCost);
		prev.put(key, new Prev(fromKey, move, transfer));
		queue.add(new QueueItem(newCost, key, state));
	}

	private static String key(State state) {
		return state.lineId() + "\u0000" + state.stationNorm();
	}

	private static String key(String lineId, String stationNorm) {
		return lineId + "\u0000" + stationNorm;
	}

	private static LineInfo buildLine(RailLinesPayload.Entry entry, Map<String, String> displayNames) {
		var points = entry.points();
		if (points == null || points.isEmpty()) {
			return null;
		}
		double[] prefix = new double[points.size()];
		for (int i = 1; i < points.size(); i++) {
			var a = points.get(i - 1);
			var b = points.get(i);
			prefix[i] = prefix[i - 1] + Math.hypot(b.x() - a.x(), b.z() - a.z());
		}
		double total = prefix[points.size() - 1];
		boolean loop = isLoop(entry);
		LineInfo info = new LineInfo(entry, total, loop);
		Map<String, StationOnLine> found = new HashMap<>();
		for (RailLinesPayload.Station station : entry.stations()) {
			String name = station.name();
			if (name == null || name.isBlank()) {
				continue;
			}
			String norm = normalize(name);
			if (found.containsKey(norm)) {
				continue;
			}
			int nearest = 0;
			double best = Double.MAX_VALUE;
			for (int i = 0; i < points.size(); i++) {
				var point = points.get(i);
				double dx = point.x() + 0.5 - (station.x() + 0.5);
				double dz = point.z() + 0.5 - (station.z() + 0.5);
				double d = dx * dx + dz * dz;
				if (d < best) {
					best = d;
					nearest = i;
				}
			}
			double along = prefix[nearest];
			double routePos = entry.reversed() ? total - along : along;
			StationOnLine onLine = new StationOnLine(norm, name, nearest, routePos);
			found.put(norm, onLine);
			displayNames.putIfAbsent(norm, name);
		}
		info.stations.addAll(found.values());
		info.stations.sort(Comparator.comparingDouble(StationOnLine::routePos));
		for (StationOnLine station : info.stations) {
			info.byName.put(station.normalized(), station);
		}
		return info;
	}

	private static boolean isLoop(RailLinesPayload.Entry line) {
		var points = line.points();
		if (points.size() < 8) {
			return false;
		}
		var first = points.get(0);
		var last = points.get(points.size() - 1);
		return Math.hypot((first.x() + 0.5) - (last.x() + 0.5),
				(first.z() + 0.5) - (last.z() + 0.5)) <= 3.0;
	}

	private static String normalize(String name) {
		return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
	}
}
