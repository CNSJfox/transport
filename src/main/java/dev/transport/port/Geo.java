package dev.transport.port;

import dev.transport.util.Tr;
import net.minecraft.network.chat.MutableComponent;

/**
 * Bearing helpers. Minecraft yaw is 0 = south (+Z), 90 = west (-X), 180 = north (-Z), 270 = east (+X).
 * Direction names are translated, not hard-coded, so the same code reads naturally in every locale.
 */
public final class Geo {
	/** Clockwise from south, matching Minecraft's yaw. */
	private static final String[] CARDINAL_KEYS = {
			"dir.south", "dir.southwest", "dir.west", "dir.northwest",
			"dir.north", "dir.northeast", "dir.east", "dir.southeast"
	};

	private Geo() {
	}

	/** Compass bearing (degrees, 0..360) from point A to point B, in Minecraft yaw convention. */
	public static double bearing(double fromX, double fromZ, double toX, double toZ) {
		// atan2(-dx, dz): +Z (south) -> 0, -X (west) -> 90, mirroring MC yaw.
		double deg = Math.toDegrees(Math.atan2(-(toX - fromX), (toZ - fromZ)));
		return (deg + 360.0) % 360.0;
	}

	public static MutableComponent cardinal(double bearing) {
		int idx = (int) Math.round(((bearing % 360.0) + 360.0) % 360.0 / 45.0) % 8;
		return Tr.of(CARDINAL_KEYS[idx]);
	}

	/** Signed shortest delta from {@code current} to {@code target}, in (-180, 180]. */
	public static double yawDelta(double current, double target) {
		double d = (target - current) % 360.0;
		if (d > 180.0) {
			d -= 360.0;
		}
		if (d < -180.0) {
			d += 360.0;
		}
		return d;
	}

	/** "Southwest 317° · 138m" as one translated phrase. */
	public static MutableComponent describe(double distance, double bearing) {
		return Tr.of("geo.describe", cardinal(bearing), Tr.num(bearing, 0), Tr.num(distance, 0));
	}

	/** How a port's outbound heading is written in the panel and in /Transport info. */
	public static MutableComponent heading(float exitYaw) {
		return Tr.of("geo.heading", cardinal(exitYaw), Tr.num(exitYaw, 0));
	}
}
