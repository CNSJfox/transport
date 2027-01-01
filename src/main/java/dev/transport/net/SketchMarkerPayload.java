package dev.transport.net;

import dev.transport.TransportMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * 在一条手绘线路上加/删一个"小方块标记"（C2S）。
 *
 * <p>标记不是折线顶点：折线点决定线的形状，标记只是"这里要标一下"的注释（车站、闸口、折返点……）。
 * 客户端负责把点击位置吸附到线上（就近投影），服务端只负责存与权限判定——和画线顶点同一个分工。
 *
 * <p>{@code remove} 为 true 时删除离该点最近的标记。
 */
public record SketchMarkerPayload(String line, int x, int z, boolean remove)
		implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<SketchMarkerPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("sketch_marker"));

	public static final StreamCodec<RegistryFriendlyByteBuf, SketchMarkerPayload> STREAM_CODEC =
			StreamCodec.of(
					(buf, payload) -> {
						buf.writeUtf(payload.line());
						buf.writeInt(payload.x());
						buf.writeInt(payload.z());
						buf.writeBoolean(payload.remove());
					},
					buf -> new SketchMarkerPayload(buf.readUtf(), buf.readInt(), buf.readInt(),
							buf.readBoolean()));

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
