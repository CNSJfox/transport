package dev.transport.client;

import dev.transport.TransportMod;
import dev.transport.net.RoutesPayload;
import dev.transport.net.SketchesPayload;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Draws recorded routes and hand-drawn lines on Xaero's world map, plus the pen's live preview.
 *
 * <p>Routes have two presentations, because they answer different questions:
 * <ul>
 *     <li><b>schematic</b> - straight lines between stations, like a metro map. This is what the map is
 *     for: see at a glance which harbour connects to which, without the wiggles of the real channel.</li>
 *     <li><b>actual</b> - the recorded path, for checking that the channel and the recording agree.</li>
 * </ul>
 *
 * <p>Hand-drawn lines are always drawn as drawn - they <em>are</em> the picture, so there is no
 * schematic variant of them.
 *
 * <p>Performance: the route projection is cached against the camera transform. Xaero redraws every
 * frame, and re-projecting plus re-filling every segment each frame is what made a zoomed-in map
 * stutter. When the camera, zoom and route set are unchanged, the previous projection is reused.
 * Sketches are drawn directly - a drawing has a handful of vertices, so caching it would only add
 * invalidation bugs.
 */
public final class MapOverlay {
	/** Screens we already attached to; Xaero re-initialises the same screen when the window resizes. */
	private static final Set<Screen> HOOKED = Collections.newSetFromMap(new WeakHashMap<>());

	private static double lastCameraX = Double.NaN;
	private static double lastCameraZ = Double.NaN;
	private static double lastZoom = Double.NaN;
	private static int lastRoutesHash;
	private static boolean lastSchematic;
	private static double[][] cachedSegments = new double[0][];
	/** Waypoint under the cursor this frame, used by the R-key rename shortcut. */
	private static String hoveredWaypoint;
	/** 本帧悬停的铁路线 id（三期快捷键用）；null 表示光标不在任何铁路上。 */
	private static String hoveredRailLine;
	/** 箭头世界间距（格）：规格要求每 32 格一个方向箭头。 */
	private static final double RAIL_ARROW_SPACING = 32.0;
	/** 低于这个缩放时，双向绑定的两条线只画一条（"缩小了看合并成一条线"）。 */
	/** 旧写死值保留给注释参考；实际阈值见 {@link ClientConfig#railMergeZoom}。 */
	/**
	 * 低于这个缩放不画线路名/站名：文字固定 9px 高，地图太小时字会比线还粗（"字的大小和线路不符"）。
	 * 1 px/格 时 32 格的线段约 32px，和 30px 左右的站名比较接近，这时才画名字。
	 */
	private static final double RAIL_LABEL_MIN_ZOOM = 1.0;
	/** 低于该缩放时普通站合并为地图画式图标；达到后拆成每条线各自站点（换乘站始终为交叠圆环图标）。 */
	private static final double RAIL_MERGED_STATION_ZOOM = 1.5;
	/** 缩小到箭头会重叠时，两个箭头之间至少留这么多屏幕像素。 */
	private static final double RAIL_ARROW_MIN_SCREEN_GAP = 20.0;
	/** Drawn line under the cursor this frame, for the R rename shortcut. */
	private static String hoveredSketch;
	/** 本帧画出的站点名字点击区域：点名字 = 把该站设成本次驾驶的目的站。 */
	private record StationHit(int x1, int y1, int x2, int y2, java.util.List<String> lineIds,
			String station, boolean reachable) {
		boolean contains(double x, double y) {
			return x >= x1 && x <= x2 && y >= y1 && y <= y2;
		}
	}

	/** 站点标签命中区域，每帧重建（和地图一起重绘，不会过期）。 */
	private static final java.util.List<StationHit> stationHits = new java.util.ArrayList<>();
	/** 站点名标签的可拖动区域（每帧重建）。 */
	private record LabelDragHit(String key, int x1, int y1, int x2, int y2) {
	}
	private static final java.util.List<LabelDragHit> labelDragHits = new java.util.ArrayList<>();
	private static String draggingStationKey;
	private static int[] draggingStationOffset;
	private static double draggingStationFracX;
	private static double draggingStationFracY;
	/** 每帧已画过的站点（同维度 + 同名且相距 8 格内只画一个名字，换乘站不重复）。 */
	private static final java.util.Set<String> drawnStations = new java.util.HashSet<>();
	/** 每帧已画过的复线别名（两条线共用一个名字，只画一次）。 */
	private static final java.util.Set<String> drawnLineLabels = new java.util.HashSet<>();
	/** 每帧已占用的标签矩形，用来避让文字遮挡。 */
	private static final java.util.List<int[]> labelRects = new java.util.ArrayList<>();
	/** 不可前往的线路在地图上统一变暗（与 V 键线路图的暗色一致）。 */
	private static final int DIM_LINE_COLOR = 0xCCB0B5BE;
	/** 站点图标的藏青描边与地图纸底色（与墙画、V 键统一）。 */
	private static final int STATION_RING = 0xFF061D42;
	private static final int STATION_PAPER = 0xFFF2EFE3;
	/** 每帧的可前往判定缓存：版本 / 维度 / 玩家与矿车所在方块不变时直接复用。 */
	private static RailAccess cachedAccess = RailAccess.empty();
	private static long cachedAccessVersion = -1L;
	private static String cachedAccessDimension = "";
	private static long cachedAccessKey = Long.MIN_VALUE;

	private static RailAccess accessFor(net.minecraft.world.entity.player.Player player) {
		if (player == null) {
			return RailAccess.empty();
		}
		long version = RailLineMarkers.version();
		String dimension = player.level().dimension().identifier().toString();
		var vehicle = player.getVehicle();
		boolean inCart = vehicle instanceof net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
		// 铁轨方块状态也计入缓存键：原地放/拆铁轨时“是否站在铁轨上”会变化，但位置键不变。
		var level = player.level();
		var feet = player.blockPosition();
		long railKey = level.getBlockState(feet).getBlock().hashCode() * 31L
				+ level.getBlockState(feet.below()).getBlock().hashCode();
		long key = blockKey(player.getX(), player.getZ()) * 1_000_003L
				^ ((long) Math.floor(player.getY()) << 17)
				^ (railKey & 0xFFFFFFFFL)
				^ (inCart ? blockKey(vehicle.getX(), vehicle.getZ()) * 31L : 0L)
				^ (inCart ? 0x9E3779B97F4A7C15L : 0L);
		if (cachedAccessKey == key && cachedAccessVersion == version
				&& cachedAccessDimension.equals(dimension)) {
			return cachedAccess;
		}
		cachedAccess = RailAccess.compute(player, RailLineMarkers.lines());
		cachedAccessKey = key;
		cachedAccessVersion = version;
		cachedAccessDimension = dimension;
		return cachedAccess;
	}

	private static long blockKey(double x, double z) {
		return ((long) Math.floor(x) << 32) ^ ((long) Math.floor(z) & 0xFFFFFFFFL);
	}


	/**
	 * 点击站点名字：发一条 {@code drawing railline station goto}，让车只在那一站停。
	 *
	 * <p>用指令而不是新开一个 payload：站点导航本来就是"设置本次驾驶目的站"，
	 * 走和聊天里手打完全相同的路径，权限与校验只有一处实现。
	 *
	 * @return true 表示这次点击落在某个站点标签上（调用方应吃掉这个点击）
	 */
	static boolean clickStationLabel(Screen screen, double mouseX, double mouseY) {
		for (StationHit hit : stationHits) {
			if (!hit.contains(mouseX, mouseY)) {
				continue;
			}
			if (!hit.reachable()) {
				// 不可前往的站点：点名字不发指令（与 V 键线路图一致）。
				return true;
			}
			var player = net.minecraft.client.Minecraft.getInstance().player;
			if (player != null) {
				// 与 V 键线路图同一路径：走 /Transport method rail go <站名>，
				// 由服务端再按“最近线路 + 前方/伙伴线/终点折返/环线”校验。非 GM 玩家也能用。
				player.connection.sendCommand("Transport method rail go " + hit.station());
				dev.transport.TransportMod.LOGGER.info("[transport-client] station label clicked: {} / {}",
						nearestLineFor(hit), hit.station());
			}
			return true;
		}
		return false;
	}

	/** Vertical slot for hover cards, so several hovered lines stack instead of overlapping. */
	private static int cardSlot;

	private MapOverlay() {
	}

	public static void register() {
		ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
			if (!isXaeroMap(screen) || !HOOKED.add(screen)) {
				return;
			}
			TransportMod.LOGGER.info("[transport] overlay listeners attached to {}",
					screen.getClass().getName());
			ScreenEvents.afterExtract(screen).register((s, graphics, mouseX, mouseY, tickDelta) ->
					render(s, graphics, mouseX, mouseY));
		});
	}

	/** True for Xaero's full-screen world map (not its waypoint dialogs or menus). */
	static boolean isXaeroMap(Screen screen) {
		String name = screen.getClass().getName();
		return name.startsWith("xaero") && name.endsWith("GuiMap");
	}

	private static void render(Screen screen, GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
		ClientConfig config = ClientConfig.get();
		dotBudget = 3000;
		// 一张 4K 高的屏也就 2160 行；8000 行足够几个面同时填满屏幕，超了就下一帧再补。
		polygonRowBudget = 8000;
		// One master switch for the whole overlay ("航路图"). Everything else lives under it.
		if (!config.routeMap) {
			return;
		}
		MapProjection.View view = MapProjection.view(screen, config.mapOverlayScale);
		if (view == null) {
			return;
		}
		// Xaero 的 F1（GuiMap.hiddenUI）表示"隐藏全部界面"：地图内容照画，
		// 但悬停高亮/信息卡/画线提示等鼠标相关界面要跟着一起藏起来。
		// 把鼠标坐标挪到屏幕外，所有悬停判定自然落空，避免逐函数加 hidden 参数。
		boolean uiHidden = MapButton.hidden();
		int hoverX = uiHidden ? -10000 : mouseX;
		int hoverY = uiHidden ? -10000 : mouseY;
		// Recorded routes always show; each drawn-line category has its own toggle.
		drawRoutes(graphics, view, config, screen.width, screen.height, false, hoverX, hoverY);
		drawSketches(graphics, view, config, screen.width, screen.height, null);
		drawSigns(graphics, view, screen.width, screen.height, hoverX, hoverY);
		drawRouteHover(graphics, view, hoverX, hoverY, screen.width, screen.height);
		drawSketchHover(graphics, view, hoverX, hoverY, screen.width, screen.height);
		drawLines(graphics, view, hoverX, hoverY, screen.width, screen.height);
		drawRailLines(graphics, view, config, screen.width, screen.height, hoverX, hoverY);
		drawWaypoints(graphics, view, config, screen.width, screen.height, hoverX, hoverY);
		SketchPen.render(screen, graphics, view, hoverX, hoverY);
		// 控件（按钮/图标）必须在叠加层之上：afterExtract 比 Screen 自己画控件晚，
		// 所以这里把地图控件再画一遍，避免线路盖住按钮。
		MapButton.renderAbove(screen, graphics, mouseX, mouseY);
	}

	/**
	 * Named lines: the segments of each line are joined into one golden polyline, and hovering it shows a
	 * small card (name, segment count, length). Geometry is composed from the route payload, so a line
	 * never needs its own stored points.
	 */
	private static void drawLines(GuiGraphicsExtractor graphics, MapProjection.View view, int mouseX,
			int mouseY, int width, int height) {
		if (LineMarkers.lines().isEmpty() || !ClientConfig.get().layerRoutes) {
			return;
		}
		java.util.Map<String, List<net.minecraft.core.BlockPos>> routes = new java.util.HashMap<>();
		for (RoutesPayload.Entry route : RouteMarkers.routes()) {
			routes.put(route.id(), route.points());
		}
		int gold = 0x88A5D6A7;
		dev.transport.net.LinesPayload.Entry hovered = null;
		double hoveredDistance = 8.0 * 8.0;
		int hoveredLength = 0;
		for (dev.transport.net.LinesPayload.Entry line : LineMarkers.lines()) {
			double length = 0;
			double closest = Double.MAX_VALUE;
			for (dev.transport.net.LinesPayload.Seg seg : line.segments()) {
				List<net.minecraft.core.BlockPos> points = routes.get(seg.segment());
				if (points == null || points.size() < 2) {
					continue;
				}
				for (int i = 1; i < points.size(); i++) {
					var a = seg.reverse() ? points.get(points.size() - i) : points.get(i - 1);
					var b = seg.reverse() ? points.get(points.size() - 1 - i) : points.get(i);
					int x1 = (int) Math.round(view.screenX(a.getX(), width));
					int y1 = (int) Math.round(view.screenY(a.getZ(), height));
					int x2 = (int) Math.round(view.screenX(b.getX(), width));
					int y2 = (int) Math.round(view.screenY(b.getZ(), height));
					length += Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
					closest = Math.min(closest, distanceToSegment(mouseX, mouseY, x1, y1, x2, y2));
					double[] clipped = clipToView(x1, y1, x2, y2, width, height);
					if (clipped != null) {
						dottedLine(graphics, (int) clipped[0], (int) clipped[1], (int) clipped[2],
								(int) clipped[3], gold);
					}
				}
			}
			if (closest < hoveredDistance) {
				hoveredDistance = closest;
				hovered = line;
				hoveredLength = (int) Math.round(length);
			}
		}
		if (hovered == null) {
			return;
		}
		var font = net.minecraft.client.Minecraft.getInstance().font;
		String title = hovered.name().isEmpty() ? hovered.id() : hovered.name();
		String info = hovered.segments().size() + " 段 · " + hoveredLength + " 格";
		int cardWidth = Math.max(font.width(title), font.width(info)) + 10;
		int x = mouseX + 12;
		int y = cardY(mouseY);
		graphics.fill(x, y, x + cardWidth, y + 26, 0xE0101010);
		graphics.fill(x, y, x + cardWidth, y + 1, gold);
		graphics.text(font, title, x + 5, y + 4, 0xFFFFFFFF, true);
		graphics.text(font, info, x + 5, y + 14, 0xFFB0B0B0, true);
	}

	/** Thin pale-green dotted line: the one style used by every route/network/line on the map. */
	private static void dottedLine(GuiGraphicsExtractor graphics, int x1, int y1, int x2, int y2,
			int color) {
		int steps = Math.max(1, Math.min(4096, (int) Math.round(Math.hypot(x2 - x1, y2 - y1))));
		// Thickness setting applies here too: 2px dots at 1x, up to 4px at 3x.
		int dot = Math.max(2, Math.min(4, (int) Math.round(ClientConfig.get().mapOverlayThickness) + 1));
		for (int i = 0; i <= steps && dotBudget > 0; i += 6) {
			dotBudget--;
			int x = x1 + (x2 - x1) * i / steps;
			int y = y1 + (y2 - y1) * i / steps;
			graphics.fill(x, y, x + dot, y + dot, color);
		}
	}

	/** Id of the waypoint under the cursor (null when none); used by the R rename shortcut. */
	static String hoveredWaypointId() {
		return hoveredWaypoint;
	}

	static String hoveredSketchName() {
		return hoveredSketch;
	}

	/** 悬停缓存：鼠标没动、视图没变、数据没变时复用上一帧结果，省掉全线段距离计算。 */
	private static String cachedHoverId;
	private static double cachedHoverMouseX = Double.NaN;
	private static double cachedHoverMouseY = Double.NaN;
	private static long cachedHoverViewKey = Long.MIN_VALUE;
	private static long cachedHoverDataVersion = -1L;

	/** 本帧悬停的铁路线 id；三期的 R/F/L/Delete 快捷键据此决定操作哪条线。 */
	static String hoveredRailLineId() {
		return hoveredRailLine;
	}

	/**
	 * 铁路线图层：服务端扫描出的折线，带方向箭头。
	 *
	 * <p>和其他图层不同的几处：
	 * <ul>
	 *     <li>折线按<b>线段裁剪</b>后再画。放大到几十像素一格时，一条线段可以横跨上万个像素，
	 *     不裁剪的话填充循环的长度会跟着缩放级别涨（航线图层当初就是这样卡住的）。</li>
	 *     <li>每 32 格一个<b>方向箭头</b>，尺寸 10~16px；但<b>缩得太小就不画箭头</b>——
	 *     那时 32 格只有几个像素，箭头会挤成一团白点，反而看不清线路。</li>
	 *     <li>颜色：默认未锁存钢灰、锁存琥珀；线路可以用 `railline color` 自定义色号，优先用自定义色。</li>
	 *     <li>双向绑定：两条反向线路绑成一条，<b>缩小后只画一条</b>（两条轨道挨得太近，叠在一起就是一团），
	 *     放大后仍各自绘制，因为轨道位置本来就不同。</li>
	 * </ul>
	 *
	 * <p>只画当前维度的线路：下界铁路画在主世界坐标上会是一团没有意义的线。
	 */
	private static void drawRailLines(GuiGraphicsExtractor graphics, MapProjection.View view,
			ClientConfig config, int width, int height, int mouseX, int mouseY) {
		hoveredRailLine = null;
		segmentBudget = 30000;
		long viewKey = Double.hashCode(view.screenX(0, width)) * 31L
				+ Double.hashCode(view.screenY(0, height)) * 17L + width * 7L + height * 13L
				+ Double.hashCode(view.pixelsPerBlock()) + RailLineMarkers.version() * 1000003L;
		boolean viewChanged = viewKey != cachedViewKey;
		if (viewChanged) {
			cachedViewKey = viewKey;
			cachedBounds.clear();
		}
		stationHits.clear();
		labelDragHits.clear();
		drawnStations.clear();
		drawnLineLabels.clear();
		labelRects.clear();
		var minecraft = net.minecraft.client.Minecraft.getInstance();
		RailAccess access = accessFor(minecraft.player);
		// 没站在铁轨上也没坐矿车：所有线路按原色显示，不把不可前往线路变灰。
		boolean neutral = access.neutral();
		if (!config.layerRails || RailLineMarkers.lines().isEmpty()) {
			return;
		}
		var level = minecraft.level;
		String dimension = level == null ? null : level.dimension().identifier().toString();
		int unlocked = 0xE6C5D3DB;
		int locked = 0xE6FFC107;
		boolean merged = view.pixelsPerBlock() < config.railMergeZoom;
		// 箭头只在放大到一定级别才画（阈值可在客户端配置里调，默认 2 px/格）：
		// 全景下 32 格只有几十像素，箭头会挤成一排白点，反而看不清线路。
		boolean showArrows = view.pixelsPerBlock() >= config.railArrowMinZoom;
		// 铁轨线要"看得见"但不该变成一条马路：线宽 1~4px（随缩放），下面垫一层深色描边保证对比度。
		// 之前 2~7px 太粗，玩家反馈"线路太粗"。
		int lineWidth = Math.max(1, Math.min(4,
				(int) Math.round(1.0 + view.pixelsPerBlock() * 0.3
						* Math.max(0.5, config.mapOverlayThickness))));
		// 箭头改小：8~12px（之前 10~16 太抢眼），随缩放略微变大。
		int arrowSize = Math.max(8,
				Math.min(12, (int) Math.round(8.0 + view.pixelsPerBlock() * 0.6)));
		dev.transport.net.RailLinesPayload.Entry hovered = null;
		// 悬停判定只比线本身宽一点点：之前 8+线宽（最多 15px）触发范围太大，
		// 鼠标离线路还有一段距离就弹卡片。现在 = 线宽 + 2（最少 3px）。
		double hoverRadius = Math.max(3.0, lineWidth + 2.0);
		double hoveredDistance = hoverRadius * hoverRadius;
		// 缓存命中：鼠标几乎没动 + 视图没变 + 数据没变 → 直接用上一帧的悬停结果，
		// 跳过所有线段的"点到线段距离"计算（多条长线时这是每帧最大的一块 CPU）。
		boolean hoverCacheHit = cachedHoverId != null
				&& Math.abs(mouseX - cachedHoverMouseX) < 2.0
				&& Math.abs(mouseY - cachedHoverMouseY) < 2.0
				&& cachedHoverViewKey == cachedViewKey
				&& cachedHoverDataVersion == RailLineMarkers.version();
		double hoveredLength = 0;
		// 箭头总数上限：极端缩放下线段多到几千条时，宁可少画箭头也不要卡住整张地图。
		int arrowBudget = 600;
		int labelBudget = 50;
		// 全局抽稀下限：所有可见线路的点数之和决定最小步长，保证**每条线都完整画出来**，
		// 而不是画到一半被"每帧段数预算"截断（这是"地图只显示一半"的根因）。
		long totalPoints = 0;
		for (var candidate : RailLineMarkers.lines()) {
			if (dimension == null || dimension.equals(candidate.dimension())) {
				totalPoints += candidate.points().size();
			}
		}
		// 屏幕里线路很密时，把总段数目标降到 16000：视觉上只是更粗，帧时间明显下降。
		int visibleLineTotal = RailLineMarkers.lines().size();
		long segmentTarget = visibleLineTotal > 40 ? 6000
				: totalPoints > 60000 ? 16000 : 30000;
		int globalStride = (int) Math.max(1,
				Math.min(64, (totalPoints + segmentTarget - 1) / segmentTarget));

		for (dev.transport.net.RailLinesPayload.Entry line : RailLineMarkers.lines()) {
			if (dimension != null && !dimension.equals(line.dimension())) {
				continue;
			}
			// 双向绑定：缩小时只画 id 较小的那一条，把两条合成一条线看。
			// 阈值来自配置 railMergeZoom（默认 1.0 px/格），比以前写死的 0.25 更早生效。
			boolean mergedAway = merged && !line.linkOrEmpty().isEmpty()
					&& line.id().compareTo(line.linkOrEmpty()) > 0;
			if (mergedAway) {
				continue;
			}
			List<dev.transport.net.RailLinesPayload.Point> points = line.points();
			if (points.size() < 2) {
				continue;
			}
			// 整条线先做一次包围盒判断：完全在视口外时，后面的逐段绘制、箭头、标签全都省掉。
			// 长线路在放大视图里绝大多数点都在屏幕外，这一步能省下大量 solidLine 调用。
			int[] cached = cachedBounds.get(line.id());
			// 这条线的包围盒离鼠标很远时，连"悬停距离"都不用算。
			boolean nearMouse = cached != null
					&& mouseX >= cached[0] - 24 && mouseX <= cached[2] + 24
					&& mouseY >= cached[1] - 24 && mouseY <= cached[3] + 24;
			if (cached != null) {
				// 视图没变：直接用缓存的包围盒，省掉这条线整条的点投影。
				if (cached[2] < -32 || cached[0] > width + 32 || cached[3] < -32
						|| cached[1] > height + 32) {
					continue;
				}
			} else {
				// 采样计算包围盒（每 8 个点取一个，够判断"在不在屏内"）。
				int sample = Math.max(1, points.size() / 64);
				int bx1 = Integer.MAX_VALUE;
				int by1 = Integer.MAX_VALUE;
				int bx2 = Integer.MIN_VALUE;
				int by2 = Integer.MIN_VALUE;
				for (int i = 0; i < points.size(); i += sample) {
					var point = points.get(i);
					int px = (int) view.screenX(point.x(), width);
					int py = (int) view.screenY(point.z(), height);
					bx1 = Math.min(bx1, px);
					by1 = Math.min(by1, py);
					bx2 = Math.max(bx2, px);
					by2 = Math.max(by2, py);
				}
				int[] bounds = {bx1, by1, bx2, by2};
				cachedBounds.put(line.id(), bounds);
				if (bounds[2] < -32 || bounds[0] > width + 32 || bounds[3] < -32
						|| bounds[1] > height + 32) {
					continue;
				}
			}
			// 自定义色号优先（允许玩家按线路分色）；没设就用默认的钢灰/琥珀。
			// 与 V 键线路图一致：只有当前线路及其绑定伙伴线保持亮色，其余线路变暗。
			int baseColor = line.color() != 0 ? (line.color() | 0xFF000000)
					: (line.locked() ? locked : unlocked);
			boolean lineReachable = access.lineReachable(line.id());
			// 常态（未站铁轨且未坐矿车）下不区分可达性，线路全部按原色显示。
			boolean bright = neutral || lineReachable;
			int color = bright ? baseColor : DIM_LINE_COLOR;
			double ppb = view.pixelsPerBlock();
			double length = 0;
			double closest = Double.MAX_VALUE;
			// 方向箭头固定画在线路数据真正的起点和终点（见下方 drawEndpointArrow），
			// 不随屏幕裁剪/抽稀变化，不会闪，也不会跑到"屏幕显示的末尾"。
			// 画线：把同方向的连续小段攒成一条直线（run），一次画完。
			// 4~8 px/格 和 x0.4 时逐段 fill 每帧要调用几万次，这是"线路条纹"卡顿的主要来源。
			double lastDrawnX = Double.NaN;
			double lastDrawnY = Double.NaN;
			double runStartX = Double.NaN;
			double runStartY = Double.NaN;
			int runDx = 0;
			int runDy = 0;
			// 缩小视图按比例抽稀：0.5 px/格 以下每 16 点取 1（x0.4 时每段约 6px，看起来仍连续）。
			int stride = ppb < 0.5 ? 16 : ppb < 1.0 ? 4 : ppb < 2.0 ? 2 : 1;
			// 线路多时逐级加大抽稀：帧时间主要被"段数"吃掉，密集视图下视觉差异几乎看不出。
			int lineTotal = RailLineMarkers.lines().size();
			if (lineTotal > 32) {
				stride = Math.min(16, stride * 4);
			} else if (lineTotal > 12) {
				stride = Math.min(8, stride * 2);
			}
			// 曾经这里给每条线固定 4000 段预算，**长线会被画到一半就断**（"地图上线路画不全"）。
			// 现在改成：按可见线路数公平分配预算，不足时**加大抽稀步长**直到整条线都画得下。
			stride = Math.max(stride, globalStride);
			int lineBudget = (points.size() - 1) / stride + 8;
			for (int i = stride; i < points.size() && lineBudget > 0; i += stride) {
				lineBudget--;
				segmentBudget--;
				var a = points.get(i - stride);
				var b = points.get(i);
				double ax = view.screenX(a.x(), width);
				double ay = view.screenY(a.z(), height);
				double bx = view.screenX(b.x(), width);
				double by = view.screenY(b.z(), height);
				// 视口剔除：整段都在屏幕同一侧外就跳过（连裁剪、悬停、箭头都省）。
				if ((ax < 0 && bx < 0) || (ax > width && bx > width)
						|| (ay < 0 && by < 0) || (ay > height && by > height)) {
					if (!Double.isNaN(runStartX)) {
						drawRailRun(graphics, runStartX, runStartY, lastDrawnX, lastDrawnY,
								lineWidth, color, lineTotal, ppb, width, height);
					}
					runStartX = Double.NaN;
					runStartY = Double.NaN;
					lastDrawnX = Double.NaN;
					lastDrawnY = Double.NaN;
					continue;
				}
				double worldLength = Math.hypot(b.x() - a.x(), b.z() - a.z());
				length += worldLength;
				// 悬停距离先做屏幕 bbox 粗筛：只有鼠标附近的段才算"点到线段距离"，
				// 否则 64k 点的线每帧要算 6 万次开方。
				if (!hoverCacheHit && !viewChanged && nearMouse
						&& mouseX >= Math.min(ax, bx) - hoverRadius - 2
						&& mouseX <= Math.max(ax, bx) + hoverRadius + 2
						&& mouseY >= Math.min(ay, by) - hoverRadius - 2
						&& mouseY <= Math.max(ay, by) + hoverRadius + 2) {
					closest = Math.min(closest, distanceToSegment(mouseX, mouseY, ax, ay, bx, by));
				}
				if (worldLength < 1.0E-6) {
					continue;
				}
				// LOD 抽稀：屏幕长度不足 0.4px、或距"上一个真正画过的点"不足 0.75px 的段不画。
				// 连续同方向的段攒成一条直线（run）：转向、视口剔除或线路结束时才真正画一次，
				// 这样蛇形线路每一行只调用一次 fill，4~8 px/格 和 x0.4 时不再逐小段刷屏。
				boolean tiny = Math.abs(bx - ax) < 0.4 && Math.abs(by - ay) < 0.4;
				if (!tiny) {
					if (Double.isNaN(lastDrawnX)) {
						lastDrawnX = ax;
						lastDrawnY = ay;
					}
					if (Math.hypot(bx - lastDrawnX, by - lastDrawnY) >= 0.75) {
						int ndx = Integer.signum((int) Math.round(bx - lastDrawnX));
						int ndy = Integer.signum((int) Math.round(by - lastDrawnY));
						if (Double.isNaN(runStartX)) {
							runStartX = lastDrawnX;
							runStartY = lastDrawnY;
							runDx = ndx;
							runDy = ndy;
						} else if (ndx != runDx || ndy != runDy) {
							drawRailRun(graphics, runStartX, runStartY, lastDrawnX, lastDrawnY,
									lineWidth, color, lineTotal, ppb, width, height);
							runStartX = lastDrawnX;
							runStartY = lastDrawnY;
							runDx = ndx;
							runDy = ndy;
						}
						lastDrawnX = bx;
						lastDrawnY = by;
					}
				}
			}
			// 这条线路的段全部处理完：补上最后攒下的一条直线 run。
			if (!Double.isNaN(runStartX)) {
				drawRailRun(graphics, runStartX, runStartY, lastDrawnX, lastDrawnY,
						lineWidth, color, lineTotal, ppb, width, height);
			}
			// 方向箭头只固定画在线路数据真正的起点和终点（points 首尾两点）：
			// 不随屏幕可见范围、抽稀、裁剪而变，所以不会闪，也不会跑到"屏幕显示的末尾"。
			if (showArrows && arrowBudget > 0 && points.size() > 1) {
				arrowBudget -= drawEndpointArrow(graphics, view, width, height, points, 0,
						line.reversed(), arrowSize, bright);
				arrowBudget -= drawEndpointArrow(graphics, view, width, height, points,
						points.size() - 1, line.reversed(), arrowSize, bright);
			}
			if (closest < hoveredDistance) {
				hoveredDistance = closest;
				hovered = line;
				hoveredLength = length;
			}
			// 复线枕木：两条绑定的平行线之间画浅浅的连接线，一眼看出"这是一对"。
			if (!merged && !line.linkOrEmpty().isEmpty()
					&& line.id().compareTo(line.linkOrEmpty()) < 0
					&& view.pixelsPerBlock() >= 1.5) {
				var partner = findLine(line.linkOrEmpty());
				if (partner != null) {
					drawTies(graphics, view, line, partner, width, height);
				}
			}
			// 线路名：改名后地图上要能看见（只画玩家起过名的线，放得够大才画，否则满屏都是字）。
			if (labelBudget > 0 && view.pixelsPerBlock() >= RAIL_LABEL_MIN_ZOOM
					&& line.name() != null && !line.name().isBlank() && points.size() > 1) {
				labelBudget--;
				var middle = points.get(points.size() / 2);
				int lx = (int) Math.round(view.screenX(middle.x(), width));
				int ly = (int) Math.round(view.screenY(middle.z(), height));
				if (lx > -40 && lx < width + 40 && ly > -8 && ly < height + 8) {
					var labelFont = minecraft.font;
					String alias = line.aliasOrEmpty();
					String label = alias.isBlank() ? line.displayName() : alias;
					// 合并显示时标个 ⇄：说明这条线上其实还有一条反向的复线被合并了。
					if (merged && !line.linkOrEmpty().isEmpty()) {
						label = label + " ⇄";
					}
					// 复线两条共用同一个名字（别名或改过的名字）：只画一次，避免重名标签。
					if (!drawnLineLabels.add(label)) {
						continue;
					}
					int textWidth = labelFont.width(label);
					// 垂直于线路方向偏移 ~10px，并加半透明底框：名字不再压在线上、也更醒目。
					int middleIndex = Math.max(1, Math.min(points.size() - 2, points.size() / 2));
					var prev = points.get(middleIndex - 1);
					var next = points.get(middleIndex + 1);
					double dirX = view.screenX(next.x(), width) - view.screenX(prev.x(), width);
					double dirY = view.screenY(next.z(), height) - view.screenY(prev.z(), height);
					double dirLength = Math.hypot(dirX, dirY);
					double offsetX = 0;
					double offsetY = -10;
					if (dirLength > 1.0E-3) {
						offsetX = -dirY / dirLength * 10.0;
						offsetY = dirX / dirLength * 10.0;
						if (offsetY > 0) {
							offsetX = -offsetX;
							offsetY = -offsetY;
						}
					}
					int drawX = (int) Math.round(lx - textWidth / 2.0 + offsetX);
					int drawY = (int) Math.round(ly + offsetY);
					// 线路名更醒目：随缩放放大（1.15~1.6 倍）、深色底、线路色上下边条、白字带阴影。
					float labelScale = Math.max(1.15f,
							Math.min(1.6f, 1.15f + (float) (view.pixelsPerBlock() - RAIL_LABEL_MIN_ZOOM) * 0.08f));
					int scaledWidth = (int) Math.ceil(textWidth * labelScale);
					int scaledHeight = (int) Math.ceil(11 * labelScale) + 2;
					int left = drawX - 4;
					Integer yAdjust = reserveLabel(left, drawY - 2, left + scaledWidth + 8,
							drawY + scaledHeight);
					if (yAdjust != null) {
						int finalY = drawY + yAdjust;
						graphics.pose().pushMatrix();
						graphics.pose().translate((float) left, (float) finalY);
						graphics.pose().scale(labelScale, labelScale);
						graphics.fill(-1, -1, textWidth + 2, 11, 0xE6000000);
						graphics.fill(-1, -1, textWidth + 2, 0, color | 0xFF000000);
						graphics.fill(-1, 10, textWidth + 2, 11, color | 0xFF000000);
						graphics.text(labelFont, label, 1, 1, 0xFF000000, false);
						graphics.text(labelFont, label, 0, 0, bright ? 0xFFFFFFFF : 0xB0FFFFFF,
								false);
						graphics.pose().popMatrix();
					}
				}
			}
		}
		if (viewChanged) {
			cachedHoverId = null;
		}
		if (hoverCacheHit) {
			var cachedLine = findLine(cachedHoverId);
			if (cachedLine != null) {
				hovered = cachedLine;
			}
		} else {
			cachedHoverId = hovered == null ? null : hovered.id();
			cachedHoverMouseX = mouseX;
			cachedHoverMouseY = mouseY;
			cachedHoverViewKey = cachedViewKey;
			cachedHoverDataVersion = RailLineMarkers.version();
		}
		// 站点统一在画完所有线之后画（压在线上面），并按"同名 + 世界距离 ≤12 格"聚类合并。
		drawStations(graphics, view, stationClusters(), access, width, height, dimension);
		drawPorts(graphics, view, width, height, dimension);
		if (hovered == null) {
			return;
		}
		hoveredRailLine = hovered.id();
		// 悬停高亮：半透明白色重画整条线，明确卡片描述的是哪一条。
		// 用和主线一样的线宽（不再 +1），白色半透明也已经足够显眼，避免"高亮后线突然变粗一圈"。
		List<dev.transport.net.RailLinesPayload.Point> points = hovered.points();
		// 高亮要**覆盖整条线**：按长度抽稀（而不是画到 600 段就停）。
		int highlightStride = Math.max(1, points.size() / 8000 + 1);
		for (int i = highlightStride; i < points.size(); i += highlightStride) {
			var a = points.get(i - highlightStride);
			var b = points.get(i);
			double[] clipped = clipToView(view.screenX(a.x(), width), view.screenY(a.z(), height),
					view.screenX(b.x(), width), view.screenY(b.z(), height), width, height);
			if (clipped == null) {
				continue;
			}
			solidLine(graphics, (int) clipped[0], (int) clipped[1], (int) clipped[2], (int) clipped[3],
					lineWidth, 0x55FFFFFF);
		}
		// 复线：悬停一条时把绑定的另一条也一起高亮（它们是一对）。
		String partnerId = hovered.linkOrEmpty();
		if (!partnerId.isEmpty()) {
			for (var partner : RailLineMarkers.lines()) {
				if (!partner.id().equals(partnerId)) {
					continue;
				}
				var partnerPoints = partner.points();
				int partnerStride = Math.max(1, partnerPoints.size() / 8000 + 1);
				for (int i = partnerStride; i < partnerPoints.size(); i += partnerStride) {
					var a = partnerPoints.get(i - partnerStride);
					var b = partnerPoints.get(i);
					double[] clipped = clipToView(view.screenX(a.x(), width),
							view.screenY(a.z(), height), view.screenX(b.x(), width),
							view.screenY(b.z(), height), width, height);
					if (clipped == null) {
						continue;
					}
					solidLine(graphics, (int) clipped[0], (int) clipped[1], (int) clipped[2],
							(int) clipped[3], lineWidth, 0x44FFFFFF);
				}
				break;
			}
		}
		var font = minecraft.font;
		String title = hovered.displayName();
		String direction = net.minecraft.network.chat.Component.translatable(hovered.reversed()
				? "transport.railline.dir_reverse" : "transport.railline.dir_forward").getString();
		// 格数按整条线路的总长算（全部折线点），不是屏幕内可见的那一段。
		double totalLength = 0;
		for (int i = 1; i < points.size(); i++) {
			var a = points.get(i - 1);
			var b = points.get(i);
			totalLength += Math.hypot(b.x() - a.x(), b.z() - a.z());
		}
		// 只显示总格数和方向；点数对玩家没意义，去掉避免和格数混淆。
		String info = net.minecraft.network.chat.Component.translatable("transport.railline.card_info",
				String.valueOf(Math.round(totalLength)), direction).getString();
		if (hovered.locked()) {
			info = info + " · " + net.minecraft.network.chat.Component
					.translatable("transport.railline.locked_tag").getString();
		}
		if (!hovered.linkOrEmpty().isEmpty()) {
			// 双向绑定：告诉玩家这条线和哪一条是"同一条线"。
			info = info + " · " + net.minecraft.network.chat.Component
					.translatable("transport.railline.linked_tag", hovered.linkOrEmpty()).getString();
		}
		if (hovered.color() != 0) {
			info = info + " · #" + String.format("%06X", hovered.color() & 0xFFFFFF);
		}
		String hint = net.minecraft.network.chat.Component
				.translatable("transport.railline.card_hint").getString();
		// 英文的 info/hint 很长：限制最大宽度并截断加省略号，避免卡片超出屏幕。
		int maxWidth = Math.min(240, width - mouseX - 24);
		int widthLimit = Math.max(90, maxWidth);
		title = fit(font, title, widthLimit);
		info = fit(font, info, widthLimit);
		hint = fit(font, hint, widthLimit);
		int cardWidth = Math.max(font.width(title), Math.max(font.width(info), font.width(hint))) + 10;
		int x = mouseX + 12;
		int y = cardY(mouseY);
		graphics.fill(x, y, x + cardWidth, y + 30, 0xE0101010);
		graphics.fill(x, y, x + cardWidth, y + 1,
				hovered.color() != 0 ? (hovered.color() | 0xFF000000)
						: (hovered.locked() ? locked : unlocked));
		graphics.text(font, title, x + 5, y + 3, 0xFFFFFFFF, true);
		graphics.text(font, info, x + 5, y + 12, 0xFFB0B0B0, true);
		graphics.text(font, hint, x + 5, y + 21, 0xFF8BC34A, true);
	}

	/** 宽度超限时截断并加省略号（英文文案在小屏幕上会顶出卡片）。 */
	private static String fit(net.minecraft.client.gui.Font font, String text, int maxWidth) {
		if (text == null || font.width(text) <= maxWidth) {
			return text == null ? "" : text;
		}
		String ellipsis = "…";
		int limit = maxWidth - font.width(ellipsis);
		StringBuilder builder = new StringBuilder();
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (font.width(builder.toString() + c) > limit) {
				break;
			}
			builder.append(c);
		}
		return builder + ellipsis;
	}

	/**
	 * 标签文字色：按线路颜色的亮度自动选黑/白。
	 *
	 * <p>以前直接用线路本色写字——深蓝/深灰的线在深色地图上几乎看不见，纯白的线又刺眼。
	 * 现在亮色（亮度 &gt; 0.55）用黑字、暗色用白字，配合 {@link #labelShadow(int)} 保证可读。
	 */
	private static int labelText(int color) {
		int r = (color >> 16) & 0xFF;
		int g = (color >> 8) & 0xFF;
		int b = color & 0xFF;
		double luminance = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
		return luminance > 0.55 ? 0xFF101010 : 0xFFFFFFFF;
	}

	/** 站点聚类：同名且世界距离 ≤12 格视为同一个站（相连的多条线都记进去）。 */
	private record StationCluster(int x, int z, String name, java.util.List<String> lineIds,
			int color, String dimension) {
	}

	private static final double STATION_MERGE_BLOCKS = 30.0;
	private static java.util.List<StationCluster> cachedClusters = java.util.List.of();
	private static long cachedClusterVersion = -1;

	/** 从当前数据构建（或复用）站点聚类；数据没变就直接用缓存，避免每帧 O(n²)。 */
	private static java.util.List<StationCluster> stationClusters() {
		long version = RailLineMarkers.version();
		if (version == cachedClusterVersion) {
			return cachedClusters;
		}
		java.util.List<StationCluster> clusters = new java.util.ArrayList<>();
		for (var line : RailLineMarkers.lines()) {
			for (var station : line.stations()) {
				if (station.name() == null || station.name().isBlank()) {
					continue;
				}
				StationCluster target = null;
				for (StationCluster cluster : clusters) {
					// 维度不同的同名站绝不能合并（下界坐标恰好和主世界相近时很常见）。
					if (!cluster.dimension().equals(line.dimension())
							|| !cluster.name().equals(station.name())) {
						continue;
					}
					double dx = cluster.x() - station.x();
					double dz = cluster.z() - station.z();
					if (dx * dx + dz * dz <= STATION_MERGE_BLOCKS * STATION_MERGE_BLOCKS) {
						target = cluster;
						break;
					}
				}
				if (target == null) {
					clusters.add(new StationCluster(station.x(), station.z(), station.name(),
							new java.util.ArrayList<>(java.util.List.of(line.id())), 0,
							line.dimension()));
				} else if (!target.lineIds().contains(line.id())) {
					target.lineIds().add(line.id());
				}
			}
		}
		cachedClusters = clusters;
		cachedClusterVersion = version;
		return clusters;
	}

	/** 港口 / 机场：与铁轨站点同款的小方块标点 + 名字（蓝=海港，金=空港）。 */
	private static void drawPorts(GuiGraphicsExtractor graphics, MapProjection.View view,
			int width, int height, String dimension) {
		double ppb = view.pixelsPerBlock();
		if (ppb < 0.5) {
			return;
		}
		var font = net.minecraft.client.Minecraft.getInstance().font;
		for (var port : PortMarkers.all()) {
			if (dimension != null && port.dimension() != null
					&& !dimension.equals(port.dimension())) {
				continue;
			}
			int sx = (int) Math.round(view.screenX(port.x(), width));
			int sy = (int) Math.round(view.screenY(port.z(), height));
			if (sx < -60 || sx > width + 60 || sy < -10 || sy > height + 10) {
				continue;
			}
			int base = Math.max(1, Math.min(3, (int) Math.round(1.0 + ppb * 0.35)));
			int color = port.airport() ? 0xFFF2C94C : 0xFF4FA3F7;
			graphics.fill(sx - base - 1, sy - base - 1, sx + base + 2, sy + base + 2, 0xFF101010);
			graphics.fill(sx - base, sy - base, sx + base + 1, sy + base + 1, color);
			if (ppb >= 1.0 && port.name() != null && !port.name().isBlank()) {
				String label = port.name();
				int tw = font.width(label);
				int tx = sx + base + 4;
				if (tx + tw > width - 4) {
					tx = sx - base - 4 - tw;
				}
				graphics.text(font, label, tx + 1, sy - font.lineHeight / 2 + 1, 0xFF000000, false);
				graphics.text(font, label, tx, sy - font.lineHeight / 2, color, false);
			}
		}
	}

	/** 画攒好的一条直线段（必要时裁剪到视口）：蛇形线路每行只调用一次。 */
	private static void drawRailRun(GuiGraphicsExtractor graphics, double x1, double y1, double x2,
			double y2, int lineWidth, int color, int lineTotal, double ppb, int width, int height) {
		if (Math.hypot(x2 - x1, y2 - y1) < 0.5) {
			return;
		}
		boolean inside = x1 >= 0 && x1 <= width && y1 >= 0 && y1 <= height
				&& x2 >= 0 && x2 <= width && y2 >= 0 && y2 <= height;
		if (inside) {
			drawRailSegment(graphics, (int) Math.round(x1), (int) Math.round(y1),
					(int) Math.round(x2), (int) Math.round(y2), lineWidth, color, lineTotal, ppb);
			return;
		}
		double[] clipped = clipToView(x1, y1, x2, y2, width, height);
		if (clipped != null) {
			drawRailSegment(graphics, (int) clipped[0], (int) clipped[1], (int) clipped[2],
					(int) clipped[3], lineWidth, color, lineTotal, ppb);
		}
	}

	/** 在线路数据真正的起点（index 0）或终点（最后一点）画一个方向箭头；返回 1 表示画了。 */
	private static int drawEndpointArrow(GuiGraphicsExtractor graphics, MapProjection.View view,
			int width, int height, java.util.List<dev.transport.net.RailLinesPayload.Point> points,
			int index, boolean reversed, int arrowSize, boolean reachable) {
		int size = points.size();
		int step = index == 0 ? 1 : -1;
		int other = index + step;
		while (other > 0 && other < size - 1 && points.get(other).x() == points.get(index).x()
				&& points.get(other).z() == points.get(index).z()) {
			other += step;
		}
		if (other < 0 || other >= size || other == index) {
			return 0;
		}
		var a = points.get(index);
		var b = points.get(other);
		double ax = view.screenX(a.x(), width);
		double ay = view.screenY(a.z(), height);
		if (ax < -arrowSize || ax > width + arrowSize || ay < -arrowSize
				|| ay > height + arrowSize) {
			return 0;
		}
		double bx = view.screenX(b.x(), width);
		double by = view.screenY(b.z(), height);
		// 行进方向：起点用 points[0]→points[1]，终点用 points[n-2]→points[n-1]。
		double angle = Math.toDegrees(Math.atan2(by - ay, bx - ax));
		if (index != 0) {
			angle += 180.0;
		}
		if (reversed) {
			angle += 180.0;
		}
		// 箭头整体落在端点内侧：起点往后挪半个箭头长度、终点往前挪半个，避免探出线路外。
		double rad = Math.toRadians(angle);
		double shift = arrowSize * 0.5 * (index == 0 ? 1.0 : -1.0);
		double cx = ax + Math.cos(rad) * shift;
		double cy = ay + Math.sin(rad) * shift;
		railArrow(graphics, cx + 1.0, cy + 1.0, angle, arrowSize, 0x90000000);
		railArrow(graphics, cx, cy, angle, arrowSize, reachable ? 0xFFE8F5E9 : 0x99C6CBD2);
		return 1;
	}

	/** 画一段铁轨线：宽线才描边，线多或放大时省描边。 */
	private static void drawRailSegment(GuiGraphicsExtractor graphics, int x1, int y1, int x2,
			int y2, int lineWidth, int color, int lineTotal, double ppb) {
		if (lineWidth > 1 && lineTotal <= 16 && ppb < 4.0) {
			solidLine(graphics, x1, y1, x2, y2, lineWidth + 1, 0x80000000);
		}
		solidLine(graphics, x1, y1, x2, y2, lineWidth, color);
	}

	/** 地图画式普通站（缩小视图）：藏青粗圆环 + 地图纸底色空心圆心，与墙画/V 键一致。 */
	private static void drawMapArtStation(GuiGraphicsExtractor graphics, int x, int y, int dot,
			boolean reachable, boolean dimmed) {
		int ring = dimmed ? 0x9970828C : STATION_RING;
		int paper = dimmed ? 0x99F2EFE3 : STATION_PAPER;
		if (reachable) {
			fillDot(graphics, x, y, dot + 4, 0xFF66FF66);
		}
		fillDot(graphics, x, y, dot + 2, ring);
		fillDot(graphics, x, y, dot, paper);
	}

	/** 放大后的线路站点：藏青粗环 + 地图纸环 + 该线路颜色的圆心。 */
	private static void drawLineStationDot(GuiGraphicsExtractor graphics, int x, int y, int dot,
			int color, boolean reachable, boolean dimmed) {
		int ring = dimmed ? 0x9970828C : STATION_RING;
		int paper = dimmed ? 0x99F2EFE3 : STATION_PAPER;
		int center = dimmed ? (color & 0xFFFFFF) | 0x99000000 : color;
		if (reachable) {
			fillDot(graphics, x, y, dot + 4, 0xFF66FF66);
		}
		fillDot(graphics, x, y, dot + 2, ring);
		fillDot(graphics, x, y, dot, paper);
		fillDot(graphics, x, y, Math.max(1, dot - 1), center);
	}

	/**
	 * 换乘站图标（所有缩放级别都使用）：交叠双圆藏青粗描边、地图纸底色，
	 * 内部按每条线的颜色放小方块；线路越多图标自动加宽，方块排成一行。
	 * 关闭方形站点皮肤时是交叠圆环，开启时按同一几何（两枚交叠方块）绘制方形皮肤。
	 */
	private static void drawTransferStation(GuiGraphicsExtractor graphics, int cx, int cy, int dot,
			java.util.List<Integer> colors, boolean reachable, boolean dimmed) {
		int n = colors.size();
		int chip = Math.max(2, dot);
		int gap = 1;
		int innerWidth = n * chip + (n - 1) * gap;
		int whiteRadius = Math.max(chip + 2, (innerWidth + 9) / 4);
		int outerRadius = whiteRadius + 2;
		int offset = Math.max(chip + 1, (innerWidth + 5) / 2 - whiteRadius);
		int dark = dimmed ? 0x9970828C : STATION_RING;
		int light = dimmed ? 0x99F2EFE3 : STATION_PAPER;
		if (reachable) {
			fillDot(graphics, cx - offset, cy, outerRadius + 1, 0xFF66FF66);
			fillDot(graphics, cx + offset, cy, outerRadius + 1, 0xFF66FF66);
			if (offset <= whiteRadius) {
				graphics.fill(cx - offset, cy - outerRadius - 1, cx + offset + 1,
						cy + outerRadius + 2, 0xFF66FF66);
			}
		}
		// 两枚描边圆（或方块）构成花生形轮廓；浅色内圈重叠处自然连成一体。
		fillDot(graphics, cx - offset, cy, outerRadius, dark);
		fillDot(graphics, cx + offset, cy, outerRadius, dark);
		if (offset > whiteRadius) {
			graphics.fill(cx - offset, cy - outerRadius, cx + offset + 1, cy + outerRadius + 1, dark);
		}
		fillDot(graphics, cx - offset, cy, whiteRadius, light);
		fillDot(graphics, cx + offset, cy, whiteRadius, light);
		if (offset > whiteRadius) {
			graphics.fill(cx - offset, cy - whiteRadius, cx + offset + 1, cy + whiteRadius + 1, light);
		}
		int startX = cx - innerWidth / 2;
		int top = cy - chip / 2;
		for (int i = 0; i < n; i++) {
			int color = colors.get(i);
			if (dimmed) {
				color = (color & 0xFFFFFF) | 0x99000000;
			}
			int left = startX + i * (chip + gap);
			graphics.fill(left, top, left + chip, top + chip, color);
		}
	}

	/** 站点皮肤：圆形（默认）或正方形。 */
	private static void fillDot(GuiGraphicsExtractor graphics, int cx, int cy, int radius, int color) {
		if (ClientConfig.get().squareStations) {
			graphics.fill(cx - radius, cy - radius, cx + radius + 1, cy + radius + 1, color);
		} else {
			fillCircle(graphics, cx, cy, radius, color);
		}
	}

	/** 画实心圆（按行扫描，半径很小，站点数量也有限）。 */
	private static void fillCircle(GuiGraphicsExtractor graphics, int cx, int cy, int radius,
			int color) {
		if (radius <= 0) {
			graphics.fill(cx, cy, cx + 1, cy + 1, color);
			return;
		}
		int limit = radius * radius + radius;
		for (int dy = -radius; dy <= radius; dy++) {
			int dx = (int) Math.floor(Math.sqrt(limit - dy * dy));
			graphics.fill(cx - dx, cy + dy, cx + dx + 1, cy + dy + 1, color);
		}
	}

	/** 某条线路在地图上的颜色（未自定义颜色时用解锁/锁存默认色）。 */
	private static int lineColorOf(String lineId) {
		for (var line : RailLineMarkers.lines()) {
			if (line.id().equals(lineId)) {
				return line.color() != 0 ? (line.color() | 0xFF000000)
						: (line.locked() ? 0xFFC107 : 0xFFC5D3DB);
			}
		}
		return 0xFFC5D3DB;
	}

	/** Shift+左键按下：命中站点名标签就开始拖动。 */
	static boolean startStationLabelDrag(Screen screen, double mouseX, double mouseY) {
		for (LabelDragHit hit : labelDragHits) {
			if (mouseX >= hit.x1() && mouseX <= hit.x2() && mouseY >= hit.y1()
					&& mouseY <= hit.y2()) {
				int[] base = ClientConfig.get().stationLabelOffsets.get(hit.key());
				draggingStationKey = hit.key();
				draggingStationOffset = base == null ? new int[] {0, 0}
						: new int[] {base[0], base[1]};
				draggingStationFracX = 0.0;
				draggingStationFracY = 0.0;
				return true;
			}
		}
		return false;
	}

	/** 拖动中的鼠标位移（像素）。 */
	static boolean dragStationLabel(double dx, double dy) {
		if (draggingStationKey == null) {
			return false;
		}
		draggingStationFracX += dx;
		draggingStationFracY += dy;
		int stepX = (int) draggingStationFracX;
		int stepY = (int) draggingStationFracY;
		draggingStationFracX -= stepX;
		draggingStationFracY -= stepY;
		draggingStationOffset[0] += stepX;
		draggingStationOffset[1] += stepY;
		return true;
	}

	/** 松开：写回配置并保存。返回 true 表示这次释放属于标签拖动。 */
	static boolean endStationLabelDrag() {
		if (draggingStationKey == null) {
			return false;
		}
		ClientConfig.get().stationLabelOffsets.put(draggingStationKey, draggingStationOffset);
		ClientConfig.get().save();
		draggingStationKey = null;
		draggingStationOffset = null;
		return true;
	}

	private static void drawStations(GuiGraphicsExtractor graphics, MapProjection.View view,
			java.util.List<StationCluster> clusters, RailAccess access, int width, int height,
			String dimension) {
		if (clusters.isEmpty()) {
			return;
		}
		// 站点太多时只画点：几百个名字的文本绘制比线的开销还大。
		// 和线路一样：缩得太小就不画站点（太密时也没意义，还费性能）。
		if (view.pixelsPerBlock() < 0.3) {
			return;
		}
		boolean showNames = view.pixelsPerBlock() >= RAIL_LABEL_MIN_ZOOM
				&& (clusters.size() <= 250 || view.pixelsPerBlock() >= 3.0);
		// 常态（未站铁轨且未坐矿车）下站点也不做变暗处理，所有站点保持正常颜色、可点击。
		boolean neutral = access.neutral();
		int dotDrawn = 0;
		for (StationCluster cluster : clusters) {
			if (++dotDrawn > 800) {
				break;
			}
			if (dimension != null && !dimension.equals(cluster.dimension())) {
				continue;
			}
			int sx = (int) Math.round(view.screenX(cluster.x(), width));
			int sy = (int) Math.round(view.screenY(cluster.z(), height));
			if (sx < -60 || sx > width + 60 || sy < -10 || sy > height + 10) {
				continue;
			}
			int base = Math.max(1, Math.min(3, (int) Math.round(1.0 + view.pixelsPerBlock() * 0.35)));
			String seedLineId = cluster.lineIds().get(0);
			int color = lineColorOf(seedLineId);
			String stationName = cluster.name();
			boolean nameReachable = stationName != null && access.stationNameReachable(stationName);
			boolean seedReachable = nameReachable && access.stationReachable(seedLineId, stationName);
			boolean anyReachable = false;
			if (nameReachable) {
				for (String lineId : cluster.lineIds()) {
					if (access.stationReachable(lineId, stationName)) {
						anyReachable = true;
						break;
					}
				}
			}
			int dot = anyReachable && view.pixelsPerBlock() >= 2.0 ? base + 1 : base;
			java.util.LinkedHashSet<Integer> colorSet = new java.util.LinkedHashSet<>();
			for (String lineId : cluster.lineIds()) {
				colorSet.add(lineColorOf(lineId));
			}
			// 换乘站（多条不同颜色线路）在所有缩放级别都画成交叠圆环 + 线路色方块图标，
			// 图标使用固定 dot=2（不随缩放变大变小），与 V 键/墙画一致；
			// 普通站在缩小（含常规）时画地图画式圆环，放大后拆回每条线各自的站点，圆心用线路颜色。
			if (colorSet.size() > 1) {
				drawTransferStation(graphics, sx, sy, 2, new java.util.ArrayList<>(colorSet),
						anyReachable, !neutral && !anyReachable);
			} else if (view.pixelsPerBlock() < RAIL_MERGED_STATION_ZOOM) {
				drawMapArtStation(graphics, sx, sy, dot, anyReachable,
						!neutral && !anyReachable);
			} else {
				// 放大后每条线各自一个站点，圆心用该线路颜色；
				// 同坐标的站点横向错开，避免互相盖住。
				java.util.List<int[]> nodes = new java.util.ArrayList<>();
				for (String lineId : cluster.lineIds()) {
					int wx;
					int wz;
					if (lineId.equals(seedLineId)) {
						wx = cluster.x();
						wz = cluster.z();
					} else {
						var other = findLine(lineId);
						if (other == null) {
							continue;
						}
						int foundX = Integer.MIN_VALUE;
						int foundZ = Integer.MIN_VALUE;
						double bestDistance = 30.0 * 30.0;
						for (var station : other.stations()) {
							if (!station.name().equals(cluster.name())) {
								continue;
							}
							double dx = station.x() - cluster.x();
							double dz = station.z() - cluster.z();
							double distance = dx * dx + dz * dz;
							if (distance <= bestDistance) {
								bestDistance = distance;
								foundX = station.x();
								foundZ = station.z();
							}
						}
						if (foundX == Integer.MIN_VALUE) {
							int[] projected = nearestPointOnLine(other, cluster.x(), cluster.z());
							if (projected != null) {
								foundX = projected[0];
								foundZ = projected[1];
							}
						}
						if (foundX == Integer.MIN_VALUE) {
							continue;
						}
						wx = foundX;
						wz = foundZ;
					}
					int px = (int) Math.round(view.screenX(wx, width));
					int py = (int) Math.round(view.screenY(wz, height));
					boolean lineReachable = nameReachable && access.stationReachable(lineId, stationName);
					nodes.add(new int[] {px, py, lineColorOf(lineId), lineReachable ? 1 : 0});
				}
				// 把同屏幕坐标的节点横向均匀错开（保留原顺序，便于辨认颜色）。
				boolean[] shifted = new boolean[nodes.size()];
				int shiftStep = dot * 2 + 5;
				for (int i = 0; i < nodes.size(); i++) {
					if (shifted[i]) {
						continue;
					}
					java.util.List<Integer> same = new java.util.ArrayList<>();
					for (int j = i; j < nodes.size(); j++) {
						if (nodes.get(j)[0] == nodes.get(i)[0] && nodes.get(j)[1] == nodes.get(i)[1]) {
							same.add(j);
						}
					}
					if (same.size() > 1) {
						for (int k = 0; k < same.size(); k++) {
							int offset = (int) Math.round((k - (same.size() - 1) / 2.0) * shiftStep);
							int index = same.get(k);
							nodes.get(index)[0] += offset;
							shifted[index] = true;
						}
					}
					shifted[i] = true;
				}
				for (int[] node : nodes) {
					boolean lineReachable = node[3] != 0;
					drawLineStationDot(graphics, node[0], node[1], dot, node[2], lineReachable,
							!neutral && !lineReachable);
				}
			}
			if (!showNames) {
				continue;
			}
			var font = net.minecraft.client.Minecraft.getInstance().font;
			String label = cluster.name();
			int labelWidth = font.width(label);
			int left = sx + 3;
			int top = sy - 5;
			// 手动偏移（Shift+左键拖动站点名）
			String labelKey = (dimension == null ? "" : dimension) + "|" + cluster.name() + "|"
					+ cluster.x() + "|" + cluster.z();
			int[] labelOffset = draggingStationKey != null && draggingStationKey.equals(labelKey)
					? draggingStationOffset
					: ClientConfig.get().stationLabelOffsets.get(labelKey);
			if (labelOffset != null) {
				left += labelOffset[0];
				top += labelOffset[1];
			}
			int right = left + 3 + labelWidth;
			Integer offset = reserveLabel(left, top, right, sy + 4);
			if (offset == null) {
				continue;
			}
			int drawTop = top + offset;
			graphics.fill(left, drawTop, right, drawTop + 9, 0x99000000);
			int textColor = labelText(color);
			int shadowColor = labelShadow(color);
			if (!neutral && !anyReachable) {
				textColor = (textColor & 0xFFFFFF) | 0xB0000000;
			}
			graphics.text(font, label, left + 1, drawTop + 2, shadowColor, false);
			graphics.text(font, label, left, drawTop + 1, textColor, false);
			if (!label.contains(" ")) {
				stationHits.add(new StationHit(left, drawTop, right, drawTop + 9,
						java.util.List.copyOf(cluster.lineIds()), label,
						neutral || anyReachable));
			}
			labelDragHits.add(new LabelDragHit(labelKey, left, drawTop, right, drawTop + 9));
		}
	}

	/**
	 * 把站点位置投影到某条线的最近折线点上（16 格内才算）。
	 *
	 * @return {@code {x, z}}；太远或没有点时返回 {@code null}
	 */
	private static int[] nearestPointOnLine(dev.transport.net.RailLinesPayload.Entry line, int x,
			int z) {
		int bestX = x;
		int bestZ = z;
		double best = Double.MAX_VALUE;
		for (var point : line.points()) {
			double distance = Math.hypot(point.x() - x, point.z() - z);
			if (distance < best) {
				best = distance;
				bestX = point.x();
				bestZ = point.z();
			}
		}
		return best <= 16.0 ? new int[] {bestX, bestZ} : null;
	}

	/** 按 id 找另一条已加载的线路。 */
	private static dev.transport.net.RailLinesPayload.Entry findLine(String id) {
		for (var candidate : RailLineMarkers.lines()) {
			if (candidate.id().equals(id)) {
				return candidate;
			}
		}
		return null;
	}

	/**
	 * 画复线的"枕木"：两条线按序号配对，每隔几个点连一条短横线。
	 *
	 * <p>只在放大到能分开两条轨道时画（&gt;=1.5 px/格），颜色压得很淡，不抢主线。
	 */
	private static void drawTies(GuiGraphicsExtractor graphics, MapProjection.View view,
			dev.transport.net.RailLinesPayload.Entry a, dev.transport.net.RailLinesPayload.Entry b,
			int width, int height) {
		var pointsA = a.points();
		var pointsB = b.points();
		int count = Math.min(pointsA.size(), pointsB.size());
		if (count < 2) {
			return;
		}
		int step = Math.max(1, count / 12);
		for (int i = 0; i < count; i += step) {
			var pa = pointsA.get(i);
			var pb = pointsB.get(i);
			double ax = view.screenX(pa.x(), width);
			double ay = view.screenY(pa.z(), height);
			double bx = view.screenX(pb.x(), width);
			double by = view.screenY(pb.z(), height);
			if (Math.hypot(bx - ax, by - ay) > 24.0) {
				continue;
			}
			double[] clipped = clipToView(ax, ay, bx, by, width, height);
			if (clipped == null) {
				continue;
			}
			solidLine(graphics, (int) clipped[0], (int) clipped[1], (int) clipped[2], (int) clipped[3],
					1, 0x40FFFFFF);
		}
	}

	/**
	 * 标签避让：同一帧里标签不重叠。
	 *
	 * <p>先试原位，被占了就往上下各让 11px，还不行就不画这个标签（点仍然在，
	 * 放大后自然就分开了）。返回要用的 y 偏移，{@code null} 表示这帧先不画。
	 */
	private static Integer reserveLabel(int x1, int y1, int x2, int y2) {
		int[] offsets = {0, -11, 11, -22, 22};
		for (int offset : offsets) {
			int top = y1 + offset;
			int bottom = y2 + offset;
			boolean free = true;
			for (int[] rect : labelRects) {
				if (x1 < rect[2] && x2 > rect[0] && top < rect[3] && bottom > rect[1]) {
					free = false;
					break;
				}
			}
			if (free) {
				labelRects.add(new int[] {x1, top, x2, bottom});
				return offset;
			}
		}
		return null;
	}

	/** 同名、相距 8 格内的站点都算"同一个换乘站"，返回这些线路 id。 */
	private static java.util.List<String> stationLinesAt(int x, int z, String name) {
		java.util.List<String> ids = new java.util.ArrayList<>();
		for (var line : RailLineMarkers.lines()) {
			for (var station : line.stations()) {
				if (!station.name().equals(name)) {
					continue;
				}
				if (Math.abs(station.x() - x) <= 8 && Math.abs(station.z() - z) <= 8) {
					if (!ids.contains(line.id())) {
						ids.add(line.id());
					}
					break;
				}
			}
		}
		return ids;
	}

	/** 换乘站有多个候选线路时，选离玩家最近的那条（决定从哪条线发车）。 */
	private static String nearestLineFor(StationHit hit) {
		var player = net.minecraft.client.Minecraft.getInstance().player;
		if (player == null || hit.lineIds().size() <= 1) {
			return hit.lineIds().isEmpty() ? "" : hit.lineIds().get(0);
		}
		String best = hit.lineIds().get(0);
		double bestDistance = Double.MAX_VALUE;
		for (String id : hit.lineIds()) {
			for (var line : RailLineMarkers.lines()) {
				if (!line.id().equals(id)) {
					continue;
				}
				for (var point : line.points()) {
					double dx = point.x() + 0.5 - player.getX();
					double dz = point.z() + 0.5 - player.getZ();
					double distance = dx * dx + dz * dz;
					if (distance < bestDistance) {
						bestDistance = distance;
						best = id;
					}
				}
			}
		}
		return best;
	}

	/** 标签描边色：黑字配浅描边、白字配深描边（反着来会糊成一团）。 */
	private static int labelShadow(int color) {
		int r = (color >> 16) & 0xFF;
		int g = (color >> 8) & 0xFF;
		int b = color & 0xFF;
		double luminance = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
		return luminance > 0.55 ? 0xCCFFFFFF : 0xCC000000;
	}

	/**
	 * 画一个固定像素尺寸的方向箭头。
	 *
	 * @param sx 箭头中心的屏幕 x
	 * @param sy 箭头中心的屏幕 y
	 * @param angleDeg 箭头指向（度），屏幕坐标系：0 = 向右，90 = 向下（世界 +z）
	 * @param size 箭头长度（像素），调用方保证落在 8~16
	 */
	private static void railArrow(GuiGraphicsExtractor graphics, double sx, double sy, double angleDeg,
			int size, int color) {
		double rad = Math.toRadians(angleDeg);
		double dx = Math.cos(rad);
		double dy = Math.sin(rad);
		double half = size * 0.5;
		double tipX = sx + dx * half;
		double tipY = sy + dy * half;
		double backX = sx - dx * half;
		double backY = sy - dy * half;
		double wing = size * 0.42;
		double px = -dy;
		double py = dx;
		int x1 = (int) Math.round(tipX);
		int y1 = (int) Math.round(tipY);
		int x2 = (int) Math.round(backX + px * wing);
		int y2 = (int) Math.round(backY + py * wing);
		int x3 = (int) Math.round(backX - px * wing);
		int y3 = (int) Math.round(backY - py * wing);
		line(graphics, x1, y1, x2, y2, 2, color);
		line(graphics, x1, y1, x3, y3, 2, color);
		line(graphics, x2, y2, x3, y3, 2, color);
		// 实心尖头：1 像素宽的线在 4K 屏上会被抗锯齿吃掉，头部补一块。
		graphics.fill(x1 - 1, y1 - 1, x1 + 1, y1 + 1, color);
	}

	/** Colour of a drawn line passing within 3 blocks of the point, or 0. */
	private static int sketchColorNear(int bx, int bz) {
		for (var sketch : SketchMarkers.sketches()) {
			if (!SketchMarkers.inCurrentDimension(sketch)) {
				continue;
			}
			if (!showsKind(ClientConfig.get(), sketch.kind())) {
				continue;
			}
			var points = sketch.points();
			for (int i = 1; i < points.size(); i++) {
				var a = points.get(i - 1);
				var b = points.get(i);
				double dx = b.x() - a.x();
				double dz = b.z() - a.z();
				double len = dx * dx + dz * dz;
				double t = len < 1.0E-6 ? 0.0 : Math.max(0.0, Math.min(1.0,
						((bx - a.x()) * dx + (bz - a.z()) * dz) / len));
				double px = a.x() + t * dx;
				double pz = a.z() + t * dz;
				if (Math.hypot(bx - px, bz - pz) <= 3.0) {
					return sketch.color() | 0xFF000000;
				}
			}
		}
		return 0;
	}

	/** Map signs: a small sign icon plus its text when zoomed in. */
	private static String hoveredSign;
	/** Global per-frame dot budget: keeps the map responsive at extreme zoom. */
	private static int dotBudget;
	/** 闭合画线填充的每帧扫描行预算，多个面共享，避免叠很多圈时每帧把 CPU 花在填充上。 */
	private static int polygonRowBudget;

	static String hoveredSignId() {
		return hoveredSign;
	}

	private static void drawSigns(GuiGraphicsExtractor graphics, MapProjection.View view, int width,
			int height, int mouseX, int mouseY) {
		hoveredSign = null;
		var signs = SignMarkers.signs();
		if (signs.isEmpty() || !dev.transport.client.ClientConfig.get().layerSigns) {
			return;
		}
		var font = net.minecraft.client.Minecraft.getInstance().font;
		for (var sign : signs) {
			int x = (int) Math.round(view.screenX(sign.x(), width));
			int y = (int) Math.round(view.screenY(sign.z(), height));
			if (x < -16 || x > width || y < -16 || y > height) {
				continue;
			}
			int onLine = sketchColorNear(sign.x(), sign.z());
			if (onLine != 0) {
				// Sign attached to a drawn line: a larger dot in that line colour.
				graphics.fill(x - 4, y - 4, x + 5, y + 5, onLine);
				graphics.fill(x - 2, y - 2, x + 3, y + 3, 0xFF101010);
				graphics.fill(x - 1, y - 1, x + 2, y + 2, onLine);
			} else if (view.pixelsPerBlock() >= 0.25) {
				graphics.item(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.OAK_SIGN),
						x - 8, y - 20);
			} else {
				// Zoomed far out: a small dot instead of a full-size icon.
				graphics.fill(x - 2, y - 2, x + 1, y + 1, sign.color());
			}
			boolean full = view.pixelsPerBlock() >= 0.25;
			if (Math.hypot(mouseX - (full ? x : x), mouseY - (full ? y - 12 : y)) < (full ? 14 : 6)) {
				hoveredSign = sign.id();
				if (full) {
					graphics.fill(x - 9, y - 21, x + 9, y - 3, 0x40FFFFFF);
				} else {
					graphics.fill(x - 4, y - 4, x + 3, y + 3, 0x40FFFFFF);
				}
				var font2 = net.minecraft.client.Minecraft.getInstance().font;
				int cardWidth = Math.max(60, font2.width(sign.text()) + 10);
				graphics.fill(mouseX + 12, mouseY - 10, mouseX + 12 + cardWidth, mouseY + 6, 0xE0101010);
				graphics.text(font2, sign.text(), mouseX + 17, mouseY - 5, 0xFFFFFFFF, true);
			}
			// No permanent label: text is shown in the hover card only.

		}
	}

	/** Same hover card for hand-drawn lines: name + point count, no permission check. */
	private static void drawSketchHover(GuiGraphicsExtractor graphics, MapProjection.View view, int mouseX,
			int mouseY, int width, int height) {
		hoveredSketch = null;
		if (SketchMarkers.sketches().isEmpty()) {
			return;
		}
		SketchesPayload.Entry found = null;
		double best = 8.0 * 8.0;
		var sketchLayer = ClientConfig.get().lineLayer;
		double mouseWorldX = view.worldX(mouseX, width);
		double mouseWorldZ = view.worldZ(mouseY, height);
		for (SketchesPayload.Entry sketch : SketchMarkers.sketches()) {
			if (!SketchMarkers.inCurrentDimension(sketch)) {
				continue;
			}
			if (!showsKind(ClientConfig.get(), sketch.kind())) {
				// A line the current layer hides must not answer hover either.
				continue;
			}
			List<SketchesPayload.Point> points = sketch.points();
			// 闭合的面：光标在面内就算命中（面是"一整块区域"，只在边上 8px 才响应太难点了）。
			// 命中的显示效果不变——高亮仍然只描那条线，不把整个面反白。
			if (SketchGeometry.isClosedLoop(points)
					&& SketchGeometry.contains(points, mouseWorldX, mouseWorldZ)) {
				best = -1.0;
				found = sketch;
				continue;
			}
			for (int i = 1; i < points.size(); i++) {
				var a = points.get(i - 1);
				var b = points.get(i);
				double ax = view.screenX(a.x(), width);
				double az = view.screenY(a.z(), height);
				double bx = view.screenX(b.x(), width);
				double bz = view.screenY(b.z(), height);
				if (Math.max(ax, bx) < -8 || Math.min(ax, bx) > width + 8
						|| Math.max(az, bz) < -8 || Math.min(az, bz) > height + 8) {
					continue;
				}
				double closest = distanceSqToSegment(mouseX, mouseY,
						view.screenX(a.x(), width), view.screenY(a.z(), height),
						view.screenX(b.x(), width), view.screenY(b.z(), height));
				if (closest < best) {
					best = closest;
					found = sketch;
				}
			}
		}
		if (found == null) {
			return;
		}
		hoveredSketch = found.name();
		var font = net.minecraft.client.Minecraft.getInstance().font;
		String title = found.name();
		String info = found.points().size() + " 点";
		if (SketchGeometry.isClosedLoop(found.points())) {
			// 闭合面比普通画线多一个信息：它是一个区域，而不只是一条线。
			info = info + " · " + net.minecraft.network.chat.Component
					.translatable("transport.sketch.area_tag").getString();
		}
		int cardWidth = Math.max(font.width(title), font.width(info)) + 10;
		int x = mouseX + 12;
		int y = cardY(mouseY);
		graphics.fill(x, y, x + cardWidth, y + 26, 0xE0101010);
		graphics.fill(x, y, x + cardWidth, y + 1, found.color());
		graphics.text(font, title, x + 5, y + 4, 0xFFFFFFFF, true);
		graphics.text(font, info, x + 5, y + 14, 0xFFB0B0B0, true);
	}

	/** Hover card for a recorded segment: every player can read the segment name this way. */
	private static int cardY(int mouseY) {
		int y = mouseY - 10 + cardSlot;
		cardSlot += 30;
		return y;
	}

	private static void drawRouteHover(GuiGraphicsExtractor graphics, MapProjection.View view, int mouseX,
			int mouseY, int width, int height) {
		cardSlot = 0;
		if (!ClientConfig.get().layerSea) {
			return;
		}
		if (RouteMarkers.routes().isEmpty()) {
			return;
		}
		RoutesPayload.Entry found = null;
		double best = 4.0 * 4.0;
		int foundLength = 0;
		for (RoutesPayload.Entry route : RouteMarkers.routes()) {
			List<net.minecraft.core.BlockPos> points = route.points();
			if (points.size() < 2) {
				continue;
			}
			double length = 0;
			double closest = Double.MAX_VALUE;
			for (int i = 1; i < points.size(); i++) {
				var a = points.get(i - 1);
				var b = points.get(i);
				length += Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
				int x1 = (int) Math.round(view.screenX(a.getX(), width));
				int y1 = (int) Math.round(view.screenY(a.getZ(), height));
				int x2 = (int) Math.round(view.screenX(b.getX(), width));
				int y2 = (int) Math.round(view.screenY(b.getZ(), height));
				closest = Math.min(closest, distanceToSegment(mouseX, mouseY, x1, y1, x2, y2));
			}
			if (closest < best) {
				best = closest;
				found = route;
				foundLength = (int) Math.round(length);
			}
		}
		if (found == null) {
			return;
		}
		var font = net.minecraft.client.Minecraft.getInstance().font;
		String title = found.name().isEmpty() ? found.id() : found.name();
		String info = found.points().size() + " 点 · " + foundLength + " 格";
		int cardWidth = Math.max(font.width(title), font.width(info)) + 10;
		int x = mouseX + 12;
		int y = cardY(mouseY);
		graphics.fill(x, y, x + cardWidth, y + 26, 0xE0101010);
		graphics.fill(x, y, x + cardWidth, y + 1, 0x88A5D6A7);
		graphics.text(font, title, x + 5, y + 4, 0xFFFFFFFF, true);
		graphics.text(font, info, x + 5, y + 14, 0xFFB0B0B0, true);
	}

	/** Squared distance from a point to a screen-space segment. */
	private static double distanceSqToSegment(double px, double py, double x1, double y1, double x2,
			double y2) {
		double d = distanceToSegment(px, py, x1, y1, x2, y2);
		return d * d;
	}

	/** Shortest distance from a point to a screen-space segment. */
	private static double distanceToSegment(double px, double py, double x1, double y1, double x2,
			double y2) {
		double dx = x2 - x1;
		double dy = y2 - y1;
		double lengthSq = dx * dx + dy * dy;
		if (lengthSq < 1.0E-6) {
			return Math.hypot(px - x1, py - y1);
		}
		double t = Math.max(0.0, Math.min(1.0, ((px - x1) * dx + (py - y1) * dy) / lengthSq));
		return Math.hypot(px - (x1 + t * dx), py - (y1 + t * dy));
	}

	/**
	 * Waypoints: the network nodes. Drawn above the lines but below harbour markers, as a small diamond
	 * with its name once zoomed in enough for the label to fit.
	 */
	private static void drawWaypoints(GuiGraphicsExtractor graphics, MapProjection.View view,
			ClientConfig config, int width, int height, int mouseX, int mouseY) {
		if (WaypointMarkers.waypoints().isEmpty()) {
			return;
		}
		var minecraft = net.minecraft.client.Minecraft.getInstance();
		var level = minecraft.level;
		String dimension = level == null ? null : level.dimension().identifier().toString();
		int color = 0xFFE8F5E9;
		int outline = 0xFF2E7D32;
		int unconnected = 0xFF8A8A8A;
		int unconnectedBorder = 0xFF555555;
		int edgeColor = 0x88A5D6A7;
		boolean labels = view.pixelsPerBlock() >= 0.5;
		var font = minecraft.font;
		// Sea waypoints are drawn together with the sea route layer; air waypoints are not used yet and
		// stay off the map entirely.
		if (!config.layerRoutes) {
			hoveredWaypoint = null;
			return;
		}
		var layer = config.waypointLayer;

		java.util.Map<String, dev.transport.net.WaypointsPayload.Entry> byId = waypointIndex();
		for (var entry : WaypointMarkers.waypoints()) {
			if (entry.kind() == dev.transport.route.WaypointData.Kind.SEA) {
				byId.put(entry.id(), entry);
			}
		}
		// Waypoint links are sea route lines: they belong to the "actual route" layer, not to every layer.
		boolean drawSeaEdges = ClientConfig.get().layerRoutes;
		java.util.Set<String> drawnEdges = new java.util.HashSet<>();
		int edgeBudget = 400;
		for (var waypoint : byId.values()) {
			for (String neighbourId : waypoint.neighbors()) {
				String key = waypoint.id().compareTo(neighbourId) < 0
						? waypoint.id() + "|" + neighbourId : neighbourId + "|" + waypoint.id();
				if (!drawSeaEdges || !drawnEdges.add(key)) {
					continue;
				}
				var neighbour = byId.get(neighbourId);
				if (neighbour == null || !neighbour.dimension().equals(waypoint.dimension())) {
					continue;
				}
				// Air corridors read cyan, sea channels green: the two networks are never confused.
				int tint = waypoint.kind() == dev.transport.route.WaypointData.Kind.AIR
						? 0x884DD0E1 : edgeColor;
				double[] clipped = clipToView(view.screenX(waypoint.x(), width),
						view.screenY(waypoint.z(), height), view.screenX(neighbour.x(), width),
						view.screenY(neighbour.z(), height), width, height);
				if (clipped == null || edgeBudget-- <= 0) {
					continue;
				}
				dottedLine(graphics, (int) clipped[0], (int) clipped[1], (int) clipped[2],
						(int) clipped[3], tint);
			}
		}

		hoveredWaypoint = null;
		double hoverBest = 10.0 * 10.0;
		for (dev.transport.net.WaypointsPayload.Entry waypoint : byId.values()) {
			int hx = (int) Math.round(view.screenX(waypoint.x(), width));
			int hy = (int) Math.round(view.screenY(waypoint.z(), height));
			double hd = Math.hypot(mouseX - hx, mouseY - hy);
			if (hd < hoverBest) {
				hoverBest = hd;
				hoveredWaypoint = waypoint.id();
			}
		}
		for (dev.transport.net.WaypointsPayload.Entry waypoint : byId.values()) {
			if (dimension != null && !dimension.equals(waypoint.dimension())) {
				continue;
			}
			int x = (int) Math.round(view.screenX(waypoint.x(), width));
			int y = (int) Math.round(view.screenY(waypoint.z(), height));
			if (x < -14 || x > width + 14 || y < -14 || y > height + 14) {
				continue;
			}
			boolean air = waypoint.kind() == dev.transport.route.WaypointData.Kind.AIR;
			int fill = waypoint.connected() ? (air ? 0xFFE0F7FA : color) : unconnected;
			int border = waypoint.connected() ? (air ? 0xFF00838F : outline) : unconnectedBorder;
			// The node shrinks with the map (it used to stay 9px while the world shrank, so zooming out made
			// waypoints look huge). Radius follows pixels-per-block, clamped for readability.
			int s = Math.max(2, Math.min(5, (int) Math.round(view.pixelsPerBlock() * 1.5)));
			graphics.fill(x - 1, y - s - 1, x + 1, y + s + 2, border);
			graphics.fill(x - s - 1, y - 1, x + s + 2, y + 1, border);
			graphics.fill(x - 1, y - s, x + 1, y + s + 1, fill);
			graphics.fill(x - s, y - 1, x + s + 1, y + 1, fill);
			graphics.fill(x - 1, y - 1, x + 1, y + 1, border);
			if (labels && !waypoint.name().isEmpty()) {
				graphics.text(font, waypoint.name(), x + 6, y - 4,
						waypoint.connected() ? 0xFFFFFFFF : 0xFFB0B0B0, true);
			}
		}
	}

	private static void drawRoutes(GuiGraphicsExtractor graphics, MapProjection.View view, ClientConfig config,
			int width, int height, boolean schematic, int mouseX, int mouseY) {
		List<RoutesPayload.Entry> routes = RouteMarkers.routes();
		if (routes.isEmpty() || !config.layerRoutes) {
			// Recorded routes belong to the "original" layer; hide them (and their hover) when it is off.
			return;
		}
		int hash = routes.hashCode();
		if (view.cameraX() != lastCameraX || view.cameraZ() != lastCameraZ
				|| view.pixelsPerBlock() != lastZoom || hash != lastRoutesHash || schematic != lastSchematic) {
			lastCameraX = view.cameraX();
			lastCameraZ = view.cameraZ();
			lastZoom = view.pixelsPerBlock();
			lastRoutesHash = hash;
			lastSchematic = schematic;
			cachedSegments = project(routes, view, width, height, schematic);
		}
		if (cachedSegments.length == 0) {
			return;
		}
		// One style for every line: thin pale-green dots. The old blue "schematic" straight line is no
		// longer drawn at all (it was the blue line the player asked to remove).
		if (schematic) {
			return;
		}
		int color = 0x88A5D6A7;
		int lineWidth = lineWidth(view.pixelsPerBlock(), config.mapOverlayThickness);
		for (double[] seg : cachedSegments) {
			// Clipped, not just culled: zoomed far in, one segment can span tens of thousands of pixels
			// and the fill loop would walk all of it even though only the viewport slice is visible.
			double[] clipped = clipToView(seg[0], seg[1], seg[2], seg[3], width, height);
			if (clipped == null) {
				continue;
			}
			dottedLine(graphics, (int) clipped[0], (int) clipped[1], (int) clipped[2],
					(int) clipped[3], color);

		}
		int hovered = pickRoute(view, mouseX, mouseY, width, height);
		if (hovered >= 0) {
			// Hovered route is redrawn solid/bright on top so it is obvious which one the card describes.
			// Cap the work: at extreme zoom a long recording is thousands of viewport-crossing segments.
			int highlightBudget = 800;
			for (int i = 1; i < routes.get(hovered).points().size() && highlightBudget > 0; i++) {
				var a = routes.get(hovered).points().get(i - 1);
				var b = routes.get(hovered).points().get(i);
				double[] clipped = clipToView(view.screenX(a.getX(), width), view.screenY(a.getZ(), height),
						view.screenX(b.getX(), width), view.screenY(b.getZ(), height), width, height);
				if (clipped != null) {
					line(graphics, (int) clipped[0], (int) clipped[1], (int) clipped[2], (int) clipped[3],
							2, 0xFFE8F5E9);
					highlightBudget--;
				}
			}
		}
	}

	/** Index of the recorded route under the cursor, or -1. Deliberately tight (4px). */
	private static int pickRoute(MapProjection.View view, int mouseX, int mouseY, int width, int height) {
		List<RoutesPayload.Entry> routes = RouteMarkers.routes();
		int best = -1;
		double bestDistance = 4.0 * 4.0;
		for (int r = 0; r < routes.size(); r++) {
			List<net.minecraft.core.BlockPos> points = routes.get(r).points();
			for (int i = 1; i < points.size(); i++) {
				var a = points.get(i - 1);
				var b = points.get(i);
				double ax = view.screenX(a.getX(), width);
				double az = view.screenY(a.getZ(), height);
				double bx = view.screenX(b.getX(), width);
				double bz = view.screenY(b.getZ(), height);
				// Screen-space cull: a segment far outside the viewport cannot be hovered.
				if (Math.max(ax, bx) < -8 || Math.min(ax, bx) > width + 8
						|| Math.max(az, bz) < -8 || Math.min(az, bz) > height + 8) {
					continue;
				}
				double d = distanceToSegment(mouseX, mouseY, ax, az, bx, bz);
				if (d < bestDistance) {
					bestDistance = d;
					best = r;
				}
			}
		}
		return best;
	}

	/**
	 * Liang-Barsky clip of a screen-space segment against the map viewport.
	 *
	 * <p>Returns null when the segment does not intersect the visible area, otherwise the two clipped
	 * endpoints. This is what keeps the drawing cost proportional to the screen instead of to the zoom
	 * level: without it, a route leaving the map at 64 px/block produced a fill run tens of thousands of
	 * steps long.
	 */
	/**
	 * 每帧把整条线的屏幕坐标**预先算一次**存进这两个缓冲（渲染单线程，可复用）。
	 *
	 * <p>64k 点的线路如果每段都调 4 次 screenX/screenY（每个点被相邻两段用两次），
	 * 就是 25 万次乘法加法；预算一次后每帧只算一遍。
	 */
	private static double[] SCREEN_X = new double[1024];

	/** 视图签名（平移/缩放/尺寸变化时失效）：用于缓存每帧的"线路屏幕包围盒"。 */
	private static long cachedViewKey = Long.MIN_VALUE;
	/** 线路 id → 屏幕包围盒 [minX,minY,maxX,maxY]；只为"完全在屏外就跳过"服务。 */
	private static final java.util.Map<String, int[]> cachedBounds = new java.util.HashMap<>();
	/** 本帧剩余可绘制线段数：多条长线路同时显示时，防止一帧画几十万段。 */
	private static int segmentBudget;
	private static double[] SCREEN_Y = new double[1024];

	private static void ensureScreenBuffers(int size) {
		if (SCREEN_X.length < size) {
			SCREEN_X = new double[size];
			SCREEN_Y = new double[size];
		}
	}

	/** clipToView 的复用缓冲（渲染是单线程的）：避免每段线段分配 3 个 double[]。 */
	private static final double[] CLIP_RESULT = new double[4];

	private static double[] clipToView(double x1, double y1, double x2, double y2, int width,
			int height) {
		double dx = x2 - x1;
		double dy = y2 - y1;
		double low = 0.0;
		double high = 1.0;
		double[] p = {-dx, dx, -dy, dy};
		double[] q = {x1, width - x1, y1, height - y1};
		for (int i = 0; i < 4; i++) {
			if (Math.abs(p[i]) < 1.0E-9) {
				if (q[i] < 0.0) {
					return null;
				}
				continue;
			}
			double t = q[i] / p[i];
			if (p[i] < 0.0) {
				if (t > high) {
					return null;
				}
				low = Math.max(low, t);
			} else {
				if (t < low) {
					return null;
				}
				high = Math.min(high, t);
			}
		}
		CLIP_RESULT[0] = x1 + low * dx;
		CLIP_RESULT[1] = y1 + low * dy;
		CLIP_RESULT[2] = x1 + high * dx;
		CLIP_RESULT[3] = y1 + high * dy;
		return CLIP_RESULT;
	}

	/** Cached node index: rebuilt only when the payload list instance changes. */
	private static List<dev.transport.net.WaypointsPayload.Entry> waypointSource;
	private static java.util.Map<String, dev.transport.net.WaypointsPayload.Entry> waypointCache;

	private static java.util.Map<String, dev.transport.net.WaypointsPayload.Entry> waypointIndex() {
		var source = WaypointMarkers.waypoints();
		if (source != waypointSource || waypointCache == null) {
			waypointSource = source;
			java.util.Map<String, dev.transport.net.WaypointsPayload.Entry> map = new java.util.HashMap<>();
			for (var entry : source) {
				if (entry.kind() == dev.transport.route.WaypointData.Kind.SEA) {
					map.put(entry.id(), entry);
				}
			}
			waypointCache = map;
		}
		return waypointCache;
	}

	/** Per-layer visibility of the four drawn-line categories. */
	private static boolean showsKind(ClientConfig config, dev.transport.route.SketchKind kind) {
		return switch (kind) {
			case SEA -> config.layerSea;
			case AIR -> config.layerAir;
			case FOOTPATH -> config.layerFootpath;
			case RAILWAY -> config.layerRailway;
			case FREE -> config.layerFree;
		};
	}

	/** Hand-drawn lines: straight segments between the clicked points, always drawn as drawn. */
	private static void drawSketches(GuiGraphicsExtractor graphics, MapProjection.View view,
			ClientConfig config, int width, int height, dev.transport.route.SketchKind filter) {
		int lineWidth = Math.max(1, Math.min(4, (int) Math.round(config.mapOverlayThickness)));
		for (SketchesPayload.Entry sketch : SketchMarkers.sketches()) {
			// 每条画线只属于一个维度：下界画的圈不该叠在主世界的地图上。
			if (!SketchMarkers.inCurrentDimension(sketch)) {
				continue;
			}
			if (filter != null && sketch.kind() != filter) {
				continue;
			}
			if (!showsKind(config, sketch.kind())) {
				continue;
			}
			List<SketchesPayload.Point> points = sketch.points();
			boolean closedLoop = SketchGeometry.isClosedLoop(points);
			// 圈先铺底再描边：只有区划图层（FREE）的闭合画线会自动铺成面，
			// 其它画线图层只描边；不再提供单独的"闭合画线填充"开关。
			if (closedLoop && sketch.kind() == dev.transport.route.SketchKind.FREE) {
				fillPolygon(graphics, view, points, width, height,
						(sketch.color() & 0x00FFFFFF) | 0x4D000000);
			}
			for (int i = 1; i < points.size(); i++) {
				SketchesPayload.Point a = points.get(i - 1);
				SketchesPayload.Point b = points.get(i);
				double[] clipped = clipToView(view.screenX(a.x(), width), view.screenY(a.z(), height),
						view.screenX(b.x(), width), view.screenY(b.z(), height), width, height);
				if (clipped == null) {
					continue;
				}
				// Drawn lines are the picture itself: 1px steps so they read as ink, not as a dotted
				// approximation. Clipped first, so the step count follows the visible length.
				// 老段实线、新段虚线：按"第几段"逐段判断。
				// 低缩放（x0.4 一类）虚线块会密到看不清、又逐段逐点画非常慢：画面直接退化成实线。
				if (sketch.dashedAt(i) && view.pixelsPerBlock() >= 0.6) {
					// 虚线：**固定屏幕像素大小**（3px 小方块），间距按世界格数固定；
					// 放大时只是看到更多虚线块，而不是方块变大。
					dashedLineWorld(graphics, view, a.x(), a.z(), b.x(), b.z(), width, height,
							sketch.color());
					continue;
				}
			solidLine(graphics, (int) clipped[0], (int) clipped[1], (int) clipped[2],
						(int) clipped[3], lineWidth, sketch.color());
			}
			// 旧数据的圈首尾可能差几格（按港口闭合时为 0）：补最后一条边，免得"面是封的、线却缺口"。
			if (closedLoop) {
				SketchesPayload.Point head = points.get(0);
				SketchesPayload.Point tail = points.get(points.size() - 1);
				if (head.x() != tail.x() || head.z() != tail.z()) {
					double[] closing = clipToView(view.screenX(tail.x(), width),
							view.screenY(tail.z(), height), view.screenX(head.x(), width),
							view.screenY(head.z(), height), width, height);
					if (closing != null) {
						solidLine(graphics, (int) closing[0], (int) closing[1], (int) closing[2],
								(int) closing[3], lineWidth, sketch.color());
					}
				}
			}
			// 画线点（顶点小点与 Ctrl+左键 手动标记）：只在画图功能开启时显示；
			// 关闭画图后地图上只保留画线本身，不再显示这些编辑用的点。
			if (SketchPen.isEnabled()) {
				for (SketchesPayload.Point point : points) {
					int x = (int) Math.round(view.screenX(point.x(), width));
					int y = (int) Math.round(view.screenY(point.z(), height));
					if (x < -2 || x > width + 2 || y < -2 || y > height + 2) {
						continue;
					}
					graphics.fill(x - 1, y - 1, x + 2, y + 2, sketch.color());
				}
				for (SketchesPayload.Point marker : sketch.markers()) {
					int mx = (int) Math.round(view.screenX(marker.x(), width));
					int my = (int) Math.round(view.screenY(marker.z(), height));
					if (mx < -4 || mx > width + 4 || my < -4 || my > height + 4) {
						continue;
					}
					graphics.fill(mx - 2, my - 2, mx + 3, my + 3, 0xCC101010);
					graphics.fill(mx - 1, my - 1, mx + 2, my + 2, sketch.color());
				}
			}
			// 面里常驻名称：面是"这块区域"，名字不悬停也该看得见（悬停只是额外给信息卡）。
			if (closedLoop) {
				drawFaceName(graphics, view, sketch, points, width, height);
			}
		}
	}

	/**
	 * 在闭合面的中心常驻显示它的名称。
	 *
	 * <p>只在这个面于屏幕上足够大（宽 ≥ 48px、高 ≥ 22px）时才画：缩到很小时所有名字会叠成一团，
	 * 那时候看形状就够了。名称带一层深色描边，浅色面和深色面上都读得清。
	 */
	private static void drawFaceName(GuiGraphicsExtractor graphics, MapProjection.View view,
			SketchesPayload.Entry sketch, List<SketchesPayload.Point> points, int width, int height) {
		String name = sketch.name();
		if (name == null || name.isBlank()) {
			return;
		}
		double[] centre = SketchGeometry.centroid(points);
		if (centre == null) {
			return;
		}
		int cx = (int) Math.round(view.screenX(centre[0], width));
		int cy = (int) Math.round(view.screenY(centre[1], height));
		// 屏幕包围盒：太小就不画名字，避免低缩放下文字糊成一片。
		double minX = Double.MAX_VALUE;
		double maxX = -Double.MAX_VALUE;
		double minY = Double.MAX_VALUE;
		double maxY = -Double.MAX_VALUE;
		for (SketchesPayload.Point point : points) {
			double px = view.screenX(point.x(), width);
			double py = view.screenY(point.z(), height);
			minX = Math.min(minX, px);
			maxX = Math.max(maxX, px);
			minY = Math.min(minY, py);
			maxY = Math.max(maxY, py);
		}
		if (maxX - minX < 48.0 || maxY - minY < 22.0) {
			return;
		}
		if (cx < -20 || cx > width + 20 || cy < -10 || cy > height + 10) {
			return;
		}
		var font = net.minecraft.client.Minecraft.getInstance().font;
		int textWidth = font.width(name);
		int x = cx - textWidth / 2;
		int y = cy - 4;
		// 描边（四个方向偏移一格）+ 本色文字：地图底色深浅不定，纯色文字总有一半场合读不清。
		graphics.text(font, name, x + 1, y, 0xCC000000, false);
		graphics.text(font, name, x - 1, y, 0xCC000000, false);
		graphics.text(font, name, x, y + 1, 0xCC000000, false);
		graphics.text(font, name, x, y - 1, 0xCC000000, false);
		graphics.text(font, name, x, y, (sketch.color() & 0x00FFFFFF) | 0xFF000000, false);
	}

	/**
	 * 把闭合折线涂成一个面：屏幕空间偶奇规则扫描线填充，裁剪到视口。
	 *
	 * <p>成本只跟"屏幕高度 × 顶点数"有关，与缩放级别无关；再加一个每帧行数预算
	 * （{@link #polygonRowBudget}），叠很多个圈时宁可少填也不会卡住地图。
	 * 与折线一样先投影到屏幕、再按行求交点，边缘正好贴住描边，不会出现半像素毛边。
	 */
	private static void fillPolygon(GuiGraphicsExtractor graphics, MapProjection.View view,
			List<SketchesPayload.Point> points, int width, int height, int color) {
		int count = points.size();
		if (count < 3 || polygonRowBudget <= 0) {
			return;
		}
		double[] xs = new double[count];
		double[] ys = new double[count];
		double minX = Double.MAX_VALUE;
		double maxX = -Double.MAX_VALUE;
		double minY = Double.MAX_VALUE;
		double maxY = -Double.MAX_VALUE;
		for (int i = 0; i < count; i++) {
			xs[i] = view.screenX(points.get(i).x(), width);
			ys[i] = view.screenY(points.get(i).z(), height);
			minX = Math.min(minX, xs[i]);
			maxX = Math.max(maxX, xs[i]);
			minY = Math.min(minY, ys[i]);
			maxY = Math.max(maxY, ys[i]);
		}
		// 整个面在视口外：顶点可能全在屏幕外却把屏幕整个包住，所以按包围盒判断，不能按顶点判断。
		if (maxX < 0.0 || minX > width || maxY < 0.0 || minY > height) {
			return;
		}
		int yStart = Math.max(0, (int) Math.floor(minY));
		int yEnd = Math.min(height - 1, (int) Math.ceil(maxY));
		if (yEnd < yStart) {
			return;
		}
		double[] crossings = new double[count];
		for (int y = yStart; y <= yEnd; y++) {
			if (polygonRowBudget-- <= 0) {
				return;
			}
			int found = 0;
			for (int i = 0; i < count; i++) {
				int j = (i + 1) % count;
				double y1 = ys[i];
				double y2 = ys[j];
				// 只统计"跨过这条扫描线"的边；水平边不产生交点（否则会算两遍）。
				if ((y1 <= y && y2 > y) || (y2 <= y && y1 > y)) {
					double t = (y - y1) / (y2 - y1);
					crossings[found++] = xs[i] + t * (xs[j] - xs[i]);
				}
			}
			if (found < 2) {
				continue;
			}
			java.util.Arrays.sort(crossings, 0, found);
			for (int k = 0; k + 1 < found; k += 2) {
				int xa = (int) Math.round(crossings[k]);
				int xb = (int) Math.round(crossings[k + 1]);
				if (xb < 0 || xa > width) {
					continue;
				}
				xa = Math.max(0, xa);
				xb = Math.min(width, xb);
				if (xb > xa) {
					graphics.fill(xa, y, xb, y + 1, color);
				}
			}
		}
	}

	/** Projects routes into screen-space segments; called only when the camera changed. */
	private static double[][] project(List<RoutesPayload.Entry> routes, MapProjection.View view, int width,
			int height, boolean schematic) {
		java.util.List<double[]> segments = new java.util.ArrayList<>();
		for (RoutesPayload.Entry route : routes) {
			if (!"minecraft:overworld".equals(route.dimension())) {
				continue;
			}
			List<net.minecraft.core.BlockPos> points = route.points();
			if (points.size() < 2) {
				continue;
			}
			if (schematic) {
				var first = points.get(0);
				var last = points.get(points.size() - 1);
				segments.add(new double[] {
						view.screenX(first.getX(), width), view.screenY(first.getZ(), height),
						view.screenX(last.getX(), width), view.screenY(last.getZ(), height) });
				continue;
			}
			for (int i = 1; i < points.size(); i++) {
				var a = points.get(i - 1);
				var b = points.get(i);
				segments.add(new double[] {
						view.screenX(a.getX(), width), view.screenY(a.getZ(), height),
						view.screenX(b.getX(), width), view.screenY(b.getZ(), height) });
			}
		}
		return segments.toArray(new double[0][]);
	}

	/** Thickness per zoom, capped so a zoomed-in map does not get a highway. */
	private static int lineWidth(double pixelsPerBlock, double multiplier) {
		double scaled = (pixelsPerBlock * 0.45) * multiplier;
		return (int) Math.max(1.0, Math.min(4.0, Math.round(scaled)));
	}

	/** Straight run of fills with 3px steps: far fewer draw calls than one per pixel. */
	private static void line(GuiGraphicsExtractor graphics, int x1, int y1, int x2, int y2, int width,
			int color) {
		int dx = Math.abs(x2 - x1);
		int dy = Math.abs(y2 - y1);
		// 1px steps: a 3px step looked like a dotted ladder once the map was zoomed in (50x), and the
		// line is clipped to the viewport anyway, so the cost is bounded by the screen.
		// 2px steps: half the fills of per-pixel drawing, still continuous. The caller clips to the
		// viewport, so the loop is bounded by the screen, not by the zoom level.
		int steps = Math.max(1, Math.min(2048, Math.max(dx, dy) / 2));
		for (int i = 0; i <= steps; i++) {
			int x = x1 + (x2 - x1) * i / steps;
			int y = y1 + (y2 - y1) * i / steps;
			graphics.fill(x, y, x + width, y + width, color);
		}
	}

	/** One fill per pixel along the dominant axis, for hand-drawn lines that must look continuous. */
	/** Dashed stroke: 8px on, 6px off. */
	/**
	 * 世界坐标虚线：间距按世界格数固定（至少 4 格），并保证屏幕上相邻虚线块至少 6px。
	 * 低缩放时由调用方改走实线；这里每个段最多画 400 个块，避免密集虚线拖动掉帧。
	 */
	private static void dashedLineWorld(GuiGraphicsExtractor graphics, MapProjection.View view,
			double ax, double az, double bx, double bz, int width, int height, int color) {
		double worldLength = Math.hypot(bx - ax, bz - az);
		if (worldLength < 1.0E-6) {
			return;
		}
		double ppb = Math.max(0.001, view.pixelsPerBlock());
		double spacing = Math.max(4.0, 6.0 / ppb);
		int count = Math.min(400, (int) Math.round(worldLength / spacing));
		if (count <= 0) {
			count = 1;
		}
		int size = 3;
		for (int i = 0; i <= count && dotBudget > 0; i++) {
			dotBudget--;
			double t = (double) i / count;
			double sx = view.screenX(ax + (bx - ax) * t, width);
			double sy = view.screenY(az + (bz - az) * t, height);
			if (sx < -size || sx > width + size || sy < -size || sy > height + size) {
				continue;
			}
			int px = (int) Math.round(sx);
			int py = (int) Math.round(sy);
			graphics.fill(px - size / 2, py - size / 2, px + size / 2 + 1, py + size / 2 + 1, color);
		}
	}

	private static void dashedLine(GuiGraphicsExtractor graphics, int x1, int y1, int x2, int y2,
			int width, int color) {
		// Dashes are short 3x3 blocks, not nested line() runs: the nested loop used to be O(len^2) per
		// segment and froze the map at high zoom.
		int steps = Math.max(1, Math.min(1024, (int) Math.round(Math.hypot(x2 - x1, y2 - y1))));
		int size = Math.max(2, width);
		for (int i = 0; i <= steps && dotBudget > 0; i += 20) {
			dotBudget--;
			int x = x1 + (x2 - x1) * i / steps;
			int y = y1 + (y2 - y1) * i / steps;
			graphics.fill(x, y, x + size + 1, y + size + 1, color);
		}
	}

	private static void solidLine(GuiGraphicsExtractor graphics, int x1, int y1, int x2, int y2,
			int width, int color) {
		// 横/竖直线段一次 fill 画完：蛇形线路的长直段只算一条，比逐像素画快几十倍。
		int minX = Math.min(x1, x2);
		int maxX = Math.max(x1, x2);
		int minY = Math.min(y1, y2);
		int maxY = Math.max(y1, y2);
		if (maxY - minY <= 1) {
			int cy = (minY + maxY) / 2;
			graphics.fill(minX, cy, maxX + width, cy + width, color);
			return;
		}
		if (maxX - minX <= 1) {
			int cx = (minX + maxX) / 2;
			graphics.fill(cx, minY, cx + width, maxY + width, color);
			return;
		}
		int steps = Math.max(1, Math.min(4096, Math.max(Math.abs(x2 - x1), Math.abs(y2 - y1))));
		for (int i = 0; i <= steps; i++) {
			int x = x1 + (x2 - x1) * i / steps;
			int y = y1 + (y2 - y1) * i / steps;
			graphics.fill(x, y, x + width, y + width, color);
		}
	}
}
