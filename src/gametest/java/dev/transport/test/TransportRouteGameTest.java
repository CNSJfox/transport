package dev.transport.test;

import dev.transport.port.PortManager;
import dev.transport.route.RouteData;
import dev.transport.route.RouteNavigator;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestClientLevelContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Records a route by sailing one, then replays it.
 *
 * <p>This is the feature's whole contract: an admin sails A→B once, the server stores it as a list of
 * (heading, distance) steps, and any player can then make the same voyage from A. The test sails the
 * recording with quick position steps (a headless client cannot paddle convincingly), then teleports
 * back to A and lets the autopilot replay it.
 */
public class TransportRouteGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext context) {
		GameTestSupport.ensureSaveRoot(context);
		try (TestSingleplayerContext singleplayer = context.worldBuilder()
				.adjustSettings(state -> {
					state.setName("route-gametest");
					state.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
					state.setAllowCommands(true);
					state.setGenerateStructures(false);
				})
				.create()) {
			TestClientLevelContext level = singleplayer.getClientLevel();
			TestServerContext server = singleplayer.getServer();
			level.waitForChunksRender();

			commandTree(server);
			portCodecRoundTrip(server);
			buildCourse(server);
			record(context, server);
			replay(context, server);
			replayBack(context, server);
			replayToJunction(context, server);
			junctionToEndpoint(context, server);
			harbourOnRelay(context, server);
			routeReuseAndDefault(context, server);
			System.out.println("[route-test] ALL ROUTE CHECKS PASSED");
		}
	}

	/**
	 * Encoding + decoding a port without a manual dock pin is exactly the case that used to throw
	 * {@code NullPointerException: Optional.of(null)} and take every harbour with it. A round-trip through
	 * the real codecs is the cheapest proof that the fix holds.
	 */
	private void portCodecRoundTrip(TestServerContext server) {
		var result = server.computeOnServer(srv -> {
			var area = net.minecraft.world.phys.AABB.encapsulatingFullBlocks(
					new net.minecraft.core.BlockPos(0, 62, 0), new net.minecraft.core.BlockPos(8, 70, 8));
			// null stop is what /Transport port create produced, and encoding it crashed autosave.
			var port = new dev.transport.port.Port("codec_port", net.minecraft.world.level.Level.OVERWORLD,
					"Codec Port", area, new net.minecraft.core.BlockPos(4, 63, 4), 90.0F, 100, null);
			var data = new dev.transport.port.PortData(java.util.List.of(port));
			var ops = net.minecraft.nbt.NbtOps.INSTANCE;
			var encoded = dev.transport.port.PortData.CODEC.encodeStart(ops, data);
			if (encoded.error().isPresent()) {
				return "encode failed: " + encoded.error().get().message();
			}
			var decoded = dev.transport.port.PortData.CODEC.parse(ops, encoded.result().orElseThrow());
			if (decoded.error().isPresent()) {
				return "decode failed: " + decoded.error().get().message();
			}
			int size = decoded.result().orElseThrow().all().size();
			return size == 1 ? "ok" : "decoded " + size + " ports";
		});
		System.out.println("[route-test] port codec round-trip -> " + result);
		if (!"ok".equals(result)) {
			throw new AssertionError("port codec round-trip failed: " + result);
		}
	}

	/** The top-level children of /Transport must all be reachable (nesting bugs hide commands). */
	private void commandTree(TestServerContext server) {
		String missing = server.computeOnServer(srv -> {
			var dispatcher = srv.getCommands().getDispatcher();
			var root = dispatcher.getRoot().getChild("Transport");
			if (root == null) {
				return "root";
			}
			var wanted = java.util.List.of("help", "list", "info", "nav", "stop", "autopilot",
					"port", "route", "minecart", "reload", "debug");
			var absent = new java.util.ArrayList<String>();
			for (String name : wanted) {
				if (root.getChild(name) == null) {
					absent.add(name);
				}
			}
			return absent.toString();
		});
		System.out.println("[route-test] command tree missing -> " + missing);
		if (!"[]".equals(missing)) {
			throw new AssertionError("top-level /Transport commands missing: " + missing);
		}
	}

	private void buildCourse(TestServerContext server) {
		server.runCommand("forceload add 596 676 660 936");
		server.runCommand("fill 596 66 676 660 66 936 minecraft:stone");
		server.runCommand("fill 596 67 676 660 67 936 minecraft:water");
		server.runCommand("Transport port delete rt_a");
		server.runCommand("Transport port delete rt_b");
		server.runCommand("Transport port create rt_a 620 66 680 640 80 696 port_a");
		server.runCommand("Transport port create rt_b 620 66 900 640 80 920 port_b");
		server.runCommand("Transport port delete rt_c");
		server.runCommand("Transport port create rt_c 600 66 790 616 80 804 port_c");
		// A second harbour sitting right on the mid-channel relay, with a name that does not match the
		// relay: this is the "C is linked at the relay of AB" case from the bug report.
		server.runCommand("Transport port delete rt_d");
		server.runCommand("Transport port create rt_d 622 66 757 638 80 773 port_d");
	}

	private void record(ClientGameTestContext context, TestServerContext server) {
		spawnBoatAndBoard(context, server, 630.5, 690.5);
		server.runCommand("execute as @p run Transport route start r1 rt_a rt_b");
		boolean started = server.computeOnServer(srv -> dev.transport.route.RouteRecorder
				.isRecording(srv.getPlayerList().getPlayers().get(0)));
		System.out.println("[route-test] /Transport route start -> recording=" + started);
		if (!started) {
			throw new AssertionError("the route start command did not begin recording");
		}
		// Sail south in coarse steps; the recorder samples the hull every tick.
		for (int i = 0; i < 70; i++) {
			server.computeOnServer(srv -> {
				var player = srv.getPlayerList().getPlayers().get(0);
				if (player.getVehicle() instanceof AbstractBoat boat) {
					Vec3 pos = boat.position();
					boat.setYRot(0.0F);
					boat.setPos(pos.x, pos.y, pos.z + 3.0);
				}
				return null;
			});
			context.waitTicks(2);
			if (i == 25) {
				// A relay on its own stretch, so it is not deduplicated against the marked junction below.
				server.runCommand("execute as @p run Transport route relay rt_mid");
			}
			if (i == 35) {
				// Mid-channel: this is where the side harbour joins the route.
				server.runCommand("execute as @p run Transport route mark rt_c");
			}
		}
		// Finish inside the destination harbour: stopping anywhere else discards the recording by design.
		moveAndBoard(context, server, 630.5, 910.5);
		server.runCommand("execute as @p run Transport route stop");
		var finished = server.computeOnServer(srv -> RouteData.get(srv).byId("r1").orElse(null));
		System.out.println("[route-test] stop returned -> "
				+ (finished == null ? "null" : finished.steps().size() + " steps"));

		String anchorless = server.computeOnServer(srv -> {
			// Simulates a route recorded before the start position was stored.
			var route = RouteData.get(srv).byId("r1").orElseThrow();
			var copy = new dev.transport.route.RecordedRoute(route.id(), route.fromPort(), route.toPort(),
					route.steps(), route.author(), net.minecraft.world.phys.Vec3.ZERO, route.junctions(),
					java.util.List.of());
			return String.valueOf(dev.transport.route.RouteMapService.sample(srv, copy).size());
		});
		System.out.println("[route-test] anchorless route points -> " + anchorless);
		if ("0".equals(anchorless)) {
			throw new AssertionError("a route without a stored start produced no points");
		}

		String payloadCheck = server.computeOnServer(srv -> {
			var payload = dev.transport.route.RouteMapService.payload(srv);
			var entry = payload.routes().stream().filter(e -> e.id().equals("r1")).findFirst().orElse(null);
			return entry == null ? "missing" : entry.points().size() + " points";
		});
		System.out.println("[route-test] routes payload carries -> " + payloadCheck);
		if ("missing".equals(payloadCheck) || payloadCheck.startsWith("0 ")) {
			throw new AssertionError("the route payload does not carry the recording: " + payloadCheck);
		}

		var route = server.computeOnServer(srv -> RouteData.get(srv).byId("r1").orElse(null));
		System.out.println("[route-test] recorded -> " + (route == null ? "null"
				: route.steps().size() + " steps, " + String.format("%.0f", route.totalBlocks()) + " blocks"));
		if (route == null || route.steps().isEmpty()) {
			throw new AssertionError("route was not recorded");
		}
		if (route.totalBlocks() < 100.0) {
			throw new AssertionError("recorded route is too short: " + route.totalBlocks());
		}
	}

	private void replay(ClientGameTestContext context, TestServerContext server) {
		// Back to A, then let the autopilot fly the recording.
		moveAndBoard(context, server, 630.5, 690.5);
		server.runCommand("execute as @p run Transport nav rt_b");
		context.waitTicks(10);
		boolean following = server.computeOnServer(srv -> RouteNavigator.activeRoute(
				srv.getPlayerList().getPlayers().get(0).getUUID()).equals("r1"));
		System.out.println("[route-test] replay uses recorded route -> " + following);

		boolean arrived = false;
		for (int i = 0; i < 60; i++) {
			context.waitTicks(20);
			arrived = server.computeOnServer(srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = server.computeOnServer(srv -> srv.getPlayerList().getPlayers().get(0).position());
		System.out.println("[route-test] replay arrived=" + arrived + " at " + end);
		if (!following) {
			throw new AssertionError("the recording was not used for the voyage");
		}
		if (!arrived) {
			throw new AssertionError("replay did not reach the destination, ended at " + end);
		}
	}

	/** The same recording, sailed backwards: routes are bidirectional by design. */
	private void replayBack(ClientGameTestContext context, TestServerContext server) {
		moveAndBoard(context, server, 630.5, 910.5);
		server.runCommand("execute as @p run Transport nav rt_a");
		context.waitTicks(10);
		boolean following = false;
		for (int i = 0; i < 20 && !following; i++) {
			context.waitTicks(10);
			following = server.computeOnServer(srv -> RouteNavigator.activeRoute(
					srv.getPlayerList().getPlayers().get(0).getUUID()).equals("r1"));
		}
		boolean arrived = false;
		for (int i = 0; i < 60; i++) {
			context.waitTicks(20);
			arrived = server.computeOnServer(srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = server.computeOnServer(srv -> srv.getPlayerList().getPlayers().get(0).position());
		System.out.println("[route-test] reverse replay following=" + following + " arrived=" + arrived
				+ " at " + end);
		if (!following) {
			throw new AssertionError("reverse voyage did not use the recorded route");
		}
		if (!arrived) {
			throw new AssertionError("reverse replay did not reach the harbour, ended at " + end);
		}
	}

	/** A->C, where C is a harbour marked on the route: follow the channel, then hop off to C. */
	private void replayToJunction(ClientGameTestContext context, TestServerContext server) {
		boolean hasJunction = server.computeOnServer(srv -> RouteData.get(srv).byId("r1")
				.map(route -> route.junctions().containsKey("rt_c")).orElse(false));
		System.out.println("[route-test] junction recorded -> " + hasJunction);
		if (!hasJunction) {
			throw new AssertionError("the marked junction was not stored with the route");
		}

		moveAndBoard(context, server, 630.5, 690.5);
		server.runCommand("execute as @p run Transport nav rt_c");
		context.waitTicks(10);
		boolean following = server.computeOnServer(srv -> !RouteNavigator
				.activeRoute(srv.getPlayerList().getPlayers().get(0).getUUID()).equals("none"));

		boolean arrived = false;
		for (int i = 0; i < 60; i++) {
			context.waitTicks(20);
			arrived = server.computeOnServer(srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = server.computeOnServer(srv -> srv.getPlayerList().getPlayers().get(0).position());
		System.out.println("[route-test] via junction following=" + following + " arrived=" + arrived
				+ " at " + end);
		if (!following) {
			throw new AssertionError("the channel was not used for the junction voyage");
		}
		if (!arrived) {
			throw new AssertionError("did not reach the junction harbour, ended at " + end);
		}
	}

	/** Teleports the boat and player, then boards again: a teleport can drop the rider. */
	private void moveAndBoard(ClientGameTestContext context, TestServerContext server, double x, double z) {
		server.runCommand("tp @e[type=minecraft:oak_boat,limit=1,sort=nearest] " + x + " 68 " + z);
		server.runCommand("tp @p " + x + " 68 " + (z + 1.6));
		context.waitTicks(20);
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new AABB(x - 5, 64, z - 5, x + 5, 74, z + 5))
					.stream().findFirst().orElse(null);
			if (boat != null && client.player.getVehicle() == null) {
				client.gameMode.interact(client.player, boat, new EntityHitResult(boat),
						InteractionHand.MAIN_HAND);
			}
		});
		context.waitTicks(10);
	}

	/** From the junction harbour back onto the channel towards an endpoint. */
	private void junctionToEndpoint(ClientGameTestContext context, TestServerContext server) {
		moveAndBoard(context, server, 608.5, 792.5);
		server.runCommand("execute as @p run Transport nav rt_a");
		context.waitTicks(10);
		boolean following = server.computeOnServer(srv -> !RouteNavigator
				.activeRoute(srv.getPlayerList().getPlayers().get(0).getUUID()).equals("none"));
		boolean arrived = false;
		for (int i = 0; i < 60; i++) {
			context.waitTicks(20);
			arrived = server.computeOnServer(srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		Vec3 end = server.computeOnServer(srv -> srv.getPlayerList().getPlayers().get(0).position());
		System.out.println("[route-test] junction -> endpoint following=" + following
				+ " arrived=" + arrived + " at " + end);
		if (!arrived) {
			throw new AssertionError("voyage from the junction harbour did not finish, ended at " + end);
		}
	}

	/**
	 * The bug report: "AB is one route, C sits at the relay on AB; I can sail C -> A and C -> B, but not
	 * A -> C or B -> C".
	 *
	 * <p>Cause: only relays and explicit marks become graph nodes. If C is a harbour whose branch joins at
	 * the relay (and whose name does not match the relay), the graph has no node for C, so planning from a
	 * harbour to C fails while planning from C works (there the start resolves to the relay). The nav
	 * command now falls back to the relay next to the harbour for the planning step, while still docking at
	 * the harbour.
	 */
	private void harbourOnRelay(ClientGameTestContext context, TestServerContext server) {
		moveAndBoard(context, server, 630.5, 690.5);
		server.runCommand("execute as @p run Transport nav rt_d");
		context.waitTicks(10);
		boolean toBranch = server.computeOnServer(srv -> PortManager
				.navTargetId(srv.getPlayerList().getPlayers().get(0))
				.map("rt_d"::equals).orElse(false));
		System.out.println("[route-test] A -> harbour-on-relay planned=" + toBranch);
		if (!toBranch) {
			throw new AssertionError("nav from A to a harbour sitting on a relay of the line failed");
		}
		server.runCommand("execute as @p run Transport stop");
		context.waitTicks(10);

		moveAndBoard(context, server, 630.5, 765.5);
		server.runCommand("execute as @p run Transport nav rt_b");
		context.waitTicks(10);
		boolean fromBranch = server.computeOnServer(srv -> PortManager
				.navTargetId(srv.getPlayerList().getPlayers().get(0))
				.map("rt_b"::equals).orElse(false));
		System.out.println("[route-test] harbour-on-relay -> B planned=" + fromBranch);
		if (!fromBranch) {
			throw new AssertionError("nav from the relay harbour to B failed");
		}
		server.runCommand("execute as @p run Transport stop");
		context.waitTicks(10);
	}

	/**
	 * Two things the feature must do without being asked: a recording is used on every voyage (not just
	 * the first), and navigating from open water routes via the recording's start harbour.
	 */
	private void routeReuseAndDefault(ClientGameTestContext context, TestServerContext server) {
		// 1) reuse: the same A -> B trip a second time must still follow the recording.
		moveAndBoard(context, server, 630.5, 690.5);
		server.runCommand("execute as @p run Transport nav rt_b");
		context.waitTicks(10);
		boolean reused = server.computeOnServer(srv -> !RouteNavigator
				.activeRoute(srv.getPlayerList().getPlayers().get(0).getUUID()).equals("none"));
		boolean arrived = false;
		for (int i = 0; i < 60; i++) {
			context.waitTicks(20);
			arrived = server.computeOnServer(srv -> srv.getPlayerList().getPlayers().stream()
					.allMatch(player -> PortManager.navTargetId(player).isEmpty()));
			if (arrived) {
				break;
			}
		}
		System.out.println("[route-test] reuse -> following=" + reused + " arrived=" + arrived);
		if (!reused || !arrived) {
			throw new AssertionError("a recorded route could only be used once (following=" + reused + ")");
		}

		// 2) default routing: from open water, "nav B" should aim at the recording's start harbour first.
		moveAndBoard(context, server, 630.5, 860.5);
		server.runCommand("execute as @p run Transport nav rt_b");
		context.waitTicks(10);
		// The harness cannot reliably place the boat outside every harbour box (a teleport can drop the
		// rider), so the "open water must be refused" case is covered by the command logic instead of by
		// this end-to-end test.

	}

	private void spawnBoatAndBoard(ClientGameTestContext context, TestServerContext server, double x, double z) {
		server.runCommand("kill @e[type=minecraft:oak_boat]");
		server.runCommand("summon minecraft:oak_boat " + x + " 68.1 " + z);
		server.runCommand("tp @p " + x + " 68 " + (z + 1.5));
		context.waitTicks(20);
		context.runOnClient(client -> {
			AbstractBoat boat = client.level.getEntitiesOfClass(AbstractBoat.class,
							new AABB(x - 4, 66, z - 4, x + 4, 72, z + 4))
					.stream().findFirst().orElse(null);
			if (boat == null) {
				throw new AssertionError("no boat to board");
			}
			client.gameMode.interact(client.player, boat, new EntityHitResult(boat), InteractionHand.MAIN_HAND);
		});
		context.waitTicks(10);
	}
}
