package dev.transport.client;

import dev.transport.TransportMod;
import net.minecraft.client.gui.screens.Screen;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The only place that knows how Xaero's world map turns blocks into pixels - and back.
 *
 * <p>Xaero has no public API for this, so the numbers come from the fields the map screen itself uses:
 * {@code cameraX}/{@code cameraZ} (the block coordinate under the centre of the screen) and
 * {@code scale}/{@code screenScale} (physical pixels per block, and the GUI scale).
 *
 * <p>The map draws with the camera in the middle of the screen, which makes both directions a plain
 * two-point transform:
 * <pre>
 *     screen = (block - camera) * pixelsPerBlock + screenSize / 2
 *     block  = (screen - screenSize / 2) / pixelsPerBlock + camera
 * </pre>
 *
 * <p>Both the route overlay and the pen tool go through this class. That matters: if drawing and
 * picking used different maths, a click would land beside the line you drew, which is exactly the kind
 * of bug that is impossible to reason about from a screenshot.
 */
final class MapProjection {
	/** A resolved view of the map for one frame: where the camera is and how big a block is. */
	record View(double cameraX, double cameraZ, double pixelsPerBlock) {
		double screenX(double worldX, int width) {
			return (worldX - cameraX) * pixelsPerBlock + width / 2.0;
		}

		double screenY(double worldZ, int height) {
			return (worldZ - cameraZ) * pixelsPerBlock + height / 2.0;
		}

		double worldX(double mouseX, int width) {
			return (mouseX - width / 2.0) / pixelsPerBlock + cameraX;
		}

		double worldZ(double mouseY, int height) {
			return (mouseY - height / 2.0) / pixelsPerBlock + cameraZ;
		}
	}

	private record Fields(Field cameraX, Field cameraZ, Field scale, Field screenScale) {
	}

	/** Cache per screen class; {@link Optional#empty()} means "this class does not look like a map". */
	private static final Map<Class<?>, Optional<Fields>> CACHE = new ConcurrentHashMap<>();
	private static boolean announced;

	private MapProjection() {
	}

	/**
	 * Resolves the projection for this screen, or {@code null} when the Xaero fields are not there.
	 *
	 * @param overlayScale user calibration from {@code config/transport-client.json}; applied to both
	 *                     drawing and picking so a corrected scale stays consistent
	 */
	static View view(Screen screen, double overlayScale) {
		Optional<Fields> resolved = CACHE.computeIfAbsent(screen.getClass(), MapProjection::resolve);
		if (resolved.isEmpty()) {
			return null;
		}
		Fields fields = resolved.get();
		try {
			double cameraX = fields.cameraX().getDouble(screen);
			double cameraZ = fields.cameraZ().getDouble(screen);
			double raw = fields.scale().getDouble(screen);
			double gui = fields.screenScale() == null ? 1.0 : fields.screenScale().getDouble(screen);
			if (gui <= 0.0) {
				gui = 1.0;
			}
			double pixelsPerBlock = (raw / gui) * overlayScale;
			if (!(pixelsPerBlock > 0.0) || !Double.isFinite(pixelsPerBlock)) {
				return null;
			}
			if (!announced) {
				announced = true;
				TransportMod.LOGGER.info("[transport] map projection ready ({} px/block at this zoom)",
						String.format("%.2f", pixelsPerBlock));
			}
			return new View(cameraX, cameraZ, pixelsPerBlock);
		} catch (ReflectiveOperationException | RuntimeException e) {
			TransportMod.LOGGER.warn("[transport] map projection unavailable: {}", e.toString());
			CACHE.put(screen.getClass(), Optional.empty());
			return null;
		}
	}

	/**
	 * Moves the map camera by a pixel delta.
	 *
	 * <p>Used by the pen: a left <em>drag</em> pans the map instead of placing a vertex, so drawing does
	 * not lock the map in place. Writes the same fields Xaero itself moves while dragging, which is why
	 * the rest of the map (waypoints, tile loading) follows along correctly.
	 *
	 * @return false when the map cannot be panned (no fields / bad scale)
	 */
	static boolean pan(Screen screen, double dxPixels, double dyPixels) {
		Optional<Fields> resolved = CACHE.computeIfAbsent(screen.getClass(), MapProjection::resolve);
		if (resolved.isEmpty()) {
			return false;
		}
		Fields fields = resolved.get();
		try {
			double raw = fields.scale().getDouble(screen);
			double gui = fields.screenScale() == null ? 1.0 : fields.screenScale().getDouble(screen);
			if (gui <= 0.0) {
				gui = 1.0;
			}
			double pixelsPerBlock = raw / gui;
			if (!(pixelsPerBlock > 0.0) || !Double.isFinite(pixelsPerBlock)) {
				return false;
			}
			fields.cameraX().setDouble(screen,
					fields.cameraX().getDouble(screen) - dxPixels / pixelsPerBlock);
			fields.cameraZ().setDouble(screen,
					fields.cameraZ().getDouble(screen) - dyPixels / pixelsPerBlock);
			return true;
		} catch (ReflectiveOperationException | RuntimeException e) {
			TransportMod.LOGGER.warn("[transport] map pan unavailable: {}", e.toString());
			return false;
		}
	}

	/** Cached optional access to Xaero's static {@code attachedCamera} (follow-the-player) flag. */
	private static final Map<Class<?>, Optional<Field>> ATTACHED = new ConcurrentHashMap<>();

	/**
	 * Sets Xaero's "camera follows the player" mode.
	 *
	 * @return the previous value, or {@code null} when this Xaero version has no such flag
	 */
	static Boolean setAttachedCamera(Screen screen, boolean attached) {
		Optional<Field> field = ATTACHED.computeIfAbsent(screen.getClass(), MapProjection::attachedField);
		if (field.isEmpty()) {
			return null;
		}
		try {
			boolean previous = field.get().getBoolean(null);
			field.get().setBoolean(null, attached);
			return previous;
		} catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
	}

	private static Optional<Field> attachedField(Class<?> type) {
		Class<?> cursor = type;
		while (cursor != null) {
			try {
				Field f = cursor.getDeclaredField("attachedCamera");
				f.setAccessible(true);
				return Optional.of(f);
			} catch (NoSuchFieldException e) {
				cursor = cursor.getSuperclass();
			}
		}
		return Optional.empty();
	}

	private static Optional<Fields> resolve(Class<?> type) {
		Field cameraX = field(type, "cameraX");
		Field cameraZ = field(type, "cameraZ");
		Field scale = field(type, "scale");
		if (cameraX == null || cameraZ == null || scale == null) {
			TransportMod.LOGGER.warn("[transport] map projection unavailable: camera fields not found");
			return Optional.empty();
		}
		return Optional.of(new Fields(cameraX, cameraZ, scale, field(type, "screenScale")));
	}

	private static Field field(Class<?> type, String name) {
		Class<?> cursor = type;
		while (cursor != null) {
			try {
				Field f = cursor.getDeclaredField(name);
				f.setAccessible(true);
				return f;
			} catch (NoSuchFieldException e) {
				cursor = cursor.getSuperclass();
			}
		}
		return null;
	}
}
