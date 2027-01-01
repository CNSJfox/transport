package dev.transport.route;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.transport.TransportMod;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Scanned railway lines: polylines of rail blocks, with a direction and a lock flag. */
public final class RailLineData extends SavedData {
	public record Point(int x, int y, int z) {
		public static final Codec<Point> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.INT.fieldOf("x").forGetter(Point::x),
				Codec.INT.fieldOf("y").forGetter(Point::y),
				Codec.INT.fieldOf("z").forGetter(Point::z)
		).apply(instance, Point::new));
	}

	/** 线路上的站点：一段轨道上玩家命名的点（小方块 + 名字），可作停车点/地标。 */
	public record Station(int x, int y, int z, String name) {
		public static final Codec<Station> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.INT.fieldOf("x").forGetter(Station::x),
				Codec.INT.fieldOf("y").forGetter(Station::y),
				Codec.INT.fieldOf("z").forGetter(Station::z),
				Codec.STRING.optionalFieldOf("name", "").forGetter(Station::name)
		).apply(instance, Station::new));
	}

	public record RailLine(String id, String name, String dimension, List<Point> points,
			boolean reversed, boolean locked, int color, String link, List<Station> stations) {
		/** 兼容旧调用点（没带站点）：站点为空表。 */
		public RailLine(String id, String name, String dimension, List<Point> points, boolean reversed,
				boolean locked, int color, String link) {
			this(id, name, dimension, points, reversed, locked, color, link, List.of());
		}

		public static final Codec<RailLine> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.fieldOf("id").forGetter(RailLine::id),
				Codec.STRING.optionalFieldOf("name", "").forGetter(RailLine::name),
				Codec.STRING.fieldOf("dimension").forGetter(RailLine::dimension),
				Point.CODEC.listOf().fieldOf("points").forGetter(RailLine::points),
				Codec.BOOL.optionalFieldOf("reversed", false).forGetter(RailLine::reversed),
				Codec.BOOL.optionalFieldOf("locked", false).forGetter(RailLine::locked),
				// 自定义色号（ARGB）；0 = 用默认配色（未锁存钢灰 / 锁存琥珀）。
				Codec.INT.optionalFieldOf("color", 0).forGetter(RailLine::color),
				// 双向绑定：存对方的线路 id；空串 = 未绑定。两条反向线路绑成一条，缩小后只画一条。
				Codec.STRING.optionalFieldOf("link", "").forGetter(RailLine::link),
				// 站点：轨道上玩家命名的点，老存档没有这个字段就是空表。
				Station.CODEC.listOf().optionalFieldOf("stations", List.of()).forGetter(RailLine::stations)
		).apply(instance, RailLine::new));

		public String displayName() {
			return name == null || name.isBlank() ? id : name;
		}

		/** 绑定对象 id；空串表示没绑。 */
		public String linkOrEmpty() {
			return link == null ? "" : link;
		}

		/** 站点表；旧数据没有这个字段时返回空表。 */
		public List<Station> stationsOrEmpty() {
			return stations == null ? List.of() : stations;
		}
	}

	/** 复线别名：一对绑定的线共用一个名字，指令里可以用它寻址（等价于用其中一条的 id）。 */
	public record AliasEntry(String id, String alias) {
		public static final Codec<AliasEntry> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.fieldOf("id").forGetter(AliasEntry::id),
				Codec.STRING.fieldOf("alias").forGetter(AliasEntry::alias)
		).apply(instance, AliasEntry::new));
	}

	public static final Codec<RailLineData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			RailLine.CODEC.listOf().optionalFieldOf("lines", List.of()).forGetter(RailLineData::lines),
			AliasEntry.CODEC.listOf().optionalFieldOf("aliases", List.of())
					.forGetter(RailLineData::aliasEntries)
	).apply(instance, RailLineData::new));

	public static final SavedDataType<RailLineData> TYPE = new SavedDataType<>(
			TransportMod.id("rail_lines"), RailLineData::new, CODEC, null);

	private final Map<String, RailLine> lines = new LinkedHashMap<>();
	/** 线路 id → 复线别名（只对绑定线有效，可选）。 */
	private final Map<String, String> aliases = new LinkedHashMap<>();

	/**
	 * 任何修改都会让地图数据变脏：直接在 {@code setDirty()} 里通知广播服务。
	 *
	 * <p>这样"加站点 / 改色 / 改名 / 绑定"等所有入口都不必各自记得调用 markDirty，
	 * 漏掉一处就会出现"改了但地图不刷新"。
	 */
	@Override
	public void setDirty() {
		super.setDirty();
		dev.transport.route.RailLineMapService.markDirty();
	}

	public RailLineData() {
	}

	public RailLineData(List<RailLine> initial, List<AliasEntry> aliasEntries) {
		for (RailLine line : initial) {
			lines.put(line.id(), line);
		}
		for (AliasEntry entry : aliasEntries) {
			if (lines.containsKey(entry.id()) && entry.alias() != null && !entry.alias().isBlank()) {
				aliases.put(entry.id(), entry.alias());
			}
		}
	}

	public List<AliasEntry> aliasEntries() {
		List<AliasEntry> entries = new ArrayList<>();
		for (var entry : aliases.entrySet()) {
			entries.add(new AliasEntry(entry.getKey(), entry.getValue()));
		}
		return entries;
	}

	/** 这条线的复线别名；没有返回空串。 */
	public String alias(String id) {
		String alias = aliases.get(id);
		return alias == null ? "" : alias;
	}

	/** 设置/清除复线别名（传空串清除）。 */
	public boolean setAlias(String id, String alias) {
		if (!lines.containsKey(id)) {
			return false;
		}
		if (alias == null || alias.isBlank()) {
			aliases.remove(id);
		} else {
			aliases.put(id, alias.trim());
		}
		setDirty();
		return true;
	}

	public static RailLineData get(MinecraftServer server) {
		return server.getDataStorage().computeIfAbsent(TYPE);
	}

	public List<RailLine> lines() {
		return new ArrayList<>(lines.values());
	}

	public RailLine byId(String id) {
		return lines.get(id);
	}

	public void put(RailLine line) {
		lines.put(line.id(), line);
		setDirty();
	}

	public boolean remove(String id) {
		RailLine line = lines.get(id);
		if (line == null || line.locked()) {
			return false;
		}
		lines.remove(id);
		setDirty();
		return true;
	}

	public boolean setReversed(String id) {
		RailLine line = lines.get(id);
		if (line == null) {
			return false;
		}
		// 复线联动：翻转一条时，绑定的另一条自动取反，始终保持"一上一下"。
		String otherId = line.linkOrEmpty();
		if (!otherId.isEmpty()) {
			RailLine other = lines.get(otherId);
			if (other != null && other.linkOrEmpty().equals(id)) {
				// 绑定线"一正一反"：翻转一条时，另一条必须取**相反**值，否则两条会变成同方向。
				lines.put(otherId, new RailLine(otherId, other.name(), other.dimension(),
						other.points(), !line.reversed(), other.locked(), other.color(),
						other.linkOrEmpty(), other.stationsOrEmpty()));
			}
		}
		lines.put(id, new RailLine(id, line.name(), line.dimension(), line.points(),
				!line.reversed(), line.locked(), line.color(), line.linkOrEmpty(), line.stationsOrEmpty()));
		setDirty();
		return true;
	}

	public boolean rename(String id, String name) {
		RailLine line = lines.get(id);
		if (line == null) {
			return false;
		}
		// 复线共用一个名字：改名时另一条跟着改（id 不变）。
		String otherId = line.linkOrEmpty();
		if (!otherId.isEmpty()) {
			RailLine other = lines.get(otherId);
			if (other != null && other.linkOrEmpty().equals(id)) {
				lines.put(otherId, new RailLine(otherId, name, other.dimension(), other.points(),
						other.reversed(), other.locked(), other.color(), other.linkOrEmpty(),
						other.stationsOrEmpty()));
			}
		}
		lines.put(id, new RailLine(id, name, line.dimension(), line.points(), line.reversed(),
				line.locked(), line.color(), line.linkOrEmpty(), line.stationsOrEmpty()));
		setDirty();
		return true;
	}

	public boolean lock(String id, boolean locked) {
		RailLine line = lines.get(id);
		if (line == null) {
			return false;
		}
		lines.put(id, new RailLine(id, line.name(), line.dimension(), line.points(),
				line.reversed(), locked, line.color(), line.linkOrEmpty(), line.stationsOrEmpty()));
		setDirty();
		return true;
	}

	/**
	 * 设置自定义色号（ARGB）。传 0 恢复默认配色。
	 *
	 * <p>双向绑定的两条线共用同一个颜色：给任意一端设色，另一端一起变——
	 * 它们本来就是"同一条线路"，地图缩小后也只画一条，颜色不一致会让玩家以为画错了。
	 */
	public boolean setColor(String id, int color) {
		RailLine line = lines.get(id);
		if (line == null) {
			return false;
		}
		lines.put(id, new RailLine(id, line.name(), line.dimension(), line.points(),
				line.reversed(), line.locked(), color, line.linkOrEmpty(), line.stationsOrEmpty()));
		String otherId = line.linkOrEmpty();
		if (!otherId.isEmpty()) {
			RailLine other = lines.get(otherId);
			if (other != null && other.linkOrEmpty().equals(id)) {
				lines.put(otherId, new RailLine(otherId, other.name(), other.dimension(),
						other.points(), other.reversed(), other.locked(), color, other.linkOrEmpty(),
						other.stationsOrEmpty()));
			}
		}
		setDirty();
		return true;
	}

	/**
	 * 双向绑定两条线路（互为对方）。
	 *
	 * <p>用途：复线铁路上行/下行是两条反向的线，绑成一条后缩小地图时只画一条，
	 * 放大时仍各自画（两条轨道位置不同，合并会失真）。
	 *
	 * @return 失败原因；成功返回 {@code ""}
	 */
	public String bind(String firstId, String secondId) {
		RailLine first = lines.get(firstId);
		RailLine second = lines.get(secondId);
		if (first == null || second == null) {
			return "unknown";
		}
		if (first.id().equals(second.id())) {
			return "same";
		}
		if (!first.dimension().equals(second.dimension())) {
			return "dimension";
		}
		if (!first.linkOrEmpty().isEmpty() || !second.linkOrEmpty().isEmpty()) {
			return "already";
		}
		// 颜色跟着绑定走：两条线是"同一条线路"，外观也该一致。
		// 一边已设过色就用它，两边都没设就保持默认（0），两边都设了且不同则以第一条为准。
		int sharedColor = first.color() != 0 ? first.color() : second.color();
		// 站点同样共用：两条线合并成"同一条线路"后，站点只需要在一个地方设一遍。
		java.util.List<Station> sharedStations = new java.util.ArrayList<>(first.stationsOrEmpty());
		for (Station station : second.stationsOrEmpty()) {
			boolean exists = false;
			for (Station existing : sharedStations) {
				if (existing.name().equalsIgnoreCase(station.name())) {
					exists = true;
					break;
				}
			}
			if (!exists) {
				sharedStations.add(station);
			}
		}
		// 复线一上一下：两条方向相同就翻转第二条。
		boolean secondReversed = second.reversed();
		if (first.reversed() == secondReversed) {
			secondReversed = !secondReversed;
		}
		// 名字也共享：bind 后两条线用同一个名字（id 各自保留）。
		// 优先用第一条线的名字，没有就用第二条线的，都没有就继续保持"名字=id"。
		String sharedName = first.name() == null ? "" : first.name().trim();
		if (sharedName.isEmpty() && second.name() != null) {
			sharedName = second.name().trim();
		}
		lines.put(first.id(), new RailLine(first.id(), sharedName, first.dimension(),
				first.points(), first.reversed(), first.locked(), sharedColor, second.id(),
				snapStations(first, sharedStations)));
		lines.put(second.id(), new RailLine(second.id(), sharedName, second.dimension(),
				second.points(), secondReversed, second.locked(), sharedColor, first.id(),
				snapStations(second, sharedStations)));
		setDirty();
		return "";
	}

	/**
	 * 把 {@code secondId} 的折线接到 {@code firstId} 上（两条线合并成一条）。
	 *
	 * <p>用途：单次扫描半径最多 512（球体直径约 1024），超长线路只能分段维护，
	 * 这里把分段扫描出来的线拼起来，避免"线路被半径截断"。
	 *
	 * <p>保留第一条线的 id / 名字 / 颜色 / 方向 / 站点的并集；第二条线被吸收后删除。
	 *
	 * @return 失败原因；成功返回 {@code ""}
	 */
	public String merge(String firstId, String secondId) {
		RailLine first = lines.get(firstId);
		RailLine second = lines.get(secondId);
		if (first == null || second == null) {
			return "unknown";
		}
		if (first.id().equals(second.id())) {
			return "same";
		}
		if (!first.dimension().equals(second.dimension())) {
			return "dimension";
		}
		if (!first.linkOrEmpty().isEmpty() || !second.linkOrEmpty().isEmpty()) {
			return "bound";
		}
		java.util.List<Point> a = first.points();
		java.util.List<Point> b = second.points();
		if (a.size() < 2 || b.size() < 2) {
			return "empty";
		}
		Point aStart = a.get(0);
		Point aEnd = a.get(a.size() - 1);
		Point bStart = b.get(0);
		Point bEnd = b.get(b.size() - 1);
		double[] distances = {
				distance(aEnd, bStart), distance(aEnd, bEnd),
				distance(aStart, bStart), distance(aStart, bEnd)
		};
		int best = 0;
		for (int i = 1; i < distances.length; i++) {
			if (distances[i] < distances[best]) {
				best = i;
			}
		}
		double gap = distances[best];
		// 缝隙太大时拼接会在折线里画出一条"直线跨过去"的假线，所以只接受真正相连的两段。
		if (gap > 4.0) {
			return "far";
		}
		// best: 0=A尾+B头, 1=A尾+B尾, 2=A头+B头, 3=A头+B尾
		boolean keepFirstForward = best != 2 && best != 3;
		boolean keepSecondForward = best != 1 && best != 3;
		java.util.List<Point> merged = new ArrayList<>();
		java.util.List<Point> firstPart = keepFirstForward ? a : reversed(a);
		java.util.List<Point> secondPart = keepSecondForward ? b : reversed(b);
		merged.addAll(firstPart);
		int start = 0;
		if (gap <= 1.5) {
			// 接缝几乎重合（同一点）：去掉重复点，避免折线里出现零长度段。
			// 3~4 格的缝隙上不能删点，否则会真丢一个铁轨点。
			start = 1;
		}
		if (merged.size() + secondPart.size() - start > MAX_POINTS) {
			return "too_long";
		}
		for (int i = start; i < secondPart.size(); i++) {
			merged.add(secondPart.get(i));
		}
		java.util.List<Station> stations = new ArrayList<>(first.stationsOrEmpty());
		for (Station station : second.stationsOrEmpty()) {
			boolean exists = false;
			for (Station existing : stations) {
				if (existing.name().equalsIgnoreCase(station.name())) {
					exists = true;
					break;
				}
			}
			if (!exists) {
				stations.add(station);
			}
		}
		lines.put(firstId, new RailLine(first.id(), first.name(), first.dimension(), merged,
				first.reversed(), first.locked(), first.color(), first.linkOrEmpty(), stations));
		lines.remove(secondId);
		aliases.remove(secondId);
		setDirty();
		return "";
	}

	/** 单条线路的点数上限，与扫描器一致（4000）。 */
	public static final int MAX_POINTS = 4000;

	private static java.util.List<Point> reversed(java.util.List<Point> points) {
		java.util.List<Point> result = new ArrayList<>(points);
		java.util.Collections.reverse(result);
		return result;
	}

	private static double distance(Point a, Point b) {
		return Math.hypot(a.x() - b.x(), a.z() - b.z());
	}

	/** 解除绑定（对任意一端调用都行）。 */
	public boolean unbind(String id) {
		RailLine line = lines.get(id);
		if (line == null || line.linkOrEmpty().isEmpty()) {
			return false;
		}
		String otherId = line.linkOrEmpty();
		lines.put(id, new RailLine(id, line.name(), line.dimension(), line.points(),
				line.reversed(), line.locked(), line.color(), "", line.stationsOrEmpty()));
		RailLine other = lines.get(otherId);
		if (other != null && other.linkOrEmpty().equals(id)) {
			// 共享名字拆开：解绑后同名会让指令产生歧义，让第二条回到"名字=id"。
			String otherName = other.name();
			if (otherName != null && otherName.equalsIgnoreCase(line.name())) {
				otherName = "";
			}
			lines.put(otherId, new RailLine(otherId, otherName, other.dimension(),
					other.points(), other.reversed(), other.locked(), other.color(), "", other.stationsOrEmpty()));
			aliases.remove(otherId);
		}
		aliases.remove(id);
		setDirty();
		return true;
	}

	/**
	 * 在线路上加一个站点（按名字去重；同名站点只保留一个）。
	 *
	 * @param x/z 站点位置（调用方负责吸附到线路附近）
	 */
	public boolean addStation(String lineId, String name, int x, int y, int z) {
		RailLine line = lines.get(lineId);
		if (line == null || name == null || name.isBlank()) {
			return false;
		}
		// 站点坐标只取本线最近轨道点：两条不同线路交叉时，即使另一条线上有同名站，
		// 也不能把本站拉到对方的轨道上（否则看起来像“给 A 线设站却设到了 B 线”）。
		// 复线的共用站由 syncStationPartner 负责，并且会按各自轨道重新吸附。
		java.util.List<Station> stations = new ArrayList<>(line.stationsOrEmpty());
		stations.removeIf(station -> station.name().equalsIgnoreCase(name));
		stations.add(new Station(x, y, z, name));
		lines.put(lineId, new RailLine(line.id(), line.name(), line.dimension(), line.points(),
				line.reversed(), line.locked(), line.color(), line.linkOrEmpty(), stations));
		syncStationPartner(lineId, stations);
		setDirty();
		return true;
	}

	/** 按名字删除站点。 */
	public boolean removeStation(String lineId, String name) {
		RailLine line = lines.get(lineId);
		if (line == null || line.stationsOrEmpty().isEmpty()) {
			return false;
		}
		java.util.List<Station> stations = new ArrayList<>(line.stationsOrEmpty());
		boolean removed = stations.removeIf(station -> station.name().equalsIgnoreCase(name));
		if (!removed) {
			return false;
		}
		lines.put(lineId, new RailLine(line.id(), line.name(), line.dimension(), line.points(),
				line.reversed(), line.locked(), line.color(), line.linkOrEmpty(), stations));
		syncStationPartner(lineId, stations);
		setDirty();
		return true;
	}

	/**
	 * 把站点吸附到自己这条线的最近折线点。
	 *
	 * <p>复线共享站点时，站点坐标原本是另一条轨道的；不吸附的话，自动驾驶的"到站判定"
	 * （离站点 1.75 格内）在本线上永远达不到，车会经过站点却不停。6 格内才吸附，避免误吸到远处的点。
	 */
	private static java.util.List<Station> snapStations(RailLine line, java.util.List<Station> stations) {
		java.util.List<Station> result = new ArrayList<>();
		for (Station station : stations) {
			int bestX = station.x();
			int bestY = station.y();
			int bestZ = station.z();
			double best = 36.0;
			for (Point point : line.points()) {
				double distance = Math.hypot(point.x() - station.x(), point.z() - station.z());
				if (distance <= best) {
					best = distance;
					bestX = point.x();
					bestY = point.y();
					bestZ = point.z();
				}
			}
			result.add(new Station(bestX, bestY, bestZ, station.name()));
		}
		return result;
	}

	/**
	 * 把站点表同步给绑定对象：绑定的两条线共用同一份站点，设一遍就够。
	 * 没绑定（或对方已不存在）时什么都不做。
	 */
	private void syncStationPartner(String lineId, java.util.List<Station> stations) {
		RailLine line = lines.get(lineId);
		if (line == null) {
			return;
		}
		String otherId = line.linkOrEmpty();
		if (otherId.isEmpty()) {
			return;
		}
		RailLine other = lines.get(otherId);
		if (other == null) {
			return;
		}
		lines.put(otherId, new RailLine(other.id(), other.name(), other.dimension(), other.points(),
				other.reversed(), other.locked(), other.color(), other.linkOrEmpty(),
				snapStations(other, stations)));
	}

	/** 解析结果：{@code line} 为空表示找不到；{@code ambiguous} 表示匹配到多条。 */	public record Match(RailLine line, boolean ambiguous) {
	}

	/**
	 * 按"玩家会怎么称呼这条线"解析：id → 名称（忽略大小写）→ **唯一前缀**。
	 *
	 * <p>为什么需要它：id 形如 {@code rail_7c0}，玩家改完名（哪怕只叫 {@code A} 或 {@code 上行线}）
	 * 之后自然会用名字去执行 `dir / update / color / bind`，而指令以前只认 id，于是回"找不到铁路线"——
	 * 这就是"改名后找不到铁路线 / 找不到单字母路线"的根因。
	 *
	 * <p>前缀匹配只在**唯一**命中时生效；多条命中返回 {@code ambiguous}，由调用方提示用 id。
	 * 名称里带空格时无法用 {@code word()} 参数输入，仍可用 id（前缀匹配同理）。
	 */
	public Match resolveMatch(String token) {
		if (token == null || token.isBlank()) {
			return new Match(null, false);
		}
		RailLine byId = lines.get(token);
		if (byId != null) {
			return new Match(byId, false);
		}
		String needle = token.toLowerCase(java.util.Locale.ROOT);
		RailLine exact = null;
		int exactCount = 0;
		for (RailLine line : lines.values()) {
			if (line.displayName().toLowerCase(java.util.Locale.ROOT).equals(needle)) {
				exact = line;
				exactCount++;
			}
		}
		if (exact != null) {
			if (exactCount > 1) {
				// 复线共享名字：同名且互为绑定的一对算"同一条线路"，取第一条而不是报歧义。
				java.util.List<RailLine> sameName = new java.util.ArrayList<>();
				for (RailLine line : lines.values()) {
					if (line.displayName().toLowerCase(java.util.Locale.ROOT).equals(needle)) {
						sameName.add(line);
					}
				}
				if (sameName.size() == 2 && sameName.get(0).linkOrEmpty().equals(sameName.get(1).id())
						&& sameName.get(1).linkOrEmpty().equals(sameName.get(0).id())) {
					return new Match(sameName.get(0), false);
				}
			}
			return new Match(exactCount > 1 ? null : exact, exactCount > 1);
		}
		// 复线别名：一对线共用同一个名字，用它寻址时命中其中一条（方向/颜色/站点会自动联动）。
		for (var entry : aliases.entrySet()) {
			if (entry.getValue().toLowerCase(java.util.Locale.ROOT).equals(needle)) {
				RailLine line = lines.get(entry.getKey());
				if (line != null) {
					return new Match(line, false);
				}
			}
		}
		RailLine prefix = null;
		int prefixCount = 0;
		for (RailLine line : lines.values()) {
			String name = line.displayName().toLowerCase(java.util.Locale.ROOT);
			String id = line.id().toLowerCase(java.util.Locale.ROOT);
			if (name.startsWith(needle) || id.startsWith(needle)) {
				prefix = line;
				prefixCount++;
			}
		}
		return new Match(prefixCount == 1 ? prefix : null, prefixCount > 1);
	}

	/** 只要能唯一解析出线路就用它，否则返回 null（指令侧再决定报"找不到"还是"有歧义"）。 */
	public RailLine resolve(String token) {
		return resolveMatch(token).line();
	}

	/** Centre of the nearest locked or unlocked line block, used for direction lookups. */
	public RailLine lineAt(String dimension, BlockPos pos, int radius) {		RailLine best = null;
		double bestDistance = (double) radius * radius;
		for (RailLine line : lines.values()) {
			if (!line.dimension().equals(dimension)) {
				continue;
			}
			for (Point point : line.points()) {
				double distance = pos.distSqr(new BlockPos(point.x(), point.y(), point.z()));
				if (distance <= bestDistance) {
					bestDistance = distance;
					best = line;
				}
			}
		}
		return best;
	}
}
