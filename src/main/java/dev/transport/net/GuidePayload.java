package dev.transport.net;

import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.phys.Vec3;

/**
 * Tiny S2C state packet: "guidance target here / off", plus the autopilot flag.
 *
 * <p>One packet per {@code navRefreshTicks} (default 1s) per navigating player. Particle spawning
 * and autopilot steering both happen client-side, so a boat at full speed costs the server ~3 bytes
 * per second instead of 20+ particle packets and position corrections.
 */
public record GuidePayload(BlockPos target, boolean active, boolean autopilot) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<GuidePayload> TYPE =
			new CustomPacketPayload.Type<>(dev.transport.TransportMod.id("guide"));

	public static final StreamCodec<RegistryFriendlyByteBuf, GuidePayload> STREAM_CODEC =
			StreamCodec.composite(
					BlockPos.STREAM_CODEC, GuidePayload::target,
					ByteBufCodecs.BOOL, GuidePayload::active,
					ByteBufCodecs.BOOL, GuidePayload::autopilot,
					GuidePayload::new
			);

	public static GuidePayload of(Vec3 center) {
		return new GuidePayload(BlockPos.containing(center), true, false);
	}

	public static GuidePayload of(Vec3 center, boolean autopilot) {
		return new GuidePayload(BlockPos.containing(center), true, autopilot);
	}

	public static GuidePayload cleared() {
		return new GuidePayload(BlockPos.ZERO, false, false);
	}

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
