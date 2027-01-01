package dev.transport.client;

import dev.transport.net.LinesPayload;

import java.util.List;

/** Client cache of named lines. */
public final class LineMarkers {
	private static List<LinesPayload.Entry> lines = List.of();

	private LineMarkers() {
	}

	public static void apply(LinesPayload payload) {
		lines = payload.lines();
	}

	public static List<LinesPayload.Entry> lines() {
		return lines;
	}
}
