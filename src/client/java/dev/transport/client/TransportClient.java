package dev.transport.client;

import dev.transport.TransportConfig;
import dev.transport.net.GuidePayload;
import dev.transport.ship.NavMath;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Route guidance rendering.
 *
 * <p>All particles are spawned on the client from the synced {@link GuidePayload} - the server sends
 * one tiny packet per second per navigating player and nothing else. That is the difference between
 * "20 particle packets/tick/boat" and "3 bytes/tick/boat" on a busy harbour server.
 *
 * <p>Aiming: particles are dropped on the water surface {@code guideSpacingBlocks} ahead of the hull
 * along the great-circle-ish bearing to the port, fanned sideways by {@code guideSpread}. Velocity is
 * almost zero (0.02 b/t) so they read as a trail, not confetti, and a single particle per tick keeps
 * the view clear.
 */
public class TransportClient implements ClientModInitializer {
	/** 按键分类：选项 → 控制 → 按键绑定 里会显示 "Transport"。 */
	private static final net.minecraft.client.KeyMapping.Category KEY_CATEGORY =
			net.minecraft.client.KeyMapping.Category.register(dev.transport.TransportMod.id("main"));
	/** 呼出铁路线路图（可在 选项→控制→按键绑定 里改；默认 V）。 */
	public static final net.minecraft.client.KeyMapping RAIL_MAP =
			net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper.registerKeyMapping(
					new net.minecraft.client.KeyMapping("key.transport.rail_map",
							com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
							org.lwjgl.glfw.GLFW.GLFW_KEY_V, KEY_CATEGORY));

	/** 绑定/解绑悬停的铁路线；默认不绑键，避免和 Xaero 冲突，玩家可在控制里自行设置。 */
	public static final net.minecraft.client.KeyMapping BIND_RAIL_LINE =
			net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper.registerKeyMapping(
					new net.minecraft.client.KeyMapping("key.transport.bind_rail_line",
							com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
							org.lwjgl.glfw.GLFW.GLFW_KEY_UNKNOWN, KEY_CATEGORY));
	public static final net.minecraft.client.KeyMapping UNBIND_RAIL_LINE =
			net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper.registerKeyMapping(
					new net.minecraft.client.KeyMapping("key.transport.unbind_rail_line",
							com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
							org.lwjgl.glfw.GLFW.GLFW_KEY_UNKNOWN, KEY_CATEGORY));

	/** 每 tick 轮询快捷键（只在打开地图时生效）。 */
	private static void pollRailKeys() {
		while (BIND_RAIL_LINE.consumeClick()) {
			SketchPen.triggerBindShortcut();
		}
		while (UNBIND_RAIL_LINE.consumeClick()) {
			SketchPen.triggerUnbindShortcut();
		}
	}

	private static final org.slf4j.Logger LOGGER =
			org.slf4j.LoggerFactory.getLogger("transport-client");
	/** Dimension last seen, so map markers are re-plotted when the player changes world. */
	private static String lastDimension;
	/** Counts client ticks between Xaero bridge retries. */
	private static int bridgeProbeTicks;

	private static String cachedParticleId;
	private static ParticleOptions cachedParticle;
	/** Cached steering decision; re-planned every few ticks because the shore scan is not free. */
	private static long nextPlanTick;

	@Override
	public void onInitializeClient() {
		LOGGER.info("[transport-client] client initialising");
		McMapFont.install();
		try {
			MapButton.register();
			MapOverlay.register();
			SketchPen.register();
			WallMapSelection.register();
			LOGGER.info("[transport-client] map button hook installed");
		} catch (Throwable t) {
			LOGGER.error("[transport-client] map button hook failed", t);
		}
		try {
			ClientPlayNetworking.registerGlobalReceiver(GuidePayload.TYPE, (payload, context) ->
					context.client().execute(() -> GuideState.apply(payload)));
			ClientPlayNetworking.registerGlobalReceiver(dev.transport.net.PortsPayload.TYPE, (payload, context) ->
					context.client().execute(() -> PortMarkers.apply(payload)));
			ClientPlayNetworking.registerGlobalReceiver(dev.transport.net.SketchesPayload.TYPE, (payload, context) ->
					context.client().execute(() -> SketchMarkers.apply(payload)));
			ClientPlayNetworking.registerGlobalReceiver(dev.transport.net.RoutesPayload.TYPE, (payload, context) ->
					context.client().execute(() -> RouteMarkers.apply(payload)));
			ClientPlayNetworking.registerGlobalReceiver(dev.transport.net.SignsPayload.TYPE, (payload, context) ->
					context.client().execute(() -> SignMarkers.apply(payload)));
			ClientPlayNetworking.registerGlobalReceiver(dev.transport.net.LinesPayload.TYPE, (payload, context) ->
					context.client().execute(() -> LineMarkers.apply(payload)));
			ClientPlayNetworking.registerGlobalReceiver(dev.transport.net.WaypointsPayload.TYPE,
					(payload, context) ->
							context.client().execute(() -> WaypointMarkers.apply(payload)));
			ClientPlayNetworking.registerGlobalReceiver(dev.transport.net.RailLinesPayload.TYPE,
					(payload, context) ->
							context.client().execute(() -> RailLineMarkers.apply(payload)));
			ClientVersionGuard.register();
			ClientTickEvents.END_CLIENT_TICK.register(TransportClient::onEndTick);
			LOGGER.info("[transport-client] receivers registered");
		} catch (Throwable t) {
			LOGGER.error("[transport-client] receiver registration failed", t);
		}
	}

	private static void onEndTick(Minecraft client) {
		if (client.screen == null && client.player != null) {
			while (RAIL_MAP.consumeClick()) {
				client.setScreen(new RailMapScreen(null));
			}
		}
		// Map housekeeping runs regardless of whether a route is active.
		if (client.level != null) {
			if (++bridgeProbeTicks >= 100) {
				bridgeProbeTicks = 0;
				if (!XaeroBridge.isUsable()) {
					XaeroBridge.probe();
				}
			}
			String dimension = RouteMarkers.currentDimension();
			if (!java.util.Objects.equals(dimension, lastDimension)) {
				lastDimension = dimension;
				RouteMarkers.refresh();
				PortMarkers.apply(PortMarkers.lastPayload());
			}
		}
		if (!GuideState.isActive()) {
			return;
		}
		LocalPlayer player = client.player;
		if (player == null || client.level == null) {
			return;
		}
		if (!(player.getVehicle() instanceof AbstractBoat boat)) {
			return;
		}
		TransportConfig cfg = TransportConfig.get();
		if (GuideState.isAutopilot()) {
		}
		if (!cfg.clientSideParticles) {
			return;
		}
		// Client-side field read via the access widener; identical class in the client jar.
		if (boat.status != AbstractBoat.Status.IN_WATER) {
			return;
		}

		Vec3 motion = boat.getDeltaMovement();
		double speed = Math.sqrt(motion.x * motion.x + motion.z * motion.z);
		if (speed < cfg.guideMinSpeed) {
			return;
		}

		Vec3 from = boat.position();
		Vec3 to = GuideState.targetCenter().subtract(from);
		Vec3 flat = new Vec3(to.x, 0.0, to.z);
		if (flat.lengthSqr() < 1.0E-4) {
			return;
		}
		Vec3 dir = flat.normalize();
		Vec3 side = new Vec3(-dir.z, 0.0, dir.x);

		ParticleOptions particle = particle(cfg);
		if (particle == null) {
			return;
		}

		Vec3 ahead = from.add(dir.scale(cfg.guideSpacingBlocks));
		for (int i = 0; i < cfg.particlesPerTick; i++) {
			double jitter = (ThreadLocalRandom.current().nextDouble() - 0.5) * 2.0 * cfg.guideSpread;
			Vec3 spot = ahead.add(side.scale(jitter));
			client.level.addParticle(particle,
					spot.x, from.y + 0.22, spot.z,
					dir.x * 0.02, 0.008, dir.z * 0.02);
		}

		// Every second, drop a taller marker further out so the bearing is readable at speed.
		if (client.level.getGameTime() % 20L == 0L) {
			Vec3 far = from.add(dir.scale(cfg.guideSpacingBlocks * 3.0));
			client.level.addParticle(particle, far.x, from.y + 1.4, far.z, 0.0, 0.02, 0.0);
		}
	}


	private static ParticleOptions particle(TransportConfig cfg) {
		if (cfg.particleId.equals(cachedParticleId) && cachedParticle != null) {
			return cachedParticle;
		}
		cachedParticleId = cfg.particleId;
		cachedParticle = null;
		Identifier id = Identifier.tryParse(cfg.particleId);
		if (id == null) {
			return null;
		}
		ParticleType<?> type = BuiltInRegistries.PARTICLE_TYPE.get(id).map(holder -> holder.value()).orElse(null);
		if (type instanceof ParticleOptions options) {
			cachedParticle = options;
		}
		return cachedParticle;
	}



}
