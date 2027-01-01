package dev.transport.net;

import dev.transport.TransportMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * 客户端渲染好的一张地图画格子（128×128 调色板色号），上传给服务端生成锁定地图。
 *
 * <p>站名等文字由客户端使用本机可用的中文字体栅格化后再上传，所以专用服务器即使没有安装
 * 中文字体（AWT 不可用）也能生成带中文站名的墙画。每个 payload 只带一张 16KB 的格子，多格
 * 墙画会连续发送多张，由服务端 {@code WallMapService} 拼齐后一起发放。
 */
public record WallMapTilePayload(int job, int columns, int rows, int column, int row, byte[] colors)
		implements CustomPacketPayload {
	/** 一张原版地图的像素数：128×128。 */
	public static final int TILE_BYTES = 128 * 128;

	public static final CustomPacketPayload.Type<WallMapTilePayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("wall_map_tile"));

	public static final StreamCodec<RegistryFriendlyByteBuf, WallMapTilePayload> STREAM_CODEC = StreamCodec.of(
			(buf, payload) -> {
				buf.writeVarInt(payload.job());
				buf.writeVarInt(payload.columns());
				buf.writeVarInt(payload.rows());
				buf.writeVarInt(payload.column());
				buf.writeVarInt(payload.row());
				buf.writeByteArray(payload.colors());
			},
			buf -> new WallMapTilePayload(buf.readVarInt(), buf.readVarInt(), buf.readVarInt(),
					buf.readVarInt(), buf.readVarInt(), buf.readByteArray(TILE_BYTES)));

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
