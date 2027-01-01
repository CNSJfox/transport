package dev.transport.client;

import dev.transport.net.RailLinesPayload;
import dev.transport.net.WallMapTilePayload;
import dev.transport.route.RailMapArt;
import dev.transport.route.RailSchematic;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 铁路线路图界面（V 键）：把当前维度的线路画成地铁线路图风格的示意图。
 *
 * <p>亮色 = 当前可前往的线路（玩家所在的线路及其绑定伙伴线），灰色 = 当前去不了的线路；
 * 可前往的站点点击即可设为目的地。支持滚轮缩放、左键拖动平移，底部可以取得可挂墙的地图画。
 */
public class RailMapScreen extends Screen {
	private static final double PADDING = 26.0;
	private static final double MIN_ZOOM = 0.5;
	private static final double MAX_ZOOM = 12.0;
	/** 地图纸底色（与墙画、M 键地图画的站点空心圆心保持一致）。 */
	private static final int MAP_PAPER = 0xFFF2EFE3;
	/** 站点圆环的藏青色（与墙画 / M 键地图统一）。 */
	private static final int STATION_OUTLINE = 0xFF061D42;
	/**
	 * 站点标记在屏幕上的固定半径（像素，不随缩放倍数变化）：
	 * 普通站 / 换乘站 / 不可前往站。想整体放大或缩小站点时只改这三个常量。
	 */
	private static final int STATION_RADIUS = 3;
	private static final int TRANSFER_RADIUS = 4;
	private static final int UNREACHABLE_RADIUS = 2;

	private final Screen parent;
	/** 非空时处于「地图画显示范围」选择模式：框内就是将要渲染成地图画的区域。 */
	private final WallMapSelection.Wall wall;
	private final Map<String, Integer> lineColors = new HashMap<>();
	private List<RailLinesPayload.Entry> lines = new ArrayList<>();
	private RailSchematic.Layout layout;
	private long dataVersion = -1;
	private RailAccess access = RailAccess.empty();
	private Button makeMapButton;
	private Button navButton;
	private Button cropConfirmButton;
	private int cropLeft;
	private int cropTop;
	private int cropRight;
	private int cropBottom;
	/** V 键导航模式：开启后点击任意站名会规划从“所在站”到该站的路线。 */
	private boolean navMode;
	private RailNavPlanner.Plan navPlan;
	/** 导航失败/提示的翻译键（显示在底部提示行）；没有时显示默认导航提示。 */
	private String navNoticeKey;

	private int mapLeft;
	private int mapTop;
	private int mapRight;
	private int mapBottom;
	private double zoom = 1.0;
	private double panX;
	private double panY;
	private double fitScale = 1.0;
	private double layoutCenterX;
	private double layoutCenterY;

	private boolean pressedInMap;
	private boolean dragged;
	private double pressX;
	private double pressY;
	private List<Visual> visuals = List.of();

	/** 屏幕上的一个站点标记（可能合并了多条线路上的同名站）。 */
	private static final class Visual {
		final String name;
		final int x;
		final int y;
		boolean reachable;
		boolean transfer;
		/** 换乘站/多线站：经过该站的各条线路颜色（用于多色环）。 */
		final List<Integer> colors = new ArrayList<>();
		boolean current;
		boolean navTarget;
		boolean labelDrawn;
		int labelX;
		int labelY;
		int labelW;
		int labelH;
		String labelText;

		Visual(String name, int x, int y, boolean reachable, boolean transfer, int color) {
			this.name = name;
			this.x = x;
			this.y = y;
			this.reachable = reachable;
			this.transfer = transfer;
			addColor(color);
		}

		void addColor(int color) {
			if (!colors.contains(color)) {
				colors.add(color);
			}
		}

		void addColors(List<Integer> others) {
			for (int color : others) {
				addColor(color);
			}
		}
	}

	public RailMapScreen(Screen parent) {
		this(parent, null);
	}

	public RailMapScreen(Screen parent, WallMapSelection.Wall wall) {
		super(Component.translatable(wall == null ? "transport.railmap.title"
				: "transport.railmap.crop_title"));
		this.parent = parent;
		this.wall = wall;
	}

	private boolean cropMode() {
		return wall != null;
	}

	@Override
	protected void init() {
		mapLeft = 14;
		mapRight = Math.max(mapLeft + 200, width - 14);
		mapTop = 40;
		mapBottom = Math.max(mapTop + 80, height - 64);
		refreshData();
		computeCropRect();
		addBottomButtons();
	}

	/** 计算地图画取景框（固定在地图面板中央，比例等于展示框墙的 列:行）。 */
	private void computeCropRect() {
		if (wall == null) {
			cropLeft = cropTop = cropRight = cropBottom = 0;
			return;
		}
		double maxW = Math.max(40.0, mapRight - mapLeft - 48.0);
		double maxH = Math.max(40.0, mapBottom - mapTop - 36.0);
		double aspect = (double) wall.columns() / Math.max(1, wall.rows());
		double cropW = maxW;
		double cropH = cropW / aspect;
		if (cropH > maxH) {
			cropH = maxH;
			cropW = cropH * aspect;
		}
		int cx = (mapLeft + mapRight) / 2;
		int cy = (mapTop + mapBottom) / 2;
		cropLeft = (int) Math.round(cx - cropW / 2.0);
		cropRight = (int) Math.round(cx + cropW / 2.0);
		cropTop = (int) Math.round(cy - cropH / 2.0);
		cropBottom = (int) Math.round(cy + cropH / 2.0);
	}

	private Component navText() {
		return Component.translatable(navMode ? "transport.railmap.nav_active"
				: "transport.railmap.nav_button");
	}

	private void addBottomButtons() {
		Font font = Minecraft.getInstance().font;
		Component resetText = Component.translatable("transport.railmap.reset");
		int gap = 4;
		int resetW = Math.max(44, font.width(resetText) + 12);
		if (cropMode()) {
			Component confirmText = Component.translatable("transport.railmap.crop_confirm");
			Component cancelText = Component.translatable("transport.ui.cancel");
			int confirmW = Math.max(60, font.width(confirmText) + 12);
			int cancelW = Math.max(44, font.width(cancelText) + 12);
			int total = resetW + confirmW + cancelW + gap * 2;
			int x = (width - total) / 2;
			int y = height - 34;
			addRenderableWidget(Button.builder(resetText, b -> {
				zoom = 1.0;
				panX = 0.0;
				panY = 0.0;
			}).bounds(x, y, resetW, 20).build());
			x += resetW + gap;
			cropConfirmButton = addRenderableWidget(Button.builder(confirmText, b -> generateMapArt())
					.bounds(x, y, confirmW, 20).build());
			x += confirmW + gap;
			addRenderableWidget(Button.builder(cancelText, b -> close())
					.bounds(x, y, cancelW, 20).build());
			cropConfirmButton.active = layout != null && !layout.isEmpty();
			return;
		}
		Component mapText = Component.translatable("transport.railmap.make_map");
		Component doneText = Component.translatable("transport.ui.done");
		int navW = Math.max(44, Math.max(font.width(Component.translatable("transport.railmap.nav_button")),
				font.width(Component.translatable("transport.railmap.nav_active"))) + 12);
		int mapW = Math.max(48, font.width(mapText) + 12);
		int doneW = Math.max(44, font.width(doneText) + 12);
		int total = resetW + navW + mapW + doneW + gap * 3;
		boolean singleRow = total <= width - 8;
		int y1;
		int x;
		if (singleRow) {
			y1 = height - 34;
			x = (width - total) / 2;
		} else {
			// 宽度不够时拆成两行：重置/导航 与 取得地图画/完成，避免按钮挤出屏幕。
			y1 = height - 56;
			int row1W = resetW + navW + gap;
			x = (width - row1W) / 2;
		}
		addRenderableWidget(Button.builder(resetText, b -> {
			zoom = 1.0;
			panX = 0.0;
			panY = 0.0;
		}).bounds(x, y1, resetW, 20).build());
		x += resetW + gap;
		navButton = addRenderableWidget(Button.builder(navText(), b -> {
			navMode = !navMode;
			navPlan = null;
			navNoticeKey = null;
			((Button) b).setMessage(navText());
		}).bounds(x, y1, navW, 20).build());
		navButton.active = layout != null && !layout.isEmpty();
		if (singleRow) {
			x += navW + gap;
		} else {
			int row2W = mapW + doneW + gap;
			x = (width - row2W) / 2;
			y1 = height - 32;
		}
		makeMapButton = addRenderableWidget(Button.builder(mapText, b -> {
			WallMapSelection.start(parent);
			Minecraft.getInstance().setScreen(null);
		}).bounds(x, y1, mapW, 20).build());
		x += mapW + gap;
		addRenderableWidget(Button.builder(doneText, b -> close())
				.bounds(x, y1, doneW, 20).build());
	}

	/** 重新读取线路数据、计算示意图布局和可达性。 */
	private void refreshData() {
		dataVersion = RailLineMarkers.version();
		var player = Minecraft.getInstance().player;
		if (player == null) {
			lines = List.of();
			layout = null;
			return;
		}
		String dimension = player.level().dimension().identifier().toString();
		List<RailLinesPayload.Entry> found = new ArrayList<>();
		for (RailLinesPayload.Entry line : RailLineMarkers.lines()) {
			if (line.dimension().equals(dimension)) {
				found.add(line);
			}
		}
		found.sort(Comparator.comparing(RailLinesPayload.Entry::id));
		lines = found;

		List<RailSchematic.Input> inputs = new ArrayList<>();
		lineColors.clear();
		for (RailLinesPayload.Entry line : lines) {
			lineColors.put(line.id(), displayColor(line));
			List<RailSchematic.RawPoint> points = new ArrayList<>(line.points().size());
			for (RailLinesPayload.Point point : line.points()) {
				points.add(new RailSchematic.RawPoint(point.x() + 0.5, point.z() + 0.5));
			}
			List<RailSchematic.InputStation> stations = new ArrayList<>();
			for (RailLinesPayload.Station station : line.stations()) {
				stations.add(new RailSchematic.InputStation(station.x() + 0.5, station.z() + 0.5,
						station.name()));
			}
			inputs.add(new RailSchematic.Input(line.id(), line.reversed(), points, stations));
		}
		layout = RailSchematic.layout(inputs);
		if (!layout.isEmpty()) {
			layoutCenterX = (layout.minX() + layout.maxX()) / 2.0;
			layoutCenterY = (layout.minY() + layout.maxY()) / 2.0;
			double availableW = Math.max(1.0, mapRight - mapLeft - 2.0 * PADDING);
			double availableH = Math.max(1.0, mapBottom - mapTop - 2.0 * PADDING);
			double spanX = Math.max(1.0e-6, layout.maxX() - layout.minX());
			double spanY = Math.max(1.0e-6, layout.maxY() - layout.minY());
			fitScale = Math.min(availableW / spanX, availableH / spanY);
			if (!Double.isFinite(fitScale) || fitScale <= 0.0) {
				fitScale = 1.0;
			}
			fitScale = Math.min(fitScale, 160.0);
		} else {
			fitScale = 1.0;
		}
		computeReachability(player);
		navPlan = null;
		navNoticeKey = null;
		if (makeMapButton != null) {
			makeMapButton.active = layout != null && !layout.isEmpty();
		}
		if (cropConfirmButton != null) {
			cropConfirmButton.active = layout != null && !layout.isEmpty();
		}
		if (navButton != null) {
			navButton.active = layout != null && !layout.isEmpty();
		}
	}

	private static int displayColor(RailLinesPayload.Entry line) {
		if (line.color() != 0) {
			return line.color() | 0xFF000000;
		}
		return line.locked() ? 0xFFFFC107 : 0xFF8B97A8;
	}

	/** 与 V 键线路图共用 RailAccess：和服务端 railQuickGo / railLineStationGoto 的方向判断保持一致。 */
	private void computeReachability(net.minecraft.world.entity.player.Player player) {
		access = RailAccess.compute(player, lines);
	}

	private RailLinesPayload.Entry resolvePartner(RailLinesPayload.Entry line) {
		String token = line.linkOrEmpty();
		if (token.isBlank()) {
			return null;
		}
		for (RailLinesPayload.Entry candidate : lines) {
			if (candidate.id().equals(token)) {
				return candidate;
			}
		}
		for (RailLinesPayload.Entry candidate : lines) {
			if (candidate.displayName().equalsIgnoreCase(token)) {
				return candidate;
			}
		}
		for (RailLinesPayload.Entry candidate : lines) {
			if (!candidate.aliasOrEmpty().isBlank() && candidate.aliasOrEmpty().equalsIgnoreCase(token)) {
				return candidate;
			}
		}
		return null;
	}

	private static RailLinesPayload.Station findStation(RailLinesPayload.Entry line, String name) {
		for (RailLinesPayload.Station station : line.stations()) {
			if (station.name().equalsIgnoreCase(name)) {
				return station;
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

	private static double nearestDistanceSq(List<RailLinesPayload.Point> points, double x, double z) {
		double best = Double.MAX_VALUE;
		for (RailLinesPayload.Point point : points) {
			double dx = point.x() + 0.5 - x;
			double dz = point.z() + 0.5 - z;
			double distance = dx * dx + dz * dz;
			if (distance < best) {
				best = distance;
			}
		}
		return best;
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
		return value.toLowerCase(Locale.ROOT);
	}

	@Override
	public void tick() {
		if (dataVersion != RailLineMarkers.version()) {
			refreshData();
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		if (dataVersion != RailLineMarkers.version()) {
			refreshData();
		}
		Font font = Minecraft.getInstance().font;
		// 面板
		graphics.fill(mapLeft - 2, mapTop - 2, mapRight + 2, mapBottom + 2, 0xFF313846);
		graphics.fill(mapLeft, mapTop, mapRight, mapBottom, 0xFFF2EFE3);
		// 标题与状态
		graphics.centeredText(font, title, width / 2, 8, 0xFFFFFFFF);
		String status;
		int statusColor = 0xFFFFFFFF;
		if (cropMode()) {
			status = Component.translatable("transport.railmap.crop_status",
					String.valueOf(wall.columns()), String.valueOf(wall.rows())).getString();
		} else {
			String currentLineId = access.currentLineId();
			RailLinesPayload.Entry current = currentLineId == null ? null : findLine(currentLineId);
			if (current != null) {
				if (access.currentStationName() != null) {
					status = Component.translatable("transport.railmap.current_here",
							current.displayName(), access.currentStationName()).getString();
				} else {
					status = Component.translatable("transport.railmap.current", current.displayName()).getString();
				}
			} else {
				status = Component.translatable("transport.railmap.nearby_none").getString();
				statusColor = 0xFFFFD37A;
			}
		}
		graphics.centeredText(font, Component.literal(status), width / 2, 22, statusColor);
		// 提示：导航模式下换成导航提示/失败原因；取景模式下显示操作提示
		String hint;
		int hintColor = 0xFFD8DCE3;
		if (cropMode()) {
			hint = Component.translatable("transport.railmap.crop_hint").getString();
		} else if (navMode) {
			hint = navNoticeKey != null
					? Component.translatable(navNoticeKey).getString()
					: Component.translatable("transport.railmap.nav_hint").getString();
			hintColor = navNoticeKey != null ? 0xFFFFC06B : 0xFFFFE08A;
		} else {
			hint = Component.translatable("transport.railmap.hint").getString();
		}
		graphics.centeredText(font, Component.literal(hint), width / 2, height - 50, hintColor);

		graphics.enableScissor(mapLeft, mapTop, mapRight, mapBottom);
		if (layout == null || layout.isEmpty()) {
			String empty = Component.translatable("transport.railmap.no_line").getString();
			graphics.centeredText(font, Component.literal(empty), width / 2, (mapTop + mapBottom) / 2,
					0xFF6C727C);
			visuals = List.of();
		} else {
			drawMap(graphics, font, mouseX, mouseY);
		}
		graphics.disableScissor();

		// 按钮必须画在面板之上
		super.extractRenderState(graphics, mouseX, mouseY, partialTick);
	}

	private RailLinesPayload.Entry findLine(String id) {
		for (RailLinesPayload.Entry line : lines) {
			if (line.id().equals(id)) {
				return line;
			}
		}
		return null;
	}

	private void drawMap(GuiGraphicsExtractor graphics, Font font, int mouseX, int mouseY) {
		double scale = fitScale * zoom;
		// 常态（没站在铁轨上且没坐矿车）与取景模式：不把线路变灰，全部按各自原色显示。
		boolean neutral = cropMode() || access.neutral();
		// 1. 线路：先画灰色（不可前往），再画亮色（可前往）
		for (RailSchematic.Line line : layout.lines()) {
			if (!neutral && !access.lineReachable(line.id())) {
				drawPolyline(graphics, line, scale, 3, 0xFFB0B5BE);
			}
		}
		for (RailSchematic.Line line : layout.lines()) {
			if (neutral || access.lineReachable(line.id())) {
				int color = lineColors.getOrDefault(line.id(), 0xFF8B97A8);
				drawPolyline(graphics, line, scale, 7, 0xFF313846);
				drawPolyline(graphics, line, scale, 5, color);
			}
		}
		// 1.5 导航路线高亮（在普通线路之上、站点之下）
		if (navMode && navPlan != null) {
			drawNavigationHighlight(graphics, scale);
		}
		// 2. 站点标记（合并屏幕位置接近的同名站；所有线路的站都参与，换乘站显示经过它的所有线路颜色）
		Map<String, Set<String>> stationLines = new HashMap<>();
		Map<String, List<Integer>> stationColors = new HashMap<>();
		for (RailSchematic.Line line : layout.lines()) {
			int color = lineColors.getOrDefault(line.id(), 0xFF8B97A8);
			for (RailSchematic.Station station : line.stations()) {
				String key = lower(station.name());
				stationLines.computeIfAbsent(key, k -> new HashSet<>()).add(line.id());
				List<Integer> list = stationColors.computeIfAbsent(key, k -> new ArrayList<>());
				if (!list.contains(color)) {
					list.add(color);
				}
			}
		}
		List<Visual> found = new ArrayList<>();
		for (RailSchematic.Line line : layout.lines()) {
			boolean lineReachable = neutral || access.lineReachable(line.id());
			int color = lineColors.getOrDefault(line.id(), 0xFF8B97A8);
			for (RailSchematic.Station station : line.stations()) {
				double sx = screenX(station.x(), scale);
				double sy = screenY(station.y(), scale);
				if (sx < mapLeft - 30 || sx > mapRight + 30 || sy < mapTop - 30 || sy > mapBottom + 30) {
					continue;
				}
				int ix = (int) Math.round(sx);
				int iy = (int) Math.round(sy);
				String key = lower(station.name());
				boolean reachable = lineReachable
						&& (neutral || access.stationNameReachable(station.name()));
				boolean transfer = stationLines.getOrDefault(key, Set.of()).size() >= 2;
				Visual existing = null;
				for (Visual visual : found) {
					if (visual.name.equalsIgnoreCase(station.name())
							&& Math.hypot(visual.x - ix, visual.y - iy) <= 14.0) {
						existing = visual;
						break;
					}
				}
				if (existing == null) {
					Visual visual = new Visual(station.name(), ix, iy, reachable, transfer, color);
					visual.addColors(stationColors.getOrDefault(key, List.of()));
					found.add(visual);
				} else {
					existing.reachable |= reachable;
					existing.transfer |= transfer;
					existing.addColors(stationColors.getOrDefault(key, List.of()));
				}
			}
		}
		String currentStation = access.currentStationName();
		for (Visual visual : found) {
			if (!cropMode() && currentStation != null && visual.name.equalsIgnoreCase(currentStation)) {
				visual.current = true;
			}
			if (navPlan != null && visual.name.equalsIgnoreCase(navPlan.to())) {
				visual.navTarget = true;
			}
		}
		// 3. 放置站名标签（所在站/可达/换乘优先，避开线路、站点和其他标签）
		// 之前只避让标签矩形：站名常常压在线上/穿过站标，看起来"字很乱"。
		List<double[]> segments = screenSegments(scale);
		List<Visual> labelOrder = new ArrayList<>(found);
		labelOrder.sort(Comparator.comparing((Visual v) -> !v.current)
				.thenComparing(v -> !v.reachable)
				.thenComparing(v -> !v.transfer)
				.thenComparingInt(v -> v.y));
		List<int[]> placed = new ArrayList<>();
		int[] navPanel = navPanelBounds(font);
		if (navPanel != null) {
			placed.add(new int[] {navPanel[0] - 2, navPanel[1] - 2, navPanel[2] + 2, navPanel[3] + 2});
		}
		int lh = font.lineHeight;
		for (Visual visual : labelOrder) {
			// 所在站不再加“· 所在站”后缀：只把该站站名改成高亮颜色。
			String label = visual.name;
			int textWidth = font.width(label);
			int radius = visual.reachable
					? (visual.transfer ? TRANSFER_RADIUS : STATION_RADIUS)
					: UNREACHABLE_RADIUS;
			int side = radius + 4;
			int vCenter = visual.y - (lh - 1) / 2;
			int above = visual.y - radius - lh - 2;
			int below = visual.y + radius + 3;
			int[][] candidates = {
					{visual.x + side, vCenter},
					{visual.x - side - textWidth, vCenter},
					{visual.x - textWidth / 2, above},
					{visual.x - textWidth / 2, below},
					{visual.x + radius + 2, above},
					{visual.x - radius - 2 - textWidth, above},
					{visual.x + radius + 2, below},
					{visual.x - radius - 2 - textWidth, below},
			};
			for (int[] candidate : candidates) {
				int lx = candidate[0];
				int ly = candidate[1];
				if (lx < mapLeft + 2 || lx + textWidth > mapRight - 2
						|| ly < mapTop + 2 || ly + lh > mapBottom - 2) {
					continue;
				}
				boolean blocked = false;
				for (int[] rect : placed) {
					if (lx < rect[2] && lx + textWidth > rect[0] && ly < rect[3] && ly + lh > rect[1]) {
						blocked = true;
						break;
					}
				}
				if (!blocked) {
					for (double[] segment : segments) {
						if (clipSegment(segment[0], segment[1], segment[2], segment[3],
								lx - 2, ly - 1, lx + textWidth + 1, ly + lh) != null) {
							blocked = true;
							break;
						}
					}
				}
				if (!blocked) {
					for (Visual other : found) {
						if (other == visual) {
							continue;
						}
						int otherRadius = other.reachable
								? (other.transfer ? TRANSFER_RADIUS : STATION_RADIUS)
								: UNREACHABLE_RADIUS;
						int margin = otherRadius + 1;
						if (lx - 1 < other.x + margin && lx + textWidth + 1 > other.x - margin
								&& ly - 1 < other.y + margin && ly + lh > other.y - margin) {
							blocked = true;
							break;
						}
					}
				}
				if (!blocked) {
					visual.labelDrawn = true;
					visual.labelX = lx;
					visual.labelY = ly;
					visual.labelW = textWidth;
					visual.labelH = lh;
					visual.labelText = label;
					placed.add(new int[] {lx - 1, ly - 1, lx + textWidth + 1, ly + lh + 1});
					break;
				}
			}
		}
		// 4. 画站点：藏青粗环 + 底色空心（与墙画/M 键同步）；换乘站是多圆交叠环 + 线路色方块。
		// 站点半径固定为屏幕像素（高/低缩放看到的大小一致）；圆形/方形皮肤由客户端设置切换。
		for (Visual visual : found) {
			if (!visual.reachable) {
				markerFill(graphics, visual.x, visual.y, UNREACHABLE_RADIUS, 0xFF8F979E);
				markerFill(graphics, visual.x, visual.y, UNREACHABLE_RADIUS - 1, MAP_PAPER);
			}
		}
		for (Visual visual : found) {
			if (!visual.reachable) {
				continue;
			}
			int radius = visual.transfer ? TRANSFER_RADIUS : STATION_RADIUS;
			if (visual.transfer && visual.colors.size() >= 2) {
				markerTransfer(graphics, visual.x, visual.y, radius, visual.colors);
			} else {
				// 普通站：藏青粗圆环 + 地图纸底色空心圆，线色由穿过站点的线路体现。
				markerFill(graphics, visual.x, visual.y, radius + 1, STATION_OUTLINE);
				markerFill(graphics, visual.x, visual.y, radius - 1, MAP_PAPER);
			}
			if (visual.navTarget) {
				markerRing(graphics, visual.x, visual.y, radius + 6, radius + 4, 0xFF2E7D32);
			}
			if (visual.current) {
				markerRing(graphics, visual.x, visual.y, radius + 4, radius + 2, 0xFFFFB300);
			}
		}
		// 5. 站名
		for (Visual visual : found) {
			if (!visual.labelDrawn) {
				continue;
			}
			int textColor = visual.current ? 0xFFB45309
					: (visual.reachable ? 0xFF1F2329 : 0xFF9AA0AA);
			graphics.text(font, visual.labelText == null ? visual.name : visual.labelText,
					visual.labelX, visual.labelY, textColor, false);
		}
		drawCropOverlay(graphics);
		// 5.5 导航路线面板
		if (!cropMode()) {
			drawNavPanel(graphics, font);
		}
		visuals = found;
		// 6. 悬停提示（取景模式不显示导航/前往提示）
		Visual hovered = cropMode() ? null : hoveredStation(mouseX, mouseY);
		if (hovered != null) {
			String tip;
			int tipColor;
			if (navMode) {
				tip = Component.translatable("transport.railmap.click_to_nav").getString();
				tipColor = 0xFFFFD54F;
			} else {
				tip = hovered.reachable
						? Component.translatable("transport.railmap.click_to_go").getString()
						: Component.translatable("transport.railmap.unreachable").getString();
				tipColor = hovered.reachable ? 0xFF8BC34A : 0xFF9AA0A6;
			}
			int cardWidth = Math.max(font.width(hovered.name), font.width(tip)) + 8;
			int cardHeight = 22;
			int tx = Math.max(mapLeft + 2, Math.min(mouseX + 12, mapRight - cardWidth - 2));
			int ty = Math.max(mapTop + 2, Math.min(mouseY + 12, mapBottom - cardHeight - 2));
			graphics.fill(tx, ty, tx + cardWidth, ty + cardHeight, 0xF0101014);
			graphics.text(font, hovered.name, tx + 4, ty + 2, 0xFFFFFFFF, false);
			graphics.text(font, tip, tx + 4, ty + 11, tipColor, false);
		}
	}

	private Visual hoveredStation(double mouseX, double mouseY) {
		Visual best = null;
		double bestDistance = Double.MAX_VALUE;
		if (visuals == null) {
			return null;
		}
		for (Visual visual : visuals) {
			double distance = Math.hypot(mouseX - visual.x, mouseY - visual.y);
			boolean hit = distance <= (visual.transfer ? 12.0 : 9.0)
					|| visual.labelDrawn && mouseX >= visual.labelX - 1
							&& mouseX <= visual.labelX + visual.labelW + 1
							&& mouseY >= visual.labelY - 1
							&& mouseY <= visual.labelY + visual.labelH + 1;
			if (hit && distance < bestDistance) {
				bestDistance = distance;
				best = visual;
			}
		}
		return best;
	}

	private double screenX(double x, double scale) {
		return (mapLeft + mapRight) / 2.0 + (x - layoutCenterX) * scale + panX;
	}

	private double screenY(double y, double scale) {
		return (mapTop + mapBottom) / 2.0 + (y - layoutCenterY) * scale + panY;
	}

	/** 当前缩放下的全部线路折线段（屏幕坐标），给站名标签做避让检测用。 */
	private List<double[]> screenSegments(double scale) {
		List<double[]> segments = new ArrayList<>();
		for (RailSchematic.Line line : layout.lines()) {
			List<RailSchematic.Point> points = line.points();
			for (int i = 0; i + 1 < points.size(); i++) {
				double x1 = screenX(points.get(i).x(), scale);
				double y1 = screenY(points.get(i).y(), scale);
				double x2 = screenX(points.get(i + 1).x(), scale);
				double y2 = screenY(points.get(i + 1).y(), scale);
				if (Math.max(x1, x2) < mapLeft - 8 || Math.min(x1, x2) > mapRight + 8
						|| Math.max(y1, y2) < mapTop - 8 || Math.min(y1, y2) > mapBottom + 8) {
					continue; // 屏幕外，不可能挡住标签
				}
				segments.add(new double[] {x1, y1, x2, y2});
			}
		}
		return segments;
	}

	private void drawPolyline(GuiGraphicsExtractor graphics, RailSchematic.Line line, double scale,
			int width, int color) {
		List<RailSchematic.Point> points = line.points();
		for (int i = 0; i + 1 < points.size(); i++) {
			double x1 = screenX(points.get(i).x(), scale);
			double y1 = screenY(points.get(i).y(), scale);
			double x2 = screenX(points.get(i + 1).x(), scale);
			double y2 = screenY(points.get(i + 1).y(), scale);
			strokeSegment(graphics, x1, y1, x2, y2, width, color);
		}
	}

	private void strokeSegment(GuiGraphicsExtractor graphics, double x1, double y1, double x2,
			double y2, int width, int color) {
		double[] clipped = clipSegment(x1, y1, x2, y2, mapLeft - width, mapTop - width,
				mapRight + width, mapBottom + width);
		if (clipped == null) {
			return;
		}
		x1 = clipped[0];
		y1 = clipped[1];
		x2 = clipped[2];
		y2 = clipped[3];
		if (Math.abs(y2 - y1) < 0.75) {
			int top = (int) Math.round((y1 + y2) / 2.0 - width / 2.0);
			int left = (int) Math.floor(Math.min(x1, x2) - width / 2.0);
			int right = (int) Math.ceil(Math.max(x1, x2) + width / 2.0);
			graphics.fill(left, top, right, top + width, color);
			return;
		}
		if (Math.abs(x2 - x1) < 0.75) {
			int left = (int) Math.round((x1 + x2) / 2.0 - width / 2.0);
			int top = (int) Math.floor(Math.min(y1, y2) - width / 2.0);
			int bottom = (int) Math.ceil(Math.max(y1, y2) + width / 2.0);
			graphics.fill(left, top, left + width, bottom, color);
			return;
		}
		int steps = (int) Math.ceil(Math.max(Math.abs(x2 - x1), Math.abs(y2 - y1)));
		int half = width / 2;
		for (int i = 0; i <= steps; i++) {
			double t = steps == 0 ? 0.0 : (double) i / steps;
			int px = (int) Math.round(x1 + (x2 - x1) * t);
			int py = (int) Math.round(y1 + (y2 - y1) * t);
			graphics.fill(px - half, py - half, px - half + width, py - half + width, color);
		}
	}

	/** Liang–Barsky 线段裁剪；完全在矩形外返回 null。 */
	private static double[] clipSegment(double x1, double y1, double x2, double y2,
			double minX, double minY, double maxX, double maxY) {
		double dx = x2 - x1;
		double dy = y2 - y1;
		double[] t = {0.0, 1.0};
		if (!clipTest(-dx, x1 - minX, t) || !clipTest(dx, maxX - x1, t)
				|| !clipTest(-dy, y1 - minY, t) || !clipTest(dy, maxY - y1, t)) {
			return null;
		}
		return new double[] {x1 + t[0] * dx, y1 + t[0] * dy, x1 + t[1] * dx, y1 + t[1] * dy};
	}

	private static boolean clipTest(double p, double q, double[] t) {
		if (Math.abs(p) < 1.0e-9) {
			return q >= 0.0;
		}
		double r = q / p;
		if (p < 0.0) {
			if (r > t[1]) {
				return false;
			}
			if (r > t[0]) {
				t[0] = r;
			}
		} else {
			if (r < t[0]) {
				return false;
			}
			if (r < t[1]) {
				t[1] = r;
			}
		}
		return true;
	}

	private static void disc(GuiGraphicsExtractor graphics, int cx, int cy, int radius, int color) {
		for (int dy = -radius; dy <= radius; dy++) {
			int half = (int) Math.floor(Math.sqrt(radius * radius - dy * dy));
			graphics.fill(cx - half, cy + dy, cx + half + 1, cy + dy + 1, color);
		}
	}

	/** 站点皮肤：圆形或正方形实心块。 */
	private static void markerFill(GuiGraphicsExtractor graphics, int cx, int cy, int radius, int color) {
		if (ClientConfig.get().squareStations) {
			graphics.fill(cx - radius, cy - radius, cx + radius + 1, cy + radius + 1, color);
		} else {
			disc(graphics, cx, cy, radius, color);
		}
	}

	/**
	 * 换乘站图标（与墙画、M 键低缩放同步）：两枚交叠的藏青粗环形成花生形轮廓，内部用底色填充，
	 * 中间横向排列各线路颜色的小方块。线路多时方块排会自然变长，圆环也随之内缩适配。
	 */
	private static void markerTransfer(GuiGraphicsExtractor graphics, int cx, int cy, int radius,
			List<Integer> colors) {
		int n = colors.size();
		int chip = Math.max(3, radius - 2);
		int gap = 1;
		int innerWidth = n * chip + (n - 1) * gap;
		int innerRadius = Math.max(chip + 1, (innerWidth + 5) / 4);
		int ringThickness = Math.max(2, Math.round(radius * 0.4f));
		int outerRadius = innerRadius + ringThickness;
		int offset = Math.max(chip + 1, (innerWidth + 3) / 2 - innerRadius);
		markerFill(graphics, cx - offset, cy, outerRadius, STATION_OUTLINE);
		markerFill(graphics, cx + offset, cy, outerRadius, STATION_OUTLINE);
		markerFill(graphics, cx - offset, cy, innerRadius, MAP_PAPER);
		markerFill(graphics, cx + offset, cy, innerRadius, MAP_PAPER);
		int startX = cx - innerWidth / 2;
		int top = cy - chip / 2;
		for (int i = 0; i < n; i++) {
			int left = startX + i * (chip + gap);
			graphics.fill(left, top, left + chip, top + chip, colors.get(i));
		}
	}

	/** 站点皮肤：多色换乘站（圆形扇区 / 正方形扇区）。保留给旧调用。 */
	private static void markerSectors(GuiGraphicsExtractor graphics, int cx, int cy, int radius,
			List<Integer> colors) {
		if (!ClientConfig.get().squareStations) {
			discSectors(graphics, cx, cy, radius, colors);
			return;
		}
		int count = colors.size();
		if (count == 0) {
			return;
		}
		if (count == 1) {
			markerFill(graphics, cx, cy, radius, colors.get(0));
			return;
		}
		for (int dy = -radius; dy <= radius; dy++) {
			for (int dx = -radius; dx <= radius; dx++) {
				double angle = (Math.atan2(dy, dx) + Math.PI) / (2.0 * Math.PI);
				int index = Math.min(count - 1, Math.max(0, (int) (angle * count)));
				graphics.fill(cx + dx, cy + dy, cx + dx + 1, cy + dy + 1, colors.get(index));
			}
		}
	}

	/** 站点皮肤：外圈环（圆形环 / 正方形环）。 */
	private static void markerRing(GuiGraphicsExtractor graphics, int cx, int cy, int outer, int inner,
			int color) {
		if (!ClientConfig.get().squareStations) {
			ring(graphics, cx, cy, outer, inner, color);
			return;
		}
		for (int dy = -outer; dy <= outer; dy++) {
			for (int dx = -outer; dx <= outer; dx++) {
				int distance = Math.max(Math.abs(dx), Math.abs(dy));
				if (distance >= inner && distance <= outer) {
					graphics.fill(cx + dx, cy + dy, cx + dx + 1, cy + dy + 1, color);
				}
			}
		}
	}

	/** 按角度把圆盘切成若干个扇区，每个扇区一种线路颜色（换乘站多色站标）。 */
	private static void discSectors(GuiGraphicsExtractor graphics, int cx, int cy, int radius,
			List<Integer> colors) {
		int count = colors.size();
		if (count == 0) {
			return;
		}
		if (count == 1) {
			disc(graphics, cx, cy, radius, colors.get(0));
			return;
		}
		for (int dy = -radius; dy <= radius; dy++) {
			for (int dx = -radius; dx <= radius; dx++) {
				if (dx * dx + dy * dy > radius * radius) {
					continue;
				}
				double angle = (Math.atan2(dy, dx) + Math.PI) / (2.0 * Math.PI);
				int index = Math.min(count - 1, Math.max(0, (int) (angle * count)));
				graphics.fill(cx + dx, cy + dy, cx + dx + 1, cy + dy + 1, colors.get(index));
			}
		}
	}

	/** 空心圆环（内半径 inner 到外半径 outer）。 */
	private static void ring(GuiGraphicsExtractor graphics, int cx, int cy, int outer, int inner,
			int color) {
		int innerSq = inner * inner;
		int outerSq = outer * outer;
		for (int dy = -outer; dy <= outer; dy++) {
			for (int dx = -outer; dx <= outer; dx++) {
				int distance = dx * dx + dy * dy;
				if (distance >= innerSq && distance <= outerSq) {
					graphics.fill(cx + dx, cy + dy, cx + dx + 1, cy + dy + 1, color);
				}
			}
		}
	}

	private RailSchematic.Line findLayoutLine(String lineId) {
		if (lineId == null || layout == null) {
			return null;
		}
		for (RailSchematic.Line line : layout.lines()) {
			if (line.id().equals(lineId)) {
				return line;
			}
		}
		return null;
	}

	private static double[] polylinePrefix(List<RailSchematic.Point> points) {
		double[] prefix = new double[points.size()];
		for (int i = 1; i < points.size(); i++) {
			RailSchematic.Point a = points.get(i - 1);
			RailSchematic.Point b = points.get(i);
			prefix[i] = prefix[i - 1] + Math.hypot(b.x() - a.x(), b.y() - a.y());
		}
		return prefix;
	}

	/** 点 (x,y) 投影到折线上时，从起点算起的弧长位置；空折线返回 -1。 */
	private static double nearestParam(List<RailSchematic.Point> points, double[] prefix,
			double x, double y) {
		if (points.isEmpty()) {
			return -1.0;
		}
		if (points.size() == 1) {
			return 0.0;
		}
		double bestDistance = Double.MAX_VALUE;
		double bestParam = 0.0;
		for (int i = 0; i + 1 < points.size(); i++) {
			RailSchematic.Point a = points.get(i);
			RailSchematic.Point b = points.get(i + 1);
			double sx = b.x() - a.x();
			double sy = b.y() - a.y();
			double lengthSq = sx * sx + sy * sy;
			double t = lengthSq < 1.0e-9 ? 0.0
					: Math.max(0.0, Math.min(1.0, ((x - a.x()) * sx + (y - a.y()) * sy) / lengthSq));
			double qx = a.x() + sx * t;
			double qy = a.y() + sy * t;
			double dx = x - qx;
			double dy = y - qy;
			double distance = dx * dx + dy * dy;
			if (distance < bestDistance) {
				bestDistance = distance;
				bestParam = prefix[i] + Math.sqrt(lengthSq) * t;
			}
		}
		return bestParam;
	}

	private static double stationParam(RailSchematic.Line line, double[] prefix, String name) {
		if (name == null) {
			return -1.0;
		}
		for (RailSchematic.Station station : line.stations()) {
			if (station.name().equalsIgnoreCase(name)) {
				return nearestParam(line.points(), prefix, station.x(), station.y());
			}
		}
		return -1.0;
	}

	private static boolean layoutLoop(RailSchematic.Line line) {
		var points = line.points();
		if (points.size() < 8) {
			return false;
		}
		var first = points.get(0);
		var last = points.get(points.size() - 1);
		return Math.hypot(first.x() - last.x(), first.y() - last.y()) <= 3.0;
	}

	/** 画折线上 [start, end] 弧长范围内的一段（按折线顺序）。 */
	private void drawRange(GuiGraphicsExtractor graphics, RailSchematic.Line line, double scale,
			double start, double end, int width, int color) {
		if (end <= start) {
			return;
		}
		List<RailSchematic.Point> points = line.points();
		double cumulative = 0.0;
		for (int i = 0; i + 1 < points.size(); i++) {
			RailSchematic.Point a = points.get(i);
			RailSchematic.Point b = points.get(i + 1);
			double length = Math.hypot(b.x() - a.x(), b.y() - a.y());
			if (length <= 1.0e-9) {
				continue;
			}
			double segmentStart = cumulative;
			double segmentEnd = cumulative + length;
			double lo = Math.max(start, segmentStart);
			double hi = Math.min(end, segmentEnd);
			if (hi > lo) {
				double t0 = (lo - segmentStart) / length;
				double t1 = (hi - segmentStart) / length;
				double x0 = a.x() + (b.x() - a.x()) * t0;
				double y0 = a.y() + (b.y() - a.y()) * t0;
				double x1 = a.x() + (b.x() - a.x()) * t1;
				double y1 = a.y() + (b.y() - a.y()) * t1;
				strokeSegment(graphics, screenX(x0, scale), screenY(y0, scale),
						screenX(x1, scale), screenY(y1, scale), width, color);
			}
			cumulative = segmentEnd;
		}
	}

	/** 把导航路线涉及的线路区段用金色边框高亮（外深、中金、内原色）。 */
	private void drawNavigationHighlight(GuiGraphicsExtractor graphics, double scale) {
		if (navPlan == null) {
			return;
		}
		for (RailNavPlanner.Leg leg : navPlan.legs()) {
			RailSchematic.Line line = findLayoutLine(leg.lineId());
			if (line == null || line.points().size() < 2) {
				continue;
			}
			double[] prefix = polylinePrefix(line.points());
			double total = prefix[prefix.length - 1];
			double from = stationParam(line, prefix, leg.from());
			double to = stationParam(line, prefix, leg.to());
			if (from < 0.0 || to < 0.0) {
				continue;
			}
			List<double[]> ranges = new ArrayList<>();
			if (!layoutLoop(line)) {
				ranges.add(new double[] {Math.min(from, to), Math.max(from, to)});
			} else if (!line.reversed()) {
				if (to >= from) {
					ranges.add(new double[] {from, to});
				} else {
					ranges.add(new double[] {from, total});
					if (to > 0.0) {
						ranges.add(new double[] {0.0, to});
					}
				}
			} else {
				if (to <= from) {
					ranges.add(new double[] {to, from});
				} else {
					if (from > 0.0) {
						ranges.add(new double[] {0.0, from});
					}
					ranges.add(new double[] {to, total});
				}
			}
			int color = lineColors.getOrDefault(leg.lineId(), 0xFF8B97A8);
			for (double[] range : ranges) {
				drawRange(graphics, line, scale, range[0], range[1], 13, 0xFF1F2329);
				drawRange(graphics, line, scale, range[0], range[1], 9, 0xFFFFD54F);
				drawRange(graphics, line, scale, range[0], range[1], 5, color);
			}
		}
	}

	private static String fitText(Font font, String text, int maxWidth) {
		if (text == null || font.width(text) <= maxWidth) {
			return text;
		}
		StringBuilder builder = new StringBuilder();
		for (int i = 0; i < text.length(); ) {
			int codePoint = text.codePointAt(i);
			String part = new String(Character.toChars(codePoint));
			if (font.width(builder.toString() + part) > Math.max(1, maxWidth - font.width("…"))) {
				break;
			}
			builder.append(part);
			i += Character.charCount(codePoint);
		}
		return builder + "…";
	}

	private String navTitleText() {
		if (navPlan == null) {
			return "";
		}
		return Component.translatable("transport.railmap.nav_title", navPlan.from(), navPlan.to(),
				String.valueOf(navPlan.stations())).getString();
	}

	private static String legText(RailNavPlanner.Leg leg) {
		return Component.translatable("transport.railmap.nav_leg", leg.lineName(), leg.from(),
				leg.to(), String.valueOf(leg.stations())).getString();
	}

	/** 导航路线面板的矩形（在地图左上角）；没有路线返回 null。 */
	private int[] navPanelBounds(Font font) {
		if (navMode && navPlan != null) {
			String title = navTitleText();
			int maxWidth = font.width(title);
			for (RailNavPlanner.Leg leg : navPlan.legs()) {
				maxWidth = Math.max(maxWidth, 14 + font.width(legText(leg)));
			}
			int panelWidth = Math.max(60, Math.min(maxWidth + 12, mapRight - mapLeft - 16));
			int panelHeight = 8 + font.lineHeight
					+ Math.max(1, navPlan.legs().size()) * (font.lineHeight + 2);
			return new int[] {mapLeft + 6, mapTop + 6, mapLeft + 6 + panelWidth,
					mapTop + 6 + panelHeight};
		}
		return null;
	}

	private void drawNavPanel(GuiGraphicsExtractor graphics, Font font) {
		int[] bounds = navPanelBounds(font);
		if (bounds == null) {
			return;
		}
		int x = bounds[0];
		int y = bounds[1];
		int width = bounds[2] - bounds[0];
		int height = bounds[3] - bounds[1];
		graphics.fill(x - 1, y - 1, x + width + 1, y + height + 1, 0xFF1F2329);
		graphics.fill(x, y, x + width, y + height, 0xE6101014);
		int textWidth = width - 8;
		int lineY = y + 4;
		graphics.text(font, fitText(font, navTitleText(), textWidth), x + 4, lineY, 0xFFFFD54F, false);
		lineY += font.lineHeight + 2;
		for (RailNavPlanner.Leg leg : navPlan.legs()) {
			int color = lineColors.getOrDefault(leg.lineId(), 0xFF8B97A8);
			graphics.fill(x + 4, lineY + 1, x + 10, lineY + 7, color);
			graphics.text(font, fitText(font, legText(leg), textWidth - 12), x + 14, lineY,
					0xFFFFFFFF, false);
			lineY += font.lineHeight + 2;
		}
	}

	/** 取景模式：压暗框外并画出取景框边框。 */
	private void drawCropOverlay(GuiGraphicsExtractor graphics) {
		if (!cropMode()) {
			return;
		}
		graphics.fill(mapLeft, mapTop, mapRight, cropTop, 0x66000000);
		graphics.fill(mapLeft, cropBottom, mapRight, mapBottom, 0x66000000);
		graphics.fill(mapLeft, cropTop, cropLeft, cropBottom, 0x66000000);
		graphics.fill(cropRight, cropTop, mapRight, cropBottom, 0x66000000);
		graphics.fill(cropLeft - 2, cropTop - 2, cropRight + 2, cropTop, 0xFF1F2329);
		graphics.fill(cropLeft - 2, cropBottom, cropRight + 2, cropBottom + 2, 0xFF1F2329);
		graphics.fill(cropLeft - 2, cropTop - 2, cropLeft, cropBottom + 2, 0xFF1F2329);
		graphics.fill(cropRight, cropTop - 2, cropRight + 2, cropBottom + 2, 0xFF1F2329);
		graphics.fill(cropLeft - 1, cropTop - 1, cropRight + 1, cropTop, 0xFFFFFFFF);
		graphics.fill(cropLeft - 1, cropBottom, cropRight + 1, cropBottom + 1, 0xFFFFFFFF);
		graphics.fill(cropLeft - 1, cropTop - 1, cropLeft, cropBottom + 1, 0xFFFFFFFF);
		graphics.fill(cropRight, cropTop - 1, cropRight + 1, cropBottom + 1, 0xFFFFFFFF);
	}

	/** 取景确认：把选框对应的示意图区域渲染成地图画格子，上传给服务端生成地图。 */
	private void generateMapArt() {
		if (!cropMode() || layout == null || layout.isEmpty()) {
			return;
		}
		double scale = fitScale * zoom;
		if (!(scale > 0.0) || !Double.isFinite(scale)) {
			return;
		}
		double cx = (mapLeft + mapRight) / 2.0;
		double cy = (mapTop + mapBottom) / 2.0;
		double minX = layoutCenterX + (cropLeft - cx - panX) / scale;
		double maxX = layoutCenterX + (cropRight - cx - panX) / scale;
		double minY = layoutCenterY + (cropTop - cy - panY) / scale;
		double maxY = layoutCenterY + (cropBottom - cy - panY) / scale;
		Map<String, String> lineNames = new HashMap<>();
		for (RailLinesPayload.Entry line : lines) {
			lineNames.put(line.id(), line.displayName());
		}
		List<RailMapArt.Tile> tiles = RailMapArt.paintTiles(layout, lineColors, lineNames,
				wall.columns(), wall.rows(), minX, minY, maxX, maxY);
		if (tiles.isEmpty()) {
			return;
		}
		var player = Minecraft.getInstance().player;
		if (player == null) {
			return;
		}
		if (!ClientPlayNetworking.canSend(WallMapTilePayload.TYPE)) {
			player.sendSystemMessage(Component.translatable("transport.railmap.map_upload_failed"));
			return;
		}
		int job = (int) (System.nanoTime() & 0x7FFFFFFF);
		for (RailMapArt.Tile tile : tiles) {
			ClientPlayNetworking.send(new WallMapTilePayload(job, wall.columns(), wall.rows(),
					tile.column(), tile.row(), tile.colors()));
		}
		player.sendSystemMessage(Component.translatable("transport.railmap.map_uploaded"));
		Minecraft.getInstance().setScreen(parent);
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (event.key() == org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE
				|| event.key() == org.lwjgl.glfw.GLFW.GLFW_KEY_V) {
			close();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (super.mouseClicked(event, doubleClick)) {
			return true;
		}
		if (event.button() == 0 && insideMap(event.x(), event.y())) {
			pressedInMap = true;
			dragged = false;
			pressX = event.x();
			pressY = event.y();
			return true;
		}
		return false;
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
		if (pressedInMap && event.button() == 0) {
			if (Math.hypot(event.x() - pressX, event.y() - pressY) > 3.0) {
				dragged = true;
			}
			if (dragged) {
				panX += dragX;
				panY += dragY;
				clampPan();
			}
			return true;
		}
		return super.mouseDragged(event, dragX, dragY);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		if (pressedInMap && event.button() == 0) {
			pressedInMap = false;
			if (!dragged && !cropMode()) {
				if (navMode) {
					clickNav(event.x(), event.y());
				} else {
					clickStation(event.x(), event.y());
				}
			}
			return true;
		}
		return super.mouseReleased(event);
	}

	/** 在导航模式下点击任意站点：规划“所在站 → 目标站”的路线；不限制可达性。 */
	private void clickNav(double x, double y) {
		Visual target = stationAt(x, y, true);
		if (target == null) {
			return;
		}
		String start = access.currentStationName();
		if (start == null) {
			navPlan = null;
			navNoticeKey = "transport.railmap.nav_no_start";
			return;
		}
		if (start.equalsIgnoreCase(target.name)) {
			navPlan = null;
			navNoticeKey = "transport.railmap.nav_same";
			return;
		}
		RailNavPlanner.Plan plan = RailNavPlanner.plan(lines, start, target.name);
		if (plan == null) {
			navPlan = null;
			navNoticeKey = "transport.railmap.nav_no_route";
			return;
		}
		navPlan = plan;
		navNoticeKey = null;
	}

	/**
	 * 查找鼠标命中的站点（标签优先，其次站点标记）。
	 *
	 * @param includeUnreachable 为 true 时包含不可前往/变暗的站点（导航目标选择用）
	 */
	private Visual stationAt(double x, double y, boolean includeUnreachable) {
		Visual best = null;
		double bestScore = Double.MAX_VALUE;
		for (Visual visual : visuals) {
			if (!includeUnreachable && !visual.reachable) {
				continue;
			}
			double distance = Math.hypot(x - visual.x, y - visual.y);
			boolean hitMarker = distance <= (visual.transfer ? 13.0 : 10.0);
			boolean hitLabel = visual.labelDrawn && x >= visual.labelX - 2
					&& x <= visual.labelX + visual.labelW + 2 && y >= visual.labelY - 2
					&& y <= visual.labelY + visual.labelH + 2;
			if (!hitMarker && !hitLabel) {
				continue;
			}
			double score = hitLabel ? 0.0 : distance;
			if (score < bestScore) {
				bestScore = score;
				best = visual;
			}
		}
		return best;
	}

	private void clickStation(double x, double y) {
		Visual best = null;
		double bestScore = Double.MAX_VALUE;
		for (Visual visual : visuals) {
			if (!visual.reachable) {
				continue;
			}
			double distance = Math.hypot(x - visual.x, y - visual.y);
			boolean hitMarker = distance <= (visual.transfer ? 13.0 : 10.0);
			boolean hitLabel = visual.labelDrawn && x >= visual.labelX - 2
					&& x <= visual.labelX + visual.labelW + 2 && y >= visual.labelY - 2
					&& y <= visual.labelY + visual.labelH + 2;
			if (!hitMarker && !hitLabel) {
				continue;
			}
			double score = hitLabel ? 0.0 : distance;
			if (score < bestScore) {
				bestScore = score;
				best = visual;
			}
		}
		if (best != null) {
			sendCommand("Transport method rail go " + best.name);
			close();
		}
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		if (insideMap(mouseX, mouseY) && scrollY != 0.0) {
			double newZoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM,
					zoom * Math.pow(1.15, scrollY)));
			if (newZoom != zoom) {
				double centerX = (mapLeft + mapRight) / 2.0;
				double centerY = (mapTop + mapBottom) / 2.0;
				double ratio = newZoom / zoom;
				panX = mouseX - centerX - (mouseX - centerX - panX) * ratio;
				panY = mouseY - centerY - (mouseY - centerY - panY) * ratio;
				zoom = newZoom;
				clampPan();
			}
			return true;
		}
		return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
	}

	private void clampPan() {
		if (layout == null || layout.isEmpty()) {
			panX = 0.0;
			panY = 0.0;
			return;
		}
		double scale = fitScale * zoom;
		double panelW = mapRight - mapLeft;
		double panelH = mapBottom - mapTop;
		double spanW = (layout.maxX() - layout.minX()) * scale;
		double spanH = (layout.maxY() - layout.minY()) * scale;
		double limitX = spanW / 2.0 + panelW / 2.0;
		double limitY = spanH / 2.0 + panelH / 2.0;
		panX = Math.max(-limitX, Math.min(limitX, panX));
		panY = Math.max(-limitY, Math.min(limitY, panY));
	}

	private boolean insideMap(double x, double y) {
		return x >= mapLeft && x <= mapRight && y >= mapTop && y <= mapBottom;
	}

	private void close() {
		Minecraft.getInstance().setScreen(parent);
	}

	private static void sendCommand(String command) {
		var player = Minecraft.getInstance().player;
		if (player != null) {
			player.connection.sendCommand(command);
		}
	}

	@Override
	public void onClose() {
		Minecraft.getInstance().setScreen(parent);
	}
}
