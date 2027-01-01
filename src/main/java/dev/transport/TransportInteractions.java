package dev.transport;

import dev.transport.port.Port;
import dev.transport.port.PortManager;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

import java.util.Optional;

/**
 * The only physical entry point into the harbour UI: right-click a sign standing inside a harbour.
 *
 * <p>There is deliberately no custom block any more. Ports are defined by commands and fixed
 * coordinates, so a bespoke block would be decoration that has to be kept in sync by hand - a sign
 * (which players build anyway) carries the same "click here" meaning for free.
 */
public final class TransportInteractions {
	private TransportInteractions() {
	}

	public static InteractionResult onUseBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
		if (hand != InteractionHand.MAIN_HAND) {
			return InteractionResult.PASS;
		}
		BlockPos pos = hit.getBlockPos();
		BlockState state = level.getBlockState(pos);
		if (!(state.getBlock() instanceof SignBlock)) {
			return InteractionResult.PASS;
		}
		if (level.isClientSide() || !(player instanceof ServerPlayer serverPlayer)
				|| !(level instanceof ServerLevel serverLevel)) {
			return InteractionResult.PASS;
		}
		Optional<Port> port = PortManager.portAt(serverLevel, player.position());
		if (port.isEmpty()) {
			return InteractionResult.PASS;
		}
		PortManager.showDockMenu(serverPlayer, port.get());
		return InteractionResult.SUCCESS;
	}

	public static void register() {
		UseBlockCallback.EVENT.register(TransportInteractions::onUseBlock);
	}
}
