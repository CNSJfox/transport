package dev.transport.util;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.transport.TransportConfig;
import dev.transport.TransportMod;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.server.level.ServerPlayer;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Server-side localisation.
 *
 * <p>Why this exists: a vanilla client has no {@code transport.*} translation keys, so sending a
 * translatable component to it renders the <b>raw key</b> ("transport.autopilot.engaged"). With a
 * server-only install that is every message, which is the real reason "the language cannot be
 * changed on a server".
 *
 * <p>Fix: the server ships the same six lang files, and every outgoing component is flattened to a
 * literal in the receiving player's own language. Vanilla servers do know the locale -
 * {@code ServerPlayer#clientInformation().language()} is reported by the client on join and on every
 * options change - so each player gets their own language, and {@code languageOverride} in the config
 * can force one for the whole server.
 */
public final class Localizer {
	private static final String[] SUPPORTED = {"en_us", "zh_cn", "fr_fr", "ru_ru", "es_es", "pt_br"};
	private static final Map<String, Map<String, String>> BY_LOCALE = new HashMap<>();
	private static boolean loaded;

	private Localizer() {
	}

	public static synchronized void load() {
		BY_LOCALE.clear();
		for (String locale : SUPPORTED) {
			BY_LOCALE.put(locale, read(locale));
		}
		loaded = true;
		TransportMod.LOGGER.info("[transport] localisation loaded ({} locales, {} keys)",
				BY_LOCALE.size(), BY_LOCALE.getOrDefault("en_us", Map.of()).size());
	}

	private static Map<String, String> read(String locale) {
		String path = "/assets/transport/lang/" + locale + ".json";
		try (var stream = Localizer.class.getResourceAsStream(path)) {
			if (stream == null) {
				return Map.of();
			}
			JsonObject json = JsonParser.parseReader(
					new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
			Map<String, String> map = new HashMap<>(json.size());
			for (Map.Entry<String, JsonElement> e : json.entrySet()) {
				map.put(e.getKey(), e.getValue().getAsString());
			}
			return map;
		} catch (Exception e) {
			TransportMod.LOGGER.warn("[transport] could not read {}: {}", path, e.toString());
			return Map.of();
		}
	}

	/** Locale used for a player: config override wins over whatever the client reported. */
	public static String localeOf(ServerPlayer player) {
		String override = TransportConfig.get().languageOverride;
		if (override != null && !override.isBlank()) {
			return normalize(override);
		}
		return player == null ? "en_us" : normalize(player.clientInformation().language());
	}

	public static String localeOf(CommandSourceStack source) {
		ServerPlayer player = source.getPlayer();
		return player != null ? localeOf(player) : defaultLocale();
	}

	/** Console/RCON output language. */
	public static String defaultLocale() {
		String override = TransportConfig.get().languageOverride;
		return override != null && !override.isBlank() ? normalize(override) : "en_us";
	}

	private static String normalize(String raw) {
		if (raw == null) {
			return "en_us";
		}
		String lower = raw.trim().toLowerCase(Locale.ROOT);
		if (BY_LOCALE.containsKey(lower)) {
			return lower;
		}
		// pt_PT -> pt_br, es_MX -> es_es style fallbacks
		int cut = lower.indexOf('_');
		String language = cut > 0 ? lower.substring(0, cut) : lower;
		for (String candidate : SUPPORTED) {
			if (candidate.startsWith(language + "_")) {
				return candidate;
			}
		}
		return "en_us";
	}

	/** Resolves one key for a locale, substituting {@code %s} in order. */
	public static String text(String locale, String key, Object... args) {
		if (!loaded) {
			load();
		}
		String pattern = BY_LOCALE.getOrDefault(locale, Map.of()).get(key);
		if (pattern == null) {
			pattern = BY_LOCALE.getOrDefault("en_us", Map.of()).getOrDefault(key, key);
		}
		if (args.length == 0) {
			return pattern;
		}
		StringBuilder out = new StringBuilder(pattern.length() + 32);
		int argIndex = 0;
		for (int i = 0; i < pattern.length(); i++) {
			char c = pattern.charAt(i);
			if (c == '%' && i + 1 < pattern.length() && pattern.charAt(i + 1) == 's' && argIndex < args.length) {
				out.append(stringify(args[argIndex++]));
				i++;
			} else {
				out.append(c);
			}
		}
		return out.toString();
	}

	private static String stringify(Object arg) {
		if (arg == null) {
			return "";
		}
		if (arg instanceof Component component) {
			return flatten("en_us", component).getString();
		}
		if (arg instanceof Double d) {
			return String.format(Locale.ROOT, "%.0f", d);
		}
		return String.valueOf(arg);
	}

	/**
	 * Rewrites a component tree into plain literals for one locale, keeping the styling.
	 *
	 * <p>Only translatable contents change: every literal, style and sibling is preserved so coloured
	 * output looks the same, it just no longer depends on the client having our lang files.
	 */
	public static MutableComponent flatten(String locale, Component component) {
		MutableComponent result;
		if (component.getContents() instanceof TranslatableContents translatable) {
			Object[] args = translatable.getArgs();
			Object[] resolved = new Object[args.length];
			for (int i = 0; i < args.length; i++) {
				Object arg = args[i];
				resolved[i] = arg instanceof Component nested
						? flatten(locale, nested).getString()
						: arg;
			}
			result = Component.literal(text(locale, translatable.getKey(), resolved));
		} else {
			result = Component.empty().append(component.plainCopy());
		}
		result.setStyle(component.getStyle());
		List<Component> siblings = component.getSiblings();
		for (Component sibling : siblings) {
			result.append(flatten(locale, sibling));
		}
		return result;
	}

	/** Sends a message that the player can read in their own language, mod or not. */
	public static void send(ServerPlayer player, Component message) {
		player.sendSystemMessage(flatten(localeOf(player), message));
	}

	/**
	 * HUD 动作栏消息。
	 *
	 * <p>已通过版本握手的 Transport 客户端直接收 translatable 组件（由客户端按自己的语言渲染，
	 * 也能随客户端语言设置即时切换）；原版客户端/未通过握手的客户端看到的是服务端已按
	 * {@code clientInformation().language()} 扁平化好的纯文本，而不是 {@code transport.*} 原始键。
	 */
	public static void actionBar(ServerPlayer player, Component message) {
		Component out = dev.transport.net.TransportHandshake.isVerified(player)
				? message : flatten(localeOf(player), message);
		player.connection.send(new ClientboundSetActionBarTextPacket(out));
	}

	/** Same, but for a command source (player, command block or console). */
	public static void reply(CommandSourceStack source, Component message, boolean broadcast) {
		Component localised = flatten(localeOf(source), message);
		// 玩家触发的指令反馈只发给本人（不要刷屏给其他玩家）；控制台照旧。
		boolean wide = broadcast && source.getPlayer() == null;
		source.sendSuccess(() -> localised, wide);
	}

	public static void replyFailure(CommandSourceStack source, Component message) {
		source.sendFailure(flatten(localeOf(source), message));
	}

	public static MutableComponent styled(String locale, String key, ChatFormatting color, Object... args) {
		return Component.literal(text(locale, key, args)).withStyle(color);
	}

	public static List<String> supported() {
		return List.of(SUPPORTED);
	}
}
