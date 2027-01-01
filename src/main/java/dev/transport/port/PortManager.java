package dev.transport.port;

import dev.transport.util.Localizer;
import dev.transport.net.GuidePayload;
import dev.transport.util.Tr;
import dev.transport.net.TransportNetwork;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The only place that mutates harbour data. Every write funnels through here so the
 * {@code setDirty()} contract can never be forgotten, and so navigation state stays in sync.
 */
public final class PortManager {
	private PortManager() {
	}

	// ---- navigation state (volatile, not persisted: a relog should not auto-steer) ----
	private static final Map<UUID, String> NAV = new HashMap<>();
	/** Remaining stopovers for the current voyage, per player. */
	private static final Map<UUID, java.util.Deque<Port>> HOPS = new java.util.HashMap<>();

	// ---- reads ----

	public static List<Port> all(MinecraftServer server) {
		return PortData.get(server).snapshot();
	}

	/** Airports are harbours reachable only by air; their ids are kept in the same data file. */
	public static boolean isAirport(MinecraftServer server, String id) {
		return PortData.get(server).isAirport(Port.normalizeId(id));
	}

	/**
	 * Creates an airport around the given marker.
	 *
	 * <p>Shape: a 20 x 20 footprint centred on the marker, 10 blocks tall starting at the marker's own Y.
	 * The happy ghast parks <b>3 blocks above</b> the marker, so the marker is the floor you aim at, not
	 * the hover point.
	 */
	public static void createAirport(MinecraftServer server, String rawId, String name,
			net.minecraft.world.phys.Vec3 marker, net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension) {
		String id = Port.normalizeId(rawId);
		net.minecraft.core.BlockPos block = net.minecraft.core.BlockPos.containing(marker);
		net.minecraft.world.phys.AABB area = net.minecraft.world.phys.AABB.ofSize(
				new net.minecraft.world.phys.Vec3(block.getX() + 0.5, block.getY() + 5.0, block.getZ() + 0.5),
				20.0, 10.0, 20.0);
		net.minecraft.core.BlockPos dock = block.offset(0, 3, 0);
		Port port = new Port(id, dimension, name, area, dock, 0.0F, 100,
				net.minecraft.world.phys.Vec3.ZERO);
		PortData.get(server).putAirport(port);
		broadcastMarkers(server);
	}

	public static java.util.List<Port> airports(MinecraftServer server) {
		return PortData.get(server).airportList().stream()
				.map(id -> PortData.get(server).byId(id))
				.flatMap(java.util.Optional::stream)
				.toList();
	}

	public static Optional<Port> byId(MinecraftServer server, String id) {
		return PortData.get(server).byId(Port.normalizeId(id));
	}

	public static List<Port> inDimension(MinecraftServer server, ResourceKey<Level> dimension) {
		List<Port> out = new ArrayList<>();
		for (Port port : all(server)) {
			if (port.dimension().equals(dimension)) {
				out.add(port);
			}
		}
		return out;
	}

	/** Nearest port whose trigger volume contains {@code pos}, if any. */
	public static Optional<Port> portAt(ServerLevel level, Vec3 pos) {
		Port best = null;
		double bestDist = Double.MAX_VALUE;
		for (Port port : inDimension(level.getServer(), level.dimension())) {
			if (!port.contains(pos)) {
				continue;
			}
			double d = port.horizontalDistanceTo(pos);
			if (d < bestDist) {
				bestDist = d;
				best = port;
			}
		}
		return Optional.ofNullable(best);
	}

	// ---- writes ----

	/**
	 * Creates a port from two explicit corner coordinates (a fixed box, not "where I happen to stand").
	 *
	 * <p>Corners may be given in any order; each axis is normalised with min/max. The dock anchor is the
	 * block at the box centre on its bottom layer, unless the caller passes one.
	 */
	public static Port createBox(MinecraftServer server, ResourceKey<Level> dimension, String rawId, String name,
								 double x1, double y1, double z1, double x2, double y2, double z2,
								 float exitYaw, net.minecraft.core.BlockPos dockOrNull) {
		AABB area = box(x1, y1, z1, x2, y2, z2);
		Vec3 center = area.getCenter();
		net.minecraft.core.BlockPos dock = dockOrNull != null
				? dockOrNull
				: net.minecraft.core.BlockPos.containing(center.x, area.minY, center.z);
		Port port = new Port(Port.normalizeId(rawId), dimension, name, area, dock, exitYaw, 100,
					net.minecraft.world.phys.Vec3.ZERO);
		PortData data = PortData.get(server);
		data.put(port);
		data.setDirty();
		broadcastMarkers(server);
		return port;
	}

	/** Replaces a port's trigger box with two fixed corners; dock and heading are kept. */
	public static boolean setBox(MinecraftServer server, String rawId,
								 double x1, double y1, double z1, double x2, double y2, double z2) {
		PortData data = PortData.get(server);
		Optional<Port> existing = data.byId(Port.normalizeId(rawId));
		if (existing.isEmpty()) {
			return false;
		}
		Port port = existing.get();
		AABB area = box(x1, y1, z1, x2, y2, z2);
		data.put(port.withArea(area,
				net.minecraft.core.BlockPos.containing(area.getCenter().x, area.minY, area.getCenter().z),
				port.exitYaw()));
		data.setDirty();
		broadcastMarkers(server);
		return true;
	}

	/** A box from two corners, normalised so min &lt;= max on every axis. */
	public static AABB box(double x1, double y1, double z1, double x2, double y2, double z2) {
		return new AABB(
				Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2),
				Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2)
		);
	}

	/**
	 * Creates a port anchored on a position with X/Z half-extents. Kept for the "stand here and size it"
	 * path; {@link #createBox} is the fixed-coordinate one.
	 */
	public static Port create(MinecraftServer server, ResourceKey<Level> dimension, String rawId, String name,
							  Vec3 center, double sizeX, double sizeZ, float exitYaw,
							  net.minecraft.core.BlockPos dock) {
		Port port = new Port(
				Port.normalizeId(rawId),
				dimension,
				name,
				AABB.ofSize(center, sizeX * 2.0, 32.0, sizeZ * 2.0),
				dock,
				exitYaw,
				100,
				null
		);
		PortData data = PortData.get(server);
		data.put(port);
		data.setDirty();
		broadcastMarkers(server);
		return port;
	}

	/** Rename a harbour. Free-form text (中文 / spaces) is fine; ids stay ASCII. */
	/** Sets or clears the manual docking point (null = derive it from the harbour's water). */
	public static boolean setStop(MinecraftServer server, String rawId, net.minecraft.world.phys.Vec3 stop) {
		PortData data = PortData.get(server);
		java.util.Optional<Port> found = byId(server, rawId);
		if (found.isEmpty()) {
			return false;
		}
		data.put(found.get().withStop(stop));
		data.setDirty();
		broadcastMarkers(server);
		return true;
	}

	public static boolean rename(MinecraftServer server, String rawId, String name) {
		PortData data = PortData.get(server);
		Optional<Port> existing = data.byId(Port.normalizeId(rawId));
		if (existing.isEmpty()) {
			return false;
		}
		data.put(existing.get().withName(name));
		data.setDirty();
		broadcastMarkers(server);
		return true;
	}

	/** Resize the trigger rectangle around the existing anchor, keeping dock/heading/links. */
	public static boolean setSize(MinecraftServer server, String rawId, double sizeX, double sizeZ) {
		PortData data = PortData.get(server);
		Optional<Port> existing = data.byId(Port.normalizeId(rawId));
		if (existing.isEmpty()) {
			return false;
		}
		Port port = existing.get();
		data.put(port.withArea(
				AABB.ofSize(port.center(), sizeX * 2.0, port.area().getYsize(), sizeZ * 2.0),
				port.dock(),
				port.exitYaw()
		));
		data.setDirty();
		broadcastMarkers(server);
		return true;
	}

	public static boolean remove(MinecraftServer server, String id) {
		PortData data = PortData.get(server);
		String key = Port.normalizeId(id);
		Optional<Port> removed = data.remove(key);
		if (removed.isEmpty()) {
			return false;
		}
		// An airport lives in a second index; leaving the id there would keep a ghost flag for a port
		// that no longer exists (and a later port with the same id would silently become an airport).
		if (data.isAirport(key)) {
			data.removeAirport(key);
		}
		data.setDirty();
		NAV.values().removeIf(key::equals);
		// Waypoint links belong to this harbour: leaving them behind would make a re-created id silently
		// re-enter the network.
		dev.transport.route.WaypointData.get(server).unlinkPort(key);
		broadcastMarkers(server);
		return true;
	}

	/**
	 * Symmetric link: A->B and B->A. A harbour network is undirected in practice, and an
	 * asymmetric entry is a support ticket waiting to happen.
	 */
	// ---- navigation ----

	public static Optional<String> navTargetId(ServerPlayer player) {
		return Optional.ofNullable(NAV.get(player.getUUID()));
	}

	public static Optional<Port> navTarget(MinecraftServer server, ServerPlayer player) {
		return navTargetId(player).flatMap(id -> byId(server, id));
	}

	public static void startNav(ServerPlayer player, Port port) {
		NAV.put(player.getUUID(), port.id());
		// A new voyage restarts the recording follower; keeping the "finished" flag made a route usable
		// exactly once.
		dev.transport.route.RouteNavigator.forget(player.getUUID());
		TransportNetwork.sendTo(player, GuidePayload.of(port.center(), dev.transport.ship.AutopilotService.isEngaged(player)));
	}

	/** Replaces the remaining stopovers for this voyage. */
	public static void setHops(ServerPlayer player, java.util.List<Port> hops) {
		if (hops == null || hops.isEmpty()) {
			HOPS.remove(player.getUUID());
			return;
		}
		HOPS.put(player.getUUID(), new java.util.ArrayDeque<>(hops));
	}

	public static java.util.List<Port> hops(ServerPlayer player) {
		java.util.Deque<Port> deque = HOPS.get(player.getUUID());
		return deque == null ? java.util.List.of() : java.util.List.copyOf(deque);
	}

	/** Pops the next stopover and points the navigation at it; empty when this was the last one. */
	public static java.util.Optional<Port> advanceHop(ServerPlayer player) {
		java.util.Deque<Port> deque = HOPS.get(player.getUUID());
		if (deque == null || deque.isEmpty()) {
			return java.util.Optional.empty();
		}
		Port next = deque.poll();
		if (deque.isEmpty()) {
			HOPS.remove(player.getUUID());
		}
		startNav(player, next);
		return java.util.Optional.of(next);
	}

	public static void stopNav(ServerPlayer player) {
		if (NAV.remove(player.getUUID()) != null) {
			dev.transport.ship.AutopilotService.disengage(player, null);
			TransportNetwork.sendTo(player, GuidePayload.cleared());
		}
	}

	public static void clearAll() {
		NAV.clear();
	}

	/** Called on a timer: re-sends the target so a client that reconnected mid-voyage stays in sync. */
	public static void refreshNav(MinecraftServer server) {
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			String id = NAV.get(player.getUUID());
			if (id == null) {
				continue;
			}
			Port port = byId(server, id).orElse(null);
			if (port == null) {
				NAV.remove(player.getUUID());
		HOPS.remove(player.getUUID());
		dev.transport.route.RouteNavigator.forget(player.getUUID());
				TransportNetwork.sendTo(player, GuidePayload.cleared());
				continue;
			}
			// Guidance is same-dimension only: a boat cannot sail to another dimension.
			if (player.level().dimension().equals(port.dimension())) {
				TransportNetwork.sendTo(player, GuidePayload.of(port.center(),
						dev.transport.ship.AutopilotService.isEngaged(player)));
			} else {
				TransportNetwork.sendTo(player, GuidePayload.cleared());
			}
		}
	}

	// ---- client markers ----

	/** Snapshot of all ports in the shape the client (HUD / map mods) needs. */
	public static dev.transport.net.PortsPayload markerPayload(MinecraftServer server) {
		java.util.List<dev.transport.net.PortsPayload.Entry> entries = new ArrayList<>();
		for (Port port : all(server)) {
			Vec3 center = port.center();
			entries.add(new dev.transport.net.PortsPayload.Entry(
					port.id(),
					port.name(),
					port.dimension().identifier().toString(),
					(int) Math.floor(center.x),
					(int) Math.floor(center.y),
					(int) Math.floor(center.z),
					isAirport(server, port.id())
			));
		}
		return new dev.transport.net.PortsPayload(entries);
	}

	/** Push fresh markers to everyone. Called after every mutation. */
	public static void broadcastMarkers(MinecraftServer server) {
		TransportNetwork.broadcastPorts(server, markerPayload(server));
	}

	// ---- presentation ----

	/** Right-click panel: title, other ports with bearing/distance, and clickable nav buttons. */
	public static void showDockMenu(ServerPlayer player, Port port) {
		MinecraftServer server = player.level().getServer();
		Localizer.send(player, header(port));

		List<Port> targets = new ArrayList<>();
		for (Port candidate : all(server)) {
			if (!candidate.id().equals(port.id())) {
				targets.add(candidate);
			}
		}
		targets.sort(Comparator
				.comparing((Port candidate) -> !candidate.dimension().equals(port.dimension()))
				.thenComparingDouble(candidate -> candidate.horizontalDistanceTo(player.position())));

		if (targets.isEmpty()) {
			Localizer.send(player, Tr.of("panel.no_others").withStyle(ChatFormatting.GRAY));
		}

		Vec3 eye = player.position();
		int shown = 0;
		for (Port target : targets) {
			if (shown++ >= 12) {
				Localizer.send(player, Tr.of("panel.more", targets.size() - 12).withStyle(ChatFormatting.DARK_GRAY));
				break;
			}
			Localizer.send(player, line(port, target, eye));
		}

		Optional<Port> current = navTarget(server, player);
		if (current.isPresent()) {
			Localizer.send(player, Tr.of("panel.current_route", current.get().name())
					.withStyle(ChatFormatting.YELLOW)
					.append(button(Tr.of("button.autopilot"), "/Transport autopilot", ChatFormatting.AQUA, Tr.of("button.autopilot.hover")))
					.append(" ")
					.append(button(Tr.of("button.cancel"), "/Transport stop", ChatFormatting.RED, Tr.of("button.cancel.hover"))));
		} else {
			Localizer.send(player, Tr.of("panel.hint").withStyle(ChatFormatting.DARK_GRAY));
		}
	}

	public static void sendArrival(ServerPlayer player, Port port) {
		Localizer.send(player, Tr.of("msg.arrive", port.name(), port.id())
				.withStyle(ChatFormatting.AQUA));
	}

	public static void sendDeparture(ServerPlayer player, Port port) {
		Localizer.send(player, Tr.of("msg.depart", port.name(), Geo.cardinal(port.exitYaw()))
				.withStyle(ChatFormatting.GRAY));
	}

	private static Component header(Port port) {
		MutableComponent title = Tr.of("panel.title", port.name()).withStyle(ChatFormatting.GOLD);
		MutableComponent sub = Tr.of("panel.sub", port.id(), Geo.cardinal(port.exitYaw()))
				.withStyle(ChatFormatting.DARK_GRAY);
		return title.append("\n").append(sub);
	}

	private static Component line(Port from, Port target, Vec3 eye) {
		boolean sameDim = from.dimension().equals(target.dimension());
		Component where = sameDim
				? Geo.describe(target.horizontalDistanceTo(eye), target.bearingFrom(eye))
				: Tr.of("panel.other_dimension", target.dimension().identifier().toString());
		MutableComponent text = Tr.of("panel.entry", target.name())
				.withStyle(ChatFormatting.WHITE)
				.append(where.copy().withStyle(ChatFormatting.GRAY));
		if (sameDim) {
			text.append(" ").append(button(Tr.of("button.nav"), "/Transport nav " + target.id(), ChatFormatting.GREEN,
					Tr.of("button.nav.hover", target.name())));
		}
		return text;
	}

	private static Component button(Component label, String command, ChatFormatting color, Component hover) {
		return label.copy().withStyle(style -> style
				.withColor(color)
				.withClickEvent(new ClickEvent.RunCommand(command))
				.withHoverEvent(new HoverEvent.ShowText(hover)));
	}
}
