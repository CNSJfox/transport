package dev.transport.mixin;

import dev.transport.ship.ShipTracker;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Boat state sampler.
 *
 * <p>Injection point: {@code AbstractBoat#tick()V}, at TAIL. TAIL (not HEAD) matters: we want the
 * position and {@code status} <i>after</i> vanilla (or any other mod's) movement code ran this tick,
 * otherwise every measurement lags one tick and a fast boat's predicted path is wrong.
 *
 * <p>Cost per boat tick: one instanceof, one map lookup, a handful of doubles. All the expensive
 * work (port containment, chunk planning) is deferred - see {@link ShipTracker}.
 *
 * <p>If another mod cancels/overwrites {@code tick()}, the TAIL inject simply does not fire for that
 * boat and all features degrade to "no guidance / no preloading" instead of crashing.
 */
@Mixin(AbstractBoat.class)
public abstract class AbstractBoatMixin {
	@Inject(method = "tick", at = @At("TAIL"))
	private void harbor$sampleBoat(CallbackInfo info) {
		ShipTracker.onBoatTick((AbstractBoat) (Object) this);
	}
}
