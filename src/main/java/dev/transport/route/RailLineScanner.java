package dev.transport.route;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Walks rails from a starting block and turns each connected component into a RailLine polyline. */
public final class RailLineScanner {
	private static final int MAX_BLOCKS = 131072;

	/** 扫描结果：新增线路数 + 实际看过的区块数（用来向玩家解释"为什么一条都没扫到"）。 */
	public record Result(int added, int chunksScanned, int seeds) {
	}

	private RailLineScanner() {
	}

	/**
	 * 以 {@code origin} 为中心、{@code radius} 为水平半径扫描铁轨并存入新线路。
	 *
	 * <p>扫描方式是"区块 → 区块段（16³）→ 铁轨方块"：
	 * 先用段调色板 {@code maybeHas} 判断这一段里有没有铁轨，没有就整段跳过（绝大多数段都会被跳过），
	 * 有的段再逐格确认。这样既不会漏（以前按 8 格/4 格采样，铁轨几乎不可能正好落在采样点上，
	 * 这就是"扫描不到铁轨线"的真正原因），成本也只跟"含铁轨的段"数量有关。
	 *
	 * <p>只扫描<b>已加载</b>的区块：不为了扫描去同步生成区块（那会把主线程卡住几十秒）。
	 * 所以在视距之外的那段铁轨扫不到，站在线路中间多扫一次即可。
	 */
	/**
	 * 铁路真实的邻接方向：±X、±Z（水平）与 ±Y（坡道）。
	 *
	 * <p>以前用 26 邻域，会把**斜对角但不相连**的两条平行轨当成一条（"串线/假直线"的根源），
	 * 也会让折线排序到处出现"分叉"。矿车只能在 4 个水平方向或竖直坡道上走，所以这里只用 6 邻域。
	 */
	private static final int[][] RAIL_NEIGHBOURS = {
			// 4 水平 + 2 垂直（同 x/z 上下）
			{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0},
			// 8 个"水平走一格 + 升高/降低一格"的坡道邻接（矿车沿斜面爬升就是这种连接）
			{1, 1, 0}, {-1, 1, 0}, {0, 1, 1}, {0, 1, -1},
			{1, -1, 0}, {-1, -1, 0}, {0, -1, 1}, {0, -1, -1}
	};

	private static boolean isRailNeighbour(int dx, int dy, int dz) {
		return (dx == 0 && dy == 0 && dz != 0) || (dx == 0 && dy == 0 && dz == 0)
				? false : (dx != 0 && dy == 0 && dz == 0) || (dx == 0 && dy == 0 && dz != 0)
						|| (dx == 0 && dy != 0 && dz == 0);
	}

	public static Result scan(ServerLevel level, BlockPos origin, int radius, RailLineData data) {
		Structure mineshaft = level.registryAccess().lookupOrThrow(Registries.STRUCTURE)
				.getValueOrThrow(BuiltinStructures.MINESHAFT);
		Set<BlockPos> visited = new HashSet<>();
		int added = 0;
		SeedCollect collected = collectSeeds(level, origin, radius);
		List<BlockPos> seeds = collected.seeds();
		for (BlockPos seed : seeds) {
			if (visited.contains(seed)) {
				continue;
			}
			List<BlockPos> component = flood(level, seed, origin, radius, visited, mineshaft);
			if (component.size() < 8) {
				continue;
			}
			if (overlapsLocked(data, level, component)) {
				continue;
			}
			String id = "rail_" + Integer.toHexString(component.get(0).hashCode() & 0xffff);
			data.put(new RailLineData.RailLine(id, "", level.dimension().identifier().toString(),
					toPoints(orderAlongTrack(component)), false, false, 0, ""));
			added++;
		}
		return new Result(added, collected.chunks(), seeds.size());
	}

	/** 创建结果：{@code id} 为空表示没找到铁轨；{@code created} 表示是新建还是更新了已有线路。 */
	public record Create(String id, boolean created, int points, int chunksScanned, boolean capped) {
	}

	/**
	 * 只扫描"玩家脚下这一段"连通轨道并创建/更新一条线路。
	 *
	 * <p>体验优化：以前的 {@code scan} 会把半径内所有不相干的轨道都变成线路，玩家还得去 {@code list}
	 * 里翻 id。这里从离玩家最近的铁轨出发，只取那一块连通轨道，直接建（或更新）一条线并返回它的 id。
	 *
	 * @param name 新线路名称；空串表示用 {@code 线路N} 自动命名
	 */
	public static Create createHere(ServerLevel level, BlockPos origin, int radius, RailLineData data,
			String name) {
		Structure mineshaft = level.registryAccess().lookupOrThrow(Registries.STRUCTURE)
				.getValueOrThrow(BuiltinStructures.MINESHAFT);
		// 自由模式（radius<=0）也要先找种子：用 64 格范围找"脚下最近的那块铁轨"，
		// 之后再从它出发不限半径地扩展。
		SeedCollect collected = collectSeeds(level, origin, radius > 0 ? radius : 64);
		// 挑离玩家最近的种子，只扩展它所在的那块连通轨道。
		BlockPos nearest = null;
		double best = Double.MAX_VALUE;
		for (BlockPos seed : collected.seeds()) {
			double distance = seed.distSqr(origin);
			if (distance < best) {
				best = distance;
				nearest = seed;
			}
		}
		if (nearest == null) {
			return new Create("", false, 0, collected.chunks(), false);
		}
		if (nearest.distSqr(origin) > 8.0 * 8.0) {
			return new Create("", false, 0, collected.chunks(), false);
		}
		Set<BlockPos> visited = new HashSet<>();
		List<BlockPos> component = flood(level, nearest, origin, radius, visited, mineshaft);
		if (component.size() < 8) {
			return new Create("", false, 0, collected.chunks(), false);
		}
		boolean capped = component.size() >= MAX_BLOCKS;
		dev.transport.TransportMod.LOGGER.info(
				"[transport] rail create: {} blocks (capped={}, chunks={})",
				component.size(), capped, collected.chunks());
		List<RailLineData.Point> points = toPoints(orderAlongTrack(component));
		// 先看"这段轨道是不是已经属于某条线"：按重合点数判断（≥8 个）而不是靠 id 哈希，
		// 这样从任意位置再执行 create 都会更新同一条线，而不是从另一个入口算出另一个 id 造出重复线。
		java.util.Set<BlockPos> componentBlocks = new HashSet<>(component);
		RailLineData.RailLine existing = null;
		int bestShared = 0;
		for (RailLineData.RailLine candidate : data.lines()) {
			if (!candidate.dimension().equals(level.dimension().identifier().toString())) {
				continue;
			}
			int shared = 0;
			for (RailLineData.Point point : candidate.points()) {
				if (componentBlocks.contains(new BlockPos(point.x(), point.y(), point.z()))) {
					shared++;
				}
			}
			if (shared > bestShared) {
				bestShared = shared;
				existing = candidate;
			}
		}
		if (bestShared < 8) {
			existing = null;
		}
		String id = existing != null ? existing.id()
				: "rail_" + Integer.toHexString(component.get(0).hashCode() & 0xffff);
		String dimension = level.dimension().identifier().toString();
		if (existing != null) {
			// 同一条轨道：更新折线。**保持折线方向与原来一致**——排序起点随机，
			// 如果新折线首尾倒了，`reversed` 的含义就跟着反了（双向线路看起来变成同向）。
			var oldPoints = existing.points();
			if (!oldPoints.isEmpty() && !points.isEmpty()) {
				var newFirst = points.get(0);
				var newLast = points.get(points.size() - 1);
				var oldFirst = oldPoints.get(0);
				var oldLast = oldPoints.get(oldPoints.size() - 1);
				double toFirst = Math.hypot(newFirst.x() - oldFirst.x(), newFirst.z() - oldFirst.z())
						+ Math.hypot(newLast.x() - oldLast.x(), newLast.z() - oldLast.z());
				double toLast = Math.hypot(newFirst.x() - oldLast.x(), newFirst.z() - oldLast.z())
						+ Math.hypot(newLast.x() - oldFirst.x(), newLast.z() - oldFirst.z());
				if (toLast < toFirst) {
					java.util.Collections.reverse(points);
				}
			}
			// 同一条轨道：更新折线，保留名称/方向/颜色/锁存/站点。
			data.put(new RailLineData.RailLine(existing.id(), existing.name(),
					existing.dimension(), points, existing.reversed(), existing.locked(),
					existing.color(), existing.linkOrEmpty(), existing.stationsOrEmpty()));
			return new Create(existing.id(), false, points.size(), collected.chunks(), capped);
		}
		String finalName = name == null ? "" : name.trim();
		if (finalName.isEmpty()) {
			finalName = "线路" + (data.lines().size() + 1);
		}
		data.put(new RailLineData.RailLine(id, finalName, dimension, points, false, false, 0, ""));
		return new Create(id, true, points.size(), collected.chunks(), capped);
	}

	/** 诊断结果：连通块大小、是否撞上限、附近还有多少铁轨没被纳入、最后一点坐标。 */
	public record Probe(int size, boolean capped, int leftover, int lastX, int lastY, int lastZ) {
	}

	/**
	 * 只诊断不写入：从脚下最近的铁轨出发，看这一段到底连通到多少格、附近还剩多少没纳入。
	 *
	 * <p>用来回答"线路为什么到某个点数就不长了"：`leftover > 0` 说明那里**轨道断开了**，
	 * `capped = true` 才是撞到 MAX_BLOCKS。
	 */
	public static Probe probe(ServerLevel level, BlockPos origin) {
		Structure mineshaft = level.registryAccess().lookupOrThrow(Registries.STRUCTURE)
				.getValueOrThrow(BuiltinStructures.MINESHAFT);
		SeedCollect collected = collectSeeds(level, origin, 64);
		BlockPos nearest = null;
		double best = Double.MAX_VALUE;
		for (BlockPos seed : collected.seeds()) {
			double distance = seed.distSqr(origin);
			if (distance < best) {
				best = distance;
				nearest = seed;
			}
		}
		if (nearest == null) {
			return new Probe(0, false, 0, 0, 0, 0);
		}
		Set<BlockPos> visited = new HashSet<>();
		List<BlockPos> component = flood(level, nearest, origin, 0, visited, mineshaft);
		List<RailLineData.Point> points = toPoints(orderAlongTrack(component));
		int leftover = 0;
		for (BlockPos seed : collected.seeds()) {
			if (!visited.contains(seed)) {
				leftover++;
			}
		}
		var last = points.isEmpty() ? null : points.get(points.size() - 1);
		return new Probe(component.size(), component.size() >= MAX_BLOCKS, leftover,
				last == null ? 0 : last.x(), last == null ? 0 : last.y(), last == null ? 0 : last.z());
	}

	/** 更新结果：是否替换了折线、新的点数、看过的区块数。 */
	public record Update(boolean updated, int points, int chunksScanned) {
	}

	/**
	 * 重新扫描并更新一条已存在的线路，**保留 id / 名称 / 方向 / 锁存状态**。
	 *
	 * <p>为什么需要它：锁存的本意是"重扫不会被覆盖"，但线路改了道 / 延长了以后，锁存的线就再也没法
	 * 更新了（`delete` 拒绝、`scan` 跳过）。这个入口显式地重扫一次，把折线换成新轨道，元数据不动。
	 *
	 * <p>匹配规则：在 {@code origin} 周围扫出的连通块里，挑与旧折线**重合点最多**的那一块；
	 * 重合点少于 8 个就认为"附近没有这条线"，不更新（避免把线换成旁边另一条铁路）。
	 */
	public static Update update(ServerLevel level, BlockPos origin, int radius, RailLineData data,
			String id) {
		RailLineData.RailLine line = data.byId(id);
		if (line == null || !line.dimension().equals(level.dimension().identifier().toString())) {
			return new Update(false, 0, 0);
		}
		Structure mineshaft = level.registryAccess().lookupOrThrow(Registries.STRUCTURE)
				.getValueOrThrow(BuiltinStructures.MINESHAFT);
		Set<BlockPos> lineBlocks = new HashSet<>();
		for (RailLineData.Point point : line.points()) {
			lineBlocks.add(new BlockPos(point.x(), point.y(), point.z()));
		}
		SeedCollect collected = collectSeeds(level, origin, radius);
		Set<BlockPos> visited = new HashSet<>();
		List<BlockPos> best = null;
		int bestShared = 0;
		for (BlockPos seed : collected.seeds()) {
			if (visited.contains(seed)) {
				continue;
			}
			List<BlockPos> component = flood(level, seed, origin, radius, visited, mineshaft);
			if (component.size() < 8) {
				continue;
			}
			int shared = 0;
			for (BlockPos pos : component) {
				if (lineBlocks.contains(pos)) {
					shared++;
				}
			}
			if (shared > bestShared) {
				bestShared = shared;
				best = component;
			}
		}
		if (best == null || bestShared < 8) {
			return new Update(false, 0, collected.chunks());
		}
		List<RailLineData.Point> points = toPoints(orderAlongTrack(best));
		data.put(new RailLineData.RailLine(line.id(), line.name(), line.dimension(), points,
				line.reversed(), line.locked(), line.color(), line.linkOrEmpty(),
				line.stationsOrEmpty()));
		return new Update(true, points.size(), collected.chunks());
	}

	private static List<RailLineData.Point> toPoints(List<BlockPos> blocks) {
		List<RailLineData.Point> points = new ArrayList<>(blocks.size());
		for (BlockPos pos : blocks) {
			points.add(new RailLineData.Point(pos.getX(), pos.getY(), pos.getZ()));
		}
		return points;
	}

	/**
	 * 把连通块排成"沿着线路走"的顺序。
	 *
	 * <p>BFS 出队顺序是"按距离分层"，分叉处会来回跳；直接当折线用会画成一团、按它判方向也会错。
	 * 这里从端点（只有一个邻居的方块）出发贪心前进：每一步选离当前最近的未访问邻居；
	 * 走进死胡同就跳到最近的未访问方块继续（分支线路）。返回的顺序才是"线路方向"的依据。
	 */
	/**
	 * 沿轨道排序：优先走"未访问的邻居"，走不通时**另起一条链**，最后取最长的一条。
	 *
	 * <p>以前的实现走不通就"跳到最近的未访问方块"，会在折线里造出横穿地图的假直线；
	 * 改成"另起链 + 取最长"后：既不造假线，又不会因为一条岔口把整条主线截断。
	 * 其余没被选中的链（支线）仍然留在连通块里，可以在那一头再 create 一次。
	 */
	public static List<BlockPos> orderAlongTrack(List<BlockPos> blocks) {
		if (blocks.size() < 3) {
			return new ArrayList<>(blocks);
		}
		Set<BlockPos> remaining = new HashSet<>(blocks);
		java.util.Map<BlockPos, List<BlockPos>> neighbours = new java.util.HashMap<>();
		for (BlockPos pos : blocks) {
			List<BlockPos> list = new ArrayList<>(6);
			for (int[] offset : RAIL_NEIGHBOURS) {
				BlockPos other = pos.offset(offset[0], offset[1], offset[2]);
				if (remaining.contains(other)) {
					list.add(other);
				}
			}
			neighbours.put(pos, list);
		}
		List<BlockPos> longest = new ArrayList<>();
		while (!remaining.isEmpty()) {
			// 起点：优先端点（degree 1），否则任意
			BlockPos start = null;
			for (BlockPos pos : remaining) {
				if (neighbours.get(pos).size() <= 1) {
					start = pos;
					break;
				}
			}
			if (start == null) {
				start = remaining.iterator().next();
			}
			List<BlockPos> chain = new ArrayList<>();
			BlockPos current = start;
			remaining.remove(current);
			chain.add(current);
			while (true) {
				BlockPos next = null;
				double best = Double.MAX_VALUE;
				for (BlockPos candidate : neighbours.get(current)) {
					if (!remaining.contains(candidate)) {
						continue;
					}
					double distance = candidate.distSqr(current);
					if (distance < best) {
						best = distance;
						next = candidate;
					}
				}
				if (next == null) {
					break;
				}
				remaining.remove(next);
				chain.add(next);
				current = next;
			}
			if (chain.size() > longest.size()) {
				longest = chain;
			}
			dev.transport.TransportMod.LOGGER.info(
					"[transport] rail order chain: {} blocks ({} still unvisited)",
					chain.size(), remaining.size());
		}
		return longest;
	}

	private record SeedCollect(List<BlockPos> seeds, int chunks) {
	}

	/** 逐个已加载区块、逐个区块段找铁轨方块。 */
	private static SeedCollect collectSeeds(ServerLevel level, BlockPos origin, int radius) {
		List<BlockPos> seeds = new ArrayList<>();
		double maxDistance = (double) radius * radius;
		int chunkRadius = (radius + 15) >> 4;
		var centre = net.minecraft.world.level.ChunkPos.containing(origin);
		var chunkSource = level.getChunkSource();
		int scannedChunks = 0;
		for (int cx = centre.x() - chunkRadius; cx <= centre.x() + chunkRadius; cx++) {
			for (int cz = centre.z() - chunkRadius; cz <= centre.z() + chunkRadius; cz++) {
				if (!chunkSource.hasChunk(cx, cz)) {
					continue;
				}
				LevelChunk chunk = level.getChunk(cx, cz);
				scannedChunks++;
				int minY = chunk.getMinY();
				int minX = chunk.getPos().getMinBlockX();
				int minZ = chunk.getPos().getMinBlockZ();
				LevelChunkSection[] sections = chunk.getSections();
				for (int index = 0; index < sections.length; index++) {
					LevelChunkSection section = sections[index];
					if (section == null || section.hasOnlyAir() || !maybeHasRail(section)) {
						continue;
					}
					int baseY = minY + index * 16;
					for (int y = 0; y < 16; y++) {
						for (int x = 0; x < 16; x++) {
							for (int z = 0; z < 16; z++) {
								BlockState state = section.getBlockState(x, y, z);
								if (!(state.getBlock() instanceof BaseRailBlock)) {
									continue;
								}
								BlockPos pos = new BlockPos(minX + x, baseY + y, minZ + z);
								if (pos.distSqr(origin) > maxDistance) {
									continue;
								}
								seeds.add(pos);
							}
						}
					}
				}
			}
		}
		return new SeedCollect(seeds, scannedChunks);
	}

	/** 段调色板里有没有铁轨方块；没有就整段跳过，省掉 4096 次取方块。 */
	private static boolean maybeHasRail(LevelChunkSection section) {
		return section.getStates().maybeHas(state -> state.getBlock() instanceof BaseRailBlock);
	}

	private static List<BlockPos> flood(ServerLevel level, BlockPos seed, BlockPos origin, int radius,
			Set<BlockPos> visited, Structure mineshaft) {
		List<BlockPos> result = new ArrayList<>();
		ArrayDeque<BlockPos> queue = new ArrayDeque<>();
		queue.add(seed);
		// 废弃矿井检查按**区块**缓存：64000 个方块逐个查 structureManager 太慢（每次都要遍历结构引用）。
		java.util.Map<Long, Boolean> mineshaftChunks = new java.util.HashMap<>();
		while (!queue.isEmpty() && result.size() < MAX_BLOCKS) {
			BlockPos pos = queue.poll();
			if (!visited.add(pos)) {
				continue;
			}
			if (!(level.getBlockState(pos).getBlock() instanceof BaseRailBlock)) {
				continue;
			}
			// radius <= 0 表示"不限半径"：沿连通轨道一直走（自由延长），只受 MAX_BLOCKS 约束。
			if (radius > 0 && pos.distSqr(origin) > (double) radius * radius) {
				continue;
			}
			long chunkKey = ((long) (pos.getX() >> 4) << 32) ^ (pos.getZ() >> 4);
			Boolean inMineshaft = mineshaftChunks.get(chunkKey);
			if (inMineshaft == null) {
				inMineshaft = level.structureManager().getStructureAt(pos, mineshaft).isValid();
				mineshaftChunks.put(chunkKey, inMineshaft);
			}
			if (inMineshaft) {
				// Abandoned mineshaft rails are not a transport line.
				continue;
			}
			result.add(pos);
			for (int[] offset : RAIL_NEIGHBOURS) {
				queue.add(pos.offset(offset[0], offset[1], offset[2]));
			}
		}
		return result;
	}

	private static boolean overlapsLocked(RailLineData data, ServerLevel level, List<BlockPos> component) {
		String dimension = level.dimension().identifier().toString();
		BlockPos first = component.get(0);
		for (RailLineData.RailLine line : data.lines()) {
			if (!line.locked() || !line.dimension().equals(dimension)) {
				continue;
			}
			for (RailLineData.Point point : line.points()) {
				if (first.distSqr(new BlockPos(point.x(), point.y(), point.z())) <= 4.0) {
					return true;
				}
			}
		}
		return false;
	}
}
