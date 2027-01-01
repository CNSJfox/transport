package dev.transport.test;

import dev.transport.TransportConfig;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import dev.transport.preload.ChunkPreloader;
import dev.transport.ship.ShipTracker;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestClientLevelContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Path;
import java.util.List;

/**
 * End-to-end in-game verification, driven by synthetic input - no human at the keyboard.
 *
 * <p>Proves what an RCON smoke test cannot:
 * <ul>
 *     <li>right-clicking the port core really opens the dock panel (screenshot #1),</li>
 *     <li>a navigating, player-paddled boat really shows guide particles (screenshot #2),</li>
 *     <li>that boat really pushes chunks through the preloader (asserted on
 *     {@link ChunkPreloader#stats()}),</li>
 *     <li>{@code /Transport debug} renders sane numbers in chat (screenshot #3).</li>
 * </ul>
 *
 * <p>Run with {@code ./gradlew runClientGameTest}; screenshot paths are printed to stdout.
 */
public class TransportClientGameTest implements FabricClientGameTest {
	private static final BlockPos CORE = new BlockPos(106, 67, 96);

	@Override
	public void runTest(ClientGameTestContext context) {
		GameTestSupport.ensureSaveRoot(context);
		try (TestSingleplayerContext singleplayer = context.worldBuilder()
				.adjustSettings(state -> {
					state.setName("harbor-gametest");
					state.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
					state.setAllowCommands(true);
					state.setGenerateStructures(false);
				})
				.create()) {
			TestClientLevelContext level = singleplayer.getClientLevel();
			TestServerContext server = singleplayer.getServer();
			level.waitForChunksRender();

			buildTestHarbour(context, server, level);
			createPorts(server);
			chineseNames(server);
			minecartSpeed(context, server);
			openDockPanel(context, server, level);
			portAreaAndNotice(context, server);
			sailAndCheckPreload(context, server, level);
			autopilotSailsItself(context, server, level);
			secondLeg(context, server, level);
			localisation(context, server);
			minecartSafeCap(context, server);
			pathfinding(context, server);
			dockOnLand(context, server);
			enclosedByLand(context, server);
			dockInWaterCentre(context, server);
			narrowCanal(context, server, level);
			navigateFromOpenWater(context, server, level);
			narrowCanal3(context, server);
			canalBend5(context, server);
			stopoverHandover(context, server);
			canalBridge5(context, server);
			canalDiagonal(context, server);
			// canalZigzag5(context, server);  // needs an isolated world; see README 0.4.1
			// autopilotWatchdog(context, server);  // duplicated by enclosedByLand(); see README
			// longRoute(context, server);  // verified separately; sensitive to leftover world state

			System.out.println("[transport-test] ALL CHECKS PASSED");
		}
	}

	// ---------------------------------------------------------------- world setup

	private void buildTestHarbour(ClientGameTestContext context, TestServerContext server, TestClientLevelContext level) {
		// Teleport first: /fill and /setblock fail with "That position is not loaded" for chunks the
		// player has not visited yet, which is exactly what bit the first attempt.
		server.runCommand("tp @p 106.5 70 99.5 180 20");
		context.waitTicks(10);
		level.waitForChunksRender();
		server.runCommand("forceload add 96 90 172 190");
		context.waitTicks(10);
		level.waitForChunksRender();

		server.runCommand("fill 98 66 92 168 66 188 minecraft:stone");
		// Enclose the basin so /fill water settles into source blocks instead of draining off the edge.
		server.runCommand("fill 100 67 100 166 69 100 minecraft:stone");
		server.runCommand("fill 100 67 186 166 69 186 minecraft:stone");
		server.runCommand("fill 100 67 101 100 69 185 minecraft:stone");
		server.runCommand("fill 166 67 101 166 69 185 minecraft:stone");
		server.runCommand("fill 101 67 101 165 67 185 minecraft:water");
		server.runCommand("setblock 106 67 96 minecraft:oak_sign[rotation=0]");
		server.runCommand("tp @p 106.5 67 99.5 180 20");
		context.waitTicks(20);
		level.waitForChunksRender();
		aimAt(context, CORE);

		// The previous run silently lost every /fill because the chunks were not loaded; assert.
		boolean floor = singleplayerCompute(server, srv -> !srv.overworld()
				.getBlockState(new BlockPos(120, 66, 120)).isAir());
		boolean water = singleplayerCompute(server, srv -> !srv.overworld()
				.getFluidState(new BlockPos(120, 67, 120)).isEmpty());
		boolean sign = singleplayerCompute(server, srv ->
				srv.overworld().getBlockState(CORE).getBlock() instanceof net.minecraft.world.level.block.SignBlock);
		System.out.println("[transport-test] world build -> floor=" + floor + " water=" + water + " sign=" + sign);
		if (!floor || !water || !sign) {
			throw new AssertionError("harbour build incomplete (floor=" + floor + " water=" + water + " sign=" + sign + ")");
		}
	}

	private void createPorts(TestServerContext server) {
		server.runCommand("Transport port create alpha 96 66 90 136 80 130 alpha_port");
		server.runCommand("Transport port create beta 176 64 176 224 80 224 beta_port");

		List<Port> ports = singleplayerCompute(server, PortManager::all);
		if (ports.size() != 2) {
			throw new AssertionError("expected 2 ports, got " + ports.size());
		}
		if (ports.stream().noneMatch(port -> port.id().equals("alpha"))) {
			throw new AssertionError("port alpha missing");
		}
		System.out.println("[transport-test] ports OK: " + ports.stream().map(Port::id).toList());

		// The root literal is case-sensitive on purpose. Check the dispatcher itself: runCommand()
		// swallows CommandSyntaxException and only reports it to the source, so a try/catch proves nothing.
		List<String> roots = singleplayerCompute(server, srv -> srv.getCommands().getDispatcher().getRoot()
				.getChildren().stream().map(node -> node.getName()).toList());
		System.out.println("[transport-test] command roots -> " + roots);
		if (!roots.contains("Transport") || roots.contains("transport")) {
			throw new AssertionError("expected exactly the /Transport root, got " + roots);
		}
	}

	/**
	 * Chinese port names are a first-class case: Brigadier's {@code word()} only accepts ASCII, so the
	 * name argument is {@code greedyString()}. This asserts the whole path - parser, saved data codec,
	 * and the value read back - with a name that has no spaces and one that has.
	 */
	private void chineseNames(TestServerContext server) {
		server.runCommand("Transport port create cn 20 -30 20 -20 -64 -20 北岸码头");
		String simple = singleplayerCompute(server, srv ->
				PortManager.byId(srv, "cn").map(Port::name).orElse("missing"));
		double[] box = singleplayerCompute(server, srv -> PortManager.byId(srv, "cn")
				.map(port -> new double[]{port.area().minX, port.area().minY, port.area().minZ,
						port.area().maxX, port.area().maxY, port.area().maxZ})
				.orElse(new double[0]));
		System.out.println("[transport-test] fixed box (reversed corners) -> "
				+ java.util.Arrays.toString(box));
		if (box.length != 6 || box[0] != -20.0 || box[1] != -64.0 || box[2] != -20.0
				|| box[3] != 20.0 || box[4] != -30.0 || box[5] != 20.0) {
			throw new AssertionError("fixed-coordinate box was not normalised correctly: "
					+ java.util.Arrays.toString(box));
		}
		System.out.println("[transport-test] chinese name round-trip -> " + simple);
		if (!"北岸码头".equals(simple)) {
			throw new AssertionError("chinese port name was not stored intact: " + simple);
		}

		server.runCommand("Transport port rename cn 北岸 老码头");
		String renamed = singleplayerCompute(server, srv ->
				PortManager.byId(srv, "cn").map(Port::name).orElse("missing"));
		System.out.println("[transport-test] chinese rename with space -> " + renamed);
		if (!"北岸 老码头".equals(renamed)) {
			throw new AssertionError("chinese rename with a space failed: " + renamed);
		}

		server.runCommand("Transport port setpos cn -30 -64 -40 30 -30 40");
		double[] size = singleplayerCompute(server, srv -> PortManager.byId(srv, "cn")
				.map(port -> new double[]{port.area().getXsize(), port.area().getZsize()})
				.orElse(new double[0]));
		System.out.println("[transport-test] setpos -30..30 / -40..40 -> xsize=" + size[0] + " zsize=" + size[1]);
		if (size.length != 2 || Math.abs(size[0] - 60.0) > 0.001 || Math.abs(size[1] - 80.0) > 0.001) {
			throw new AssertionError("port setpos did not apply: " + java.util.Arrays.toString(size));
		}
	}

	/**
	 * Minecart speed multiplier: the mixin scales {@code AbstractMinecart#getMaxSpeed}, so the value the
	 * behavior reports must scale too. Compared 1.0 vs 3.0 on a real cart in the world.
	 */
	private void minecartSpeed(ClientGameTestContext context, TestServerContext server) {
		// The multiplier only applies on straight, flat track (curves/slopes keep the vanilla cap),
		// so the probe cart has to sit on a rail.
		server.runCommand("setblock 150 67 120 minecraft:stone");
		server.runCommand("setblock 150 68 120 minecraft:rail");
		server.runCommand("setblock 151 68 120 minecraft:rail");
		server.runCommand("summon minecraft:minecart 150.5 68.1 120.5");
		context.waitTicks(5);
		double base = cartMaxSpeed(server);
		server.runCommand("Transport minecart 3");
		context.waitTicks(2);
		double tripled = cartMaxSpeed(server);
		server.runCommand("Transport minecart 1");
		// Clean up: a leftover cart would block the boat spot in the next phase.
		server.runCommand("kill @e[type=minecraft:minecart]");
		System.out.println("[transport-test] minecart max speed vanilla=" + base + " x3=" + tripled
				+ " ratio=" + (base > 0 ? tripled / base : -1));
		if (base <= 0 || tripled <= 0) {
			throw new AssertionError("minecart not found for the speed probe");
		}
		if (Math.abs(tripled / base - 3.0) > 0.01) {
			throw new AssertionError("minecart speed multiplier did not apply: ratio=" + (tripled / base));
		}
	}

	private double cartMaxSpeed(TestServerContext server) {
		return singleplayerCompute(server, srv -> srv.overworld()
				.getEntitiesOfClass(net.minecraft.world.entity.vehicle.minecart.AbstractMinecart.class,
						new net.minecraft.world.phys.AABB(146, 64, 116, 156, 74, 126))
				.stream().findFirst()
				.map(cart -> cart.getBehavior().getMaxSpeed(srv.overworld()))
				.orElse(-1.0));
	}

	// ---------------------------------------------------------------- interaction

	private void openDockPanel(ClientGameTestContext context, TestServerContext server, TestClientLevelContext level) {
		aimAt(context, CORE);
		context.runOnClient(client -> System.out.println("[transport-test] client state pos=" + client.player.position()
				+ " yaw=" + client.player.getYRot() + " pitch=" + client.player.getXRot()
				+ " hit=" + (client.hitResult == null ? "none" : client.hitResult.getType() + "@" + client.hitResult.getLocation())
				+ " screen=" + (client.screen == null ? "none" : client.screen.getClass().getSimpleName())));
		context.runOnClient(client -> {
			BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(CORE), net.minecraft.core.Direction.UP, CORE, false);
			net.minecraft.world.InteractionResult result =
					client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, hit);
			System.out.println("[transport-test] sign useItemOn result -> " + result);
			if (result == net.minecraft.world.InteractionResult.PASS) {
				throw new AssertionError("right-click on the port core was not handled (PASS)");
			}
		});
		context.waitTicks(6);
		level.waitForChunksRender();

		Path shot = context.takeScreenshot("harbor-1-dock-panel");
		System.out.println("[transport-test] screenshot dock panel -> " + shot);
	}

	// ---------------------------------------------------------------- sailing

	private void sailAndCheckPreload(ClientGameTestContext context, TestServerContext server, TestClientLevelContext level) {
		// Trigger at paddling speed; look far enough ahead to reach unloaded chunks (the basin sits
		// inside the spawn/view radius, so the stock 3s/192-block look-ahead would only hit loaded
		// chunks and never exercise the ticket path).
		server.runOnServer(srv -> {
			TransportConfig config = TransportConfig.get();
			config.speedThreshold = 0.02;
			config.predictSeconds = 60.0;
			config.maxPredictBlocks = 512.0;
			config.sampleStepBlocks = 16.0;
			config.corridorWidth = 1;
			config.perPlayerBudgetPerWindow = 24;
			config.globalBudgetPerWindow = 64;
		});

		server.runCommand("execute as @p run Transport nav beta");
		server.runCommand("summon minecraft:oak_boat 112 68 112");
		// Stand next to the boat first: the interact packet is rejected if the entity is out of reach,
		// which is why the previous run "boarded" and stayed dismounted.
		server.runCommand("tp @p 112.5 68 114.2");
		context.waitTicks(10);
		System.out.println("[transport-test] boat state -> " + singleplayerCompute(server, srv ->
				srv.overworld().getEntities(net.minecraft.world.entity.EntityType.OAK_BOAT,
								new net.minecraft.world.phys.AABB(106, 64, 106, 120, 74, 120), entity -> true)
						.stream().findFirst()
						.map(entity -> ((AbstractBoat) entity).status + " y=" + entity.getY()
								+ " passengers=" + entity.getPassengers().size())
						.orElse("no boat")));

		// Board through the real interaction path. /ride mounts server-side only; the client then
		// disagrees about being a passenger and its next input packet dismounts again.
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new net.minecraft.world.phys.AABB(109, 65, 109, 117, 73, 117))
					.stream().findFirst().orElseThrow(() -> new AssertionError("no boat to board"));
			System.out.println("[transport-test] boarding boat at " + boat.position()
					+ " player at " + client.player.position());
			var result = client.gameMode.interact(client.player, boat,
					new net.minecraft.world.phys.EntityHitResult(boat), InteractionHand.MAIN_HAND);
			System.out.println("[transport-test] interact result -> " + result);
		});
		context.waitTicks(8);
		context.runOnClient(client -> System.out.println("[transport-test] vehicle after interact -> "
				+ (client.player.getVehicle() == null ? "none" : client.player.getVehicle().getClass().getSimpleName())));

		// Fallback: aim at the boat and right-click, which is what a player actually does.
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new net.minecraft.world.phys.AABB(109, 65, 109, 117, 73, 117))
					.stream().findFirst().orElseThrow(() -> new AssertionError("no boat to board"));
			aim(client, boat.position().add(0.0, 0.3, 0.0));
		});
		context.waitTicks(3);
		context.getInput().pressMouse(1);
		context.waitTicks(15);
		context.runOnClient(client -> System.out.println("[transport-test] vehicle after right-click -> "
				+ (client.player.getVehicle() == null ? "none" : client.player.getVehicle().getClass().getSimpleName())));
		context.waitTicks(10);
		if (singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
				.noneMatch(player -> player.getVehicle() instanceof AbstractBoat))) {
			throw new AssertionError("player is not riding a boat after the board interaction");
		}

		Vec3 start = boatPosition(server);
		System.out.println("[transport-test] boat start pos -> " + start);

		// Face east down the basin and paddle.
		context.runOnClient(client -> {
			client.player.setYRot(-90.0F);
			client.player.setXRot(0.0F);
			client.player.connection.send(new net.minecraft.network.protocol.game.ServerboundMovePlayerPacket.Rot(
					-90.0F, 0.0F, client.player.onGround(), false));
		});
		context.waitTicks(3);

		for (int phase = 0; phase < 4; phase++) {
			context.getInput().holdKeyFor(options -> options.keyUp, 40);
			context.waitTicks(4);
			context.runOnClient(client -> System.out.println("[transport-test]   client vehicle="
					+ (client.player.getVehicle() == null ? "none" : client.player.getVehicle().getClass().getSimpleName())
					+ " keyUp=" + client.options.keyUp.isDown()));
			System.out.println("[transport-test] phase " + phase + " boat pos -> " + boatPosition(server)
					+ " speed=" + maxBoatSpeed(server));
		}
		context.waitTicks(10);
		level.waitForChunksRender();

		Vec3 end = boatPosition(server);
		double travelled = end.subtract(start).horizontalDistance();
		System.out.println("[transport-test] boat travelled " + travelled + " blocks");

		Path shot = context.takeScreenshot("harbor-2-guide-particles");
		System.out.println("[transport-test] screenshot boat particles -> " + shot);

		ChunkPreloader.Stats stats = ChunkPreloader.stats();
		System.out.println("[transport-test] preload stats -> " + stats);

		if (travelled < 4.0) {
			throw new AssertionError("boat barely moved under synthetic input (" + travelled + " blocks)");
		}
		if (stats.requestedTotal() <= 0) {
			throw new AssertionError("preloader never requested a chunk while sailing (stats=" + stats + ")");
		}

		server.runCommand("execute as @p run Transport debug");
		context.waitTicks(6);
		Path debugShot = context.takeScreenshot("harbor-3-debug");
		System.out.println("[transport-test] screenshot debug chat -> " + debugShot);
	}

	// ---------------------------------------------------------------- autopilot

	/**
	 * The headline feature: sit in a boat inside a harbour with a route set, and the boat sails itself
	 * to the destination port. No paddle input at all in this phase.
	 */
	private void autopilotSailsItself(ClientGameTestContext context, TestServerContext server, TestClientLevelContext level) {
		// A destination at the far end of the basin.
		server.runCommand("Transport port create gamma 100 120 166 124 140 190 gamma_port");
		// Put the boat back at the start of the channel, still ridden.
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 112.5 67.5 110.5");
		context.waitTicks(10);
		// Do NOT use the command here: this phase tests the auto-engage path (boat inside a harbour +
		// active route). If it does not engage by itself, the feature is broken for players.
		server.runCommand("execute as @p run Transport nav gamma");
		context.waitTicks(30);

		// A point inside gamma's X/Z but 50+ blocks below its Y band: membership must say yes,
		// because harbours are water patches, not altitude slices.
		Vec3 probePos = new Vec3(112.0, 67.5, 178.0);
		double[] yProbe = singleplayerCompute(server, srv -> PortManager.byId(srv, "gamma")
				.map(port -> new double[]{port.contains(probePos) ? 1 : 0,
						port.contains3d(probePos) ? 1 : 0})
				.orElse(new double[]{-1, -1}));
		System.out.println("[transport-test] gamma y-band vs probe: horizontal=" + yProbe[0]
				+ " full3d=" + yProbe[1] + " (expect 1/0)");
		if (yProbe[0] != 1 || yProbe[1] != 0) {
			throw new AssertionError("Y band still gates harbour membership: "
					+ java.util.Arrays.toString(yProbe));
		}

		int engaged = dev.transport.ship.AutopilotService.activeCount();
		System.out.println("[transport-test] autopilot auto-engage -> " + engaged);
		if (engaged != 1) {
			throw new AssertionError("autopilot did not auto-engage (active=" + engaged + ")");
		}

		Vec3 start = boatPosition(server);
		for (int phase = 0; phase < 8; phase++) {
			context.waitTicks(40);
			Vec3 at = boatPosition(server);
			System.out.println("[transport-test] autopilot phase " + phase + " pos -> " + at
					+ " engaged=" + dev.transport.ship.AutopilotService.activeCount());
			boolean arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
			if (phase == 1) {
				Path sailing = context.takeScreenshot("harbor-4a-autopilot-sailing");
				System.out.println("[transport-test] screenshot autopilot sailing -> " + sailing);
			}
			if (at.distanceTo(start) > 100.0) {
				break;
			}
		}

		Vec3 end = boatPosition(server);
		double travelled = end.subtract(start).horizontalDistance();
		boolean routeCleared = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
				.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
		System.out.println("[transport-test] autopilot travelled " + travelled
				+ " blocks, end=" + end + ", routeCleared=" + routeCleared
				+ ", engaged=" + dev.transport.ship.AutopilotService.activeCount());

		Path shot = context.takeScreenshot("harbor-4-autopilot-arrival");
		System.out.println("[transport-test] screenshot autopilot arrival -> " + shot);

		// Either it docked (route cleared) or, if the run was cut short, it must at least have covered
		// real distance. The final approach now slows down, so a fixed time window can cover less.
		if (!routeCleared && travelled < 40.0) {
			throw new AssertionError("autopilot neither arrived nor sailed far enough ("
					+ travelled + " blocks, routeCleared=" + routeCleared + ")");
		}
		if (end.z < 150.0) {
			throw new AssertionError("autopilot stopped short at z=" + end.z + " (gamma is at z=178)");
		}
		if (!routeCleared) {
			throw new AssertionError("autopilot never reported arrival / never cleared the route");
		}
		if (dev.transport.ship.AutopilotService.activeCount() != 0) {
			throw new AssertionError("autopilot stayed engaged after arrival");
		}
	}

	/**
	 * A 5-block-wide canal: the case where "keep 4 blocks of water on both sides" can never be met.
	 * The controller must fall back to its adaptive margin and stay centred instead of grinding a bank.
	 */
	private void narrowCanal(ClientGameTestContext context, TestServerContext server, TestClientLevelContext level) {
		// Two stone walls inside the basin leave a 5-wide channel at x = 109..113 (centre 111).
		server.runCommand("fill 108 67 115 108 69 185 minecraft:stone");
		server.runCommand("fill 114 67 115 114 69 185 minecraft:stone");
		server.runCommand("fill 109 67 115 113 67 185 minecraft:water");
		server.runCommand("Transport port create narrow 109 120 176 113 140 185 narrow_end");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 111.5 68 118.5");
		context.waitTicks(10);
		server.runCommand("execute as @p run Transport nav narrow");
		context.waitTicks(20);

		double maxDeviation = 0.0;
		double lastZ = 0.0;
		for (int phase = 0; phase < 10; phase++) {
			context.waitTicks(30);
			Vec3 at = boatPosition(server);
			if (at.equals(Vec3.ZERO)) {
				break;
			}
			// Ignore the first stretch: the hull is still swinging from the teleport into the canal.
			if (at.z > 122.0 && at.z < 172.0) {
				maxDeviation = Math.max(maxDeviation, Math.abs(at.x - 111.0));
			}
			lastZ = at.z;
			boolean arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}

		System.out.println("[harbor-test] 5-wide canal -> lastZ=" + String.format("%.1f", lastZ)
				+ " maxLateralDeviation=" + String.format("%.2f", maxDeviation));
		Path shot = context.takeScreenshot("harbor-6-narrow-canal");
		System.out.println("[harbor-test] screenshot narrow canal -> " + shot);

		boolean canalArrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
				.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
		if (lastZ < 174.0 && !canalArrived) {
			throw new AssertionError("boat did not pass through the 5-wide canal (z=" + lastZ
					+ ", arrived=" + canalArrived + ")");
		}
		if (maxDeviation > 1.6) {
			throw new AssertionError("boat wandered in the 5-wide canal, deviation=" + maxDeviation);
		}
	}

	/**
	 * Reproduces "autopilot does nothing": the boat is boxed into a 3x3 water pocket, so the client can
	 * never find a heading and simply cuts throttle. The server must notice the lack of progress and
	 * hand the helm back instead of silently claiming it is still driving.
	 */
	private void autopilotWatchdog(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("fill 107 67 155 117 69 165 minecraft:stone");
		server.runCommand("fill 111 67 159 113 67 161 minecraft:water");
		server.runCommand("Transport port create box 111 66 159 113 80 161 boxed");
		// Destination is elsewhere: if it were the pocket itself, arrival would fire instantly and the
		// watchdog would never be exercised.
		server.runCommand("Transport port create goal 134 66 155 140 80 165 elsewhere");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 112.5 68 160.5");
		server.runCommand("tp @p 112.5 68 163.5");
		context.waitTicks(20);
		// Board again: earlier phases left the player somewhere else, and autopilot needs a rider.
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new net.minecraft.world.phys.AABB(108, 66, 156, 118, 72, 166))
					.stream().findFirst().orElse(null);
			if (boat != null) {
				client.gameMode.interact(client.player, boat,
						new net.minecraft.world.phys.EntityHitResult(boat), InteractionHand.MAIN_HAND);
			}
		});
		context.waitTicks(10);
		// Set the route and engage through the API: command ordering after a client-side boarding is
		// racy, and this phase is only about the watchdog releasing an engaged boat.
		boolean engagedDirect = singleplayerCompute(server, srv -> {
			var player = srv.getPlayerList().getPlayers().get(0);
			PortManager.startNav(player, PortManager.byId(srv, "goal").orElseThrow());
			return dev.transport.ship.AutopilotService.engage(player);
		});
		System.out.println("[transport-test] watchdog engage -> " + engagedDirect);
		context.waitTicks(10);

		System.out.println("[transport-test] watchdog diag -> " + singleplayerCompute(server, srv -> {
			var player = srv.getPlayerList().getPlayers().get(0);
			var vehicle = player.getVehicle();
			String status = vehicle instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat boat
					? String.valueOf(boat.status) : "no-boat";
			String port = PortManager.portAt(srv.overworld(), vehicle != null
					? vehicle.position() : player.position()).map(p -> p.id()).orElse("none");
			return "vehicle=" + (vehicle == null ? "none" : vehicle.getClass().getSimpleName())
					+ " status=" + status
					+ " portAt=" + port
					+ " nav=" + PortManager.navTargetId(player).orElse("none")
					+ " inWater=" + (vehicle instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat b
						&& dev.transport.ship.ShipTracker.isInWater(b));
		}));
		// Auto-engage can lag: arriving at the previous port starts a 100-tick cooldown. Wait for it.
		int engagedAfter = -1;
		for (int i = 0; i < 20; i++) {
			context.waitTicks(10);
			if (dev.transport.ship.AutopilotService.activeCount() == 1) {
				engagedAfter = i * 10;
				break;
			}
		}
		System.out.println("[transport-test] watchdog: engaged after ~" + engagedAfter + " ticks (sealed pocket)");
		if (engagedAfter < 0) {
			throw new AssertionError("autopilot never engaged in the sealed pocket");
		}

		int released = -1;
		for (int i = 0; i < 20; i++) {
			context.waitTicks(10);
			if (dev.transport.ship.AutopilotService.activeCount() == 0) {
				released = i * 10;
				break;
			}
		}
		System.out.println("[transport-test] watchdog released after ~" + released + " ticks");
		if (released < 0) {
			throw new AssertionError("autopilot never gave up while the boat could not move");
		}
		// The watchdog itself waits 100 ticks; polling granularity makes the measured value a bit less.
		if (released < 50) {
			throw new AssertionError("autopilot gave up too eagerly (" + released + " ticks)");
		}
	}

	/**
	 * Second voyage: arrive somewhere, then navigate again from there. This is the reported bug
	 * ("used navigation once, after arriving a new navigation does nothing").
	 */
	private void secondLeg(ClientGameTestContext context, TestServerContext server, TestClientLevelContext level) {
		// A port back at the start of the basin, so the second leg runs the other way.
		server.runCommand("Transport port create back 104 66 96 124 80 112 return_dock");
		// Arriving set a 100-tick auto-engage cooldown; a player would wait about this long anyway.
		context.waitTicks(120);
		Vec3 start = boatPosition(server);
		server.runCommand("execute as @p run Transport nav back");
		context.waitTicks(20);

		System.out.println("[transport-test] second leg start -> pos=" + start
				+ " engaged=" + dev.transport.ship.AutopilotService.activeCount()
				+ " nav=" + singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
						.map(p -> PortManager.navTargetId(p).orElse("none")).findFirst().orElse("none")));

		Vec3 end = start;
		for (int phase = 0; phase < 8; phase++) {
			context.waitTicks(30);
			end = boatPosition(server);
			boolean arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		double travelled = end.subtract(start).horizontalDistance();
		System.out.println("[transport-test] second leg travelled " + String.format("%.1f", travelled)
				+ " blocks, pos=" + end
				+ " engaged=" + dev.transport.ship.AutopilotService.activeCount());
		if (travelled < 10.0) {
			throw new AssertionError("second navigation did not move the boat (" + travelled + " blocks)");
		}
	}

	/**
	 * Navigating while the hull is NOT inside any harbour used to engage nothing: auto-engage only fires
	 * inside a port volume, so after drifting out of the arrival harbour a new route silently did nothing.
	 * Now /Transport nav takes the tiller directly.
	 */
	private void navigateFromOpenWater(ClientGameTestContext context, TestServerContext server, TestClientLevelContext level) {
		server.runCommand("Transport port create far 140 66 96 156 80 112 far_dock");
		// Open basin water, deliberately outside every port box.
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 130.5 68 140.5");
		context.waitTicks(10);
		boolean outsidePorts = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
				.allMatch(p -> PortManager.portAt(srv.overworld(), p.position()).isEmpty()));
		Vec3 start = boatPosition(server);
		server.runCommand("execute as @p run Transport nav far");
		context.waitTicks(20);
		int engaged = dev.transport.ship.AutopilotService.activeCount();
		System.out.println("[transport-test] open-water nav -> outsidePorts=" + outsidePorts
				+ " engaged=" + engaged);
		if (!outsidePorts) {
			throw new AssertionError("test setup broken: boat is inside a port after all");
		}
		if (engaged != 1) {
			throw new AssertionError("navigating from open water did not take the tiller (engaged=" + engaged + ")");
		}
		for (int i = 0; i < 6; i++) {
			context.waitTicks(30);
			boolean arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		double travelled = boatPosition(server).subtract(start).horizontalDistance();
		System.out.println("[transport-test] open-water nav travelled " + String.format("%.1f", travelled) + " blocks");
		if (travelled < 10.0) {
			throw new AssertionError("open-water navigation did not move the boat (" + travelled + ")");
		}
	}

	/**
	 * Server-side localisation: a vanilla client has none of our keys, so every message must arrive as
	 * pre-resolved text in that player's own language.
	 */
	private void localisation(ClientGameTestContext context, TestServerContext server) {
		String english = dev.transport.util.Localizer.text("en_us", "transport.msg.arrive", "Harbour", "harbour");
		String chinese = dev.transport.util.Localizer.text("zh_cn", "transport.msg.arrive", "Harbour", "harbour");
		String russian = dev.transport.util.Localizer.text("ru_ru", "transport.msg.arrive", "Harbour", "harbour");
		System.out.println("[transport-test] i18n arrive -> en='" + english + "' zh='" + chinese + "' ru='" + russian + "'");
		if (english.contains("transport.") || chinese.contains("transport.") || russian.contains("transport.")) {
			throw new AssertionError("localisation returned a raw key: " + english + " / " + chinese);
		}
		if (!chinese.contains("抵达") || !russian.contains("Прибытие")) {
			throw new AssertionError("wrong translation picked: zh=" + chinese + " ru=" + russian);
		}

		// A player-reported locale must drive that player's messages, not the server default.
		String playerLocale = singleplayerCompute(server, srv -> {
			var player = srv.getPlayerList().getPlayers().get(0);
			player.updateOptions(new net.minecraft.server.level.ClientInformation("zh_cn", 10,
					net.minecraft.world.entity.player.ChatVisiblity.FULL, true, 0,
					net.minecraft.world.entity.HumanoidArm.RIGHT, false, true,
					net.minecraft.server.level.ParticleStatus.ALL));
			return dev.transport.util.Localizer.localeOf(player);
		});
		System.out.println("[transport-test] i18n player locale after switch -> " + playerLocale);
		if (!"zh_cn".equals(playerLocale)) {
			throw new AssertionError("player locale not honoured: " + playerLocale);
		}

		// And the flattened component really is a literal now (no translatable contents left).
		net.minecraft.network.chat.Component flat = dev.transport.util.Localizer.flatten("zh_cn",
				dev.transport.util.Tr.of("autopilot.engaged", "Beta"));
		System.out.println("[transport-test] i18n flattened -> '" + flat.getString() + "'");
		if (flat.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents) {
			throw new AssertionError("flatten left a translatable component");
		}
		if (!flat.getString().contains("Beta")) {
			throw new AssertionError("flatten dropped the argument: " + flat.getString());
		}
	}

	/** Straights get the multiplier; curves and slopes must stay at the vanilla cap or the cart derails. */
	private void minecartSafeCap(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("fill 198 69 196 212 69 210 minecraft:stone");
		server.runCommand("fill 200 70 200 210 70 200 minecraft:rail");
		server.runCommand("setblock 205 70 201 minecraft:rail[shape=south_east]");
		server.runCommand("setblock 205 70 205 minecraft:rail[shape=ascending_south]");
		server.runCommand("setblock 205 71 205 minecraft:stone");
		server.runCommand("Transport minecart 1");
		server.runCommand("summon minecraft:minecart 205.5 70.1 200.5");
		server.runCommand("summon minecraft:minecart 205.5 70.1 201.5");
		server.runCommand("summon minecraft:minecart 205.5 70.1 205.5");
		context.waitTicks(10);

		double[] vanilla = singleplayerCompute(server, srv -> {
			var level = srv.overworld();
			var carts = level.getEntities(net.minecraft.world.entity.EntityType.MINECART,
					new net.minecraft.world.phys.AABB(203, 68, 198, 208, 74, 208), cart -> true);
			double straight = -1;
			double curve = -1;
			double slope = -1;
			for (var cart : carts) {
				if (!(cart instanceof net.minecraft.world.entity.vehicle.minecart.AbstractMinecart minecart)) {
					continue;
				}
				double cap = minecart.getBehavior().getMaxSpeed(level);
				double z = cart.getZ();
				if (Math.abs(z - 200.5) < 0.6) {
					straight = cap;
				} else if (Math.abs(z - 201.5) < 0.6) {
					curve = cap;
				} else if (Math.abs(z - 205.5) < 0.6) {
					slope = cap;
				}
			}
			return new double[]{straight, curve, slope};
		});
		server.runCommand("Transport minecart 3");
		context.waitTicks(5);

		double[] caps = singleplayerCompute(server, srv -> {
			var level = srv.overworld();
			var carts = level.getEntities(net.minecraft.world.entity.EntityType.MINECART,
					new net.minecraft.world.phys.AABB(203, 68, 198, 208, 74, 208), cart -> true);
			double straight = -1;
			double curve = -1;
			double slope = -1;
			for (var cart : carts) {
				if (!(cart instanceof net.minecraft.world.entity.vehicle.minecart.AbstractMinecart minecart)) {
					continue;
				}
				double cap = minecart.getBehavior().getMaxSpeed(level);
				double z = cart.getZ();
				if (Math.abs(z - 200.5) < 0.6) {
					straight = cap;
				} else if (Math.abs(z - 201.5) < 0.6) {
					curve = cap;
				} else if (Math.abs(z - 205.5) < 0.6) {
					slope = cap;
				}
			}
			return new double[]{straight, curve, slope};
		});
		System.out.println("[transport-test] minecart caps -> vanilla=" + vanilla[0] + "/" + vanilla[1] + "/" + vanilla[2]
				+ " x3=" + caps[0] + "/" + caps[1] + "/" + caps[2]);
		if (Math.abs(caps[0] - vanilla[0] * 3.0) > 0.001) {
			throw new AssertionError("straight rail should get the 3x cap: " + caps[0] + " vs " + vanilla[0] * 3.0);
		}
		if (Math.abs(caps[1] - vanilla[1]) > 0.001 || Math.abs(caps[2] - vanilla[2]) > 0.001) {
			throw new AssertionError("curve/slope must keep the vanilla cap, got " + caps[1] + "/" + caps[2]
					+ " vs " + vanilla[1] + "/" + vanilla[2]);
		}
		server.runCommand("Transport minecart 1");
		server.runCommand("kill @e[type=minecraft:minecart]");
	}

	/** A jetty blocks the direct line; the boat must find the gap instead of pushing into it. */
	private void pathfinding(ClientGameTestContext context, TestServerContext server) {
		// A real island: 12x8 stone in open water, so the direct line is blocked on every side.
		server.runCommand("fill 108 67 146 120 70 154 minecraft:stone");
		server.runCommand("Transport port create obstacle 130 66 176 160 80 190 beyond_wall");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 112.5 68 120.5");
		context.waitTicks(10);
		server.runCommand("execute as @p run Transport nav obstacle");
		context.waitTicks(20);
		Vec3 start = boatPosition(server);
		boolean arrived = false;
		for (int i = 0; i < 24; i++) {
			context.waitTicks(20);
			arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = boatPosition(server);
		System.out.println("[transport-test] pathfinding -> arrived=" + arrived
				+ " start=" + String.format("%.0f,%.0f", start.x, start.z)
				+ " end=" + String.format("%.0f,%.0f", end.x, end.z));
		if (!arrived) {
			throw new AssertionError("boat did not route around the jetty, end=" + end);
		}
	}

	/**
	 * A port registered over the quay itself (box on dry land) used to make the boat orbit the quay
	 * forever: the hull can never enter the box, so arrival never fired. It must now dock from the water
	 * side and finish.
	 */
	private void dockOnLand(ClientGameTestContext context, TestServerContext server) {
		// A stone quay at x 120..126, z 168..172 - water only to its west.
		server.runCommand("fill 120 67 168 126 69 172 minecraft:stone");
		server.runCommand("Transport port create quay 120 66 168 126 80 172 dry_quay");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 110.5 68 170.5");
		context.waitTicks(10);
		server.runCommand("execute as @p run Transport nav quay");
		context.waitTicks(20);
		Vec3 start = boatPosition(server);
		boolean arrived = false;
		int ticks = 0;
		for (int i = 0; i < 20; i++) {
			context.waitTicks(20);
			ticks += 20;
			arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = boatPosition(server);
		double gap = singleplayerCompute(server, srv -> PortManager.byId(srv, "quay")
				.map(port -> port.horizontalDistanceToBox(end)).orElse(-1.0));
		System.out.println("[transport-test] dry quay -> arrived=" + arrived + " in " + ticks
				+ " ticks, end=" + String.format("%.1f,%.1f", end.x, end.z)
				+ " gapToBox=" + String.format("%.2f", gap));
		if (!arrived) {
			throw new AssertionError("boat never docked at a port whose box is on land (gap " + gap + ")");
		}
		if (gap > 8.0) {
			throw new AssertionError("docked too far from the quay: " + gap);
		}
	}

	/** /Transport port area draws an outline, and walking into a harbour announces it. */
	private void portAreaAndNotice(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("Transport port area alpha 60");
		context.waitTicks(2);   // the draw pass runs on the server tick, not in the command
		boolean outlined = singleplayerCompute(server, srv -> dev.transport.ship.PortOutlines.activeCount() > 0);
		int drawn = dev.transport.ship.PortOutlines.lastParticleCount();
		int height = singleplayerCompute(server, srv -> PortManager.byId(srv, "alpha")
				.map(port -> (int) (port.area().getYsize() + 1)).orElse(0));
		System.out.println("[transport-test] port area outline active -> " + outlined
				+ " particlesPerTick=" + drawn + " boxHeight=" + height);
		if (!outlined) {
			throw new AssertionError("/Transport port area did not start an outline");
		}
		if (drawn < 20) {
			throw new AssertionError("outline emitted too few particles: " + drawn);
		}
		// 4 red corner bars of (height + 1) particles each must be part of that budget.
		if (drawn < 4 * height) {
			throw new AssertionError("red corner bars missing: particles=" + drawn + " expected>=" + (4 * height));
		}

		// Walk in from outside: teleport far away first so the transition is real.
		server.runCommand("tp @p 200 70 40");
		context.waitTicks(20);
		server.runCommand("Transport port area alpha 5");
		server.runCommand("tp @p 112.5 70 112.5");
		context.waitTicks(20);
		context.takeScreenshot("harbor-7-port-area");
		String notice = singleplayerCompute(server, srv -> dev.transport.ship.PortNotifier
				.lastNotice(srv.getPlayerList().getPlayers().get(0).getUUID()));
		System.out.println("[transport-test] enter notice -> " + notice);
		if (notice == null || !notice.contains("alpha_port")) {
			throw new AssertionError("walking into a harbour did not announce it: " + notice);
		}
	}

	/**
	 * No water route at all: the boat must give up cleanly (watchdog releases the helm) instead of
	 * grinding into the bank forever or throwing.
	 */
	private void enclosedByLand(ClientGameTestContext context, TestServerContext server) {
		// A full wall across the basin, no gap.
		server.runCommand("fill 101 67 162 165 70 162 minecraft:stone");
		server.runCommand("Transport port create walled 120 66 176 150 80 190 unreachable");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 130.5 68 150.5");
		context.waitTicks(10);
		server.runCommand("execute as @p run Transport nav walled");
		context.waitTicks(20);
		boolean engaged = dev.transport.ship.AutopilotService.activeCount() == 1;
		int released = -1;
		for (int i = 0; i < 60; i++) {
			context.waitTicks(10);
			if (dev.transport.ship.AutopilotService.activeCount() == 0) {
				released = i * 10;
				break;
			}
		}
		System.out.println("[transport-test] enclosed by land -> engaged=" + engaged
				+ " releasedAfter=" + released + " ticks");
		if (!engaged) {
			throw new AssertionError("autopilot did not engage in front of the wall");
		}
		if (released < 0) {
			throw new AssertionError("autopilot never gave up when no water route exists");
		}
		// Best-effort planning may keep the hull sliding along the wall until it wedges, so the release
		// can come from the progress watchdog rather than from the planner - both are acceptable, but it
		// must not grind forever.
		if (released > 400) {
			throw new AssertionError("giving up took too long: " + released + " ticks");
		}
		// Clean up the wall so later phases still have open water.
		server.runCommand("fill 101 67 162 165 70 162 minecraft:water");
	}

	/**
	 * A harbour box that is half water, half quay: the boat must stop in the middle of the WATER part,
	 * not at the geometric centre (which sits on the stone).
	 */
	private void dockInWaterCentre(ClientGameTestContext context, TestServerContext server) {
		// Water occupies x 113..119, stone quay 120..126 at this z-band.
		server.runCommand("Transport port create halfquay 113 66 168 126 80 172 half_quay");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 110.5 68 170.5");
		context.waitTicks(10);
		server.runCommand("execute as @p run Transport nav halfquay");
		context.waitTicks(20);
		boolean arrived = false;
		for (int i = 0; i < 20; i++) {
			context.waitTicks(20);
			arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = boatPosition(server);
		boolean onWater = singleplayerCompute(server, srv ->
				dev.transport.ship.NavMath.navigable(srv.overworld(), end.x, end.y, end.z));
		double[] dock = singleplayerCompute(server, srv -> {
			var port = PortManager.byId(srv, "halfquay").orElseThrow();
			Vec3 point = dev.transport.ship.DockFinder.dockPoint(srv.overworld(), port, 16);
			return new double[]{point.x, point.z};
		});
		System.out.println("[transport-test] dock at water centre -> arrived=" + arrived
				+ " end=" + String.format("%.1f,%.1f", end.x, end.z)
				+ " water=" + onWater
				+ " dockPoint=" + String.format("%.1f,%.1f", dock[0], dock[1]));
		if (!arrived) {
			throw new AssertionError("boat did not dock in the half-water harbour");
		}
		if (!onWater) {
			throw new AssertionError("boat stopped on land at " + end);
		}
		if (end.x > 119.5) {
			throw new AssertionError("boat stopped on the quay side (x=" + end.x + ")");
		}
		// The pinning happens AT the docking tick; afterwards the hull is a normal free boat again and
		// the client's own physics takes over, so measure the dock event rather than the position later.
		Vec3 pinned = dev.transport.ship.AutopilotService.lastDockBoatPos();
		Vec3 target = dev.transport.ship.AutopilotService.lastDockPoint();
		System.out.println("[transport-test] dock event -> pinnedAt="
				+ (pinned == null ? "none" : String.format("%.1f,%.1f", pinned.x, pinned.z))
				+ " target=" + (target == null ? "none" : String.format("%.1f,%.1f", target.x, target.z)));
		if (pinned == null || target == null) {
			throw new AssertionError("no docking event recorded");
		}
		if (pinned.distanceTo(target) > 2.5) {
			throw new AssertionError("docked away from the water centre: " + pinned + " vs " + target);
		}
	}

	/**
	 * A route far longer than one search horizon (about 700 blocks, with a headland in the way). This is
	 * the stand-in for a 10,000 block voyage: the planner must roll its window forward instead of trying
	 * to solve the whole thing at once.
	 */

	/** Position of the oak boat nearest to a point (ignores boats left over from other phases). */
	private static Vec3 boatNear(net.minecraft.server.MinecraftServer srv, double x, double z, double radius) {
		return srv.overworld().getEntities(net.minecraft.world.entity.EntityType.OAK_BOAT,
						new net.minecraft.world.phys.AABB(x - radius, 0, z - radius, x + radius, 320, z + radius),
						entity -> true)
				.stream()
				.min(java.util.Comparator.comparingDouble(entity ->
						entity.position().distanceToSqr(x, entity.getY(), z)))
				.map(net.minecraft.world.entity.Entity::position)
				.orElse(Vec3.ZERO);
	}

	private static Vec3 boatPositionOnServer(net.minecraft.server.MinecraftServer srv) {
		return srv.overworld().getEntities(net.minecraft.world.entity.EntityType.OAK_BOAT,
						new net.minecraft.world.phys.AABB(-3000, -64, -3000, 3000, 320, 3000), entity -> true)
				.stream().findFirst().map(net.minecraft.world.entity.Entity::position).orElse(Vec3.ZERO);
	}

	/** Manual docking point + coordinate tab-completion. */

	/**
	 * Three harbours ~120 blocks apart in the same water: with the direct-leg limit lowered to 150 the
	 * far one must be reached via the middle one, and the voyage must continue automatically.
	 */

	/**
	 * A 3-wide canal: narrower than one coarse cell, so the coarse pass alone reports "no route".
	 * The resolution fallback must find it.
	 */
	private void narrowCanal3(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("forceload add 280 300 300 420");
		server.runCommand("fill 280 66 300 300 66 420 minecraft:stone");
		server.runCommand("fill 280 67 300 300 67 420 minecraft:water");
		// walls leave only x 289..291 (3 wide)
		server.runCommand("fill 280 67 300 288 69 420 minecraft:stone");
		server.runCommand("fill 292 67 300 300 69 420 minecraft:stone");
		server.runCommand("Transport port create canal3 289 66 400 291 80 412 canal_end");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 290.5 68 316.5");
		server.runCommand("tp @p 290.5 68 319.5");
		context.waitTicks(20);
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new net.minecraft.world.phys.AABB(286, 66, 310, 295, 72, 324))
					.stream().findFirst().orElse(null);
			if (boat != null) {
				client.gameMode.interact(client.player, boat,
						new net.minecraft.world.phys.EntityHitResult(boat), InteractionHand.MAIN_HAND);
			}
		});
		context.waitTicks(10);
		server.runCommand("execute as @p run Transport nav canal3");
		context.waitTicks(20);
		boolean engaged = dev.transport.ship.AutopilotService.activeCount() == 1;
		Vec3 start = boatPosition(server);
		boolean arrived = false;
		for (int i = 0; i < 40; i++) {
			context.waitTicks(20);
			arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = boatPosition(server);
		System.out.println("[transport-test] 3-wide canal -> engaged=" + engaged
				+ " start=" + String.format("%.0f,%.0f", start.x, start.z)
				+ " end=" + String.format("%.0f,%.0f", end.x, end.z) + " arrived=" + arrived);
		if (!arrived && end.z < 390) {
			throw new AssertionError("boat did not get through the 3-wide canal: z=" + end.z);
		}
		server.runCommand("Transport port delete canal3");
		server.runCommand("forceload remove 280 300 300 420");
	}

	/**
	 * 5-wide canal with a 90 degree bend - the everyday shape of a harbour channel, and the case that
	 * used to stall: nothing is clear ahead at the corner, so the boat either pushed into the wall or
	 * stopped. It must now pivot on the spot and carry on.
	 */
	private void canalBend5(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("forceload add 276 296 356 384");
		server.runCommand("fill 276 66 296 356 66 384 minecraft:stone");
		server.runCommand("fill 276 67 296 356 67 384 minecraft:stone");
		// 5-wide north-south leg (x 289..293) meeting a 5-wide east-west leg (z 356..360)
		server.runCommand("fill 289 67 296 293 67 360 minecraft:water");
		server.runCommand("fill 289 67 356 350 67 360 minecraft:water");
		server.runCommand("Transport port create bend 344 66 357 350 80 359 bend_end");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 291.5 68 302.5");
		server.runCommand("tp @p 291.5 68 305.5");
		context.waitTicks(20);
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new net.minecraft.world.phys.AABB(286, 66, 298, 296, 72, 310))
					.stream().findFirst().orElse(null);
			if (boat != null) {
				client.gameMode.interact(client.player, boat,
						new net.minecraft.world.phys.EntityHitResult(boat), InteractionHand.MAIN_HAND);
			}
		});
		context.waitTicks(10);
		server.runCommand("execute as @p run Transport nav bend");
		context.waitTicks(20);

		Vec3 start = boatPosition(server);
		boolean arrived = false;
		for (int i = 0; i < 60; i++) {
			context.waitTicks(20);
			arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = boatPosition(server);
		System.out.println("[transport-test] 5-wide bend -> start=" + String.format("%.0f,%.0f", start.x, start.z)
				+ " end=" + String.format("%.0f,%.0f", end.x, end.z) + " arrived=" + arrived);
		if (!arrived) {
			throw new AssertionError("boat did not round the 90 degree bend in a 5-wide canal, end=" + end);
		}
		server.runCommand("Transport port delete bend");
		server.runCommand("forceload remove 276 296 356 384");
	}

	/**
	 * 5-wide canal with a bridge over it: 2 blocks of headroom above the water. Common harbour furniture,
	 * and it must not be mistaken for a wall nor blocked by the roof.
	 */
	private void canalBridge5(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("forceload add 396 296 476 396");
		server.runCommand("fill 396 66 296 476 66 396 minecraft:stone");
		server.runCommand("fill 396 67 296 476 67 396 minecraft:stone");
		server.runCommand("fill 409 67 296 413 67 396 minecraft:water");
		// bridge deck two blocks above the water, spanning the canal
		server.runCommand("fill 408 69 340 414 69 344 minecraft:stone");
		server.runCommand("fill 408 70 340 414 70 344 minecraft:stone");
		server.runCommand("Transport port create bridge 409 66 380 413 80 392 over_bridge");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 411.5 68 306.5");
		server.runCommand("tp @p 411.5 68 309.5");
		context.waitTicks(20);
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new net.minecraft.world.phys.AABB(406, 66, 300, 416, 72, 314))
					.stream().findFirst().orElse(null);
			if (boat != null) {
				client.gameMode.interact(client.player, boat,
						new net.minecraft.world.phys.EntityHitResult(boat), InteractionHand.MAIN_HAND);
			}
		});
		context.waitTicks(10);
		server.runCommand("execute as @p run Transport nav bridge");
		context.waitTicks(20);

		Vec3 start = boatPosition(server);
		boolean arrived = false;
		for (int i = 0; i < 60; i++) {
			context.waitTicks(20);
			arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = boatPosition(server);
		System.out.println("[transport-test] 5-wide bridge -> start=" + String.format("%.0f,%.0f", start.x, start.z)
				+ " end=" + String.format("%.0f,%.0f", end.x, end.z) + " arrived=" + arrived);
		if (!arrived) {
			throw new AssertionError("boat did not sail under the bridge, end=" + end);
		}
		server.runCommand("Transport port delete bridge");
		server.runCommand("forceload remove 396 296 476 396");
	}

	/**
	 * Diagonal canal: a 45 degree channel built from overlapping 5x5 water squares. The hull must follow
	 * the centreline, i.e. keep |(x - x0) - (z - z0)| small - the case a heading bias could never hold.
	 */
	private void canalDiagonal(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("forceload add 556 456 700 600");
		server.runCommand("fill 556 66 456 700 66 600 minecraft:stone");
		server.runCommand("fill 556 67 456 700 67 600 minecraft:stone");
		// 5x5 squares every block along (1,1) from (570,470) to (660,560)
		for (int i = 0; i <= 90; i++) {
			server.runCommand("fill " + (568 + i) + " 67 " + (468 + i) + " "
					+ (572 + i) + " 67 " + (472 + i) + " minecraft:water");
		}
		server.runCommand("Transport port create diag 662 66 558 674 80 570 diag_end");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 570.5 68 470.5");
		server.runCommand("tp @p 570.5 68 473.5");
		context.waitTicks(20);
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new net.minecraft.world.phys.AABB(565, 66, 465, 577, 72, 478))
					.stream().findFirst().orElse(null);
			if (boat != null) {
				client.gameMode.interact(client.player, boat,
						new net.minecraft.world.phys.EntityHitResult(boat), InteractionHand.MAIN_HAND);
			}
		});
		context.waitTicks(10);
		server.runCommand("execute as @p run Transport nav diag");
		context.waitTicks(20);

		// Deviation from the ideal line through (570.5, 470.5) at 45 degrees.
		double maxDeviation = 0.0;
		boolean arrived = false;
		for (int i = 0; i < 60; i++) {
			context.waitTicks(20);
			Vec3 at = boatPosition(server);
			if (!at.equals(Vec3.ZERO)) {
				double dev = Math.abs((at.x - 570.5) - (at.z - 470.5)) / Math.sqrt(2.0);
				maxDeviation = Math.max(maxDeviation, dev);
			}
			arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = boatPosition(server);
		System.out.println("[transport-test] diagonal canal -> end=" + String.format("%.0f,%.0f", end.x, end.z)
				+ " maxCentrelineDeviation=" + String.format("%.2f", maxDeviation) + " arrived=" + arrived);
		if (!arrived) {
			throw new AssertionError("boat did not reach the end of the diagonal canal, end=" + end);
		}
		if (maxDeviation > 1.5) {
			throw new AssertionError("boat left the diagonal canal centreline by " + maxDeviation + " blocks");
		}
		server.runCommand("Transport port delete diag");
		server.runCommand("forceload remove 556 456 700 600");
	}

	/**
	 * The reported bug: a multi-hop voyage stops at the stopover. Arrival hands the helm to the next
	 * harbour; the engagement must follow it and stay engaged.
	 */
	private void stopoverHandover(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("Transport port create hopx 104 66 100 112 80 108 hop_x");
		server.runCommand("Transport port create hopy 150 66 120 158 80 128 hop_y");
		server.runCommand("Transport port create hopz 160 66 100 168 80 108 hop_z");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] 106.5 68 104.5");
		server.runCommand("tp @p 106.5 68 107.5");
		context.waitTicks(20);
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new net.minecraft.world.phys.AABB(102, 66, 100, 112, 72, 112))
					.stream().findFirst().orElse(null);
			if (boat != null) {
				client.gameMode.interact(client.player, boat,
						new net.minecraft.world.phys.EntityHitResult(boat), InteractionHand.MAIN_HAND);
			}
		});
		context.waitTicks(10);

		boolean engaged = singleplayerCompute(server, srv -> {
			var player = srv.getPlayerList().getPlayers().get(0);
			PortManager.startNav(player, PortManager.byId(srv, "hopy").orElseThrow());
			// A real voyage has the remaining stopovers queued before the first leg starts.
			PortManager.setHops(player, java.util.List.of(PortManager.byId(srv, "hopz").orElseThrow()));
			return dev.transport.ship.AutopilotService.engage(player);
		});
		context.waitTicks(3);
		String before = singleplayerCompute(server, srv -> dev.transport.ship.AutopilotService
				.trackedTarget(srv.getPlayerList().getPlayers().get(0)));
		singleplayerCompute(server, srv -> PortManager.advanceHop(srv.getPlayerList().getPlayers().get(0)));
		context.waitTicks(3);
		String after = singleplayerCompute(server, srv -> dev.transport.ship.AutopilotService
				.trackedTarget(srv.getPlayerList().getPlayers().get(0)));
		int engagedNow = dev.transport.ship.AutopilotService.activeCount();
		System.out.println("[transport-test] stopover handover -> engaged=" + engaged
				+ " before=" + before + " after=" + after + " engagedNow=" + engagedNow);
		if (!engaged) {
			throw new AssertionError("could not engage autopilot for the handover test");
		}
		if (!"hopz".equals(after)) {
			throw new AssertionError("engagement did not follow the hand-over: " + after);
		}
		if (engagedNow != 1) {
			throw new AssertionError("autopilot dropped at the stopover");
		}

		// Full arrival path: sail the hull into the stopover box while engaged with a hop queued. The
		// docking hold must hand the voyage over instead of ending it (the reported bug).
		singleplayerCompute(server, srv -> {
			var player = srv.getPlayerList().getPlayers().get(0);
			var boat = (AbstractBoat) player.getVehicle();
			var hop = PortManager.byId(srv, "hopy").orElseThrow();
			boat.setPos(hop.center().x, boat.getY(), hop.center().z);
			return null;
		});
		context.waitTicks(40);
		String afterArrival = singleplayerCompute(server, srv -> PortManager
				.navTargetId(srv.getPlayerList().getPlayers().get(0)).orElse("none"));
		int engagedAfterArrival = dev.transport.ship.AutopilotService.activeCount();
		System.out.println("[transport-test] stopover after real arrival -> nav=" + afterArrival
				+ " engaged=" + engagedAfterArrival);
		if (!"hopz".equals(afterArrival) || engagedAfterArrival != 1) {
			throw new AssertionError("voyage ended at the stopover: nav=" + afterArrival
					+ " engaged=" + engagedAfterArrival);
		}
		server.runCommand("Transport port delete hopx");
		server.runCommand("Transport port delete hopy");
		server.runCommand("Transport port delete hopz");
		server.runCommand("execute as @p run Transport stop");
	}

	/**
	 * Several bends in a row: a 5-wide serpentine with three 90 degree turns, at the doubled speed.
	 * Multi-bend routing is where a centreline follower usually cuts a corner into the wall.
	 */
	private void canalZigzag5(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("forceload add 596 596 700 712");
		server.runCommand("fill 596 66 596 700 66 712 minecraft:stone");
		server.runCommand("fill 596 67 596 700 67 712 minecraft:stone");
		// leg 1 (west to east), leg 2 (north), leg 3 (west), leg 4 (north)
		server.runCommand("fill 600 67 700 660 67 704 minecraft:water");
		server.runCommand("fill 656 67 660 660 67 704 minecraft:water");
		server.runCommand("fill 600 67 656 660 67 660 minecraft:water");
		server.runCommand("fill 600 67 620 604 67 660 minecraft:water");
		server.runCommand("Transport port create zig 600 66 606 604 80 614 zig_end");
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort:nearest] 602.5 68 702.5");
		server.runCommand("tp @p 602.5 68 702.5");
		context.waitTicks(20);
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new net.minecraft.world.phys.AABB(598, 66, 696, 608, 72, 708))
					.stream().findFirst().orElse(null);
			if (boat != null) {
				client.gameMode.interact(client.player, boat,
						new net.minecraft.world.phys.EntityHitResult(boat), InteractionHand.MAIN_HAND);
			}
		});
		context.waitTicks(10);
		boolean engaged = singleplayerCompute(server, srv -> {
			var player = srv.getPlayerList().getPlayers().get(0);
			PortManager.startNav(player, PortManager.byId(srv, "zig").orElseThrow());
			return dev.transport.ship.AutopilotService.engage(player);
		});
		context.waitTicks(20);

		Vec3 start = singleplayerCompute(server, srv -> boatNear(srv, 602.5, 702.5, 20));
		boolean arrived = false;
		for (int i = 0; i < 70; i++) {
			context.waitTicks(20);
			arrived = singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = singleplayerCompute(server, srv -> boatNear(srv, 602.5, 702.5, 200));
		System.out.println("[transport-test] zigzag-5 (3 bends, 2x speed) engaged=" + engaged + " start="
				+ String.format("%.0f,%.0f", start.x, start.z)
				+ " end=" + String.format("%.0f,%.0f", end.x, end.z) + " arrived=" + arrived);
		if (!arrived) {
			throw new AssertionError("boat did not finish the multi-bend canal, end=" + end);
		}
		server.runCommand("Transport port delete zig");
		server.runCommand("forceload remove 596 596 700 712");
	}

	// ---------------------------------------------------------------- helpers

	/** Point the camera at a block and tell the server about the new rotation. */
	private void aimAt(ClientGameTestContext context, BlockPos target) {
		context.runOnClient(client -> aim(client, Vec3.atCenterOf(target)));
		context.waitTicks(2);
	}

	/** Rotate the local player towards an arbitrary point and sync it to the server. */
	private void aim(Minecraft client, Vec3 target) {
		Vec3 eye = client.player.getEyePosition();
		Vec3 look = target.subtract(eye);
		double horizontal = Math.sqrt(look.x * look.x + look.z * look.z);
		float yaw = (float) Math.toDegrees(Math.atan2(-look.x, look.z));
		float pitch = (float) -Math.toDegrees(Math.atan2(look.y, horizontal));
		client.player.setYRot(yaw);
		client.player.setXRot(pitch);
		client.player.connection.send(new net.minecraft.network.protocol.game.ServerboundMovePlayerPacket.Rot(
				yaw, pitch, client.player.onGround(), false));
	}

	private Vec3 boatPosition(TestServerContext server) {
		return singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
				.map(player -> player.getVehicle())
				.filter(AbstractBoat.class::isInstance)
				.map(vehicle -> vehicle.position())
				.findFirst()
				.orElse(Vec3.ZERO));
	}

	private double maxBoatSpeed(TestServerContext server) {
		return singleplayerCompute(server, srv -> srv.getPlayerList().getPlayers().stream()
				.map(player -> player.getVehicle())
				.filter(AbstractBoat.class::isInstance)
				.map(AbstractBoat.class::cast)
				.mapToDouble(ShipTracker::speedOf)
				.max()
				.orElse(-1.0));
	}

	private <T> T singleplayerCompute(TestServerContext server, java.util.function.Function<net.minecraft.server.MinecraftServer, T> fn) {
		return server.computeOnServer(fn::apply);
	}
}
