package dev.transport.route;

import dev.transport.TransportConfig;
import dev.transport.util.Localizer;
import dev.transport.util.Tr;
import net.minecraft.ChatFormatting;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import dev.transport.ship.NavMath;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Flies a boat along a recorded route: turn to the recorded heading, run the recorded distance.
 *
 * <p>This is deliberately not a pathfinder. The whole point of recording an admin's own voyage is that
 * the boat copies it exactly - through the channel they chose, round the sandbank they know about, past
 * the jetty that A* would happily sail into. Steering therefore follows the steps verbatim, and the
 * existing arrival check in {@code AutopilotService} ends the trip.
 */
public final class RouteNavigator {
	private record State(String routeId, int index, double remaining, double travelled) {
	}

	/** Progress along the absolute path, used instead of the step feed when one is available. */
	private static final Map<UUID, Integer> PATH_INDEX = new HashMap<>();

	/** A recorded route plus the stretch of it this voyage needs. */
	public record Plan(RecordedRoute route, double startArc, double stopArc) {
	}

	private static final Map<UUID, State> STATE = new HashMap<>();
	/**
	 * The plan chosen when the voyage started.
	 *
	 * <p>Latching matters: {@link #planFor} can only work out a plan while the player is inside a
	 * harbour, so re-planning every tick made the voyage die the moment the boat left the port box -
	 * "playback works until you leave the harbour".
	 */
	private static final Map<UUID, Plan> ACTIVE = new HashMap<>();
	/** The chain of recordings the current voyage is following, and how far along it is. */
	private static final Map<UUID, java.util.List<RouteGraph.Leg>> VOYAGE = new HashMap<>();
	private static final Map<UUID, Integer> LEG = new HashMap<>();

	private RouteNavigator() {
	}

	public static void clear() {
		STATE.clear();
		ACTIVE.clear();
		PATH_INDEX.clear();
	}

	public static void forget(UUID player) {
		STATE.remove(player);
		ACTIVE.remove(player);
		VOYAGE.remove(player);
		LEG.remove(player);
		PATH_INDEX.remove(player);
	}

	public static void setVoyage(UUID player, java.util.List<RouteGraph.Leg> legs) {
		VOYAGE.put(player, java.util.List.copyOf(legs));
		LEG.put(player, 0);
		ACTIVE.remove(player);
		STATE.remove(player);
	}

	public static boolean isOnVoyage(UUID player) {
		return currentLeg(player) != null;
	}

	public static RouteGraph.Leg currentLeg(UUID player) {
		java.util.List<RouteGraph.Leg> legs = VOYAGE.get(player);
		Integer index = LEG.get(player);
		if (legs == null || index == null || index >= legs.size()) {
			return null;
		}
		return legs.get(index);
	}

	/** Moves to the next leg; returns false when the voyage is finished. */
	public static boolean advanceLeg(UUID player) {
		java.util.List<RouteGraph.Leg> legs = VOYAGE.get(player);
		Integer index = LEG.get(player);
		if (legs == null || index == null) {
			return false;
		}
		int next = index + 1;
		ACTIVE.remove(player);
		STATE.remove(player);
		PATH_INDEX.remove(player);
		if (next >= legs.size()) {
			VOYAGE.remove(player);
			LEG.remove(player);
			return false;
		}
		LEG.put(player, next);
		return true;
	}

	public static Plan activePlan(UUID player) {
		return ACTIVE.get(player);
	}

	/**
	 * How far along the latched plan the hull currently is, in the leg's arc space.
	 *
	 * <p>Used when a voyage is diverted mid-channel: the new chain must start where the boat actually
	 * is, not at the node it was heading for. Without this the boat left the recorded channel and drove
	 * straight at the junction - which is usually across a bank, so it sat there "not moving".
	 */
	public static double currentArc(UUID player, AbstractBoat boat, Plan plan) {
		RecordedRoute route = plan.route();
		double total = Math.max(1.0, route.totalBlocks());
		java.util.List<Vec3> path = route.path();
		if (!path.isEmpty()) {
			int best = 0;
			double bestDistance = Double.MAX_VALUE;
			Vec3 pos = boat.position();
			for (int i = 0; i < path.size(); i++) {
				double distance = path.get(i).distanceToSqr(pos);
				if (distance < bestDistance) {
					bestDistance = distance;
					best = i;
				}
			}
			double arc = (double) best / Math.max(1, path.size() - 1) * total;
			return Math.min(plan.stopArc(), Math.max(plan.startArc(), arc));
		}
		State state = STATE.get(player);
		if (state != null && state.routeId().equals(route.id())) {
			return Math.min(plan.stopArc(), Math.max(plan.startArc(), state.travelled()));
		}
		return plan.startArc();
	}

	public static void latch(UUID player, Plan plan) {
		ACTIVE.put(player, plan);
	}

	public static boolean isFollowing(UUID player) {
		return STATE.containsKey(player);
	}

	public static String activeRoute(UUID player) {
		State state = STATE.get(player);
		return state == null ? "none" : state.routeId();
	}

	/**
	 * @return the recorded route the player can use right now, if any: a direct recording from the
	 *         harbour they are standing in, or a route linked from that harbour
	 */
	/**
	 * Works out which stretch of which recording this voyage should use.
	 *
	 * <p>Three shapes are supported:
	 * <ul>
	 *     <li>endpoint to endpoint - the whole recording (either direction);</li>
	 *     <li>from an endpoint to a harbour marked ON the route - follow the recording as far as that
	 *     junction, then hand over to ordinary navigation for the last hop;</li>
	 *     <li>from a junction harbour back out - join the recording at the junction and follow it to the
	 *     destination endpoint.</li>
	 * </ul>
	 */
	public static Optional<Plan> planFor(ServerLevel level, ServerPlayer player, Port target) {
		Optional<Port> here = PortManager.portAt(level, player.position());
		if (here.isEmpty()) {
			return Optional.empty();
		}
		RouteData data = RouteData.get(level.getServer());
		String hereId = here.get().id();

		Optional<RecordedRoute> direct = data.between(hereId, target.id());
		if (direct.isPresent()) {
			RecordedRoute route = direct.get();
			return Optional.of(new Plan(route, 0.0, route.totalBlocks()));
		}

		// Target is a harbour marked on some route: sail the recorded channel up to the junction.
		for (RecordedRoute route : data.routeList()) {
			Double arc = route.junctions().get(target.id());
			if (arc == null) {
				continue;
			}
			boolean fromStart = route.fromPort().equals(hereId);
			boolean fromEnd = route.toPort().equals(hereId);
			if (fromStart) {
				return Optional.of(new Plan(route, 0.0, arc));
			}
			if (fromEnd) {
				RecordedRoute reversed = route.reversed();
				return Optional.of(new Plan(reversed, 0.0, reversed.junctions()
						.getOrDefault(target.id(), reversed.totalBlocks())));
			}
			// Sailing out of a junction harbour: join the channel at the marked point.
			if (route.junctions().containsKey(hereId)
					&& (route.fromPort().equals(target.id()) || route.toPort().equals(target.id()))) {
				boolean forward = route.fromPort().equals(target.id());
				RecordedRoute use = forward ? route.reversed() : route;
				double join = use.junctions().getOrDefault(hereId, 0.0);
				double stop = forward ? 0.0 : use.totalBlocks();
				return Optional.of(new Plan(use, join, forward ? 0.0 : stop));
			}
		}
		return Optional.empty();
	}

	/**
	 * Steers straight at a point, no pathfinding.
	 *
	 * <p>Used for the two short stretches a recording cannot cover: from the harbour the player happens
	 * to be in to the entry point of the channel, and from the end of the recording into the target
	 * harbour. Both are by definition short - the recording starts and ends in harbours.
	 */
	public static boolean steerTowards(ServerPlayer player, AbstractBoat boat, Vec3 goal,
			TransportConfig cfg, double tolerance) {
		Vec3 pos = boat.position();
		double dx = goal.x - pos.x;
		double dz = goal.z - pos.z;
		double distance = Math.sqrt(dx * dx + dz * dz);
		if (distance <= tolerance) {
			return false;
		}
		float yaw = (float) NavMath.wrapDegrees(Math.toDegrees(Math.atan2(-dx, dz)));
		double speed = Math.min(cfg.autopilotSpeed, distance);
		Vec3 forward = NavMath.forward(yaw);
		boat.setYRot(yaw);
		boat.setYHeadRot(yaw);
		boat.setDeltaMovement(forward.x * speed, 0.0, forward.z * speed);
		boat.setPos(pos.x + forward.x * speed, pos.y, pos.z + forward.z * speed);
		boat.hurtMarked = true;
		player.connection.send(
				net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket.fromEntity(boat));
		return true;
	}

	/**
	 * Position-based piloting: aim at the next absolute sample and snap onto it when close.
	 *
	 * <p>This is what removes the drift. Angle+distance replay accumulates error - a boat that turns a
	 * little slower than it did during the recording ends up metres off after a few hundred blocks, and
	 * the error never corrects itself. Chasing fixed points cannot drift: every sample pulls the boat back
	 * onto the recorded line.
	 */
	private static boolean followPath(ServerPlayer player, AbstractBoat boat, RecordedRoute route,
			Plan plan, TransportConfig cfg) {
		java.util.List<Vec3> path = route.path();
		Integer stored = PATH_INDEX.get(player.getUUID());
		int index;
		if (stored == null) {
			// A leg can start part-way along a recording (joining at a junction): begin the path at the
			// sample closest to the entry point instead of at the very first sample.
			double total = Math.max(1.0, route.totalBlocks());
			double fraction = Math.min(1.0, Math.max(0.0, plan.startArc() / total));
			index = (int) Math.round(fraction * (path.size() - 1));
		} else {
			index = stored;
		}
		if (index >= path.size()) {
			Localizer.send(player, Tr.of("route.followed", route.id()).withStyle(ChatFormatting.GRAY));
			return false;
		}
		Vec3 pos = boat.position();
		// Speed budget per tick, not per sample. Recordings are sampled at vanilla speed (~0.32 blocks
		// apart); clamping to the distance of the next sample locked the boat at 6.4 blocks/s. Consume as
		// many samples as the budget allows and aim at the last one reached.
		double budget = cfg.autopilotSpeed;
		if (cfg.logSpeed && boat.tickCount % 20 == 0) {
			dev.transport.TransportMod.LOGGER.info("[boat] cfgSpeed={} budget={} index={}/{}",
					cfg.autopilotSpeed, String.format("%.2f", budget), index, path.size());
		}
		Vec3 aim = path.get(Math.min(index, path.size() - 1));
		int guard = 0;
		while (budget > 1.0E-4 && index < path.size() && guard++ < 128) {
			Vec3 target = path.get(index);
			double distance = pos.distanceTo(target);
			if (distance <= 2.0) {
				// Snap: kills the accumulated offset instead of carrying it into the next leg.
				pos = target;
				index++;
				PATH_INDEX.put(player.getUUID(), index);
				aim = index < path.size() ? path.get(index) : target;
				continue;
			}
			if (distance <= budget) {
				pos = target;
				budget -= distance;
				index++;
				PATH_INDEX.put(player.getUUID(), index);
				aim = index < path.size() ? path.get(index) : target;
			} else {
				aim = target;
				Vec3 step = target.subtract(pos).normalize().scale(budget);
				pos = pos.add(step);
				budget = 0.0;
			}
		}
		if (index >= path.size()) {
			boat.setPos(pos.x, pos.y, pos.z);
			boat.setDeltaMovement(0.0, boat.getDeltaMovement().y, 0.0);
			player.connection.send(
					net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket.fromEntity(boat));
			Localizer.send(player, Tr.of("route.followed", route.id()).withStyle(ChatFormatting.GRAY));
			return false;
		}
		double dx = aim.x - pos.x;
		double dz = aim.z - pos.z;
		if (dx * dx + dz * dz > 1.0E-6) {
			float yaw = (float) NavMath.wrapDegrees(Math.toDegrees(Math.atan2(-dx, dz)));
			boat.setYRot(yaw);
			boat.setYHeadRot(yaw);
			Vec3 forward = NavMath.forward(yaw);
			boat.setDeltaMovement(forward.x * budget, 0.0, forward.z * budget);
		} else {
			boat.setDeltaMovement(0.0, 0.0, 0.0);
		}
		boat.setPos(pos.x, pos.y, pos.z);
		boat.hurtMarked = true;
		player.connection.send(
				net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket.fromEntity(boat));
		return true;
	}

	/** Advances one tick along the route. Returns false when the route has been completed. */
	public static boolean follow(ServerPlayer player, ServerLevel level, AbstractBoat boat,
			Plan plan, TransportConfig cfg) {
		RecordedRoute route = plan.route();
		State state = STATE.get(player.getUUID());
		if (state != null && state.routeId().equals(route.id()) && state.travelled() >= plan.stopArc()) {
			return false;
		}
		if (state == null || !state.routeId().equals(route.id())) {
			state = new State(route.id(), 0, 0.0, plan.startArc());
			// Skip whole steps that are behind the entry point.
			double skip = plan.startArc();
			while (state.index() < route.steps().size() && skip >= route.steps().get(state.index()).blocks()) {
				skip -= route.steps().get(state.index()).blocks();
				state = new State(route.id(), state.index() + 1, 0.0, plan.startArc());
			}
			if (state.index() < route.steps().size()) {
				state = new State(route.id(), state.index(),
						route.steps().get(state.index()).blocks() - skip, plan.startArc());
			}
			STATE.put(player.getUUID(), state);
			Localizer.send(player, Tr.of("route.following", route.id(),
					String.valueOf(route.steps().size())).withStyle(ChatFormatting.AQUA));
		}
		while (state.index() < route.steps().size() && state.remaining() <= 0.05) {
			state = new State(route.id(), state.index() + 1,
					state.index() + 1 < route.steps().size() ? route.steps().get(state.index() + 1).blocks() : 0.0,
					state.travelled());
			STATE.put(player.getUUID(), state);
		}
		if (state.index() >= route.steps().size() || state.travelled() >= plan.stopArc()) {
			STATE.put(player.getUUID(), new State(route.id(), route.steps().size(), 0.0, state.travelled()));
			Localizer.send(player, Tr.of("route.followed", route.id()).withStyle(ChatFormatting.GRAY));
			return false;
		}

		if (!route.path().isEmpty()) {
			return followPath(player, boat, route, plan, cfg);
		}
		RecordedRoute.RouteStep step = route.steps().get(state.index());
		float yaw = (float) NavMath.wrapDegrees(step.yaw());
		double speed = Math.min(cfg.autopilotSpeed, Math.max(0.05, state.remaining()));
		Vec3 forward = NavMath.forward(yaw);
		Vec3 pos = boat.position();
		Vec3 next = pos.add(forward.x * speed, 0.0, forward.z * speed);

		boat.setYRot(yaw);
		boat.setYHeadRot(yaw);
		boat.setDeltaMovement(forward.x * speed, 0.0, forward.z * speed);
		boat.setPos(next.x, pos.y, next.z);
		boat.hurtMarked = true;
		player.connection.send(
				net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket.fromEntity(boat));
		STATE.put(player.getUUID(), new State(route.id(), state.index(), state.remaining() - speed,
				state.travelled() + speed));
		return true;
	}
}
