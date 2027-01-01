package dev.transport.client;

import dev.transport.net.GuidePayload;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** Client-side mirror of the server's "you are navigating to X" state, plus the autopilot flag. */
public final class GuideState {
	private static volatile BlockPos target = BlockPos.ZERO;
	private static volatile boolean active;
	private static volatile boolean autopilot;

	private GuideState() {
	}

	public static void apply(GuidePayload payload) {
		target = payload.target();
		active = payload.active();
		autopilot = payload.autopilot();
	}

	public static void clear() {
		active = false;
		autopilot = false;
		target = BlockPos.ZERO;
	}

	public static boolean isActive() {
		return active;
	}

	/** True while the server wants this client to steer its boat. */
	public static boolean isAutopilot() {
		return active && autopilot;
	}

	public static Vec3 targetCenter() {
		return Vec3.atCenterOf(target);
	}
}
