package dev.transport.net;

import dev.transport.TransportMod;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.List;

/**
 * Recorded routes as polylines, for the client to draw on a map.
 *
 * <p>The server does the sampling: the client only needs points to plot. Sending steps instead would
 * push the reconstruction maths into every client and make map mods depend on our step format.
 */
public record RoutesPayload(List<Entry> routes) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<RoutesPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("routes"));

	public static final StreamCodec<RegistryFriendlyByteBuf, RoutesPayload> STREAM_CODEC =
			StreamCodec.composite(
					Entry.STREAM_CODEC.apply(ByteBufCodecs.list()),
					RoutesPayload::routes,
					RoutesPayload::new);

	public record Entry(String id, String name, String dimension, List<BlockPos> points) {
		public static final StreamCodec<RegistryFriendlyByteBuf, Entry> STREAM_CODEC =
				StreamCodec.composite(
						ByteBufCodecs.STRING_UTF8, Entry::id,
						ByteBufCodecs.STRING_UTF8, Entry::name,
						ByteBufCodecs.STRING_UTF8, Entry::dimension,
						BlockPos.STREAM_CODEC.apply(ByteBufCodecs.list()), Entry::points,
						Entry::new);
	}

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
