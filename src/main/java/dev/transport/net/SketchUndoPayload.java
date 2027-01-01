package dev.transport.net;

import dev.transport.TransportMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * "Undo the last vertex of this line", sent by the pen tool's Backspace.
 *
 * <p>A separate payload rather than a flag inside {@link SketchPointPayload}: appending and removing
 * points are different operations, and a reader of the point stream should never have to interpret a
 * vertex as "delete the previous one".
 */
public record SketchUndoPayload(String line) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<SketchUndoPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("sketch_undo"));

	public static final StreamCodec<RegistryFriendlyByteBuf, SketchUndoPayload> STREAM_CODEC =
			StreamCodec.of(
					(buf, payload) -> buf.writeUtf(payload.line()),
					buf -> new SketchUndoPayload(buf.readUtf()));

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
