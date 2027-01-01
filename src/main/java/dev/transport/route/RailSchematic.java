package dev.transport.route;

import java.util.ArrayList;
import java.util.List;

/**
 * 把真实铁轨折线整理成"地铁线路图"风格的示意图。
 *
 * <p>做法：先用 Ramer–Douglas–Peucker 去掉直线上多余的点，再把每段吸附到最近的 45° 倍数方向
 * （水平、垂直、对角），同时按沿线长度比例把站点投影到吸附后的折线上。
 * 客户端线路图界面和服务端地图画共用这一份布局，保证两边看到的线形一致。
 *
 * <p>这个类不依赖任何客户端类，主/客户端源码集都能用。
 */
public final class RailSchematic {
	/** 输入折线点（真实世界 x/z，单位是格）。 */
	public record RawPoint(double x, double y) {
	}

	/** 输入站点（真实世界 x/z）。 */
	public record InputStation(double x, double y, String name) {
	}

	/** 一条待布局的线路。 */
	public record Input(String id, boolean reversed, List<RawPoint> points, List<InputStation> stations) {
	}

	/** 示意图上的点。 */
	public record Point(double x, double y) {
	}

	/** 示意图上的站点。 */
	public record Station(double x, double y, String name) {
	}

	/** 布局后的线路。 */
	public record Line(String id, boolean reversed, List<Point> points, List<Station> stations) {
	}

	/** 布局结果：所有线 + 整体包围盒。 */
	public record Layout(List<Line> lines, double minX, double minY, double maxX, double maxY) {
		public boolean isEmpty() {
			return lines.isEmpty();
		}
	}

	private RailSchematic() {
	}

	/**
	 * 计算示意图布局。
	 *
	 * @param inputs 当前要显示的线路；站点坐标是真实世界坐标
	 * @return 布局结果；没有任何点时返回空布局
	 */
	public static Layout layout(List<Input> inputs) {
		// 先求整体包围盒，用它决定简化容差：线路越大，允许抹掉的锯齿越多。
		double rawMinX = Double.MAX_VALUE;
		double rawMinY = Double.MAX_VALUE;
		double rawMaxX = -Double.MAX_VALUE;
		double rawMaxY = -Double.MAX_VALUE;
		for (Input input : inputs) {
			for (RawPoint point : input.points()) {
				rawMinX = Math.min(rawMinX, point.x());
				rawMinY = Math.min(rawMinY, point.y());
				rawMaxX = Math.max(rawMaxX, point.x());
				rawMaxY = Math.max(rawMaxY, point.y());
			}
		}
		if (rawMinX > rawMaxX) {
			return new Layout(List.of(), 0, 0, 0, 0);
		}
		double diagonal = Math.hypot(rawMaxX - rawMinX, rawMaxY - rawMinY);
		double tolerance = Math.max(1.5, Math.min(12.0, diagonal * 0.015));

		List<Line> lines = new ArrayList<>();
		double minX = Double.MAX_VALUE;
		double minY = Double.MAX_VALUE;
		double maxX = -Double.MAX_VALUE;
		double maxY = -Double.MAX_VALUE;
		for (Input input : inputs) {
			Line line = layoutLine(input, tolerance);
			if (line == null) {
				continue;
			}
			lines.add(line);
			for (Point point : line.points()) {
				minX = Math.min(minX, point.x());
				minY = Math.min(minY, point.y());
				maxX = Math.max(maxX, point.x());
				maxY = Math.max(maxY, point.y());
			}
		}
		if (lines.isEmpty()) {
			return new Layout(List.of(), 0, 0, 0, 0);
		}
		return new Layout(lines, minX, minY, maxX, maxY);
	}

	private static Line layoutLine(Input input, double tolerance) {
		List<RawPoint> raw = input.points();
		int n = raw.size();
		if (n < 2) {
			return null;
		}
		// 1. 简化：保留两端，递归保留偏离直线超过容差的点。
		List<Integer> kept = new ArrayList<>();
		kept.add(0);
		simplify(raw, 0, n - 1, tolerance, kept);
		kept.add(n - 1);
		kept.sort(Integer::compare);

		// 2. 每段吸附到 45° 倍数方向，并从上一段吸附后的终点继续，保证折线连续。
		List<Point> snapped = new ArrayList<>();
		snapped.add(new Point(raw.get(0).x(), raw.get(0).y()));
		// 每段（kept[i] → kept[i+1]）在吸附折线上的起止下标，站点映射时按它插值。
		int[] segmentStart = new int[kept.size() - 1];
		int[] segmentEnd = new int[kept.size() - 1];
		for (int i = 0; i + 1 < kept.size(); i++) {
			segmentStart[i] = snapped.size() - 1;
			RawPoint a = raw.get(kept.get(i));
			RawPoint b = raw.get(kept.get(i + 1));
			double dx = b.x() - a.x();
			double dy = b.y() - a.y();
			if (Math.abs(dx) >= 1.0e-6 || Math.abs(dy) >= 1.0e-6) {
				double angle = Math.atan2(dy, dx);
				double snappedAngle = Math.round(angle / (Math.PI / 4.0)) * (Math.PI / 4.0);
				double ux = Math.cos(snappedAngle);
				double uy = Math.sin(snappedAngle);
				// 长度取原始位移在吸附方向上的投影，减少累计偏差。
				double length = dx * ux + dy * uy;
				if (length > 1.0e-6) {
					Point previous = snapped.get(snapped.size() - 1);
					snapped.add(new Point(previous.x() + ux * length, previous.y() + uy * length));
				}
			}
			segmentEnd[i] = snapped.size() - 1;
		}

		// 3. 环线：首尾本应重合，吸附误差按比例摊回各点，保证闭合。
		RawPoint rawFirst = raw.get(0);
		RawPoint rawLast = raw.get(n - 1);
		boolean loop = Math.hypot(rawFirst.x() - rawLast.x(), rawFirst.y() - rawLast.y()) <= 3.0;
		if (loop && snapped.size() >= 3) {
			Point first = snapped.get(0);
			Point last = snapped.get(snapped.size() - 1);
			double errorX = first.x() - last.x();
			double errorY = first.y() - last.y();
			int lastIndex = snapped.size() - 1;
			for (int i = 1; i <= lastIndex; i++) {
				double fraction = (double) i / lastIndex;
				Point p = snapped.get(i);
				snapped.set(i, new Point(p.x() + errorX * fraction, p.y() + errorY * fraction));
			}
		}

		// 4. 原折线的累计长度（按"点序号"前缀和），用于把站点按长度比例映射到新折线。
		double[] cumulative = new double[n];
		for (int i = 1; i < n; i++) {
			RawPoint a = raw.get(i - 1);
			RawPoint b = raw.get(i);
			cumulative[i] = cumulative[i - 1] + Math.hypot(b.x() - a.x(), b.y() - a.y());
		}
		List<Station> stations = new ArrayList<>();
		for (InputStation station : input.stations()) {
			int rawIndex = nearestRawIndex(raw, station.x(), station.y());
			int segment = 0;
			while (segment + 1 < kept.size() - 1 && kept.get(segment + 1) < rawIndex) {
				segment++;
			}
			int fromIndex = kept.get(segment);
			int toIndex = kept.get(Math.min(segment + 1, kept.size() - 1));
			int snappedFrom = segmentStart[segment];
			int snappedTo = segmentEnd[segment];
			double span = cumulative[toIndex] - cumulative[fromIndex];
			double fraction = span <= 1.0e-6 ? 0.0
					: Math.max(0.0, Math.min(1.0, (cumulative[rawIndex] - cumulative[fromIndex]) / span));
			Point a = snapped.get(snappedFrom);
			Point b = snapped.get(snappedTo);
			stations.add(new Station(a.x() + (b.x() - a.x()) * fraction,
					a.y() + (b.y() - a.y()) * fraction, station.name()));
		}
		return new Line(input.id(), input.reversed(), snapped, stations);
	}

	private static int nearestRawIndex(List<RawPoint> raw, double x, double y) {
		int best = 0;
		double bestDistance = Double.MAX_VALUE;
		for (int i = 0; i < raw.size(); i++) {
			RawPoint point = raw.get(i);
			double dx = point.x() - x;
			double dy = point.y() - y;
			double distance = dx * dx + dy * dy;
			if (distance < bestDistance) {
				bestDistance = distance;
				best = i;
			}
		}
		return best;
	}

	private static void simplify(List<RawPoint> points, int from, int to, double tolerance,
			List<Integer> kept) {
		if (to <= from + 1) {
			return;
		}
		RawPoint a = points.get(from);
		RawPoint b = points.get(to);
		double dx = b.x() - a.x();
		double dy = b.y() - a.y();
		double lengthSquared = dx * dx + dy * dy;
		double worst = -1.0;
		int worstIndex = -1;
		for (int i = from + 1; i < to; i++) {
			RawPoint p = points.get(i);
			double distance;
			if (lengthSquared < 1.0e-9) {
				distance = Math.hypot(p.x() - a.x(), p.y() - a.y());
			} else {
				double t = ((p.x() - a.x()) * dx + (p.y() - a.y()) * dy) / lengthSquared;
				t = Math.max(0.0, Math.min(1.0, t));
				double px = a.x() + dx * t;
				double py = a.y() + dy * t;
				distance = Math.hypot(p.x() - px, p.y() - py);
			}
			if (distance > worst) {
				worst = distance;
				worstIndex = i;
			}
		}
		if (worst > tolerance && worstIndex > from && worstIndex < to) {
			simplify(points, from, worstIndex, tolerance, kept);
			kept.add(worstIndex);
			simplify(points, worstIndex, to, tolerance, kept);
		}
	}
}
