package dev.transport.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;

/**
 * Replaces the minecart speed cap with the max_minecart_speed formula: 0.06 + value/20 blocks per tick
 * on land, 0.06 + value/40 in water. Unlike a pure clamp this also raises the limit the rail physics
 * accelerates towards, which is what makes the cart actually go faster.
 */
@Mixin(AbstractMinecart.class)
public abstract class MinecartCapMixin {
	/** Finds the rail the cart is actually standing on (block below counts too). */
	@Unique
	private static net.minecraft.world.level.block.state.BlockState transport$capRailState(
			AbstractMinecart cart) {
		var base = cart.blockPosition();
		for (int dy = 0; dy >= -2; dy--) {
			var state = cart.level().getBlockState(base.offset(0, dy, 0));
			if (state.getBlock() instanceof net.minecraft.world.level.block.BaseRailBlock) {
				return state;
			}
		}
		return null;
	}

	@ModifyReturnValue(method = "getMaxSpeed", at = @At("RETURN"))
	private double transport$cap(double original, ServerLevel level) {
		AbstractMinecart cart = (AbstractMinecart) (Object) this;
		// 没有被自动驾驶驱动的矿车（含漏斗矿车等）保持原版限速，不再统一放宽。
		if (!dev.transport.route.RailFollower.isDriven(cart.getId())) {
			return original;
		}
		var state = transport$capRailState(cart);
		if (state != null && state.getBlock() instanceof net.minecraft.world.level.block.BaseRailBlock rail) {
			var shape = state.getValue(rail.getShapeProperty());
			if (shape.isSlope()) {
				// Slopes must keep the vanilla cap or the cart cannot switch onto the incline.
				return original;
			}
			boolean curve = shape == net.minecraft.world.level.block.state.properties.RailShape.NORTH_EAST
					|| shape == net.minecraft.world.level.block.state.properties.RailShape.SOUTH_EAST
					|| shape == net.minecraft.world.level.block.state.properties.RailShape.SOUTH_WEST
					|| shape == net.minecraft.world.level.block.state.properties.RailShape.NORTH_WEST;
			if (curve) {
				return original * Math.max(1.0, Math.min(4.0,
						dev.transport.TransportConfig.get().curveSpeedFactor));
			}
		}
		double rule = Math.max(1.0, Math.min(1000.0,
				dev.transport.TransportConfig.get().maxMinecartSpeed));
		return 0.06 + (cart.isInWater() ? rule / 40.0 : rule / 20.0);
	}
}
