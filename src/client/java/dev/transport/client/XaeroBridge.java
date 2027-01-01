package dev.transport.client;

import dev.transport.TransportMod;
import dev.transport.net.PortsPayload;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.Identifier;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Xaero's World Map / Minimap bridge: every harbour becomes a third-party waypoint, so ports show up
 * on the minimap and the full-screen world map.
 *
 * <p><b>Why reflection instead of a dependency.</b> Xaero does not publish a maven artifact for its
 * API, and pinning a mod jar at compile time would make our build depend on a file we may not
 * redistribute. The class names below are taken from xaerominimap-fabric-26.1.2-26.6.2; the call
 * chain is the same one Xaero's own Waystones compat uses:
 *
 * <pre>
 * BuiltInHudModules.MINIMAP.getCurrentSession()        // HudModule → ModuleSession
 *   .getWorldManager()                                 // MinimapWorldManager
 *   .getAutoRootContainer()                            // MinimapWorldRootContainer
 *   .getThirdPartyWaypointManager()                    // ThirdPartyWaypointManager
 *   .get(originId) → ThirdPartyWaypoints
 *   .add(String id, Waypoint) / .clear()
 * </pre>
 *
 * <p>Every failure is caught and logged once; a version bump on Xaero's side degrades to "no map
 * markers", never to a crash.
 */
public final class XaeroBridge {
	private static final Identifier ORIGIN = TransportMod.id("ports");
	private static final Identifier ROUTE_ORIGIN = TransportMod.id("routes");
	/** Airports live in their own container: they are a different category, not another harbour. */
	private static final Identifier AIRPORT_ORIGIN = TransportMod.id("airports");
	/** Hand-drawn lines, so sketches show on the minimap as well as the world map. */
	private static final Identifier SKETCH_ORIGIN = TransportMod.id("sketches");
	/** Waypoint nodes, drawn on the minimap as distinct markers. */
	private static final Identifier WAYPOINT_ORIGIN = TransportMod.id("waypoints");

	private static boolean resolved;
	private static boolean usable;
	private static boolean warned;
	/** Last "not ready yet" step reported, so the log tells us exactly which reflection call is null. */
	private static String lastNotReady;
	private static Object waypoints;         // ThirdPartyWaypoints for our origin id
	private static Class<?> waypointClass;   // xaero.common.minimap.waypoints.Waypoint
	private static Constructor<?> waypointCtor;
	private static Method clearMethod;
	private static Method addMethod;
	private static Method removeMethod;
	/** Separate third-party container so route dots and harbour markers never clear each other. */
	private static Object routeWaypoints;
	private static Object airportWaypoints;
	private static Object sketchWaypoints;
	private static Object waypointWaypoints;
	private static Object airportColor;
	private static Object routeColor;
	private static Object routeColorAlt;
	private static Object sketchColorA;
	private static Object sketchColorB;
	/** Port waypoint colour (the pre-existing marker colour), kept separate from the node colour. */
	private static Object waypointColor;
	/** Waypoint-node colour for the network markers. */
	private static Object nodeColor;
	/** Air-node colour, so the airport network reads differently on the minimap. */
	private static Object nodeAirColor;

	private XaeroBridge() {
	}

	public static boolean isUsable() {
		return usable;
	}

	/** Rebuild markers for the given ports. {@code currentDimension} filters to the map in use. */
	/** Empties both third-party containers (map toggle turned off). */
	public static void clearAll() {
		clearRoutes();
		clearSketches();
		clearWaypoints();
		if (usable && waypoints != null) {
			try {
				clearMethod.invoke(waypoints);
			} catch (ReflectiveOperationException | RuntimeException e) {
				warnOnce(e);
			}
		}
	}

	public static void clearRoutes() {
		if (usable && routeWaypoints != null) {
			try {
				clearMethod.invoke(routeWaypoints);
			} catch (ReflectiveOperationException | RuntimeException e) {
				warnOnce(e);
			}
		}
	}

	public static void clearSketches() {
		if (usable && sketchWaypoints != null) {
			try {
				clearMethod.invoke(sketchWaypoints);
			} catch (ReflectiveOperationException | RuntimeException e) {
				warnOnce(e);
			}
		}
	}

	public static void clearWaypoints() {
		if (usable && waypointWaypoints != null) {
			try {
				clearMethod.invoke(waypointWaypoints);
			} catch (ReflectiveOperationException | RuntimeException e) {
				warnOnce(e);
			}
		}
	}

	/** Plots waypoint nodes on the minimap with their own symbol and colour. */
	public static void refreshWaypoints(List<dev.transport.net.WaypointsPayload.Entry> waypoints) {
		if (!FabricLoader.getInstance().isModLoaded("xaerominimap") || waypointWaypoints == null) {
			return;
		}
		if (!resolve()) {
			return;
		}
		int y = 64;
		var player = net.minecraft.client.Minecraft.getInstance().player;
		if (player != null) {
			y = (int) Math.floor(player.getY());
		}
		try {
			clearMethod.invoke(waypointWaypoints);
			int plotted = 0;
			var layer = ClientConfig.get().waypointLayer;
			for (var waypoint : waypoints) {
				if (layer == ClientConfig.WaypointLayer.OFF) {
					break;
				}
				if (!layer.shows(waypoint.kind())) {
					continue;
				}
				if (!waypoint.connected()) {
					// Only nodes that actually join the network: an isolated marker is noise on the minimap.
					continue;
				}
				if (plotted >= 500) {
					break;
				}
				boolean air = waypoint.kind() == dev.transport.route.WaypointData.Kind.AIR;
				Object marker = waypointCtor.newInstance(waypoint.x(), y, waypoint.z(),
						waypoint.name(), air ? "A" : "W", air ? nodeAirColor : nodeColor);
				addMethod.invoke(waypointWaypoints, waypoint.id(), marker);
				plotted++;
			}
			TransportMod.LOGGER.info("[transport] Xaero waypoint markers refreshed ({})", plotted);
		} catch (ReflectiveOperationException | RuntimeException e) {
			warnOnce(e);
		}
	}

	public static void refresh(List<PortsPayload.Entry> entries, String currentDimension) {
		if (!FabricLoader.getInstance().isModLoaded("xaerominimap")) {
			return;
		}
		if (!resolve()) {
			return;
		}
		try {
			clearMethod.invoke(waypoints);
			if (airportWaypoints != null) {
				clearMethod.invoke(airportWaypoints);
			}
			for (PortsPayload.Entry entry : entries) {
				// Xaero's third-party container is per-dimension; only mark ports you could sail to.
				if (currentDimension != null && !entry.dimension().equals(currentDimension)) {
					continue;
				}
				boolean airport = entry.airport();
				Object waypoint = waypointCtor.newInstance(entry.x(), entry.y(), entry.z(),
						entry.name(), airport ? "✈" : "⚓", airport ? airportColor : waypointColor);
				if (airport && airportWaypoints != null) {
					addMethod.invoke(airportWaypoints, entry.id(), waypoint);
				} else {
					addMethod.invoke(waypoints, entry.id(), waypoint);
				}
			}
			TransportMod.LOGGER.info("[harbor] Xaero markers refreshed ({} ports)", entries.size());
		} catch (ReflectiveOperationException | RuntimeException e) {
			warnOnce(e);
		}
	}

	/**
	 * Plots every recorded route as a dotted line.
	 *
	 * <p>A map mod's third-party waypoint API has no line primitive, so a route becomes a run of dots.
	 * They live in their own container ({@code transport:routes}) so refreshing harbours cannot wipe
	 * them, and the colour alternates per route to make neighbouring channels readable.
	 */
	public static void refreshRoutes(List<dev.transport.net.RoutesPayload.Entry> routes, String dimension) {
		if (!FabricLoader.getInstance().isModLoaded("xaerominimap")) {
			return;
		}
		if (!resolve()) {
			return;
		}
		if (routeWaypoints == null) {
			return;
		}
		try {
			clearMethod.invoke(routeWaypoints);
			int plotted = 0;
			for (dev.transport.net.RoutesPayload.Entry route : routes) {
				if (dimension != null && !route.dimension().equals(dimension)) {
					continue;
				}
				int index = 0;
				for (net.minecraft.core.BlockPos point : route.points()) {
					Object color = (index++ % 2 == 0) ? routeColor : routeColorAlt;
					Object waypoint = waypointCtor.newInstance(point.getX(), point.getY(), point.getZ(),
							"", "·", color);
					addMethod.invoke(routeWaypoints, route.id() + "_" + index, waypoint);
					plotted++;
				}
			}
			TransportMod.LOGGER.info("[transport] Xaero route line refreshed ({} dots)", plotted);
		} catch (ReflectiveOperationException | RuntimeException e) {
			warnOnce(e);
		}
	}

	/** Public retry hook: the client calls this from its tick so the bridge can succeed even before a
	 *  payload arrives (and so the log shows progress). */
	public static boolean probe() {
		return resolve();
	}

	private static boolean resolve() {
		if (resolved) {
			return usable;
		}
		resolved = true;
		try {
			Class<?> modules = Class.forName("xaero.hud.minimap.BuiltInHudModules");
			Object minimapModule = modules.getField("MINIMAP").get(null);
			Object session = minimapModule.getClass().getMethod("getCurrentSession").invoke(minimapModule);
			if (session == null) {
				// No world yet: try again on the next tick instead of giving up for the session.
				reportNotReady("BuiltInHudModules.MINIMAP#getCurrentSession");
				resolved = false;
				return false;
			}
			Object worldManager = session.getClass().getMethod("getWorldManager").invoke(session);
			if (worldManager == null) {
				// World still loading: retry on a later refresh instead of latching "unavailable".
				reportNotReady("MinimapSession#getWorldManager");
				resolved = false;
				return false;
			}
			Object rootContainer = worldManager.getClass().getMethod("getAutoRootContainer").invoke(worldManager);
			if (rootContainer == null) {
				reportNotReady("MinimapWorldManager#getAutoRootContainer");
				resolved = false;
				return false;
			}
			// Xaero's own world map reads third-party waypoints from the CURRENT WORLD's container
			// (MinimapWorld#getContainer), not from the root container: the root one carries a null
			// manager in this build, which is what every earlier attempt was hitting.
			Object manager = null;
			try {
				Object world = worldManager.getClass().getMethod("getCurrentWorld").invoke(worldManager);
				if (world != null) {
					Object worldContainer = world.getClass().getMethod("getContainer").invoke(world);
					manager = thirdPartyManagerOf(worldContainer);
					if (manager != null) {
						TransportMod.LOGGER.info("[transport] Xaero bridge using world container {}",
								worldContainer.getClass().getSimpleName());
					}
				}
			} catch (ReflectiveOperationException ignored) {
				// fall back to the root container below
			}
			if (manager == null) {
				manager = thirdPartyManagerOf(rootContainer);
			}
			if (manager == null) {
				// The "auto" container can exist before Xaero attaches its waypoint system; the current
				// container usually has it.
				try {
					Object current = worldManager.getClass().getMethod("getCurrentRootContainer").invoke(worldManager);
					manager = thirdPartyManagerOf(current);
				} catch (ReflectiveOperationException ignored) {
					// fall through
				}
			}
			if (manager == null) {
				try {
					Object rootOfRoot = rootContainer.getClass().getMethod("getRoot").invoke(rootContainer);
					manager = thirdPartyManagerOf(rootOfRoot);
				} catch (ReflectiveOperationException ignored) {
					// fall through
				}
			}
			if (manager == null) {
				// Last resort: the getter hands back null while the value sits in a private field of the
				// container or of its ServerWaypointManager. Walk the object graph two levels deep.
				manager = deepFindManager(rootContainer, 2);
				if (manager == null) {
					manager = deepFindManager(session, 2);
				}
				if (manager != null) {
					TransportMod.LOGGER.info("[transport] Xaero bridge found the waypoint manager via field scan");
				}
			}
			// Always inventory the root containers: their class names and whether each carries a manager
			// are exactly what is missing from the logs so far.
			StringBuilder inventory = new StringBuilder();
			int rootCount = 0;
			if (manager == null) {
				// Xaero's own Waystones compat works with whichever root container its event handed it,
				// so the "auto" container here can be a stub. Try every registered root container.
				try {
					Object roots = worldManager.getClass().getMethod("getRootContainers").invoke(worldManager);
					if (roots instanceof Iterable<?> iterable) {
						for (Object root : iterable) {
							rootCount++;
							Object candidate = thirdPartyManagerOf(root);
							inventory.append(root.getClass().getSimpleName())
									.append(candidate != null ? "[manager]" : "[null]").append(' ');
							if (candidate != null && manager == null) {
								manager = candidate;
								TransportMod.LOGGER.info("[transport] Xaero bridge using root container {}",
										root.getClass().getSimpleName());
							}
						}
					}
				} catch (ReflectiveOperationException e) {
					inventory.append("getRootContainers failed: ").append(e).append(' ');
				}
			}
			if (manager == null) {
				TransportMod.LOGGER.info(
						"[transport] Xaero probe: auto={} roots={} [{}] -> still no waypoint manager",
						rootContainer.getClass().getSimpleName(), rootCount, inventory.toString().trim());
				resolved = false;
				return false;
			}
			Object container = manager.getClass().getMethod("get", Identifier.class).invoke(manager, ORIGIN);
			routeWaypoints = manager.getClass().getMethod("get", Identifier.class).invoke(manager, ROUTE_ORIGIN);
			airportWaypoints = manager.getClass().getMethod("get", Identifier.class).invoke(manager, AIRPORT_ORIGIN);
			sketchWaypoints = manager.getClass().getMethod("get", Identifier.class).invoke(manager, SKETCH_ORIGIN);
			waypointWaypoints = manager.getClass().getMethod("get", Identifier.class).invoke(manager, WAYPOINT_ORIGIN);
			if (container == null) {
				reportNotReady("ThirdPartyWaypointManager#get(" + ORIGIN + ")");
				resolved = false;
				return false;
			}

			Class<?> thirdPartyWaypoints = Class.forName("xaero.hud.minimap.waypoint.thirdparty.ThirdPartyWaypoints");
			waypointClass = Class.forName("xaero.common.minimap.waypoints.Waypoint");
			Class<?> colorClass = Class.forName("xaero.hud.minimap.waypoint.WaypointColor");
			// Colour names differ between Xaero builds (there is no ORANGE in 26.6.2), so resolve them
			// defensively instead of hard-coding one enum constant.
			waypointColor = color(colorClass, "AQUA", "BLUE", "GREEN");
			routeColor = color(colorClass, "YELLOW", "GOLD");
			airportColor = color(colorClass, "WHITE", "LIGHT_PURPLE");
			routeColorAlt = color(colorClass, "GOLD", "YELLOW", "RED");
			sketchColorA = color(colorClass, "LIGHT_PURPLE", "AQUA", "WHITE");
			sketchColorB = color(colorClass, "WHITE", "LIGHT_PURPLE", "AQUA");
			nodeColor = color(colorClass, "WHITE", "GREEN", "AQUA");
			nodeAirColor = color(colorClass, "AQUA", "LIGHT_BLUE", "WHITE");
			waypointCtor = waypointClass.getConstructor(int.class, int.class, int.class,
					String.class, String.class, colorClass);
			clearMethod = thirdPartyWaypoints.getMethod("clear");
			addMethod = thirdPartyWaypoints.getMethod("add", String.class, waypointClass);
			removeMethod = thirdPartyWaypoints.getMethod("remove", String.class);
			waypoints = container;
			usable = container != null;
			TransportMod.LOGGER.info("[harbor] Xaero's Minimap detected, harbour markers enabled");
			return true;
		} catch (ReflectiveOperationException | RuntimeException e) {
			warnOnce(e);
			return false;
		}
	}

	/** Logs a "not ready yet" step only when it changes, so retries do not spam the log. */
	/** Reads the third-party manager from a container, tolerating the method living on a superclass. */
	/** First enum constant present among {@code names}, else any constant at all. */
	private static Object color(Class<?> colorClass, String... names) {
		for (String name : names) {
			try {
				return colorClass.getField(name).get(null);
			} catch (ReflectiveOperationException ignored) {
				// try the next name
			}
		}
		Object[] constants = colorClass.getEnumConstants();
		return constants != null && constants.length > 0 ? constants[0] : null;
	}

	private static Object thirdPartyManagerOf(Object container) {
		if (container == null) {
			return null;
		}
		Class<?> type = container.getClass();
		while (type != null) {
			try {
				var method = type.getMethod("getThirdPartyWaypointManager");
				return method.invoke(container);
			} catch (NoSuchMethodException e) {
				type = type.getSuperclass();
			} catch (ReflectiveOperationException e) {
				return null;
			}
		}
		return null;
	}

	/** Depth-limited hunt for a field whose type is Xaero's third-party manager. */
	private static Object deepFindManager(Object root, int depth) {
		if (root == null || depth < 0) {
			return null;
		}
		Class<?> type = root.getClass();
		while (type != null && type != Object.class) {
			for (var field : type.getDeclaredFields()) {
				try {
					field.setAccessible(true);
					Object value = field.get(root);
					if (value == null) {
						continue;
					}
					if (value.getClass().getName().endsWith("ThirdPartyWaypointManager")) {
						return value;
					}
					if (depth > 0) {
						Object nested = deepFindManager(value, depth - 1);
						if (nested != null) {
							return nested;
						}
					}
				} catch (Throwable ignored) {
					// Field not accessible: keep looking.
				}
			}
			type = type.getSuperclass();
		}
		return null;
	}

	private static void reportNotReady(String step) {
		if (step.equals(lastNotReady)) {
			return;
		}
		lastNotReady = step;
		TransportMod.LOGGER.info("[transport] Xaero bridge not ready yet: {} returned null", step);
	}

	private static int warnCount;

	private static void warnOnce(Throwable throwable) {
		if (warnCount++ < 3) {
			TransportMod.LOGGER.warn("[harbor] Xaero marker bridge unavailable ("
					+ throwable.getClass().getSimpleName() + ": " + throwable.getMessage()
					+ "). Ports still work; map markers are skipped.");
		}
	}

	/** Remove one port's marker; used when a port is deleted. */
	public static void remove(String id) {
		if (!usable || waypoints == null) {
			return;
		}
		try {
			removeMethod.invoke(waypoints, id);
		} catch (ReflectiveOperationException | RuntimeException e) {
			warnOnce(e);
		}
	}

	/** Convenience for diagnostics: how many markers we pushed. */
	public static int markerCount() {
		if (!usable || waypoints == null) {
			return -1;
		}
		try {
			return (int) waypoints.getClass().getMethod("getCount").invoke(waypoints);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return -1;
		}
	}
}
