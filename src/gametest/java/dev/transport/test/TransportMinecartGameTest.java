package dev.transport.test;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestClientLevelContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Minecart uphill regression: a supported 10-block ramp with a 3x cart.
 *
 * <p>What went wrong in 26.1: the legacy cart physics moved into {@code OldMinecartBehavior#moveAlongTrack}
 * and {@code stepAlongTrack} became an empty stub. The mod's old "keep speed uphill" mixin was hooked on
 * that stub, so it never ran. Vanilla then subtracts a fixed 0.05 blocks/tick of horizontal speed per
 * climbed block, which empties a long climb and makes the cart roll back - "the cart decelerates to 0
 * uphill". The 0.9 slope-speed cap made it worse: a cart entering at 0.9 clipped the rising block, dropped
 * onto the floor beside the track and stopped (measured end y=70.0 on a ramp that starts at y=70).
 *
 * <p>This test builds the ramp with a solid block under every rail (the old track floated its rails, which
 * is why even a vanilla cart failed there), gives the cart one push, and samples the horizontal speed while
 * it is on the incline. It must reach the crest and never fall below 0.2.
 */
public class TransportMinecartGameTest implements FabricClientGameTest {
	private static final int X = 340;
	private static final int BASE_Y = 70;
	private static final int START_Z = 201;
	private static final int RAMP_START_Z = 210;
	private static final int RAMP_BLOCKS = 10;

	@Override
	public void runTest(ClientGameTestContext context) {
		GameTestSupport.ensureSaveRoot(context);
		try (TestSingleplayerContext singleplayer = context.worldBuilder()
				.adjustSettings(state -> {
					state.setName("minecart-gametest");
					state.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
					state.setAllowCommands(true);
					state.setGenerateStructures(false);
				})
				.create()) {
			TestClientLevelContext level = singleplayer.getClientLevel();
			TestServerContext server = singleplayer.getServer();
			level.waitForChunksRender();

			// Cheap server-data check that rides along with this run: the airport defaults.
			GameTestSupport.checkAirportGeometry(context, server);

			buildRamp(server);
			runRamp(context, server);
			System.out.println("[cart-test] ALL MINECART CHECKS PASSED");
		}
	}

	/** Flat approach at y=70, ten ascending blocks with supports, flat crest at y=80. */
	private void buildRamp(TestServerContext server) {
		server.runCommand("forceload add 330 190 350 250");
		server.runCommand("fill 330 69 190 350 69 250 minecraft:stone");
		server.runCommand("fill " + X + " " + BASE_Y + " 200 " + X + " " + BASE_Y + " "
				+ RAMP_START_Z + " minecraft:rail");
		server.runCommand("setblock " + X + " " + BASE_Y + " 200 "
				+ "minecraft:powered_rail[powered=true,shape=north_south]");
		server.runCommand("setblock " + X + " " + BASE_Y + " 201 "
				+ "minecraft:powered_rail[powered=true,shape=north_south]");
		server.runCommand("setblock " + X + " 69 200 minecraft:redstone_block");
		server.runCommand("setblock " + X + " 69 201 minecraft:redstone_block");
		for (int i = 1; i <= RAMP_BLOCKS; i++) {
			int railY = BASE_Y + i - 1;
			int z = RAMP_START_Z + i;
			server.runCommand("setblock " + X + " " + railY + " " + z
					+ " minecraft:rail[shape=ascending_south]");
			// Solid support directly under the rail: floating rails made the old test unrideable.
			server.runCommand("setblock " + X + " " + (railY - 1) + " " + z + " minecraft:stone");
		}
		int crestY = BASE_Y + RAMP_BLOCKS;
		int crestStart = RAMP_START_Z + RAMP_BLOCKS + 1;
		server.runCommand("fill " + X + " " + crestY + " " + crestStart + " " + X + " " + crestY + " "
				+ (crestStart + 5) + " minecraft:rail");
		server.runCommand("fill " + X + " " + (crestY - 1) + " " + crestStart + " " + X + " "
				+ (crestY - 1) + " " + (crestStart + 5) + " minecraft:stone");
	}

	private void runRamp(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("Transport minecart 3");
		server.runCommand("kill @e[type=minecraft:minecart]");
		server.runCommand("summon minecraft:minecart " + X + ".5 " + BASE_Y + ".1 " + START_Z + ".5");
		// The command queue is asynchronous; wait until the entity is actually there before pushing it.
		boolean spawned = false;
		for (int i = 0; i < 40; i++) {
			context.waitTicks(2);
			if (cartCount(server) > 0) {
				spawned = true;
				break;
			}
		}
		if (!spawned) {
			throw new AssertionError("minecart never spawned");
		}
		pushCart(server, 0.0, 0.0, 0.9);

		double minClimbSpeed = Double.MAX_VALUE;
		Vec3 end = Vec3.ZERO;
		boolean reachedCrest = false;
		for (int step = 0; step < 160; step++) {
			context.waitTicks(2);
			Vec3 pos = cartPos(server);
			double speed = cartSpeed(server);
			end = pos;
			if (pos.y > BASE_Y + 1.0 && pos.y < BASE_Y + RAMP_BLOCKS - 0.5) {
				minClimbSpeed = Math.min(minClimbSpeed, speed);
			}
			if (pos.y >= BASE_Y + RAMP_BLOCKS && pos.z >= RAMP_START_Z + RAMP_BLOCKS + 1) {
				reachedCrest = true;
				break;
			}
		}
		System.out.println("[cart-test] ramp min speed=" + minClimbSpeed + " reachedCrest=" + reachedCrest
				+ " end=" + end);
		server.runCommand("Transport minecart 1");
		if (!reachedCrest) {
			throw new AssertionError("3x cart did not reach the crest, end=" + end
					+ " minClimbSpeed=" + minClimbSpeed);
		}
		if (minClimbSpeed < 0.20) {
			throw new AssertionError("3x cart decayed to " + minClimbSpeed + " on the ramp");
		}
	}

	/** Gives the only cart one push; after that vanilla physics owns it. */
	private void pushCart(TestServerContext server, double dx, double dy, double dz) {
		int found = server.computeOnServer(srv -> {
			int count = 0;
			var carts = srv.overworld().getEntities(EntityType.MINECART,
					new AABB(X - 8, 40, 190, X + 8, 120, 260), entity -> true);
			System.out.println("[cart-test] carts near ramp: " + carts.size());
			for (var cart : carts) {
				System.out.println("[cart-test] cart at " + cart.position() + " motion "
						+ cart.getDeltaMovement());
				if (cart instanceof AbstractMinecart minecart) {
					minecart.setDeltaMovement(dx, dy, dz);
					minecart.hurtMarked = true;
					count++;
				}
			}
			return count;
		});
		System.out.println("[cart-test] pushed " + found + " cart(s)");
	}

	private int cartCount(TestServerContext server) {
		return server.computeOnServer(srv -> srv.overworld()
				.getEntities(EntityType.MINECART, new AABB(X - 8, 40, 190, X + 8, 120, 260), e -> true)
				.size());
	}

	private Vec3 cartPos(TestServerContext server) {
		return server.computeOnServer(srv -> srv.overworld()
				.getEntities(EntityType.MINECART, new AABB(X - 8, 40, 190, X + 8, 120, 260), e -> true)
				.stream().findFirst().map(entity -> entity.position()).orElse(Vec3.ZERO));
	}

	private double cartSpeed(TestServerContext server) {
		return server.computeOnServer(srv -> srv.overworld()
				.getEntities(EntityType.MINECART, new AABB(X - 8, 40, 190, X + 8, 120, 260), e -> true)
				.stream().findFirst().map(e -> e.getDeltaMovement().horizontalDistance()).orElse(0.0));
	}
}
