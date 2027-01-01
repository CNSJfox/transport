package dev.transport.net;

import dev.transport.TransportMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.ArrayList;
import java.util.List;

/** Named lines for the map: an ordered list of segments; geometry is composed client-side from routes. */
public record LinesPayload(List<Entry> lines) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<LinesPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("lines"));

	public static final StreamCodec<RegistryFriendlyByteBuf, LinesPayload> STREAM_CODEC = StreamCodec.of(
			(buf, payload) -> {
				buf.writeVarInt(payload.lines.size());
				for (Entry entry : payload.lines) {
					buf.writeUtf(entry.id());
					buf.writeUtf(entry.name());
					buf.writeVarInt(entry.segments().size());
					for (Seg seg : entry.segments()) {
						buf.writeUtf(seg.segment());
						buf.writeBoolean(seg.reverse());
					}
				}
			},
			buf -> {
				int size = buf.readVarInt();
				List<Entry> lines = new ArrayList<>(size);
				for (int i = 0; i < size; i++) {
					String id = buf.readUtf();
					String name = buf.readUtf();
					int count = buf.readVarInt();
					List<Seg> segments = new ArrayList<>(count);
					for (int s = 0; s < count; s++) {
						segments.add(new Seg(buf.readUtf(), buf.readBoolean()));
					}
					lines.add(new Entry(id, name, segments));
				}
				return new LinesPayload(lines);
			});

	public record Entry(String id, String name, List<Seg> segments) {
	}

	public record Seg(String segment, boolean reverse) {
	}

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
