package dev.transport.preload;

import dev.transport.TransportConfig;
import dev.transport.TransportMod;
import dev.transport.ship.ShipTracker;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Predictive chunk loading for fast boats (HeadStart-style, rewritten for 26.1 tickets).
 *
 * <h2>How the budget works</h2>
 * Two token buckets, both refilled every {@code budgetWindowTicks} (default 10 ticks = 0.5s):
 * <ul>
 *     <li>per player: {@code perPlayerBudgetPerWindow} (default 24)</li>
 *     <li>server wide: {@code globalBudgetPerWindow} (default 64)</li>
 * </ul>
 * Players are visited in a rotating order ({@link #cursor}) so with N sailing players everyone
 * gets a slice; a single whale cannot starve the queue.
 *
 * <h2>Circuit breaker</h2>
 * {@link MinecraftServer#getCurrentSmoothedTickTime()} is the vanilla smoothed MSPT. Above
 * {@code msptPauseThreshold} the planner stops issuing tickets and stays paused until the average
 * drops under {@code msptResumeThreshold} (hysteresis, so it cannot flap every 10 ticks).
 *
 * <h2>Why tickets and not {@code getChunk()} </h2>
 * {@code getChunk(..., FULL, true)} blocks the server thread while the chunk generates - that is
 * exactly the stall we are trying to avoid. A {@code FLAG_LOADING} ticket at level 33 marks the
 * chunk as needed, and {@code getChunkFuture} hands generation to the chunk worker pool.
 */
public final class ChunkPreloader {
	private static final Map<Long, Integer> IN_FLIGHT = new HashMap<>();
	private static final Map<UUID, Integer> PER_PLAYER_USED = new HashMap<>();
	private static final LongSet SEEN_THIS_WINDOW = new LongOpenHashSet();

	private static TicketType preloadTicket;
	private static int windowStartTick = -1;
	private static int globalUsed;
	private static int cursor;
	private static boolean paused;
	private static long totalRequested;
	private static long totalPauses;

	private ChunkPreloader() {
	}

	private static TicketType ticket() {
		TransportConfig cfg = TransportConfig.get();
		if (preloadTicket == null) {
			// FLAG_LOADING (not FLAG_PERSIST): these tickets die with the runtime, never on disk.
			preloadTicket = new TicketType(cfg.ticketTimeoutTicks, TicketType.FLAG_LOADING);
		}
		return preloadTicket;
	}

	public static void onServerTick(MinecraftServer server, int serverTick) {
		TransportConfig cfg = TransportConfig.get();
		if (!cfg.preloadEnabled) {
			return;
		}
		boolean newWindow = windowStartTick < 0 || serverTick - windowStartTick >= cfg.budgetWindowTicks;
		if (newWindow) {
			windowStartTick = serverTick;
			globalUsed = 0;
			PER_PLAYER_USED.clear();
			SEEN_THIS_WINDOW.clear();
		}

		if (!checkHealth(server, cfg)) {
			return;
		}

		List<ServerPlayer> sailors = new ArrayList<>();
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (player.getVehicle() instanceof AbstractBoat boat && ShipTracker.isInWater(boat)
					&& ShipTracker.speedOf(boat) >= cfg.speedThreshold
					&& !ShipTracker.headingOf(boat).equals(Vec3.ZERO)) {
				sailors.add(player);
			}
		}
		if (sailors.isEmpty()) {
			expireInFlight(serverTick, cfg);
			return;
		}
		// Cap: a boat farm (or a bot swarm) cannot make the planner's per-tick cost unbounded.
		if (sailors.size() > cfg.maxTrackedBoats) {
			sailors = new ArrayList<>(sailors.subList(0, cfg.maxTrackedBoats));
		}
		sailors.sort(Comparator.comparing(ServerPlayer::getUUID));
		int offset = sailors.isEmpty() ? 0 : cursor++ % sailors.size();

		for (int i = 0; i < sailors.size(); i++) {
			if (globalUsed >= cfg.globalBudgetPerWindow) {
				break;
			}
			ServerPlayer player = sailors.get((offset + i) % sailors.size());
			planForPlayer(server, player, cfg, serverTick);
		}
		expireInFlight(serverTick, cfg);
	}

	private static boolean checkHealth(MinecraftServer server, TransportConfig cfg) {
		float mspt = server.getCurrentSmoothedTickTime();
		if (paused) {
			if (mspt <= cfg.msptResumeThreshold) {
				paused = false;
				TransportMod.LOGGER.info("[harbor] preload resumed (mspt={})", mspt);
			} else {
				return false;
			}
		} else if (mspt > cfg.msptPauseThreshold) {
			paused = true;
			totalPauses++;
			TransportMod.LOGGER.warn("[harbor] preload paused, mspt={} > {}", mspt, cfg.msptPauseThreshold);
			return false;
		}
		return true;
	}

	private static void planForPlayer(MinecraftServer server, ServerPlayer player, TransportConfig cfg, int serverTick) {
		if (!(player.getVehicle() instanceof AbstractBoat boat)) {
			return;
		}
		if (!(boat.level() instanceof ServerLevel level)) {
			return;
		}
		UUID id = player.getUUID();
		int used = PER_PLAYER_USED.getOrDefault(id, 0);
		if (used >= cfg.perPlayerBudgetPerWindow) {
			return;
		}

		Vec3 pos = boat.position();
		Vec3 heading = ShipTracker.headingOf(boat);
		double speed = ShipTracker.speedOf(boat);
		double distance = Math.min(speed * cfg.predictSeconds * 20.0, cfg.maxPredictBlocks);
		if (distance < cfg.sampleStepBlocks) {
			return;
		}

		Vec3 lateral = new Vec3(-heading.z, 0.0, heading.x);

		for (double ahead = cfg.sampleStepBlocks; ahead <= distance; ahead += cfg.sampleStepBlocks) {
			if (globalUsed >= cfg.globalBudgetPerWindow || used >= cfg.perPlayerBudgetPerWindow) {
				break;
			}
			for (int lane = -cfg.corridorWidth; lane <= cfg.corridorWidth; lane++) {
				if (globalUsed >= cfg.globalBudgetPerWindow || used >= cfg.perPlayerBudgetPerWindow) {
					break;
				}
				Vec3 sample = pos.add(heading.scale(ahead)).add(lateral.scale(lane * 16.0));
				ChunkPos sampleChunk = ChunkPos.containing(BlockPos.containing(sample));
				int cx = sampleChunk.x();
				int cz = sampleChunk.z();
				long key = ChunkPos.pack(cx, cz);
				if (SEEN_THIS_WINDOW.contains(key)) {
					continue;
				}
				SEEN_THIS_WINDOW.add(key);
				if (request(level, cx, cz, serverTick)) {
					used++;
					globalUsed++;
					PER_PLAYER_USED.put(id, used);
					totalRequested++;
				}
			}
		}
	}

	private static boolean request(ServerLevel level, int chunkX, int chunkZ, int serverTick) {
		ServerChunkCache chunks = level.getChunkSource();
		if (chunks.hasChunk(chunkX, chunkZ)) {
			return false;
		}
		Long key = ChunkPos.pack(chunkX, chunkZ);
		Integer last = IN_FLIGHT.get(key);
		if (last != null && serverTick - last < TransportConfig.get().ticketTimeoutTicks) {
			return false;
		}

		ChunkPos pos = new ChunkPos(chunkX, chunkZ);
		// Ticket level 33 == ChunkStatus.FULL: the chunk exists and can be sent to clients.
		chunks.addTicketWithRadius(ticket(), pos, 0);
		// Schedule generation on the worker pool instead of blocking the server thread.
		chunks.getChunkFuture(chunkX, chunkZ, ChunkStatus.FULL, true);
		IN_FLIGHT.put(key, serverTick);
		return true;
	}

	private static void expireInFlight(int serverTick, TransportConfig cfg) {
		long ttl = cfg.ticketTimeoutTicks;
		Iterator<Map.Entry<Long, Integer>> it = IN_FLIGHT.entrySet().iterator();
		while (it.hasNext()) {
			if (serverTick - it.next().getValue() > ttl) {
				it.remove();
			}
		}
	}

	/** Called after a config reload so a changed timeout takes effect immediately. */
	public static void resetTicketType() {
		preloadTicket = null;
	}

	/**
	 * Debug hook used by {@code /Transport chunktest}: runs the exact same ticket + future path the
	 * planner uses, for one chunk. Lets a dedicated server verify the preload pipeline without
	 * a player actually sailing (useful in CI / smoke tests).
	 */
	public static boolean debugRequest(ServerLevel level, int chunkX, int chunkZ) {
		return request(level, chunkX, chunkZ, (int) (level.getGameTime() & 0x3FFFFFFF));
	}

	public static void reset() {
		IN_FLIGHT.clear();
		PER_PLAYER_USED.clear();
		SEEN_THIS_WINDOW.clear();
		windowStartTick = -1;
		globalUsed = 0;
		paused = false;
		cursor = 0;
	}

	public static Stats stats() {
		return new Stats(IN_FLIGHT.size(), globalUsed, paused, totalRequested, totalPauses, PER_PLAYER_USED.size());
	}

	public record Stats(int inFlight, int usedThisWindow, boolean paused, long requestedTotal, long pauseCount,
						int activeSailors) {
	}
}
