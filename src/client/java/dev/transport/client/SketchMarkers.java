package dev.transport.client;

import dev.transport.net.SketchesPayload;

import java.util.List;

/**
 * 客户端画线缓存。
 *
 * <p>除了缓存整层画线，这里还负责"维度过滤"：每条画线只属于一个维度，地图上只显示当前维度的线。
 * 过滤集中在这个类里（{@link #inCurrentDimension}），渲染、悬停、端点手柄都调它，
 * 免得每个调用点各写一遍判断、漏掉一处就出现"下界的线画在主世界地图上"。
 *
 * <p>0.20.2 起不再把画线铺成小地图上的第三方路径点：那些自动采样出来的点是纯噪声。
 * 世界地图上画折线，玩家自己加的小方块标记才是需要看的。
 */
public final class SketchMarkers {
	private static List<SketchesPayload.Entry> sketches = List.of();

	private SketchMarkers() {
	}

	public static void apply(SketchesPayload payload) {
		sketches = payload.sketches();
	}

	/** 当前玩家所在维度的 id；不在世界里时返回 null（此时不做维度过滤）。 */
	public static String currentDimension() {
		var level = net.minecraft.client.Minecraft.getInstance().level;
		return level == null ? null : level.dimension().identifier().toString();
	}

	/** 这条画线是否属于当前维度。没有世界信息时一律放行，避免进服瞬间整层消失。 */
	public static boolean inCurrentDimension(SketchesPayload.Entry entry) {
		String dimension = currentDimension();
		return dimension == null || dimension.equals(entry.dimensionOrOverworld());
	}

	public static List<SketchesPayload.Entry> sketches() {
		return sketches;
	}
}
