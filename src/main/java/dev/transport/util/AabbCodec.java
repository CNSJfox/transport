package dev.transport.util;

import com.mojang.serialization.Codec;
import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * {@link AABB} has no vanilla Codec in 26.1 (checked against the 26.1.2 jar), so we store it as
 * a fixed-length double list. Keeping it local means port files stay readable and version-proof.
 */
public final class AabbCodec {
	/** A single x/y/z position, for optional points such as a manual docking spot. */
	public static final com.mojang.serialization.Codec<net.minecraft.world.phys.Vec3> POSITION =
			com.mojang.serialization.Codec.DOUBLE.listOf().comapFlatMap(
					list -> list.size() == 3
							? com.mojang.serialization.DataResult.success(
									new net.minecraft.world.phys.Vec3(list.get(0), list.get(1), list.get(2)))
							: com.mojang.serialization.DataResult.error(() -> "expected 3 doubles"),
					vec -> java.util.List.of(vec.x, vec.y, vec.z));
	private AabbCodec() {
	}

	public static final Codec<AABB> CODEC = Codec.DOUBLE
			.listOf(6, 6)
			.xmap(
					list -> new AABB(list.get(0), list.get(1), list.get(2), list.get(3), list.get(4), list.get(5)),
					box -> List.of(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ)
			);

	public static AABB cube(double x, double y, double z, double radiusXZ, double radiusY) {
		return new AABB(
				x - radiusXZ, y - radiusY, z - radiusXZ,
				x + radiusXZ, y + radiusY, z + radiusXZ
		);
	}
}
