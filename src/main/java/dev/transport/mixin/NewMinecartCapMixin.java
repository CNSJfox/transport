package dev.transport.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.vehicle.minecart.NewMinecartBehavior;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Raises the speed cap the modern rail physics actually reads. */
@Mixin(NewMinecartBehavior.class)
public abstract class NewMinecartCapMixin {
	@ModifyReturnValue(method = "getMaxSpeed", at = @At("RETURN"))
	private double transport$cap(double original, ServerLevel level) {
		AbstractMinecart cart = ((MinecartBehaviorAccessor) this).transport$minecart();
		return dev.transport.util.MinecartCap.values(cart, original);
	}
}
