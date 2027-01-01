package dev.transport.ship;

import dev.transport.TransportConfig;
import dev.transport.port.Port;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Draws a port's trigger box for a while, so admins can see exactly what they registered.
 *
 * <p>Particles are sent by the server rather than drawn by the client: a vanilla client must be able to
 * see the outline, and a modded client must not see it twice.
 *
 * <p>Two things made the first version invisible in practice, both fixed here:
 * <ul>
 *     <li>the ring was drawn at {@code minY}, which for a harbour registered from the water down is the
 *     <b>bottom face, buried inside the terrain</b>; it is now drawn on the local surface instead;</li>
 *     <li>particles were sent without {@code force}, so anything past the client's normal particle
 *     range (a large harbour) was never delivered.</li>
 * </ul>
 * The four corners additionally get red vertical bars spanning {@code minY..maxY}, which is the only
 * way to see the box's height at a glance.
 */
public final class PortOutlines {
	/** Orange, so it reads as "harbour boundary" instead of mimicking a navigation particle. */
	private static final DustParticleOptions ORANGE = new DustParticleOptions(0xFF8C2A, 1.4F);
	/** Red corner bars, one per box corner. */
	private static final DustParticleOptions RED = new DustParticleOptions(0xFF2020, 1.2F);

	private record Outline(ResourceKey<Level> dimension, AABB area, String portId, long expireTick) {
	}

	private static final List<Outline> ACTIVE = new ArrayList<>();
	/** Diagnostics for tests: particles emitted by the most recent draw pass. */
	private static int lastParticleCount;

	private PortOutlines() {
	}

	public static void show(Port port, int seconds, long serverTick) {
		ACTIVE.removeIf(outline -> outline.portId().equals(port.id()));
		ACTIVE.add(new Outline(port.dimension(), port.area(), port.id(), serverTick + seconds * 20L));
	}

	public static int activeCount() {
		return ACTIVE.size();
	}

	public static int lastParticleCount() {
		return lastParticleCount;
	}

	public static void clear() {
		ACTIVE.clear();
	}

	/** Called once per server tick: draws every active outline, then expires old ones. */
	public static void tick(MinecraftServer server, long serverTick) {
		if (ACTIVE.isEmpty()) {
			return;
		}
		Iterator<Outline> iterator = ACTIVE.iterator();
		while (iterator.hasNext()) {
			Outline outline = iterator.next();
			if (serverTick > outline.expireTick()) {
				iterator.remove();
				continue;
			}
			ServerLevel level = server.getLevel(outline.dimension());
			if (level == null) {
				continue;
			}
			draw(level, outline.area());
		}
	}

	private static void draw(ServerLevel level, AABB area) {
		double step = TransportConfig.get().areaOutlineStep;
		int drawn = 0;

		// Horizontal ring, on whatever surface each column actually has.
		for (double x = area.minX; x <= area.maxX; x += step) {
			drawn += particle(level, ORANGE, x, surfaceY(level, x, area.minZ, area) + 1.1, area.minZ);
			drawn += particle(level, ORANGE, x, surfaceY(level, x, area.maxZ, area) + 1.1, area.maxZ);
		}
		for (double z = area.minZ; z <= area.maxZ; z += step) {
			drawn += particle(level, ORANGE, area.minX, surfaceY(level, area.minX, z, area) + 1.1, z);
			drawn += particle(level, ORANGE, area.maxX, surfaceY(level, area.maxX, z, area) + 1.1, z);
		}

		// Red vertical bars on the four corners: minY..maxY, offset slightly outward so the bars are not
		// hidden inside the corner blocks.
		double[][] corners = {
				{area.minX - 0.35, area.minZ - 0.35},
				{area.maxX + 0.35, area.minZ - 0.35},
				{area.minX - 0.35, area.maxZ + 0.35},
				{area.maxX + 0.35, area.maxZ + 0.35},
		};
		for (double[] corner : corners) {
			for (double y = area.minY; y <= area.maxY; y += 1.0) {
				drawn += particle(level, RED, corner[0], y + 0.5, corner[1]);
			}
		}

		lastParticleCount = drawn;
	}

	private static int particle(ServerLevel level, DustParticleOptions type, double x, double y, double z) {
		// force = true: a harbour can be wider than the client's normal particle range.
		level.sendParticles(type, true, false, x, y, z, 1, 0.0, 0.0, 0.0, 0.0);
		return 1;
	}

	/** Highest standable surface in the box's Y range, so the ring is visible from above. */
	private static double surfaceY(ServerLevel level, double x, double z, AABB area) {
		int bx = (int) Math.floor(x);
		int bz = (int) Math.floor(z);
		int top = (int) Math.ceil(area.maxY);
		int bottom = (int) Math.floor(area.minY);
		for (int y = top; y >= bottom; y--) {
			var state = level.getBlockState(new net.minecraft.core.BlockPos(bx, y, bz));
			if (!state.isAir()) {
				return y;
			}
		}
		return bottom;
	}

	/** Exposed for documentation/tests: where the ring centre would be drawn. */
	public static Vec3 probeSurface(ServerLevel level, Port port) {
		AABB area = port.area();
		Vec3 centre = area.getCenter();
		return new Vec3(centre.x, surfaceY(level, centre.x, centre.z, area) + 1.1, centre.z);
	}
}
