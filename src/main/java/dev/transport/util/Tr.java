package dev.transport.util;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/**
 * Tiny wrapper around translatable components.
 *
 * <p>Every user-facing string in this mod goes through here so nothing is hard-coded: the key is
 * {@code transport.<group>.<name>}, and the lang files under {@code assets/transport/lang} provide
 * en_us (source), zh_cn, fr_fr, ru_ru, es_es and pt_br.
 *
 * <p>Args are passed straight to vanilla's translation engine: {@code %s} is replaced in order, and
 * a {@link Component} argument is itself translated recursively (that is how "bearing 317°" inside a
 * sentence works in every language).
 */
public final class Tr {
	public static final String NS = "transport.";

	private Tr() {
	}

	public static MutableComponent of(String key, Object... args) {
		return Component.translatable(NS + key, args);
	}

	/** Pre-formatted number, so translations never depend on the player's locale formatting. */
	public static String num(double value, int decimals) {
		return String.format(java.util.Locale.ROOT, "%." + decimals + "f", value);
	}
}
