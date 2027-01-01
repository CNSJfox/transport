package dev.transport.route;

import com.mojang.serialization.Codec;

import java.util.Locale;

/**
 * What a hand-drawn line describes.
 *
 * <p>The networks are drawn by different people for different purposes - a sea channel follows water,
 * an air corridor follows nothing but two airports - so they are stored separately and can be shown
 * separately on the map. {@link #FREE} is the catch-all layer for drawings that belong to no network
 * (areas, annotations, planning sketches). Unknown or missing values load as {@link #SEA}, which keeps
 * maps drawn before this field existed working unchanged.
 */
public enum SketchKind {
	SEA,
	AIR,
	FOOTPATH,
	RAILWAY,
	/** 区划图层：不属于任何交通网络的手绘（区域、标注、规划草图）。 */
	FREE;

	public static final Codec<SketchKind> CODEC = Codec.STRING.xmap(
			name -> switch (name == null ? "" : name.toLowerCase(Locale.ROOT)) {
				case "air" -> AIR;
				case "footpath" -> FOOTPATH;
				case "railway" -> RAILWAY;
				case "free" -> FREE;
				default -> SEA;
			},
			kind -> kind.name().toLowerCase(Locale.ROOT));

	/** Read from a command or a packet where an unknown string means "sea". */
	public static SketchKind of(String value) {
		return switch (value == null ? "" : value.toLowerCase(Locale.ROOT)) {
			case "air" -> AIR;
			case "footpath" -> FOOTPATH;
			case "railway" -> RAILWAY;
			case "free" -> FREE;
			default -> SEA;
		};
	}

	public SketchKind next() {
		return values()[(ordinal() + 1) % values().length];
	}
}
