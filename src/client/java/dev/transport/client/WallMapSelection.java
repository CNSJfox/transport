package dev.transport.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import org.lwjgl.glfw.GLFW;

/**
 * V 键「取得地图画」后的墙面选择流程：回到世界后左键依次点墙面上的两个对角方块，
 * 得到展示框墙的列数×行数，再打开 {@link RailMapScreen} 的取景模式选择要显示的区域。
 *
 * <p>参考 Image2Map 的做法：展示框需要玩家预先成排贴在墙上，地图画用包裹一次贴满。
 * 这里不直接修改方块，只拦截客户端的左键点击来取点；两个点必须在同一面墙上（同朝向、
 * 同一平面），每边最多 {@link #MAX_SIDE} 格。
 */
public final class WallMapSelection {
	public static final int MAX_SIDE = 10;

	/** 选好的展示框墙尺寸（列×行）。 */
	public record Wall(int columns, int rows) {
	}

	private static boolean active;
	private static Screen parent;
	private static BlockPos first;
	private static Direction face;
	private static int lastHintTick;
	private static boolean overlayFirst;
	/** 第一次点击后先等鼠标松开，避免按住左键时重复的破坏回调被当成第二次点击。 */
	private static boolean awaitingRelease;

	private WallMapSelection() {
	}

	public static boolean active() {
		return active;
	}

	public static void register() {
		AttackBlockCallback.EVENT.register(WallMapSelection::onAttack);
		ClientTickEvents.END_CLIENT_TICK.register(WallMapSelection::tick);
	}

	/** 由 V 键线路图/取景界面调用：进入选墙模式。 */
	public static void start(Screen returnParent) {
		active = true;
		parent = returnParent;
		first = null;
		face = null;
		lastHintTick = -100;
		overlayFirst = false;
		awaitingRelease = false;
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.player != null) {
			minecraft.player.sendSystemMessage(Component.translatable("transport.railmap.wall_start"));
			showOverlay(minecraft, "transport.railmap.wall_pick_first");
			lastHintTick = minecraft.player.tickCount;
		}
	}

	private static void showOverlay(Minecraft minecraft, String key) {
		minecraft.gui.setOverlayMessage(Component.translatable(key), true);
	}

	private static void cancel(Minecraft minecraft, boolean notify) {
		if (!active) {
			return;
		}
		active = false;
		first = null;
		face = null;
		awaitingRelease = false;
		if (notify && minecraft.player != null) {
			minecraft.player.sendSystemMessage(Component.translatable("transport.railmap.wall_cancel"));
		}
	}

	private static void tick(Minecraft minecraft) {
		if (!active) {
			return;
		}
		if (minecraft.player == null || minecraft.level == null) {
			cancel(minecraft, false);
			return;
		}
		// 玩家打开了聊天/背包等界面：取消选墙，避免状态残留。
		if (minecraft.screen != null) {
			cancel(minecraft, false);
			return;
		}
		if (InputConstants.isKeyDown(minecraft.getWindow(), GLFW.GLFW_KEY_ESCAPE)) {
			cancel(minecraft, true);
			return;
		}
		if (awaitingRelease && GLFW.glfwGetMouseButton(minecraft.getWindow().handle(),
				GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_RELEASE) {
			awaitingRelease = false;
		}
		if (minecraft.player.tickCount - lastHintTick >= 12) {
			lastHintTick = minecraft.player.tickCount;
			showOverlay(minecraft, first == null ? "transport.railmap.wall_pick_first"
					: "transport.railmap.wall_pick_second");
		}
	}

	private static InteractionResult onAttack(Player player, Level level, InteractionHand hand,
			BlockPos pos, Direction direction) {
		if (!active) {
			return InteractionResult.PASS;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (!level.isClientSide() || player != minecraft.player || minecraft.player == null) {
			return InteractionResult.PASS;
		}
		if (awaitingRelease) {
			// 按住左键期间 Fabric 会重复回调破坏事件：忽略直到松开。
			return InteractionResult.FAIL;
		}
		if (first == null) {
			first = pos.immutable();
			face = direction;
			overlayFirst = true;
			awaitingRelease = true;
			player.sendSystemMessage(Component.translatable("transport.railmap.wall_first_set"));
			showOverlay(minecraft, "transport.railmap.wall_pick_second");
			lastHintTick = player.tickCount;
			return InteractionResult.FAIL;
		}
		if (direction != face) {
			// 点到了别的墙面：把这次点击当作新的起点，方便玩家直接继续。
			first = pos.immutable();
			face = direction;
			awaitingRelease = true;
			player.sendSystemMessage(Component.translatable("transport.railmap.wall_same_face"));
			return InteractionResult.FAIL;
		}
		BlockPos delta = pos.subtract(first);
		int normal = delta.getX() * face.getStepX() + delta.getY() * face.getStepY()
				+ delta.getZ() * face.getStepZ();
		if (normal != 0) {
			player.sendSystemMessage(Component.translatable("transport.railmap.wall_same_face"));
			return InteractionResult.FAIL;
		}
		Direction right;
		Direction down;
		if (face.getAxis().isHorizontal()) {
			right = face.getCounterClockWise();
			down = Direction.DOWN;
		} else {
			right = player.getDirection().getClockWise();
			down = face == Direction.UP ? right.getClockWise() : right.getCounterClockWise();
		}
		int dx = delta.getX() * right.getStepX() + delta.getY() * right.getStepY()
				+ delta.getZ() * right.getStepZ();
		int dy = delta.getX() * down.getStepX() + delta.getY() * down.getStepY()
				+ delta.getZ() * down.getStepZ();
		int columns = Math.abs(dx) + 1;
		int rows = Math.abs(dy) + 1;
		if (columns > MAX_SIDE || rows > MAX_SIDE) {
			player.sendSystemMessage(Component.translatable("transport.railmap.wall_too_large",
					String.valueOf(columns), String.valueOf(rows), String.valueOf(MAX_SIDE)));
			return InteractionResult.FAIL;
		}
		Screen returnParent = parent;
		active = false;
		first = null;
		face = null;
		minecraft.setScreen(new RailMapScreen(returnParent, new Wall(columns, rows)));
		return InteractionResult.FAIL;
	}
}
