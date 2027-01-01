package dev.transport.net;

import dev.transport.TransportMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * 客户端/服务端版本握手包（双向共用同一个 payload 类型）。
 *
 * <p>服务端在玩家进入游戏时发一份，客户端加入时也主动发一份；双方都检查
 * {@link #protocol()} 与 {@link #version()} 是否和本地一致，不一致就断开并说明原因。
 * 协议号只比较数字版本，版本号用于向玩家展示具体是哪个构建。
 */
public record VersionPayload(int protocol, String version) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<VersionPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("version"));

	public static final StreamCodec<RegistryFriendlyByteBuf, VersionPayload> STREAM_CODEC = StreamCodec.of(
			(buf, payload) -> {
				buf.writeVarInt(payload.protocol());
				buf.writeUtf(payload.version());
			},
			buf -> new VersionPayload(buf.readVarInt(), buf.readUtf()));

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
