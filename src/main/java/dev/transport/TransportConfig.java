package dev.transport;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * JSON-backed configuration. Written to {@code config/harbor.json} on first launch.
 * <p>
 * Every value is clamped in {@link #normalize()} so a hand-edited, out-of-range config cannot
 * turn the preloader into a lag machine.
 */
public final class TransportConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static TransportConfig INSTANCE = new TransportConfig();

	// --- general ---
	public boolean debugLog = false;
	/** true: guidance particles are spawned by the client from a tiny synced state payload. */
	public boolean clientSideParticles = true;

	// --- chunk preloading ---
	public boolean preloadEnabled = true;
	/** Horizontal blocks/tick a boat must exceed before we start predicting. 1.2 b/t = 24 m/s. */
	public double speedThreshold = 1.2;
	/** How many seconds ahead to look. Distance is also capped by {@link #maxPredictBlocks}. */
	public double predictSeconds = 3.0;
	public double maxPredictBlocks = 192.0;
	/** How far apart prediction samples are, in blocks. */
	public double sampleStepBlocks = 12.0;
	/** Chunks to each side of the predicted line. */
	public int corridorWidth = 2;
	/** How often the planner runs, in server ticks (10 = twice a second). */
	public int tickInterval = 10;
	/** Budget window length in ticks. */
	public int budgetWindowTicks = 10;
	/** Max new chunks a single player may trigger per window. */
	public int perPlayerBudgetPerWindow = 24;
	/** Max new chunks the whole server may trigger per window. */
	public int globalBudgetPerWindow = 64;
	/** Pause preloading above this smoothed server tick time (ms). */
	public double msptPauseThreshold = 40.0;
	/** Resume once smoothed tick time drops below this (ms). */
	public double msptResumeThreshold = 32.0;
	/** Lifetime of a preload ticket, in ticks. 400 = 20s, enough to arrive and then decay. */
	public long ticketTimeoutTicks = 400L;
	/** Hard cap on simultaneously tracked boats so a boat farm cannot starve the scheduler. */
	public int maxTrackedBoats = 64;

	// --- guidance particles ---
	public String particleId = "minecraft:soul_fire_flame";
	public int particlesPerTick = 1;
	/** Distance ahead of the hull where particles are placed. */
	public double guideSpacingBlocks = 6.0;
	/** Minimum boat speed (blocks/tick) before client particles appear. */
	public double guideMinSpeed = 0.35;
	/** Lateral spread of the particle fan, in blocks. */
	public double guideSpread = 0.8;

	// --- minecarts ---


	/**
	 * Forces one language for every player, e.g. {@code "zh_cn"}. Empty means "each player's own client
	 * language". Values are normalised to the six shipped locales; unknown ones fall back to en_us.
	 */
	public String languageOverride = "";

	// ---- pathfinding (0.2): water-only A* so the boat goes around obstacles instead of into them
	/** Master switch; false restores the old "steer straight at the port centre" behaviour. */
	public boolean pathfinding = true;
	/** Half-width of the corridor the search may explore around the straight line, in blocks. */
	/** Hard cap on expanded grid nodes per search; protects the tick budget on big oceans. */
	/** How often a route is recomputed, in ticks. */
	/** Distance at which a waypoint counts as reached. */
	/** How far ahead one search reaches; the route is re-planned as the hull advances. */
	/** Grid resolution used for far targets (1 = per block). */
	/** Distances above this use the coarse grid. */
	/** Longest leg the boat will attempt in one go; farther harbours require a stopover. */
	/** Hold the centreline of narrow canals (including diagonal ones). */
	/** Water narrower than this half-width counts as a canal. */
	/** How far ahead the centreline is aimed at, in blocks. */
	/** Narrow water slows the hull down: at full speed a 3-wide channel cannot be held. */

	// ---- arrival (0.2.1): stop circling when the quay itself is dry land
	/** A boat this close to the trigger box counts as arrived, even if the box is on the quay. */
	public double autopilotArrivalTolerance = 6.0;
	/** Inside this radius the final approach ignores shore avoidance and slows down. */

	// ---- port area display (0.2.1)
	/** Spacing between outline particles, in blocks. */
	public double areaOutlineStep = 1.5;
	/** Default duration of an outline when the command omits seconds. */
	public int areaOutlineSeconds = 15;
	/** Announce "you entered port X" when a player walks or sails into a harbour. */
	public boolean portEnterNotice = true;
	/** 玩家进入/离开区划图层里的闭合画线范围时提示一次。 */
	public boolean zoneEnterNotice = true;
	/** Dock at the centre of the harbour's water instead of its geometric centre. */
	public boolean dockAtWaterCenter = true;
	/** How far outside a dry box to look for water, in blocks. */
	public int dockSearchRadius = 16;
	/**
	 * Link a newly created harbour to its nearest waypoint automatically.
	 *
	 * <p>Off by default: proximity is not connectivity (the nearest node can be across a river), and a
	 * silent auto-link is hard to notice when it is wrong. {@code /Transport waypoint autolink} does the
	 * same pass on demand for existing harbours.
	 */
	/** Disable the vanilla "moved too quickly" check: our vehicles legitimately exceed its threshold. */
	public boolean autoLinkPorts = false;
	/** Disable the vanilla "moved too quickly" check: our vehicles legitimately exceed its threshold. */
	public boolean disableMovedTooQuickly = true;
	/** Diagnostic speed logging (boat/minecart). Off by default: it spams logs on busy servers. */
	public boolean logSpeed = false;
	/** Hard cap in blocks/second, like the vanilla max_minecart_speed gamerule (0 = no cap). */
	public double maxMinecartSpeed = 64.0;
	/** Extra factor on curves/slopes (vanilla cap x this). 1 = vanilla. */
	public double curveSpeedFactor = 1.0;
	/** Extra speed per tick while on a powered rail (blocks/tick). */
	public double poweredRailBoost = 0.12;
	/** Stop the cart at an unpowered powered rail (station brake). Off by default: it blocks slopes. */
	public boolean stopAtUnpoweredRail = false;
	/** Drive ridden minecarts along the rails (breaks the vanilla curve/slope speed limit). */
	public boolean railFollow = true;
	/**
	 * 没有目的站时是否也沿线路方向自动行驶。
	 *
	 * <p>默认 {@code false}：列车要先用 {@code station goto} 指定目的站才发车，
	 * 否则玩家一上车车就自己走了（"没指定终点就移动"）。想恢复"上车即沿线开"改成 {@code true}。
	 */
	public boolean railDriveWithoutDestination = false;
	/** 允许"高速过急弯冲出轨道"（作为特性保留）：true 时不减速、直接按当前方向飞出去。 */
	public boolean railAllowDerail = true;
	/** 自动驾驶进站前自动减速（>50 格/秒提前 20 格，>20 格/秒提前 8 格），默认开。 */
	public boolean railSoftBrake = true;
	/** Radius used by automatic and bulk harbour linking. */
	public int autoLinkRadius = 32;
	/** Minimum distance between two waypoints; closer than this is treated as a duplicate. */
	public int waypointMinSpacing = 8;

	// --- port interaction ---
	/** Default half-extents (blocks towards +/-X and +/-Z) used by /Transport port create when none are given. */
	public double defaultPortSizeX = 24.0;
	public double defaultPortSizeZ = 24.0;
	public int navRefreshTicks = 20;

	// --- autopilot ---
	public boolean autopilotEnabled = true;
	/** Sit in a boat inside a harbour with a route set -> the server takes the tiller. */
	public boolean autopilotAutoEngage = true;
	/** Forward speed while on autopilot, in blocks/tick. Vanilla paddling tops out near 0.4. */
	public double autopilotSpeed = 1.6;
	/**
	 * Happy-ghast autopilot speed, in <b>blocks per second</b> (the boat value is per tick, which made
	 * tuning the ghast a guess). 20 b/s is a calm cruise; the old hard-coded value worked out to 32.
	 */
	public double airSpeed = 16.0;
	/** Max heading change per tick, in degrees. Lower = wider, smoother turns. */
	/** How far the autopilot looks for open water before it decides the route is blocked. */
	/** Preferred water on both sides of the hull. Below this the autopilot steers away from the bank. */
	public int autopilotMaxBoats = 16;

	public static TransportConfig get() {
		return INSTANCE;
	}

	public static Path path() {
		return FabricLoader.getInstance().getConfigDir().resolve("transport.json");
	}

	public static void load() {
		Path file = path();
		if (Files.exists(file)) {
			try {
				String json = Files.readString(file, StandardCharsets.UTF_8);
				TransportConfig loaded = GSON.fromJson(json, TransportConfig.class);
				if (loaded != null) {
					INSTANCE = loaded;
				}
			} catch (IOException | RuntimeException e) {
				TransportMod.LOGGER.warn("[harbor] failed to read config, using defaults", e);
			}
		}
		INSTANCE.normalize();
		save();
	}

	public static void save() {
		try {
			Path file = path();
			Files.createDirectories(file.getParent());
			Files.writeString(file, GSON.toJson(INSTANCE), StandardCharsets.UTF_8);
		} catch (IOException e) {
			TransportMod.LOGGER.warn("[harbor] failed to write config", e);
		}
	}

	/** Keep every tunable inside a sane range. */
	public void normalize() {
		speedThreshold = clamp(speedThreshold, 0.05, 8.0);
		predictSeconds = clamp(predictSeconds, 0.5, 10.0);
		maxPredictBlocks = clamp(maxPredictBlocks, 16.0, 512.0);
		sampleStepBlocks = clamp(sampleStepBlocks, 4.0, 64.0);
		corridorWidth = (int) Math.round(clamp(corridorWidth, 0, 8));
		tickInterval = (int) Math.round(clamp(tickInterval, 1, 100));
		budgetWindowTicks = (int) Math.round(clamp(budgetWindowTicks, 1, 100));
		perPlayerBudgetPerWindow = (int) Math.round(clamp(perPlayerBudgetPerWindow, 0, 256));
		globalBudgetPerWindow = (int) Math.round(clamp(globalBudgetPerWindow, 0, 1024));
		msptPauseThreshold = clamp(msptPauseThreshold, 20.0, 500.0);
		msptResumeThreshold = Math.min(clamp(msptResumeThreshold, 10.0, 500.0), msptPauseThreshold - 1.0);
		ticketTimeoutTicks = (long) clamp(ticketTimeoutTicks, 20.0, 6000.0);
		maxTrackedBoats = (int) Math.round(clamp(maxTrackedBoats, 1, 512));
		particlesPerTick = (int) Math.round(clamp(particlesPerTick, 0, 6));
		guideSpacingBlocks = clamp(guideSpacingBlocks, 1.0, 32.0);
		guideMinSpeed = clamp(guideMinSpeed, 0.0, 4.0);
		guideSpread = clamp(guideSpread, 0.0, 6.0);
		autopilotArrivalTolerance = clamp(autopilotArrivalTolerance, 1.0, 32.0);
		areaOutlineStep = clamp(areaOutlineStep, 0.5, 8.0);
		areaOutlineSeconds = (int) clamp(areaOutlineSeconds, 1, 300);
		dockSearchRadius = (int) clamp(dockSearchRadius, 4, 64);
		autoLinkRadius = (int) clamp(autoLinkRadius, 8, 256);
		waypointMinSpacing = (int) clamp(waypointMinSpacing, 0, 128);
		if (languageOverride == null) {
			languageOverride = "";
		}
		defaultPortSizeX = clamp(defaultPortSizeX, 2.0, 256.0);
		defaultPortSizeZ = clamp(defaultPortSizeZ, 2.0, 256.0);
		navRefreshTicks = (int) Math.round(clamp(navRefreshTicks, 5, 200));
		autopilotSpeed = clamp(autopilotSpeed, 0.05, 6.0);
		airSpeed = clamp(airSpeed, 4.0, 120.0);
		autopilotMaxBoats = (int) Math.round(clamp(autopilotMaxBoats, 1, 128));
	}

	private static double clamp(double v, double min, double max) {
		return Math.max(min, Math.min(max, v));
	}
}
