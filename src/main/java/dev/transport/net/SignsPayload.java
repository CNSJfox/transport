package dev.transport.net;

import dev.transport.TransportMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.ArrayList;
import java.util.List;

/** Map signs for the world map overlay. */
public record SignsPayload(List<Entry> signs) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<SignsPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("signs"));

	public record Entry(String id, String dimension, int x, int z, String text, int color) {
	}

	public static final StreamCodec<RegistryFriendlyByteBuf, SignsPayload> STREAM_CODEC = StreamCodec.of(
			(buf, payload) -> {
				buf.writeVarInt(payload.signs().size());
				for (Entry entry : payload.signs()) {
					buf.writeUtf(entry.id());
					buf.writeUtf(entry.dimension());
					buf.writeInt(entry.x());
					buf.writeInt(entry.z());
					buf.writeUtf(entry.text());
					buf.writeInt(entry.color());
				}
			},
			buf -> {
				int size = buf.readVarInt();
				List<Entry> entries = new ArrayList<>(size);
				for (int i = 0; i < size; i++) {
					entries.add(new Entry(buf.readUtf(), buf.readUtf(), buf.readInt(),
							buf.readInt(), buf.readUtf(), buf.readInt()));
				}
				return new SignsPayload(entries);
			});

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
