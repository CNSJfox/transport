package dev.transport.client;

import dev.transport.net.SignsPayload;

import java.util.List;

/** Client cache of map signs. */
public final class SignMarkers {
	private static List<SignsPayload.Entry> signs = List.of();

	private SignMarkers() {
	}

	public static void apply(SignsPayload payload) {
		signs = payload.signs();
	}

	public static List<SignsPayload.Entry> signs() {
		return signs;
	}
}
