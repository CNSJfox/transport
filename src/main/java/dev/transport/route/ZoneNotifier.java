package dev.transport.route;

import dev.transport.TransportConfig;
import dev.transport.util.Localizer;
import dev.transport.util.Tr;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 区划进出提示：玩家走进或走出一个闭合的「区划图层」画线范围时提示一次。
 *
 * <p>判定规则与客户端地图的 {@code SketchGeometry} 保持一致（首尾距离 ≤4 格、面积 ≥128 格²、
 * 偶奇射线法判断点是否在面内），并且只看当前维度里 {@link SketchKind#FREE} 的闭合画线。
 * 和港口提示一样按固定间隔检查，不需要每 tick 计算。
 */
public final class ZoneNotifier {
	private static final int INTERVAL_TICKS = 5;
	/** 与客户端 SketchGeometry.CLOSE_GAP_BLOCKS 保持一致。 */
	private static final double CLOSE_GAP_BLOCKS = 4.0;
	/** 与客户端 SketchGeometry.MIN_AREA 保持一致。 */
	private static final double MIN_AREA = 128.0;

	/** 每个玩家当前所在的区划名集合（区划可能重叠）。 */
	private static final Map<UUID, Set<String>> INSIDE = new HashMap<>();
	private static int intervalCounter;

	private ZoneNotifier() {
	}

	public static void clear() {
		INSIDE.clear();
	}

	public static void tick(MinecraftServer server) {
		if (!TransportConfig.get().zoneEnterNotice) {
			return;
		}
		if (++intervalCounter % INTERVAL_TICKS != 0) {
			return;
		}
		List<SketchData.Sketch> zones = new ArrayList<>();
		for (SketchData.Sketch sketch : SketchData.get(server).sketchList()) {
			if (sketch.kind() == SketchKind.FREE && isClosedLoop(sketch.points())) {
				zones.add(sketch);
			}
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (!(player.level() instanceof net.minecraft.server.level.ServerLevel level)) {
				continue;
			}
			String dimension = level.dimension().identifier().toString();
			Set<String> now = new LinkedHashSet<>();
			for (SketchData.Sketch zone : zones) {
				if (!zone.dimensionOrOverworld().equals(dimension)) {
					continue;
				}
				if (contains(zone.points(), player.getX(), player.getZ())) {
					now.add(zone.name());
				}
			}
			Set<String> before = INSIDE.get(player.getUUID());
			if (before == null) {
				before = Set.of();
			}
			if (Objects.equals(before, now)) {
				continue;
			}
			for (String name : now) {
				if (!before.contains(name)) {
					announce(player, Tr.of("msg.entered_zone", name));
				}
			}
			for (String name : before) {
				if (!now.contains(name)) {
					announce(player, Tr.of("msg.left_zone", name));
				}
			}
			if (now.isEmpty()) {
				INSIDE.remove(player.getUUID());
			} else {
				INSIDE.put(player.getUUID(), now);
			}
		}
	}

	private static void announce(ServerPlayer player, Component message) {
		Localizer.send(player, message.copy().withStyle(ChatFormatting.AQUA));
	}

	/** 与客户端 SketchGeometry.isClosedLoop 相同的判定。 */
	private static boolean isClosedLoop(List<SketchData.Point> points) {
		int count = points.size();
		if (count < 4) {
			return false;
		}
		SketchData.Point first = points.get(0);
		SketchData.Point last = points.get(count - 1);
		if (Math.hypot(last.x() - first.x(), last.z() - first.z()) > CLOSE_GAP_BLOCKS) {
			return false;
		}
		return Math.abs(area(points)) >= MIN_AREA;
	}

	/** 与客户端 SketchGeometry.area 相同：鞋带公式，格²。 */
	private static double area(List<SketchData.Point> points) {
		double sum = 0.0;
		for (int i = 0; i < points.size(); i++) {
			SketchData.Point a = points.get(i);
			SketchData.Point b = points.get((i + 1) % points.size());
			sum += (double) a.x() * b.z() - (double) b.x() * a.z();
		}
		return sum * 0.5;
	}

	/** 与客户端 SketchGeometry.contains 相同：偶奇射线法。 */
	private static boolean contains(List<SketchData.Point> points, double x, double z) {
		boolean inside = false;
		int count = points.size();
		for (int i = 0, j = count - 1; i < count; j = i++) {
			SketchData.Point a = points.get(i);
			SketchData.Point b = points.get(j);
			if ((a.z() > z) != (b.z() > z)) {
				double t = (z - a.z()) / (double) (b.z() - a.z());
				if (x < a.x() + t * (b.x() - a.x())) {
					inside = !inside;
				}
			}
		}
		return inside;
	}
}
