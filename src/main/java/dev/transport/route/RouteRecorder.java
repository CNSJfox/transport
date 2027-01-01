package dev.transport.route;

import dev.transport.TransportMod;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import dev.transport.util.Localizer;
import dev.transport.util.Tr;
import net.minecraft.ChatFormatting;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Records a route by watching an admin sail it.
 *
 * <p>Sampling rule: accumulate the distance actually travelled; start a new step whenever the heading
 * changed by more than {@value #TURN_THRESHOLD_DEG} degrees or the pending leg grew past
 * {@value #MAX_LEG_BLOCKS} blocks. That turns a hand-flown voyage into a handful of "turn to X, run Y"
 * instructions instead of one entry per tick, which is both compact and readable in {@code route info}.
 *
 * <p>Recording is only allowed to start and stop inside a harbour: a route whose ends are not harbours
 * cannot be navigated to, and it also keeps admins from accidentally recording a mid-ocean stretch.
 */
public final class RouteRecorder {
	private static final double TURN_THRESHOLD_DEG = 12.0;
	private static final double MAX_LEG_BLOCKS = 12.0;
	private static final double MIN_LEG_BLOCKS = 1.5;
	/** Absolute path sample spacing; steering follows these points. */
	private static final double PATH_SPACING = 4.0;

	private record Session(String routeId, String fromPort, String toPort, String author,
			List<RecordedRoute.RouteStep> steps, Vec3 lastPos, float legYaw, double pendingBlocks,
			Vec3 start, Map<String, Double> junctions, double travelled,
			java.util.List<Vec3> path) {
	}

	private static final Map<UUID, Session> SESSIONS = new HashMap<>();

	/** How close to a relay node counts as "at" it. Relays have no box, so a radius stands in for one. */
	private static final double RELAY_RADIUS = 24.0;
	/** How close to a waypoint counts as "at" it, for waypoint-to-waypoint legs. */
	private static final double WAYPOINT_RADIUS = 16.0;

	/**
	 * True when the player is at {@code nodeId}: within {@link #WAYPOINT_RADIUS} blocks of a waypoint,
	 * inside a harbour for a legacy harbour endpoint, or within {@link #RELAY_RADIUS} of a relay node.
	 */
	private static boolean atNode(ServerPlayer player, String nodeId) {
		var waypoint = WaypointData.get(player.level().getServer()).byId(nodeId);
		if (waypoint.isPresent()) {
			var w = waypoint.get();
			// Dimension is part of the identity: a waypoint at the same x/z in the nether is a different
			// place, and without this check a leg could be recorded against it by accident.
			String dimension = player.level().dimension().identifier().toString();
			if (!w.dimension().equals(dimension)) {
				return false;
			}
			double dx = w.x() - player.getX();
			double dz = w.z() - player.getZ();
			return Math.sqrt(dx * dx + dz * dz) <= WAYPOINT_RADIUS;
		}
		if (!nodeId.startsWith("#")) {
			return PortManager.portAt(player.level(), player.position()).isPresent();
		}
		var relay = RouteData.get(player.level().getServer()).relay(nodeId.substring(1));
		if (relay.isEmpty()) {
			return false;
		}
		var r = relay.get();
		double dx = r.x() - player.getX();
		double dz = r.z() - player.getZ();
		return Math.sqrt(dx * dx + dz * dz) <= RELAY_RADIUS;
	}

	private RouteRecorder() {
	}

	public static void clear() {
		SESSIONS.clear();
	}

	public static boolean isRecording(ServerPlayer player) {
		return SESSIONS.containsKey(player.getUUID());
	}

	/** @return false (with the reason in chat) when the player is not in a harbour or not sailing. */
	public static boolean start(ServerPlayer player, String routeId, String fromPortId, String toPortId) {
		if (!(player.getVehicle() instanceof AbstractBoat boat)) {
			Localizer.send(player, Tr.of("route.need_boat").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		if (!atNode(player, fromPortId)) {
			Localizer.send(player, Tr.of("route.need_harbour").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		SESSIONS.put(player.getUUID(), new Session(routeId, fromPortId, toPortId,
				player.getName().getString(), new ArrayList<>(), boat.position(),
				boat.getYRot(), 0.0, boat.position(), new HashMap<>(), 0.0,
				new java.util.ArrayList<>(java.util.List.of(boat.position()))));
		Localizer.send(player, Tr.of("route.recording_started", fromPortId, toPortId)
				.withStyle(ChatFormatting.AQUA));
		return true;
	}

	/** @return the finished route, or empty when the recording was discarded (not in a harbour). */
	public static Optional<RecordedRoute> stop(ServerPlayer player) {
		Session session = SESSIONS.remove(player.getUUID());
		if (session == null) {
			return Optional.empty();
		}
		if (!atNode(player, session.toPort())) {
			Localizer.send(player, Tr.of("route.stop_not_in_harbour").withStyle(ChatFormatting.YELLOW));
			return Optional.empty();
		}
		List<RecordedRoute.RouteStep> steps = new ArrayList<>(session.steps());
		if (session.pendingBlocks() >= MIN_LEG_BLOCKS) {
			steps.add(new RecordedRoute.RouteStep(session.legYaw(), session.pendingBlocks()));
		}
		if (steps.isEmpty()) {
			Localizer.send(player, Tr.of("route.empty").withStyle(ChatFormatting.YELLOW));
			return Optional.empty();
		}
		RecordedRoute route = new RecordedRoute(session.routeId(), session.fromPort(), session.toPort(),
				steps, session.author(), session.start(), session.junctions(), session.path());
		return Optional.of(route);
	}

	/** Samples every recording player once per server tick. */
	public static void tick(MinecraftServer server) {
		if (SESSIONS.isEmpty()) {
			return;
		}
		for (Map.Entry<UUID, Session> entry : new ArrayList<>(SESSIONS.entrySet())) {
			ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
			if (player == null) {
				SESSIONS.remove(entry.getKey());
				continue;
			}
			if (!(player.getVehicle() instanceof AbstractBoat boat)) {
				continue;
			}
			Session session = entry.getValue();
			Vec3 pos = boat.position();
			double dx = pos.x - session.lastPos().x;
			double dz = pos.z - session.lastPos().z;
			double moved = Math.sqrt(dx * dx + dz * dz);
			if (moved < 0.05) {
				continue;
			}
			float yaw = boat.getYRot();
			double turn = Math.abs(dev.transport.port.Geo.yawDelta(session.legYaw(), yaw));
			List<RecordedRoute.RouteStep> steps = new ArrayList<>(session.steps());
			double pending = session.pendingBlocks() + moved;
			float legYaw = session.legYaw();

			if (turn > TURN_THRESHOLD_DEG && pending >= MIN_LEG_BLOCKS) {
				steps.add(new RecordedRoute.RouteStep(legYaw, pending));
				pending = 0.0;
				legYaw = yaw;
			} else if (pending >= MAX_LEG_BLOCKS) {
				steps.add(new RecordedRoute.RouteStep(legYaw, pending));
				pending = 0.0;
				legYaw = yaw;
			}
			java.util.List<Vec3> path = session.path();
			Vec3 lastPoint = path.isEmpty() ? null : path.get(path.size() - 1);
			if (lastPoint == null || lastPoint.distanceTo(pos) >= PATH_SPACING) {
				path = new java.util.ArrayList<>(path);
				path.add(pos);
			}
			SESSIONS.put(entry.getKey(), new Session(session.routeId(), session.fromPort(), session.toPort(),
					session.author(), steps, pos, legYaw, pending, session.start(), session.junctions(),
					session.travelled() + moved, path));
		}
	}

	/**
	 * Marks a harbour as joining the route at the point the admin is standing at right now.
	 *
	 * <p>This is the manual junction: the admin sails the channel, and at the spot where a side harbour
	 * should connect they run {@code /Transport route mark <port>}. Storing the arc length (distance
	 * along the recording) rather than a coordinate means the junction follows the route if it is later
	 * adjusted.
	 */
	public static boolean mark(ServerPlayer player, String portId) {
		Session session = SESSIONS.get(player.getUUID());
		if (session == null) {
			Localizer.send(player, Tr.of("route.not_recording").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		double arc = 0.0;
		for (RecordedRoute.RouteStep step : session.steps()) {
			arc += step.blocks();
		}
		arc += session.pendingBlocks();
		Map<String, Double> junctions = new HashMap<>(session.junctions());
		junctions.put(portId, arc);
		SESSIONS.put(player.getUUID(), new Session(session.routeId(), session.fromPort(), session.toPort(),
				session.author(), session.steps(), session.lastPos(), session.legYaw(),
				session.pendingBlocks(), session.start(), junctions, session.travelled(), session.path()));
		Localizer.send(player, Tr.of("route.marked", portId, String.format("%.0f", arc))
				.withStyle(ChatFormatting.AQUA));
		return true;
	}

	/**
	 * Drops a relay node where the boat is right now.
	 *
	 * <p>Relays are how a long coast gets recorded in pieces: sail A to the relay, stop, then start a
	 * fresh recording from the relay. They are intentionally not harbours - no navigation target, no map
	 * marker - so they cannot confuse routing.
	 */
	public static boolean relayAt(ServerPlayer player, String name) {
		if (!(player.getVehicle() instanceof AbstractBoat boat)) {
			Localizer.send(player, Tr.of("route.need_boat").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		RouteData.get(player.level().getServer()).putRelay(new RouteData.Relay(name,
				player.level().dimension().identifier().toString(),
				boat.getX(), boat.getY(), boat.getZ()));
		Localizer.send(player, Tr.of("route.relay_set", name,
				String.format("%.1f %.1f %.1f", boat.getX(), boat.getY(), boat.getZ()))
				.withStyle(ChatFormatting.AQUA));
		return true;
	}

	/** Applies a finished recording to storage. */
	public static void save(MinecraftServer server, RecordedRoute route) {
		RouteData.get(server).put(route);
		TransportMod.LOGGER.info("[transport] route recorded: {} ({} -> {}, {} steps, {} blocks)",
				route.id(), route.fromPort(), route.toPort(), route.steps().size(),
				String.format("%.0f", route.totalBlocks()));
	}
}
