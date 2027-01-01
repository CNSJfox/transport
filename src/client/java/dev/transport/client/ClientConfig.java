package dev.transport.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Small client-side settings file: {@code config/transport-client.json}.
 *
 * <p>Kept separate from the server config on purpose - whether you want the route overlay on your own
 * map, and what colour you draw in, is a personal preference, not a server policy.
 */
public final class ClientConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path PATH = FabricLoader.getInstance().getConfigDir().resolve("transport-client.json");

	/** Whether the icon panel is expanded (gear button toggles it). */
	public boolean panelOpen = true;
	/** Draw waypoint name labels on the map. */
	public boolean showWaypointLabels = true;
	/** Draw hand-drawn lines dashed instead of solid. */
	public boolean sketchDashed = false;
	/** 站点皮肤：false = 原版圆形，true = 正方形款。 */
	public boolean squareStations = false;
	/** 站点名字标签的手动偏移（Shift+左键拖动）：key = 维度|站名|x|z → {dx, dy}。 */
	public java.util.Map<String, int[]> stationLabelOffsets = new java.util.HashMap<>();

	/** Names of lines drawn while the dashed option was on; they stay dashed, older lines stay solid. */
	public java.util.List<String> dashedLines = new java.util.ArrayList<>();

	// ---- 图层：两个分区 ----
	// 「原始图层」= 服务端算出来的基础数据（航线、铁轨）；
	// 「画线图层」= 玩家手绘的线（按 kind 分 5 类）+ 告示牌。

	/** 原始图层 · 航线：录制航线、航点连线（原「原始图层」开关）。 */
	public boolean layerRoutes = true;
	/** 原始图层 · 铁轨：服务端扫描出的铁路线（RailLineData，带方向箭头）。 */
	public boolean layerRails = true;

	/** 旧版「原始图层」开关，只用于迁移到 {@link #layerRoutes}；写成 null 就不会再被保存。 */
	@Deprecated
	@com.google.gson.annotations.SerializedName("layerRaw")
	public Boolean legacyRawLayer;

	/** 画线图层 · 海港航线。 */
	public boolean layerSea = true;
	/** 画线图层 · 空港航线。 */
	public boolean layerAir = true;
	/** 画线图层 · 人行道。 */
	public boolean layerFootpath = true;
	/** 画线图层 · 铁路（手绘的铁路线，区别于服务端扫描的「铁轨图层」）。 */
	public boolean layerRailway = true;
	/** 画线图层 · 区划：不属于任何交通网络的手绘（区域、标注、规划草图）。 */
	public boolean layerFree = true;
	/** 画线图层 · 告示牌图钉。 */
	public boolean layerSigns = true;

	/**
	 * 画图模式总开关。
	 *
	 * <p><b>默认关闭</b>：地图首先是导航工具，右上角默认只留「设置」和「航路图」两个按钮。
	 * 需要画线时在设置第 2 页打开它，画笔、类型、色板、告示牌钉子才会出现，画笔也才能启用。
	 */
	public boolean drawTools = false;

	/**
	 * 铁路线方向箭头从多少"像素/格"开始显示。
	 *
	 * <p>默认 2.0：缩到全景（<2 px/格）时不画箭头——那时 32 格只有几十像素，箭头会挤成一排白点，
	 * 反而看不清线路；放大到能分辨单根轨道时才显示。想更严格（例如只在最大放大下显示）把它调到
	 * 10 以上，想一直显示就改成 0.1。改的是 {@code config/transport-client.json}。
	 */
	public double railArrowMinZoom = 2.0;

	/**
	 * 双向绑定的两条线从多少"像素/格"以下合并成一条画。
	 *
	 * <p>默认 1.0：缩到比"看得清单根轨道"更小的时候，复线的两条平行轨会挤在一起，
	 * 这时只画一条（谁的 id 小画谁），维持"一条线路"的观感。放大到 1 px/格以上就各画各的。
	 * 以前写死在 0.25，等于只有缩到极小才生效，所以玩家感觉"绑定没作用"。
	 */
	public double railMergeZoom = 1.0;

	/** Smooth server position updates for the ridden boat instead of snapping. */
	public boolean smoothVehicle = true;
	/** Separate switches inside the sea layer: waypoint nodes, waypoint links, recorded routes. */
	public boolean layerWaypoints = true;
	public boolean layerSeaEdges = true;
	public boolean layerActualRoutes = true;

	/** Master switch for the whole overlay on the world map ("航路图"). */
	public boolean routeMap = true;

	/** What the overlay draws: recorded routes (schematic or as sailed) or hand-drawn lines. */
	public enum LineLayer {
		SCHEMATIC,
		ACTUAL,
		/** Every hand-drawn line. */
		SKETCH_ALL,
		/** Only lines drawn for the sea channel network. */
		SKETCH_SEA,
		/** Only lines drawn for the airport network. */
		SKETCH_AIR,
		/** Only footpaths. */
		SKETCH_FOOTPATH,
		/** Only railways. */
		SKETCH_RAILWAY,
		/** Only free lines. */
		SKETCH_FREE;

		public LineLayer next() {
			// SCHEMATIC is kept only so old configs load; its blue straight line was removed, so the
			// cycle skips it instead of landing on an empty layer.
			LineLayer next = values()[(ordinal() + 1) % values().length];
			return next == SCHEMATIC ? ACTUAL : next;
		}

		/** Which sketch kinds a layer shows. */
		public boolean showsSketch(dev.transport.route.SketchKind kind) {
			return switch (this) {
				case SKETCH_ALL -> true;
				case SKETCH_SEA -> kind == dev.transport.route.SketchKind.SEA;
				case SKETCH_AIR -> kind == dev.transport.route.SketchKind.AIR;
				case SKETCH_FOOTPATH -> kind == dev.transport.route.SketchKind.FOOTPATH;
				case SKETCH_RAILWAY -> kind == dev.transport.route.SketchKind.RAILWAY;
				case SKETCH_FREE -> kind == dev.transport.route.SketchKind.FREE;
				default -> false;
			};
		}

		/** Recorded routes are only drawn by the two route layers. */
		public boolean showsRoutes() {
			return this == SCHEMATIC || this == ACTUAL;
		}

		/** Which hand-drawn network this layer shows, or null for "both". */
		public dev.transport.route.SketchKind sketchFilter() {
			return switch (this) {
				case SKETCH_SEA -> dev.transport.route.SketchKind.SEA;
				case SKETCH_AIR -> dev.transport.route.SketchKind.AIR;
				case SKETCH_FOOTPATH -> dev.transport.route.SketchKind.FOOTPATH;
				case SKETCH_RAILWAY -> dev.transport.route.SketchKind.RAILWAY;
				case SKETCH_FREE -> dev.transport.route.SketchKind.FREE;
				default -> null;
			};
		}
	}

	/** Which network nodes the map draws. */
	public enum WaypointLayer {
		ALL,
		SEA,
		AIR,
		OFF;

		public WaypointLayer next() {
			return values()[(ordinal() + 1) % values().length];
		}

		public boolean shows(dev.transport.route.WaypointData.Kind kind) {
			return this == ALL || (this == SEA && kind == dev.transport.route.WaypointData.Kind.SEA)
					|| (this == AIR && kind == dev.transport.route.WaypointData.Kind.AIR);
		}
	}

	/** Default shows both networks. */
	public WaypointLayer waypointLayer = WaypointLayer.ALL;

	/** Default is the hand-drawn layer - that is the one the pen writes to. */
	public LineLayer lineLayer = LineLayer.SKETCH_ALL;

	/**
	 * Pen tool ("画图模式"): click the world map to place hand-drawn line vertices.
	 *
	 * <p>Off by default - the map is a navigation tool first, and a drawing canvas only when asked.
	 * Remembered per client, because it is a personal preference like the other switches.
	 */
	public boolean sketchPen = false;
	/** Which network new lines belong to: sea channel or air corridor. */
	public dev.transport.route.SketchKind sketchKind = dev.transport.route.SketchKind.SEA;
	/** Ink colour for new lines, as ARGB. Chosen from the palette under the pen button. */
	public int sketchColor = 0xFF4FC3F7;
	/** How close (in blocks) a click has to be to a harbour to snap the vertex onto it. */
	public double sketchSnapBlocks = 12.0;

	/**
	 * Multiplier applied to the drawn route line.
	 *
	 * <p>Xaero's camera transform is not a documented API, so the exact pixels-per-block factor can be
	 * off on some GUI scales. Instead of making users wait for a rebuild, this is editable:
	 * {@code config/transport-client.json} -> {@code mapOverlayScale}. 1.0 = as shipped.
	 */
	public double mapOverlayScale = 1.0;
	/** Line thickness multiplier (1.0 = one pixel per zoom step, capped at 4). */
	public double mapOverlayThickness = 1.0;
	public double mapOverlayOffsetX = 0.0;
	public double mapOverlayOffsetY = 0.0;

	private static ClientConfig instance;

	private ClientConfig() {
	}

	public static ClientConfig get() {
		if (instance == null) {
			instance = load();
		}
		return instance;
	}

	private static ClientConfig load() {
		if (Files.isRegularFile(PATH)) {
			try (Reader reader = Files.newBufferedReader(PATH)) {
				ClientConfig config = GSON.fromJson(reader, ClientConfig.class);
				if (config != null) {
					config.normalize();
					return config;
				}
			} catch (IOException | RuntimeException ignored) {
				// A broken file must never stop the client from starting.
			}
		}
		ClientConfig fresh = new ClientConfig();
		fresh.save();
		return fresh;
	}

	public void save() {
		try {
			Files.createDirectories(PATH.getParent());
			try (Writer writer = Files.newBufferedWriter(PATH)) {
				GSON.toJson(this, writer);
			}
		} catch (IOException ignored) {
			// Not fatal: the toggles just will not persist.
		}
	}

	/**
	 * Fills in values an older config file cannot contain.
	 *
	 * <p>Gson turns an unknown enum constant into {@code null} instead of failing, so a config written by
	 * 0.10.4 (which stored {@code "lineLayer": "SKETCH"}) would otherwise leave {@code lineLayer} null and
	 * crash every map render. Same for the new pen network field.
	 */
	private void normalize() {
		if (lineLayer == null || lineLayer == LineLayer.SCHEMATIC) {
			lineLayer = lineLayer == LineLayer.SCHEMATIC ? LineLayer.ACTUAL : LineLayer.SKETCH_ALL;
		}
		if (sketchKind == null) {
			sketchKind = dev.transport.route.SketchKind.SEA;
		}
		if (waypointLayer == null) {
			waypointLayer = WaypointLayer.ALL;
		}
		// 0.20.0 把「原始图层」拆成「航线图层 + 铁轨图层」：老配置里的 layerRaw 迁移到 layerRoutes。
		// 迁移完置空，Gson 默认不写 null，下一次保存就彻底清掉这个旧键。
		if (legacyRawLayer != null) {
			layerRoutes = legacyRawLayer;
			legacyRawLayer = null;
		}
		railArrowMinZoom = Math.max(0.05, Math.min(64.0, railArrowMinZoom));
		railMergeZoom = Math.max(0.05, Math.min(64.0, railMergeZoom));
	}

	/** Flips the master overlay switch. Turning it off also ends the pen session (see MapButton). */
	public boolean toggleRouteMap() {
		routeMap = !routeMap;
		save();
		return routeMap;
	}
}
