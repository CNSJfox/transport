package dev.transport.net;

import dev.transport.TransportMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import java.util.ArrayList;
import java.util.List;

/**
 * 铁路线（S2C）：把服务端扫描出的折线下发到客户端地图。
 *
 * <p>只下发绘制需要的字段：id、名称、维度、折线点（x/z）、方向、锁存状态。
 * y 坐标不上图（地图是俯视图），所以不进包——一条 4000 点的线路因此只有约三分之二的体积。
 *
 * <p>注册方式与 {@link SketchesPayload} 完全一致：{@link TransportNetwork#registerPayloads()}
 * 里用 {@code PayloadTypeRegistry.clientboundPlay()} 注册，客户端在
 * {@code TransportClient} 里挂 receiver。
 */
public record RailLinesPayload(List<Entry> lines, boolean replace) implements CustomPacketPayload {

	/** 单包发全量时的简写（兼容旧调用点）。 */
	public RailLinesPayload(List<Entry> lines) {
		this(lines, true);
	}
	public static final CustomPacketPayload.Type<RailLinesPayload> TYPE =
			new CustomPacketPayload.Type<>(TransportMod.id("rail_lines"));

	public static final StreamCodec<RegistryFriendlyByteBuf, RailLinesPayload> STREAM_CODEC = StreamCodec.of(
			(buf, payload) -> {
				// replace=true：客户端先清空再写入（分片的第一包）。
				// replace=false：追加（后续分片），这样一次广播可以跨多个包，单包不再受 1 MiB 限制。
				buf.writeBoolean(payload.replace());
				buf.writeVarInt(payload.lines().size());
				for (Entry entry : payload.lines()) {
					// removed=true 表示"这条线被删了"，客户端据此清掉本地数据（增量同步的墓碑）。
					buf.writeBoolean(entry.removed());
					buf.writeUtf(entry.id());
					buf.writeUtf(entry.name());
					buf.writeUtf(entry.dimension());
					buf.writeBoolean(entry.reversed());
					buf.writeBoolean(entry.locked());
					buf.writeInt(entry.color());
					buf.writeUtf(entry.link());
					buf.writeUtf(entry.alias());
					buf.writeVarInt(entry.stations().size());
					for (Station station : entry.stations()) {
						buf.writeInt(station.x());
						buf.writeInt(station.z());
						buf.writeUtf(station.name());
					}
					// 折线点用"相对上一点的增量 + zigzag varint"：直轨每点约 2~4 字节，
					// 而原先 writeInt(x)+writeInt(z) 固定 8 字节，长线路同步包能小 3 倍。
					buf.writeVarInt(entry.points().size());
					int previousX = 0;
					int previousZ = 0;
					for (Point point : entry.points()) {
						buf.writeVarInt(zigzag(point.x() - previousX));
						buf.writeVarInt(zigzag(point.z() - previousZ));
						previousX = point.x();
						previousZ = point.z();
					}
				}
			},
			buf -> {
				boolean replace = buf.readBoolean();
				int size = buf.readVarInt();
				List<Entry> entries = new ArrayList<>(size);
				for (int i = 0; i < size; i++) {
					boolean removed = buf.readBoolean();
					String id = buf.readUtf();
					String name = buf.readUtf();
					String dimension = buf.readUtf();
					boolean reversed = buf.readBoolean();
					boolean locked = buf.readBoolean();
					int color = buf.readInt();
					String link = buf.readUtf();
					String alias = buf.readUtf();
					int stationCount = buf.readVarInt();
					List<Station> stations = new ArrayList<>(stationCount);
					for (int s = 0; s < stationCount; s++) {
						stations.add(new Station(buf.readInt(), buf.readInt(), buf.readUtf()));
					}
					int count = buf.readVarInt();
					List<Point> points = new ArrayList<>(count);
					int previousX = 0;
					int previousZ = 0;
					for (int p = 0; p < count; p++) {
						previousX += unzigzag(buf.readVarInt());
						previousZ += unzigzag(buf.readVarInt());
						points.add(new Point(previousX, previousZ));
					}
					entries.add(new Entry(id, name, dimension, points, reversed, locked, color, link,
							stations, alias, removed));
				}
				return new RailLinesPayload(entries, replace);
			});

	/** 一条铁路线。{@code name} 为空表示还没改名，地图上用 id 显示。 */
	public record Entry(String id, String name, String dimension, List<Point> points, boolean reversed,
			boolean locked, int color, String link, List<Station> stations, String alias,
			boolean removed) {

		/** 兼容旧构造点（不是墓碑）。 */
		public Entry(String id, String name, String dimension, List<Point> points, boolean reversed,
				boolean locked, int color, String link, List<Station> stations, String alias) {
			this(id, name, dimension, points, reversed, locked, color, link, stations, alias, false);
		}
		public String displayName() {
			return name == null || name.isBlank() ? id : name;
		}

		/** 自定义色号（ARGB）；0 表示用默认配色。 */
		public int colorOrZero() {
			return color;
		}

		/** 绑定的另一条线路 id；空表示未绑定。 */
		public String linkOrEmpty() {
			return link == null ? "" : link;
		}

		/** 复线别名（绑定的一对线共用的名字）；空串表示没有。 */
		public String aliasOrEmpty() {
			return alias == null ? "" : alias;
		}

		/** 线路上的站点（地图上画成小方块 + 名字）。 */
		public List<Station> stations() {
			return stations == null ? List.of() : stations;
		}
	}

	/** 线路站点（地图是俯视图，只需要 x/z 和名字）。 */
	public record Station(int x, int z, String name) {
	}

	/** zigzag 编码：把有符号增量压进无符号 varint（-1 → 1，1 → 2）。 */
	static int zigzag(int value) {
		return (value << 1) ^ (value >> 31);
	}

	static int unzigzag(int value) {
		return (value >>> 1) ^ -(value & 1);
	}

	/** 折线点：地图只需要平面坐标。 */
	public record Point(int x, int z) {
	}

	@Override
	public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
