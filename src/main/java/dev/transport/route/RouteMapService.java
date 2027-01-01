package dev.transport.route;

import dev.transport.net.RoutesPayload;
import dev.transport.ship.NavMath;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns recorded routes into the polylines the client draws on its map.
 *
 * <p>Sampled at a fixed spacing rather than one point per step: a map marker every block would flood
 * a map mod with thousands of objects, and the visual result is identical on a zoomed-out map.
 */
public final class RouteMapService {
	/** Blocks between plotted dots. */
	private static final double SPACING = 3.0;

	private RouteMapService() {
	}

	public static RoutesPayload payload(MinecraftServer server) {
		RouteData data = RouteData.get(server);
		List<RoutesPayload.Entry> entries = new ArrayList<>();
		for (RecordedRoute route : data.routeList()) {
			entries.add(new RoutesPayload.Entry(route.id(),
					route.fromPort() + " → " + route.toPort(),
					"minecraft:overworld",
					sample(server, route)));
		}
		return new RoutesPayload(entries);
	}

	public static void broadcast(MinecraftServer server) {
		RoutesPayload payload = payload(server);
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			dev.transport.net.TransportNetwork.sendTo(player, payload);
		}
	}

	/** Points along the route, starting at the recorded start position. */
	public static List<BlockPos> sample(MinecraftServer server, RecordedRoute route) {
		List<BlockPos> points = new ArrayList<>();
		if (!route.path().isEmpty()) {
			// The absolute samples are exact; using them avoids reconstructing the line from angles.
			for (Vec3 point : route.path()) {
				if (points.isEmpty() || points.get(points.size() - 1).distSqr(BlockPos.containing(point)) > 4) {
					points.add(BlockPos.containing(point));
				}
			}
			if (points.size() < 2 && !route.path().isEmpty()) {
				points.add(BlockPos.containing(route.path().get(route.path().size() - 1)));
			}
			return points;
		}
		Vec3 cursor = route.start();
		if (cursor.equals(Vec3.ZERO)) {
			// Routes recorded before the start position was stored have no anchor. Fall back to the
			// departure harbour's dock so the line can still be drawn instead of silently vanishing.
			var fromPort = dev.transport.port.PortManager.byId(server, route.fromPort());
			if (fromPort.isEmpty()) {
				return points;
			}
			cursor = fromPort.get().dock().getCenter();
		}
		points.add(BlockPos.containing(cursor));
		double sinceLast = 0.0;
		for (RecordedRoute.RouteStep step : route.steps()) {
			Vec3 forward = NavMath.forward(step.yaw());
			double remaining = step.blocks();
			while (remaining > 0.0) {
				double run = Math.min(remaining, SPACING - sinceLast);
				cursor = cursor.add(forward.scale(run));
				remaining -= run;
				sinceLast += run;
				if (sinceLast >= SPACING) {
					points.add(BlockPos.containing(cursor));
					sinceLast = 0.0;
				}
			}
		}
		if (points.size() < 2) {
			points.add(BlockPos.containing(cursor));
		}
		return points;
	}
}
