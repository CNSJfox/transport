package dev.transport.client;

import dev.transport.net.RoutesPayload;
import net.minecraft.client.Minecraft;

import java.util.List;

/**
 * Client cache of the recorded routes the server sent, so the map bridge has something to draw even
 * before a world tick has run.
 *
 * <p>Routes arrive as sampled polylines - the client never sees or reconstructs the step list, which
 * keeps the map rendering independent of how a route was recorded.
 */
public final class RouteMarkers {
	private static List<RoutesPayload.Entry> routes = List.of();

	private RouteMarkers() {
	}

	public static void apply(RoutesPayload payload) {
		dev.transport.TransportMod.LOGGER.info("[transport-client] routes payload: {} routes, {} points",
				payload.routes().size(),
				payload.routes().stream().mapToInt(entry -> entry.points().size()).sum());
		routes = payload.routes();
		refresh();
	}

	/** Re-plots the cached routes as a dense marker line, honouring the map toggle. */
	public static void refresh() {
		XaeroBridge.clearRoutes();
	}

	public static List<RoutesPayload.Entry> routes() {
		return routes;
	}

	static String currentDimension() {
		Minecraft client = Minecraft.getInstance();
		return client.level == null ? null : client.level.dimension().identifier().toString();
	}
}
