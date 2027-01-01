package dev.transport.client;

import dev.transport.TransportMod;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The overlay controls on Xaero's full-screen world map.
 *
 * <p>One master switch, everything else nested under it:
 * <pre>
 *   [ Route map: ON/OFF ]        ← master: ports + line layer + (if on) the controls below
 *      [ Lines: schematic/actual/drawn ]   (only when the master is on)
 *      [ Draw mode: ON/OFF ]               (only when the master is on)
 *         [ 8 colour swatches ]            (only while drawing)
 * </pre>
 *
 * <p>Deliberately implemented through vanilla {@code ScreenEvents} rather than Xaero's private API:
 * Xaero's map screen is an ordinary {@link Screen}, so Fabric lets us attach widgets to it without a
 * single reflective call. If Xaero is not installed, {@link #isXaeroMap(Screen)} never matches and
 * nothing happens; no crash, no log spam.
 */
public final class MapButton {
	/**
	 * Any Xaero screen. Matching the package prefix alone missed the case where the map ships under a
	 * different package (world map vs minimap), so the check is deliberately loose - a false positive just
	 * means an extra button on one of Xaero's menus.
	 */
	private static final String XAERO_SCREEN_PACKAGE = "xaero";

	/** Screens we have already reported, so the diagnostic log stays readable. */
	private static final java.util.Set<String> REPORTED = new java.util.HashSet<>();

	/** 把本模组的地图控件重新画在叠加层上面（线路不能盖住按钮）。 */
	static void renderAbove(Screen screen, net.minecraft.client.gui.GuiGraphicsExtractor graphics,
			int mouseX, int mouseY) {
		Row row = ROWS.get(screen);
		if (row == null) {
			return;
		}
		// F1 由 Xaero 自己处理（隐藏全部地图界面），本模组控件读取 hiddenUI 后一起隐藏。
		row.applyState();
		List<net.minecraft.client.gui.components.AbstractWidget> widgets = new java.util.ArrayList<>();
		widgets.add(row.gear());
		widgets.add(row.sign());
		widgets.add(row.overlay());
		widgets.add(row.draw());
		widgets.add(row.kind());
		widgets.addAll(row.swatches());
		widgets.addAll(row.drawOptions());
		for (var widget : widgets) {
			if (widget.visible) {
				widget.extractRenderState(graphics, mouseX, mouseY, 0.0f);
			}
		}
		// 图标也要重画：本模组的叠加层在线路画完后会盖住原先的图标，
		// 只重画按钮不重画图标就会"开了航路图按钮还在、图标却没贴图"。
		if (!hidden() && !inIcons) {
			inIcons = true;
			try {
				drawIcons(graphics, row);
			} finally {
				inIcons = false;
			}
		}
	}

	/** Widgets created for each map screen, so toggling the master switch can show/hide the rest. */
	private static final Map<Screen, Row> ROWS = new WeakHashMap<>();

	/** Panel colours: dark translucent card with a thin border. */
	private static final int PANEL_BACKDROP = 0xB0101010;
	private static final int PANEL_BORDER = 0x66FFFFFF;

	/** One screen's widget set. */
	private record Row(Button gear, Button sign, Button overlay, Button draw, Button kind,
			List<ColorSwatch> swatches, List<Button> drawOptions) {
		void applyState() {
			ClientConfig config = ClientConfig.get();
			overlay.setMessage(overlayLabel());
			draw.setMessage(penLabel());
			kind.setMessage(Component.literal(""));
			gear.setMessage(Component.literal(""));
			overlay.setMessage(Component.literal(""));
			draw.setMessage(Component.literal(""));
			kind.setMessage(Component.literal(""));
			// 画图相关按钮受设置里的「画图模式总开关」控制：关掉时地图上只留 ⚙ 和航路图切换。
			boolean tools = config.drawTools;
			// F1 收起控件时按钮也要一起隐藏：否则图标被跳过、按钮的空壳还在，看起来就像"图标丢了"。
			// ⚙ 是主开关，不跟画图模式走，但同样必须跟 F1 隐藏（实机验证时它留了个空壳）。
			gear.visible = !hidden();
			// 告示牌钉子跟"画图模式"开关走：不画线的人不需要它。
			sign.visible = !hidden() && tools && config.routeMap && config.panelOpen && config.sketchPen;
			overlay.visible = !hidden() && config.panelOpen;
			draw.visible = !hidden() && tools && config.routeMap && config.panelOpen;
			kind.setMessage(Component.literal(""));
			// 图层按钮只在画图模式下有意义，和色板一起出现。
			boolean drawing = !hidden() && tools && config.routeMap && config.panelOpen && config.sketchPen;
			kind.visible = drawing;
			if (kind.visible) {
				kind.setTooltip(net.minecraft.client.gui.components.Tooltip.create(
						Component.translatable("transport.map.layer_current", kindName())));
			}
			boolean swatchesVisible = drawing;
			for (ColorSwatch swatch : swatches) {
				swatch.visible = swatchesVisible;
			}
			boolean optionsVisible = drawing;
			for (Button option : drawOptions) {
				option.visible = optionsVisible;
			}
		}
	}

	/** 画图模式下的两个开关：顺序和 {@link #drawOptionKey(int)} 一致。 */
	private static void toggleDrawOption(int index) {
		ClientConfig config = ClientConfig.get();
		switch (index) {
			case 0 -> config.sketchSnapBlocks = config.sketchSnapBlocks > 0.0 ? 0.0 : 12.0;
			case 1 -> {
				config.sketchDashed = !config.sketchDashed;
				if (!config.sketchDashed) {
					config.dashedLines.clear();
				}
			}
			default -> {
			}
		}
		config.save();
	}

	/** 两个开关的 tooltip 文案 key（带当前状态）。 */
	private static String drawOptionKey(int index) {
		ClientConfig config = ClientConfig.get();
		boolean on = switch (index) {
			case 0 -> config.sketchSnapBlocks > 0.0;
			case 1 -> config.sketchDashed;
			default -> false;
		};
		String key = switch (index) {
			case 0 -> "transport.map.opt_snap";
			default -> "transport.map.opt_dashed";
		};
		return key + (on ? ".on" : ".off");
	}

	private MapButton() {
	}

	public static void register() {
		ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
			String className = screen.getClass().getName();
			if (className.toLowerCase(java.util.Locale.ROOT).contains("xaero") && REPORTED.add(className)) {
				// Diagnostics: knowing the real class name is what lets us place the buttons correctly.
				TransportMod.LOGGER.info("[transport] Xaero screen detected: {} -> adding route map controls",
						className);
			}
			if (!isXaeroMap(screen)) {
				return;
			}
			// 不再拦截 F1：Xaero 的世界地图自己用 F1 收起全部地图界面（GuiMap.hiddenUI），
			// 本模组的控件只是叠加层，必须跟着 Xaero 一起隐藏，而不是把按键吞掉只藏按钮。
			// Card behind the controls.
			ScreenEvents.afterBackground(screen).register(MapButton::renderPanel);
			ScreenEvents.afterExtract(screen).register((s, graphics, mouseX, mouseY, tickDelta) -> {
				Row row = ROWS.get(s);
				if (row == null) {
					return;
				}
				row.applyState();
				if (hidden() || inIcons) {
					return;
				}
				// Guard against re-entering the extraction callback while drawing item icons.
				inIcons = true;
				try {
					drawIcons(graphics, row);
				} finally {
					inIcons = false;
				}
			});

			// Xaero reads its waypoint containers when the screen is built, so markers pushed while the
			// map was closed are not picked up. Re-push on open.
			if (ClientConfig.get().routeMap) {
				PortMarkers.apply(PortMarkers.lastPayload());
			}
			build(screen, scaledWidth);
		});
	}

	/** Backdrop for the control column; its height follows the pen, which owns the lower two rows. */
	private static net.minecraft.world.item.ItemStack iconFor(dev.transport.route.SketchKind kind) {
		return new net.minecraft.world.item.ItemStack(switch (kind) {
			case SEA -> net.minecraft.world.item.Items.OAK_BOAT;
			case AIR -> net.minecraft.world.item.Items.FIREWORK_ROCKET;
			case FOOTPATH -> net.minecraft.world.item.Items.LEATHER_BOOTS;
			case RAILWAY -> net.minecraft.world.item.Items.MINECART;
			case FREE -> net.minecraft.world.item.Items.MAP;
		});
	}

	private static boolean inIcons;
	/** Xaero 的 F1 开关（GuiMap.hiddenUI）：它为 true 时整个地图界面（含本模组控件）都要隐藏。 */
	private static java.lang.reflect.Field xaeroHiddenField;
	private static boolean xaeroHiddenChecked;

	/**
	 * 地图控件的统一隐藏条件：跟随 Xaero 地图自己的 F1 开关。
	 *
	 * <p>不读 {@code options.hideGui}：那是世界 HUD 的状态，不是地图屏幕的状态；进地图时不该继承它。
	 * Xaero 是可选依赖，所以用反射读取它的公开静态字段，没有 Xaero 时恒为 false。
	 */
	static boolean hidden() {
		if (!xaeroHiddenChecked) {
			xaeroHiddenChecked = true;
			try {
				Class<?> guiMap = Class.forName("xaero.map.gui.GuiMap", false,
						MapButton.class.getClassLoader());
				xaeroHiddenField = guiMap.getField("hiddenUI");
			} catch (Throwable ignored) {
				xaeroHiddenField = null;
			}
		}
		if (xaeroHiddenField == null) {
			return false;
		}
		try {
			return xaeroHiddenField.getBoolean(null);
		} catch (Throwable ignored) {
			return false;
		}
	}

	/** Asks the server to resend every map layer; no screen rebuild needed. */
	static void refreshScreen(net.minecraft.client.gui.screens.Screen screen) {
		var connection = net.minecraft.client.Minecraft.getInstance().getConnection();
		if (connection != null) {
			connection.sendCommand("Transport system refresh");
		}
	}

	private static boolean iconLogged;

	private static void drawIcons(net.minecraft.client.gui.GuiGraphicsExtractor graphics, Row row) {
		if (!iconLogged) {
			iconLogged = true;
			dev.transport.TransportMod.LOGGER.info("[transport] drawing button icons at {},{}", row.gear().getX(), row.gear().getY());
		}
		if (row.gear().visible) {
			graphics.item(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COMMAND_BLOCK),
					row.gear().getX() + 3, row.gear().getY() + 3);
		}
		if (row.overlay().visible) {
			graphics.item(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.MAP),
					row.overlay().getX() + 3, row.overlay().getY() + 3);
		}
		if (row.draw().visible) {
			graphics.item(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.FEATHER),
					row.draw().getX() + 3, row.draw().getY() + 3);
		}
		if (row.kind().visible) {
			graphics.item(iconFor(ClientConfig.get().sketchKind),
					row.kind().getX() + 3, row.kind().getY() + 3);
		}
		if (row.sign().visible) {
			graphics.item(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.OAK_SIGN),
					row.sign().getX() + 3, row.sign().getY() + 3);
		}
		// 两个画线开关：吸附 / 虚线。
		net.minecraft.world.item.Item[] optionIcons = {
				net.minecraft.world.item.Items.LEAD,
				net.minecraft.world.item.Items.STRING};
		for (int i = 0; i < row.drawOptions().size() && i < optionIcons.length; i++) {
			var option = row.drawOptions().get(i);
			if (option.visible) {
				graphics.item(new net.minecraft.world.item.ItemStack(optionIcons[i]), option.getX() + 3,
						option.getY() + 3);
			}
		}
	}

	private static void renderPanel(Screen screen, net.minecraft.client.gui.GuiGraphicsExtractor graphics,
			int mouseX, int mouseY, float tickDelta) {
		if (!isXaeroMap(screen)) {
			return;
		}
		// 每帧先同步控件状态（包含 Xaero 的 F1 隐藏），再决定要不要画底板。
		Row current = ROWS.get(screen);
		if (current != null) {
			current.applyState();
		}
		if (hidden()) {
			return;
		}
		if (!ClientConfig.get().routeMap) {
			return;
		}
		int x = Math.max(0, screen.width - 176);
		ClientConfig config = ClientConfig.get();
		// 画图模式多两排（色板 + 四个画线开关 + 图层名称），面板跟着长高。
		int bottom = !config.panelOpen ? 36 : config.sketchPen ? 92 : 40;
		graphics.fill(x - 6, 2, x + 102, bottom, PANEL_BACKDROP);
		graphics.fill(x - 6, 2, x + 102, 3, PANEL_BORDER);
		graphics.fill(x - 6, bottom - 1, x + 102, bottom, PANEL_BORDER);
		graphics.fill(x - 6, 2, x - 5, bottom, PANEL_BORDER);
		graphics.fill(x + 101, 2, x + 102, bottom, PANEL_BORDER);
		// 画图模式下把当前图层名字写出来：只靠一个物品图标，玩家分不清现在画的是哪一层。
		if (config.sketchPen) {
			var font = net.minecraft.client.Minecraft.getInstance().font;
			String caption = Component.translatable("transport.map.layer_caption", kindName()).getString();
			graphics.text(font, caption, x + Math.max(0, (102 - font.width(caption)) / 2), 80,
					0xFFE8E8E8, false);
		}
	}

	private static void build(Screen screen, int scaledWidth) {
		ClientConfig config = ClientConfig.get();
		int x = Math.max(0, screen.width - 176);

		Button gear = Button.builder(Component.literal("⚙"), b -> {
			net.minecraft.client.Minecraft.getInstance().setScreen(
					new dev.transport.client.SettingsScreen(screen));
		}).bounds(x + 96, 8, 22, 22).tooltip(tooltip("transport.map.tip_gear")).build();

		Button overlay = Button.builder(overlayLabel(), b -> {
			boolean on = ClientConfig.get().toggleRouteMap();
			applyVisibility(on);
			row(screen).applyState();
			TransportMod.LOGGER.info("[transport] route map -> {}", on ? "on" : "off");
		}).bounds(x + 72, 8, 22, 22).tooltip(tooltip("transport.map.tip_overlay")).build();

		Button draw = Button.builder(penLabel(), b -> {
			SketchPen.toggle();
			row(screen).applyState();
		}).bounds(x + 48, 8, 22, 22).tooltip(tooltip("transport.map.tip_draw")).build();

		// Which network the next stroke belongs to. Only meaningful while the pen is on, so it appears
		// together with the swatches.
		Button kind = Button.builder(kindLabel(), b -> {
			ClientConfig c = ClientConfig.get();
			c.sketchKind = c.sketchKind.next();
			c.save();
			b.setMessage(Component.literal(""));
		}).bounds(x + 24, 8, 22, 22).build();

		Button sign = Button.builder(Component.literal(""), b -> {
			SketchPen.beginSignPlacement();
			row(screen).applyState();
		}).bounds(x, 8, 22, 22).build();

		List<ColorSwatch> swatches = new ArrayList<>();
		int[] palette = dev.transport.route.SketchData.palette();
		int size = 12;
		int gap = 1;
		for (int i = 0; i < palette.length; i++) {
			swatches.add(new ColorSwatch(x + i * (size + gap), 36, size, palette[i]));
		}

		// 画线行为两个开关：只属于画图模式，所以做成画笔打开后多出来的一排按钮。
		List<Button> options = new ArrayList<>();
		for (int i = 0; i < 2; i++) {
			int index = i;
			Button option = Button.builder(Component.literal(""), b -> {
				toggleDrawOption(index);
				b.setTooltip(tooltip(drawOptionKey(index)));
			}).bounds(x + i * 24, 54, 22, 22).build();
			option.setTooltip(tooltip(drawOptionKey(i)));
			options.add(option);
		}

		List<net.minecraft.client.gui.components.AbstractWidget> widgets = Screens.getWidgets(screen);
		widgets.add(gear);
		widgets.add(sign);
		widgets.add(overlay);
		widgets.add(draw);
		widgets.add(kind);
		widgets.addAll(swatches);
		widgets.addAll(options);

		Row row = new Row(gear, sign, overlay, draw, kind, swatches, options);
		ROWS.put(screen, row);
		row.applyState();
		config.save();
	}

	private static Row row(Screen screen) {
		Row row = ROWS.get(screen);
		if (row == null) {
			// A toggle can only be clicked on a screen we built, so this is defensive only.
			throw new IllegalStateException("route map controls missing for " + screen.getClass().getName());
		}
		return row;
	}

	private static boolean isXaeroMap(Screen screen) {
		String name = screen.getClass().getName();
		// Only the world map screen itself: attaching to every Xaero screen put the toggle on the
		// "add waypoint" dialog as well.
		return name.startsWith(XAERO_SCREEN_PACKAGE) && name.endsWith("GuiMap");
	}

	/** Master switch: names the current state. */
	private static Component overlayLabel() {
		return Component.translatable(ClientConfig.get().routeMap
				? "transport.map.overlay_on" : "transport.map.overlay_off");
	}

	/** Which layer of lines the map draws right now. */
	private static Component layerLabel() {
		return switch (ClientConfig.get().lineLayer) {
			case SCHEMATIC -> Component.translatable("transport.map.layer_schematic");
			case ACTUAL -> Component.translatable("transport.map.layer_actual");
			case SKETCH_ALL -> Component.translatable("transport.map.layer_sketch_all");
			case SKETCH_SEA -> Component.translatable("transport.map.layer_sketch_sea");
			case SKETCH_AIR -> Component.translatable("transport.map.layer_sketch_air");
			case SKETCH_FOOTPATH -> Component.translatable("transport.map.layer_footpath");
			case SKETCH_RAILWAY -> Component.translatable("transport.map.layer_railway");
			case SKETCH_FREE -> Component.translatable("transport.map.layer_free");
		};
	}

	/** Which network a newly drawn line joins. */
	private static Component kindLabel() {
		return Component.translatable(switch (ClientConfig.get().sketchKind) {
			case SEA -> "transport.map.kind_sea";
			case AIR -> "transport.map.kind_air";
			case FOOTPATH -> "transport.map.kind_footpath";
			case RAILWAY -> "transport.map.kind_railway";
			case FREE -> "transport.map.kind_free";
		});
	}

	/** 当前画线图层的名字（去掉"新线："前缀，面板和 tooltip 里用）。 */
	private static String kindName() {
		return switch (ClientConfig.get().sketchKind) {
			case SEA -> Component.translatable("transport.map.name_sea").getString();
			case AIR -> Component.translatable("transport.map.name_air").getString();
			case FOOTPATH -> Component.translatable("transport.map.name_footpath").getString();
			case RAILWAY -> Component.translatable("transport.map.name_railway").getString();
			case FREE -> Component.translatable("transport.map.name_free").getString();
		};
	}

	/** Which waypoint network the map shows. */
	private static Component waypointLabel() {
		return Component.translatable(switch (ClientConfig.get().waypointLayer) {
			case ALL -> "transport.map.waypoint_all";
			case SEA -> "transport.map.waypoint_sea";
			case AIR -> "transport.map.waypoint_air";
			case OFF -> "transport.map.waypoint_off";
		});
	}

	/** Pen tool on/off. The label names the current state, like the master switch above it. */
	private static Component penLabel() {
		return Component.translatable(SketchPen.isEnabled()
				? "transport.map.pen_on" : "transport.map.pen_off");
	}

	private static net.minecraft.client.gui.components.Tooltip tooltip(String key) {
		return net.minecraft.client.gui.components.Tooltip.create(Component.translatable(key));
	}

	/** Pushes the current state to the map bridge: either clears its containers or re-plots everything. */
	public static void applyVisibility(boolean visible) {
		if (visible) {
			PortMarkers.apply(PortMarkers.lastPayload());
			RouteMarkers.refresh();
		} else {
			SketchPen.disable();
			XaeroBridge.clearAll();
		}
	}
}
