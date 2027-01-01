import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.transport.route.RailMapArt;
import dev.transport.route.RailSchematic;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 离线演示渲染：用和游戏里相同的 RailSchematic / RailMapArt 算法，画出
 * V 键线路图界面和可挂墙的地图画，方便在没有客户端环境时预览效果。
 */
public class DemoRender {
	private static final int S = 2;
	private static final int W = 960;
	private static final int H = 540;
	private static final int MAP_L = 14;
	private static final int MAP_T = 40;
	private static int MAP_R;
	private static int MAP_B;

	private static McFont mcFont;
	private static Map<String, String> STR;
	private static int lineH;
	private static List<LineData> LINES;
	private static RailSchematic.Layout LAYOUT;
	private static final Map<String, Integer> COLORS = new HashMap<>();
	private static final Set<String> REACH_LINES = new HashSet<>();
	private static final Set<String> REACH_STATIONS = new HashSet<>();
	private static String currentLineId;
	private static double fitScale;
	private static double centerX;
	private static double centerY;

	private static final String[] LOCALES = {"zh_cn", "en_us", "es_es", "fr_fr", "pt_br", "ru_ru"};
	private static final Map<String, String[]> LINE_NAMES = new HashMap<>();
	private static final Map<String, String[][]> STATION_NAMES = new HashMap<>();

	static {
		LINE_NAMES.put("zh_cn", new String[] {"港城1号线", "港城2号线", "港城3号线", "港城4号线"});
		STATION_NAMES.put("zh_cn", new String[][] {
				{"西码头", "港务局", "中央车站", "钟楼", "东港"},
				{"北港", "北门", "中央车站", "会展中心", "南岸"},
				{"大学城", "钟楼", "北门", "植物园"},
				{"机场", "临港", "会展中心", "科技园", "海洋公园"}});

		LINE_NAMES.put("en_us", new String[] {"Harbor City Line 1", "Harbor City Line 2",
				"Harbor City Line 3", "Harbor City Line 4"});
		STATION_NAMES.put("en_us", new String[][] {
				{"West Wharf", "Harbor Office", "Central Station", "Clock Tower", "East Port"},
				{"North Port", "North Gate", "Central Station", "Civic Center", "South Bank"},
				{"University Town", "Clock Tower", "North Gate", "Botanical Garden"},
				{"Airport", "Lingang", "Civic Center", "Tech Park", "Ocean Park"}});

		LINE_NAMES.put("es_es", new String[] {"Línea 1 de Ciudad Puerto", "Línea 2 de Ciudad Puerto",
				"Línea 3 de Ciudad Puerto", "Línea 4 de Ciudad Puerto"});
		STATION_NAMES.put("es_es", new String[][] {
				{"Muelle Oeste", "Capitanía", "Estación Central", "Torre del Reloj", "Puerto Este"},
				{"Puerto Norte", "Puerta Norte", "Estación Central", "Centro de Convenciones", "Orilla Sur"},
				{"Ciudad Universitaria", "Torre del Reloj", "Puerta Norte", "Jardín Botánico"},
				{"Aeropuerto", "Lingang", "Centro de Convenciones", "Parque Tecnológico",
						"Parque Oceanográfico"}});

		LINE_NAMES.put("fr_fr", new String[] {"Ligne 1 de Ville-Port", "Ligne 2 de Ville-Port",
				"Ligne 3 de Ville-Port", "Ligne 4 de Ville-Port"});
		STATION_NAMES.put("fr_fr", new String[][] {
				{"Quai Ouest", "Capitainerie", "Gare Centrale", "Tour de l'Horloge", "Port Est"},
				{"Port Nord", "Porte du Nord", "Gare Centrale", "Palais des Congrès", "Rive Sud"},
				{"Ville Universitaire", "Tour de l'Horloge", "Porte du Nord", "Jardin Botanique"},
				{"Aéroport", "Lingang", "Palais des Congrès", "Parc Technologique", "Parc Océanique"}});

		LINE_NAMES.put("pt_br", new String[] {"Linha 1 de Porto Cidade", "Linha 2 de Porto Cidade",
				"Linha 3 de Porto Cidade", "Linha 4 de Porto Cidade"});
		STATION_NAMES.put("pt_br", new String[][] {
				{"Cais Oeste", "Capitania", "Estação Central", "Torre do Relógio", "Porto Leste"},
				{"Porto Norte", "Portão Norte", "Estação Central", "Centro de Convenções", "Margem Sul"},
				{"Cidade Universitária", "Torre do Relógio", "Portão Norte", "Jardim Botânico"},
				{"Aeroporto", "Lingang", "Centro de Convenções", "Parque Tecnológico",
						"Parque Oceanográfico"}});

		LINE_NAMES.put("ru_ru", new String[] {"Линия 1 «Порт-Сити»", "Линия 2 «Порт-Сити»",
				"Линия 3 «Порт-Сити»", "Линия 4 «Порт-Сити»"});
		STATION_NAMES.put("ru_ru", new String[][] {
				{"Западная пристань", "Портоуправление", "Центральный вокзал", "Часовая башня",
						"Восточный порт"},
				{"Северный порт", "Северные ворота", "Центральный вокзал", "Выставочный центр",
						"Южный берег"},
				{"Университетский городок", "Часовая башня", "Северные ворота", "Ботанический сад"},
				{"Аэропорт", "Линьган", "Выставочный центр", "Технопарк", "Морской парк"}});
	}

	private static final class LineData {
		final String id;
		final String name;
		final int color;
		final List<RailSchematic.RawPoint> points;
		final List<RailSchematic.InputStation> stations;

		LineData(String id, String name, int color, List<RailSchematic.RawPoint> points,
				List<RailSchematic.InputStation> stations) {
			this.id = id;
			this.name = name;
			this.color = color;
			this.points = points;
			this.stations = stations;
		}
	}

	private static final class Visual {
		final String name;
		final int x;
		final int y;
		boolean reachable;
		boolean transfer;
		int color;
		boolean labelDrawn;
		int labelX;
		int labelY;
		int labelW;
		int labelH;

		Visual(String name, int x, int y, boolean reachable, boolean transfer, int color) {
			this.name = name;
			this.x = x;
			this.y = y;
			this.reachable = reachable;
			this.transfer = transfer;
			this.color = color;
		}
	}

	public static void main(String[] args) throws Exception {
		MAP_R = Math.max(MAP_L + 200, W - 14);
		MAP_B = Math.max(MAP_T + 80, H - 64);
		mcFont = new McFont(S);
		File dir = new File("docs/demo");
		dir.mkdirs();
		for (String locale : LOCALES) {
			STR = loadLang(locale);
			buildData(locale);
			computeReachability(-60.0, -30.0);
			String[][] stationNames = STATION_NAMES.get(locale);
			ImageIO.write(renderScreen(stationNames[0][2]), "png",
					new File(dir, "railmap_ui_" + locale + ".png"));
			ImageIO.write(renderScreen(stationNames[0][0]), "png",
					new File(dir, "railmap_ui_dim_" + locale + ".png"));
		}
		// 地图画不含文字，与语言无关；用默认数据重画一次
		STR = loadLang("zh_cn");
		buildData("zh_cn");
		computeReachability(-60.0, -30.0);
		renderArt(dir);
		Files.copy(Path.of(dir.getPath(), "railmap_ui_zh_cn.png"),
				Path.of(dir.getPath(), "railmap_ui.png"), StandardCopyOption.REPLACE_EXISTING);
		Files.copy(Path.of(dir.getPath(), "railmap_ui_dim_zh_cn.png"),
				Path.of(dir.getPath(), "railmap_ui_dim.png"), StandardCopyOption.REPLACE_EXISTING);
		System.out.println("done");
	}

	private static Map<String, String> loadLang(String locale) throws Exception {
		Map<String, String> merged = new HashMap<>();
		String[] sources = locale.equals("en_us") ? new String[] {"en_us"} : new String[] {"en_us", locale};
		for (String source : sources) {
			Path path = Path.of("src/main/resources/assets/transport/lang/" + source + ".json");
			JsonObject object = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
			for (Map.Entry<String, com.google.gson.JsonElement> entry : object.entrySet()) {
				merged.put(entry.getKey(), entry.getValue().getAsString());
			}
		}
		return merged;
	}

	private static String tr(String key) {
		return STR.getOrDefault(key, key);
	}

	private static void buildData(String locale) {
		String[] names = LINE_NAMES.get(locale);
		String[][] stations = STATION_NAMES.get(locale);
		LINES = new ArrayList<>();
		LINES.add(line("line1", names[0], 0xFFD93B3B,
				new double[][] {{-150, -30}, {-60, -30}, {0, -30}, {60, -30}, {90, 0}, {140, 0}},
				new Object[][] {{-150.0, -30.0, stations[0][0]}, {-60.0, -30.0, stations[0][1]},
						{0.0, -30.0, stations[0][2]}, {60.0, -30.0, stations[0][3]},
						{140.0, 0.0, stations[0][4]}}));
		LINES.add(line("line2", names[1], 0xFF2F6FD6,
				new double[][] {{0, -150}, {0, -90}, {0, -30}, {0, 70}, {0, 140}},
				new Object[][] {{0.0, -150.0, stations[1][0]}, {0.0, -90.0, stations[1][1]},
						{0.0, -30.0, stations[1][2]}, {0.0, 70.0, stations[1][3]},
						{0.0, 140.0, stations[1][4]}}));
		LINES.add(line("line3", names[2], 0xFF2E9E5B,
				new double[][] {{150, -30}, {60, -30}, {0, -90}, {-120, -90}},
				new Object[][] {{150.0, -30.0, stations[2][0]}, {60.0, -30.0, stations[2][1]},
						{0.0, -90.0, stations[2][2]}, {-120.0, -90.0, stations[2][3]}}));
		LINES.add(line("line4", names[3], 0xFFF29F05,
				new double[][] {{-150, 70}, {-75, 70}, {0, 70}, {75, 70}, {150, 70}},
				new Object[][] {{-150.0, 70.0, stations[3][0]}, {-75.0, 70.0, stations[3][1]},
						{0.0, 70.0, stations[3][2]}, {75.0, 70.0, stations[3][3]},
						{150.0, 70.0, stations[3][4]}}));

		List<RailSchematic.Input> inputs = new ArrayList<>();
		COLORS.clear();
		for (LineData line : LINES) {
			COLORS.put(line.id, line.color);
			inputs.add(new RailSchematic.Input(line.id, false, line.points, line.stations));
		}
		LAYOUT = RailSchematic.layout(inputs);
		centerX = (LAYOUT.minX() + LAYOUT.maxX()) / 2.0;
		centerY = (LAYOUT.minY() + LAYOUT.maxY()) / 2.0;
		double availableW = Math.max(1.0, MAP_R - MAP_L - 52.0);
		double availableH = Math.max(1.0, MAP_B - MAP_T - 52.0);
		double spanX = Math.max(1.0e-6, LAYOUT.maxX() - LAYOUT.minX());
		double spanY = Math.max(1.0e-6, LAYOUT.maxY() - LAYOUT.minY());
		fitScale = Math.min(availableW / spanX, availableH / spanY);
		if (!Double.isFinite(fitScale) || fitScale <= 0.0) {
			fitScale = 1.0;
		}
		fitScale = Math.min(fitScale, 160.0);
	}

	private static LineData line(String id, String name, int color, double[][] ctrl, Object[][] stationDefs) {
		List<RailSchematic.RawPoint> points = makeTrack(ctrl, id.hashCode() * 31L + 7L);
		List<RailSchematic.InputStation> stations = new ArrayList<>();
		for (Object[] station : stationDefs) {
			stations.add(new RailSchematic.InputStation((Double) station[0], (Double) station[1],
					(String) station[2]));
		}
		return new LineData(id, name, color, points, stations);
	}

	/** 沿控制点生成带轻微抖动的真实轨道点（站点/拐角处保留精确顶点）。 */
	private static List<RailSchematic.RawPoint> makeTrack(double[][] ctrl, long seed) {
		List<RailSchematic.RawPoint> out = new ArrayList<>();
		Random random = new Random(seed);
		for (int s = 0; s + 1 < ctrl.length; s++) {
			double ax = ctrl[s][0];
			double ay = ctrl[s][1];
			double bx = ctrl[s + 1][0];
			double by = ctrl[s + 1][1];
			double dx = bx - ax;
			double dy = by - ay;
			double len = Math.hypot(dx, dy);
			if (len < 1.0e-6) {
				continue;
			}
			int steps = Math.max(2, (int) Math.ceil(len / 3.0));
			double nx = -dy / len;
			double ny = dx / len;
			for (int i = 0; i < steps; i++) {
				double t = (double) i / steps;
				double envelope = Math.sin(Math.PI * t);
				double wobble = envelope * (Math.sin(seed * 0.37 + s * 1.7 + t * 9.0) * 0.55
						+ (random.nextDouble() - 0.5) * 0.3);
				out.add(new RailSchematic.RawPoint(ax + dx * t + nx * wobble, ay + dy * t + ny * wobble));
			}
		}
		double[] last = ctrl[ctrl.length - 1];
		out.add(new RailSchematic.RawPoint(last[0], last[1]));
		return out;
	}

	// ------------------------------------------------------------------ 可达性（与 RailMapScreen 相同规则）

	private static void computeReachability(double px, double pz) {
		REACH_LINES.clear();
		REACH_STATIONS.clear();
		currentLineId = null;
		LineData nearest = null;
		double best = 16.0 * 16.0;
		for (LineData line : LINES) {
			double d = nearestDistanceSq(line.points, px, pz);
			if (d < best) {
				best = d;
				nearest = line;
			}
		}
		if (nearest == null) {
			return;
		}
		currentLineId = nearest.id;
		REACH_LINES.add(nearest.id);
		int playerIndex = nearestIndex(nearest.points, px, pz);
		for (RailSchematic.InputStation station : nearest.stations) {
			int stationIndex = nearestIndex(nearest.points, station.x(), station.y());
			if (stationIndex > playerIndex) {
				REACH_STATIONS.add(station.name().toLowerCase(Locale.ROOT));
			}
		}
	}

	private static double nearestDistanceSq(List<RailSchematic.RawPoint> points, double x, double z) {
		double best = Double.MAX_VALUE;
		for (RailSchematic.RawPoint point : points) {
			double dx = point.x() - x;
			double dz = point.y() - z;
			double d = dx * dx + dz * dz;
			if (d < best) {
				best = d;
			}
		}
		return best;
	}

	private static int nearestIndex(List<RailSchematic.RawPoint> points, double x, double z) {
		int best = -1;
		double bestDistance = Double.MAX_VALUE;
		for (int i = 0; i < points.size(); i++) {
			RailSchematic.RawPoint point = points.get(i);
			double dx = point.x() - x;
			double dz = point.y() - z;
			double d = dx * dx + dz * dz;
			if (d < bestDistance) {
				bestDistance = d;
				best = i;
			}
		}
		return best;
	}

	// ------------------------------------------------------------------ 屏幕渲染

	private static BufferedImage renderScreen(String hoverName) {
		BufferedImage image = new BufferedImage(W * S, H * S, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = image.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		lineH = 9; // 原版 font.lineHeight

		drawBackdrop(g);

		// 面板
		fill(g, MAP_L - 2, MAP_T - 2, MAP_R + 2, MAP_B + 2, 0xFF313846);
		fill(g, MAP_L, MAP_T, MAP_R, MAP_B, 0xFFF2EFE3);

		// 标题与状态
		textCentered(g, tr("transport.railmap.title"), W / 2, 8, 0xFFFFFFFF, true);
		LineData current = null;
		for (LineData line : LINES) {
			if (line.id.equals(currentLineId)) {
				current = line;
			}
		}
		if (current != null) {
			textCentered(g, String.format(Locale.ROOT, tr("transport.railmap.current"), current.name),
					W / 2, 22, 0xFFFFFFFF, true);
		} else {
			textCentered(g, tr("transport.railmap.nearby_none"), W / 2, 22, 0xFFFFD37A, true);
		}
		textCentered(g, tr("transport.railmap.hint"), W / 2, H - 50, 0xFFD8DCE3, true);

		double scale = fitScale;
		List<Visual> visuals = buildVisuals(scale);
		Visual hoverTarget = null;
		for (Visual visual : visuals) {
			if (visual.name.equals(hoverName)) {
				hoverTarget = visual;
				break;
			}
		}
		int mouseX = hoverTarget == null ? W / 2 : hoverTarget.x;
		int mouseY = hoverTarget == null ? H / 2 : hoverTarget.y;

		g.setClip(MAP_L * S, MAP_T * S, (MAP_R - MAP_L) * S, (MAP_B - MAP_T) * S);
		// 1. 线路：先画不可前往（灰），再画可前往（亮）
		for (RailSchematic.Line line : LAYOUT.lines()) {
			if (!REACH_LINES.contains(line.id())) {
				drawPolyline(g, line, scale, 3, 0xFFB0B5BE);
			}
		}
		for (RailSchematic.Line line : LAYOUT.lines()) {
			if (REACH_LINES.contains(line.id())) {
				int color = COLORS.getOrDefault(line.id(), 0xFF8B97A8);
				drawPolyline(g, line, scale, 7, 0xFF313846);
				drawPolyline(g, line, scale, 5, color);
			}
		}
		// 2. 站名标签排布
		List<Visual> labelOrder = new ArrayList<>(visuals);
		labelOrder.sort(Comparator.comparing((Visual v) -> !v.reachable)
				.thenComparing(v -> !v.transfer)
				.thenComparingInt(v -> v.y));
		List<int[]> placed = new ArrayList<>();
		for (Visual visual : labelOrder) {
			int textWidth = textWidth(visual.name);
			int radius = visual.reachable ? (visual.transfer ? 5 : 4) : 2;
			int[][] candidates = {
					{visual.x + radius + 4, visual.y - 4},
					{visual.x - radius - 4 - textWidth, visual.y - 4},
					{visual.x - textWidth / 2, visual.y - radius - 12},
					{visual.x - textWidth / 2, visual.y + radius + 4},
			};
			for (int[] candidate : candidates) {
				int lx = candidate[0];
				int ly = candidate[1];
				if (lx < MAP_L + 2 || lx + textWidth > MAP_R - 2
						|| ly < MAP_T + 2 || ly + lineH > MAP_B - 2) {
					continue;
				}
				boolean overlaps = false;
				for (int[] rect : placed) {
					if (lx < rect[2] && lx + textWidth > rect[0] && ly < rect[3] && ly + lineH > rect[1]) {
						overlaps = true;
						break;
					}
				}
				if (!overlaps) {
					visual.labelDrawn = true;
					visual.labelX = lx;
					visual.labelY = ly;
					visual.labelW = textWidth;
					visual.labelH = lineH;
					placed.add(new int[] {lx - 1, ly - 1, lx + textWidth + 1, ly + lineH + 1});
					break;
				}
			}
		}
		// 3. 站点：先暗后亮
		for (Visual visual : visuals) {
			if (!visual.reachable) {
				disc(g, visual.x, visual.y, 3, 0xFF7C828D);
				disc(g, visual.x, visual.y, 2, 0xFFD3D7DD);
			}
		}
		for (Visual visual : visuals) {
			if (visual.reachable) {
				int radius = visual.transfer ? 5 : 4;
				disc(g, visual.x, visual.y, radius + 1, 0xFF1F2329);
				disc(g, visual.x, visual.y, radius, visual.color);
				disc(g, visual.x, visual.y, Math.max(1, radius - 2), 0xFFFFFFFF);
			}
		}
		// 4. 站名
		for (Visual visual : visuals) {
			if (!visual.labelDrawn) {
				continue;
			}
			int textColor = visual.reachable ? 0xFF1F2329 : 0xFF9AA0AA;
			text(g, visual.name, visual.labelX, visual.labelY, textColor, false);
		}
		// 5. 悬停提示
		Visual hovered = hoveredStation(visuals, mouseX, mouseY);
		if (hovered != null) {
			String tip = tr(hovered.reachable ? "transport.railmap.click_to_go" : "transport.railmap.unreachable");
			int cardWidth = Math.max(textWidth(hovered.name), textWidth(tip)) + 8;
			int cardHeight = 22;
			int tx = Math.max(MAP_L + 2, Math.min(mouseX + 12, MAP_R - cardWidth - 2));
			int ty = Math.max(MAP_T + 2, Math.min(mouseY + 12, MAP_B - cardHeight - 2));
			fill(g, tx, ty, tx + cardWidth, ty + cardHeight, 0xF0101014);
			text(g, hovered.name, tx + 4, ty + 2, 0xFFFFFFFF, false);
			text(g, tip, tx + 4, ty + 11, hovered.reachable ? 0xFF8BC34A : 0xFF9AA0A6, false);
		}
		g.setClip(null);

		// 按钮（与 RailMapScreen.addBottomButtons 相同的布局）
		String[] labels = {
				tr("transport.railmap.reset"),
				tr("transport.railmap.make_map"),
				tr("transport.ui.done")};
		int[] widths = new int[3];
		int total = 6 * 2;
		for (int i = 0; i < 3; i++) {
			widths[i] = Math.max(60, textWidth(labels[i]) + 16);
			total += widths[i];
		}
		int bx = (W - total) / 2;
		int by = H - 34;
		for (int i = 0; i < 3; i++) {
			drawButton(g, bx, by, widths[i], 20, labels[i]);
			bx += widths[i] + 6;
		}

		drawCursor(g, mouseX, mouseY);
		g.dispose();
		return image;
	}

	private static List<Visual> buildVisuals(double scale) {
		Map<String, Set<String>> stationLines = new HashMap<>();
		for (RailSchematic.Line line : LAYOUT.lines()) {
			if (!REACH_LINES.contains(line.id())) {
				continue;
			}
			for (RailSchematic.Station station : line.stations()) {
				stationLines.computeIfAbsent(station.name().toLowerCase(Locale.ROOT), k -> new HashSet<>())
						.add(line.id());
			}
		}
		List<Visual> found = new ArrayList<>();
		for (RailSchematic.Line line : LAYOUT.lines()) {
			boolean lineReachable = REACH_LINES.contains(line.id());
			int color = COLORS.getOrDefault(line.id(), 0xFF8B97A8);
			for (RailSchematic.Station station : line.stations()) {
				double sx = screenX(station.x(), scale);
				double sy = screenY(station.y(), scale);
				if (sx < MAP_L - 30 || sx > MAP_R + 30 || sy < MAP_T - 30 || sy > MAP_B + 30) {
					continue;
				}
				int ix = (int) Math.round(sx);
				int iy = (int) Math.round(sy);
				String key = station.name().toLowerCase(Locale.ROOT);
				boolean reachable = lineReachable && REACH_STATIONS.contains(key);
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
					found.add(new Visual(station.name(), ix, iy, reachable, transfer, color));
				} else {
					if (reachable && !existing.reachable) {
						existing.color = color;
					}
					existing.reachable |= reachable;
					existing.transfer |= transfer;
				}
			}
		}
		return found;
	}

	private static Visual hoveredStation(List<Visual> visuals, double mx, double my) {
		Visual best = null;
		double bestDistance = Double.MAX_VALUE;
		for (Visual visual : visuals) {
			double distance = Math.hypot(mx - visual.x, my - visual.y);
			boolean hit = distance <= 9.0
					|| visual.labelDrawn && mx >= visual.labelX - 1 && mx <= visual.labelX + visual.labelW + 1
							&& my >= visual.labelY - 1 && my <= visual.labelY + visual.labelH + 1;
			if (hit && distance < bestDistance) {
				bestDistance = distance;
				best = visual;
			}
		}
		return best;
	}

	private static void drawPolyline(Graphics2D g, RailSchematic.Line line, double scale, int width, int color) {
		List<RailSchematic.Point> points = line.points();
		for (int i = 0; i + 1 < points.size(); i++) {
			double x1 = screenX(points.get(i).x(), scale);
			double y1 = screenY(points.get(i).y(), scale);
			double x2 = screenX(points.get(i + 1).x(), scale);
			double y2 = screenY(points.get(i + 1).y(), scale);
			strokeSegment(g, x1, y1, x2, y2, width, color);
		}
	}

	private static void strokeSegment(Graphics2D g, double x1, double y1, double x2, double y2,
			int width, int color) {
		double[] clipped = clipSegment(x1, y1, x2, y2, MAP_L - width, MAP_T - width,
				MAP_R + width, MAP_B + width);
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
			fill(g, left, top, right, top + width, color);
			return;
		}
		if (Math.abs(x2 - x1) < 0.75) {
			int left = (int) Math.round((x1 + x2) / 2.0 - width / 2.0);
			int top = (int) Math.floor(Math.min(y1, y2) - width / 2.0);
			int bottom = (int) Math.ceil(Math.max(y1, y2) + width / 2.0);
			fill(g, left, top, left + width, bottom, color);
			return;
		}
		int steps = (int) Math.ceil(Math.max(Math.abs(x2 - x1), Math.abs(y2 - y1)));
		int half = width / 2;
		for (int i = 0; i <= steps; i++) {
			double t = steps == 0 ? 0.0 : (double) i / steps;
			int px = (int) Math.round(x1 + (x2 - x1) * t);
			int py = (int) Math.round(y1 + (y2 - y1) * t);
			fill(g, px - half, py - half, px - half + width, py - half + width, color);
		}
	}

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

	private static double screenX(double x, double scale) {
		return (MAP_L + MAP_R) / 2.0 + (x - centerX) * scale;
	}

	private static double screenY(double y, double scale) {
		return (MAP_T + MAP_B) / 2.0 + (y - centerY) * scale;
	}

	// ------------------------------------------------------------------ 图元

	private static void fill(Graphics2D g, int x1, int y1, int x2, int y2, int argb) {
		g.setColor(color(argb));
		g.fillRect(x1 * S, y1 * S, (x2 - x1) * S, (y2 - y1) * S);
	}

	private static void disc(Graphics2D g, int cx, int cy, int radius, int argb) {
		for (int dy = -radius; dy <= radius; dy++) {
			int half = (int) Math.floor(Math.sqrt(radius * radius - dy * dy));
			fill(g, cx - half, cy + dy, cx + half + 1, cy + dy + 1, argb);
		}
	}

	private static Color color(int argb) {
		return new Color((argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF, (argb >>> 24) & 0xFF);
	}

	private static int textWidth(String s) {
		return mcFont.width(s);
	}

	private static void text(Graphics2D g, String s, int x, int y, int argb, boolean shadow) {
		mcFont.draw(g, s, x, y, argb, shadow);
	}

	private static void textCentered(Graphics2D g, String s, int cx, int y, int argb, boolean shadow) {
		text(g, s, cx - textWidth(s) / 2, y, argb, shadow);
	}

	private static void drawButton(Graphics2D g, int x, int y, int w, int h, String label) {
		fill(g, x, y, x + w, y + h, 0xFF000000);
		fill(g, x + 1, y + 1, x + w - 1, y + h - 1, 0xFF6F6F6F);
		fill(g, x + 1, y + 1, x + w - 1, y + 2, 0xFFA5A5A5);
		fill(g, x + 1, y + 1, x + 2, y + h - 1, 0xFFA5A5A5);
		fill(g, x + 2, y + h - 2, x + w - 1, y + h - 1, 0xFF4C4C4C);
		fill(g, x + w - 2, y + 2, x + w - 1, y + h - 1, 0xFF4C4C4C);
		int tw = textWidth(label);
		int tx = x + (w - tw) / 2;
		int ty = y + (h - lineH) / 2;
		text(g, label, tx, ty, 0xFFE0E0E0, true);
	}

	private static void drawCursor(Graphics2D g, int x, int y) {
		Polygon arrow = new Polygon(
				new int[] {0, 0, 9, 6, 11, 8, 14, 6, 12, 4, 9, 7, 6, 0},
				new int[] {0, 16, 11, 11, 16, 20, 23, 23, 18, 14, 14, 14, 16, 16},
				14);
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
		Polygon scaled = new Polygon();
		for (int i = 0; i < arrow.npoints; i++) {
			scaled.addPoint(x * S + arrow.xpoints[i] * 2, y * S + arrow.ypoints[i] * 2);
		}
		g.setColor(new Color(0, 0, 0, 200));
		Polygon outline = new Polygon();
		for (int i = 0; i < scaled.npoints; i++) {
			outline.addPoint(scaled.xpoints[i] + 2, scaled.ypoints[i] + 2);
		}
		g.fillPolygon(outline);
		g.setColor(Color.WHITE);
		g.fillPolygon(scaled);
		g.setColor(Color.BLACK);
		g.setStroke(new BasicStroke(2f));
		g.drawPolygon(scaled);
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
	}

	/** 暗色半透明背景（近似游戏里打开界面时的模糊世界背景）。 */
	private static void drawBackdrop(Graphics2D g) {
		g.setPaint(new GradientPaint(0, 0, new Color(0x2B3C45), 0, H * S, new Color(0x10161B)));
		g.fillRect(0, 0, W * S, H * S);
		g.setColor(new Color(80, 125, 70, 70));
		g.fillOval(-120, 250, 560, 460);
		g.setColor(new Color(60, 110, 165, 60));
		g.fillOval(1050, 60, 620, 480);
		g.setColor(new Color(130, 95, 45, 50));
		g.fillOval(520, 420, 700, 380);
		g.setColor(new Color(0, 0, 0, 120));
		g.fillRect(0, 0, W * S, H * S);
	}

	// ------------------------------------------------------------------ 地图画

	private static void renderArt(File dir) throws Exception {
		Map<String, Integer> lineColors = new LinkedHashMap<>();
		for (LineData line : LINES) {
			lineColors.put(line.id, line.color);
		}
		byte[] colors = new byte[128 * 128];
		RailMapArt.paint(colors, LAYOUT, lineColors);
		BufferedImage art = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
		for (int i = 0; i < colors.length; i++) {
			int argb = net.minecraft.world.level.material.MapColor.getColorFromPackedId(colors[i] & 0xFF);
			art.setRGB(i % 128, i / 128, argb);
		}
		ImageIO.write(art, "png", new File(dir, "railmap_wall_128.png"));
		ImageIO.write(upscale(art, 5), "png", new File(dir, "railmap_wall_5x.png"));
		ImageIO.write(framePreview(art), "png", new File(dir, "railmap_frame.png"));
	}

	private static BufferedImage upscale(BufferedImage source, int factor) {
		BufferedImage big = new BufferedImage(source.getWidth() * factor, source.getHeight() * factor,
				BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = big.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
		g.drawImage(source, 0, 0, big.getWidth(), big.getHeight(), null);
		g.dispose();
		return big;
	}

	/** 把地图画放进一个像素风展示框，放在木板墙上，展示挂墙效果。 */
	private static BufferedImage framePreview(BufferedImage map) {
		int cw = 720;
		int ch = 600;
		BufferedImage out = new BufferedImage(cw, ch, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = out.createGraphics();
		// 木板墙
		g.setColor(new Color(0x3E2A17));
		g.fillRect(0, 0, cw, ch);
		Random random = new Random(42);
		int plank = 32;
		for (int row = 0; row < ch / plank; row++) {
			int base = 0x3E2A17 + ((row & 1) == 0 ? 0x050302 : -0x050302);
			g.setColor(new Color(base));
			g.fillRect(0, row * plank, cw, plank);
			g.setColor(new Color(0x2A1B0E));
			g.fillRect(0, row * plank, cw, 2);
			int joint = 40 + random.nextInt(cw - 80);
			g.fillRect(joint, row * plank, 2, plank);
			for (int i = 0; i < 20; i++) {
				int x = random.nextInt(cw);
				int y = row * plank + 4 + random.nextInt(plank - 8);
				g.setColor(new Color(0, 0, 0, 22));
				g.fillRect(x, y, 8 + random.nextInt(22), 1);
			}
		}
		int size = 128 * 4;
		int border = 16;
		int fx = (cw - size - border * 2) / 2;
		int fy = (ch - size - border * 2) / 2;
		// 影子
		g.setColor(new Color(0, 0, 0, 110));
		g.fillRect(fx + 8, fy + 10, size + border * 2, size + border * 2);
		// 框
		g.setColor(new Color(0x2A1D10));
		g.fillRect(fx, fy, size + border * 2, size + border * 2);
		g.setColor(new Color(0x8C6A3E));
		g.fillRect(fx + 2, fy + 2, size + border * 2 - 4, border - 4);
		g.fillRect(fx + 2, fy + size + border + 2, size + border * 2 - 4, border - 4);
		g.fillRect(fx + 2, fy + border, border - 4, size);
		g.fillRect(fx + size + border + 2, fy + border, border - 4, size);
		g.setColor(new Color(0xB59058));
		g.fillRect(fx + 2, fy + 2, size + border * 2 - 4, 3);
		g.fillRect(fx + 2, fy + 2, 3, size + border * 2 - 4);
		g.setColor(new Color(0x4F361C));
		g.fillRect(fx + 2, fy + border + size + 1, size + border * 2 - 4, 3);
		g.fillRect(fx + border + size + 1, fy + 2, 3, size + border * 2 - 4);
		g.setColor(new Color(0x3A2814));
		g.fillRect(fx + border, fy + border, size, 2);
		g.fillRect(fx + border, fy + border, 2, size);
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
		g.drawImage(map, fx + border, fy + border, size, size, null);
		g.dispose();
		return out;
	}
}
