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
 * Recorded routes plus the "port C joins route A→B" links, stored server-wide in
 * {@code world/data/transport/routes.dat}.
 */
public final class RouteData extends SavedData {
	public static final Codec<RouteData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			RecordedRoute.CODEC.listOf().optionalFieldOf("routes", List.of()).forGetter(RouteData::routeList),
			Codec.unboundedMap(Codec.STRING, Codec.STRING).optionalFieldOf("links", Map.of())
					.forGetter(RouteData::linkMap),
			Relay.CODEC.listOf().optionalFieldOf("relays", List.of()).forGetter(RouteData::relayList)
	).apply(instance, RouteData::new));

	/**
	 * A relay node: a named point that behaves like a harbour for recordings but is deliberately not a
	 * harbour - you cannot navigate to it and it never appears on the map. It exists so a long coast can
	 * be recorded in pieces: sail A to the relay, stop, then start a new recording from the relay.
	 */
	public record Relay(String name, String dimension, double x, double y, double z) {
		public static final Codec<Relay> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.fieldOf("name").forGetter(Relay::name),
				Codec.STRING.fieldOf("dimension").forGetter(Relay::dimension),
				Codec.DOUBLE.fieldOf("x").forGetter(Relay::x),
				Codec.DOUBLE.fieldOf("y").forGetter(Relay::y),
				Codec.DOUBLE.fieldOf("z").forGetter(Relay::z)
		).apply(instance, Relay::new));
	}

	private final Map<String, Relay> relays = new LinkedHashMap<>();

	public void putRelay(Relay relay) {
		relays.put(relay.name(), relay);
		setDirty();
	}

	public java.util.Optional<Relay> relay(String name) {
		return java.util.Optional.ofNullable(relays.get(name));
	}

	public boolean removeRelay(String name) {
		boolean removed = relays.remove(name) != null;
		if (removed) {
			setDirty();
		}
		return removed;
	}

	/** Nearest relay within {@code radius} blocks, if any. */
	public java.util.Optional<Relay> relayNear(String dimension, double x, double z, double radius) {
		return relays.values().stream()
				.filter(relay -> relay.dimension().equals(dimension))
				.filter(relay -> {
					double dx = relay.x() - x;
					double dz = relay.z() - z;
					return Math.sqrt(dx * dx + dz * dz) <= radius;
				})
				.findFirst();
	}

	public java.util.List<Relay> relayList() {
		return new ArrayList<>(relays.values());
	}

	public static final SavedDataType<RouteData> TYPE = new SavedDataType<>(
			TransportMod.id("routes"),
			RouteData::new,
			CODEC,
			// No data fixer: DataFixTypes.LEVEL is meant for vanilla level data. Handing our own schema
			// to it meant that every Minecraft/data-version bump ran a fixer over our NBT that did not
			// understand it - the decode failed, the game wrote back an empty set, and the harbours were
			// gone. Saved data that we own the schema for must not be "fixed".
			null
	);

	private final Map<String, RecordedRoute> routes = new LinkedHashMap<>();
	private final Map<String, String> links = new LinkedHashMap<>();

	public RouteData() {
	}

	public RouteData(List<RecordedRoute> routes, Map<String, String> links, List<Relay> relays) {
		for (RecordedRoute route : routes) {
			this.routes.put(route.id(), route);
		}
		this.links.putAll(links);
		for (Relay relay : relays) {
			this.relays.put(relay.name(), relay);
		}
	}

	public static RouteData get(MinecraftServer server) {
		return server.getDataStorage().computeIfAbsent(TYPE);
	}

	public List<RecordedRoute> routeList() {
		return new ArrayList<>(routes.values());
	}

	public Map<String, String> linkMap() {
		return Map.copyOf(links);
	}

	/** Bumped on every structural change, for the shared NetworkGraph cache. */
	private int revision;

	public int revision() {
		return revision;
	}

	public void put(RecordedRoute route) {
		routes.put(route.id(), route);
		revision++;
		setDirty();
	}

	/**
	 * Rebinds a recording's endpoints to different nodes (waypoint model), keeping the sailed geometry.
	 *
	 * <p>Used by {@code /Transport route endpoints} for a leg that was sailed before its waypoints were
	 * created: the channel is the expensive part, the endpoints are just labels.
	 */
	public java.util.Optional<RecordedRoute> setEndpoints(String id, String from, String to) {
		RecordedRoute existing = routes.get(id);
		if (existing == null) {
			return java.util.Optional.empty();
		}
		RecordedRoute updated = new RecordedRoute(existing.id(), from, to, existing.steps(),
				existing.author(), existing.start(), existing.junctions(), existing.path());
		routes.put(id, updated);
		revision++;
		setDirty();
		return java.util.Optional.of(updated);
	}

	public boolean remove(String id) {
		boolean removed = routes.remove(id) != null;
		links.values().removeIf(id::equals);
		if (removed) {
			revision++;
			setDirty();
		}
		return removed;
	}

	public Optional<RecordedRoute> byId(String id) {
		return Optional.ofNullable(routes.get(id));
	}

	/**
	 * A route usable for {@code fromPort -> toPort}: either recorded in that direction, or recorded the
	 * other way and reversed. Harbour routes are bidirectional, so admins record a channel once.
	 */
	public Optional<RecordedRoute> between(String fromPort, String toPort) {
		Optional<RecordedRoute> direct = routes.values().stream()
				.filter(route -> route.fromPort().equals(fromPort) && route.toPort().equals(toPort))
				.findFirst();
		if (direct.isPresent()) {
			return direct;
		}
		return routes.values().stream()
				.filter(route -> route.fromPort().equals(toPort) && route.toPort().equals(fromPort))
				.findFirst()
				.map(RecordedRoute::reversed);
	}

	/** Any recording that has this harbour as one of its endpoints. */
	public java.util.Optional<RecordedRoute> routeTouching(String portId) {
		return routes.values().stream()
				.filter(route -> route.fromPort().equals(portId) || route.toPort().equals(portId))
				.findFirst();
	}

	public void link(String portId, String routeId) {
		links.put(portId, routeId);
		setDirty();
	}

	public void unlink(String portId) {
		if (links.remove(portId) != null) {
			setDirty();
		}
	}

	public Optional<RecordedRoute> linkedRoute(String portId) {
		String routeId = links.get(portId);
		return routeId == null ? Optional.empty() : byId(routeId);
	}

	/** A linked route that actually leads to {@code targetPortId}, reversed when it was recorded the
	 *  other way round. */
	public Optional<RecordedRoute> linkedRouteTo(String portId, String targetPortId) {
		return linkedRoute(portId)
				.flatMap(route -> route.toPort().equals(targetPortId) ? Optional.of(route)
						: route.fromPort().equals(targetPortId) ? Optional.of(route.reversed())
						: Optional.empty());
	}
}
