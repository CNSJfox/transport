package dev.transport.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.PoweredRailBlock;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Minecart speed cap, slope handling and station-style braking. */
@Mixin(AbstractMinecart.class)
public abstract class MinecartSpeedLogMixin {
	/** Carts that had a rider on the previous tick, so a dismount can stop them. */
	private static final java.util.Set<Integer> RIDDEN = new java.util.HashSet<>();
	@Inject(method = "tick", at = @At("TAIL"))
	private void transport$tick(CallbackInfo ci) {
		AbstractMinecart cart = (AbstractMinecart) (Object) this;
		if (cart.level().isClientSide()) {
			return;
		}
		// 上坡保速：无论谁在开车（原版物理 / 本模组的轨道自动驾驶），被骑乘的矿车在坡上都补一个
		// 沿坡上升方向的最低速度。缺了这一步，长坡会把车扣速到 0，然后滑回来——"上坡上不去"。
		if (!cart.getPassengers().isEmpty() && onSlope(cart)) {
			climbAssist(cart);
		}
		if (dev.transport.TransportConfig.get().railFollow && !cart.getPassengers().isEmpty()) {
			// Rail-follow autopilot drives ridden carts itself; vanilla speed handling would fight it.
			return;
		}
		if ((dev.transport.TransportConfig.get().stopAtUnpoweredRail
				|| dev.transport.TransportConfig.get().railFollow)
				&& (cart.getFirstPassenger() != null || RIDDEN.contains(cart.getId()))) {
			var centre = stationCentre(cart);
			if (centre != null) {
				cart.setPos(centre.x, cart.getY(), centre.z);
				cart.setDeltaMovement(0.0, 0.0, 0.0);
				return;
			}
		}		if (cart.getPassengers().isEmpty()) {
			if (RIDDEN.remove(cart.getId())) {
				// The player just got out: park the cart on the nearest station rail and stop it.
				var station = nearestStationRail(cart, 6);
				if (station != null) {
					cart.setPos(station.getX() + 0.5, station.getY(), station.getZ() + 0.5);
				}
				cart.setDeltaMovement(0.0, 0.0, 0.0);
			}
			return;
		}
		RIDDEN.add(cart.getId());
		Vec3 v = cart.getDeltaMovement();
		double horizontal = Math.hypot(v.x, v.z);
		double rule = Math.max(1.0, Math.min(1000.0,
				dev.transport.TransportConfig.get().maxMinecartSpeed));
		double cap = 0.06 + (cart.isInWater() ? rule / 40.0 : rule / 20.0);
		boolean slope = onSlope(cart);
		boolean plainRail = isPlainRail(cart);
		if (plainRail && !slope && horizontal > 0.4) {
			// Plain rails always run at vanilla speed: brake as soon as the cart is on them.
			double scale = 0.4 / horizontal;
			cart.setDeltaMovement(v.x * scale, v.y, v.z * scale);
			v = cart.getDeltaMovement();
			horizontal = 0.4;
		}
		int hazard = slope ? 0 : hazardAhead(cart, v);
		if (hazard == 1 && horizontal > 0.4) {
			double scale = 0.4 / horizontal;
			cart.setDeltaMovement(v.x * scale, v.y, v.z * scale);
			v = cart.getDeltaMovement();
			horizontal = 0.4;
		}
		if (slope && horizontal < 0.4) {
			// Keep enough speed to stay on the incline, even from a dead stop.
			double dirX;
			double dirZ;
			if (horizontal > 0.01) {
				dirX = v.x / horizontal;
				dirZ = v.z / horizontal;
			} else {
				float yaw = cart.getYRot();
				dirX = -Math.sin(Math.toRadians(yaw));
				dirZ = Math.cos(Math.toRadians(yaw));
			}
			cart.setDeltaMovement(dirX * 0.4, 0.0, dirZ * 0.4);
			v = cart.getDeltaMovement();
			horizontal = 0.4;
		}
		if (!slope && hazard == 0 && isStraightRail(cart) && horizontal > 0.05 && horizontal < cap) {
			double len = Math.hypot(v.x, v.z);
			double extra = Math.min(1.2, cap - horizontal);
			cart.move(net.minecraft.world.entity.MoverType.SELF,
					new Vec3(v.x / len * extra, 0.0, v.z / len * extra));
			v = cart.getDeltaMovement();
			horizontal = Math.hypot(v.x, v.z);
		}
		if (horizontal > cap) {
			double scale = cap / horizontal;
			cart.setDeltaMovement(v.x * scale, v.y, v.z * scale);
			horizontal = cap;
		}
		if (cart.tickCount % 10 == 0) {
			var rider = cart.getFirstPassenger();
			if (rider instanceof net.minecraft.server.level.ServerPlayer player) {
				dev.transport.util.Localizer.actionBar(player,
						net.minecraft.network.chat.Component.translatable("transport.railline.hud_speed",
								String.format("%.1f", horizontal * 20.0)));
			}
		}
	}

	/**
	 * 上坡助力：沿坡道上升方向给一个最低<b>水平</b>速度。
	 *
	 * <p>关键：<b>不要</b>直接给纵向速度。给纵向速度会把车从轨道表面抬起来，重力再把它拉回去，
	 * 表现就是"冲上一格、慢慢掉回来、再冲一格"。斜轨的抬升必须由原版
	 * {@code moveAlongTrack} 根据轨道形状和水平速度换算，我们只保证水平速度够。
	 */
	private static void climbAssist(AbstractMinecart cart) {
		var state = transport$railState(cart);
		if (state == null || !(state.getBlock() instanceof BaseRailBlock rail)) {
			return;
		}
		RailShape shape = state.getValue(rail.getShapeProperty());
		int dx = 0;
		int dz = 0;
		switch (shape) {
			case ASCENDING_EAST -> dx = 1;
			case ASCENDING_WEST -> dx = -1;
			case ASCENDING_SOUTH -> dz = 1;
			case ASCENDING_NORTH -> dz = -1;
			default -> {
				return;
			}
		}
		Vec3 motion = cart.getDeltaMovement();
		double along = motion.x * dx + motion.z * dz;
		if (along < -0.02) {
			// 正在下坡：交给重力，不要把它顶回去。
			return;
		}
		double minimum = 0.28;
		if (along >= minimum) {
			return;
		}
		cart.setDeltaMovement(dx * minimum, motion.y, dz * minimum);
		cart.hurtMarked = true;
	}

	@Unique
	private static net.minecraft.world.level.block.state.BlockState transport$railState(AbstractMinecart cart) {
		var base = cart.blockPosition();
		for (int dy = 0; dy >= -2; dy--) {
			var state = cart.level().getBlockState(base.offset(0, dy, 0));
			if (state.getBlock() instanceof BaseRailBlock) {
				return state;
			}
		}
		return null;
	}

	private static boolean isCurveOrSlope(net.minecraft.world.level.block.state.BlockState state) {
		if (!(state.getBlock() instanceof BaseRailBlock rail)) {
			return false;
		}
		var shape = state.getValue(rail.getShapeProperty());
		return shape.isSlope() || shape == RailShape.NORTH_EAST || shape == RailShape.SOUTH_EAST
				|| shape == RailShape.SOUTH_WEST || shape == RailShape.NORTH_WEST;
	}

	/** Nearest unpowered powered rail, i.e. where a station stop is expected. */
	private static net.minecraft.core.BlockPos nearestStationRail(AbstractMinecart cart, int radius) {
		var base = cart.blockPosition();
		net.minecraft.core.BlockPos best = null;
		double bestDistance = Double.MAX_VALUE;
		for (var pos : net.minecraft.core.BlockPos.betweenClosed(
				base.offset(-radius, -2, -radius), base.offset(radius, 2, radius))) {
			var state = cart.level().getBlockState(pos);
			if (state.getBlock() instanceof PoweredRailBlock
					&& !state.getValue(PoweredRailBlock.POWERED) && !isCurveOrSlope(state)) {
				double distance = pos.distSqr(base);
				if (distance < bestDistance) {
					bestDistance = distance;
					best = pos.immutable();
				}
			}
		}
		return best;
	}

	/** Centre of the contiguous unpowered powered-rail run the cart stands on, or null. */
	private static Vec3 stationCentre(AbstractMinecart cart) {
		var base = cart.blockPosition();
		BlockPos railPos = null;
		for (int dy = 0; dy >= -2; dy--) {
			var pos = base.offset(0, dy, 0);
			if (cart.level().getBlockState(pos).getBlock() instanceof BaseRailBlock) {
				railPos = pos;
				break;
			}
		}
		if (railPos == null) {
			return null;
		}
		var state = cart.level().getBlockState(railPos);
		if (!(state.getBlock() instanceof PoweredRailBlock rail)
				|| state.getValue(PoweredRailBlock.POWERED)) {
			return null;
		}
		var shape = state.getValue(rail.getShapeProperty());
		int dx = shape == RailShape.EAST_WEST ? 1 : 0;
		int dz = shape == RailShape.NORTH_SOUTH ? 1 : 0;
		if (dx == 0 && dz == 0) {
			return new Vec3(railPos.getX() + 0.5, railPos.getY(), railPos.getZ() + 0.5);
		}
		BlockPos min = railPos;
		BlockPos max = railPos;
		for (int step = 1; step <= 64; step++) {
			var next = railPos.offset(dx * step, 0, dz * step);
			if (!sameStation(cart, next)) {
				break;
			}
			max = next;
		}
		for (int step = 1; step <= 64; step++) {
			var next = railPos.offset(-dx * step, 0, -dz * step);
			if (!sameStation(cart, next)) {
				break;
			}
			min = next;
		}
		double cx = (min.getX() + max.getX()) / 2.0 + 0.5;
		double cz = (min.getZ() + max.getZ()) / 2.0 + 0.5;
		return new Vec3(cx, railPos.getY(), cz);
	}

	private static boolean sameStation(AbstractMinecart cart, BlockPos pos) {
		var state = cart.level().getBlockState(pos);
		return state.getBlock() instanceof PoweredRailBlock rail
				&& !state.getValue(PoweredRailBlock.POWERED)
				&& (state.getValue(rail.getShapeProperty()) == RailShape.EAST_WEST
						|| state.getValue(rail.getShapeProperty()) == RailShape.NORTH_SOUTH);
	}

	private static boolean isStraightRail(AbstractMinecart cart) {
		var rail = transport$railState(cart);
		if (rail == null || !(rail.getBlock() instanceof BaseRailBlock base)) {
			return false;
		}
		var shape = rail.getValue(base.getShapeProperty());
		return shape == RailShape.NORTH_SOUTH || shape == RailShape.EAST_WEST;
	}

	private static boolean isPlainRail(AbstractMinecart cart) {
		var rail = transport$railState(cart);
		return rail != null && !(rail.getBlock() instanceof PoweredRailBlock);
	}

	private static boolean onSlope(AbstractMinecart cart) {
		var base = cart.blockPosition();
		for (int dy = 0; dy >= -2; dy--) {
			var state = cart.level().getBlockState(base.offset(0, dy, 0));
			if (state.getBlock() instanceof BaseRailBlock rail) {
				return state.getValue(rail.getShapeProperty()).isSlope();
			}
		}
		return false;
	}

	/** 0 clear, 1 slow (curve/slope/plain rail ahead). */
	private static int hazardAhead(AbstractMinecart cart, Vec3 motion) {
		double len = Math.hypot(motion.x, motion.z);
		if (len < 1.0E-4) {
			return 0;
		}
		double dx = motion.x / len;
		double dz = motion.z / len;
		int lookahead = Math.max(5, Math.min(40, (int) Math.ceil(len * 3.0)));
		var base = cart.blockPosition();
		for (int step = 1; step <= lookahead; step++) {
			var pos = base.offset((int) Math.round(dx * step), 0, (int) Math.round(dz * step));
			for (int dy = 0; dy >= -1; dy--) {
				var state = cart.level().getBlockState(pos.offset(0, dy, 0));
				if (state.getBlock() instanceof PoweredRailBlock poweredRail) {
					// Powered curves still need braking: a fast cart cannot follow them either.
					var poweredShape = state.getValue(poweredRail.getShapeProperty());
					boolean poweredCurve = poweredShape == RailShape.NORTH_EAST
							|| poweredShape == RailShape.SOUTH_EAST || poweredShape == RailShape.SOUTH_WEST
							|| poweredShape == RailShape.NORTH_WEST;
					if (poweredCurve || poweredShape.isSlope()) {
						return 1;
					}
					continue;
				}
				if (state.getBlock() instanceof BaseRailBlock rail) {
					var shape = state.getValue(rail.getShapeProperty());
					boolean curve = shape == RailShape.NORTH_EAST || shape == RailShape.SOUTH_EAST
							|| shape == RailShape.SOUTH_WEST || shape == RailShape.NORTH_WEST;
					if (curve || shape.isSlope() || step <= 2) {
						return 1;
					}
				}
			}
		}
		return 0;
	}
}
