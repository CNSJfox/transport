package dev.transport.ship;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * Geometry shared by both sides of the autopilot (server decides, client steers).
 *
 * <p>Minecraft yaw: 0 = south (+Z), 90 = west (-X), 180 = north (-Z), 270 = east (+X), so the
 * forward vector for a yaw is {@code (-sin(yaw), 0, cos(yaw))}.
 */
public final class NavMath {
	/** Heading offsets tried in order; the smallest deviation with open water wins. */
	public static final double[] FAN = {0, 10, -10, 20, -20, 30, -30, 45, -45, 60, -60, 90, -90};

	private NavMath() {
	}

	public static float yawTo(Vec3 from, Vec3 to) {
		return (float) wrapDegrees(Math.toDegrees(Math.atan2(-(to.x - from.x), to.z - from.z)));
	}

	public static double wrapDegrees(double degrees) {
		double value = degrees % 360.0;
		if (value >= 180.0) {
			value -= 360.0;
		}
		if (value < -180.0) {
			value += 360.0;
		}
		return value;
	}

	public static Vec3 forward(float yaw) {
		double radians = Math.toRadians(yaw);
		return new Vec3(-Math.sin(radians), 0.0, Math.cos(radians));
	}

	/** First heading in the fan that has water all the way out, or {@code null} when boxed in. */
	public static Float safeHeading(Level level, Vec3 pos, float desiredYaw, double lookAhead) {
		for (double offset : FAN) {
			float yaw = (float) wrapDegrees(desiredYaw + offset);
			if (clearAhead(level, pos, yaw, lookAhead)) {
				return yaw;
			}
		}
		return null;
	}

	public static boolean clearAhead(Level level, Vec3 pos, float yaw, double lookAhead) {
		Vec3 forward = forward(yaw);
		for (double step = 1.5; step <= lookAhead; step += 1.5) {
			if (!navigable(level, pos.x + forward.x * step, pos.y, pos.z + forward.z * step)) {
				return false;
			}
		}
		return true;
	}

	public static boolean navigable(Level level, double x, double y, double z) {
		BlockPos pos = BlockPos.containing(x, y, z);
		return level.getFluidState(pos).is(FluidTags.WATER)
				|| level.getFluidState(pos.above()).is(FluidTags.WATER);
	}

	/**
	 * How much open water sits to the sides of a heading, in blocks, capped at {@code maxSide}.
	 * A value below the configured shore margin means "this line hugs the bank".
	 */
	public static double sideClearance(Level level, Vec3 pos, float yaw, double maxSide) {
		double[] sides = sides(level, pos, yaw, maxSide);
		return Math.min(sides[0], sides[1]);
	}

	/**
	 * Water to each side of a heading: {@code [plusLateral, minusLateral]} in blocks.
	 *
	 * <p>The plus side is {@code (-forward.z, 0, forward.x)}, i.e. the side you reach by <b>increasing</b>
	 * yaw; that makes the pair directly usable as a steering bias without sign juggling elsewhere.
	 */
	public static double[] sides(Level level, Vec3 pos, float yaw, double maxSide) {
		Vec3 lateral = new Vec3(-forward(yaw).z, 0.0, forward(yaw).x);
		double plus = 0.0;
		for (double step = 1.0; step <= maxSide; step += 1.0) {
			if (!navigable(level, pos.x + lateral.x * step, pos.y, pos.z + lateral.z * step)) {
				break;
			}
			plus = step;
		}
		double minus = 0.0;
		for (double step = 1.0; step <= maxSide; step += 1.0) {
			if (!navigable(level, pos.x - lateral.x * step, pos.y, pos.z - lateral.z * step)) {
				break;
			}
			minus = step;
		}
		return new double[]{plus, minus};
	}

	/**
	 * Pick a heading that keeps the hull off the bank, and centred when it cannot.
	 *
	 * <p>The margin is <b>adaptive</b>, which is what makes a 5-wide canal work: the controller first
	 * measures the best side clearance any candidate can offer ({@code best}). The bar becomes
	 * {@code min(margin, best)}, so in open water it still demands the configured 4 blocks, while in a
	 * narrow canal it settles for the ~2 blocks the channel physically has instead of giving up.
	 *
	 * <p>Order of preference:
	 * <ol>
	 *     <li>smallest deviation from {@code desiredYaw} with water ahead and
	 *     {@code side >= min(margin, best)};</li>
	 *     <li>otherwise the candidate with the largest side clearance;</li>
	 *     <li>{@code null} only when nothing has water ahead, or the best side clearance is under
	 *     {@value #MIN_SAILABLE_CLEARANCE} (genuinely boxed in).</li>
	 * </ol>
	 *
	 * <p>Finally a centring bias of up to {@value #MAX_CENTER_BIAS_DEG} degrees is added towards the
	 * roomier side. Without it a narrow channel is a wall-grinder: the hull drifts to one bank and the
	 * boat loses speed against it, even though "straight ahead" is technically clear.
	 */
	public static Float pickHeading(Level level, Vec3 pos, float desiredYaw, double lookAhead, double margin) {
		double probe = Math.max(margin, MIN_SAILABLE_CLEARANCE) + 1.0;
		double[] candidates = new double[FAN.length];
		float[] yaws = new float[FAN.length];
		double[] plusSides = new double[FAN.length];
		double[] minusSides = new double[FAN.length];
		int count = 0;
		double best = -1.0;

		for (double offset : FAN) {
			float yaw = (float) wrapDegrees(desiredYaw + offset);
			if (!clearAhead(level, pos, yaw, lookAhead)) {
				continue;
			}
			double minSide = Double.MAX_VALUE;
			double plusSum = 0.0;
			double minusSum = 0.0;
			int samples = 0;
			for (double ahead : new double[]{2.0, lookAhead * 0.6, lookAhead}) {
				Vec3 sample = pos.add(forward(yaw).scale(Math.min(ahead, lookAhead)));
				double[] sides = sides(level, sample, yaw, probe);
				plusSum += sides[0];
				minusSum += sides[1];
				minSide = Math.min(minSide, Math.min(sides[0], sides[1]));
				samples++;
			}
			if (samples == 0) {
				continue;
			}
			yaws[count] = yaw;
			candidates[count] = minSide;
			plusSides[count] = plusSum / samples;
			minusSides[count] = minusSum / samples;
			best = Math.max(best, minSide);
			count++;
		}

		if (count == 0 || best < MIN_SAILABLE_CLEARANCE) {
			return null;
		}

		double required = Math.min(margin, best);
		int chosen = -1;
		for (int i = 0; i < count; i++) {
			if (candidates[i] >= required) {
				chosen = i;
				break;
			}
		}
		if (chosen < 0) {
			chosen = 0;
			for (int i = 1; i < count; i++) {
				if (candidates[i] > candidates[chosen]) {
					chosen = i;
				}
			}
		}

		// Centring: steer towards the side with more room, proportional to the imbalance.
		double imbalance = plusSides[chosen] - minusSides[chosen];
		double bias = Math.max(-MAX_CENTER_BIAS_DEG, Math.min(MAX_CENTER_BIAS_DEG, imbalance * 4.0));
		return (float) wrapDegrees(yaws[chosen] + bias);
	}

	/** Below this much water on the tighter side there is no line worth taking. */
	private static final double MIN_SAILABLE_CLEARANCE = 1.0;
	/** Cap on the centring correction, in degrees. */
	private static final double MAX_CENTER_BIAS_DEG = 18.0;


	/** A canal-following solution: the axis to sail along and how far off-centre the hull is. */
	public record Canal(float axisYaw, double halfWidth, double offset, double clearance) {
	}

	/**
	 * Finds the local axis of a water corridor and how far the hull sits from its centreline.
	 *
	 * <p>Why this instead of "bias the heading by the clearance difference": that only nudges the bow and
	 * works on straight, axis-aligned canals. A canal can run at any angle, and on a diagonal the two
	 * cardinal directions both look equally open, so a heading bias oscillates between them. Here the axis
	 * is found by scoring directions by their <b>minimum</b> side clearance - the direction along the
	 * corridor is the one where both sides are widest - and then the lateral offset is measured
	 * perpendicular to that axis. Steering at (axis + atan(offset / lookAhead)) holds the centreline for
	 * straight, diagonal and gently curving canals alike.
	 *
	 * @param yawHint preferred direction (towards the next waypoint), used to break ties
	 * @return {@code null} when the surrounding water is too open to be a canal
	 */
	public static Canal canal(Level level, Vec3 pos, float yawHint, double probe, double maxHalfWidth) {
		float bestAxis = yawHint;
		double bestClearance = -1.0;
		for (int step = 0; step < 180; step += 5) {
			// Only look at directions that still make progress, otherwise the axis could point backwards.
			float yaw = (float) wrapDegrees(yawHint + (step <= 90 ? step : step - 180));
			if (Math.abs(yawDeltaLocal(yaw, yawHint)) > 85.0) {
				continue;
			}
			double clearance = sideClearance(level, pos, yaw, probe);
			if (clearance > bestClearance) {
				bestClearance = clearance;
				bestAxis = yaw;
			}
		}
		if (bestClearance < 0 || bestClearance > maxHalfWidth) {
			return null;
		}
		double[] sides = sides(level, pos, bestAxis, probe);
		double offset = (sides[0] - sides[1]) / 2.0;
		return new Canal(bestAxis, (sides[0] + sides[1]) / 2.0, offset, Math.min(sides[0], sides[1]));
	}

	private static double yawDeltaLocal(double current, double target) {
		double d = (target - current) % 360.0;
		if (d > 180.0) {
			d -= 360.0;
		}
		if (d < -180.0) {
			d += 360.0;
		}
		return d;
	}

	/** Distance from a point to the nearest dry block on either side, used by tests and diagnostics. */
	public static double distanceToShore(Level level, Vec3 pos, float yaw, double maxSide) {
		return sideClearance(level, pos, yaw, maxSide);
	}
}
