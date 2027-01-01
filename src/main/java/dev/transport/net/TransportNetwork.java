package dev.transport.net;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Play-channel payload registration + null-safe send helpers. */
public final class TransportNetwork {
	private TransportNetwork() {
	}

	public static void registerPayloads() {
		PayloadTypeRegistry.serverboundPlay().register(VersionPayload.TYPE, VersionPayload.STREAM_CODEC);
		PayloadTypeRegistry.clientboundPlay().register(VersionPayload.TYPE, VersionPayload.STREAM_CODEC);
		PayloadTypeRegistry.serverboundPlay().register(WallMapTilePayload.TYPE, WallMapTilePayload.STREAM_CODEC);
		PayloadTypeRegistry.serverboundPlay().register(SketchPointPayload.TYPE, SketchPointPayload.STREAM_CODEC);
		PayloadTypeRegistry.serverboundPlay().register(SketchUndoPayload.TYPE, SketchUndoPayload.STREAM_CODEC);
		PayloadTypeRegistry.serverboundPlay().register(SketchEditPayload.TYPE, SketchEditPayload.STREAM_CODEC);
		PayloadTypeRegistry.serverboundPlay().register(SketchMarkerPayload.TYPE, SketchMarkerPayload.STREAM_CODEC);
		PayloadTypeRegistry.clientboundPlay().register(RoutesPayload.TYPE, RoutesPayload.STREAM_CODEC);
		PayloadTypeRegistry.clientboundPlay().register(SketchesPayload.TYPE, SketchesPayload.STREAM_CODEC);
		PayloadTypeRegistry.clientboundPlay().register(GuidePayload.TYPE, GuidePayload.STREAM_CODEC);
		PayloadTypeRegistry.clientboundPlay().register(PortsPayload.TYPE, PortsPayload.STREAM_CODEC);
		PayloadTypeRegistry.clientboundPlay().register(dev.transport.net.SignsPayload.TYPE,
				dev.transport.net.SignsPayload.STREAM_CODEC);
		PayloadTypeRegistry.clientboundPlay().register(dev.transport.net.LinesPayload.TYPE,
				dev.transport.net.LinesPayload.STREAM_CODEC);
		PayloadTypeRegistry.clientboundPlay().register(dev.transport.net.WaypointsPayload.TYPE,
				dev.transport.net.WaypointsPayload.STREAM_CODEC);
		PayloadTypeRegistry.clientboundPlay().register(RailLinesPayload.TYPE, RailLinesPayload.STREAM_CODEC);
	}

	public static void sendTo(ServerPlayer player, CustomPacketPayload payload) {
		// canSend() guards against a vanilla client / a client that refused the channel.
		if (ServerPlayNetworking.canSend(player, payload.type())) {
			ServerPlayNetworking.send(player, payload);
		}
	}

	/** Push the harbour list to one player (join, or a client that just installed the mod). */
	public static void sendPorts(ServerPlayer player, PortsPayload payload) {
		sendTo(player, payload);
	}

	/** Push the harbour list to everyone; called after create/remove/link/unlink. */
	public static void broadcastPorts(MinecraftServer server, PortsPayload payload) {
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			sendTo(player, payload);
		}
	}
}
