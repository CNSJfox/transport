package dev.transport.net;

import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.ArrayList;
import java.util.List;

/**
 * Full harbour list, pushed to clients so they can draw markers (HUD and/or map mods).
 *
 * <p>Sent on join and after any mutation. A server with a few dozen ports sends well under 4 KB, and
 * only when something actually changed — not per tick.
 */
public record PortsPayload(List<Entry> entries) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<PortsPayload> TYPE =
			new CustomPacketPayload.Type<>(dev.transport.TransportMod.id("ports"));

	public static final StreamCodec<RegistryFriendlyByteBuf, PortsPayload> STREAM_CODEC = StreamCodec.of(
			(buf, payload) -> {
				buf.writeVarInt(payload.entries.size());
				for (Entry entry : payload.entries) {
					buf.writeUtf(entry.id());
					buf.writeUtf(entry.name());
					buf.writeUtf(entry.dimension());
					buf.writeBlockPos(new BlockPos(entry.x(), entry.y(), entry.z()));
					buf.writeBoolean(entry.airport());
				}
			},
			buf -> {
				int size = buf.readVarInt();
				List<Entry> entries = new ArrayList<>(size);
				for (int i = 0; i < size; i++) {
					String id = buf.readUtf();
					String name = buf.readUtf();
					String dimension = buf.readUtf();
					BlockPos pos = buf.readBlockPos();
					boolean airport = buf.readBoolean();
					entries.add(new Entry(id, name, dimension, pos.getX(), pos.getY(), pos.getZ(), airport));
				}
				return new PortsPayload(List.copyOf(entries));
			}
	);

	public PortsPayload {
		entries = List.copyOf(entries);
	}

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}

	public record Entry(String id, String name, String dimension, int x, int y, int z,
			boolean airport) {
	}
}
