package dev.transport.route;

import net.minecraft.world.level.material.MapColor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 把示意图画进原版地图画布（每张 128×128），支持多格拼接与站点名称。
 *
 * <p>地图画是锁定（locked）的原版地图：服务端写入颜色后地形更新不会再把它覆盖掉。
 * 多张地图按左上→右下切块，玩家在墙上把对应地图放进相邻的物品展示框就能拼成一张大图。
 * 颜色会量化到原版地图的 256 色调色板。
 *
 * <p>画面采用浅色底（地铁线路图风格）：彩色线路、普通站藏青粗环 + 底色空心圆、换乘站交叠圆环 +
 * 线路色方块、左上角线路图例（色块 + 线路名，同名称同颜色只列一次，仅列所选范围内可见的线路）
 * 以及深色站名。站点、站名、线路的尺寸都随画布缩放并限制上下限，避免大图过粗或小图糊成一团。
 */
public final class RailMapArt {
	public static final int SIZE = 128;
	/** 单边最多 10 格（10×128=1280 像素）。 */
	public static final int MAX_SIDE = 10;
	private static final int MARGIN = 6;
	private static final int[] PALETTE = new int[256];
	private static final int BACKGROUND = 0xFFF2EFE3;
	/** 站点圆环的藏青色（参考图取色 RGB 6,29,66）。 */
	private static final int STATION_OUTLINE = 0xFF061D42;
	private static final int TRANSFER_OUTLINE = STATION_OUTLINE;
	private static final int INK = 0xFF1F2329;
	private static final int LEGEND_BG = 0xFFEDE7D5;
	private static final int LEGEND_BORDER = 0xFF9AA0AA;
	/** AWT 不可用时只试一次，之后直接跳过文字。 */
	private static boolean fontUnavailable;

	static {
		for (int i = 0; i < 256; i++) {
			PALETTE[i] = MapColor.getColorFromPackedId(i);
		}
	}

	private RailMapArt() {
	}

	/** 一张地图画：{@code colors} 是 128×128 的调色板色号，{@code column}/{@code row} 从 0 开始（行在上）。 */
	public record Tile(byte[] colors, int column, int row) {
	}

	/** 合并后的站点：颜色顺序用于换乘图标里的方块排列，方向计数用于决定图标横排还是竖排。 */
	private static final class StationPoint {
		final String name;
		final int x;
		final int y;
		final List<Integer> colors = new ArrayList<>();
		int horizontalLines;
		int verticalLines;

		StationPoint(String name, int x, int y) {
			this.name = name;
			this.x = x;
			this.y = y;
		}

		void addLine(int color, double dx, double dy) {
			if (!colors.contains(color)) {
				colors.add(color);
			}
			if (Math.abs(dx) >= Math.abs(dy) * 1.3) {
				horizontalLines++;
			} else if (Math.abs(dy) >= Math.abs(dx) * 1.3) {
				verticalLines++;
			} else {
				// 斜线对横排/竖排各计一次，平局默认横排。
				horizontalLines++;
				verticalLines++;
			}
		}

		boolean isTransfer() {
			return colors.size() > 1;
		}

		/** 并行线路为东西向时图标竖排；南北向或 90° 交叉时图标横排。 */
		boolean lobesVertical() {
			return horizontalLines > verticalLines;
		}
	}

	private record LegendEntry(String text, int color, RailMapFont.Mask mask) {
	}

	/** 兼容旧调用：画成单格地图。 */
	public static void paint(byte[] colors, RailSchematic.Layout layout,
			Map<String, Integer> lineColors) {
		if (colors.length < SIZE * SIZE) {
			return;
		}
		List<Tile> tiles = paintTiles(layout, lineColors, 1, 1);
		System.arraycopy(tiles.get(0).colors(), 0, colors, 0, SIZE * SIZE);
	}

	/**
	 * 把整张示意图画到 {@code columns × rows} 张地图上并切块返回（顺序：先行后列，左上开始）。
	 */
	public static List<Tile> paintTiles(RailSchematic.Layout layout,
			Map<String, Integer> lineColors, int columns, int rows) {
		return paintTiles(layout, lineColors, Map.of(), columns, rows);
	}

	/**
	 * 同上，并带线路名称表用于左上角图例（没有名称时退化为线路 id）。
	 */
	public static List<Tile> paintTiles(RailSchematic.Layout layout,
			Map<String, Integer> lineColors, Map<String, String> lineNames, int columns, int rows) {
		if (layout == null || layout.isEmpty()) {
			return blankTiles(columns, rows);
		}
		return paintTiles(layout, lineColors, lineNames, columns, rows,
				layout.minX(), layout.minY(), layout.maxX(), layout.maxY());
	}

	/**
	 * 把示意图的指定矩形范围画到 {@code columns × rows} 张地图上（用于墙画自定义显示范围）。
	 *
	 * <p>范围坐标使用示意图坐标（{@link RailSchematic.Layout} 的同一坐标系），宽高比应尽量与
	 * {@code columns:rows} 一致，否则会按短边等比缩放并留出背景边。图例叠加在左上角。
	 */
	public static List<Tile> paintTiles(RailSchematic.Layout layout,
			Map<String, Integer> lineColors, Map<String, String> lineNames, int columns, int rows,
			double cropMinX, double cropMinY, double cropMaxX, double cropMaxY) {
		int cols = Math.max(1, Math.min(MAX_SIDE, columns));
		int rowCount = Math.max(1, Math.min(MAX_SIDE, rows));
		int width = cols * SIZE;
		int height = rowCount * SIZE;
		byte[] canvas = new byte[width * height];
		boolean[] blocked = new boolean[width * height];
		byte background = (byte) palette(BACKGROUND);
		Arrays.fill(canvas, background);
		double cropW = cropMaxX - cropMinX;
		double cropH = cropMaxY - cropMinY;
		if (layout == null || layout.isEmpty() || !(cropW > 1.0e-6) || !(cropH > 1.0e-6)) {
			return sliceTiles(canvas, width, rowCount, cols);
		}

		int unit = Math.max(1, Math.round(Math.min(width, height) / (float) SIZE));
		int margin = Math.max(4, Math.min(24, MARGIN * unit));
		List<LegendEntry> legend = buildLegend(layout, lineColors, lineNames, width, height, unit,
				cropMinX, cropMinY, cropMaxX, cropMaxY);
		int pad = Math.max(3, Math.min(8, Math.round(1.5f * unit)));
		double spanX = cropW;
		double spanY = cropH;
		double availableW = Math.max(1.0, width - 2.0 * margin);
		double availableH = Math.max(1.0, height - 2.0 * margin);
		double scale = Math.min(availableW / spanX, availableH / spanY);
		double offsetX = width / 2.0 - (cropMinX + cropMaxX) / 2.0 * scale;
		double offsetY = height / 2.0 - (cropMinY + cropMaxY) / 2.0 * scale;

		// 站点、站名、线路的尺寸都限制上下限：大画布不再线性变粗，小画布也不会小到看不清。
		int lineThickness = Math.max(2, Math.min(6, Math.round(unit * 1.0f)));
		int stationRadius = Math.max(2, Math.min(6, Math.round(1.6f * unit)));
		// 普通站圆环加粗到半径的约 40%，保证小画布上也看得清藏青描边。
		int stationOutline = Math.max(1, Math.min(3, Math.round(stationRadius * 0.4f)));
		// 换乘站图标：多个交叠圆环组成的花生形轮廓，每个圆内放一块对应线路颜色的方块。
		int transferRadius = stationRadius + Math.max(2, Math.round(unit * 0.3f));
		int transferStep = Math.max(3, Math.round(transferRadius * 0.85f));
		int transferOutline = Math.max(2, Math.min(5, Math.round(transferRadius * 0.35f)));
		byte outline = (byte) palette(STATION_OUTLINE);
		byte paper = (byte) palette(BACKGROUND);

		for (RailSchematic.Line line : layout.lines()) {
			int argb = lineColors.getOrDefault(line.id(), 0xFF8A93A0);
			byte color = (byte) palette(argb);
			var points = line.points();
			for (int i = 0; i + 1 < points.size(); i++) {
				var a = points.get(i);
				var b = points.get(i + 1);
				drawSegment(canvas, blocked, width, height,
						a.x() * scale + offsetX, a.y() * scale + offsetY,
						b.x() * scale + offsetX, b.y() * scale + offsetY, lineThickness, color);
			}
		}

		// 站点：普通站是藏青粗圆环 + 底色圆心（空心）；换乘站是交叠圆环（每个途经线路一个），
		// 圆内放对应线路颜色方块。同名且位置接近的站点合并成一个图标，避免换乘站叠成一团。
		double mergeDistance = Math.max(8.0, Math.min(22.0, 4.0 + 2.0 * unit));
		List<StationPoint> stationPoints = new ArrayList<>();
		for (RailSchematic.Line line : layout.lines()) {
			int lineColor = lineColors.getOrDefault(line.id(), 0xFF8A93A0);
			for (RailSchematic.Station station : line.stations()) {
				int x = (int) Math.round(station.x() * scale + offsetX);
				int y = (int) Math.round(station.y() * scale + offsetY);
				if (x < -64 || y < -64 || x > width + 64 || y > height + 64) {
					continue;
				}
				StationPoint existing = null;
				for (StationPoint candidate : stationPoints) {
					if (candidate.name.equalsIgnoreCase(station.name())
							&& Math.hypot(candidate.x - x, candidate.y - y) <= mergeDistance) {
						existing = candidate;
						break;
					}
				}
				double[] direction = directionAt(line.points(), station.x(), station.y());
				if (existing == null) {
					StationPoint point = new StationPoint(station.name(), x, y);
					point.addLine(lineColor, direction[0], direction[1]);
					stationPoints.add(point);
				} else {
					existing.addLine(lineColor, direction[0], direction[1]);
				}
			}
		}
		for (StationPoint station : stationPoints) {
			if (station.isTransfer()) {
				drawTransferStation(canvas, blocked, width, height, station,
						transferRadius, transferStep, transferOutline);
			} else {
				fillCircle(canvas, blocked, width, height, station.x, station.y, stationRadius, outline);
				fillCircle(canvas, blocked, width, height, station.x, station.y,
						Math.max(1, stationRadius - stationOutline), paper);
			}
		}

		// 图例叠加在左上角，先占位让站名避开这一块。
		int[] legendRect = legendBounds(legend, width, height, pad, margin);
		if (legendRect != null) {
			for (int y = legendRect[1]; y < legendRect[1] + legendRect[3]; y++) {
				for (int x = legendRect[0]; x < legendRect[0] + legendRect[2]; x++) {
					if (x >= 0 && x < width && y >= 0 && y < height) {
						blocked[y * width + x] = true;
					}
				}
			}
		}

		// 站名：避让线路/站点/图例/其他标签，优先放右侧、左侧、上、下与四个斜角。
		drawStationNames(canvas, blocked, width, height, stationPoints, stationRadius, unit,
				transferRadius, transferStep);

		if (!legend.isEmpty()) {
			drawLegend(canvas, width, height, legend, pad, margin);
		}
		return sliceTiles(canvas, width, rowCount, cols);
	}

	private static List<Tile> blankTiles(int columns, int rows) {
		int cols = Math.max(1, Math.min(MAX_SIDE, columns));
		int rowCount = Math.max(1, Math.min(MAX_SIDE, rows));
		byte[] canvas = new byte[cols * SIZE * rowCount * SIZE];
		Arrays.fill(canvas, (byte) palette(BACKGROUND));
		return sliceTiles(canvas, cols * SIZE, rowCount, cols);
	}

	private static List<Tile> sliceTiles(byte[] canvas, int width, int rowCount, int cols) {
		List<Tile> tiles = new ArrayList<>(cols * rowCount);
		for (int row = 0; row < rowCount; row++) {
			for (int column = 0; column < cols; column++) {
				byte[] colors = new byte[SIZE * SIZE];
				for (int y = 0; y < SIZE; y++) {
					System.arraycopy(canvas, (row * SIZE + y) * width + column * SIZE,
							colors, y * SIZE, SIZE);
				}
				tiles.add(new Tile(colors, column, row));
			}
		}
		return tiles;
	}

	private static int[] legendBounds(List<LegendEntry> entries, int width, int height, int pad,
			int margin) {
		if (entries.isEmpty()) {
			return null;
		}
		int chipWidth = 6;
		int textWidth = 0;
		for (LegendEntry entry : entries) {
			textWidth = Math.max(textWidth, entry.mask.width());
		}
		int panelWidth = Math.min(width - 2 * margin, pad * 2 + chipWidth + 4 + textWidth);
		return new int[] {margin, margin, panelWidth, legendHeight(entries, pad)};
	}

	private static List<LegendEntry> buildLegend(RailSchematic.Layout layout,
			Map<String, Integer> lineColors, Map<String, String> lineNames, int width, int height,
			int unit, double cropMinX, double cropMinY, double cropMaxX, double cropMaxY) {
		if (fontUnavailable || lineNames == null || lineNames.isEmpty() || layout.lines().isEmpty()) {
			return List.of();
		}
		int fontSize = Math.max(12, Math.min(16, Math.round(Math.min(width, height) / 36.0f)));
		List<LegendEntry> entries = new ArrayList<>();
		java.util.Set<String> seen = new java.util.HashSet<>();
		for (RailSchematic.Line line : layout.lines()) {
			if (!lineInCrop(line, cropMinX, cropMinY, cropMaxX, cropMaxY)) {
				continue;
			}
			String name = lineNames.getOrDefault(line.id(), line.id());
			if (name == null || name.isBlank()) {
				name = line.id();
			}
			int color = lineColors.getOrDefault(line.id(), 0xFF8A93A0);
			// 绑定复线共享名称与颜色：图例里同名同色只显示一次。
			String key = name.trim().toLowerCase(Locale.ROOT) + "#" + color;
			if (!seen.add(key)) {
				continue;
			}
			RailMapFont.Mask mask;
			try {
				mask = RailMapFont.mask(name, fontSize);
			} catch (Throwable unavailable) {
				fontUnavailable = true;
				return List.of();
			}
			if (mask != null) {
				entries.add(new LegendEntry(name, color, mask));
			}
		}
		return entries;
	}

	/** 线路是否有一部分落在所选显示范围内（用于图例过滤）。 */
	private static boolean lineInCrop(RailSchematic.Line line, double minX, double minY,
			double maxX, double maxY) {
		for (RailSchematic.Station station : line.stations()) {
			if (station.x() >= minX && station.x() <= maxX && station.y() >= minY && station.y() <= maxY) {
				return true;
			}
		}
		List<RailSchematic.Point> points = line.points();
		for (RailSchematic.Point point : points) {
			if (point.x() >= minX && point.x() <= maxX && point.y() >= minY && point.y() <= maxY) {
				return true;
			}
		}
		for (int i = 0; i + 1 < points.size(); i++) {
			RailSchematic.Point a = points.get(i);
			RailSchematic.Point b = points.get(i + 1);
			if (segmentHitsRect(a.x(), a.y(), b.x(), b.y(), minX, minY, maxX, maxY)) {
				return true;
			}
		}
		return false;
	}

	/** 线段与轴对齐矩形是否相交（Liang–Barsky 裁剪）。 */
	private static boolean segmentHitsRect(double x1, double y1, double x2, double y2,
			double minX, double minY, double maxX, double maxY) {
		double dx = x2 - x1;
		double dy = y2 - y1;
		double[] p = {-dx, dx, -dy, dy};
		double[] q = {x1 - minX, maxX - x1, y1 - minY, maxY - y1};
		double t0 = 0.0;
		double t1 = 1.0;
		for (int i = 0; i < 4; i++) {
			if (Math.abs(p[i]) < 1.0e-9) {
				if (q[i] < 0.0) {
					return false;
				}
				continue;
			}
			double r = q[i] / p[i];
			if (p[i] < 0.0) {
				if (r > t1) {
					return false;
				}
				if (r > t0) {
					t0 = r;
				}
			} else {
				if (r < t0) {
					return false;
				}
				if (r < t1) {
					t1 = r;
				}
			}
		}
		return t0 <= t1;
	}

	private static int legendHeight(List<LegendEntry> entries, int pad) {
		if (entries.isEmpty()) {
			return 0;
		}
		int height = pad * 2;
		for (LegendEntry entry : entries) {
			height += entry.mask.height() + 4;
		}
		return height;
	}

	private static void drawLegend(byte[] canvas, int width, int height, List<LegendEntry> entries,
			int pad, int margin) {
		int chipWidth = 6;
		int textWidth = 0;
		for (LegendEntry entry : entries) {
			textWidth = Math.max(textWidth, entry.mask.width());
		}
		int panelWidth = Math.min(width - 2 * margin, pad * 2 + chipWidth + 4 + textWidth);
		int panelHeight = legendHeight(entries, pad);
		int x = margin;
		int y = margin;
		byte background = (byte) palette(LEGEND_BG);
		byte border = (byte) palette(LEGEND_BORDER);
		// 面板背景与细边框
		drawRect(canvas, null, width, height, x, y, panelWidth, panelHeight, background);
		drawRect(canvas, null, width, height, x, y, panelWidth, 1, border);
		drawRect(canvas, null, width, height, x, y + panelHeight - 1, panelWidth, 1, border);
		drawRect(canvas, null, width, height, x, y, 1, panelHeight, border);
		drawRect(canvas, null, width, height, x + panelWidth - 1, y, 1, panelHeight, border);
		byte white = (byte) palette(INK);
		int rowY = y + pad;
		for (LegendEntry entry : entries) {
			drawRect(canvas, null, width, height, x + pad, rowY + Math.max(0, (entry.mask.height() - chipWidth) / 2),
					chipWidth, chipWidth, (byte) palette(entry.color));
			int textX = x + pad + chipWidth + 4;
			int textY = rowY;
			for (int maskY = 0; maskY < entry.mask.height(); maskY++) {
				for (int maskX = 0; maskX < entry.mask.width(); maskX++) {
					if (!entry.mask.pixels()[maskY * entry.mask.width() + maskX]) {
						continue;
					}
					int px = textX + maskX;
					int py = textY + maskY;
					if (px >= 0 && px < width && py >= 0 && py < height) {
						canvas[py * width + px] = white;
					}
				}
			}
			rowY += entry.mask.height() + 4;
		}
	}

	/**
	 * 画换乘站图标：每个经过该站的线路对应一个圆环，圆环沿水平方向错开形成重叠的花生形轮廓，
	 * 圆内放一块线路颜色方块；位置随线路数量自适应（2 条线即参考图的双圆图标）。
	 */
	private static void drawTransferStation(byte[] canvas, boolean[] blocked, int width, int height,
			StationPoint station, int radius, int step, int outlineThickness) {
		int count = station.colors.size();
		int total = count * step;
		byte outline = (byte) palette(TRANSFER_OUTLINE);
		byte paper = (byte) palette(BACKGROUND);
		int innerRadius = Math.max(1, radius - outlineThickness);
		boolean vertical = station.lobesVertical();
		int squareSize = Math.max(3, Math.min(innerRadius * 2 - 1, Math.round(radius * 0.5f)));
		if (vertical) {
			int y0 = Math.round(station.y - total / 2.0f);
			for (int i = 0; i < count; i++) {
				int cy = y0 + i * step + step / 2;
				fillCircle(canvas, blocked, width, height, station.x, cy, radius, outline);
			}
			for (int i = 0; i < count; i++) {
				int cy = y0 + i * step + step / 2;
				fillCircle(canvas, blocked, width, height, station.x, cy, innerRadius, paper);
			}
			for (int i = 0; i < count; i++) {
				int sy = y0 + i * step;
				drawRect(canvas, blocked, width, height, station.x - squareSize / 2, sy,
						squareSize, step, (byte) palette(station.colors.get(i)));
			}
			return;
		}
		int x0 = Math.round(station.x - total / 2.0f);
		for (int i = 0; i < count; i++) {
			int cx = x0 + i * step + step / 2;
			fillCircle(canvas, blocked, width, height, cx, station.y, radius, outline);
		}
		for (int i = 0; i < count; i++) {
			int cx = x0 + i * step + step / 2;
			fillCircle(canvas, blocked, width, height, cx, station.y, innerRadius, paper);
		}
		for (int i = 0; i < count; i++) {
			int sx = x0 + i * step;
			drawRect(canvas, blocked, width, height, sx, station.y - squareSize / 2,
					step, squareSize, (byte) palette(station.colors.get(i)));
		}
	}

	private static void drawStationNames(byte[] canvas, boolean[] blocked, int width, int height,
			List<StationPoint> stations, int stationRadius, int unit, int transferRadius,
			int transferStep) {
		if (fontUnavailable) {
			return;
		}
		// 2×2（256px）也至少用 14px 字，避免小画布上的站名糊成一片。
		int fontSize = Math.max(14, Math.min(20, Math.round(Math.min(width, height) / 32.0f)));
		byte ink = (byte) palette(INK);
		int gap = Math.max(2, Math.min(4, Math.round(unit / 2.0f)));
		int markerRadius = stationRadius + 2;
		List<int[]> placed = new ArrayList<>();
		for (StationPoint station : stations) {
			RailMapFont.Mask mask;
			try {
				mask = RailMapFont.mask(station.name, fontSize);
			} catch (Throwable unavailable) {
				fontUnavailable = true;
				return;
			}
			if (mask == null) {
				continue;
			}
			int textWidth = mask.width();
			int textHeight = mask.height();
			int count = station.colors.size();
			int halfWidth = markerRadius;
			int halfHeight = markerRadius;
			if (count > 1) {
				if (station.lobesVertical()) {
					halfWidth = transferRadius + 2;
					halfHeight = transferRadius + (count - 1) * transferStep / 2 + 2;
				} else {
					halfWidth = transferRadius + (count - 1) * transferStep / 2 + 2;
					halfHeight = transferRadius + 2;
				}
			}
			int vCenter = station.y - textHeight / 2;
			int above = station.y - halfHeight - gap - textHeight;
			int below = station.y + halfHeight + gap;
			int side = halfWidth + gap;
			int[][] candidates = {
					{station.x + side, vCenter},
					{station.x - side - textWidth, vCenter},
					{station.x - textWidth / 2, above},
					{station.x - textWidth / 2, below},
					{station.x + side - 1, above},
					{station.x - side - textWidth + 1, above},
					{station.x + side - 1, below},
					{station.x - side - textWidth + 1, below},
			};
			for (int[] candidate : candidates) {
				int lx = candidate[0];
				int ly = candidate[1];
				if (lx < 3 || ly < 3 || lx + textWidth > width - 3 || ly + textHeight > height - 3) {
					continue;
				}
				boolean blockedRect = false;
				for (int y = Math.max(0, ly - 1); y < Math.min(height, ly + textHeight + 1)
						&& !blockedRect; y++) {
					for (int x = Math.max(0, lx - 1); x < Math.min(width, lx + textWidth + 1); x++) {
						if (blocked[y * width + x]) {
							blockedRect = true;
							break;
						}
					}
				}
				if (blockedRect) {
					continue;
				}
				for (int[] rect : placed) {
					if (lx < rect[2] && lx + textWidth > rect[0]
							&& ly < rect[3] && ly + textHeight > rect[1]) {
						blockedRect = true;
						break;
					}
				}
				if (blockedRect) {
					continue;
				}
				boolean[] pixels = mask.pixels();
				for (int y = 0; y < textHeight; y++) {
					for (int x = 0; x < textWidth; x++) {
						if (pixels[y * textWidth + x]) {
							canvas[(ly + y) * width + lx + x] = ink;
						}
					}
				}
				placed.add(new int[] {lx - 1, ly - 1, lx + textWidth + 1, ly + textHeight + 1});
				break;
			}
		}
	}

	private static void drawSegment(byte[] canvas, boolean[] blocked, int width, int height,
			double x1, double y1, double x2, double y2, int thickness, byte color) {
		double dx = x2 - x1;
		double dy = y2 - y1;
		int steps = Math.max(1, (int) Math.ceil(Math.max(Math.abs(dx), Math.abs(dy))));
		int from = -(thickness / 2);
		for (int i = 0; i <= steps; i++) {
			double t = (double) i / steps;
			int x = (int) Math.round(x1 + dx * t);
			int y = (int) Math.round(y1 + dy * t);
			drawRect(canvas, blocked, width, height, x + from, y + from, thickness, thickness, color);
		}
	}

	private static void fillCircle(byte[] canvas, boolean[] blocked, int width, int height,
			int cx, int cy, int radius, byte color) {
		if (radius <= 0) {
			drawRect(canvas, blocked, width, height, cx, cy, 1, 1, color);
			return;
		}
		int limit = radius * radius + radius;
		for (int dy = -radius; dy <= radius; dy++) {
			int dx = (int) Math.floor(Math.sqrt(Math.max(0, limit - dy * dy)));
			drawRect(canvas, blocked, width, height, cx - dx, cy + dy, dx * 2 + 1, 1, color);
		}
	}

	/** 取线路在站点附近最近的线段方向，供换乘图标自适应横排/竖排。 */
	private static double[] directionAt(List<RailSchematic.Point> points, double x, double y) {
		if (points.size() < 2) {
			return new double[] {1.0, 0.0};
		}
		double best = Double.MAX_VALUE;
		double bestDx = 1.0;
		double bestDy = 0.0;
		for (int i = 0; i + 1 < points.size(); i++) {
			RailSchematic.Point a = points.get(i);
			RailSchematic.Point b = points.get(i + 1);
			double dx = b.x() - a.x();
			double dy = b.y() - a.y();
			double lengthSq = dx * dx + dy * dy;
			if (lengthSq < 1.0e-9) {
				continue;
			}
			double t = ((x - a.x()) * dx + (y - a.y()) * dy) / lengthSq;
			t = Math.max(0.0, Math.min(1.0, t));
			double px = a.x() + dx * t - x;
			double py = a.y() + dy * t - y;
			double distance = px * px + py * py;
			if (distance < best) {
				best = distance;
				bestDx = dx;
				bestDy = dy;
			}
		}
		return new double[] {bestDx, bestDy};
	}

	private static void fillSectors(byte[] canvas, int width, int height, int cx, int cy,
			int radius, List<Integer> colors) {
		int count = colors.size();
		for (int dy = -radius; dy <= radius; dy++) {
			for (int dx = -radius; dx <= radius; dx++) {
				if (dx * dx + dy * dy > radius * radius) {
					continue;
				}
				int px = cx + dx;
				int py = cy + dy;
				if (px < 0 || px >= width || py < 0 || py >= height) {
					continue;
				}
				double angle = (Math.atan2(dy, dx) + Math.PI) / (2.0 * Math.PI);
				int index = Math.min(count - 1, Math.max(0, (int) (angle * count)));
				canvas[py * width + px] = (byte) palette(colors.get(index));
			}
		}
	}

	private static void drawRect(byte[] canvas, boolean[] blocked, int width, int height,
			int x, int y, int sizeX, int sizeY, byte color) {
		for (int dy = 0; dy < sizeY; dy++) {
			int py = y + dy;
			if (py < 0 || py >= height) {
				continue;
			}
			for (int dx = 0; dx < sizeX; dx++) {
				int px = x + dx;
				if (px < 0 || px >= width) {
					continue;
				}
				canvas[py * width + px] = color;
				if (blocked != null) {
					blocked[py * width + px] = true;
				}
			}
		}
	}

	/** 在 256 色调色板里找与目标颜色最接近的色号（忽略透明度）。 */
	private static int palette(int argb) {
		int targetR = (argb >> 16) & 0xFF;
		int targetG = (argb >> 8) & 0xFF;
		int targetB = argb & 0xFF;
		int best = 0;
		int bestDistance = Integer.MAX_VALUE;
		for (int i = 0; i < PALETTE.length; i++) {
			int color = PALETTE[i];
			int dr = ((color >> 16) & 0xFF) - targetR;
			int dg = ((color >> 8) & 0xFF) - targetG;
			int db = (color & 0xFF) - targetB;
			int distance = dr * dr + dg * dg + db * db;
			if (distance < bestDistance) {
				bestDistance = distance;
				best = i;
			}
		}
		return best;
	}
}
