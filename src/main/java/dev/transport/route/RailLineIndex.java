package dev.transport.route;

import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * "方块所在区块 → 可能包含该区块的线路"索引。
 *
 * <p>{@link RailFollower} 每 tick 都要回答"这格轨道属于哪条线"，旧实现是**遍历所有线路的所有点**
 * （7272 点的线就是每 tick 7272 次距离比较）。这里按区块建索引：先按区块拿到少量候选线路，
 * 再只在候选里找最近的折线点。
 *
 * <p>失效策略：线路点数总和 / 线路数变化时重建（改名、改色、锁存、站点变化都不影响索引）。
 */
public final class RailLineIndex {
	private static long stamp = Long.MIN_VALUE;
	private static final Map<String, Map<Long, List<RailLineData.RailLine>>> BY_DIMENSION =
			new HashMap<>();

	private RailLineIndex() {
	}

	/** 该位置所在区块的候选线路（没有则返回空表）。 */
	public static List<RailLineData.RailLine> candidates(RailLineData data, String dimension,
			BlockPos pos) {
		long current = stamp(data);
		if (current != stamp) {
			rebuild(data);
			stamp = current;
		}
		Map<Long, List<RailLineData.RailLine>> chunks = BY_DIMENSION.get(dimension);
		if (chunks == null) {
			return List.of();
		}
		return chunks.getOrDefault(chunkKey(pos), List.of());
	}

	private static long stamp(RailLineData data) {
		long value = data.lines().size();
		for (RailLineData.RailLine line : data.lines()) {
			value = value * 31L + line.points().size();
		}
		return value;
	}

	private static void rebuild(RailLineData data) {
		BY_DIMENSION.clear();
		for (RailLineData.RailLine line : data.lines()) {
			Map<Long, List<RailLineData.RailLine>> chunks =
					BY_DIMENSION.computeIfAbsent(line.dimension(), key -> new HashMap<>());
			for (RailLineData.Point point : line.points()) {
				long key = chunkKey(point.x(), point.z());
				List<RailLineData.RailLine> bucket =
						chunks.computeIfAbsent(key, ignored -> new ArrayList<>(2));
				if (bucket.isEmpty() || bucket.get(bucket.size() - 1) != line) {
					bucket.add(line);
				}
			}
		}
	}

	private static long chunkKey(BlockPos pos) {
		return chunkKey(pos.getX(), pos.getZ());
	}

	private static long chunkKey(int x, int z) {
		return (((long) (x >> 4)) << 32) ^ (z >> 4);
	}
}
