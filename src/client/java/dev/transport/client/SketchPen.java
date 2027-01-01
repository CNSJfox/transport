package dev.transport.client;

import dev.transport.TransportMod;
import dev.transport.net.PortsPayload;
import dev.transport.net.SketchEditPayload;
import dev.transport.net.SketchPointPayload;
import dev.transport.net.SketchUndoPayload;
import dev.transport.net.SketchesPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Pen tool for Xaero's world map: click the map, place vertices, get a shared hand-drawn line.
 *
 * <p>This is the interaction half of the sketch feature. The server stores the lines and pushes them to
 * everyone ({@code SketchData} / {@code SketchesPayload}); the pen turns map clicks into vertices.
 *
 * <p>How it hangs off Xaero without a mixin: a Xaero map is an ordinary {@link Screen}, so Fabric's
 * screen events give us both halves for free -
 * <ul>
 *     <li>{@link ScreenMouseEvents#allowMouseClick} lets us swallow a left press on the map (so Xaero
 *     does not start dragging or select a waypoint);</li>
 *     <li>{@link ScreenMouseEvents#allowMouseDrag} turns that press into a pan when the mouse actually
 *     moves, so the map is not frozen while drawing;</li>
 *     <li>{@link ScreenMouseEvents#allowMouseRelease} decides "click" vs "drag";</li>
 *     <li>{@link ScreenEvents#afterExtract} draws the preview, the endpoints and the hovered line.</li>
 * </ul>
 *
 * <p>Behaviour, deliberately the same as a metro-map pen:
 * <ul>
 *     <li>left <b>click</b> - place a vertex; the first click on empty map starts a new line,</li>
 *     <li>left <b>drag</b> - pan the map (nothing is placed),</li>
 *     <li>click snaps to a harbour within {@code sketchSnapBlocks} (default 12), storing the harbour
 *     anchor; a line can pass through many harbours, the pen does not stop at them,</li>
 *     <li>click the line's first harbour again to close the loop,</li>
 *     <li><b>right click</b> ends the line,</li>
 *     <li>click an <b>endpoint</b> of an existing line to continue that line (from either end),</li>
 *     <li>hover a line and press <b>Delete</b> to remove it,</li>
 *     <li>{@code Backspace} removes the last vertex (server-side undo),</li>
 *     <li>the pen stays on, so the next click starts the next line.</li>
 * </ul>
 *
 * <p>Permission: the server only accepts vertices and edits from GMs. The client cannot know that for
 * sure on a multiplayer server (26.1 does not sync the permission set to the client), so the first
 * vertex of every line is watched for the server's echo - if no line with that name appears, the player
 * gets one clear message and the pen switches itself off instead of silently doing nothing.
 */
public final class SketchPen {
	/** How long to wait for the server to echo a new line before deciding the click was rejected. */
	private static final long ECHO_TIMEOUT_MS = 5000L;
	/** Pixel movement that turns a click into a pan. */
	private static final double DRAG_THRESHOLD_PX = 3.0;
	/** Click radius (pixels) that counts as hitting a line endpoint. */
	private static final double ENDPOINT_HIT_PX = 7.0;
	/** Click radius (pixels) that counts as hovering a line body. */
	private static final double LINE_HIT_PX = 2.5;
	/** 光标回到起点多少像素内算"收圈"（闭合成面）。 */
	private static final double CLOSE_LOOP_PX = 12.0;
	/**
	 * 收圈还要求世界距离不超过这么多格。
	 *
	 * <p>低缩放下 12 像素可能是几百格，只看屏幕距离会把"从起点旁边路过"误判成闭合；
	 * 两个条件同时满足才是真的画回了起点。
	 */
	private static final double CLOSE_LOOP_MAX_BLOCKS = 24.0;
	/** 至少三个顶点才围得出面。 */
	private static final int CLOSE_LOOP_MIN_POINTS = 3;
	private static final int CROSSHAIR = 0xC0FFFFFF;
	private static final int HUD_BACKDROP = 0xA0000000;
	private static final int HUD_TEXT = 0xFFE8E8E8;
	private static final int HIGHLIGHT = 0x70FFFFFF;

	/** Screens we already attached to; one map screen can be re-initialised several times. */
	private static final Set<Screen> HOOKED = Collections.newSetFromMap(new WeakHashMap<>());

	/** Vertices of the line being drawn, in world blocks, oldest first. */
	private static final List<int[]> POINTS = new ArrayList<>();

	private static boolean drawing;
	private static String lineName;
	private static String startPortId;

	/** Name of a freshly started line we have not seen echoed yet. */
	private static String pendingName;
	private static long pendingSince;

	/** Left press in progress: decided as a click or a pan on release. */
	private static boolean pressActive;
	private static double pressGuiX;
	private static double pressGuiY;
	private static boolean panning;
	private static double dragDistance;
	/** Screen whose "camera follows player" flag we changed, and its previous value, so we can undo it. */
	private static Screen detachedScreen;
	private static Boolean attachedBefore;

	/** 快捷键入口：绑定当前悬停的铁路线（第一段式选中，第二段式完成）。 */
	static void triggerBindShortcut() {
		var hovered = RailLineMarkers.byId(MapOverlay.hoveredRailLineId());
		if (hovered == null) {
			return;
		}
		if (pendingBindId == null) {
			pendingBindId = hovered.id();
			var player = Minecraft.getInstance().player;
			if (player != null) {
				player.sendSystemMessage(net.minecraft.network.chat.Component.literal(
						"已选中 " + hovered.displayName() + "：把鼠标移到另一条线上再按绑定键完成（Esc 取消）"));
			}
		} else if (!pendingBindId.equals(hovered.id())) {
			sendCommand("Transport drawing railline bind " + pendingBindId + " " + hovered.id());
			pendingBindId = null;
		}
	}

	/** 快捷键入口：解绑当前悬停的铁路线。 */
	static void triggerUnbindShortcut() {
		var hovered = RailLineMarkers.byId(MapOverlay.hoveredRailLineId());
		if (hovered != null && !hovered.linkOrEmpty().isEmpty()) {
			sendCommand("Transport drawing railline unbind " + hovered.id());
		}
	}

	/** 两段式绑定中"已选中的第一条线"；按 B 选中、再按 B 绑定、Esc 取消。 */
	private static String pendingBindId;

	/** Hover state, refreshed every frame, used by the Delete key and the HUD. */
	private static String hoveredLine;
	/** Suggested insert command (line, index, world coords) for the I shortcut. */
	private static boolean placingSign;
	// Vertex under the cursor, for map-side editing.
	private static String vertexLine;
	private static int vertexIndex = -1;
	private static int vertexX;
	private static int vertexZ;
	// Drag state for vertex editing.
	private static boolean draggingVertex;
	// Hover picking is O(points) per frame; cache it until the mouse actually moves.
	private static double hoverCacheX = Double.NaN;
	private static double hoverCacheY = Double.NaN;
	private static SketchesPayload.Entry hoverCacheEntry;
	private static String dragLine;
	private static int dragIndex = -1;
	/** 闭合圈首尾连在一起时，拖动其中一端要同步拖动的另一端下标；否则 -1。 */
	private static int dragIndex2 = -1;

	/** Next left click on the map places a sign instead of drawing. */
	static void beginSignPlacement() {
		placingSign = true;
	}

	private SketchPen() {
	}

	public static void register() {
		ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
			if (!MapOverlay.isXaeroMap(screen) || !HOOKED.add(screen)) {
				return;
			}
			ScreenMouseEvents.allowMouseClick(screen).register(SketchPen::allowMouseClick);
			ScreenMouseEvents.allowMouseDrag(screen).register(SketchPen::allowMouseDrag);
			ScreenMouseEvents.allowMouseRelease(screen).register(SketchPen::allowMouseRelease);
			ScreenKeyboardEvents.allowKeyPress(screen).register(SketchPen::allowKeyPress);
			ScreenEvents.remove(screen).register(removed -> reset());
		});
	}

	public static boolean isEnabled() {
		ClientConfig config = ClientConfig.get();
		// 画图模式总开关关掉时画笔不能开：地图上连按钮都没有，不该还能落点。
		return config.routeMap && config.drawTools && config.sketchPen;
	}

	/** Called by the map's pen button. Turning the pen off also ends the line in progress. */
	public static void toggle() {
		ClientConfig config = ClientConfig.get();
		config.sketchPen = !config.sketchPen;
		config.save();
		if (!config.sketchPen) {
			reset();
		}
		TransportMod.LOGGER.info("[transport-client] pen -> {}", config.sketchPen ? "on" : "off");
	}

	/** Switches the pen off (used when the whole overlay is hidden - a hidden canvas needs no pencil). */
	public static void disable() {
		ClientConfig config = ClientConfig.get();
		if (!config.sketchPen) {
			return;
		}
		config.sketchPen = false;
		config.save();
		reset();
	}

	// ---------------------------------------------------------------- input

	private static boolean allowMouseClick(Screen screen, MouseButtonEvent event) {
		// 站点名字是"可点击的导航入口"：点一下就把该站设成本次驾驶的目的站。
		// 放在最前面，且不要求画图模式（地图首先是导航工具）；拖动顶点用 Shift，所以这里排除 Shift。
		if (event.button() == 0 && !drawing && !event.hasShiftDown()
				&& !overWidget(screen, event.x(), event.y())
				&& MapOverlay.clickStationLabel(screen, event.x(), event.y())) {
			return false;
		}
		if (event.button() == 0 && !drawing && event.hasShiftDown()
				&& !overWidget(screen, event.x(), event.y())
				&& MapOverlay.startStationLabelDrag(screen, event.x(), event.y())) {
			// Shift+左键按住站点名：拖动标签（不触发导航）。
			return false;
		}
		if (!drawing && vertexLine != null && dragLine == null && event.button() == 0
				&& event.hasShiftDown()) {
			// Start dragging this vertex; the actual move is committed on release.
			draggingVertex = true;
			dragLine = vertexLine;
			dragIndex = vertexIndex;
			dragIndex2 = connectedEndpoint(vertexLine, vertexIndex);
			return false;
		}
		if (placingSign) {
			placingSign = false;
			if (event.button() == 0) {
				var signView = MapProjection.view(screen, ClientConfig.get().mapOverlayScale);
				if (signView != null) {
					int wx = (int) Math.round(signView.worldX(event.x(), screen.width));
					int wz = (int) Math.round(signView.worldZ(event.y(), screen.height));
					Minecraft.getInstance().setScreen(new TextInputScreen(screen, "告示牌文字", "",
							text -> sendCommand("Transport drawing sign addat " + wx + " " + wz + " " + text)));
				}
			}
			return false;
		}
		// Ctrl + 左键：在线路上加一个"小点标记"；点在已有标记上则删除它。
		// 放在"顶点拖动"之后，所以拖动顶点仍然优先；也不落新点。
		if (event.button() == 0 && event.hasControlDown() && isEnabled()
				&& !overWidget(screen, event.x(), event.y())) {
			var markerView = MapProjection.view(screen, ClientConfig.get().mapOverlayScale);
			if (markerView != null && toggleMarker(screen, markerView, event.x(), event.y())) {
				return false;
			}
		}
		// 右键收线：放在 isEnabled() 之前——即使画图总开关刚被关掉，手上正在画的线也要能收掉。
		if (event.button() == 1 && drawing) {
			end("right click");
			return false;
		}
		if (!isEnabled()) {
			return true;
		}
		// Buttons on the map (including our own pen toggle) must keep working.
		if (overWidget(screen, event.x(), event.y())) {
			return true;
		}
		int button = event.button();
		if (button == 1) {
			end("right click");
			return false;
		}
		if (button != 0) {
			return true;
		}
		// Left press: decide on release whether this is a vertex click or a map pan.
		pressActive = true;
		pressGuiX = event.x();
		pressGuiY = event.y();
		panning = false;
		dragDistance = 0.0;
		return false;
	}

	/**
	 * Pans the map while the left button is held and the cursor moves.
	 *
	 * <p>Uses Fabric's drag event rather than polling {@code MouseHandler.isLeftPressed()}: vanilla only
	 * updates that field when no screen is open, so polling reports "not pressed" for every screen,
	 * including the map. Dragging goes through {@code activeButton}, which is set with a screen open.
	 */
	private static boolean allowMouseDrag(Screen screen, MouseButtonEvent event, double dx, double dy) {
		if (MapOverlay.dragStationLabel(dx, dy)) {
			return false;
		}
		if (draggingVertex) {
			return false;
		}
		if (!isEnabled() || !pressActive) {
			return true;
		}
		// Consume the whole gesture: Xaero must not also pan from a press it never received.
		dragDistance += Math.abs(dx) + Math.abs(dy);
		if (!panning && dragDistance > DRAG_THRESHOLD_PX) {
			panning = true;
			// Xaero's "camera follows the player" mode rewrites the camera every frame, which would make
			// the drag look frozen. Turn it off for this map screen and put it back when the pen ends.
			if (detachedScreen == null) {
				detachedScreen = screen;
				attachedBefore = MapProjection.setAttachedCamera(screen, false);
			}
		}
		if (panning) {
			MapProjection.pan(screen, dx, dy);
		}
		return false;
	}

	private static boolean allowMouseRelease(Screen screen, MouseButtonEvent event) {
		if (event.button() == 0 && MapOverlay.endStationLabelDrag()) {
			return false;
		}
		// 右键松开也兜一次收线：某些版本里右键按下的事件到不了 allowMouseClick（被地图自己吃掉），
		// 松开这一侧通常还在。已经收过线时 drawing 为 false，不会重复触发。
		if (event.button() == 1 && drawing) {
			end("right click (release)");
			return false;
		}
		if (draggingVertex) {
			String line = dragLine;
			int index = dragIndex;
			int index2 = dragIndex2;
			int dropX = vertexX;
			int dropZ = vertexZ;
			var view = MapProjection.view(screen, ClientConfig.get().mapOverlayScale);
			if (view != null && line != null && index >= 0) {
				dropX = (int) Math.round(view.worldX(event.x(), screen.width));
				dropZ = (int) Math.round(view.worldZ(event.y(), screen.height));
			}
			draggingVertex = false;
			dragLine = null;
			dragIndex = -1;
			dragIndex2 = -1;
			if (line != null && index >= 0) {
				sendCommand("Transport drawing sketch movepoint \"" + line + "\" " + index + " " + dropX + " " + dropZ);
				// 闭合圈的首尾两个端点是连在一起的：拖动任意一端时，另一端一起移动。
				if (index2 >= 0 && index2 != index) {
					sendCommand("Transport drawing sketch movepoint \"" + line + "\" " + index2 + " "
							+ dropX + " " + dropZ);
				}
			}
			return false;
		}
		if (!isEnabled() || !pressActive) {
			return true;
		}
		pressActive = false;
		boolean wasPanning = panning;
		panning = false;
		if (wasPanning || event.button() != 0) {
			return false;
		}
		MapProjection.View view = MapProjection.view(screen, ClientConfig.get().mapOverlayScale);
		if (view != null) {
			click(screen, view, pressGuiX, pressGuiY);
		}
		return false;
	}

	private static boolean allowKeyPress(Screen screen, KeyEvent event) {
		if (!ClientConfig.get().routeMap) {
			return true;
		}
		if (drawing) {
			if (event.key() != GLFW.GLFW_KEY_BACKSPACE) {
				return true;
			}
			undo();
			return false;
		}
		// R over a waypoint opens a chat with the rename command prefilled; the server still checks the
		// permission, so this is only a convenience for editors.
		if (event.key() == GLFW.GLFW_KEY_F5) {
			MapButton.refreshScreen(screen);
			return false;
		}
		if (event.key() == GLFW.GLFW_KEY_R && !drawing && MapOverlay.hoveredSignId() != null) {
			String id = MapOverlay.hoveredSignId();
			Minecraft.getInstance().setScreen(new TextInputScreen(screen, "告示牌文字", "",
					text -> sendCommand("Transport drawing sign edit " + id + " " + text)));
			return false;
		}
		// 铁路线（三期）：悬停时 R 反向、F 改名、L 锁存/解锁、Delete 删除（仅未锁存）。
		// 这些操作全部转成既有的 /Transport drawing railline 指令，权限仍由服务端判定，
		// 客户端只负责把"按了哪个键"翻译成"执行哪条指令"。
		var railLine = RailLineMarkers.byId(MapOverlay.hoveredRailLineId());
		if (railLine != null) {
			if (event.key() == GLFW.GLFW_KEY_R) {
				sendCommand("Transport drawing railline dir " + railLine.id());
				return false;
			}
			if (event.key() == GLFW.GLFW_KEY_F) {
				String id = railLine.id();
				Minecraft.getInstance().setScreen(new TextInputScreen(screen, "铁路线名称",
						railLine.displayName(), text -> sendCommand(
								"Transport drawing railline rename " + id + " \"" + text + "\"")));
				return false;
			}
			if (event.key() == GLFW.GLFW_KEY_L) {
				sendCommand("Transport drawing railline "
						+ (railLine.locked() ? "unlock " : "lock ") + railLine.id());
				return false;
			}
			// 绑定体验：B 两段式——第一次按记下这条线，鼠标移到另一条线上再按 B 完成绑定。
			// 比手打两个 id 直观得多；U 直接解绑当前悬停的线。
			// 普通 B 被 Xaero 的"新建路径点"占用了，绑定改成 Ctrl+B（避免抢快捷键）。
			if (event.key() == GLFW.GLFW_KEY_B && event.hasControlDown()) {
				if (pendingBindId == null) {
					pendingBindId = railLine.id();
					dev.transport.TransportMod.LOGGER.info(
							"[transport-client] bind pending: {}", pendingBindId);
					if (Minecraft.getInstance().player != null) {
						Minecraft.getInstance().player.sendSystemMessage(
								net.minecraft.network.chat.Component.literal(
										"已选中 " + railLine.displayName() + "：把鼠标移到另一条线上再按 Ctrl+B 完成绑定（Esc 取消）"));
					}
				} else if (!pendingBindId.equals(railLine.id())) {
					sendCommand("Transport drawing railline bind " + pendingBindId + " " + railLine.id());
					pendingBindId = null;
				}
				return false;
			}
			if (event.key() == GLFW.GLFW_KEY_ESCAPE && pendingBindId != null) {
				pendingBindId = null;
				return false;
			}
			if (event.key() == GLFW.GLFW_KEY_U && !railLine.linkOrEmpty().isEmpty()) {
				sendCommand("Transport drawing railline unbind " + railLine.id());
				return false;
			}
			// 锁存的线路不允许删除：手册和指令层都是这个规则，这里提前挡住，免得玩家看到"删除失败"。
			if (event.key() == GLFW.GLFW_KEY_DELETE && !railLine.locked()) {
				sendCommand("Transport drawing railline delete " + railLine.id());
				return false;
			}
		}
		if (event.key() == GLFW.GLFW_KEY_R && !drawing && MapOverlay.hoveredSketchName() != null
				&& MapOverlay.hoveredWaypointId() == null) {
			String name = MapOverlay.hoveredSketchName();
			Minecraft.getInstance().setScreen(
					new net.minecraft.client.gui.screens.ChatScreen(
							"/Transport drawing sketch rename \"" + name + "\" ", true));
			return false;
		}
		if (event.key() == GLFW.GLFW_KEY_R && !drawing && MapOverlay.hoveredWaypointId() != null) {
			String id = MapOverlay.hoveredWaypointId();
			Minecraft.getInstance().setScreen(new TextInputScreen(screen, "航点名称", "",
					text -> sendCommand("Transport drawing waypoint rename " + id + " " + text)));
			return false;
		}
		// Delete removes the line under the cursor. It works with the pen off too: the map is a management
		// view as much as a drawing canvas, and requiring draw mode made deletion look broken.
		if (event.key() == GLFW.GLFW_KEY_DELETE && MapOverlay.hoveredSignId() != null) {
			sendCommand("Transport drawing sign remove " + MapOverlay.hoveredSignId());
			return false;
		}
		if (event.key() == GLFW.GLFW_KEY_DELETE && hoveredLine != null) {
			TransportMod.LOGGER.info("[transport-client] pen: delete line '{}'", hoveredLine);
			if (ClientPlayNetworking.canSend(SketchEditPayload.TYPE)) {
				ClientPlayNetworking.send(new SketchEditPayload(hoveredLine, SketchEditPayload.Action.DELETE));
			}
			hoveredLine = null;
			return false;
		}
		return true;
	}

	private static boolean overWidget(Screen screen, double mouseX, double mouseY) {
		for (AbstractWidget widget : Screens.getWidgets(screen)) {
			if (widget.visible && widget.isMouseOver(mouseX, mouseY)) {
				return true;
			}
		}
		return false;
	}

	// ---------------------------------------------------------------- drawing state

	private static void click(Screen screen, MapProjection.View view, double mouseX, double mouseY) {
		if (!drawing) {
			Endpoint endpoint = endpointAt(screen, view, mouseX, mouseY);
			if (endpoint != null) {
				continueLine(endpoint);
				return;
			}
			PortsPayload.Entry start = nearestPort(view.worldX(mouseX, screen.width),
					view.worldZ(mouseY, screen.height));
			startLine(start);
			send(vertexX(start, view.worldX(mouseX, screen.width)),
					vertexZ(start, view.worldZ(mouseY, screen.height)), false);
			return;
		}
		double worldX = view.worldX(mouseX, screen.width);
		double worldZ = view.worldZ(mouseY, screen.height);
		PortsPayload.Entry snap = nearestPort(worldX, worldZ);
		int x = vertexX(snap, worldX);
		int z = vertexZ(snap, worldZ);
		// Clicking the harbour the line started from closes the loop; other harbours are just stations on
		// the way (a metro line runs through stations - it must not end at the first one it touches).
		if (snap != null && snap.id().equals(startPortId) && POINTS.size() >= 2) {
			send(x, z, true);
			end("closed loop at " + snap.id());
			return;
		}
		// 画一圈回到起点 → 闭合。终点精确落在第一个顶点上（同一个坐标），
		// 渲染端据此判断"首尾重合 = 圈"，把圈内涂成面；服务端仍然只存点，不引入新协议。
		if (nearLoopStart(screen, view, mouseX, mouseY)) {
			int[] first = POINTS.get(0);
			send(first[0], first[1], true);
			end("closed loop at start vertex");
			return;
		}
		send(x, z, false);
	}

	/**
	 * 光标是否在"收圈"的有效位置：贴近第一个顶点（屏幕 12px 内）且世界距离不超过 24 格。
	 *
	 * <p>这是画线闭合成面的唯一入口，{@link MapOverlay} 的填充靠首尾坐标重合来识别，
	 * 所以闭合时一定要把终点写成起点的原坐标，不能只是"差不多"。
	 */
	private static boolean nearLoopStart(Screen screen, MapProjection.View view, double mouseX,
			double mouseY) {
		if (POINTS.size() < CLOSE_LOOP_MIN_POINTS) {
			return false;
		}
		int[] first = POINTS.get(0);
		double sx = view.screenX(first[0], screen.width);
		double sy = view.screenY(first[1], screen.height);
		if (Math.hypot(mouseX - sx, mouseY - sy) > CLOSE_LOOP_PX) {
			return false;
		}
		double wx = view.worldX(mouseX, screen.width);
		double wz = view.worldZ(mouseY, screen.height);
		return Math.hypot(wx - first[0], wz - first[1]) <= CLOSE_LOOP_MAX_BLOCKS;
	}

	private static int vertexX(PortsPayload.Entry snap, double worldX) {
		return snap == null ? (int) Math.round(worldX) : snap.x();
	}

	private static int vertexZ(PortsPayload.Entry snap, double worldZ) {
		return snap == null ? (int) Math.round(worldZ) : snap.z();
	}

	private static void startLine(PortsPayload.Entry start) {
		lineName = freshName(start);
		startPortId = start == null ? null : start.id();
		drawing = true;
		POINTS.clear();
		TransportMod.LOGGER.info("[transport-client] pen: start line '{}'{}", lineName,
				start == null ? "" : " at harbour " + start.id());
	}

	/** Continues an existing line from one of its endpoints. */
	private static void continueLine(Endpoint endpoint) {
		lineName = endpoint.line().name();
		POINTS.clear();
		for (SketchesPayload.Point point : endpoint.line().points()) {
			POINTS.add(new int[] {point.x(), point.z()});
		}
		if (endpoint.atStart()) {
			// Vertices are always appended to the tail; flip the stored line so the clicked end becomes it.
			Collections.reverse(POINTS);
			if (ClientPlayNetworking.canSend(SketchEditPayload.TYPE)) {
				ClientPlayNetworking.send(new SketchEditPayload(lineName, SketchEditPayload.Action.REVERSE));
			}
		}
		PortsPayload.Entry port = nearestPort(endpoint.x(), endpoint.z());
		startPortId = port == null ? null : port.id();
		drawing = true;
		TransportMod.LOGGER.info("[transport-client] pen: continue line '{}' from {}", lineName,
				endpoint.atStart() ? "start" : "end");
	}

	private static void send(int x, int z, boolean finished) {
		if (!ClientPlayNetworking.canSend(SketchPointPayload.TYPE)) {
			reject();
			return;
		}
		if (!finished && !POINTS.isEmpty()) {
			int[] last = POINTS.get(POINTS.size() - 1);
			if (last[0] == x && last[1] == z) {
				// Same block as the previous vertex: a single click must not create a zero-length segment.
				return;
			}
		}
		POINTS.add(new int[] {x, z});
		// 维度随第一个顶点上报：服务端只在建线时读它，后面的点沿用已存的维度。
		String dimension = SketchMarkers.currentDimension();
		ClientPlayNetworking.send(new SketchPointPayload(lineName, x, z, finished,
				ClientConfig.get().sketchColor, ClientConfig.get().sketchKind,
				ClientConfig.get().sketchDashed, dimension == null ? "" : dimension));
		if (pendingName == null) {
			pendingName = lineName;
			pendingSince = System.currentTimeMillis();
		}
	}

	private static void undo() {
		if (POINTS.isEmpty()) {
			return;
		}
		POINTS.remove(POINTS.size() - 1);
		if (ClientPlayNetworking.canSend(SketchUndoPayload.TYPE)) {
			ClientPlayNetworking.send(new SketchUndoPayload(lineName));
		}
		if (POINTS.isEmpty()) {
			end("undone");
		}
	}

	private static void end(String reason) {
		if (drawing) {
			TransportMod.LOGGER.info("[transport-client] pen: end line '{}' ({})", lineName, reason);
			// A single vertex is not a line: drop the orphan point instead of leaving an invisible
			// entry in the shared drawing (which would also show up in /Transport drawing sketch list).
			if (POINTS.size() == 1 && lineName != null
					&& ClientPlayNetworking.canSend(SketchUndoPayload.TYPE)) {
				ClientPlayNetworking.send(new SketchUndoPayload(lineName));
			}
		}
		drawing = false;
		lineName = null;
		startPortId = null;
		POINTS.clear();
	}

	private static void reset() {
		// Put Xaero's follow-camera setting back the way we found it.
		if (detachedScreen != null) {
			if (attachedBefore != null) {
				MapProjection.setAttachedCamera(detachedScreen, attachedBefore);
			}
			detachedScreen = null;
			attachedBefore = null;
		}
		end("map closed");
		pendingName = null;
		pressActive = false;
		panning = false;
		hoveredLine = null;
		draggingVertex = false;
		dragLine = null;
		dragIndex = -1;
		dragIndex2 = -1;
	}

	/** The server refused a vertex (or the channel is missing): say so once, then switch the pen off. */
	private static void reject() {
		Minecraft client = Minecraft.getInstance();
		if (client.player != null) {
			client.player.sendSystemMessage(Component.translatable("transport.sketch.denied"));
		}
		ClientConfig config = ClientConfig.get();
		config.sketchPen = false;
		config.save();
		reset();
	}

	/**
	 * Watches the first vertex of a new line for the server's broadcast. The client cannot check GM
	 * permission on a multiplayer server, so "no echo" is the only honest signal that the click was
	 * dropped.
	 */
	private static void checkPending() {
		if (pendingName == null) {
			return;
		}
		if (hasLine(pendingName)) {
			pendingName = null;
			return;
		}
		if (System.currentTimeMillis() - pendingSince > ECHO_TIMEOUT_MS) {
			TransportMod.LOGGER.info("[transport-client] pen: no echo for '{}', assuming no permission",
					pendingName);
			pendingName = null;
			reject();
		}
	}

	private static boolean hasLine(String name) {
		for (SketchesPayload.Entry entry : SketchMarkers.sketches()) {
			if (entry.name().equals(name) && !entry.points().isEmpty()) {
				return true;
			}
		}
		return false;
	}

	private static String freshName(PortsPayload.Entry start) {
		String base = start == null ? "line" : start.id();
		String candidate = base;
		int suffix = 2;
		while (hasLine(candidate)) {
			candidate = base + "-" + suffix++;
		}
		return candidate;
	}

	// ---------------------------------------------------------------- picking

	private static PortsPayload.Entry nearestPort(double worldX, double worldZ) {
		double radius = ClientConfig.get().sketchSnapBlocks;
		if (!(radius > 0.0)) {
			radius = 12.0;
		}
		double best = radius * radius;
		PortsPayload.Entry found = null;
		String dimension = currentDimension();
		for (PortsPayload.Entry entry : PortMarkers.all()) {
			if (dimension != null && !dimension.equals(entry.dimension())) {
				continue;
			}
			double dx = entry.x() - worldX;
			double dz = entry.z() - worldZ;
			double distance = dx * dx + dz * dz;
			if (distance <= best) {
				best = distance;
				found = entry;
			}
		}
		return found;
	}

	private static String currentDimension() {
		Minecraft client = Minecraft.getInstance();
		return client.level == null ? null : client.level.dimension().identifier().toString();
	}

	/** An endpoint of an existing line that the cursor is close to. */
	private record Endpoint(SketchesPayload.Entry line, boolean atStart, int x, int z) {
	}

	private static Endpoint endpointAt(Screen screen, MapProjection.View view, double mouseX,
			double mouseY) {
		double best = ENDPOINT_HIT_PX * ENDPOINT_HIT_PX;
		Endpoint hit = null;
		for (SketchesPayload.Entry entry : SketchMarkers.sketches()) {
			if (visible(entry) == null) {
				// A line on a hidden layer has no handles either.
				continue;
			}
			List<SketchesPayload.Point> points = entry.points();
			if (points.isEmpty()) {
				continue;
			}
			SketchesPayload.Point first = points.get(0);
			SketchesPayload.Point last = points.get(points.size() - 1);
			Endpoint candidate = closestEndpoint(screen, view, mouseX, mouseY, entry, first, last);
			if (candidate == null) {
				continue;
			}
			double screenX = view.screenX(candidate.x(), screen.width);
			double screenY = view.screenY(candidate.z(), screen.height);
			double distance = squared(screenX - mouseX, screenY - mouseY);
			if (distance < best) {
				best = distance;
				hit = candidate;
			}
		}
		return hit;
	}

	private static Endpoint closestEndpoint(Screen screen, MapProjection.View view, double mouseX,
			double mouseY, SketchesPayload.Entry entry, SketchesPayload.Point first,
			SketchesPayload.Point last) {
		double firstDistance = squared(view.screenX(first.x(), screen.width) - mouseX,
				view.screenY(first.z(), screen.height) - mouseY);
		double lastDistance = squared(view.screenX(last.x(), screen.width) - mouseX,
				view.screenY(last.z(), screen.height) - mouseY);
		if (firstDistance <= lastDistance) {
			return new Endpoint(entry, true, first.x(), first.z());
		}
		return new Endpoint(entry, false, last.x(), last.z());
	}

	/** The line body under the cursor, for the hover hint and Delete. */
	private static SketchesPayload.Entry lineAt(Screen screen, MapProjection.View view, double mouseX,
			double mouseY) {
		double best = LINE_HIT_PX * LINE_HIT_PX;
		SketchesPayload.Entry found = null;
		double worldX = view.worldX(mouseX, screen.width);
		double worldZ = view.worldZ(mouseY, screen.height);
		for (SketchesPayload.Entry entry : SketchMarkers.sketches()) {
			List<SketchesPayload.Point> points = entry.points();
			// 闭合面在面内就算命中：画笔的悬停提示和 Delete 也要跟地图悬停保持同一套判定。
			if (SketchGeometry.isClosedLoop(points) && SketchGeometry.contains(points, worldX, worldZ)) {
				best = -1.0;
				found = entry;
				continue;
			}
			for (int i = 1; i < points.size(); i++) {
				SketchesPayload.Point a = points.get(i - 1);
				SketchesPayload.Point b = points.get(i);
				double distance = segmentDistanceSquared(mouseX, mouseY,
						view.screenX(a.x(), screen.width), view.screenY(a.z(), screen.height),
						view.screenX(b.x(), screen.width), view.screenY(b.z(), screen.height));
				if (distance < best) {
					best = distance;
					found = entry;
				}
			}
		}
		return found;
	}

	/**
	 * Ctrl+左键的标记手势：离光标最近的线路上取一个吸附点，加一个点标记；若该位置已有标记则删掉。
	 *
	 * <p>标记是服务端数据（全服可见），所以这里只发 {@link dev.transport.net.SketchMarkerPayload}，
	 * 不直接改本地缓存——渲染永远以服务端下发的结果为准，避免两边各说各话。
	 *
	 * @return true 表示这次点击被标记手势消费掉了
	 */
	private static boolean toggleMarker(Screen screen, MapProjection.View view, double mouseX,
			double mouseY) {
		SketchesPayload.Entry entry = visible(lineAt(screen, view, mouseX, mouseY));
		if (entry == null) {
			return false;
		}
		double worldX = view.worldX(mouseX, screen.width);
		double worldZ = view.worldZ(mouseY, screen.height);
		double[] snapped = nearestPointOnLine(entry.points(), worldX, worldZ);
		if (snapped == null) {
			return false;
		}
		int x = (int) Math.round(snapped[0]);
		int z = (int) Math.round(snapped[1]);
		boolean remove = false;
		for (SketchesPayload.Point marker : entry.markers()) {
			if (Math.hypot(marker.x() - x, marker.z() - z) <= 6.0) {
				remove = true;
				break;
			}
		}
		if (!ClientPlayNetworking.canSend(dev.transport.net.SketchMarkerPayload.TYPE)) {
			return false;
		}
		ClientPlayNetworking.send(new dev.transport.net.SketchMarkerPayload(entry.name(), x, z, remove));
		TransportMod.LOGGER.info("[transport-client] pen: {} marker on '{}' at {},{}",
				remove ? "remove" : "add", entry.name(), x, z);
		return true;
	}

	/** 折线上离 (x,z) 最近的点（按线段投影，世界坐标）。没有线段时返回 null。 */
	private static double[] nearestPointOnLine(List<SketchesPayload.Point> points, double x, double z) {
		if (points.size() < 2) {
			return null;
		}
		double bestX = 0.0;
		double bestZ = 0.0;
		double bestDistance = Double.MAX_VALUE;
		for (int i = 1; i < points.size(); i++) {
			SketchesPayload.Point a = points.get(i - 1);
			SketchesPayload.Point b = points.get(i);
			double dx = b.x() - a.x();
			double dz = b.z() - a.z();
			double lengthSquared = dx * dx + dz * dz;
			double t = lengthSquared < 1.0E-6 ? 0.0
					: Math.max(0.0, Math.min(1.0, ((x - a.x()) * dx + (z - a.z()) * dz) / lengthSquared));
			double px = a.x() + t * dx;
			double pz = a.z() + t * dz;
			double distance = Math.hypot(x - px, z - pz);
			if (distance < bestDistance) {
				bestDistance = distance;
				bestX = px;
				bestZ = pz;
			}
		}
		return new double[] {bestX, bestZ};
	}

	private static double squared(double dx, double dy) {
		return dx * dx + dy * dy;
	}

	private static double segmentDistanceSquared(double px, double py, double x1, double y1, double x2,
			double y2) {
		double vx = x2 - x1;
		double vy = y2 - y1;
		double lengthSquared = vx * vx + vy * vy;
		double t = lengthSquared <= 1.0E-6 ? 0.0
				: Math.max(0.0, Math.min(1.0, ((px - x1) * vx + (py - y1) * vy) / lengthSquared));
		double dx = px - (x1 + vx * t);
		double dy = py - (y1 + vy * t);
		return dx * dx + dy * dy;
	}

	private static void sendCommand(String command) {
		var player = Minecraft.getInstance().player;
		if (player != null) {
			player.connection.sendCommand(command);
		}
	}

	/** A line on a hidden layer must not be hovered, highlighted, renamed or deleted. */
	/**
	 * 若拖动的是闭合圈（首尾连在一起）的起点或终点，返回另一端下标；否则 -1。
	 *
	 * <p>闭合圈是在起点上再落一个点、首尾坐标重合；老数据里首尾可能差几格（≤4 格）。
	 */
	private static int connectedEndpoint(String line, int index) {
		if (line == null) {
			return -1;
		}
		for (var entry : SketchMarkers.sketches()) {
			if (!entry.name().equals(line)) {
				continue;
			}
			var points = entry.points();
			int count = points.size();
			if (count < 3 || (index != 0 && index != count - 1)) {
				return -1;
			}
			var first = points.get(0);
			var last = points.get(count - 1);
			if (Math.hypot(last.x() - first.x(), last.z() - first.z())
					> SketchGeometry.CLOSE_GAP_BLOCKS) {
				return -1;
			}
			return index == 0 ? count - 1 : 0;
		}
		return -1;
	}

	/** Finds the closest vertex within 6px and remembers it for editing. */
	private static void pickVertex(MapProjection.View view, Screen screen, double mouseX, double mouseY) {
		vertexLine = null;
		vertexIndex = -1;
		double best = 6.0 * 6.0;
		for (var entry : SketchMarkers.sketches()) {
			if (visible(entry) == null) {
				continue;
			}
			var points = entry.points();
			for (int i = 0; i < points.size(); i++) {
				double sx = view.screenX(points.get(i).x(), screen.width);
				double sy = view.screenY(points.get(i).z(), screen.height);
				double d = (mouseX - sx) * (mouseX - sx) + (mouseY - sy) * (mouseY - sy);
				if (d < best) {
					best = d;
					vertexLine = entry.name();
					vertexIndex = i;
					vertexX = points.get(i).x();
					vertexZ = points.get(i).z();
				}
			}
		}
	}

	private static SketchesPayload.Entry visible(SketchesPayload.Entry entry) {
		if (entry == null) {
			return null;
		}
		if (!SketchMarkers.inCurrentDimension(entry)) {
			// 别的维度的画线既不能画、也不能被悬停/删除：线段终点在手柄那一层就已经被过滤，
			// 这里再保一道，避免通过其他入口（端点续画、Delete）误操作别的世界的数据。
			return null;
		}
		ClientConfig c = ClientConfig.get();
		boolean shown = switch (entry.kind()) {
			case SEA -> c.layerSea;
			case AIR -> c.layerAir;
			case FOOTPATH -> c.layerFootpath;
			case RAILWAY -> c.layerRailway;
			case FREE -> c.layerFree;
		};
		return shown ? entry : null;
	}

	// ---------------------------------------------------------------- rendering

	/** Called from {@link MapOverlay} every frame, after routes and finished lines are drawn. */
	static void render(Screen screen, GuiGraphicsExtractor graphics, MapProjection.View view, int mouseX,
			int mouseY) {
		checkPending();
		ClientConfig config = ClientConfig.get();
		if (!config.drawTools) {
			// 画图模式总开关关掉：连悬停提示和端点手柄都不画，地图上不留任何画笔痕迹。
			hoveredLine = null;
			return;
		}
		int width = screen.width;
		int height = screen.height;
		// 悬停检测保持开启（Delete 仍然可以删除），但不在画线模式下时不在左下角显示删除提示。
		SketchesPayload.Entry hovered = visible(lineAt(screen, view, mouseX, mouseY));
		hoveredLine = hovered == null ? null : hovered.name();
		if (!config.sketchPen) {
			if (hovered != null) {
				highlight(graphics, screen, view, hovered);
			}
			return;
		}
		Font font = Minecraft.getInstance().font;
		int color = currentColor();

		// Endpoints are the "handles" of a drawing: show them so continuing a line is discoverable.
		for (SketchesPayload.Entry entry : SketchMarkers.sketches()) {
			if (visible(entry) == null) {
				// A line on a hidden layer has no handles either.
				continue;
			}
			List<SketchesPayload.Point> points = entry.points();
			if (points.isEmpty()) {
				continue;
			}
			SketchesPayload.Point first = points.get(0);
			SketchesPayload.Point last = points.get(points.size() - 1);
			handle(graphics, view, screen, entry.color(), first);
			handle(graphics, view, screen, entry.color(), last);
		}

		Endpoint endpoint = endpointAt(screen, view, mouseX, mouseY);
		boolean mouseMoved = mouseX != hoverCacheX || mouseY != hoverCacheY;
		if (mouseMoved) {
			hoverCacheX = mouseX;
			hoverCacheY = mouseY;
			hoverCacheEntry = visible(endpoint == null ? lineAt(screen, view, mouseX, mouseY) : null);
			if (!draggingVertex) {
				pickVertex(view, screen, mouseX, mouseY);
			}
		}
		hovered = hoverCacheEntry;
		hoveredLine = hovered == null ? null : hovered.name();
		if (draggingVertex && dragLine != null) {
			int vx = (int) Math.round(view.screenX(vertexX, screen.width));
			int vy = (int) Math.round(view.screenY(vertexZ, screen.height));
			int steps = Math.max(1, (int) Math.hypot(mouseX - vx, mouseY - vy) / 3);
			for (int i = 0; i <= steps; i += 2) {
				int px = vx + (int) ((mouseX - vx) * i / steps);
				int py = vy + (int) ((mouseY - vy) * i / steps);
				graphics.fill(px, py, px + 2, py + 2, 0xC0FFFFFF);
			}
		}
		if (hovered != null) {
			highlight(graphics, screen, view, hovered);

		}

		double worldX = view.worldX(mouseX, width);
		double worldZ = view.worldZ(mouseY, height);
		PortsPayload.Entry snap = nearestPort(worldX, worldZ);

		// Crosshair under the cursor: without it the pen has no visible state at all.
		graphics.fill(mouseX - 6, mouseY, mouseX + 6, mouseY + 1, CROSSHAIR);
		graphics.fill(mouseX, mouseY - 6, mouseX + 1, mouseY + 6, CROSSHAIR);

		int targetX = mouseX;
		int targetY = mouseY;
		if (snap != null) {
			int sx = (int) Math.round(view.screenX(snap.x(), width));
			int sy = (int) Math.round(view.screenY(snap.z(), height));
			targetX = sx;
			targetY = sy;
			outline(graphics, sx - 9, sy - 9, 18, color);
		}

		if (drawing) {
			for (int[] point : POINTS) {
				int px = (int) Math.round(view.screenX(point[0], width));
				int py = (int) Math.round(view.screenY(point[1], height));
				graphics.fill(px - 2, py - 2, px + 3, py + 3, color);
			}
			if (!POINTS.isEmpty()) {
				int[] last = POINTS.get(POINTS.size() - 1);
				int lx = (int) Math.round(view.screenX(last[0], width));
				int ly = (int) Math.round(view.screenY(last[1], height));
				dotted(graphics, lx, ly, targetX, targetY, color);
			}
			// 回到起点：给起点套一个方框，提示"这里点一下就是一个面"，否则闭合功能没法被发现。
			boolean loopTarget = nearLoopStart(screen, view, mouseX, mouseY);
			if (loopTarget) {
				int[] first = POINTS.get(0);
				int fx = (int) Math.round(view.screenX(first[0], width));
				int fy = (int) Math.round(view.screenY(first[1], height));
				outline(graphics, fx - 10, fy - 10, 21, color);
				graphics.fill(fx - 3, fy - 3, fx + 4, fy + 4, color);
			}
			String text = Component.translatable("transport.sketch.drawing", lineName,
					String.valueOf(POINTS.size())).getString();
			if (snap != null) {
				text = text + " · " + Component.translatable("transport.sketch.snap", snap.name()).getString();
			}
			if (loopTarget) {
				text = text + " · " + Component.translatable("transport.sketch.close_loop").getString();
			}
			hud(graphics, font, height, text, color);
			return;
		}
		if (endpoint != null) {
			hud(graphics, font, height,
					Component.translatable("transport.sketch.continue", endpoint.line().name()).getString(),
					color);
			return;
		}
		if (hovered != null) {
			String text = Component.translatable("transport.sketch.hover", hovered.name()).getString()
					+ " · " + Component.translatable("transport.sketch.marker_hint").getString();
			hud(graphics, font, height, text, color);
			return;
		}
		hud(graphics, font, height, Component.translatable("transport.sketch.idle").getString(), color);
	}

	private static void handle(GuiGraphicsExtractor graphics, MapProjection.View view, Screen screen,
			int color, SketchesPayload.Point point) {
		int x = (int) Math.round(view.screenX(point.x(), screen.width));
		int y = (int) Math.round(view.screenY(point.z(), screen.height));
		graphics.fill(x - 3, y - 3, x + 4, y - 2, color);
		graphics.fill(x - 3, y + 2, x + 4, y + 3, color);
		graphics.fill(x - 3, y - 3, x - 2, y + 4, color);
		graphics.fill(x + 2, y - 3, x + 3, y + 4, color);
	}

	/** Bright, wider pass over the hovered line so Delete has an unambiguous target. */
	/**
	 * 悬停高亮：把整条线再描一遍半透明白。
	 *
	 * <p>必须**逐段裁剪到视口**再画：放大到几十像素一格时，一条线段可以是几万像素长，
	 * 不裁剪的话 `solid()` 会按整段长度跑几万次 fill，一帧就卡住——这就是"放大太多高亮会卡顿"。
	 */
	private static void highlight(GuiGraphicsExtractor graphics, Screen screen, MapProjection.View view,
			SketchesPayload.Entry entry) {
		List<SketchesPayload.Point> points = entry.points();
		for (int i = 1; i < points.size(); i++) {
			SketchesPayload.Point a = points.get(i - 1);
			SketchesPayload.Point b = points.get(i);
			double[] clipped = clipToView(view.screenX(a.x(), screen.width),
					view.screenY(a.z(), screen.height), view.screenX(b.x(), screen.width),
					view.screenY(b.z(), screen.height), screen.width, screen.height);
			if (clipped == null) {
				continue;
			}
			solid(graphics, (int) Math.round(clipped[0]), (int) Math.round(clipped[1]),
					(int) Math.round(clipped[2]), (int) Math.round(clipped[3]), HIGHLIGHT);
		}
	}

	/**
	 * Liang-Barsky：把屏幕空间线段裁到视口内，返回 {x1,y1,x2,y2}；完全不可见时返回 null。
	 *
	 * <p>与 {@link MapOverlay} 用的是同一套算法（那边是 private，这里为了不跨类暴露几何细节
	 * 单独实现一份；两边都只是几行数学，改动时请一起改）。
	 */
	private static double[] clipToView(double x1, double y1, double x2, double y2, int width,
			int height) {
		double dx = x2 - x1;
		double dy = y2 - y1;
		double[] range = {0.0, 1.0};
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
				if (t > range[1]) {
					return null;
				}
				range[0] = Math.max(range[0], t);
			} else {
				if (t < range[0]) {
					return null;
				}
				range[1] = Math.min(range[1], t);
			}
		}
		if (range[0] > range[1]) {
			return null;
		}
		return new double[] {x1 + dx * range[0], y1 + dy * range[0],
				x1 + dx * range[1], y1 + dy * range[1]};
	}

	private static int currentColor() {
		if (lineName != null) {
			for (SketchesPayload.Entry entry : SketchMarkers.sketches()) {
				if (entry.name().equals(lineName)) {
					return entry.color();
				}
			}
		}
		return ClientConfig.get().sketchColor;
	}

	private static void hud(GuiGraphicsExtractor graphics, Font font, int height, String text, int color) {
		int width = font.width(text);
		int x = 6;
		int y = height - 22;
		graphics.fill(x - 4, y - 4, x + width + 4, y + 11, HUD_BACKDROP);
		graphics.fill(x - 4, y - 4, x - 2, y + 11, color);
		graphics.text(font, text, x, y, HUD_TEXT, false);
	}

	/** Four thin edges; cheaper and crisper than drawing a rotated rectangle. */
	private static void outline(GuiGraphicsExtractor graphics, int x, int y, int size, int color) {
		graphics.fill(x, y, x + size, y + 1, color);
		graphics.fill(x, y + size - 1, x + size, y + size, color);
		graphics.fill(x, y, x + 1, y + size, color);
		graphics.fill(x + size - 1, y, x + size, y + size, color);
	}

	/** Preview segment: dots every few pixels, so it reads as "not placed yet". Samples are capped. */
	private static void dotted(GuiGraphicsExtractor graphics, int x1, int y1, int x2, int y2, int color) {
		double dx = x2 - x1;
		double dy = y2 - y1;
		double length = Math.sqrt(dx * dx + dy * dy);
		if (length < 1.0) {
			return;
		}
		double ux = dx / length;
		double uy = dy / length;
		// 放大到极限时这条预览线可能有几万像素：步长按长度放大，最多画 2048 个点。
		double stepPixels = Math.max(7.0, length / 2048.0);
		for (double t = 0.0; t < length; t += stepPixels) {
			int x = (int) Math.round(x1 + ux * t);
			int y = (int) Math.round(y1 + uy * t);
			graphics.fill(x, y, x + 2, y + 2, color);
		}
	}

	/** Solid 1px-stepped stroke, matching how the finished line is drawn. Steps are capped as a guard. */
	private static void solid(GuiGraphicsExtractor graphics, int x1, int y1, int x2, int y2, int color) {
		int steps = Math.max(1, Math.min(4096, Math.max(Math.abs(x2 - x1), Math.abs(y2 - y1))));
		for (int i = 0; i <= steps; i++) {
			int x = x1 + (x2 - x1) * i / steps;
			int y = y1 + (y2 - y1) * i / steps;
			graphics.fill(x, y, x + 4, y + 4, color);
		}
	}
}
