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
 * Waypoints: the nodes of the sailing network.
 *
 * <p>This is the model the network is moving to: a <b>waypoint</b> is a bare point on the water (a river
 * mouth, a bridge, a fork), a <b>leg</b> is a recording between two waypoints, and a <b>harbour</b> merely
 * links to one or more waypoints as its entrance. Waypoints - not harbours - carry the graph, so a channel
 * junction is a waypoint instead of a harbour that happens to sit on the line.
 *
 * <p>Harbour links are a many-to-many map ({@code portId -> [waypointId]}): one harbour can have several
 * entrances, and a waypoint can serve several harbours. Links are made explicitly
 * ({@code /Transport waypoint link}); creation never guesses, it only suggests the nearest waypoint.
 */
public final class WaypointData extends SavedData {
	/** Sea nodes join the sailed network; air nodes belong to the airport network. */
	public enum Kind {
		SEA,
		AIR;

		public static final Codec<Kind> CODEC = Codec.STRING.xmap(
				name -> "air".equalsIgnoreCase(name) ? AIR : SEA,
				kind -> kind.name().toLowerCase(java.util.Locale.ROOT));

		public Kind next() {
			return this == SEA ? AIR : SEA;
		}
	}

	/** One node. {@code dimension} is a string so the codec stays independent of the registry. */
	public record Waypoint(String id, String name, String dimension, double x, double y, double z,
			Kind kind) {
		public static final Codec<Waypoint> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.fieldOf("id").forGetter(Waypoint::id),
				Codec.STRING.optionalFieldOf("name", "").forGetter(Waypoint::name),
				Codec.STRING.fieldOf("dimension").forGetter(Waypoint::dimension),
				Codec.DOUBLE.fieldOf("x").forGetter(Waypoint::x),
				Codec.DOUBLE.fieldOf("y").forGetter(Waypoint::y),
				Codec.DOUBLE.fieldOf("z").forGetter(Waypoint::z),
				// Missing kind = sea, so waypoints created before the air network keep loading.
				Kind.CODEC.optionalFieldOf("kind", Kind.SEA).forGetter(Waypoint::kind)
		).apply(instance, Waypoint::new));

		public String displayName() {
			return name == null || name.isEmpty() ? id : name;
		}
	}

	public static final Codec<WaypointData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Waypoint.CODEC.listOf().optionalFieldOf("waypoints", List.of())
					.forGetter(WaypointData::waypointList),
			Codec.unboundedMap(Codec.STRING, Codec.STRING.listOf())
					.optionalFieldOf("links", Map.of()).forGetter(WaypointData::linkMap),
			Codec.STRING.listOf().optionalFieldOf("edges", List.of()).forGetter(WaypointData::edgeKeys)
	).apply(instance, WaypointData::new));

	public static final SavedDataType<WaypointData> TYPE = new SavedDataType<>(
			TransportMod.id("waypoints"),
			WaypointData::new,
			CODEC,
			null
	);

	private final Map<String, Waypoint> waypoints = new LinkedHashMap<>();
	private final Map<String, List<String>> links = new LinkedHashMap<>();
	/** Frozen automatic edges ("a|b"), kept across rule changes. */
	private final List<String> edgeKeys = new ArrayList<>();

	public WaypointData() {
	}

	public WaypointData(List<Waypoint> waypoints, Map<String, List<String>> links, List<String> edges) {
		for (Waypoint waypoint : waypoints) {
			this.waypoints.put(waypoint.id(), waypoint);
		}
		links.forEach((port, ids) -> this.links.put(port, new ArrayList<>(ids)));
		this.edgeKeys.addAll(edges);
	}

	public List<String> edgeKeys() {
		return new ArrayList<>(edgeKeys);
	}

	/** Freezes an automatic edge so later rule/radius changes cannot drop it. */
	public boolean lockEdge(String a, String b) {
		String key = a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
		if (edgeKeys.contains(key)) {
			return false;
		}
		edgeKeys.add(key);
		revision++;
		setDirty();
		return true;
	}

	public boolean unlockEdge(String a, String b) {
		String key = a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
		boolean removed = edgeKeys.remove(key);
		if (removed) {
			revision++;
			setDirty();
		}
		return removed;
	}

	public static WaypointData get(MinecraftServer server) {
		return server.getDataStorage().computeIfAbsent(TYPE);
	}

	public List<Waypoint> waypointList() {
		return new ArrayList<>(waypoints.values());
	}

	public Map<String, List<String>> linkMap() {
		return links;
	}

	public Optional<Waypoint> byId(String id) {
		return Optional.ofNullable(waypoints.get(id));
	}

	/** Bumped on every structural change, so visibility caches can be invalidated cheaply. */
	private int revision;

	public int revision() {
		return revision;
	}

	public Waypoint put(Waypoint waypoint) {
		waypoints.put(waypoint.id(), waypoint);
		revision++;
		setDirty();
		return waypoint;
	}

	public boolean remove(String id) {
		boolean removed = waypoints.remove(id) != null;
		if (removed) {
			links.values().forEach(ids -> ids.remove(id));
			revision++;
			setDirty();
		}
		return removed;
	}

	public boolean rename(String id, String name) {
		Waypoint existing = waypoints.get(id);
		if (existing == null) {
			return false;
		}
		waypoints.put(id, new Waypoint(existing.id(), name, existing.dimension(), existing.x(),
				existing.y(), existing.z(), existing.kind()));
		setDirty();
		return true;
	}

	public List<String> linksOf(String portId) {
		return new ArrayList<>(links.getOrDefault(portId, List.of()));
	}

	/** Switches a node between the sea and air networks. */
	public boolean setKind(String id, Kind kind) {
		Waypoint existing = waypoints.get(id);
		if (existing == null) {
			return false;
		}
		waypoints.put(id, new Waypoint(existing.id(), existing.name(), existing.dimension(),
				existing.x(), existing.y(), existing.z(), kind));
		revision++;
		setDirty();
		return true;
	}

	public boolean link(String portId, String waypointId) {
		if (!waypoints.containsKey(waypointId)) {
			return false;
		}
		List<String> ids = links.computeIfAbsent(portId, key -> new ArrayList<>());
		if (ids.contains(waypointId)) {
			return false;
		}
		ids.add(waypointId);
		setDirty();
		return true;
	}

	public boolean unlink(String portId, String waypointId) {
		List<String> ids = links.get(portId);
		if (ids == null || !ids.remove(waypointId)) {
			return false;
		}
		if (ids.isEmpty()) {
			links.remove(portId);
		}
		setDirty();
		return true;
	}

	public void unlinkPort(String portId) {
		if (links.remove(portId) != null) {
			setDirty();
		}
	}

	/** Nearest waypoint in a dimension, for the "link this harbour" suggestion. */
	public Optional<Waypoint> nearest(String dimension, double x, double z, double radius) {
		Waypoint best = null;
		double bestDistance = radius * radius;
		for (Waypoint waypoint : waypoints.values()) {
			if (!waypoint.dimension().equals(dimension)) {
				continue;
			}
			double dx = waypoint.x() - x;
			double dz = waypoint.z() - z;
			double distance = dx * dx + dz * dz;
			if (distance <= bestDistance) {
				bestDistance = distance;
				best = waypoint;
			}
		}
		return Optional.ofNullable(best);
	}
}
