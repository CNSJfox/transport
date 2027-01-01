package dev.transport.mixin;

import dev.transport.TransportConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.OldMinecartBehavior;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps a fast cart from bleeding all its speed on an incline.
 *
 * <p>Where the deceleration comes from: in 26.1 the legacy cart physics live in
 * {@code OldMinecartBehavior#moveAlongTrack}. After each tick the game subtracts a <b>fixed</b> 0.05
 * blocks/tick from the horizontal speed for every block climbed, i.e. the loss is absolute, not a
 * percentage. Vanilla carts (cap 0.4) can afford that over a short hill; a cart running at 3x reaches a
 * long ramp with far more speed but loses the same 0.05 per block, so a ramp of about 18 blocks drains it
 * to zero and it rolls back - "the faster cart still stalls uphill".
 *
 * <p>This used to be "fixed" by raising the return value of {@code stepAlongTrack}. That method is an
 * empty stub returning {@code 0} in 26.1.2 (the whole movement was folded into {@code moveAlongTrack}),
 * so the old fix never ran. Here the entry speed of the tick is captured at HEAD and, when the cart has
 * actually climbed a slope block, the horizontal speed is lifted back to that entry value (capped by the
 * slope's own speed cap so curves still behave). Descending is untouched - gravity should accelerate.
 *
 * <p>Disabled entirely at multiplier {@code 1.0}, so vanilla carts behave exactly like vanilla.
 */
@Mixin(OldMinecartBehavior.class)
public abstract class OldMinecartClimbMixin {
	@Unique
	private double transport$entrySpeed;
	@Unique
	private double transport$entryY;
	@Unique
	private double transport$entryDirX;
	@Unique
	private double transport$entryDirZ;

	@Inject(method = "moveAlongTrack", at = @At("HEAD"))
	private void transport$captureEntry(ServerLevel level, CallbackInfo ci) {
		AbstractMinecart cart = ((MinecartBehaviorAccessor) this).transport$minecart();
		Vec3 motion = cart.getDeltaMovement();
		transport$entrySpeed = motion.horizontalDistance();
		transport$entryY = cart.getY();
		if (transport$entrySpeed > 1.0E-4) {
			transport$entryDirX = motion.x / transport$entrySpeed;
			transport$entryDirZ = motion.z / transport$entrySpeed;
		} else {
			transport$entryDirX = 0.0;
			transport$entryDirZ = 0.0;
		}
	}

	@Inject(method = "moveAlongTrack", at = @At("TAIL"))
	private void transport$keepUphillSpeed(ServerLevel level, CallbackInfo ci) {
		// 用配置里的矿车速度上限判断"是否开了加速"：maxMinecartSpeed 是格/秒，1.0 就是原版。
		// 这里曾经写死成 `double multiplier = 1.0;`，函数永远在下一行 return —— 整段保速逻辑是死代码，
		// 表现就是"加速矿车上坡上不去"（长坡按格扣速，扣到 0 就滑回去）。
		double rule = TransportConfig.get().maxMinecartSpeed;
		if (rule <= 1.0 || transport$entrySpeed < 0.05) {
			return;
		}
		AbstractMinecart cart = ((MinecartBehaviorAccessor) this).transport$minecart();
		if (cart.getY() <= transport$entryY + 1.0E-3) {
			// Not a climb tick (flat, falling, or blocked by a hard collision we must not mask).
			return;
		}
		BlockPos pos = cart.getCurrentBlockPosOrRailBelow();
		BlockState state = level.getBlockState(pos);
		if (!(state.getBlock() instanceof BaseRailBlock rail)) {
			return;
		}
		RailShape shape = state.getValue(rail.getShapeProperty());
		if (!shape.isSlope()) {
			return;
		}
		Vec3 motion = cart.getDeltaMovement();
		double now = motion.horizontalDistance();
		// Never exceed the cap the slope itself is allowed: entering curves/crests at 3x derails.
		double target = Math.min(transport$entrySpeed,
				((OldMinecartBehavior) (Object) this).getMaxSpeed(level));
		if (now >= target - 0.01) {
			return;
		}
		if (now < 1.0E-4) {
			// Fully stopped by the slope step: resume along the direction it came in with.
			cart.setDeltaMovement(transport$entryDirX * target, motion.y, transport$entryDirZ * target);
		} else {
			double scale = target / now;
			cart.setDeltaMovement(motion.x * scale, motion.y, motion.z * scale);
		}
		cart.hurtMarked = true;
	}
}
