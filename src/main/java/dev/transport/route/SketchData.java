package dev.transport.route;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.transport.TransportMod;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Hand-drawn lines ("sketches"): the metro-map layer players draw themselves with a pen-like tool.
 *
 * <p>Kept deliberately separate from {@link RecordedRoute}: a sketch is a picture, not a sailing path.
 * Mixing the two would mean a decorative line could be mistaken for something the autopilot can follow.
 * Shared server-side so everyone sees the same diagram.
 */
public final class SketchData extends SavedData {
	/** One drawn line: a name, a colour, which network it belongs to and the points the player clicked. */
	public record Sketch(String name, int color, SketchKind kind, List<Point> points, boolean dashed,
			String icon, String dimension, List<Point> markers, int dashedFrom) {

		/** 兼容旧调用：整条线同一种样式。 */
		public Sketch(String name, int color, SketchKind kind, List<Point> points, boolean dashed,
				String icon, String dimension, List<Point> markers) {
			this(name, color, kind, points, dashed, icon, dimension, markers, -1);
		}

		/** 第 i 段（points[i-1]→points[i]）是否画虚线。 */
		public boolean dashedAt(int i) {
			return dashed || (dashedFrom >= 0 && i >= dashedFrom);
		}
		public static final Codec<Sketch> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.fieldOf("name").forGetter(Sketch::name),
				Codec.INT.optionalFieldOf("color", 0xFF4FC3F7).forGetter(Sketch::color),
				// Missing kind = sea: maps drawn before airport lines existed must keep loading.
				SketchKind.CODEC.optionalFieldOf("kind", SketchKind.SEA).forGetter(Sketch::kind),
				Point.CODEC.listOf().fieldOf("points").forGetter(Sketch::points),
			Codec.BOOL.optionalFieldOf("dashed", false).forGetter(Sketch::dashed),
			Codec.STRING.optionalFieldOf("icon", "").forGetter(Sketch::icon),
			// 维度：一条画线只属于一个维度；缺省按主世界处理，老存档照常加载。
			Codec.STRING.optionalFieldOf("dimension", "minecraft:overworld").forGetter(Sketch::dimension),
			// 玩家手动加在线上的小方块标记（不是自动的顶点），老存档没有这个字段就是空表。
			Point.CODEC.listOf().optionalFieldOf("markers", List.of()).forGetter(Sketch::markers),
			// 老画线没有这个字段：-1 表示"整条线沿用 dashed 开关"。
			Codec.INT.optionalFieldOf("dashedFrom", -1).forGetter(Sketch::dashedFrom)
		).apply(instance, Sketch::new));

		/** 该画线所属维度；空值一律当作主世界，避免旧数据在比较时空指针。 */
		public String dimensionOrOverworld() {
			return dimension == null || dimension.isBlank() ? "minecraft:overworld" : dimension;
		}

		/** 标记表；老数据没有这个字段时返回空表而不是 null。 */
		public List<Point> markersOrEmpty() {
			return markers == null ? List.of() : markers;
		}
	}

	/** A click point in world coordinates. */
	public record Point(int x, int z) {
		public static final Codec<Point> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.INT.fieldOf("x").forGetter(Point::x),
				Codec.INT.fieldOf("z").forGetter(Point::z)
		).apply(instance, Point::new));
	}

	public static final Codec<SketchData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Sketch.CODEC.listOf().optionalFieldOf("sketches", List.of())
					.forGetter(SketchData::sketchList)
	).apply(instance, SketchData::new));

	public static final SavedDataType<SketchData> TYPE = new SavedDataType<>(
			TransportMod.id("sketches"),
			SketchData::new,
			CODEC,
			null
	);

	private final Map<String, Sketch> sketches = new LinkedHashMap<>();

	/**
	 * Colours handed out by name hash, so two lines drawn from different stations are distinguishable on
	 * the map without asking the player to pick a colour. Deterministic: every client sees the same line
	 * in the same colour, and a reload does not reshuffle the palette.
	 */
	private static final int[] PALETTE = {
			0xFF4FC3F7, // light blue
			0xFFFFB74D, // orange
			0xFF81C784, // green
			0xFFE57373, // red
			0xFFBA68C8, // purple
			0xFFFFD54F, // amber
			0xFF4DB6AC, // teal
			0xFF90A4AE  // blue grey
	};

	public SketchData() {
	}

	public SketchData(List<Sketch> sketches) {
		for (Sketch sketch : sketches) {
			this.sketches.put(sketch.name(), sketch);
		}
	}

	public static SketchData get(MinecraftServer server) {
		return server.getDataStorage().computeIfAbsent(TYPE);
	}

	public List<Sketch> sketchList() {
		return new ArrayList<>(sketches.values());
	}

	public Optional<Sketch> byName(String name) {
		return Optional.ofNullable(sketches.get(name));
	}

	/**
	 * Appends a point to a line, creating the line on first use.
	 *
	 * @param color ink colour chosen in the pen UI for a <em>new</em> line (ARGB); ignored for an existing
	 *              line, which keeps its colour, and {@code 0} means "pick from the palette by name"
	 * @param kind  sea or air network; only read when the line is created, so a line never switches
	 *              network halfway through
	 */
	public Sketch appendPoint(String name, int x, int z, int color, SketchKind kind, boolean dashed,
			String dimension) {
		Sketch existing = sketches.get(name);
		List<Point> points = new ArrayList<>(existing == null ? List.of() : existing.points());
		points.add(new Point(x, z));
		int resolved;
		if (existing != null) {
			resolved = existing.color();
		} else if (color != 0) {
			resolved = (color >>> 24) == 0 ? color | 0xFF000000 : color;
		} else {
			resolved = colorFor(name);
		}
		SketchKind resolvedKind = existing == null ? kind : existing.kind();
		// 维度只在创建时决定：一条线中途换维度没有意义（点坐标分属两个世界）。
		String resolvedDimension = existing == null
				? (dimension == null || dimension.isBlank() ? "minecraft:overworld" : dimension)
				: existing.dimensionOrOverworld();
		int resolvedDashedFrom = existing == null ? -1 : existing.dashedFrom();
		if (existing != null && dashed && !existing.dashed() && resolvedDashedFrom < 0) {
			// 老段保持实线，从这次新增的第一个点开始虚线。
			resolvedDashedFrom = existing.points().size();
		}
		Sketch updated = new Sketch(name, resolved, resolvedKind, points, existing == null ? dashed : existing.dashed(),
				existing == null ? "" : existing.icon(), resolvedDimension,
				existing == null ? List.of() : existing.markersOrEmpty(), resolvedDashedFrom);
		sketches.put(name, updated);
		setDirty();
		return updated;
	}

	/**
	 * Removes the last vertex of a line - the pen's Backspace. A line with no vertices left is deleted,
	 * so an abandoned first click does not leave an invisible entry behind.
	 *
	 * @return true when something was removed
	 */
	public boolean removeLastPoint(String name) {
		Sketch existing = sketches.get(name);
		if (existing == null || existing.points().isEmpty()) {
			return false;
		}
		List<Point> points = new ArrayList<>(existing.points());
		points.remove(points.size() - 1);
		if (points.isEmpty()) {
			sketches.remove(name);
		} else {
			sketches.put(name, new Sketch(name, existing.color(), existing.kind(), points, existing.dashed(), existing.icon(), existing.dimensionOrOverworld(), existing.markersOrEmpty()));
		}
		setDirty();
		return true;
	}

	/**
	 * Reverses a line's vertices.
	 *
	 * <p>The pen can continue a line from either end, but points are always appended to the tail, so
	 * "continue from the head" first flips the stored order. Cheap (a line has tens of vertices) and it
	 * keeps the pen protocol a plain append.
	 *
	 * @return true when the line exists and has at least two vertices
	 */
	public boolean reverse(String name) {
		Sketch existing = sketches.get(name);
		if (existing == null || existing.points().size() < 2) {
			return false;
		}
		List<Point> points = new ArrayList<>(existing.points());
		java.util.Collections.reverse(points);
		sketches.put(name, new Sketch(name, existing.color(), existing.kind(), points, existing.dashed(), existing.icon(), existing.dimensionOrOverworld(), existing.markersOrEmpty()));
		setDirty();
		return true;
	}

	/** Stable colour for a line name; exposed for tests and for the command output. */
	public static int colorFor(String name) {
		int index = Math.floorMod(name.hashCode(), PALETTE.length);
		return PALETTE[index];
	}

	/** The colours offered in the pen's palette (client-side swatches). Do not modify the result. */
	public static int[] palette() {
		return PALETTE;
	}

	/** Marks a line as complete; kept for the UI to distinguish open and closed lines. */
	public void finish(String name) {
		Sketch existing = sketches.get(name);
		if (existing != null) {
			sketches.put(name, existing);
			setDirty();
		}
	}

	/** Inserts a manual point into a line at {@code index} (0 = head, size = tail). */
	public Sketch insertPoint(String name, int index, int x, int z) {
		Sketch existing = sketches.get(name);
		if (existing == null) {
			return null;
		}
		java.util.List<Point> points = new ArrayList<>(existing.points());
		int at = Math.max(0, Math.min(points.size(), index));
		points.add(at, new Point(x, z));
		Sketch updated = new Sketch(name, existing.color(), existing.kind(), points, existing.dashed(),
				existing.icon(), existing.dimensionOrOverworld(), existing.markersOrEmpty());
		sketches.put(name, updated);
		setDirty();
		return updated;
	}

	/**
	 * 在线路上加一个手动标记（地图上的小方块）。
	 *
	 * <p>标记不是折线顶点：折线点决定形状，标记只是"这里要标一下"的注释。
	 * 同一个位置 2 格内不会重复加。
	 *
	 * @return true 表示新增成功
	 */
	public boolean addMarker(String name, int x, int z) {
		Sketch existing = sketches.get(name);
		if (existing == null) {
			return false;
		}
		java.util.List<Point> markers = new ArrayList<>(existing.markersOrEmpty());
		for (Point marker : markers) {
			if (Math.hypot(marker.x() - x, marker.z() - z) <= 2.0) {
				return false;
			}
		}
		markers.add(new Point(x, z));
		sketches.put(name, new Sketch(name, existing.color(), existing.kind(), existing.points(),
				existing.dashed(), existing.icon(), existing.dimensionOrOverworld(), markers));
		setDirty();
		return true;
	}

	/** 删掉离 (x,z) 最近、且不超过 {@code radius} 格的手动标记。 */
	public boolean removeMarkerNear(String name, int x, int z, double radius) {
		Sketch existing = sketches.get(name);
		if (existing == null || existing.markersOrEmpty().isEmpty()) {
			return false;
		}
		java.util.List<Point> markers = new ArrayList<>(existing.markersOrEmpty());
		int best = -1;
		double bestDistance = radius * radius;
		for (int i = 0; i < markers.size(); i++) {
			Point marker = markers.get(i);
			double dx = marker.x() - x;
			double dz = marker.z() - z;
			double distance = dx * dx + dz * dz;
			if (distance <= bestDistance) {
				bestDistance = distance;
				best = i;
			}
		}
		if (best < 0) {
			return false;
		}
		markers.remove(best);
		sketches.put(name, new Sketch(name, existing.color(), existing.kind(), existing.points(),
				existing.dashed(), existing.icon(), existing.dimensionOrOverworld(), markers));
		setDirty();
		return true;
	}

	/** Sets a per-line map icon (item id), or clears it with an empty string. */	public boolean setIcon(String name, String icon) {
		Sketch existing = sketches.get(name);
		if (existing == null) {
			return false;
		}
		sketches.put(name, new Sketch(name, existing.color(), existing.kind(), existing.points(),
				existing.dashed(), icon, existing.dimensionOrOverworld(), existing.markersOrEmpty()));
		setDirty();
		return true;
	}

	/** Appends another line onto this one and removes the source line. */
	public boolean join(String target, String source, boolean reverse) {
		Sketch a = sketches.get(target);
		Sketch b = sketches.get(source);
		if (a == null || b == null || a.name().equals(b.name())) {
			return false;
		}
		java.util.List<Point> points = new ArrayList<>(a.points());
		java.util.List<Point> extra = new ArrayList<>(b.points());
		if (reverse) {
			java.util.Collections.reverse(extra);
		}
		points.addAll(extra);
		sketches.put(target, new Sketch(target, a.color(), a.kind(), points, a.dashed(), a.icon(),
				a.dimensionOrOverworld(), a.markersOrEmpty()));
		sketches.remove(source);
		setDirty();
		return true;
	}

	/** Moves one vertex of a line. */
	public boolean setPoint(String name, int index, int x, int z) {
		Sketch existing = sketches.get(name);
		if (existing == null || index < 0 || index >= existing.points().size()) {
			return false;
		}
		java.util.List<Point> points = new ArrayList<>(existing.points());
		points.set(index, new Point(x, z));
		sketches.put(name, new Sketch(name, existing.color(), existing.kind(), points,
				existing.dashed(), existing.icon(), existing.dimensionOrOverworld(), existing.markersOrEmpty()));
		setDirty();
		return true;
	}

	/** Removes one vertex of a line (endpoints can be removed too). */
	public boolean removePoint(String name, int index) {
		Sketch existing = sketches.get(name);
		if (existing == null || index < 0 || index >= existing.points().size()
				|| existing.points().size() <= 1) {
			return false;
		}
		java.util.List<Point> points = new ArrayList<>(existing.points());
		points.remove(index);
		sketches.put(name, new Sketch(name, existing.color(), existing.kind(), points,
				existing.dashed(), existing.icon(), existing.dimensionOrOverworld(), existing.markersOrEmpty()));
		setDirty();
		return true;
	}

	/** Renames a drawn line, keeping its colour, kind and points. */
	public boolean rename(String name, String newName) {
		Sketch existing = sketches.get(name);
		if (existing == null || sketches.containsKey(newName)) {
			return false;
		}
		sketches.remove(name);
		sketches.put(newName, new Sketch(newName, existing.color(), existing.kind(), existing.points(), existing.dashed(),
				existing.icon(), existing.dimensionOrOverworld(), existing.markersOrEmpty()));
		setDirty();
		return true;
	}

	public boolean clear(String name) {
		boolean removed = sketches.remove(name) != null;
		if (removed) {
			setDirty();
		}
		return removed;
	}
}
