package dev.transport.net;

import dev.transport.route.RailMapArt;
import dev.transport.util.Localizer;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 接收客户端上传的墙画格子并生成锁定地图。
 *
 * <p>地图画的站名/图例文字由客户端渲染（保证中文可用），这里只负责把像素写进原版地图，
 * 多格时打包成一个地图画包裹（bundle），玩家像 Image2Map 一样拿着包裹点击展示框墙的
 * 左上角展示框即可一次贴满整面墙（见 {@code ItemFrameMapMixin}）。
 */
public final class WallMapService {
	/** 自定义数据键：地图格子在墙画里的列/行，以及整幅墙画的列/行。 */
	public static final String KEY_X = "tw_x";
	public static final String KEY_Y = "tw_y";
	public static final String KEY_W = "tw_w";
	public static final String KEY_H = "tw_h";
	/** 包裹的“一键贴墙”标记。 */
	public static final String KEY_QUICK = "tw_quick";
	/** 整面墙画的组号：取下任一格时按这个组号把整组地图一起清掉。 */
	public static final String KEY_GROUP = "tw_group";

	private static final Map<UUID, Job> JOBS = new HashMap<>();

	private WallMapService() {
	}

	private static final class Job {
		final int id;
		final int columns;
		final int rows;
		final byte[][] tiles;
		final boolean[] received;

		Job(int id, int columns, int rows) {
			this.id = id;
			this.columns = columns;
			this.rows = rows;
			this.tiles = new byte[columns * rows][];
			this.received = new boolean[columns * rows];
		}
	}

	public static void registerServer() {
		ServerPlayNetworking.registerGlobalReceiver(WallMapTilePayload.TYPE, (payload, context) ->
				context.server().execute(() -> handle(context.player(), payload)));
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			if (handler.player != null) {
				JOBS.remove(handler.player.getUUID());
			}
		});
	}

	public static void reset() {
		JOBS.clear();
	}

	private static void handle(ServerPlayer player, WallMapTilePayload payload) {
		if (player == null || !player.isAlive()) {
			return;
		}
		if (!TransportHandshake.isVerified(player)) {
			return;
		}
		int cols = payload.columns();
		int rows = payload.rows();
		int col = payload.column();
		int row = payload.row();
		if (cols < 1 || rows < 1 || cols > RailMapArt.MAX_SIDE || rows > RailMapArt.MAX_SIDE
				|| col < 0 || col >= cols || row < 0 || row >= rows) {
			return;
		}
		byte[] colors = payload.colors();
		if (colors == null || colors.length != RailMapArt.SIZE * RailMapArt.SIZE) {
			return;
		}
		UUID uuid = player.getUUID();
		Job job = JOBS.get(uuid);
		if (job == null || job.id != payload.job() || job.columns != cols || job.rows != rows) {
			job = new Job(payload.job(), cols, rows);
			JOBS.put(uuid, job);
		}
		int index = row * cols + col;
		if (!job.received[index]) {
			job.tiles[index] = colors.clone();
			job.received[index] = true;
		}
		for (boolean done : job.received) {
			if (!done) {
				return;
			}
		}
		JOBS.remove(uuid);
		finish(player, job);
	}

	private static void finish(ServerPlayer player, Job job) {
		int count = job.columns * job.rows;
		// 每一面墙画用独立的组号，取下任意一格就能把整面墙一起清掉。
		String group = UUID.randomUUID().toString();
		List<ItemStack> maps = new ArrayList<>(count);
		for (int row = 0; row < job.rows; row++) {
			for (int col = 0; col < job.columns; col++) {
				byte[] colors = job.tiles[row * job.columns + col];
				ItemStack stack = createMap(player, colors);
				if (stack == null) {
					Localizer.send(player, Component.translatable("transport.railline.map_failed"));
					return;
				}
				CompoundTag tag = new CompoundTag();
				tag.putInt(KEY_X, col);
				tag.putInt(KEY_Y, row);
				tag.putInt(KEY_W, job.columns);
				tag.putInt(KEY_H, job.rows);
				tag.putString(KEY_GROUP, group);
				CustomData.set(DataComponents.CUSTOM_DATA, stack, tag);
				// 每格地图不设置自定义名称，保持原版“已填充的地图”名称。
				maps.add(stack);
			}
		}
		if (count == 1) {
			give(player, maps.get(0));
		} else {
			ItemStack bundle = new ItemStack(Items.BUNDLE);
			List<ItemStackTemplate> templates = new ArrayList<>(maps.size());
			for (ItemStack map : maps) {
				templates.add(ItemStackTemplate.fromNonEmptyStack(map));
			}
			bundle.set(DataComponents.BUNDLE_CONTENTS, new BundleContents(templates));
			CompoundTag tag = new CompoundTag();
			tag.putBoolean(KEY_QUICK, true);
			tag.putInt(KEY_W, job.columns);
			tag.putInt(KEY_H, job.rows);
			tag.putString(KEY_GROUP, group);
			CustomData.set(DataComponents.CUSTOM_DATA, bundle, tag);
			bundle.set(DataComponents.CUSTOM_NAME,
					Component.translatable("transport.railline.map_bundle_name"));
			give(player, bundle);
		}
		Localizer.send(player, Component.translatable("transport.railline.map_wall_given",
				String.valueOf(job.columns), String.valueOf(job.rows), String.valueOf(count)));
	}

	private static ItemStack createMap(ServerPlayer player, byte[] colors) {
		if (!(player.level() instanceof ServerLevel level)) {
			return null;
		}
		ItemStack stack = MapItem.create(level, 0, 0, (byte) 0, false, false);
		MapId mapId = stack.get(DataComponents.MAP_ID);
		MapItemSavedData saved = mapId == null ? null : MapItem.getSavedData(mapId, level);
		if (saved == null) {
			return null;
		}
		MapItemSavedData locked = saved.locked();
		System.arraycopy(colors, 0, locked.colors, 0, Math.min(colors.length, locked.colors.length));
		level.setMapData(mapId, locked);
		locked.setDirty();
		return stack;
	}

	private static void give(ServerPlayer player, ItemStack stack) {
		if (!player.getInventory().add(stack)) {
			player.drop(stack, false);
		}
	}
}
