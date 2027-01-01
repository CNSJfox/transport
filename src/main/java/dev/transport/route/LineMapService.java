package dev.transport.route;

import dev.transport.net.LinesPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;

/** Pushes named lines to clients. */
public final class LineMapService {
	private static boolean dirty;

	private LineMapService() {
	}

	public static LinesPayload payload(MinecraftServer server) {
		List<LinesPayload.Entry> entries = new ArrayList<>();
		for (LineData.Line line : LineData.get(server).lineList()) {
			List<LinesPayload.Seg> segments = new ArrayList<>();
			for (LineData.Leg leg : line.legs()) {
				segments.add(new LinesPayload.Seg(leg.segment(), leg.reverse()));
			}
			entries.add(new LinesPayload.Entry(line.id(), line.displayName(), segments));
		}
		return new LinesPayload(entries);
	}

	public static void markDirty() {
		dirty = true;
	}

	public static void tick(MinecraftServer server) {
		if (!dirty) {
			return;
		}
		dirty = false;
		LinesPayload payload = payload(server);
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			dev.transport.net.TransportNetwork.sendTo(player, payload);
		}
	}
}
