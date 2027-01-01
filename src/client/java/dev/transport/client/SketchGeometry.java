package dev.transport.client;

import dev.transport.net.SketchesPayload;

import java.util.List;

/**
 * 画线的平面几何：闭合判定、面积、重心、点是否在面内。
 *
 * <p>这些计算同时被地图渲染（{@link MapOverlay}）和画笔交互（{@link SketchPen}）使用，
 * 集中在一处的意义是"看到的面"和"点得到的面"永远是同一个：如果渲染用一套容差、拾取用另一套，
 * 就会出现"面明明在这儿、鼠标却点不中"这种说不清的 bug。
 *
 * <p>坐标一律是画线点本身的世界坐标（格），不做屏幕换算——缩放/平移只影响绘制。
 */
final class SketchGeometry {
	/** 闭合判定：首尾世界距离不超过这么多格（画笔收圈时会精确重合，老数据可能差几格）。 */
	static final double CLOSE_GAP_BLOCKS = 4.0;
	/** 面至少这么大（格²）才当作面：偶尔首尾靠近的"C"形不该变成色块。 */
	static final double MIN_AREA = 128.0;

	private SketchGeometry() {
	}

	/**
	 * 判断一条画线是不是"圈"（可以当作一个面）。
	 *
	 * <p>至少 4 个点（三角形闭合后首尾各一个点），首尾距离 ≤ {@link #CLOSE_GAP_BLOCKS}，
	 * 且围出面积 ≥ {@link #MIN_AREA}。
	 */
	static boolean isClosedLoop(List<SketchesPayload.Point> points) {
		int count = points.size();
		if (count < 4) {
			return false;
		}
		SketchesPayload.Point first = points.get(0);
		SketchesPayload.Point last = points.get(count - 1);
		if (Math.hypot(last.x() - first.x(), last.z() - first.z()) > CLOSE_GAP_BLOCKS) {
			return false;
		}
		return Math.abs(area(points)) >= MIN_AREA;
	}

	/** 折线围出的面积（鞋带公式，格²）。首尾重合时最后一条边长度为 0，不影响结果。 */
	static double area(List<SketchesPayload.Point> points) {
		double sum = 0.0;
		for (int i = 0; i < points.size(); i++) {
			SketchesPayload.Point a = points.get(i);
			SketchesPayload.Point b = points.get((i + 1) % points.size());
			sum += (double) a.x() * b.z() - (double) b.x() * a.z();
		}
		return sum * 0.5;
	}

	/**
	 * 面的重心（面积加权），用于把面名称画在中间。
	 *
	 * <p>退化图形（点几乎共线、面积≈0）退回顶点平均值，保证名称不会因为算不出重心而消失。
	 */
	static double[] centroid(List<SketchesPayload.Point> points) {
		int count = points.size();
		if (count == 0) {
			return null;
		}
		double surface = area(points);
		if (Math.abs(surface) < 1.0E-3) {
			double sx = 0.0;
			double sz = 0.0;
			for (SketchesPayload.Point point : points) {
				sx += point.x();
				sz += point.z();
			}
			return new double[] {sx / count, sz / count};
		}
		double cx = 0.0;
		double cz = 0.0;
		for (int i = 0; i < count; i++) {
			SketchesPayload.Point a = points.get(i);
			SketchesPayload.Point b = points.get((i + 1) % count);
			double cross = (double) a.x() * b.z() - (double) b.x() * a.z();
			cx += (a.x() + b.x()) * cross;
			cz += (a.z() + b.z()) * cross;
		}
		return new double[] {cx / (6.0 * surface), cz / (6.0 * surface)};
	}

	/** 偶奇射线法：世界坐标点是否落在闭合折线内（面的悬停命中判定）。 */
	static boolean contains(List<SketchesPayload.Point> points, double x, double z) {
		boolean inside = false;
		int count = points.size();
		for (int i = 0, j = count - 1; i < count; j = i++) {
			SketchesPayload.Point a = points.get(i);
			SketchesPayload.Point b = points.get(j);
			if ((a.z() > z) != (b.z() > z)) {
				double t = (z - a.z()) / (double) (b.z() - a.z());
				if (x < a.x() + t * (b.x() - a.x())) {
					inside = !inside;
				}
			}
		}
		return inside;
	}
}
