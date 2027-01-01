package dev.transport.ship;

import dev.transport.TransportConfig;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Autopilot for airport hops on a happy ghast.
 *
 * <p>Air travel is deliberately flown like a helicopter, not an aeroplane: climb straight up to the cruise
 * altitude, fly level, then descend straight down onto the pad. There is no channel to follow, and a
 * diagonal approach kept clipping terrain and looking like a dive. The cruise height is 200 by default; an
 * airport that already sits above that gets its own altitude plus a margin, so the ghast never dives into a
 * mountain it is supposed to clear.
 *
 * <p>Two things make the flight smooth instead of twitchy:
 * <ul>
 *     <li>the rider's client is not allowed to send vehicle positions during the flight
 *     ({@code ServerMoveVehicleMixin}) - otherwise the client and this autopilot fight over the ghast's
 *     position every single tick, which reads as shaking in place;</li>
 *     <li>the entity's AI is paused for the duration and every step is clamped, so no vanilla goal and no
 *     snap-to-altitude can jerk it around. The AI and gravity come back on landing or when the flight is
 *     cancelled.</li>
 * </ul>
 */
public final class AirNavigator {
	/** Default cruise altitude. */
	private static final int CRUISE_Y = 200;
	/** Extra clearance above a high airport. */
	private static final int HIGH_MARGIN = 20;
	/** Distance at which the destination counts as reached, per axis. */
	private static final double ARRIVE_RADIUS = 1.0;
	/** Horizontal distance at which the ghast stops cruising and hovers over the pad to descend. */
	private static final double HOVER_RADIUS = 1.0;
	/** Max yaw change per tick while pointing the ghast along its flight path. */
	private static final float MAX_YAW_STEP = 8.0F;

	private static final Map<UUID, Flight> FLIGHTS = new ConcurrentHashMap<>();

	/** One voyage: vertical take-off, level cruise, vertical landing - a helicopter, not a glider. */
	private record Flight(String targetId, double cruiseY, double destX, double destY, double destZ,
			UUID mountId) {
	}

	private AirNavigator() {
	}

	/**
	 * Releases every ghast the autopilot was holding. Called when the server stops: {@code NoAI} and
	 * {@code NoGravity} are persisted on the entity, so a frozen ghast must not be written to disk.
	 */
	public static void clear(MinecraftServer server) {
		for (UUID playerId : FLIGHTS.keySet()) {
			Flight flight = FLIGHTS.get(playerId);
			if (flight == null) {
				continue;
			}
			for (ServerLevel level : server.getAllLevels()) {
				Entity mount = level.getEntity(flight.mountId());
				if (mount != null) {
					release(mount);
					break;
				}
			}
		}
		FLIGHTS.clear();
	}

	public static boolean isFlying(UUID player) {
		return FLIGHTS.containsKey(player);
	}

	public static void stop(ServerPlayer player) {
		Flight flight = FLIGHTS.remove(player.getUUID());
		if (flight == null) {
			return;
		}
		if (player.getVehicle() instanceof Entity mount) {
			release(mount);
		} else {
			releaseById(player, flight.mountId());
		}
	}

	/** Kept for callers that only have the id (e.g. server shutdown paths). */
	public static void stop(UUID player) {
		FLIGHTS.remove(player);
	}

	/** Starts a flight to an airport, if the player is riding a happy ghast. */
	public static boolean begin(ServerPlayer player, Port airport) {
		if (!(player.getVehicle() instanceof Entity mount)) {
			return false;
		}
		if (mount.getType() != EntityType.HAPPY_GHAST) {
			return false;
		}
		Vec3 destination = parkingSpot(player.level().getServer(), airport);
		double cruise = Math.max(CRUISE_Y, destination.y + HIGH_MARGIN);
		FLIGHTS.put(player.getUUID(), new Flight(airport.id(), cruise, destination.x, destination.y,
				destination.z, mount.getUUID()));
		hold(mount);
		return true;
	}

	/**
	 * Where the ghast actually parks: the dock block's horizontal centre at the dock's own Y.
	 *
	 * <p>Deliberately not {@code BlockPos#getCenter()}: that adds 0.5 to Y as well, which would park the
	 * ghast half a block above the "3 above the marker" spot the airport was created with.
	 */
	public static Vec3 parkingSpot(Port airport) {
		return new Vec3(airport.dock().getX() + 0.5, airport.dock().getY(),
				airport.dock().getZ() + 0.5);
	}

	/** Parking spot with an optional per-airport override set by /Transport port dock. */
	public static Vec3 parkingSpot(net.minecraft.server.MinecraftServer server, Port airport) {
		var override = dev.transport.route.DockData.get(server).byPort(airport.id());
		if (override.isPresent()) {
			var dock = override.get();
			return new Vec3(dock.x(), dock.y(), dock.z());
		}
		return parkingSpot(airport);
	}

	/** Advances every in-flight ghast one tick. */
	public static void tick(MinecraftServer server) {
		if (FLIGHTS.isEmpty()) {
			return;
		}
		TransportConfig cfg = TransportConfig.get();
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			Flight flight = FLIGHTS.get(player.getUUID());
			if (flight == null) {
				continue;
			}
			if (!(player.getVehicle() instanceof Entity mount) || !(mount.level() instanceof ServerLevel)) {
				FLIGHTS.remove(player.getUUID());
				releaseById(player, flight.mountId());
				continue;
			}
			if (mount.getType() != EntityType.HAPPY_GHAST) {
				// Someone swapped the vehicle mid-flight; hand control back instead of dragging the new one.
				FLIGHTS.remove(player.getUUID());
				release(mount);
				continue;
			}
			Vec3 pos = mount.position();
			Vec3 dest = new Vec3(flight.destX(), flight.destY(), flight.destZ());
			// airSpeed is in blocks/second; the simulation moves in blocks/tick.
			double speed = Math.max(0.1, cfg.airSpeed / 20.0);

			double dx = dest.x - pos.x;
			double dz = dest.z - pos.z;
			double horizontal = Math.hypot(dx, dz);
			double vertical = dest.y - pos.y;
			if (horizontal <= ARRIVE_RADIUS && Math.abs(vertical) <= ARRIVE_RADIUS) {
				arrive(player, mount, flight);
				continue;
			}

			// Helicopter profile: straight up to cruise, level flight, straight down onto the pad.
			// No diagonal glide - the rider asked to take off and land vertically.
			if (horizontal > HOVER_RADIUS) {
				if (pos.y < flight.cruiseY() - 0.05) {
					move(mount, player, pos,
							new Vec3(pos.x, Math.min(flight.cruiseY(), pos.y + speed), pos.z));
					continue;
				}
				if (pos.y > flight.cruiseY() + 0.05) {
					move(mount, player, pos,
							new Vec3(pos.x, Math.max(flight.cruiseY(), pos.y - speed), pos.z));
					continue;
				}
				// Level cruise towards the point above the pad; the last step stops exactly overhead.
				double step = Math.min(speed, horizontal);
				move(mount, player, pos,
						new Vec3(pos.x + dx / horizontal * step, flight.cruiseY(),
								pos.z + dz / horizontal * step));
				continue;
			}
			// Over the pad: descend vertically to the parking height.
			if (pos.y > dest.y + 0.02) {
				move(mount, player, pos, new Vec3(pos.x, Math.max(dest.y, pos.y - speed), pos.z));
				continue;
			}
			arrive(player, mount, flight);
		}
	}

	private static void arrive(ServerPlayer player, Entity mount, Flight flight) {
		FLIGHTS.remove(player.getUUID());
		mount.setPos(flight.destX(), flight.destY(), flight.destZ());
		mount.setDeltaMovement(Vec3.ZERO);
		mount.hurtMarked = true;
		player.connection.send(ClientboundMoveVehiclePacket.fromEntity(mount));
		release(mount);
		PortManager.stopNav(player);
		dev.transport.util.Localizer.send(player,
				dev.transport.util.Tr.of("air.arrived", flight.targetId())
						.withStyle(net.minecraft.ChatFormatting.AQUA));
	}

	/** Freezes the ghast while the autopilot owns it: no AI goals, no gravity, no residual motion. */
	private static void hold(Entity mount) {
		mount.setNoGravity(true);
		mount.setDeltaMovement(Vec3.ZERO);
		if (mount instanceof Mob mob) {
			mob.setNoAi(true);
			mob.getNavigation().stop();
		}
	}

	/** Hands the ghast back to vanilla (and its rider). */
	private static void release(Entity mount) {
		mount.setNoGravity(false);
		mount.setDeltaMovement(Vec3.ZERO);
		if (mount instanceof Mob mob) {
			mob.setNoAi(false);
			mob.getNavigation().stop();
		}
	}

	/** Finds a mount that is no longer under the player (dismount, relog) and releases it. */
	private static void releaseById(ServerPlayer player, UUID mountId) {
		if (player.level() instanceof ServerLevel level) {
			Entity mount = level.getEntity(mountId);
			if (mount != null) {
				release(mount);
			}
		}
	}

	private static void move(Entity mount, ServerPlayer rider, Vec3 from, Vec3 to) {
		mount.setNoGravity(true);
		mount.setDeltaMovement(Vec3.ZERO);
		mount.setPos(to.x, to.y, to.z);
		// Point the body along the path, but only a little per tick: a full snap every step is exactly the
		// kind of rotation jitter that looks like twitching.
		double dx = to.x - from.x;
		double dz = to.z - from.z;
		if (mount instanceof LivingEntity living && dx * dx + dz * dz > 1.0E-6) {
			float wanted = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
			float yaw = living.getYRot() + Mth.clamp(Mth.wrapDegrees(wanted - living.getYRot()),
					-MAX_YAW_STEP, MAX_YAW_STEP);
			living.setYRot(yaw);
			living.setYHeadRot(yaw);
		}
		mount.hurtMarked = true;
		rider.connection.send(ClientboundMoveVehiclePacket.fromEntity(mount));
	}
}
