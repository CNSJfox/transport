package dev.transport.route;

import dev.transport.TransportMod;
import dev.transport.net.SketchesPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * Pushes hand-drawn lines to clients, so the map layer is the same for everyone.
 *
 * <p>Broadcasts are <b>coalesced</b>: one vertex click used to rebuild and send every sketch to every
 * player, so a 30-point drawing at 10 lines cost hundreds of full-layer packets. Marking the layer dirty
 * and flushing it once per tick sends at most one packet per tick no matter how fast the pen clicks.
 */
public final class SketchMapService {
	private static boolean dirty;

	private SketchMapService() {
	}

	public static SketchesPayload payload(MinecraftServer server) {
		List<SketchesPayload.Entry> entries = new ArrayList<>();
		for (SketchData.Sketch sketch : SketchData.get(server).sketchList()) {
			entries.add(new SketchesPayload.Entry(sketch.name(), sketch.color(), sketch.kind(),
					sketch.points().stream().map(point -> new SketchesPayload.Point(point.x(), point.z())).toList(),
					sketch.dashed(), sketch.icon(), sketch.dimensionOrOverworld(),
					sketch.markersOrEmpty().stream()
							.map(point -> new SketchesPayload.Point(point.x(), point.z())).toList(),
					sketch.dashedFrom()));
		}
		return new SketchesPayload(entries);
	}

	/** Marks the layer for the next tick's flush (pen clicks, undo, delete, command edits). */
	public static void markDirty() {
		dirty = true;
	}

	/** Called once per server tick; sends only when something changed. */
	public static void tick(MinecraftServer server) {
		if (!dirty) {
			return;
		}
		dirty = false;
		broadcast(server);
	}

	public static void broadcast(MinecraftServer server) {
		SketchesPayload payload = payload(server);
		verify(payload, server);
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			dev.transport.net.TransportNetwork.sendTo(player, payload);
		}
	}

	/**
	 * 下发前自检：编码一次再解码回来，比对条数、点数与维度字段。
	 *
	 * <p>0.20.0 给画线加了维度（两个包都动了），而没客户端连着时 {@code ServerPlayNetworking.send}
	 * 根本不编码——写反一个字段只会在有人连上时才炸。这里提前把编解码走一遍，日志里同时给出字节数。
	 */
	private static void verify(SketchesPayload payload, MinecraftServer server) {
		try {
			net.minecraft.network.RegistryFriendlyByteBuf buf = new net.minecraft.network.RegistryFriendlyByteBuf(
					io.netty.buffer.Unpooled.buffer(), server.registryAccess());
			SketchesPayload.STREAM_CODEC.encode(buf, payload);
			int bytes = buf.readableBytes();
			SketchesPayload decoded = SketchesPayload.STREAM_CODEC.decode(buf);
			int points = 0;
			int markers = 0;
			for (SketchesPayload.Entry entry : payload.sketches()) {
				points += entry.points().size();
				markers += entry.markers().size();
			}
			int decodedPoints = 0;
			int decodedMarkers = 0;
			boolean dimensionsMatch = decoded.sketches().size() == payload.sketches().size();
			for (int i = 0; i < decoded.sketches().size(); i++) {
				decodedPoints += decoded.sketches().get(i).points().size();
				decodedMarkers += decoded.sketches().get(i).markers().size();
				if (!decoded.sketches().get(i).dimensionOrOverworld()
						.equals(payload.sketches().get(i).dimensionOrOverworld())) {
					dimensionsMatch = false;
				}
			}
			if (!dimensionsMatch || decodedPoints != points || decodedMarkers != markers
					|| buf.readableBytes() != 0) {
				dev.transport.TransportMod.LOGGER.warn(
						"[transport] sketch payload mismatch: sent {} lines/{} points/{} markers, decoded {}/{}/{}, dims={}",
						payload.sketches().size(), points, markers, decoded.sketches().size(),
						decodedPoints, decodedMarkers, dimensionsMatch);
				return;
			}
			dev.transport.TransportMod.LOGGER.info(
					"[transport] sketches broadcast: {} lines, {} points, {} markers, {} bytes",
					payload.sketches().size(), points, markers, bytes);
		} catch (RuntimeException e) {
			dev.transport.TransportMod.LOGGER.warn("[transport] sketch payload self-check failed: {}",
					e.toString());
		}
	}
}
