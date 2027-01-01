package dev.transport.route;

import dev.transport.net.RailLinesPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * 把铁路线下发到客户端，让地图上看到的是服务端的扫描结果。
 *
 * <p>广播是<b>合并</b>的，和 {@link SketchMapService} 一样：扫描一次可能新增几十条线，
 * 若每条都发一次全量包，几十个玩家就是几千个包。这里只标脏，一个 tick 最多发一次。
 *
 * <p>触发点：扫描、改方向、改名、锁存/解锁、删除、玩家加入、{@code /Transport system refresh}。
 */
public final class RailLineMapService {
	private static boolean dirty;

	private RailLineMapService() {
	}

	/** 当前全量铁路线（只含绘制需要的字段）。 */
	public static RailLinesPayload payload(MinecraftServer server) {
		List<RailLinesPayload.Entry> entries = new ArrayList<>();
		RailLineData data = RailLineData.get(server);
		for (RailLineData.RailLine line : data.lines()) {
			List<RailLinesPayload.Point> points = new ArrayList<>(line.points().size());
			for (RailLineData.Point point : line.points()) {
				points.add(new RailLinesPayload.Point(point.x(), point.z()));
			}
			List<RailLinesPayload.Station> stations = new ArrayList<>();
			for (RailLineData.Station station : line.stationsOrEmpty()) {
				stations.add(new RailLinesPayload.Station(station.x(), station.z(), station.name()));
			}
			entries.add(new RailLinesPayload.Entry(line.id(), line.name(), line.dimension(), points,
					line.reversed(), line.locked(), line.color(), line.linkOrEmpty(), stations,
					data.alias(line.id())));
		}
		return new RailLinesPayload(entries);
	}

	/** 标记本帧有变化，下一个 tick 统一广播。 */
	public static void markDirty() {
		dirty = true;
	}

	/** 每个服务端 tick 调用一次；没有变化时什么都不做。 */
	public static void tick(MinecraftServer server) {
		if (!dirty) {
			return;
		}
		dirty = false;
		broadcast(server);
	}

	/**
	 * 全量广播，但**按字节预算分片**。
	 *
	 * <p>以前所有线路塞进一个包，受 1 MiB 上限约束（约 10 万点），线路一多就发不出去。
	 * 现在第一片带 {@code replace=true}（客户端清空后写入），后续片 {@code replace=false}（追加），
	 * 总量只受内存限制——单条线路可以一路延长。
	 */
	public static void broadcast(MinecraftServer server) {
		List<RailLinesPayload.Entry> all = payload(server).lines();
		List<RailLinesPayload.Entry> changed = new ArrayList<>();
		java.util.Set<String> currentIds = new java.util.HashSet<>();
		boolean full = LAST_SENT.isEmpty();
		for (RailLinesPayload.Entry entry : all) {
			currentIds.add(entry.id());
			long fingerprint = fingerprint(entry);
			Long previous = LAST_SENT.get(entry.id());
			if (full || previous == null || previous != fingerprint) {
				changed.add(entry);
				LAST_SENT.put(entry.id(), fingerprint);
			}
		}
		// 删掉的线路：发墓碑，让客户端清理本地缓存。
		java.util.List<String> removedIds = new ArrayList<>();
		for (String id : LAST_SENT.keySet()) {
			if (!currentIds.contains(id)) {
				removedIds.add(id);
			}
		}
		for (String id : removedIds) {
			LAST_SENT.remove(id);
			changed.add(new RailLinesPayload.Entry(id, "", "", List.of(), false, false, 0, "",
					List.of(), "", true));
		}
		if (changed.isEmpty()) {
			return;
		}
		// full=true 时客户端先清空；增量时客户端按 id 合并。
		for (RailLinesPayload payload : payloads(changed, full)) {
			verify(payload, server);
			for (ServerPlayer player : server.getPlayerList().getPlayers()) {
				dev.transport.net.TransportNetwork.sendTo(player, payload);
			}
		}
	}

	public static void invalidateCache() {
		LAST_SENT.clear();
	}

	/** 上次下发的每条线路内容指纹：只有指纹变了才重发这一条（增量同步）。 */
	private static final java.util.Map<String, Long> LAST_SENT = new java.util.HashMap<>();

	/** 一条线路的内容指纹（点、站点、名字、颜色、方向、绑定、别名都算进去）。 */
	private static long fingerprint(RailLinesPayload.Entry entry) {
		long hash = entry.id().hashCode();
		hash = hash * 31L + (entry.name() == null ? 0 : entry.name().hashCode());
		hash = hash * 31L + entry.color();
		hash = hash * 31L + entry.linkOrEmpty().hashCode();
		hash = hash * 31L + entry.aliasOrEmpty().hashCode();
		hash = hash * 31L + (entry.reversed() ? 1 : 0) + (entry.locked() ? 2 : 0);
		hash = hash * 31L + entry.points().size();
		for (RailLinesPayload.Point point : entry.points()) {
			hash = hash * 1000003L + point.x();
			hash = hash * 1000003L + point.z();
		}
		for (RailLinesPayload.Station station : entry.stations()) {
			hash = hash * 31L + station.x() * 7L + station.z() * 13L + station.name().hashCode();
		}
		return hash;
	}

	/** 每包目标字节数；留足余量给头部/压缩，远低于 1 MiB 上限。 */
	private static final int PAYLOAD_BUDGET = 700_000;

	private static List<RailLinesPayload> payloads(List<RailLinesPayload.Entry> all,
			boolean replaceFirst) {
		java.util.List<RailLinesPayload> batches = new java.util.ArrayList<>();
		List<RailLinesPayload.Entry> current = new ArrayList<>();
		long bytes = 0;
		boolean first = replaceFirst;
		for (RailLinesPayload.Entry entry : all) {
			long size = 64L + entry.points().size() * 8L + entry.stations().size() * 24L;
			if (!current.isEmpty() && bytes + size > PAYLOAD_BUDGET) {
				batches.add(new RailLinesPayload(current, first));
				first = false;
				current = new ArrayList<>();
				bytes = 0;
			}
			current.add(entry);
			bytes += size;
		}
		if (!current.isEmpty() || batches.isEmpty()) {
			batches.add(new RailLinesPayload(current, first));
		}
		return batches;
	}

	/**
	 * 下发前自检：把包编码一次再解码回来，比对条数与点数。
	 *
	 * <p>写入顺序与读取顺序只要错一位，客户端就会丢包甚至断开，而这种错误在没有客户端连着的时候
	 * 完全看不出来（{@code ServerPlayNetworking.send} 在没人收到时不编码）。所以每次真正下发前
	 * 先走一遍编解码，日志里同时给出字节数，方便判断线太多时是否需要分片。
	 *
	 * <p>失败只记一条警告，不影响下发：自检是诊断，不是门卫。
	 */
	private static void verify(RailLinesPayload payload, MinecraftServer server) {
		try {
			net.minecraft.network.RegistryFriendlyByteBuf buf = new net.minecraft.network.RegistryFriendlyByteBuf(
					io.netty.buffer.Unpooled.buffer(), server.registryAccess());
			RailLinesPayload.STREAM_CODEC.encode(buf, payload);
			int bytes = buf.readableBytes();
			RailLinesPayload decoded = RailLinesPayload.STREAM_CODEC.decode(buf);
			int points = 0;
			for (RailLinesPayload.Entry entry : payload.lines()) {
				points += entry.points().size();
			}
			int decodedPoints = 0;
			for (RailLinesPayload.Entry entry : decoded.lines()) {
				decodedPoints += entry.points().size();
			}
			if (decoded.lines().size() != payload.lines().size() || decodedPoints != points
					|| buf.readableBytes() != 0) {
				dev.transport.TransportMod.LOGGER.warn(
						"[transport] rail line payload mismatch: sent {} lines/{} points, decoded {}/{}",
						payload.lines().size(), points, decoded.lines().size(), decodedPoints);
				return;
			}
			dev.transport.TransportMod.LOGGER.info(
					"[transport] rail lines broadcast: {} lines, {} points, {} bytes",
					payload.lines().size(), points, bytes);
		} catch (RuntimeException e) {
			dev.transport.TransportMod.LOGGER.warn("[transport] rail line payload self-check failed: {}",
					e.toString());
		}
	}
}
