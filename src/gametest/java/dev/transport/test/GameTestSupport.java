package dev.transport.test;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;

import java.io.IOException;
import java.nio.file.Files;

/** Small helpers shared by the client gametests. */
final class GameTestSupport {
	private GameTestSupport() {
	}

	/**
	 * Creates {@code <gameDir>/saves} before a test asks for a world.
	 *
	 * <p>Client gametests run in a freshly cleared run directory, and the save root is not part of what
	 * the launcher recreates. World creation then fails with
	 * {@code NoSuchFileException: .../saves/World} - an error that looks like a broken mod but is
	 * really just a missing folder. Doing it on the client thread immediately before world creation is
	 * the one place that cannot race with run-directory setup.
	 */
	static void ensureSaveRoot(ClientGameTestContext context) {
		context.runOnClient(client -> {
			try {
				Files.createDirectories(client.getLevelSource().getBaseDir());
			} catch (IOException e) {
				throw new RuntimeException("could not create the save root", e);
			}
		});
	}

	/**
	 * Asserts the airport defaults: a 20 x 20 footprint, 10 blocks tall starting at the marker's Y, and the
	 * happy ghast parking 3 blocks above the marker. Pure server data, so it needs no ghast and no map.
	 *
	 * <p>The player is teleported to a far corner first, so the airport cannot interfere with whatever
	 * geometry the calling test builds near spawn.
	 */
	static void checkAirportGeometry(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("tp @p 400 80 400 0 0");
		context.waitTicks(20);
		// `airport create` reads the caller's position, so it must run as the player, not as the console.
		server.runCommand("execute as @p at @p run Transport airport create airtest air_test");
		context.waitTicks(10);
		var airport = server.computeOnServer(srv ->
				dev.transport.port.PortManager.byId(srv, "airtest").orElse(null));
		boolean flagged = server.computeOnServer(srv ->
				dev.transport.port.PortManager.isAirport(srv, "airtest"));
		if (airport == null || !flagged) {
			throw new AssertionError("airport was not stored as an airport");
		}
		var area = airport.area();
		System.out.println("[transport-test] airport box " + area.getXsize() + " x " + area.getYsize()
				+ " x " + area.getZsize() + " y=" + area.minY + ".." + area.maxY
				+ " dock=" + airport.dock().getX() + "," + airport.dock().getY() + ","
				+ airport.dock().getZ());
		if (Math.abs(area.getXsize() - 20.0) > 1.0E-6 || Math.abs(area.getZsize() - 20.0) > 1.0E-6
				|| Math.abs(area.getYsize() - 10.0) > 1.0E-6) {
			throw new AssertionError("airport should be a 20x20 footprint, 10 tall, got "
					+ area.getXsize() + " x " + area.getYsize() + " x " + area.getZsize());
		}
		// The marker Y is whatever the player's Y was when the command ran (they are teleported into the
		// air and fall), so assert the relations instead of fixed world coordinates.
		if (airport.dock().getX() != 400 || airport.dock().getZ() != 400) {
			throw new AssertionError("ghast should park above the marker at x/z 400, dock="
					+ airport.dock().getX() + "," + airport.dock().getY() + ","
					+ airport.dock().getZ());
		}
		if (Math.abs(area.minY - (airport.dock().getY() - 3.0)) > 1.0E-6) {
			throw new AssertionError("airport box should start 3 blocks below the parking spot, got minY="
					+ area.minY + " dockY=" + airport.dock().getY());
		}
		if (Math.abs(area.getCenter().x - (airport.dock().getX() + 0.5)) > 1.0E-6
				|| Math.abs(area.getCenter().z - (airport.dock().getZ() + 0.5)) > 1.0E-6) {
			throw new AssertionError("airport box should be centred on the parking spot");
		}
		server.runCommand("Transport port delete airtest");
		context.waitTicks(5);
		if (server.computeOnServer(srv ->
				dev.transport.port.PortManager.isAirport(srv, "airtest"))) {
			throw new AssertionError("the airport flag survived deleting the airport");
		}
	}
}
