package dev.transport.util;

import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;

/** Shared minecart speed-cap formula (kept out of the mixin package on purpose). */
public final class MinecartCap {
	private MinecartCap() {
	}

	public static double values(AbstractMinecart cart, double original) {
		// 没有被自动驾驶驱动的矿车（包括漏斗矿车等）一律走原版限速（约 8 格/秒）。
		if (!dev.transport.route.RailFollower.isDriven(cart.getId())) {
			return original;
		}
		var state = cart.level().getBlockState(cart.blockPosition());
		if (state.getBlock() instanceof net.minecraft.world.level.block.BaseRailBlock rail) {
			var shape = state.getValue(rail.getShapeProperty());
			if (shape.isSlope()) {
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
