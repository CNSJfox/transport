package dev.transport.client;

import dev.transport.net.RailLinesPayload;

import java.util.List;

/**
 * 客户端铁路线缓存：地图图层只读这里，不再自己扫方块。
 *
 * <p>缓存是"整层替换"语义——服务端每次下发的都是全量，所以收到包直接换掉旧列表，
 * 不会出现半新半旧的折线。
 */
public final class RailLineMarkers {
	private static List<RailLinesPayload.Entry> lines = List.of();
	/** 数据版本号：每收到一次全量下发 +1，渲染层用它判断是否需要重建缓存（站点聚类等）。 */
	private static long version;

	private RailLineMarkers() {
	}

	public static void apply(RailLinesPayload payload) {
		// replace=true：全量（分片时第一片清空）；replace=false：增量，按 id 合并/删除。
		java.util.List<RailLinesPayload.Entry> merged = payload.replace()
				? new java.util.ArrayList<>() : new java.util.ArrayList<>(lines);
		java.util.Map<String, Integer> indexById = new java.util.HashMap<>();
		for (int i = 0; i < merged.size(); i++) {
			indexById.put(merged.get(i).id(), i);
		}
		for (RailLinesPayload.Entry entry : payload.lines()) {
			Integer at = indexById.get(entry.id());
			if (entry.removed()) {
				if (at != null) {
					merged.remove((int) at);
					indexById.clear();
					for (int i = 0; i < merged.size(); i++) {
						indexById.put(merged.get(i).id(), i);
					}
				}
				continue;
			}
			if (at == null) {
				indexById.put(entry.id(), merged.size());
				merged.add(entry);
			} else {
				merged.set(at, entry);
			}
		}
		lines = merged;
		version++;
	}

	/** 当前数据版本；渲染层缓存可以据此失效。 */
	public static long version() {
		return version;
	}

	public static List<RailLinesPayload.Entry> lines() {
		return lines;
	}

	/** 按 id 取一条线；三期地图快捷键需要用它判断锁存状态。 */
	public static RailLinesPayload.Entry byId(String id) {
		if (id == null) {
			return null;
		}
		for (RailLinesPayload.Entry entry : lines) {
			if (entry.id().equals(id)) {
				return entry;
			}
		}
		return null;
	}
}
