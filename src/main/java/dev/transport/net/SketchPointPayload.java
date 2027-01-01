package dev.transport.net;

import dev.transport.TransportMod;
import dev.transport.route.SketchKind;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * One vertex of a hand-drawn line, sent from the map's drawing mode.
 *
 * <p>The client does the picking (it is the only side that knows where the cursor is on the map), the
 * server does the storing. {@code finished} marks a vertex that also closes the line.
 *
 * <p>{@code color}, {@code kind}, {@code dashed} and {@code dimension} only matter for the first vertex
 * of a new line; later vertices keep the line's existing properties.
 */
public record SketchPointPayload(String line, int x, int z, boolean finished, int color,
		SketchKind kind, boolean dashed, String dimension) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<SketchPointPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("sketch_point"));

	public static final StreamCodec<RegistryFriendlyByteBuf, SketchPointPayload> STREAM_CODEC =
			StreamCodec.of(
					(buf, payload) -> {
						buf.writeUtf(payload.line());
						buf.writeInt(payload.x());
						buf.writeInt(payload.z());
						buf.writeBoolean(payload.finished());
						buf.writeInt(payload.color());
						buf.writeByte(payload.kind().ordinal());
						buf.writeBoolean(payload.dashed());
						buf.writeUtf(payload.dimension() == null ? "" : payload.dimension());
					},
					buf -> {
						String line = buf.readUtf();
						int x = buf.readInt();
						int z = buf.readInt();
						boolean finished = buf.readBoolean();
						int color = buf.readInt();
						int ordinal = buf.readByte();
						SketchKind kind = SketchKind.values()[Math.max(0, Math.min(
								SketchKind.values().length - 1, ordinal))];
						boolean dashed = buf.readBoolean();
						return new SketchPointPayload(line, x, z, finished, color, kind, dashed,
								buf.readUtf());
					});

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
