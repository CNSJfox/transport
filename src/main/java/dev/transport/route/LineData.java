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
 * Named lines: an ordered list of recorded legs, e.g. "主枫航线" = 主城-枫丹 + 枫丹-沿海.
 *
 * <p>Segments (recordings) stay the atomic unit and may appear in several lines. A line is only a
 * management/display grouping: navigation still runs on the waypoint graph, so extending a line cannot
 * break a voyage. Branches are separate lines that share the common segment(s), which keeps this structure
 * a plain ordered list.
 */
public final class LineData extends SavedData {
	/** One leg of a line: the segment id plus whether this line sails it backwards. */
	public record Leg(String segment, boolean reverse) {
		public static final Codec<Leg> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.fieldOf("segment").forGetter(Leg::segment),
				Codec.BOOL.optionalFieldOf("reverse", false).forGetter(Leg::reverse)
		).apply(instance, Leg::new));
	}

	public record Line(String id, String name, List<Leg> legs) {
		public static final Codec<Line> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.fieldOf("id").forGetter(Line::id),
				Codec.STRING.optionalFieldOf("name", "").forGetter(Line::name),
				Leg.CODEC.listOf().optionalFieldOf("legs", List.of()).forGetter(Line::legs)
		).apply(instance, Line::new));

		public String displayName() {
			return name == null || name.isEmpty() ? id : name;
		}
	}

	public static final Codec<LineData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Line.CODEC.listOf().optionalFieldOf("lines", List.of()).forGetter(LineData::lineList)
	).apply(instance, LineData::new));

	public static final SavedDataType<LineData> TYPE = new SavedDataType<>(
			TransportMod.id("lines"),
			LineData::new,
			CODEC,
			null
	);

	private final Map<String, Line> lines = new LinkedHashMap<>();

	public LineData() {
	}

	public LineData(List<Line> lines) {
		for (Line line : lines) {
			this.lines.put(line.id(), line);
		}
	}

	public static LineData get(MinecraftServer server) {
		return server.getDataStorage().computeIfAbsent(TYPE);
	}

	public List<Line> lineList() {
		return new ArrayList<>(lines.values());
	}

	public Optional<Line> byId(String id) {
		return Optional.ofNullable(lines.get(id));
	}

	public Line put(Line line) {
		lines.put(line.id(), line);
		LineMapService.markDirty();
		setDirty();
		return line;
	}

	public boolean remove(String id) {
		boolean removed = lines.remove(id) != null;
		if (removed) {
			LineMapService.markDirty();
			setDirty();
		}
		return removed;
	}

	public boolean rename(String id, String name) {
		Line existing = lines.get(id);
		if (existing == null) {
			return false;
		}
		lines.put(id, new Line(id, name, existing.legs()));
		LineMapService.markDirty();
		setDirty();
		return true;
	}

	/** Appends a leg; refuses duplicates so a line cannot contain the same segment twice by accident. */
	public boolean extend(String id, String segment, boolean reverse) {
		Line existing = lines.get(id);
		if (existing == null || contains(existing, segment)) {
			return false;
		}
		List<Leg> legs = new ArrayList<>(existing.legs());
		legs.add(new Leg(segment, reverse));
		lines.put(id, new Line(id, existing.name(), legs));
		LineMapService.markDirty();
		setDirty();
		return true;
	}

	/** Inserts after an existing segment, so a branch can be spliced into the middle. */
	public boolean insertAfter(String id, String afterSegment, String segment, boolean reverse) {
		Line existing = lines.get(id);
		if (existing == null || contains(existing, segment)) {
			return false;
		}
		List<Leg> legs = new ArrayList<>(existing.legs());
		int index = -1;
		for (int i = 0; i < legs.size(); i++) {
			if (legs.get(i).segment().equals(afterSegment)) {
				index = i;
				break;
			}
		}
		if (index < 0) {
			return false;
		}
		legs.add(index + 1, new Leg(segment, reverse));
		lines.put(id, new Line(id, existing.name(), legs));
		LineMapService.markDirty();
		setDirty();
		return true;
	}

	public boolean detach(String id, String segment) {
		Line existing = lines.get(id);
		if (existing == null) {
			return false;
		}
		List<Leg> legs = new ArrayList<>(existing.legs());
		boolean removed = legs.removeIf(leg -> leg.segment().equals(segment));
		if (!removed) {
			return false;
		}
		lines.put(id, new Line(id, existing.name(), legs));
		LineMapService.markDirty();
		setDirty();
		return true;
	}

	public static boolean contains(Line line, String segment) {
		return line.legs().stream().anyMatch(leg -> leg.segment().equals(segment));
	}
}
