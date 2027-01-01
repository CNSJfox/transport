package dev.transport.route;

import dev.transport.net.SignsPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;

/** Broadcasts map signs to clients. */
public final class SignMapService {
	private SignMapService() {
	}

	public static SignsPayload payload(MinecraftServer server) {
		List<SignsPayload.Entry> entries = new ArrayList<>();
		for (SignData.Sign sign : SignData.get(server).signList()) {
			entries.add(new SignsPayload.Entry(sign.id(), sign.dimension(),
					(int) Math.floor(sign.x()), (int) Math.floor(sign.z()), sign.text(), sign.color()));
		}
		return new SignsPayload(entries);
	}

	public static void tick(MinecraftServer server) {
		if (!SignData.consumeDirty()) {
			return;
		}
		SignsPayload payload = payload(server);
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			dev.transport.net.TransportNetwork.sendTo(player, payload);
		}
	}
}
