package dev.transport.client;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings screen: sectioned toggles, centred and clamped to the window, split into pages.
 *
 * <p>分页规则（0.20.0）：
 * <ul>
 *     <li><b>第 1 页 · 图层</b>：只放图层开关，按「原始图层 / 画线图层」两个分区排列；</li>
 *     <li><b>第 2 页 · 其他</b>：地图控件、画线行为、显示。</li>
 * </ul>
 * 图层多了以后一页塞不下（12 个开关 + 分组标题会顶到标题栏），分页比压缩行高更好读。
 */
public class SettingsScreen extends Screen {
	private final Screen parent;
	/** 当前页：0 = 图层，1 = 其他。 */
	private int page;

	public SettingsScreen(Screen parent) {
		this(parent, 0);
	}

	public SettingsScreen(Screen parent, int page) {
		super(net.minecraft.client.Minecraft.getInstance(),
				net.minecraft.client.Minecraft.getInstance().font, Component.translatable("transport.settings.title"));
		this.parent = parent;
		this.page = Math.max(0, Math.min(PAGE_COUNT - 1, page));
	}

	private static final int PAGE_COUNT = 2;

	private record Toggle(String label, java.util.function.Supplier<Boolean> getter,
			java.util.function.Consumer<Boolean> setter) {
	}

	private record Section(String title, List<Toggle> toggles) {
	}

	/** lang key → 当前语言的文字（切换语言后重开设置即可生效）。 */
	private static String key(String id) {
		return net.minecraft.network.chat.Component.translatable(id).getString();
	}

	/** 图层页：两个分区，和地图上的分组一一对应。 */
	private List<Section> layerSections(ClientConfig config) {
		List<Section> sections = new ArrayList<>();
		sections.add(new Section(key("transport.settings.section.raw"), List.of(
				new Toggle(key("transport.settings.layer.routes"), () -> config.layerRoutes, v -> config.layerRoutes = v),
				new Toggle(key("transport.settings.layer.rails"), () -> config.layerRails, v -> config.layerRails = v))));
		sections.add(new Section(key("transport.settings.section.sketch"), List.of(
				new Toggle(key("transport.settings.layer.sea"), () -> config.layerSea, v -> config.layerSea = v),
				new Toggle(key("transport.settings.layer.air"), () -> config.layerAir, v -> config.layerAir = v),
				new Toggle(key("transport.settings.layer.footpath"), () -> config.layerFootpath, v -> config.layerFootpath = v),
				new Toggle(key("transport.settings.layer.railway"), () -> config.layerRailway, v -> config.layerRailway = v),
				new Toggle(key("transport.settings.layer.signs"), () -> config.layerSigns, v -> config.layerSigns = v),
				new Toggle(key("transport.settings.layer.free"), () -> config.layerFree, v -> config.layerFree = v))));
		return sections;
	}

	/** 其他页：地图控件、显示。
	 *
	 * <p>画线行为（吸附/图标/闭合填充/虚线）不再放这里：它们已经是画图模式下地图上的四个按钮，
	 * 设置里重复一份只会让人分不清哪边生效。
	 */
	private List<Section> otherSections(ClientConfig config) {
		List<Section> sections = new ArrayList<>();
		sections.add(new Section(key("transport.settings.section.map"), List.of(
				new Toggle(key("transport.settings.toggle.routeMap"), () -> config.routeMap, v -> config.routeMap = v),
				// 画图模式总开关：关掉后地图上不显示任何画图按钮（画笔/类型/色板/告示牌）。
				new Toggle(key("transport.settings.toggle.drawTools"), () -> config.drawTools, v -> {
					config.drawTools = v;
					if (!v) {
						config.sketchPen = false;
					}
				}),
				new Toggle(key("transport.settings.toggle.panelOpen"), () -> config.panelOpen, v -> config.panelOpen = v))));
		sections.add(new Section(key("transport.settings.section.display"), List.of(
				new Toggle(key("transport.settings.toggle.waypointLabels"), () -> config.showWaypointLabels,
						v -> config.showWaypointLabels = v),
				new Toggle(key("transport.settings.toggle.squareStations"), () -> config.squareStations,
						v -> config.squareStations = v))));
		return sections;
	}

	@Override
	protected void init() {
		ClientConfig config = ClientConfig.get();
		List<Section> sections = page == 0 ? layerSections(config) : otherSections(config);

		int columns = width >= 420 ? 2 : 1;
		int blockWidth = Math.min(420, width - 40);
		int itemWidth = columns == 2 ? (blockWidth - 8) / 2 : blockWidth;
		int rows = 0;
		for (Section section : sections) {
			rows += 1 + (section.toggles().size() + columns - 1) / columns;
		}
		// 底部要留出一行放翻页/完成按钮。
		int reserved = 30;
		// Compress rows when the window is short so nothing overlaps the buttons.
		int step = Math.max(18, Math.min(24, (height - 70 - reserved) / Math.max(1, rows)));
		int top = Math.max(16, (height - reserved - rows * step) / 2);
		int left = (width - blockWidth) / 2;
		int y = top;

		for (Section section : sections) {
			Button header = Button.builder(Component.literal(section.title()), b -> {
			}).bounds(left, y, blockWidth, 14).build();
			header.active = false;
			addRenderableWidget(header);
			y += step;
			List<Toggle> toggles = section.toggles();
			for (int i = 0; i < toggles.size(); i++) {
				int col = i % columns;
				int row = i / columns;
				int x = left + col * (itemWidth + 8);
				Toggle toggle = toggles.get(i);
				addRenderableWidget(toggle(x, y + row * step, itemWidth, toggle.label(),
						toggle.getter(), toggle.setter()));
			}
			y += ((toggles.size() + columns - 1) / columns) * step;
		}

		// 底部一行：上一页 · 页码 · 下一页 · 完成
		int navY = Math.min(height - 28, y + 6);
		int navWidth = Math.min(blockWidth, 380);
		int navLeft = (width - navWidth) / 2;
		Button previous = Button.builder(Component.translatable("transport.settings.prev"), b -> turnPage(-1))
				.bounds(navLeft, navY, 76, 20).build();
		previous.active = page > 0;
		addRenderableWidget(previous);
		Button indicator = Button.builder(
				Component.translatable("transport.settings.page", page + 1, PAGE_COUNT), b -> {
				}).bounds(navLeft + 82, navY, navWidth - 82 - 138, 20).build();
		indicator.active = false;
		addRenderableWidget(indicator);
		Button next = Button.builder(Component.translatable("transport.settings.next"), b -> turnPage(1))
				.bounds(navLeft + navWidth - 132, navY, 76, 20).build();
		next.active = page < PAGE_COUNT - 1;
		addRenderableWidget(next);
		addRenderableWidget(Button.builder(Component.translatable("transport.ui.done"), b -> finish())
				.bounds(navLeft + navWidth - 52, navY, 52, 20).build());
	}

	/** 换页只重建控件，不换 Screen：config 存在静态实例里，重建不会丢改动。 */
	private void turnPage(int delta) {
		ClientConfig.get().save();
		page = Math.max(0, Math.min(PAGE_COUNT - 1, page + delta));
		rebuildWidgets();
	}

	private void finish() {
		var mc = net.minecraft.client.Minecraft.getInstance();
		mc.setScreen(null);
		if (!openFreshMap()) {
			parent.init(parent.width, parent.height);
			mc.setScreen(parent);
		}
	}

	/** Reopens the map so Xaero rebuilds its cached layer state. */
	private static boolean openFreshMap() {
		try {
			Class<?> type = Class.forName("xaero.map.gui.GuiMap");
			var mc = net.minecraft.client.Minecraft.getInstance();
			for (Class<?>[] args : new Class<?>[][] {{net.minecraft.client.gui.screens.Screen.class}, {}}) {
				try {
					var ctor = type.getDeclaredConstructor(args);
					ctor.setAccessible(true);
					Object screen = args.length == 1 ? ctor.newInstance((Object) null) : ctor.newInstance();
					mc.setScreen((net.minecraft.client.gui.screens.Screen) screen);
					return true;
				} catch (NoSuchMethodException ignored) {
					// try the next signature
				}
			}
		} catch (Throwable error) {
			dev.transport.TransportMod.LOGGER.warn("[transport-client] fresh map screen failed: {}", error.toString());
		}
		return false;
	}

	private Button toggle(int x, int y, int w, String label, java.util.function.Supplier<Boolean> getter,
			java.util.function.Consumer<Boolean> setter) {
		return Button.builder(text(label, getter.get()), b -> {
			setter.accept(!getter.get());
			ClientConfig.get().save();
			b.setMessage(text(label, getter.get()));
		}).bounds(x, y, w, 20).build();
	}

	private static Component text(String label, boolean on) {
		// 开/关也走翻译键：英文客户端显示 ON/OFF，中文客户端显示 开/关。
		return Component.translatable("transport.ui.toggle", label,
				Component.translatable(on ? "transport.ui.on" : "transport.ui.off"));
	}
}
