package dev.transport.mixin;

import dev.transport.ship.AutopilotService;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * Makes a boat on autopilot <b>server-authoritative</b>.
 *
 * <p>Normally the rider's client simulates the boat and sends its position every tick; the server
 * blindly accepts it, which is why server-side steering used to snap back (measured: +2.5 blocks then
 * a jump back to the client's position). Dropping that one packet while autopilot is engaged lets
 * {@link dev.transport.ship.ServerSteering} move the hull for real - and that is what makes a
 * vanilla client usable, i.e. no client mod required.
 *
 * <p>Scoped as narrowly as possible: only boats, only while that specific player has autopilot
 * engaged. Releasing the helm (arrival, watchdog, /Transport stop) restores normal control instantly.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerMoveVehicleMixin {
	@Shadow
	public net.minecraft.server.level.ServerPlayer player;

	/** "moved too quickly" threshold (100.0): disabled while the config flag is on. */
	@ModifyConstant(method = "handleMoveVehicle", constant = @Constant(doubleValue = 100.0))
	private double transport$disableVehicleSpeedCheck(double original) {
		return dev.transport.TransportConfig.get().disableMovedTooQuickly ? 1.0E12 : original;
	}

	@Inject(method = "handleMoveVehicle", at = @At("HEAD"), cancellable = true)
	private void transport$ignoreWhileAutopilot(ServerboundMoveVehiclePacket packet, CallbackInfo ci) {
		if (player.getVehicle() instanceof AbstractBoat && AutopilotService.isEngaged(player)) {
			ci.cancel();
			return;
		}
		// The same fight happens on a happy ghast: the rider's client keeps reporting its own position and
		// yaw, so the air autopilot's corrections were being undone every tick - visible as the ghast
		// twitching in place. While a flight is active the server owns the ghast; landing ends the flight
		// and restores normal control.
		if (dev.transport.ship.AirNavigator.isFlying(player.getUUID())) {
			ci.cancel();
		}
	}
}
