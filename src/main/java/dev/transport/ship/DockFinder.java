package dev.transport.ship;

import dev.transport.port.Port;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where the boat should actually stop.
 *
 * <p>A port's geometric centre is often on the quay, a jetty or a rock: aiming at it made the hull
 * circle the shore and (before the arrival tolerance existed) never finish. This finds the centre of
 * the <b>water inside</b> the harbour instead, and falls back to the nearest water outside the box when
 * the whole box is dry land.
 *
 * <p>Results are cached briefly: the water does not move, but players do re-shape harbours, and a
 * per-tick full box scan on a 48x48 harbour would be a pointless cost.
 */
public final class DockFinder {
	private record Dock(Vec3 point, boolean insideWater, long computedAt) {
	}

	private static final Map<String, Dock> CACHE = new ConcurrentHashMap<>();
	/** Cache lifetime in ticks. */
	private static final long TTL = 200L;

	private DockFinder() {
	}

	public static void clear() {
		CACHE.clear();
	}

	public static Vec3 dockPoint(ServerLevel level, Port port, int searchRadius) {
		if (port.hasStop()) {
			// Manually pinned by an admin: respected verbatim, no water heuristics.
			return port.stop();
		}
		long now = level.getGameTime();
		Dock cached = CACHE.get(port.id());
		if (cached != null && now - cached.computedAt() < TTL
				&& cached.point().distanceToSqr(port.center()) < 1.0E8) {
			return cached.point();
		}
		Dock computed = compute(level, port, searchRadius);
		CACHE.put(port.id(), computed);
		return computed.point();
	}

	public static boolean dockIsInsideWater(ServerLevel level, Port port, int searchRadius) {
		Vec3 point = dockPoint(level, port, searchRadius);
		return NavMath.navigable(level, point.x, point.y, point.z);
	}

	private static Dock compute(ServerLevel level, Port port, int searchRadius) {
		AABB area = port.area();
		int minX = (int) Math.floor(area.minX);
		int maxX = (int) Math.ceil(area.maxX);
		int minZ = (int) Math.floor(area.minZ);
		int maxZ = (int) Math.ceil(area.maxZ);
		int y = (int) Math.floor(area.minY);

		// Guard against absurd boxes (a typo in two corners should not cost a million block reads).
		long cells = (long) (maxX - minX + 1) * (maxZ - minZ + 1);
		if (cells > 65_536L) {
			return new Dock(port.center(), false, level.getGameTime());
		}

		double sumX = 0;
		double sumZ = 0;
		int count = 0;
		double sampleY = y;
		for (int x = minX; x <= maxX; x++) {
			for (int z = minZ; z <= maxZ; z++) {
				if (NavMath.navigable(level, x + 0.5, y, z + 0.5)) {
					sumX += x + 0.5;
					sumZ += z + 0.5;
					count++;
					sampleY = y;
				} else if (NavMath.navigable(level, x + 0.5, y + 1, z + 0.5)) {
					sumX += x + 0.5;
					sumZ += z + 0.5;
					count++;
					sampleY = y + 1;
				}
			}
		}
		if (count > 0) {
			Vec3 centre = new Vec3(sumX / count, sampleY, sumZ / count);
			// Snap to a real water tile near the centroid so the target is reachable, not a corner of four blocks.
			Vec3 snapped = snapToWater(level, centre, 3);
			return new Dock(snapped != null ? snapped : centre, true, level.getGameTime());
		}

		// Dry box: nearest water outside it, then its local neighbourhood.
		Vec3 nearest = nearestWaterOutside(level, area, y, searchRadius);
		if (nearest != null) {
			return new Dock(nearest, false, level.getGameTime());
		}
		return new Dock(port.center(), false, level.getGameTime());
	}

	private static Vec3 snapToWater(ServerLevel level, Vec3 point, int radius) {
		int x0 = (int) Math.floor(point.x);
		int z0 = (int) Math.floor(point.z);
		int y = (int) Math.floor(point.y);
		for (int r = 0; r <= radius; r++) {
			for (int dx = -r; dx <= r; dx++) {
				for (int dz = -r; dz <= r; dz++) {
					if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
						continue;
					}
					int x = x0 + dx;
					int z = z0 + dz;
					if (NavMath.navigable(level, x + 0.5, y, z + 0.5)) {
						return new Vec3(x + 0.5, y, z + 0.5);
					}
					if (NavMath.navigable(level, x + 0.5, y + 1, z + 0.5)) {
						return new Vec3(x + 0.5, y + 1, z + 0.5);
					}
				}
			}
		}
		return null;
	}

	private static Vec3 nearestWaterOutside(ServerLevel level, AABB area, int y, int radius) {
		for (int r = 1; r <= radius; r++) {
			for (int x = (int) Math.floor(area.minX) - r; x <= (int) Math.ceil(area.maxX) + r; x++) {
				for (int z = (int) Math.floor(area.minZ) - r; z <= (int) Math.ceil(area.maxZ) + r; z++) {
					boolean onRing = x < area.minX || x > area.maxX || z < area.minZ || z > area.maxZ;
					if (!onRing) {
						continue;
					}
					if (NavMath.navigable(level, x + 0.5, y, z + 0.5)
							|| NavMath.navigable(level, x + 0.5, y + 1, z + 0.5)) {
						return new Vec3(x + 0.5, y, z + 0.5);
					}
				}
			}
		}
		return null;
	}
}
