package dev.transport.net;

import dev.transport.TransportMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * Non-vertex edits to a hand-drawn line: delete it, or flip its direction so the pen can continue it
 * from the other end.
 *
 * <p>Separate from {@link SketchPointPayload} on purpose: a vertex stream should stay a vertex stream.
 */
public record SketchEditPayload(String line, Action action) implements CustomPacketPayload {
	public enum Action {
		/** Remove the whole line. */
		DELETE,
		/** Reverse the vertex order (used when continuing a line from its first point). */
		REVERSE
	}

	public static final CustomPacketPayload.Type<SketchEditPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("sketch_edit"));

	public static final StreamCodec<RegistryFriendlyByteBuf, SketchEditPayload> STREAM_CODEC =
			StreamCodec.of(
					(buf, payload) -> {
						buf.writeUtf(payload.line());
						buf.writeEnum(payload.action());
					},
					buf -> new SketchEditPayload(buf.readUtf(), buf.readEnum(Action.class)));

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
