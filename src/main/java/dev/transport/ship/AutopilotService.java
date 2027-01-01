package dev.transport.ship;

import dev.transport.util.Localizer;
import dev.transport.TransportConfig;
import dev.transport.TransportMod;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import dev.transport.util.Tr;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Server-side half of the autopilot: decides <i>who</i> is on autopilot and when the voyage is over.
 *
 * <p>Steering itself runs on the client ({@code TransportClient#steer}) because a ridden boat is
 * client-authoritative: the client integrates the hull and streams {@code ServerboundMoveVehiclePacket},
 * which the server accepts. A server-side nudge is overwritten on the very next packet (measured:
 * +2.5 blocks, then snapped back). So the server owns the route, the arrival test and the chat, and
 * ships a single {@code autopilot} flag to the client, which does the actual steering.
 *
 * <p>Consequence, documented on purpose: **autopilot needs the mod on the client too.** Everything
 * else (ports, registry, commands, preloading, and even server-side guidance particles for clients
 * that lack the mod) works with a server-only install.
 */
public final class AutopilotService {
	private static final Map<UUID, Engagement> ENGAGED = new HashMap<>();
	/** Players currently held at the dock point: (point, tick when control is handed back). */
	private static final Map<UUID, DockHold> DOCKING = new HashMap<>();

	/** Last docking event, kept for tests and diagnostics: where the hull was pinned. */
	private static Vec3 lastDockPoint;
	private static Vec3 lastDockBoatPos;

	public static Vec3 lastDockPoint() {
		return lastDockPoint;
	}

	public static Vec3 lastDockBoatPos() {
		return lastDockBoatPos;
	}

	private record DockHold(Vec3 point, long releaseAt) {
	}

	public static boolean isDocking(ServerPlayer player) {
		return DOCKING.containsKey(player.getUUID());
	}

	public static Vec3 dockHoldPoint(ServerPlayer player) {
		DockHold hold = DOCKING.get(player.getUUID());
		return hold == null ? null : hold.point();
	}

	private AutopilotService() {
	}

	/** Mutable so the watchdog can track "has this thing actually moved recently". */
	private static final class Engagement {
		String targetPortId;
		Vec3 lastPos;
		long lastProgressTick;
		double bestGoalDistance = Double.MAX_VALUE;
		long lastGoalImproveTick;

		Engagement(String targetPortId, long now, Vec3 startPos) {
			this.targetPortId = targetPortId;
			this.lastPos = startPos;
			this.lastProgressTick = now;
			this.lastGoalImproveTick = now;
		}
	}

	/** Ticks the hull is held at the dock point before control is handed back. */
	private static final int DOCK_HOLD_TICKS = 12;

	/** No approach toward the destination for this long means the water route does not exist. */
	private static final int NO_GOAL_PROGRESS_TICKS = 240;

	/** No progress for this long while engaged means the client is not steering - give the helm back. */
	private static final int NO_PROGRESS_TICKS = 100;
	/** Auto-engage scan cadence (see the comment at the scan). */
	private static final int AUTO_ENGAGE_INTERVAL_TICKS = 5;
	private static int autoEngageCounter;
	/** Anything above this per-window movement counts as "still making way". */
	private static final double PROGRESS_DISTANCE = 0.5;

	public static boolean isEngaged(ServerPlayer player) {
		return ENGAGED.containsKey(player.getUUID());
	}

	/** Which harbour this player's engagement is currently aiming at (diagnostics/tests). */
	public static String trackedTarget(ServerPlayer player) {
		Engagement engagement = ENGAGED.get(player.getUUID());
		return engagement == null ? "none" : engagement.targetPortId;
	}

	public static int activeCount() {
		return ENGAGED.size();
	}

	public static void clear() {
		ENGAGED.clear();
		DOCKING.clear();
	}

	// ---------------------------------------------------------------- engage / release

	/** Engage for the boat the player is riding. Returns false (with a reason in chat) on refusal. */
	public static boolean engage(ServerPlayer player) {
		if (!(player.getVehicle() instanceof AbstractBoat boat)) {
			Localizer.send(player, Tr.of("autopilot.need_boat").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		MinecraftServer server = player.level().getServer();
		Optional<Port> target = PortManager.navTarget(server, player);
		if (target.isEmpty()) {
			Localizer.send(player, Tr.of("autopilot.need_route").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		if (!target.get().dimension().equals(player.level().dimension())) {
			Localizer.send(player, Tr.of("autopilot.wrong_dimension").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		if (!ShipTracker.isInWater(boat)) {
			Localizer.send(player, Tr.of("autopilot.not_in_water").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		if (ENGAGED.size() >= TransportConfig.get().autopilotMaxBoats) {
			Localizer.send(player, Tr.of("autopilot.too_many").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		ENGAGED.put(player.getUUID(), new Engagement(target.get().id(), player.level().getGameTime(), boat.position()));
		Localizer.send(player, Tr.of("autopilot.engaged", target.get().name()).withStyle(ChatFormatting.AQUA));
		TransportMod.LOGGER.info("[harbor] autopilot engaged: player={} target={}", player.getUUID(), target.get().id());
		return true;
	}

	/** Kept for call sites: there is no arrival cooldown any more, so this does nothing. */
	public static void clearCooldown(ServerPlayer player) {
	}

	public static void disengage(ServerPlayer player, net.minecraft.network.chat.Component reason) {
		if (ENGAGED.remove(player.getUUID()) != null && reason != null) {
			Localizer.send(player, reason.copy().withStyle(ChatFormatting.GRAY));
		}
	}

	// ---------------------------------------------------------------- per-tick

	/** Called once per server tick: arrival, lost boats, auto-engage. Steering happens client-side. */
	public static void tick(MinecraftServer server) {
		TransportConfig cfg = TransportConfig.get();
		if (!cfg.autopilotEnabled) {
			return;
		}
		long time = server.overworld().getGameTime();

		Iterator<Map.Entry<UUID, Engagement>> iterator = ENGAGED.entrySet().iterator();
		while (iterator.hasNext()) {
			Map.Entry<UUID, Engagement> entry = iterator.next();
			ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
			if (player == null) {
				iterator.remove();
				continue;
			}
			if (!(player.getVehicle() instanceof AbstractBoat boat)) {
				iterator.remove();
				Localizer.send(player, Tr.of("autopilot.dismounted").withStyle(ChatFormatting.GRAY));
				continue;
			}
			Optional<Port> target = PortManager.byId(server, entry.getValue().targetPortId);
			// Stopover hand-off: the same engagement now points at another harbour. Progress must be
			// re-based, otherwise the old "we are basically there" distance makes the goal watchdog fire
			// and the voyage dies at the stopover - the reported bug.
			String navId = PortManager.navTargetId(player).orElse(null);
			if (navId != null && !navId.equals(entry.getValue().targetPortId)) {
				entry.getValue().targetPortId = navId;
				entry.getValue().bestGoalDistance = Double.MAX_VALUE;
				entry.getValue().lastGoalImproveTick = time;
			}
			if (target.isEmpty() || PortManager.navTargetId(player).isEmpty()) {
				iterator.remove();
				continue;
			}
			// Goal-distance watchdog: sliding along a sea wall keeps "movement" positive forever, so
			// movement alone cannot tell "on its way" from "grinding the bank". If the hull has not got
			// measurably closer to the destination for a while, the water route does not exist.
			Vec3 dockForProgress = target.get().center();
			if (cfg.dockAtWaterCenter && boat.level() instanceof ServerLevel progressLevel) {
				dockForProgress = DockFinder.dockPoint(progressLevel, target.get(), cfg.dockSearchRadius);
			}
			double distanceToGoal = boat.position().distanceTo(dockForProgress);
			Engagement progress = entry.getValue();
			if (distanceToGoal < progress.bestGoalDistance - 1.0) {
				progress.bestGoalDistance = distanceToGoal;
				progress.lastGoalImproveTick = time;
			} else if (time - progress.lastGoalImproveTick > NO_GOAL_PROGRESS_TICKS) {
				iterator.remove();
				DOCKING.remove(player.getUUID());
				Localizer.send(player, Tr.of("autopilot.no_route").withStyle(ChatFormatting.YELLOW));
				TransportMod.LOGGER.info("[harbor] autopilot released, no progress toward goal: player={} pos={}",
						player.getUUID(), boat.position());
				continue;
			}

			// Watchdog: the client does the steering, so "engaged but standing still" means the client
			// side gave up (boxed in, out of water, or its payload never arrived). Without this the boat
			// just sits there while the server keeps claiming it is on autopilot.
			Engagement engagement = entry.getValue();
			Vec3 now = boat.position();
			if (engagement.lastPos == null || now.distanceToSqr(engagement.lastPos) > PROGRESS_DISTANCE * PROGRESS_DISTANCE) {
				engagement.lastPos = now;
				engagement.lastProgressTick = time;
			} else if (time - engagement.lastProgressTick > NO_PROGRESS_TICKS) {
				iterator.remove();
				Localizer.send(player, Tr.of("autopilot.watchdog").withStyle(ChatFormatting.YELLOW));
				TransportMod.LOGGER.info("[harbor] autopilot watchdog released: player={} pos={}",
						player.getUUID(), now);
				continue;
			}

			// While a recording is being flown, arrival detection is suspended: the recording defines the
			// voyage, and a route that passes near the destination box must not end the trip early. The
			// normal check resumes the moment the recording finishes.
			if (dev.transport.route.RouteNavigator.isFollowing(player.getUUID())) {
				continue;
			}

			// Arrival is measured against the DOCK POINT (the centre of the harbour's water), not the
			// geometric centre: the box edge is usually far from where a boat should actually stop, and
			// a box registered over dry land can never be entered at all.
			TransportConfig arrivalCfg = TransportConfig.get();
			Vec3 dockPoint = target.get().center();
			if (arrivalCfg.dockAtWaterCenter && boat.level() instanceof net.minecraft.server.level.ServerLevel boatLevel) {
				dockPoint = DockFinder.dockPoint(boatLevel, target.get(), arrivalCfg.dockSearchRadius);
			}
			// Docking at a water centre is a precision manoeuvre: the approach is a straight, slowing run,
			// so a tighter radius is safe and stops the hull a couple of blocks short of the mark instead
			// of "somewhere near the harbour".
			double tolerance = arrivalCfg.dockAtWaterCenter
					? Math.min(arrivalCfg.autopilotArrivalTolerance, 2.5)
					: arrivalCfg.autopilotArrivalTolerance;
			boolean arrived = boat.position().distanceTo(dockPoint) <= tolerance;
			DockHold hold = DOCKING.get(player.getUUID());
			if (hold != null) {
				if (time >= hold.releaseAt()) {
					DOCKING.remove(player.getUUID());
					// Stopover hand-off happens HERE, not when the hull first entered: the docking hold is
					// the last thing that ran, and ending the voyage with stopNav() here was exactly the
					// "the boat stops at the intermediate harbour" bug.
					java.util.Optional<Port> next = PortManager.advanceHop(player);
					if (next.isPresent()) {
						entry.getValue().targetPortId = next.get().id();
						entry.getValue().bestGoalDistance = Double.MAX_VALUE;
						entry.getValue().lastGoalImproveTick = time;
						Localizer.send(player, Tr.of("autopilot.stopover", target.get().name(), next.get().name())
								.withStyle(ChatFormatting.AQUA));
						continue;
					}
					iterator.remove();
					PortManager.stopNav(player);
				}
				continue;
			}
			if (arrived) {
				// Docking, not just "arrived": brake and settle exactly on the water centre, otherwise
				// the hull keeps its momentum and coasts several blocks past the mark. This must happen
				// BEFORE the engagement is dropped: the moment it is gone the rider's move-vehicle packet
				// is accepted again and would snap the boat straight back to where the client thinks it is.
				boat.setDeltaMovement(0.0, boat.getDeltaMovement().y, 0.0);
				if (arrivalCfg.dockAtWaterCenter) {
					boat.setPos(dockPoint.x, boat.getY(), dockPoint.z);
					player.connection.send(
							net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket.fromEntity(boat));
				}
				// Hold the helm a moment longer: the client's boat is still at its own predicted position,
				// and the instant we stop cancelling its move-vehicle packet it snaps the hull back.
				DOCKING.put(player.getUUID(), new DockHold(dockPoint, time + DOCK_HOLD_TICKS));
				lastDockPoint = dockPoint;
				lastDockBoatPos = boat.position();
				Localizer.send(player, Tr.of("autopilot.arrived", target.get().name()).withStyle(ChatFormatting.AQUA));
				TransportMod.LOGGER.info("[harbor] autopilot arrived: player={} port={} dock={}",
						player.getUUID(), target.get().id(), dockPoint);
			}
		}

		if (!cfg.autopilotAutoEngage) {
			return;
		}
		// Auto-engage scans every player (boat + water + harbour lookup) and only needs to notice a
		// player sitting in a dock, so it runs a few times per second instead of every tick. The nav
		// command and the autopilot toggle still engage immediately.
		if (++autoEngageCounter % AUTO_ENGAGE_INTERVAL_TICKS != 0) {
			return;
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (ENGAGED.containsKey(player.getUUID())) {
				continue;
			}
			if (ENGAGED.size() >= cfg.autopilotMaxBoats) {
				break;
			}
			if (!(player.getVehicle() instanceof AbstractBoat boat) || !ShipTracker.isInWater(boat)) {
				continue;
			}
			if (!(player.level() instanceof ServerLevel level)) {
				continue;
			}
			if (PortManager.navTarget(server, player).isEmpty()) {
				continue;
			}
			// Auto-engage only from inside a harbour: that is the "sit at the dock and sail away" intent.
			if (PortManager.portAt(level, boat.position()).isEmpty()) {
				continue;
			}
			engage(player);
		}
	}
}
