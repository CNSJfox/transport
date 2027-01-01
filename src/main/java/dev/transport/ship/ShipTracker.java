package dev.transport.ship;

import dev.transport.TransportConfig;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Per-boat state sampled from the boat tick mixin.
 *
 * <p>Robustness notes for modded servers:
 * <ul>
 *     <li>Speed is measured from <b>actual position delta</b>, not {@code getDeltaMovement()}.
 *     Mods that rewrite boat physics (or write velocity directly) still produce a correct delta.</li>
 *     <li>{@code getDeltaMovement()} is only used to confirm a heading when the delta is tiny,
 *     which happens when a boat is pushed into a block face and jitters.</li>
 *     <li>A displacement larger than {@value #TELEPORT_BLOCKS} blocks in one tick is treated as a
 *     teleport: speed is zeroed and no departure event fires, so /tp shenanigans cannot fake a
 *     departure or spam the preloader.</li>
 *     <li>Only boats with a <b>player</b> controlling passenger are tracked. Empty boats, hopper
 *     minecart chains and mob-driven boats are ignored.</li>
 * </ul>
 */
public final class ShipTracker {
	private static final double TELEPORT_BLOCKS = 32.0;
	/** How often (ticks) the expensive port-containment lookup runs per boat. */
	private static final int PORT_CHECK_INTERVAL = 5;

	private static final Map<Integer, BoatState> STATES = new HashMap<>();

	private ShipTracker() {
	}

	public static final class BoatState {
		public Vec3 lastPos;
		public Vec3 heading = Vec3.ZERO;
		public double speed;
		public String portId;
		public UUID driver;
		public int cooldown;
		public long lastSeenTick;

		public boolean sailing(double threshold) {
			return speed >= threshold;
		}
	}

	/** Called from the AbstractBoat tick mixin, every tick, for every boat. */
	public static void onBoatTick(AbstractBoat boat) {
		if (!(boat.level() instanceof ServerLevel level)) {
			return;
		}
		LivingEntity controller = boat.getControllingPassenger();
		if (!(controller instanceof ServerPlayer player)) {
			// Boat without a real driver: forget it so a stray boat cannot hold a budget slot.
			STATES.remove(boat.getId());
			return;
		}

		BoatState state = STATES.computeIfAbsent(boat.getId(), id -> new BoatState());
		state.driver = player.getUUID();
		state.lastSeenTick = level.getGameTime();

		Vec3 now = boat.position();
		if (state.lastPos == null) {
			state.lastPos = now;
			state.heading = horizontal(boat.getDeltaMovement());
			return;
		}

		double dx = now.x - state.lastPos.x;
		double dz = now.z - state.lastPos.z;
		double horizontal = Math.sqrt(dx * dx + dz * dz);

		if (horizontal > TELEPORT_BLOCKS) {
			state.speed = 0.0;
			state.heading = Vec3.ZERO;
		} else {
			// Exponential smoothing keeps a single stutter frame from cancelling a preload plan.
			state.speed = state.speed * 0.55 + horizontal * 0.45;
		if (dev.transport.TransportConfig.get().logSpeed && boat.tickCount % 100 == 0) {
			dev.transport.TransportMod.LOGGER.info("[speed] boat {} {}/s ({} /tick)",
					boat.getId(), String.format("%.1f", state.speed * 20.0),
					String.format("%.3f", state.speed));
		}
			if (horizontal > 0.02) {
				Vec3 delta = new Vec3(dx, 0.0, dz).normalize();
				state.heading = state.heading.lengthSqr() < 1.0E-6 ? delta : state.heading.scale(0.7).add(delta.scale(0.3)).normalize();
			} else {
				Vec3 motion = horizontal(boat.getDeltaMovement());
				if (motion.lengthSqr() > 1.0E-6) {
					state.heading = motion;
				}
			}
		}
		state.lastPos = now;
		if (state.cooldown > 0) {
			state.cooldown--;
		}

		if (isInWater(boat) && needsPortCheck(level, boat)) {
			updatePort(level, boat, player, state, now);
		}

		if (TransportConfig.get().debugLog && level.getGameTime() % 40L == 0L) {
			dev.transport.TransportMod.LOGGER.info("[harbor] boat {} speed={} heading={} port={}",
					boat.getId(), String.format("%.2f", state.speed), state.heading, state.portId);
		}
	}

	private static boolean needsPortCheck(ServerLevel level, AbstractBoat boat) {
		return (level.getGameTime() + boat.getId()) % PORT_CHECK_INTERVAL == 0L;
	}

	private static void updatePort(ServerLevel level, AbstractBoat boat, ServerPlayer player, BoatState state, Vec3 now) {
		Optional<Port> here = PortManager.portAt(level, now);
		String currentId = here.map(Port::id).orElse(null);
		if (Objects.equals(currentId, state.portId)) {
			return;
		}

		MinecraftServer server = level.getServer();
		if (state.portId != null) {
			Port left = PortManager.byId(server, state.portId).orElse(null);
			if (left != null) {
				boolean fastEnough = state.speed >= TransportConfig.get().speedThreshold;
				if (fastEnough && state.cooldown <= 0) {
					PortManager.sendDeparture(player, left);
					state.cooldown = Math.max(20, left.cooldownTicks());
					dev.transport.TransportMod.LOGGER.debug("[harbor] depart {} -> {}", left.id(), currentId);
				}
			}
		}

		if (here.isPresent()) {
			Port arrived = here.get();
			PortManager.sendArrival(player, arrived);
			PortManager.navTarget(server, player)
					.filter(target -> target.id().equals(arrived.id()))
					.ifPresent(target -> PortManager.stopNav(player));
		}

		state.portId = currentId;
	}

	/** A boat counts as "on water" for preloading only when the hull is floating. */
	public static boolean isInWater(AbstractBoat boat) {
		return boat.status == AbstractBoat.Status.IN_WATER || boat.isUnderWater();
	}

	public static Optional<BoatState> state(int boatId) {
		return Optional.ofNullable(STATES.get(boatId));
	}

	public static double speedOf(AbstractBoat boat) {
		BoatState state = STATES.get(boat.getId());
		return state == null ? 0.0 : state.speed;
	}

	public static Vec3 headingOf(AbstractBoat boat) {
		BoatState state = STATES.get(boat.getId());
		return state == null ? Vec3.ZERO : state.heading;
	}

	/** Drop boats that stopped existing (unloaded chunks, despawn, /kill). */
	public static void prune(MinecraftServer server) {
		long now = server.overworld().getGameTime();
		Iterator<Map.Entry<Integer, BoatState>> it = STATES.entrySet().iterator();
		while (it.hasNext()) {
			BoatState state = it.next().getValue();
			if (now - state.lastSeenTick > 100L) {
				it.remove();
			}
		}
	}

	public static void clear() {
		STATES.clear();
	}

	public static int tracked() {
		return STATES.size();
	}

	private static Vec3 horizontal(Vec3 v) {
		Vec3 flat = new Vec3(v.x, 0.0, v.z);
		return flat.lengthSqr() < 1.0E-6 ? Vec3.ZERO : flat.normalize();
	}
}
