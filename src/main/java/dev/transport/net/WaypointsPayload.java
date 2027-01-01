package dev.transport.net;

import dev.transport.TransportMod;
import dev.transport.route.WaypointData;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.ArrayList;
import java.util.List;

/**
 * Waypoints (network nodes) for the map overlay and the minimap markers.
 *
 * <p>{@code connected} says the node has at least one recorded leg; {@code neighbors} lists the nodes it is
 * joined to, so the client can draw the network itself instead of only the recorded polylines.
 */
public record WaypointsPayload(List<Entry> waypoints) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<WaypointsPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("waypoints"));

	public static final StreamCodec<RegistryFriendlyByteBuf, WaypointsPayload> STREAM_CODEC =
			StreamCodec.of(
					(buf, payload) -> {
						buf.writeVarInt(payload.waypoints.size());
						for (Entry entry : payload.waypoints) {
							buf.writeUtf(entry.id());
							buf.writeUtf(entry.name());
							buf.writeUtf(entry.dimension());
							buf.writeInt(entry.x());
							buf.writeInt(entry.z());
							buf.writeByte(entry.kind().ordinal());
							buf.writeBoolean(entry.connected());
							buf.writeVarInt(entry.neighbors().size());
							for (String neighbor : entry.neighbors()) {
								buf.writeUtf(neighbor);
							}
						}
					},
					buf -> {
						int size = buf.readVarInt();
						List<Entry> entries = new ArrayList<>(size);
						for (int i = 0; i < size; i++) {
							String id = buf.readUtf();
							String name = buf.readUtf();
							String dimension = buf.readUtf();
							int x = buf.readInt();
							int z = buf.readInt();
							WaypointData.Kind kind = WaypointData.Kind.values()[Math.max(0,
									Math.min(WaypointData.Kind.values().length - 1, buf.readByte()))];
							boolean connected = buf.readBoolean();
							int neighbors = buf.readVarInt();
							List<String> ids = new ArrayList<>(neighbors);
							for (int n = 0; n < neighbors; n++) {
								ids.add(buf.readUtf());
							}
							entries.add(new Entry(id, name, dimension, x, z, kind, connected, ids));
						}
						return new WaypointsPayload(entries);
					});

	public record Entry(String id, String name, String dimension, int x, int z,
			WaypointData.Kind kind, boolean connected, List<String> neighbors) {
	}

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
