package dev.transport.net;

import dev.transport.TransportMod;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * 服务端版本握手与「客户端是否装了同一版本 Transport」的判定。
 *
 * <p>没有握手的旧版本客户端（0.23.58 及更早）加入时，虽然地图 payload 还能收，但协议/字段
 * 可能已经变了，表现出来就是线路/地图显示错乱。这里分三种情况：
 * <ul>
 *   <li>客户端声明了 {@code version} 通道 → 发服务端 hello，并等客户端回复后记入已验证集合；</li>
 *   <li>客户端没有 {@code version} 通道却声明了旧的 Transport 客户端通道 → 判定为旧客户端并断开；</li>
 *   <li>什么 Transport 通道都没有（原版客户端）→ 放行，HUD/提示由服务端按玩家语言扁平化后发送。</li>
 * </ul>
 *
 * <p>{@link #isVerified(ServerPlayer)} 只在服务端线程读写；进服时为每个玩家重新握手，断线即移除。
 */
public final class TransportHandshake {
	/** 已完成版本校验的客户端玩家。 */
	private static final Set<UUID> VERIFIED = new HashSet<>();

	private TransportHandshake() {
	}

	public static void registerServer() {
		ServerPlayNetworking.registerGlobalReceiver(VersionPayload.TYPE, (payload, context) ->
				context.server().execute(() -> handleClientHello(context.player(), payload)));
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			if (handler.player != null) {
				VERIFIED.remove(handler.player.getUUID());
			}
		});
	}

	/**
	 * 玩家加入时调用（在发送地图 payload 之前）。
	 *
	 * @return {@code false} 表示已经断开连接，调用方不要再继续发送加入数据
	 */
	public static boolean begin(ServerPlayer player) {
		if (ServerPlayNetworking.canSend(player, VersionPayload.TYPE)) {
			ServerPlayNetworking.send(player,
					new VersionPayload(TransportMod.PROTOCOL_VERSION, TransportMod.modVersion()));
			return true;
		}
		if (hasOldTransportClient(player)) {
			TransportMod.LOGGER.warn(
					"[transport] rejecting {}: client-side Transport mod is older than server {} (protocol {})",
					player.getName().getString(), TransportMod.modVersion(), TransportMod.PROTOCOL_VERSION);
			player.connection.disconnect(Component.translatableWithFallback("transport.net.client_outdated",
					"Your Transport client mod is older than the server (server %s, protocol %s). "
							+ "Update the client mod to the same version as the server.",
					TransportMod.modVersion(), TransportMod.PROTOCOL_VERSION));
			return false;
		}
		return true;
	}

	/** 旧版客户端（0.23.58 及更早）只声明了这些客户端接收通道，没有 version 通道。 */
	private static boolean hasOldTransportClient(ServerPlayer player) {
		return ServerPlayNetworking.canSend(player, GuidePayload.TYPE)
				|| ServerPlayNetworking.canSend(player, PortsPayload.TYPE)
				|| ServerPlayNetworking.canSend(player, SketchesPayload.TYPE)
				|| ServerPlayNetworking.canSend(player, RailLinesPayload.TYPE);
	}

	private static void handleClientHello(ServerPlayer player, VersionPayload hello) {
		String serverVersion = TransportMod.modVersion();
		if (hello.protocol() != TransportMod.PROTOCOL_VERSION
				|| !hello.version().equals(serverVersion)) {
			VERIFIED.remove(player.getUUID());
			TransportMod.LOGGER.warn(
					"[transport] version mismatch for {}: client {} (protocol {}), server {} (protocol {})",
					player.getName().getString(), hello.version(), hello.protocol(),
					serverVersion, TransportMod.PROTOCOL_VERSION);
			player.connection.disconnect(Component.translatableWithFallback("transport.net.version_mismatch",
					"Transport client/server version mismatch: client %s (protocol %s), server %s (protocol %s). "
							+ "Install the same version on both sides.",
					hello.version(), hello.protocol(), serverVersion, TransportMod.PROTOCOL_VERSION));
			return;
		}
		VERIFIED.add(player.getUUID());
	}

	/** 这个玩家的客户端是否已通过版本握手（同一版本、含客户端模组）。 */
	public static boolean isVerified(ServerPlayer player) {
		return VERIFIED.contains(player.getUUID());
	}

	/** 服务器停止时清空运行状态。 */
	public static void reset() {
		VERIFIED.clear();
	}
}
