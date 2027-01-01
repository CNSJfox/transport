package dev.transport.permission;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.transport.TransportMod;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The route-editor roster: players allowed to record, extend and rename routes and segments without
 * being server operators.
 *
 * <p>Why not vanilla permissions: in 26.1 the built-in permission set only knows the oplike
 * {@code COMMANDS_*} atoms. Granting "may edit routes" through them means granting every GM command
 * (ports, airports, minecart, config reload). A separate roster keeps the two jobs apart, works on
 * servers that never op their builders, and survives restarts.
 *
 * <p>Operators are implicitly editors: {@link #canEdit} also accepts the vanilla gamemaster permission,
 * so a server with a single admin needs no roster at all.
 */
public final class RouteEditors extends SavedData {
	/** One entry; the name is only for {@code /Transport editor list} readability. */
	public record Editor(UUID id, String name) {
		public static final Codec<Editor> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.xmap(UUID::fromString, UUID::toString).fieldOf("uuid").forGetter(Editor::id),
				Codec.STRING.optionalFieldOf("name", "").forGetter(Editor::name)
		).apply(instance, Editor::new));
	}

	public static final Codec<RouteEditors> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Editor.CODEC.listOf().optionalFieldOf("editors", List.of())
					.forGetter(RouteEditors::entries)
	).apply(instance, RouteEditors::new));

	public static final SavedDataType<RouteEditors> TYPE = new SavedDataType<>(
			TransportMod.id("editors"),
			RouteEditors::new,
			CODEC,
			null
	);

	private final Map<UUID, String> editors = new LinkedHashMap<>();

	public RouteEditors() {
	}

	public RouteEditors(List<Editor> entries) {
		for (Editor editor : entries) {
			editors.put(editor.id(), editor.name());
		}
	}

	public static RouteEditors get(MinecraftServer server) {
		return server.getDataStorage().computeIfAbsent(TYPE);
	}

	public List<Editor> entries() {
		return editors.entrySet().stream().map(e -> new Editor(e.getKey(), e.getValue())).toList();
	}

	public boolean isEditor(UUID player) {
		return editors.containsKey(player);
	}

	/**
	 * The single check used by every route/segment command: operators pass, rostered players pass,
	 * everyone else is refused. Console always passes (it has no player entity).
	 */
	public static boolean canEdit(MinecraftServer server, ServerPlayer player) {
		if (player == null) {
			return true;
		}
		if (player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
			return true;
		}
		return get(server).isEditor(player.getUUID());
	}

	public void add(UUID player, String name) {
		editors.put(player, name == null ? "" : name);
		setDirty();
	}

	public boolean remove(UUID player) {
		boolean removed = editors.remove(player) != null;
		if (removed) {
			setDirty();
		}
		return removed;
	}

	public List<String> names() {
		List<String> names = new ArrayList<>();
		for (Map.Entry<UUID, String> entry : editors.entrySet()) {
			names.add(entry.getValue().isEmpty() ? entry.getKey().toString() : entry.getValue());
		}
		return names;
	}
}
