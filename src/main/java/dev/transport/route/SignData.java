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
import java.util.Map;
import java.util.Optional;

/** Map signs: a text label at a fixed position, shown as a sign icon on the world map. */
public final class SignData extends SavedData {
	public record Sign(String id, String dimension, int x, int y, int z, String text, int color) {
		public static final Codec<Sign> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.fieldOf("id").forGetter(Sign::id),
				Codec.STRING.fieldOf("dimension").forGetter(Sign::dimension),
				Codec.DOUBLE.xmap(value -> (int) Math.round(value), value -> (double) value)
						.fieldOf("x").forGetter(Sign::x),
				Codec.DOUBLE.xmap(value -> (int) Math.round(value), value -> (double) value)
						.fieldOf("y").forGetter(Sign::y),
				Codec.DOUBLE.xmap(value -> (int) Math.round(value), value -> (double) value)
						.fieldOf("z").forGetter(Sign::z),
				Codec.STRING.optionalFieldOf("text", "").forGetter(Sign::text),
				Codec.INT.optionalFieldOf("color", 0xFFD7B27A).forGetter(Sign::color)
		).apply(instance, Sign::new));
	}

	public static final Codec<SignData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Sign.CODEC.listOf().optionalFieldOf("signs", List.of()).forGetter(SignData::signList)
	).apply(instance, SignData::new));

	public static final SavedDataType<SignData> TYPE = new SavedDataType<>(
			TransportMod.id("signs"), SignData::new, CODEC, null);

	private static boolean dirty;

	private final Map<String, Sign> signs = new LinkedHashMap<>();

	public SignData() {
	}

	public SignData(List<Sign> signs) {
		for (Sign sign : signs) {
			this.signs.put(sign.id(), sign);
		}
	}

	public static SignData get(MinecraftServer server) {
		return server.getDataStorage().computeIfAbsent(TYPE);
	}

	public List<Sign> signList() {
		return new ArrayList<>(signs.values());
	}

	public Optional<Sign> byId(String id) {
		return Optional.ofNullable(signs.get(id));
	}

	public void put(Sign sign) {
		signs.put(sign.id(), sign);
		markDirty();
		setDirty();
	}

	public boolean remove(String id) {
		boolean removed = signs.remove(id) != null;
		if (removed) {
			markDirty();
			setDirty();
		}
		return removed;
	}

	public static void markDirty() {
		dirty = true;
	}

	public static boolean consumeDirty() {
		boolean value = dirty;
		dirty = false;
		return value;
	}
}
