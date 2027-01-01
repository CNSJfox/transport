package dev.transport.client;

import dev.transport.net.PortsPayload;

import java.util.List;

/** Client-side copy of the harbour list, used by the HUD and by map-mod bridges. */
public final class PortMarkers {
	private static volatile List<PortsPayload.Entry> entries = List.of();

	private PortMarkers() {
	}

	private static PortsPayload last = new PortsPayload(java.util.List.of());

	public static PortsPayload lastPayload() {
		return last;
	}

	public static void apply(PortsPayload payload) {
		dev.transport.TransportMod.LOGGER.info("[transport-client] ports payload: {} entries",
				payload.entries().size());
		last = payload;
		entries = payload.entries();
		if (!ClientConfig.get().routeMap) {
			XaeroBridge.clearAll();
			return;
		}
		XaeroBridge.refresh(entries, currentDimension());
	}

	/** Dimension id of the map the player is looking at, or null outside a world. */
	private static String currentDimension() {
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		if (client.level == null) {
			return null;
		}
		return client.level.dimension().identifier().toString();
	}

	public static List<PortsPayload.Entry> all() {
		return entries;
	}

	public static int count() {
		return entries.size();
	}

	public static void clear() {
		entries = List.of();
		if (!ClientConfig.get().routeMap) {
			XaeroBridge.clearAll();
			return;
		}
		XaeroBridge.refresh(entries, currentDimension());
	}
}
