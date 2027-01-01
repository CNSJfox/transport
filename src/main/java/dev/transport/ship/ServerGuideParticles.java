package dev.transport.ship;

import dev.transport.TransportConfig;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/**
 * Server-side guidance particles for players whose client does not have Harbor installed.
 *
 * <p>The mod is designed to be useful with a **server-only install**. Clients without it cannot be
 * asked to spawn particles, so the server does that for them: one particle per couple of ticks,
 * sent to that single player only ({@code ServerLevel#sendParticles(ServerPlayer, ...)}), which is
 * both cheap and invisible to everyone else. Clients that do have the mod keep the cheaper
 * client-side path and skip this entirely.
 */
public final class ServerGuideParticles {
	/** Two particles per second is enough to read a bearing without painting the screen. */
	private static final int INTERVAL_TICKS = 10;

	private ServerGuideParticles() {
	}

	public static void tick(MinecraftServer server, long tick) {
		if (tick % INTERVAL_TICKS != 0L) {
			return;
		}
		TransportConfig cfg = TransportConfig.get();
		if (cfg.guideSpacingBlocks <= 0.0) {
			return;
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			// Skip players whose client runs Harbor: they render it themselves, better and cheaper.
			if (ServerPlayNetworking.canSend(player, dev.transport.net.GuidePayload.TYPE)) {
				continue;
			}
			if (!(player.getVehicle() instanceof AbstractBoat boat)
					|| !(player.level() instanceof ServerLevel level)) {
				continue;
			}
			Optional<Port> target = PortManager.navTarget(server, player);
			if (target.isEmpty() || !target.get().dimension().equals(level.dimension())) {
				continue;
			}
			if (!ShipTracker.isInWater(boat)) {
				continue;
			}
			Vec3 pos = boat.position();
			Vec3 to = target.get().center().subtract(pos);
			Vec3 flat = new Vec3(to.x, 0.0, to.z);
			if (flat.lengthSqr() < 1.0E-4) {
				continue;
			}
			Vec3 dir = flat.normalize();
			Vec3 spot = pos.add(dir.scale(cfg.guideSpacingBlocks));
			level.sendParticles(player, ParticleTypes.SOUL_FIRE_FLAME, true, true,
					spot.x, pos.y + 0.22, spot.z, 1, 0.0, 0.0, 0.0, 0.0);
		}
	}
}
