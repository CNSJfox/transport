package dev.transport.client;

import dev.transport.TransportMod;
import dev.transport.net.SketchEditPayload;
import dev.transport.net.SketchMarkerPayload;
import dev.transport.net.SketchPointPayload;
import dev.transport.net.SketchUndoPayload;
import dev.transport.net.VersionPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * 客户端侧版本握手保护。
 *
 * <p>加入服务器时：
 * <ul>
 *   <li>如果服务端声明了 {@code version} 通道 → 立刻发送自己的协议/版本，并等待服务端回包校验；</li>
 *   <li>服务端没有 {@code version} 通道却声明了旧的 Transport 通道 → 判定为旧版服务端，主动断开并提示；</li>
 *   <li>没有任何 Transport 通道（原版/未装）→ 提示一次服务端功能不可用，不强迫退出。</li>
 * </ul>
 */
public final class ClientVersionGuard {
	private ClientVersionGuard() {
	}

	public static void register() {
		ClientPlayNetworking.registerGlobalReceiver(VersionPayload.TYPE, (payload, context) ->
				context.client().execute(() -> {
					Minecraft client = context.client();
					if (payload.protocol() != TransportMod.PROTOCOL_VERSION
							|| !payload.version().equals(TransportMod.modVersion())) {
						disconnect(client, Component.translatableWithFallback(
								"transport.net.version_mismatch",
								"Transport client/server version mismatch: client %s (protocol %s), server %s (protocol %s). "
										+ "Install the same version on both sides.",
								TransportMod.modVersion(), TransportMod.PROTOCOL_VERSION,
								payload.version(), payload.protocol()));
					}
				}));
		ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> onJoin(client));
	}

	private static void onJoin(Minecraft client) {
		if (ClientPlayNetworking.canSend(VersionPayload.TYPE)) {
			// 新版服务端：主动告诉服务端自己的版本，服务端会校验并在不匹配时断开。
			ClientPlayNetworking.send(
					new VersionPayload(TransportMod.PROTOCOL_VERSION, TransportMod.modVersion()));
			return;
		}
		if (ClientPlayNetworking.canSend(SketchPointPayload.TYPE)
				|| ClientPlayNetworking.canSend(SketchUndoPayload.TYPE)
				|| ClientPlayNetworking.canSend(SketchEditPayload.TYPE)
				|| ClientPlayNetworking.canSend(SketchMarkerPayload.TYPE)) {
			// 旧版 Transport 服务端：没有 version 通道但有旧的画线通道。
			disconnect(client, Component.translatableWithFallback(
					"transport.net.server_outdated",
					"The server's Transport mod is older than your client (client %s, protocol %s). "
							+ "Update the server mod, or use a client mod matching the server version.",
					TransportMod.modVersion(), TransportMod.PROTOCOL_VERSION));
			return;
		}
		// 原版服务器或未装 Transport 的服务端：仅提示，不阻止进入。
		if (client.player != null) {
			client.player.sendSystemMessage(Component.translatableWithFallback(
					"transport.net.server_absent",
					"This server does not run the Transport mod (or runs an older version); "
							+ "Transport's server features are unavailable."));
		}
	}

	private static void disconnect(Minecraft client, Component reason) {
		if (client.getConnection() != null) {
			client.getConnection().getConnection().disconnect(reason);
		}
	}
}
