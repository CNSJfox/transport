package dev.transport.port;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.transport.TransportMod;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Global harbour registry, persisted as {@code <world>/data/transport_ports.dat} (gzipped NBT).
 *
 * <p><b>Storage scope decision</b> (the question the design doc asks to answer explicitly):
 * in 26.1 {@link MinecraftServer#getDataStorage()} returns one {@code SavedDataStorage} shared by
 * every dimension - there is no per-dimension {@code DimensionDataStorage} any more. So SavedData
 * is <i>inherently global</i>. Rather than fight it, this mod keeps a single global file and models
 * the dimension explicitly on each {@link Port}, with an in-memory index per dimension.
 *
 * <p>Why this is the right call here:
 * <ul>
 *     <li>Ports are few (tens, not thousands) - the file stays a few KB.</li>
 *     <li>Cross-dimension listing needs every port anyway, so a per-dimension split would force
 *     the same aggregation for /Transport list.</li>
 *     <li>One file = one {@code setDirty()} flag = no risk of two files diverging after a crash.</li>
 * </ul>
 * If a future server really needs per-dimension ownership, split on {@code Port#dimension} into
 * additional SavedDataTypes without touching call sites.
 */
public final class PortData extends SavedData {
	public static final Codec<PortData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Port.CODEC.listOf().optionalFieldOf("ports", List.of()).forGetter(PortData::snapshot),
			Codec.STRING.listOf().optionalFieldOf("airports", List.of()).forGetter(PortData::airportList)
	).apply(instance, PortData::new));

	public static final SavedDataType<PortData> TYPE = new SavedDataType<>(
			TransportMod.id("ports"),
			PortData::new,
			CODEC,
			// No data fixer: DataFixTypes.LEVEL is meant for vanilla level data. Handing our own schema
			// to it meant that every Minecraft/data-version bump ran a fixer over our NBT that did not
			// understand it - the decode failed, the game wrote back an empty set, and the harbours were
			// gone. Saved data that we own the schema for must not be "fixed".
			null
	);

	private static boolean loggedLoad;
	/** Set once the decode failure has been explained in the log. */
	private static boolean loggedDecodeError;

	private final Map<String, Port> byId = new LinkedHashMap<>();
	/** Harbour ids that are airports: reachable only by air, served by the ghast autopilot. */
	private final java.util.Set<String> airports = new java.util.LinkedHashSet<>();

	public PortData() {
	}

	public PortData(Collection<Port> ports, Collection<String> airports) {
		this(ports);
		this.airports.addAll(airports);
	}

	public PortData(Collection<Port> ports) {
		for (Port port : ports) {
			byId.put(port.id(), port);
		}
	}


	/**
	 * One-time migration for worlds created before the mod was renamed.
	 *
	 * <p>Saved data lives at {@code world/data/<modid>/ports.dat}. Renaming the mod from {@code harbor} to
	 * {@code transport} therefore orphaned every harbour a player had already registered - the data file
	 * is simply never read again. This copies those ports over when the new file has none.
	 *
	 * @return number of ports migrated
	 */
	public static int migrateLegacy(MinecraftServer server) {
		if (!get(server).all().isEmpty()) {
			return 0;
		}
		java.nio.file.Path legacy = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
				.resolve("data/harbor/ports.dat");
		if (!java.nio.file.Files.isRegularFile(legacy)) {
			return 0;
		}
		try (java.io.InputStream in = java.nio.file.Files.newInputStream(legacy)) {
			net.minecraft.nbt.CompoundTag tag = net.minecraft.nbt.NbtIo.readCompressed(in,
					net.minecraft.nbt.NbtAccounter.unlimitedHeap());
			com.mojang.serialization.DataResult<java.util.List<Port>> parsed =
					Codec.list(Port.CODEC).parse(net.minecraft.nbt.NbtOps.INSTANCE, tag.get("ports"));
			if (parsed.error().isPresent()) {
				TransportMod.LOGGER.warn("[transport] legacy harbour data could not be read: {}",
						parsed.error().get().message());
				return 0;
			}
			PortData data = get(server);
			for (Port port : parsed.result().orElse(java.util.List.of())) {
				data.put(port);
			}
			data.setDirty();
			TransportMod.LOGGER.info("[transport] migrated {} harbours from data/harbor/ports.dat",
					data.all().size());
			return data.all().size();
		} catch (Exception e) {
			TransportMod.LOGGER.warn("[transport] legacy harbour migration failed: {}", e.toString());
			return 0;
		}
	}

	/**
	 * Backup guard for the "ports vanished after an update" reports.
	 *
	 * <p>If a codec change ever makes the file unreadable, Minecraft hands back an empty data object and
	 * the next save writes over the real file. Copying it aside means the harbours can be recovered by
	 * hand instead of being gone for good.
	 */
	private static void backupIfUnreadable(MinecraftServer server, PortData data) {
		if (!data.all().isEmpty()) {
			return;
		}
		java.nio.file.Path file = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
				.resolve("data/transport/ports.dat");
		try {
			if (!java.nio.file.Files.isRegularFile(file) || java.nio.file.Files.size(file) < 32) {
				return;
			}
			java.nio.file.Path backup = file.resolveSibling("ports.dat.unreadable");
			java.nio.file.Files.copy(file, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			if (!loggedDecodeError) {
				loggedDecodeError = true;
				TransportMod.LOGGER.warn("[transport] ports.dat could not be read; a copy was kept at {}",
						backup.getFileName());
				explainDecodeFailure(file);
			}
		} catch (Exception ignored) {
			// Best effort only.
		}
	}

	/** Keeps {@code ports.dat.bak} as the last file that decoded successfully. */
	private static void rotateBackup(MinecraftServer server) {
		java.nio.file.Path file = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
				.resolve("data/transport/ports.dat");
		try {
			if (java.nio.file.Files.isRegularFile(file)) {
				java.nio.file.Files.copy(file, file.resolveSibling("ports.dat.bak"),
						java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (Exception ignored) {
			// Best effort only.
		}
	}

	/** Parses the raw file ourselves so the concrete codec complaint reaches the log. */
	private static void explainDecodeFailure(java.nio.file.Path file) {
		try (java.io.InputStream in = java.nio.file.Files.newInputStream(file)) {
			net.minecraft.nbt.CompoundTag tag = net.minecraft.nbt.NbtIo.readCompressed(in,
					net.minecraft.nbt.NbtAccounter.unlimitedHeap());
			net.minecraft.nbt.Tag payload = tag.get("data");
			if (payload == null) {
				payload = tag;
			}
			var parsed = CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, payload);
			parsed.error().ifPresent(error -> TransportMod.LOGGER.warn(
					"[transport] ports.dat decode error: {}", error.message()));
			TransportMod.LOGGER.warn("[transport] ports.dat top-level keys: {}", tag.keySet());
		} catch (Exception e) {
			TransportMod.LOGGER.warn("[transport] ports.dat could not be parsed at all: {}", e.toString());
		}
	}

	public static PortData get(MinecraftServer server) {
		PortData data = server.getDataStorage().computeIfAbsent(TYPE);
		if (!data.all().isEmpty()) {
			// Rotate a known-good copy every time the data loads with content, so a future decode failure
			// can always be rolled back to the last readable file.
			rotateBackup(server);
		}
		if (!loggedLoad) {
			loggedLoad = true;
			// One line per world load: tells us immediately whether ports were read back or lost.
			TransportMod.LOGGER.info("[transport] ports loaded: {}", data.all().size());
		}
		backupIfUnreadable(server, data);
		return data;
	}

	public List<Port> snapshot() {
		return new ArrayList<>(byId.values());
	}

	public Collection<Port> all() {
		return byId.values();
	}

	public Optional<Port> byId(String id) {
		return Optional.ofNullable(byId.get(id));
	}

	public boolean exists(String id) {
		return byId.containsKey(id);
	}

	public int size() {
		return byId.size();
	}

	/** Inserts or replaces. Caller must call {@link #setDirty()} - kept explicit on purpose. */
	public java.util.List<String> airportList() {
		return new java.util.ArrayList<>(airports);
	}

	public boolean isAirport(String id) {
		return airports.contains(id);
	}

	public void putAirport(Port port) {
		put(port);
		airports.add(port.id());
		setDirty();
	}

	public void removeAirport(String id) {
		airports.remove(id);
		setDirty();
	}

	public void put(Port port) {
		byId.put(port.id(), port);
	}

	public Optional<Port> remove(String id) {
		Port removed = byId.remove(id);
		return Optional.ofNullable(removed);
	}
}
