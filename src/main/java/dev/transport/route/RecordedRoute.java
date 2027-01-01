package dev.transport.route;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import java.util.List;

/**
 * A route an admin actually sailed, stored as a chain of "turn to this heading, then run this far".
 *
 * <p>Storing relative steps instead of absolute waypoints is the point: the same recording replays on a
 * rebuilt harbour, and it survives small edits to the port boxes. It also keeps a route tiny - a few
 * hundred steps for a kilometre of coastline, versus thousands of sampled positions.
 *
 * @param id      stable handle, e.g. {@code "north_to_south"}
 * @param fromPort harbour the recording started in
 * @param toPort   harbour it ended in
 * @param steps    heading (degrees) plus distance (blocks) pairs, in sailing order
 * @param author   who recorded it, shown by {@code /Transport route info}
 */
public record RecordedRoute(String id, String fromPort, String toPort, List<RouteStep> steps, String author,
		net.minecraft.world.phys.Vec3 start, java.util.Map<String, Double> junctions,
		java.util.List<net.minecraft.world.phys.Vec3> path) {
	public static final Codec<RecordedRoute> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.STRING.fieldOf("id").forGetter(RecordedRoute::id),
			Codec.STRING.fieldOf("from").forGetter(RecordedRoute::fromPort),
			Codec.STRING.fieldOf("to").forGetter(RecordedRoute::toPort),
			RouteStep.CODEC.listOf().fieldOf("steps").forGetter(RecordedRoute::steps),
			Codec.STRING.optionalFieldOf("author", "?").forGetter(RecordedRoute::author),
			dev.transport.util.AabbCodec.POSITION.optionalFieldOf("start")
					.xmap(opt -> opt.orElse(net.minecraft.world.phys.Vec3.ZERO), java.util.Optional::of)
					.forGetter(RecordedRoute::start),
			Codec.unboundedMap(Codec.STRING, Codec.DOUBLE).optionalFieldOf("junctions", java.util.Map.of())
					.forGetter(RecordedRoute::junctions),
			// Absolute sampled positions. Steering by position instead of by angle+distance removes the
			// cumulative drift a boat accumulates when its physics differ slightly from the recording run.
			net.minecraft.world.phys.Vec3.CODEC.listOf().optionalFieldOf("path", java.util.List.of())
					.forGetter(RecordedRoute::path)
	).apply(instance, RecordedRoute::new));

	public RecordedRoute {
		steps = List.copyOf(steps);
		junctions = java.util.Map.copyOf(junctions);
		path = List.copyOf(path);
	}

	/** World position reached after sailing {@code blocks} along the recording. */
	public net.minecraft.world.phys.Vec3 pointAt(double blocks) {
		net.minecraft.world.phys.Vec3 cursor = start;
		double remaining = blocks;
		for (RouteStep step : steps) {
			double run = Math.min(remaining, step.blocks());
			cursor = cursor.add(dev.transport.ship.NavMath.forward(step.yaw()).scale(run));
			remaining -= run;
			if (remaining <= 0.0) {
				break;
			}
		}
		return cursor;
	}

	public double totalBlocks() {
		double sum = 0.0;
		for (RouteStep step : steps) {
			sum += step.blocks();
		}
		return sum;
	}

	/**
	 * The same voyage sailed the other way.
	 *
	 * <p>Recording is inherently one-directional (an admin sails A to B), but a harbour route is not:
	 * a channel that works one way works back. Reversing is exact - walk the steps backwards and turn
	 * every heading by 180 degrees - so no re-recording is needed for the return trip.
	 */
	public RecordedRoute reversed() {
		java.util.List<RouteStep> flipped = new java.util.ArrayList<>(steps.size());
		for (int i = steps.size() - 1; i >= 0; i--) {
			RouteStep step = steps.get(i);
			flipped.add(new RouteStep((float) dev.transport.ship.NavMath.wrapDegrees(step.yaw() + 180.0),
					step.blocks()));
		}
		net.minecraft.world.phys.Vec3 end = pointAt(totalBlocks());
		java.util.Map<String, Double> flippedJunctions = new java.util.HashMap<>();
		junctions.forEach((port, arc) -> flippedJunctions.put(port, Math.max(0.0, totalBlocks() - arc)));
		java.util.List<net.minecraft.world.phys.Vec3> flippedPath = new java.util.ArrayList<>(path);
		java.util.Collections.reverse(flippedPath);
		return new RecordedRoute(id, toPort, fromPort, flipped, author, end, flippedJunctions, flippedPath);
	}

	/** One leg: sail on {@code yaw} for {@code blocks} blocks. */
	public record RouteStep(float yaw, double blocks) {
		public static final Codec<RouteStep> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.FLOAT.fieldOf("yaw").forGetter(RouteStep::yaw),
				Codec.DOUBLE.fieldOf("blocks").forGetter(RouteStep::blocks)
		).apply(instance, RouteStep::new));
	}
}
