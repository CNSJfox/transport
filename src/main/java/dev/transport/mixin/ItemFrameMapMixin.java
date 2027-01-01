package dev.transport.mixin;

import dev.transport.net.WallMapService;
import dev.transport.route.RailMapArt;
import dev.transport.util.Localizer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * 地图画包裹一键贴墙（参考 Image2Map 的展示框阵列贴图方式），以及整面墙画的一键取下。
 *
 * <p>拿着带 {@code tw_quick} 标记的包裹点击展示框墙的左上角展示框：按展示框朝向算出
 * 向右/向下方向，逐格找到同朝向的空展示框并把对应的地图放进去、旋转对齐、隐藏展示框边框。
 * 任何一格缺失或已被占用时整组都不贴、包裹不消耗，并提示玩家先补好展示框。
 *
 * <p>同一次生成的多格地图共享 {@code tw_group} 组号；玩家取下（打掉/取下展示框）其中任意
 * 一张地图时，整组地图会一起被清掉，展示框恢复可见，不会留下一面残缺的墙画。
 */
@Mixin(ItemFrame.class)
public abstract class ItemFrameMapMixin {
	@Inject(method = "interact", at = @At("HEAD"), cancellable = true)
	private void transport$quickPlaceWallMap(Player player, InteractionHand hand, Vec3 location,
			CallbackInfoReturnable<InteractionResult> cir) {
		ItemFrame frame = (ItemFrame) (Object) this;
		if (!(frame.level() instanceof ServerLevel level) || !(player instanceof ServerPlayer serverPlayer)) {
			return;
		}
		ItemStack held = player.getItemInHand(hand);
		if (!held.is(Items.BUNDLE)) {
			return;
		}
		CompoundTag tag = held.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag();
		if (!tag.getBoolean(WallMapService.KEY_QUICK).orElse(false)) {
			return;
		}
		int columns = tag.getInt(WallMapService.KEY_W).orElse(0);
		int rows = tag.getInt(WallMapService.KEY_H).orElse(0);
		// 上面生成端每边最多 RailMapArt.MAX_SIDE 格（10），10×7、10×10 等组合都必须能贴。
		if (columns < 1 || rows < 1 || columns > RailMapArt.MAX_SIDE || rows > RailMapArt.MAX_SIDE) {
			Localizer.send(serverPlayer, Component.translatable("transport.railline.map_bundle_invalid"));
			cir.setReturnValue(InteractionResult.SUCCESS_SERVER);
			return;
		}
		BundleContents contents = held.getOrDefault(DataComponents.BUNDLE_CONTENTS, BundleContents.EMPTY);
		List<ItemStackTemplate> maps = contents.items();
		if (maps.size() != columns * rows) {
			Localizer.send(serverPlayer, Component.translatable("transport.railline.map_bundle_invalid"));
			cir.setReturnValue(InteractionResult.SUCCESS_SERVER);
			return;
		}
		Direction facing = frame.getDirection();
		Direction right;
		Direction down;
		int rotation;
		if (facing.getAxis() != Direction.Axis.Y) {
			right = facing.getCounterClockWise();
			down = Direction.DOWN;
			rotation = 0;
		} else {
			right = player.getDirection().getClockWise();
			if (facing.getAxisDirection() == Direction.AxisDirection.POSITIVE) {
				down = right.getClockWise();
				rotation = player.getDirection().getOpposite().get2DDataValue();
			} else {
				down = right.getCounterClockWise();
				rotation = (right.getAxis() == Direction.Axis.Z ? player.getDirection()
						: player.getDirection().getOpposite()).get2DDataValue();
			}
		}
		BlockPos start = frame.blockPosition();
		ItemFrame[] frames = new ItemFrame[columns * rows];
		for (int x = 0; x < columns; x++) {
			for (int y = 0; y < rows; y++) {
				BlockPos target = start.relative(right, x).relative(down, y);
				List<ItemFrame> found = level.getEntitiesOfClass(ItemFrame.class,
						AABB.unitCubeFromLowerCorner(Vec3.atLowerCornerOf(target)),
						candidate -> candidate.getDirection() == facing && candidate.blockPosition().equals(target));
				if (found.size() != 1 || !found.get(0).getItem().isEmpty()) {
					Localizer.send(serverPlayer, Component.translatable("transport.railline.map_frames_missing"));
					cir.setReturnValue(InteractionResult.SUCCESS_SERVER);
					return;
				}
				frames[x + y * columns] = found.get(0);
			}
		}
		// 先把包裹里的地图全部校验/展开，确认没有缺格或重复格子后再一次性写入展示框。
		ItemStack[] toPlace = new ItemStack[columns * rows];
		for (ItemStackTemplate template : maps) {
			ItemStack map = template.create();
			CompoundTag mapTag = map.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag();
			int x = mapTag.getInt(WallMapService.KEY_X).orElse(-1);
			int y = mapTag.getInt(WallMapService.KEY_Y).orElse(-1);
			if (x < 0 || x >= columns || y < 0 || y >= rows || toPlace[x + y * columns] != null) {
				Localizer.send(serverPlayer, Component.translatable("transport.railline.map_bundle_invalid"));
				cir.setReturnValue(InteractionResult.SUCCESS_SERVER);
				return;
			}
			toPlace[x + y * columns] = map;
		}
		for (int i = 0; i < toPlace.length; i++) {
			if (toPlace[i] == null) {
				Localizer.send(serverPlayer, Component.translatable("transport.railline.map_bundle_invalid"));
				cir.setReturnValue(InteractionResult.SUCCESS_SERVER);
				return;
			}
		}
		for (int i = 0; i < frames.length; i++) {
			frames[i].setItem(toPlace[i]);
			frames[i].setRotation(rotation);
			frames[i].setInvisible(true);
		}
		held.shrink(1);
		cir.setReturnValue(InteractionResult.SUCCESS);
	}

	/**
	 * 原版 dropItem(level, entity, dropSelf) 会清空当前展示框并掉落这一格地图；
	 * 对于带组号的墙画，这里改为清空整组格子并取消原版掉落（需要掉展示框时补发光框物品）。
	 */
	@Inject(method = "dropItem(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;Z)V",
			at = @At("HEAD"), cancellable = true)
	private void transport$clearWallGroupOnDrop(ServerLevel level, Entity entity, boolean dropSelf,
			CallbackInfo ci) {
		ItemFrame frame = (ItemFrame) (Object) this;
		if (!clearWallGroup(level, frame)) {
			return;
		}
		if (dropSelf) {
			frame.spawnAtLocation(level, new ItemStack(Items.ITEM_FRAME));
		}
		ci.cancel();
	}

	/** 取下墙画任意一格：把同组的所有地图清空并恢复展示框可见。返回是否属于墙画。 */
	private static boolean clearWallGroup(ServerLevel level, ItemFrame source) {
		String group = wallGroup(source.getItem());
		if (group.isEmpty()) {
			return false;
		}
		BlockPos center = source.blockPosition();
		AABB box = new AABB(center.getX() - 17, center.getY() - 17, center.getZ() - 17,
				center.getX() + 18, center.getY() + 18, center.getZ() + 18);
		List<ItemFrame> frames = level.getEntitiesOfClass(ItemFrame.class, box,
				candidate -> group.equals(wallGroup(candidate.getItem())));
		for (ItemFrame frame : frames) {
			frame.setItem(ItemStack.EMPTY, true);
			frame.setInvisible(false);
		}
		return true;
	}

	private static String wallGroup(ItemStack stack) {
		if (stack.isEmpty()) {
			return "";
		}
		CompoundTag tag = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag();
		return tag.getString(WallMapService.KEY_GROUP).orElse("");
	}
}
