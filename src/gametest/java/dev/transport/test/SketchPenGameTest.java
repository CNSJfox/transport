package dev.transport.test;

import dev.transport.client.SketchPen;
import dev.transport.route.SketchData;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestClientLevelContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;

/**
 * End-to-end check of the map pen tool, driven through real synthetic mouse/keyboard input.
 *
 * <p>What a command test cannot show: that clicking Xaero's map puts a vertex where the cursor points,
 * that dragging pans instead of drawing, that a finished line can be continued or deleted. The flow is
 * the one a player performs:
 * <ol>
 *     <li>open the world map (the M keybinding), press the "Pen: OFF" button,</li>
 *     <li>two clicks - two vertices, cross-checked against Xaero's own cursor block,</li>
 *     <li>Backspace - the last vertex is gone again,</li>
 *     <li>right-click - the line is finished and no longer grows,</li>
 *     <li>click the line's endpoint - the <em>same</em> line continues,</li>
 *     <li>hover the line, Delete - the line disappears,</li>
 *     <li>stand on harbour A, click, click harbour B - one line through both anchors (no forced end),</li>
 *     <li>click the first anchor again - the line is reversed so drawing continues from that end,</li>
 *     <li>drag the map - the camera moves and nothing is drawn.</li>
 * </ol>
 */
public class SketchPenGameTest implements FabricClientGameTest {
	private static final int WEST_X = -76;
	private static final int WEST_Z = -76;
	private static final int EAST_X = 76;
	private static final int EAST_Z = 76;

	@Override
	public void runTest(ClientGameTestContext context) {
		// The map screen is Xaero's, not ours: without it there is nothing to click. CI has no Xaero
		// jar, so this test reports a skip instead of failing a build it cannot possibly satisfy.
		if (!net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("xaeroworldmap")) {
			System.out.println("[transport-test] Xaero's World Map not installed - pen UI test skipped");
			return;
		}
		GameTestSupport.ensureSaveRoot(context);
		try (TestSingleplayerContext singleplayer = context.worldBuilder()
				.adjustSettings(state -> {
					state.setName("sketch-pen-test");
					state.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
					state.setAllowCommands(true);
					state.setGenerateStructures(false);
				})
				.create()) {
			TestClientLevelContext level = singleplayer.getClientLevel();
			TestServerContext server = singleplayer.getServer();
			level.waitForChunksRender();
			context.waitTicks(20);

			prepareWorld(context, server, level);

			// ---------------------------------------------------------------- open the map, turn the pen on
			openMap(context);
			// The overlay is one master switch, and the two controls live under it.
			if (!context.computeOnClient(client -> dev.transport.client.ClientConfig.get().routeMap)) {
				throw new AssertionError("the route map master switch should default to ON");
			}
			for (int i = 0; i < 5; i++) {
				// Each click is found by the button's *current* caption, so the sequence starts with the
				// layer that is showing now (SKETCH_ALL is the default).
				clickButton(context, "transport.map." + switch (i) {
					case 0 -> "layer_sketch_all";
					case 1 -> "layer_sketch_sea";
					case 2 -> "layer_sketch_air";
					case 3 -> "layer_schematic";
					default -> "layer_actual";
				});
				context.waitTicks(5);
			}
			dev.transport.client.ClientConfig.LineLayer layer = context.computeOnClient(client ->
					dev.transport.client.ClientConfig.get().lineLayer);
			System.out.println("[transport-test] layer after one full cycle -> " + layer);
			if (layer != dev.transport.client.ClientConfig.LineLayer.SKETCH_ALL) {
				throw new AssertionError("the line-layer button did not cycle back to SKETCH_ALL, got " + layer);
			}

			int[] penButton = findButton(context, "transport.map.pen_off");
			if (penButton == null) {
				throw new AssertionError("the draw-mode button is missing from the world map");
			}
			System.out.println("[transport-test] draw button at " + penButton[0] + "," + penButton[1]);
			click(context, penButton[0], penButton[1], 0);
			context.waitTicks(10);
			if (!context.computeOnClient(client -> SketchPen.isEnabled())) {
				throw new AssertionError("clicking the draw-mode button did not enable the pen");
			}

			// Colour palette appears under the draw button; pick the third swatch.
			List<int[]> swatches = colorSwatches(context);
			System.out.println("[transport-test] colour swatches -> " + swatches.size());
			if (swatches.size() != SketchData.palette().length) {
				throw new AssertionError("expected " + SketchData.palette().length + " colour swatches, got "
						+ swatches.size());
			}
			int chosen = SketchData.palette()[2];
			click(context, swatches.get(2)[0], swatches.get(2)[1], 0);
			context.waitTicks(5);
			int configured = context.computeOnClient(client ->
					dev.transport.client.ClientConfig.get().sketchColor);
			if (configured != chosen) {
				throw new AssertionError("clicking a colour swatch did not select it: "
						+ Integer.toHexString(configured) + " != " + Integer.toHexString(chosen));
			}

			int[] size = context.computeOnClient(client -> client.screen == null
					? new int[] {0, 0} : new int[] {client.screen.width, client.screen.height});
			int cx = size[0] / 2;
			int cy = size[1] / 2;
			// Click points are kept away from the map's own buttons and from Transport's control column
			// (x >= width-132, y 6..92, which now includes the colour swatches).
			int left = cx - size[0] / 4;
			int right = cx + size[0] / 8;
			int up = cy - size[1] / 6;
			int down = cy + size[1] / 4;

			// ---------------------------------------------------------------- two vertices
			click(context, left, cy, 0);
			int[] xaero = xaeroMouseBlock(context);
			context.waitTicks(5);
			click(context, right, up, 0);
			context.waitTicks(20);
			requirePenOn(context, "after two clicks");

			List<SketchData.Sketch> oneLine = sketches(server);
			System.out.println("[transport-test] after two clicks: " + describe(oneLine));
			if (oneLine.size() != 1 || oneLine.get(0).points().size() != 2) {
				throw new AssertionError("two map clicks should produce one line with 2 points, got "
						+ describe(oneLine));
			}
			if (oneLine.get(0).color() != chosen) {
				throw new AssertionError("the new line did not use the selected colour: "
						+ Integer.toHexString(oneLine.get(0).color()) + " != " + Integer.toHexString(chosen));
			}
			if (xaero != null) {
				SketchData.Point first = oneLine.get(0).points().get(0);
				if (Math.abs(first.x() - xaero[0]) > 1 || Math.abs(first.z() - xaero[1]) > 1) {
					throw new AssertionError("vertex " + first.x() + "," + first.z()
							+ " does not match Xaero's cursor block " + xaero[0] + "," + xaero[1]);
				}
				System.out.println("[transport-test] vertex matches Xaero cursor block " + xaero[0] + ","
						+ xaero[1]);
			} else {
				System.out.println("[transport-test] (Xaero cursor fields not readable, skipped cross-check)");
			}

			// ---------------------------------------------------------------- undo
			context.getInput().pressKey(GLFW.GLFW_KEY_BACKSPACE);
			context.waitTicks(10);
			System.out.println("[transport-test] after backspace: " + describe(sketches(server)));
			if (sketches(server).get(0).points().size() != 1) {
				throw new AssertionError("Backspace did not remove the last vertex");
			}
			click(context, left, down, 0);
			context.waitTicks(20);
			if (sketches(server).get(0).points().size() != 2) {
				throw new AssertionError("the second vertex was not restored after undo");
			}

			// ---------------------------------------------------------------- right-click finishes
			String lineName = sketches(server).get(0).name();
			click(context, right, down, 1);
			context.waitTicks(10);
			click(context, right, down, 0);
			context.waitTicks(20);
			System.out.println("[transport-test] after finish + stray click: " + describe(sketches(server)));
			SketchData.Sketch finished = find(sketches(server), lineName);
			if (finished == null || finished.points().size() != 2) {
				throw new AssertionError("right-click should finish the line at 2 points, got "
						+ describe(sketches(server)));
			}
			// The stray click started a second line; end it so the next phase starts clean.
			click(context, right, up, 1);
			context.waitTicks(10);

			// ---------------------------------------------------------------- continue a finished line
			// Click exactly on the line's last endpoint: the same line must grow instead of a new one.
			click(context, left, down, 0);
			context.waitTicks(15);
			click(context, right, down, 0);
			context.waitTicks(20);
			System.out.println("[transport-test] after continue from endpoint: " + describe(sketches(server)));
			SketchData.Sketch continued = find(sketches(server), lineName);
			if (continued == null || continued.points().size() != 3) {
				throw new AssertionError("clicking an endpoint should continue the same line to 3 points, got "
						+ describe(sketches(server)));
			}
			if (sketches(server).size() != 1) {
				throw new AssertionError("continuing must not create a second line, got "
						+ describe(sketches(server)));
			}
			click(context, right, up, 1);
			context.waitTicks(10);

			// ---------------------------------------------------------------- delete a line
			SketchData.Point a = continued.points().get(0);
			SketchData.Point b = continued.points().get(1);
			int[] midWorld = screenForWorld(context, size, (a.x() + b.x()) / 2.0, (a.z() + b.z()) / 2.0);
			hover(context, midWorld[0], midWorld[1]);
			context.getInput().pressKey(GLFW.GLFW_KEY_DELETE);
			context.waitTicks(20);
			System.out.println("[transport-test] after delete: " + describe(sketches(server)));
			if (!sketches(server).isEmpty()) {
				throw new AssertionError("Delete did not remove the hovered line: " + describe(sketches(server)));
			}

			// ---------------------------------------------------------------- harbour to harbour
			int[] westPoint = screenForWorld(context, size, WEST_X, WEST_Z);
			System.out.println("[transport-test] west harbour screen -> " + westPoint[0] + "," + westPoint[1]);
			click(context, westPoint[0], westPoint[1], 0);
			context.waitTicks(20);
			SketchData.Sketch west = find(sketches(server), "west");
			if (west == null || west.points().size() != 1) {
				throw new AssertionError("clicking a harbour should start a line named after it, got "
						+ describe(sketches(server)));
			}
			if (west.points().get(0).x() != WEST_X || west.points().get(0).z() != WEST_Z) {
				throw new AssertionError("the vertex did not snap onto the harbour anchor, got "
						+ west.points().get(0).x() + "," + west.points().get(0).z());
			}

			int[] eastPoint = screenForWorld(context, size, EAST_X, EAST_Z);
			System.out.println("[transport-test] east harbour screen -> " + eastPoint[0] + "," + eastPoint[1]);
			click(context, eastPoint[0], eastPoint[1], 0);
			context.waitTicks(20);
			SketchData.Sketch crossing = find(sketches(server), "west");
			System.out.println("[transport-test] after second harbour click: " + describe(sketches(server)));
			if (crossing == null || crossing.points().size() != 2) {
				throw new AssertionError("a line should run through both harbours, got "
						+ describe(sketches(server)));
			}
			SketchData.Point end = crossing.points().get(1);
			if (end.x() != EAST_X || end.z() != EAST_Z) {
				throw new AssertionError("the second harbour vertex did not snap onto its anchor, got "
						+ end.x() + "," + end.z());
			}
			// Drawings must not be ended just because a harbour was clicked: this was the "cannot keep
			// drawing" complaint. The pen stays on and the line stays open until right-click.
			requirePenOn(context, "after two harbour clicks");

			Path harbourShot = context.takeScreenshot("sketch-pen-1-harbour-line");
			System.out.println("[transport-test] screenshot harbour line -> " + harbourShot);

			click(context, westPoint[0], westPoint[1], 1);
			context.waitTicks(10);

			// ---------------------------------------------------------------- continue from the other end
			int[] westAgain = screenForWorld(context, size, WEST_X, WEST_Z);
			click(context, westAgain[0], westAgain[1], 0);
			context.waitTicks(20);
			SketchData.Sketch reversed = find(sketches(server), "west");
			System.out.println("[transport-test] after continue from start: " + describe(sketches(server)));
			if (reversed == null || reversed.points().size() != 2
					|| reversed.points().get(0).x() != EAST_X || reversed.points().get(0).z() != EAST_Z) {
				throw new AssertionError("continuing from the start endpoint should reverse the stored line, got "
						+ describe(sketches(server)));
			}
			int[] away = screenForWorld(context, size, 0, -40);
			click(context, away[0], away[1], 0);
			context.waitTicks(20);
			System.out.println("[transport-test] after extending reversed line: " + describe(sketches(server)));
			SketchData.Sketch extended = find(sketches(server), "west");
			if (extended == null || extended.points().size() != 3) {
				throw new AssertionError("the reversed line did not grow at the new end, got "
						+ describe(sketches(server)));
			}
			click(context, away[0], away[1], 1);
			context.waitTicks(10);

			// ---------------------------------------------------------------- drag pans the map
			double beforeCamera = cameraX(context);
			int linesBefore = sketches(server).size();
			System.out.println("[transport-test] window active before drag -> "
					+ context.computeOnClient(client -> client.isWindowActive()));
			drag(context, cx, down + size[1] / 12, 80, 40);
			context.waitTicks(10);
			double afterCamera = cameraX(context);
			System.out.println("[transport-test] pan cameraX " + fmt(beforeCamera) + " -> " + fmt(afterCamera));
			if (!Double.isFinite(beforeCamera) || Math.abs(afterCamera - beforeCamera) < 1.0) {
				throw new AssertionError("dragging with the pen on did not move the map (cameraX "
						+ fmt(beforeCamera) + " -> " + fmt(afterCamera) + ")");
			}
			if (sketches(server).size() != linesBefore) {
				throw new AssertionError("dragging the map placed a vertex: "
						+ describe(sketches(server)));
			}

			// ---------------------------------------------------------------- master switch nests the controls
			clickButton(context, "transport.map.overlay_on");
			context.waitTicks(10);
			boolean overlayOn = context.computeOnClient(client ->
					dev.transport.client.ClientConfig.get().routeMap);
			boolean penStillOn = context.computeOnClient(client -> SketchPen.isEnabled());
			System.out.println("[transport-test] master off -> routeMap=" + overlayOn + " pen=" + penStillOn);
			if (overlayOn) {
				throw new AssertionError("clicking the route-map switch did not turn the overlay off");
			}
			if (penStillOn) {
				throw new AssertionError("turning the overlay off must also end the pen session");
			}
			if (findButton(context, "transport.map.pen_off") != null) {
				throw new AssertionError("draw-mode button should be hidden while the overlay is off");
			}
			clickButton(context, "transport.map.overlay_off");
			context.waitTicks(10);
			if (!context.computeOnClient(client -> dev.transport.client.ClientConfig.get().routeMap)) {
				throw new AssertionError("clicking the route-map switch did not turn the overlay back on");
			}
			System.out.println("[transport-test] master switch nesting OK");

			// ---------------------------------------------------------------- client cache sees the same lines
			int serverLines = sketches(server).size();
			int clientLines = context.computeOnClient(client ->
					dev.transport.client.SketchMarkers.sketches().size());
			System.out.println("[transport-test] shared lines server=" + serverLines + " client=" + clientLines);
			if (serverLines != clientLines) {
				throw new AssertionError("client cache has " + clientLines + " lines, server has "
						+ serverLines + " - the shared layer is not in sync");
			}
			System.out.println("[transport-test] final lines: " + describe(sketches(server)));

			Path finalShot = context.takeScreenshot("sketch-pen-2-after-pan");
			System.out.println("[transport-test] screenshot after pan -> " + finalShot);

			context.setScreen(() -> null);
			context.waitTicks(10);
			System.out.println("[transport-test] SKETCH PEN CHECKS PASSED");
		}
	}

	// ---------------------------------------------------------------- world

	private void prepareWorld(ClientGameTestContext context, TestServerContext server,
			TestClientLevelContext level) {
		GameTestSupport.checkAirportGeometry(context, server);
		server.runCommand("tp @p 0 80 0 0 0");
		context.waitTicks(20);
		level.waitForChunksRender();
		server.runCommand("Transport port create west -96 60 -96 -56 80 -56 west_port");
		server.runCommand("Transport port create east 56 60 56 96 80 96 east_port");
		context.waitTicks(10);
		int ports = server.computeOnServer(minecraftServer ->
				dev.transport.port.PortManager.all(minecraftServer).size());
		System.out.println("[transport-test] pen test ports -> " + ports);
		if (ports != 2) {
			throw new AssertionError("expected 2 harbours for the pen test, got " + ports);
		}
	}

	// ---------------------------------------------------------------- input

	private void openMap(ClientGameTestContext context) {
		context.getInput().pressKey(GLFW.GLFW_KEY_M);
		context.waitTicks(40);
		String screen = context.computeOnClient(client ->
				client.screen == null ? "none" : client.screen.getClass().getName());
		System.out.println("[transport-test] world map -> " + screen);
		if (!screen.endsWith("GuiMap")) {
			throw new AssertionError("the world map did not open (screen=" + screen + ")");
		}
	}

	/** Finds a visible Transport button by its translation key and returns its centre in GUI coordinates. */
	private int[] findButton(ClientGameTestContext context, String translationKey) {
		String label = Component.translatable(translationKey).getString();
		return context.computeOnClient(client -> {
			if (client.screen == null) {
				return null;
			}
			for (AbstractWidget widget : Screens.getWidgets(client.screen)) {
				if (widget.visible && widget instanceof Button button
						&& button.getMessage().getString().equals(label)) {
					return new int[] {button.getX() + button.getWidth() / 2,
							button.getY() + button.getHeight() / 2};
				}
			}
			return null;
		});
	}

	private void clickButton(ClientGameTestContext context, String translationKey) {
		int[] point = findButton(context, translationKey);
		if (point == null) {
			throw new AssertionError("button not found or hidden: " + translationKey);
		}
		click(context, point[0], point[1], 0);
	}

	/** Centres of the visible colour swatches, in palette order. */
	private List<int[]> colorSwatches(ClientGameTestContext context) {
		return context.computeOnClient(client -> {
			List<int[]> points = new java.util.ArrayList<>();
			if (client.screen == null) {
				return points;
			}
			for (AbstractWidget widget : Screens.getWidgets(client.screen)) {
				if (widget.visible && widget.getClass().getSimpleName().equals("ColorSwatch")) {
					points.add(new int[] {widget.getX() + widget.getWidth() / 2,
							widget.getY() + widget.getHeight() / 2});
				}
			}
			return points;
		});
	}

	/** Synthesises a real mouse click at GUI coordinates (window pixels are what GLFW reports). */
	private void click(ClientGameTestContext context, int guiX, int guiY, int button) {
		double[] ratio = windowRatio(context);
		context.getInput().setCursorPos(guiX * ratio[0], guiY * ratio[1]);
		context.waitTicks(3);
		context.getInput().pressMouse(button);
		context.waitTicks(2);
		context.getInput().releaseMouse(button);
		context.waitTicks(3);
	}

	/** Moves the cursor and lets the map redraw, so hover state is up to date. */
	private void hover(ClientGameTestContext context, int guiX, int guiY) {
		double[] ratio = windowRatio(context);
		context.getInput().setCursorPos(guiX * ratio[0], guiY * ratio[1]);
		context.waitTicks(5);
	}

	/** Real drag: hold, several move events (window pixels), release. */
	private void drag(ClientGameTestContext context, int guiX, int guiY, int windowDx, int windowDy) {
		double[] ratio = windowRatio(context);
		context.getInput().setCursorPos(guiX * ratio[0], guiY * ratio[1]);
		context.waitTicks(3);
		// holdMouse, not pressMouse: pressMouse sends press+release in one call (a complete click).
		context.getInput().holdMouse(0);
		context.waitTicks(2);
		for (int i = 0; i < 4; i++) {
			context.getInput().moveCursor(windowDx / 4.0, windowDy / 4.0);
			context.waitTicks(2);
		}
		context.getInput().releaseMouse(0);
		context.waitTicks(3);
	}

	private void requirePenOn(ClientGameTestContext context, String when) {
		if (!context.computeOnClient(client -> SketchPen.isEnabled())) {
			throw new AssertionError("the pen switched itself off " + when
					+ " - did a click land on a widget, or was the echo rejected?");
		}
	}

	/**
	 * GUI position of a world coordinate, derived from Xaero's own cursor readout instead of hard-coding
	 * the zoom: probe two points, work out pixels per block, then project.
	 */
	private int[] screenForWorld(ClientGameTestContext context, int[] size, double worldX, double worldZ) {
		double leftX = size[0] * 0.25;
		double rightX = size[0] * 0.75;
		double middleY = size[1] * 0.5;
		int[] leftBlock = probeBlock(context, leftX, middleY);
		int[] rightBlock = probeBlock(context, rightX, middleY);
		int dx = rightBlock[0] - leftBlock[0];
		if (dx <= 0) {
			throw new AssertionError("could not measure the map zoom: probe blocks " + leftBlock[0] + " -> "
					+ rightBlock[0]);
		}
		double pixelsPerBlock = (rightX - leftX) / dx;
		int screenX = (int) Math.round(leftX + (worldX - leftBlock[0]) * pixelsPerBlock);
		int screenY = (int) Math.round(middleY + (worldZ - leftBlock[1]) * pixelsPerBlock);
		return new int[] {screenX, screenY};
	}

	private int[] probeBlock(ClientGameTestContext context, double guiX, double guiY) {
		double[] ratio = windowRatio(context);
		context.getInput().setCursorPos(guiX * ratio[0], guiY * ratio[1]);
		context.waitTicks(4);
		int[] block = xaeroMouseBlock(context);
		if (block == null) {
			throw new AssertionError("Xaero cursor block not readable - is the map screen still open?");
		}
		return block;
	}

	private double[] windowRatio(ClientGameTestContext context) {
		return context.computeOnClient(client -> new double[] {
				client.getWindow().getWidth() / (double) client.getWindow().getGuiScaledWidth(),
				client.getWindow().getHeight() / (double) client.getWindow().getGuiScaledHeight()});
	}

	/** Xaero's own idea of the block under the cursor, for cross-checking our projection. */
	private int[] xaeroMouseBlock(ClientGameTestContext context) {
		return context.computeOnClient(client -> {
			if (client.screen == null) {
				return null;
			}
			try {
				Field x = client.screen.getClass().getDeclaredField("mouseBlockPosX");
				Field z = client.screen.getClass().getDeclaredField("mouseBlockPosZ");
				x.setAccessible(true);
				z.setAccessible(true);
				return new int[] {x.getInt(client.screen), z.getInt(client.screen)};
			} catch (ReflectiveOperationException e) {
				return null;
			}
		});
	}

	/** The map's camera X, to prove a drag really panned instead of doing nothing. */
	private double cameraX(ClientGameTestContext context) {
		return context.computeOnClient(client -> {
			if (client.screen == null) {
				return Double.NaN;
			}
			try {
				Field field = client.screen.getClass().getDeclaredField("cameraX");
				field.setAccessible(true);
				return field.getDouble(client.screen);
			} catch (ReflectiveOperationException e) {
				return Double.NaN;
			}
		});
	}

	// ---------------------------------------------------------------- data

	private List<SketchData.Sketch> sketches(TestServerContext server) {
		return server.computeOnServer(minecraftServer -> SketchData.get(minecraftServer).sketchList());
	}

	private static SketchData.Sketch find(List<SketchData.Sketch> sketches, String name) {
		for (SketchData.Sketch sketch : sketches) {
			if (sketch.name().equals(name)) {
				return sketch;
			}
		}
		return null;
	}

	private static String describe(List<SketchData.Sketch> sketches) {
		StringBuilder out = new StringBuilder();
		for (SketchData.Sketch sketch : sketches) {
			if (!out.isEmpty()) {
				out.append(" | ");
			}
			out.append(sketch.name()).append('(').append(sketch.points().size()).append(')');
			if (!sketch.points().isEmpty()) {
				SketchData.Point first = sketch.points().get(0);
				out.append('[').append(first.x()).append(',').append(first.z()).append(']');
			}
		}
		return out.isEmpty() ? "<no lines>" : out.toString();
	}

	private static String fmt(double value) {
		return Double.isFinite(value) ? String.format("%.1f", value) : "n/a";
	}
}
