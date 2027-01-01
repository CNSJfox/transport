package dev.transport.mixin;

import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.MinecartBehavior;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Reads the cart out of its behaviour.
 *
 * <p>Needed because {@code minecart} is a protected field of the abstract {@link MinecartBehavior}:
 * {@code @Shadow} only sees fields declared in the mixin's own target, so the subclass mixin cannot
 * shadow it. An accessor on the superclass can, and any {@code NewMinecartBehavior} instance
 * implements the generated getter.
 */
@Mixin(MinecartBehavior.class)
public interface MinecartBehaviorAccessor {
	@Accessor("minecart")
	AbstractMinecart transport$minecart();
}
