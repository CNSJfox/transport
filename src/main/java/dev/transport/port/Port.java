package dev.transport.port;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.transport.util.AabbCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Locale;
import java.util.Optional;

/**
 * One harbour. Immutable: mutations produce a new instance and go through {@link PortManager},
 * which owns the {@code setDirty()} call.
 *
 * <p>Field notes:
 * <ul>
 *     <li>{@code id} - stable, player-visible handle ("north_dock"). Not a namespaced identifier,
 *     so admins can type it without a mod prefix. ASCII only (it is a command argument).</li>
 *     <li>{@code dimension} - the level this port physically lives in.</li>
 *     <li>{@code name} - free-form display name; 中文 and spaces are fine.</li>
 *     <li>{@code area} - the trigger box, defined by two fixed corner coordinates. Membership is
 *     X/Z only (see {@link #contains(Vec3)}); Y is descriptive.</li>
 *     <li>{@code dock} - where the quay sign sits, shown by {@code /Transport info}.</li>
 *     <li>{@code exitYaw} - compass heading considered "out to sea".</li>
 * </ul>
 */
public record Port(
		String id,
		ResourceKey<Level> dimension,
		String name,
		AABB area,
		BlockPos dock,
		float exitYaw,
		int cooldownTicks,
		Vec3 stop
) {
	public Port {
		// Encoding a null in an optional codec field throws (Optional.of(null)), which killed the server
		// during autosave. Coercing here covers every construction path, including ones added later.
		if (stop == null) {
			stop = net.minecraft.world.phys.Vec3.ZERO;
		}
	}

	public static final Codec<Port> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.STRING.fieldOf("id").forGetter(Port::id),
			ResourceKey.codec(Registries.DIMENSION).fieldOf("dimension").forGetter(Port::dimension),
			Codec.STRING.fieldOf("name").forGetter(Port::name),
			AabbCodec.CODEC.fieldOf("area").forGetter(Port::area),
			BlockPos.CODEC.fieldOf("dock").forGetter(Port::dock),
			Codec.FLOAT.optionalFieldOf("exit_yaw", 0.0F).forGetter(Port::exitYaw),
			Codec.INT.optionalFieldOf("cooldown", 100).forGetter(Port::cooldownTicks),
			// A nullable field inside a codec group is a trap: decoding a port without a pinned dock made
			// the field null, and DataResult wraps that in Optional.of - a NullPointerException that took
			// the whole port set down with it. Vec3.ZERO (0,0,0) is never valid water, so it stands in.
			AabbCodec.POSITION.optionalFieldOf("stop", net.minecraft.world.phys.Vec3.ZERO)
					.forGetter(Port::stop)
	).apply(instance, Port::new));

	public static String normalizeId(String raw) {
		return raw.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
	}

	/**
	 * Membership test used for arrival / departure / auto-engage.
	 *
	 * <p><b>Deliberately horizontal only.</b> A harbour is a patch of water, not a slice of altitude:
	 * with a full 3D test, two ports whose Y ranges do not overlap could never reach each other
	 * ("must have the same Y to travel"). Y is still stored and shown in {@code /Transport info} as a
	 * description of the quay, but it never gates travel.
	 */
	/** True when a manual docking point was pinned (see the codec note about Vec3.ZERO). */
	public boolean hasStop() {
		return stop != null && !stop.equals(net.minecraft.world.phys.Vec3.ZERO);
	}

	public boolean contains(Vec3 pos) {
		return containsHorizontally(pos);
	}

	/** X/Z only - the authoritative "is this position in this harbour" test. */
	public boolean containsHorizontally(Vec3 pos) {
		return pos.x >= area.minX && pos.x <= area.maxX
				&& pos.z >= area.minZ && pos.z <= area.maxZ;
	}

	/** Full 3D containment, kept for diagnostics and future tools that really care about height. */
	public boolean contains3d(Vec3 pos) {
		return area.contains(pos);
	}

	public Vec3 center() {
		return area.getCenter();
	}

	/** Horizontal distance to the trigger box: 0 inside, otherwise the gap to the nearest edge. */
	public double horizontalDistanceToBox(Vec3 pos) {
		double dx = Math.max(0.0, Math.max(area.minX - pos.x, pos.x - area.maxX));
		double dz = Math.max(0.0, Math.max(area.minZ - pos.z, pos.z - area.maxZ));
		return Math.sqrt(dx * dx + dz * dz);
	}

	/** Horizontal distance from a position to this port's centre. */
	public double horizontalDistanceTo(Vec3 pos) {
		Vec3 c = center();
		double dx = c.x - pos.x;
		double dz = c.z - pos.z;
		return Math.sqrt(dx * dx + dz * dz);
	}

	/** Compass bearing from a position to this port: 0 = south, 90 = west, 180 = north, 270 = east. */
	public double bearingFrom(Vec3 pos) {
		Vec3 c = center();
		return Geo.bearing(pos.x, pos.z, c.x, c.z);
	}

	public Port withName(String newName) {
		return new Port(id, dimension, newName, area, dock, exitYaw, cooldownTicks, stop == null ? net.minecraft.world.phys.Vec3.ZERO : stop);
	}

	public Port withArea(AABB newArea, BlockPos newDock, float newExitYaw) {
		return new Port(id, dimension, name, newArea, newDock, newExitYaw, cooldownTicks,
				stop == null ? net.minecraft.world.phys.Vec3.ZERO : stop);
	}

	/** Manual docking point, or {@code null} when it should be derived from the harbour's water. */
	public Port withStop(Vec3 newStop) {
		return new Port(id, dimension, name, area, dock, exitYaw, cooldownTicks,
				newStop == null ? net.minecraft.world.phys.Vec3.ZERO : newStop);
	}
}
