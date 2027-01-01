package dev.transport.ship;

import dev.transport.TransportConfig;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import dev.transport.util.Localizer;
import dev.transport.util.Tr;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Tells a player which harbour they are standing in.
 *
 * <p>Walking into a port used to say nothing at all: arrival/departure messages only existed for the
 * navigation flow, so a player on foot had to run {@code /Transport info} to know where they were. This
 * tracks the last harbour each player was inside and announces a transition.
 *
 * <p>Notices are suppressed while a route is active, because docking already prints its own arrival
 * message - otherwise every arrival produced two lines.
 */
public final class PortNotifier {
	private static final Map<UUID, String> LAST_PORT = new HashMap<>();
	/** Only used so tests can assert what was announced. */
	private static final Map<UUID, String> LAST_NOTICE = new HashMap<>();

	private PortNotifier() {
	}

	public static void clear() {
		LAST_PORT.clear();
		LAST_NOTICE.clear();
	}

	public static String lastNotice(UUID player) {
		return LAST_NOTICE.get(player);
	}

	/**
	 * How often the harbour lookup runs. Walking into a harbour does not need tick precision, and the
	 * lookup is O(ports) per player; five ticks is still under a quarter second.
	 */
	private static final int INTERVAL_TICKS = 5;
	private static int intervalCounter;

	public static void tick(MinecraftServer server) {
		if (!TransportConfig.get().portEnterNotice) {
			return;
		}
		if (++intervalCounter % INTERVAL_TICKS != 0) {
			return;
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (!(player.level() instanceof ServerLevel level)) {
				continue;
			}
			Optional<Port> here = PortManager.portAt(level, player.position());
			String previous = LAST_PORT.get(player.getUUID());
			String current = here.map(Port::id).orElse(null);
			if (java.util.Objects.equals(previous, current)) {
				continue;
			}
			if (current == null) {
				LAST_PORT.remove(player.getUUID());
			} else {
				LAST_PORT.put(player.getUUID(), current);
			}
			if (PortManager.navTargetId(player).isPresent()) {
				// Docking prints its own arrival line.
				continue;
			}
			if (current == null) {
				Port left = previous == null ? null : PortManager.byId(server, previous).orElse(null);
				if (left != null) {
					announce(player, Tr.of("msg.left_port", left.name()));
				}
			} else {
				here.ifPresent(port -> announce(player, Tr.of("msg.entered_port", port.name(), port.id())));
			}
		}
	}

	private static void announce(ServerPlayer player, net.minecraft.network.chat.Component message) {
		LAST_NOTICE.put(player.getUUID(), message.getString());
		Localizer.send(player, message.copy().withStyle(net.minecraft.ChatFormatting.GOLD));
	}
}
