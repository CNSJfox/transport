package dev.transport.route;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.transport.TransportMod;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

/** Optional per-airport docking coordinate override ("park exactly here"). */
public final class DockData extends SavedData {
	public record Dock(String port, double x, double y, double z) {
		public static final Codec<Dock> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.fieldOf("port").forGetter(Dock::port),
				Codec.DOUBLE.fieldOf("x").forGetter(Dock::x),
				Codec.DOUBLE.fieldOf("y").forGetter(Dock::y),
				Codec.DOUBLE.fieldOf("z").forGetter(Dock::z)
		).apply(instance, Dock::new));
	}

	public static final Codec<DockData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Dock.CODEC.listOf().optionalFieldOf("docks", List.of()).forGetter(DockData::dockList)
	).apply(instance, DockData::new));

	public static final SavedDataType<DockData> TYPE = new SavedDataType<>(
			TransportMod.id("docks"), DockData::new, CODEC, null);

	private final LinkedHashMap<String, Dock> docks = new LinkedHashMap<>();

	public DockData() {
	}

	public DockData(List<Dock> docks) {
		for (Dock dock : docks) {
			this.docks.put(dock.port(), dock);
		}
	}

	public static DockData get(MinecraftServer server) {
		return server.getDataStorage().computeIfAbsent(TYPE);
	}

	public List<Dock> dockList() {
		return new ArrayList<>(docks.values());
	}

	public Optional<Dock> byPort(String port) {
		return Optional.ofNullable(docks.get(port));
	}

	public void put(Dock dock) {
		docks.put(dock.port(), dock);
		setDirty();
	}

	public boolean remove(String port) {
		boolean removed = docks.remove(port) != null;
		if (removed) {
			setDirty();
		}
		return removed;
	}
}
