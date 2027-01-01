package dev.transport.client;

import dev.transport.net.WaypointsPayload;

import java.util.List;

/** Client cache of the waypoint nodes (map overlay + minimap markers). */
public final class WaypointMarkers {
	private static List<WaypointsPayload.Entry> waypoints = List.of();

	private WaypointMarkers() {
	}

	public static void apply(WaypointsPayload payload) {
		waypoints = payload.waypoints();
		// Waypoints are drawn by our own map overlay; do not mirror them as Xaero waypoints (the minimap
		// dots). Clearing also removes markers left by older versions.
		XaeroBridge.clearWaypoints();
	}

	public static List<WaypointsPayload.Entry> waypoints() {
		return waypoints;
	}
}
