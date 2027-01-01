package dev.transport.ship;

import dev.transport.TransportConfig;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import dev.transport.route.RecordedRoute;
import dev.transport.route.RouteData;
import dev.transport.route.RouteGraph;
import dev.transport.route.RouteNavigator;
import dev.transport.util.Tr;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;
import java.util.UUID;

/**
 * Server-side hull control, route-only.
 *
 * <p>This class used to run a rolling-horizon A* planner. That is gone: the autopilot now sails the
 * channel an admin recorded, and nothing else. Keeping a second, straight-line planner around only ever
 * produced voyages nobody approved - it would cut across sandbanks the recording avoided and disagree
 * with the recorded line about where the harbour entrance is.
 *
 * <p>What remains is deliberately small: hold the boat at the dock while docking, otherwise hand the
 * tick to {@link RouteNavigator}. If no recording covers the voyage, the autopilot lets go of the boat
 * and says so.
 */
public final class ServerSteering {
	private ServerSteering() {
	}

	public static void clear() {
		RouteNavigator.clear();
	}

	public static void forget(UUID player) {
		RouteNavigator.forget(player);
	}

	/** Debug counter kept for /Transport debug: no planner state exists any more. */
	public static int routeLength(UUID player) {
		return RouteNavigator.isFollowing(player) ? 1 : 0;
	}

	public static void tick(MinecraftServer server) {
		TransportConfig cfg = TransportConfig.get();
		if (!cfg.autopilotEnabled) {
			return;
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (!AutopilotService.isEngaged(player)) {
				continue;
			}
			if (!(player.getVehicle() instanceof AbstractBoat boat) || !(boat.level() instanceof ServerLevel level)) {
				continue;
			}
			// A voyage that starts inside the departure harbour must not be mistaken for docking: the
			// dock hold would pin the boat at the quay and the voyage would never leave.
			if (AutopilotService.isDocking(player) && !RouteNavigator.isOnVoyage(player.getUUID())) {
				// Held at the dock: pin the hull and keep pushing the authoritative position so the
				// client's own prediction converges before control is handed back.
				Vec3 hold = AutopilotService.dockHoldPoint(player);
				if (hold != null) {
					boat.setDeltaMovement(0.0, boat.getDeltaMovement().y, 0.0);
					boat.setPos(hold.x, boat.getY(), hold.z);
				}
				player.connection.send(
						net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket.fromEntity(boat));
				continue;
			}
			Optional<Port> target = PortManager.navTarget(server, player);
			if (target.isEmpty() || !ShipTracker.isInWater(boat)) {
				continue;
			}
			if (boat.tickCount % 20 == 0) {
				Vec3 dock = target.get().dock().getCenter();
				double distance = Math.hypot(dock.x - boat.getX(), dock.z - boat.getZ());
				long seconds = Math.max(1L, Math.round(distance / Math.max(0.05, dev.transport.TransportConfig.get().autopilotSpeed * 20.0)));
				dev.transport.util.Localizer.actionBar(player,
						Tr.of("nav.eta", target.get().name(), String.valueOf((int) Math.round(distance)),
								String.valueOf(seconds)).withStyle(net.minecraft.ChatFormatting.AQUA));
			}
			// The voyage is a chain of recordings computed once when nav was set; each leg is followed
			// in turn, and a leg that ends on a relay node simply hands over to the next one.
			RouteGraph.Leg leg = RouteNavigator.currentLeg(player.getUUID());
			if (leg == null) {
				// Voyage legs are finished: the last stretch from the waypoint into the harbour is a short
				// straight run. Disengaging here left the boat waiting at the waypoint ("the final leg no
				// longer runs"); keep steering until AutopilotService decides it has arrived.
				RouteNavigator.steerTowards(player, boat, target.get().dock().getCenter(), cfg, 2.5);
				continue;
			}
			RouteNavigator.Plan plan = RouteNavigator.activePlan(player.getUUID());
			if (plan == null) {
				Optional<RecordedRoute> recorded = RouteGraph.routeFor(RouteData.get(server), leg);
				if (recorded.isEmpty() && dev.transport.route.DirectLegs.isSynthetic(leg)) {
					// Straight-line leg between waypoints: synthesise the geometry on demand instead of
					// persisting a "recording" that was never sailed.
					recorded = dev.transport.route.DirectLegs.route(level, leg);
				}
				if (recorded.isEmpty()) {
					PortManager.stopNav(player);
					AutopilotService.disengage(player, Tr.of("autopilot.no_route", target.get().name())
							.withStyle(net.minecraft.ChatFormatting.YELLOW));
					continue;
				}
				plan = new RouteNavigator.Plan(recorded.get(), leg.startArc(), leg.stopArc());
				RouteNavigator.latch(player.getUUID(), plan);
			}

			// Short straight approach to where the recording begins (C -> channel entry). Only before
			// the recording takes over: applying it mid-route dragged the boat back to the entry point
			// every time it got 6 blocks away, which is the "replay gets stuck" symptom.
			if (!RouteNavigator.isFollowing(player.getUUID())) {
				Vec3 entry = plan.route().pointAt(plan.startArc());
				if (boat.position().distanceTo(entry) > 6.0
						&& RouteNavigator.steerTowards(player, boat, entry, cfg, 6.0)) {
					continue;
				}
			}
			if (RouteNavigator.follow(player, level, boat, plan, cfg)) {
				continue;
			}
			if (RouteNavigator.advanceLeg(player.getUUID())) {
				// Another leg queued: keep sailing, the next tick picks it up.
				continue;
			}
			// Voyage finished: the last few blocks into the harbour are a straight line, because the
			// planner that used to do this is gone by design.
			Vec3 dock = target.get().dock().getCenter();
			RouteNavigator.steerTowards(player, boat, dock, cfg, 2.5);
		}
	}
}
