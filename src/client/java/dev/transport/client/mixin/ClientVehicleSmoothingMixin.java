package dev.transport.client.mixin;

import dev.transport.client.ClientConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Smooths server position updates for the ridden boat: instead of snapping to the packet position, move
 * a fraction of the way each update. Cosmetic only - the server stays authoritative.
 */
@Mixin(net.minecraft.client.multiplayer.ClientPacketListener.class)
public abstract class ClientVehicleSmoothingMixin {
	@Inject(method = "handleMoveVehicle", at = @At("HEAD"), cancellable = true)
	private void transport$smoothVehicle(ClientboundMoveVehiclePacket packet, CallbackInfo ci) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.player == null || !ClientConfig.get().smoothVehicle) {
			return;
		}
		if (!(minecraft.player.getRootVehicle() instanceof AbstractBoat boat)) {
			return;
		}
		Vec3 target = packet.position();
		Vec3 current = boat.position();
		double step = 0.34;
		boat.setPos(current.x + (target.x - current.x) * step,
				current.y + (target.y - current.y) * step,
				current.z + (target.z - current.z) * step);
		boat.setYRot(lerpAngle(boat.getYRot(), packet.yRot(), step));
		boat.setXRot((float) (boat.getXRot() + (packet.xRot() - boat.getXRot()) * step));
		ci.cancel();
	}

	private static float lerpAngle(float from, float to, double t) {
		float delta = ((to - from + 540.0F) % 360.0F) - 180.0F;
		return from + (float) (delta * t);
	}
}
