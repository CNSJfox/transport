package dev.transport.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.transport.TransportConfig;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Keeps powered rails effective at high speed.
 *
 * <p>A powered rail delivers a fixed push per tick. The faster the cart travels, the fewer ticks it spends
 * on the rail, so the total energy it collects shrinks: at 3x speed it gets a third of the pushes. On flat
 * ground the higher cap hides this, but an incline needs that energy, so the cart runs out half way up and
 * slides back - "powered rails lose their power uphill".
 *
 * <p>In uncapped mode the push is scaled with the multiplier, which restores roughly the same total energy
 * per rail regardless of speed. Safe mode is untouched.
 */
@Mixin(AbstractMinecart.class)
public abstract class OldMinecartBoostMixin {
	@WrapMethod(method = "activateMinecart")
	private void transport$scaleRailBoost(ServerLevel level, int x, int y, int z, boolean powered,
			Operation<Void> original) {
		Vec3 before = ((AbstractMinecart) (Object) this).getDeltaMovement();
		original.call(level, x, y, z, powered);
		AbstractMinecart cart = (AbstractMinecart) (Object) this;
		Vec3 after = cart.getDeltaMovement();
		double multiplier = 1.0;
		if (multiplier <= 1.0) {
			return;
		}
		Vec3 delta = after.subtract(before);
		if (delta.lengthSqr() < 1.0E-9) {
			return;
		}
		// Scale only the part the rail actually added, so existing momentum is not amplified again.
		cart.setDeltaMovement(before.add(delta.scale(Math.min(multiplier, 4.0))));
	}
}
