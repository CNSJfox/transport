package dev.transport.net;

import dev.transport.TransportMod;
import dev.transport.route.SketchKind;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.ArrayList;
import java.util.List;

/** Hand-drawn map lines, pushed to every client. */
public record SketchesPayload(List<Entry> sketches) implements CustomPacketPayload {
	public static final CustomPacketPayload.Type<SketchesPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("sketches"));

	public static final StreamCodec<RegistryFriendlyByteBuf, SketchesPayload> STREAM_CODEC = StreamCodec.of(
			(buf, payload) -> {
				buf.writeVarInt(payload.sketches.size());
				for (Entry entry : payload.sketches) {
					buf.writeUtf(entry.name());
					buf.writeInt(entry.color());
					buf.writeByte(entry.kind().ordinal());
				buf.writeBoolean(entry.dashed());
					buf.writeVarInt(entry.dashedFrom() + 1);
				buf.writeUtf(entry.icon());
					buf.writeUtf(entry.dimension());
					buf.writeVarInt(entry.points().size());
					for (Point point : entry.points()) {
						buf.writeInt(point.x());
						buf.writeInt(point.z());
					}
					// 手动标记（小方块）：和折线点分开传，渲染时也分开画。
					buf.writeVarInt(entry.markers().size());
					for (Point marker : entry.markers()) {
						buf.writeInt(marker.x());
						buf.writeInt(marker.z());
					}
				}
			},
			buf -> {
				int size = buf.readVarInt();
				List<Entry> entries = new ArrayList<>(size);
				for (int i = 0; i < size; i++) {
					String name = buf.readUtf();
					int color = buf.readInt();
					SketchKind kind = SketchKind.values()[Math.max(0, Math.min(SketchKind.values().length - 1,
							buf.readByte()))];
					boolean dashed = buf.readBoolean();
					int dashedFrom = buf.readVarInt() - 1;
					String icon = buf.readUtf();
					String dimension = buf.readUtf();
					int count = buf.readVarInt();
					List<Point> points = new ArrayList<>(count);
					for (int p = 0; p < count; p++) {
						points.add(new Point(buf.readInt(), buf.readInt()));
					}
					int markerCount = buf.readVarInt();
					List<Point> markers = new ArrayList<>(markerCount);
					for (int m = 0; m < markerCount; m++) {
						markers.add(new Point(buf.readInt(), buf.readInt()));
					}
					entries.add(new Entry(name, color, kind, points, dashed, icon, dimension, markers,
							dashedFrom));
				}
				return new SketchesPayload(entries);
			});

	public record Entry(String name, int color, SketchKind kind, List<Point> points, boolean dashed,
			String icon, String dimension, List<Point> markers, int dashedFrom) {
		/** 第 i 段是否画虚线（整条虚线，或从 dashedFrom 开始的新笔画）。 */
		public boolean dashedAt(int i) {
			return dashed || (dashedFrom >= 0 && i >= dashedFrom);
		}

		/** 该画线所属维度；空值当作主世界，旧数据/旧包都不会因为空指针崩掉。 */
		public String dimensionOrOverworld() {
			return dimension == null || dimension.isBlank() ? "minecraft:overworld" : dimension;
		}

		/** 手动标记表；旧数据没有这个字段时返回空表而不是 null。 */
		public List<Point> markers() {
			return markers == null ? List.of() : markers;
		}
	}

	public record Point(int x, int z) {
	}

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}