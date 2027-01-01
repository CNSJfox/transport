package dev.transport.route;

import dev.transport.net.WaypointsPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * Pushes the waypoint network to clients (map overlay + minimap markers).
 *
 * <p>The edges come from {@link NetworkGraph}, the same graph navigation uses - the map cannot disagree
 * with what the autopilot will do.
 */
public final class WaypointMapService {
	private static boolean dirty;
	/** Payload cache: the graph only changes with waypoint/route edits, so joins do not rebuild it. */
	private static WaypointsPayload cachedPayload;
	private static int cachedWaypointRevision = -1;
	private static int cachedRouteRevision = -1;

	private WaypointMapService() {
	}

	public static WaypointsPayload payload(MinecraftServer server) {
		WaypointData data = WaypointData.get(server);
		NetworkGraph graph = NetworkGraph.get(server);
		var neighbours = graph.displayNeighbours();
		List<WaypointsPayload.Entry> entries = new ArrayList<>();
		for (WaypointData.Waypoint waypoint : data.waypointList()) {
			java.util.Set<String> ids = neighbours.getOrDefault(waypoint.id(), java.util.Set.of());
			entries.add(new WaypointsPayload.Entry(waypoint.id(), waypoint.displayName(),
					waypoint.dimension(), (int) Math.floor(waypoint.x()),
					(int) Math.floor(waypoint.z()), waypoint.kind(),
					graph.connected().contains(waypoint.id()), List.copyOf(ids)));
		}
		return new WaypointsPayload(entries);
	}

	/** Level for a dimension id, so straight-line checks run in the right world. */
	public static net.minecraft.server.level.ServerLevel levelOf(MinecraftServer server, String dimension) {
		for (var level : server.getAllLevels()) {
			if (level.dimension().identifier().toString().equals(dimension)) {
				return level;
			}
		}
		return null;
	}

	/** Coalesces edits: creating five waypoints sends one packet, not five. */
	public static void markDirty() {
		dirty = true;
	}

	public static void tick(MinecraftServer server) {
		if (!dirty) {
			return;
		}
		dirty = false;
		WaypointsPayload payload = payload(server);
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			dev.transport.net.TransportNetwork.sendTo(player, payload);
		}
	}
}
