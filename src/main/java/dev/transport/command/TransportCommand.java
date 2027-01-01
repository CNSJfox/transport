package dev.transport.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import dev.transport.util.Localizer;
import dev.transport.TransportConfig;
import dev.transport.port.Geo;
import dev.transport.port.Port;
import dev.transport.port.PortManager;
import dev.transport.util.Tr;
import dev.transport.preload.ChunkPreloader;
import dev.transport.ship.PortOutlines;
import dev.transport.ship.ShipTracker;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Command tree, rooted at {@code /Transport}.
 *
 * <p>Layout:
 * <pre>
 * /Transport help | list | info &lt;id&gt; | nav &lt;id&gt; | stop | autopilot [on|off]
 *            port create &lt;id&gt; &lt;x1 y1 z1 x2 y2 z2&gt; &lt;名称&gt;
 *            port create &lt;id&gt; &lt;名称&gt;
 *            port setpos &lt;id&gt; &lt;x1 y1 z1 x2 y2 z2&gt;
 *            port rename &lt;id&gt; &lt;名称&gt;
 *            port delete &lt;id&gt;
 *            minecart [倍率] | reload | debug | chunktest | chunkcheck
 * </pre>
 *
 * <p>Only the exact literal {@code /Transport} is registered. Brigadier literals are case-sensitive,
 * so {@code /transport}, {@code /TRANSPORT} and mixed case are unknown commands by design; a single
 * root also keeps tab-completion free of duplicate entries.
 */
public final class TransportCommand {
	/** Tier 2: gameplay management (ports, minecart). */
	private static final Predicate<CommandSourceStack> GM =
			source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
	/** Tier 3: server maintenance (config reload, diagnostics, self-tests). */
	private static final Predicate<CommandSourceStack> ADMIN =
			source -> source.permissions().hasPermission(Permissions.COMMANDS_ADMIN);
	/**
	 * Route work only (recording, relaying, deleting lines). Operators pass implicitly, plus anyone on the
	 * {@code /Transport editor} roster, so a builder can maintain the network without GM commands.
	 */
	private static final Predicate<CommandSourceStack> ROUTE_EDITOR = source ->
			dev.transport.permission.RouteEditors.canEdit(source.getServer(), source.getPlayer());

	/**
	 * Coordinate suggestions: pressing TAB on an x/y/z argument fills in the command source's own
	 * coordinate, which is the number people actually want - they are standing where they mean.
	 */
	private static SuggestionProvider<CommandSourceStack> coordinate(String axis) {
		return (context, builder) -> {
			Vec3 at = context.getSource().getPosition();
			double value = switch (axis) {
				case "x" -> at.x;
				case "y" -> at.y;
				default -> at.z;
			};
			return SharedSuggestionProvider.suggest(new String[]{Tr.num(value, 2)}, builder);
		};
	}

	private static final SuggestionProvider<CommandSourceStack> SUGGEST_X = coordinate("x");
	private static final SuggestionProvider<CommandSourceStack> SUGGEST_Y = coordinate("y");
	private static final SuggestionProvider<CommandSourceStack> SUGGEST_Z = coordinate("z");

	private static final SuggestionProvider<CommandSourceStack> PORT_IDS =
			(context, builder) -> SharedSuggestionProvider.suggest(
					PortManager.all(context.getSource().getServer()).stream().map(Port::id).toList(), builder);

	/** Sea harbours only: airports are flown, not sailed. */
	private static final SuggestionProvider<CommandSourceStack> SEA_PORT_IDS =
			(context, builder) -> SharedSuggestionProvider.suggest(
					PortManager.all(context.getSource().getServer()).stream()
							.filter(port -> !PortManager.isAirport(context.getSource().getServer(), port.id()))
							.map(Port::id).toList(), builder);

	/** Airports only. */
	private static final SuggestionProvider<CommandSourceStack> AIRPORT_IDS =
			(context, builder) -> SharedSuggestionProvider.suggest(
					PortManager.airports(context.getSource().getServer()).stream()
							.map(Port::id).toList(), builder);

	/** Online player names, for adding someone to the route-editor roster. */
	private static final SuggestionProvider<CommandSourceStack> ONLINE_PLAYERS =
			(context, builder) -> SharedSuggestionProvider.suggest(
					context.getSource().getServer().getPlayerList().getPlayers().stream()
							.map(player -> player.getScoreboardName()).toList(), builder);

	/** Current roster names, for removing an editor. */
	private static final SuggestionProvider<CommandSourceStack> EDITOR_NAMES =
			(context, builder) -> SharedSuggestionProvider.suggest(
					dev.transport.permission.RouteEditors.get(context.getSource().getServer()).names(),
					builder);

	/** Waypoint ids, for linking and editing. */
	private static final SuggestionProvider<CommandSourceStack> WAYPOINT_IDS =
			(context, builder) -> SharedSuggestionProvider.suggest(
					dev.transport.route.WaypointData.get(context.getSource().getServer()).waypointList()
							.stream().map(dev.transport.route.WaypointData.Waypoint::id).toList(), builder);

	/** Line ids. */
	private static final SuggestionProvider<CommandSourceStack> LINE_IDS =
			(context, builder) -> SharedSuggestionProvider.suggest(
					dev.transport.route.LineData.get(context.getSource().getServer()).lineList()
							.stream().map(dev.transport.route.LineData.Line::id).toList(), builder);

	/**
	 * 铁路线：id + 名称都作为补全项。
	 *
	 * <p>指令支持"id / 名称 / 唯一前缀"三种写法，补全也要把这些都列出来，
	 * 否则玩家改完名（比如改成 {@code A}）以后根本发现不了名字也能当参数。
	 */
	private static final SuggestionProvider<CommandSourceStack> RAIL_LINE_IDS =
			(context, builder) -> {
				// 补全里把"名称"和"id"分开：
				//   · 名称排前面，带 tooltip「名称」；id 排后面，带 tooltip「id」；
				//   · 玩家已经打了引号（"…）时只补名称，避免 id 混进来；
				//   · 名称含中文/空格时自动加引号（插入后就是合法参数）。
				boolean quoted = builder.getRemaining().startsWith("\"");
				var lines = dev.transport.route.RailLineData.get(context.getSource().getServer()).lines();
				if (!quoted) {
					for (var line : lines) {
						if (!line.displayName().equals(line.id())) {
							builder.suggest(quoteIfNeeded(line.displayName()),
									net.minecraft.network.chat.Component.translatable("transport.suggest.name"));
						}
					}
				}
				for (var line : lines) {
					builder.suggest(line.id(), net.minecraft.network.chat.Component.literal("id"));
				}
				return builder.buildFuture();
			};

	/** Recorded segment ids. */
	private static final SuggestionProvider<CommandSourceStack> ROUTE_IDS =
			(context, builder) -> SharedSuggestionProvider.suggest(
					dev.transport.route.RouteData.get(context.getSource().getServer()).routeList()
							.stream().map(dev.transport.route.RecordedRoute::id).toList(), builder);

	/** 站点名补全：依赖前面的 &lt;线路&gt; 参数。 */
	private static final SuggestionProvider<CommandSourceStack> RAIL_STATION_NAMES =
			(context, builder) -> {
				try {
					String lineToken = StringArgumentType.getString(context, "id");
					var line = dev.transport.route.RailLineData
							.get(context.getSource().getServer()).resolve(lineToken);
					if (line != null) {
						for (var station : line.stationsOrEmpty()) {
							builder.suggest(quoteIfNeeded(station.name()),
									net.minecraft.network.chat.Component.translatable("transport.suggest.station"));
						}
					}
				} catch (IllegalArgumentException ignored) {
					// 还没有线路参数：不提供补全。
				}
				return builder.buildFuture();
			};

	/**
	 * 补全值里的引号处理：{@code string()} 参数只接受 ASCII 未加引号字符串，
	 * 中文或带空格的名称必须加引号才能解析，所以补全时直接把引号带进建议里。
	 */
	private static String quoteIfNeeded(String value) {
		if (value == null || value.isEmpty()) {
			return "";
		}
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c > 0x7F || Character.isWhitespace(c) || c == '"') {
				return "\"" + value.replace("\"", "") + "\"";
			}
		}
		return value;
	}

	private TransportCommand() {
	}

	/**
	 * Registers the single root literal {@code /Transport}.
	 *
	 * <p>One root only: the lowercase alias would show up twice under {@code /t} tab-completion, and
	 * anything case-insensitive is not worth the wrapper it would need.
	 */
	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(build("Transport"));
	}

	private static LiteralArgumentBuilder<CommandSourceStack> buildLine() {
		LiteralArgumentBuilder<CommandSourceStack> node = Commands.literal("line").requires(ROUTE_EDITOR);
		node.then(Commands.literal("create")
				.then(Commands.argument("id", StringArgumentType.word())
						.then(Commands.argument("name", StringArgumentType.greedyString())
								.executes(context -> lineCreate(context.getSource(),
										StringArgumentType.getString(context, "id"),
										StringArgumentType.getString(context, "name"))))));
		node.then(Commands.literal("extend")
				.then(Commands.argument("line", StringArgumentType.word()).suggests(LINE_IDS)
						.then(Commands.argument("segment", StringArgumentType.word()).suggests(ROUTE_IDS)
								.executes(context -> lineExtend(context.getSource(),
										StringArgumentType.getString(context, "line"),
										StringArgumentType.getString(context, "segment"), false))
								.then(Commands.literal("reverse")
										.executes(context -> lineExtend(context.getSource(),
												StringArgumentType.getString(context, "line"),
												StringArgumentType.getString(context, "segment"), true))))));
		node.then(Commands.literal("insert")
				.then(Commands.argument("line", StringArgumentType.word()).suggests(LINE_IDS)
						.then(Commands.argument("after", StringArgumentType.word()).suggests(ROUTE_IDS)
								.then(Commands.argument("segment", StringArgumentType.word()).suggests(ROUTE_IDS)
										.executes(context -> lineInsert(context.getSource(),
												StringArgumentType.getString(context, "line"),
												StringArgumentType.getString(context, "after"),
												StringArgumentType.getString(context, "segment")))))));
		node.then(Commands.literal("detach")
				.then(Commands.argument("line", StringArgumentType.word()).suggests(LINE_IDS)
						.then(Commands.argument("segment", StringArgumentType.word()).suggests(ROUTE_IDS)
								.executes(context -> lineDetach(context.getSource(),
										StringArgumentType.getString(context, "line"),
										StringArgumentType.getString(context, "segment"))))));
		node.then(Commands.literal("rename")
				.then(Commands.argument("line", StringArgumentType.word()).suggests(LINE_IDS)
						.then(Commands.argument("name", StringArgumentType.greedyString())
								.executes(context -> lineRename(context.getSource(),
										StringArgumentType.getString(context, "line"),
										StringArgumentType.getString(context, "name"))))));
		node.then(Commands.literal("delete")
				.then(Commands.argument("line", StringArgumentType.word()).suggests(LINE_IDS)
						.executes(context -> lineDelete(context.getSource(),
								StringArgumentType.getString(context, "line")))));
		node.then(Commands.literal("list")
				.executes(context -> lineList(context.getSource())));
		node.then(Commands.literal("info")
				.then(Commands.argument("line", StringArgumentType.word()).suggests(LINE_IDS)
						.executes(context -> lineInfo(context.getSource(),
								StringArgumentType.getString(context, "line")))));
		return node;
	}
	private static LiteralArgumentBuilder<CommandSourceStack> build(String name) {
		return Commands.literal(name)
				.executes(context -> list(context.getSource()))
				.then(Commands.literal("help")
						.executes(context -> helpRoot(context.getSource()))
						.then(Commands.literal("player")
								.executes(context -> helpPlayer(context.getSource())))
						.then(Commands.literal("build")
								.executes(context -> helpBuild(context.getSource()))
								.then(Commands.literal("port")
										.executes(context -> helpBuildPort(context.getSource())))
								.then(Commands.literal("route")
										.executes(context -> helpBuildRoute(context.getSource())))
								.then(Commands.literal("airport")
										.executes(context -> helpBuildAirport(context.getSource())))
								.then(Commands.literal("rail")
										.executes(context -> helpBuildRail(context.getSource())))
								.then(Commands.literal("drawing")
										.executes(context -> helpBuildDrawing(context.getSource()))))
						.then(Commands.literal("system")
								.executes(context -> helpSystem(context.getSource()))))
				.then(buildGoShortcut())
				.then(buildRide())
				.then(buildMethod())
				.then(buildAuto())
				.then(buildDrawing())
				.then(buildSystem())
				;
	}

	/**
	 * 所有玩家都能用的铁路导航入口（免 GM）。
	 *
	 * <p>{@code /Transport drawing railline …} 整棵树要求 GM，普通玩家（尤其没装客户端模组的）
	 * 连"我在哪、下一站去哪"都查不了。这里给一个免权限短入口，逻辑完全复用 {@link #railLineHere}。
	 */
	/** 取整串的第一个词（支持 "带空格的名字" 这种引号写法）。 */
	private static String firstToken(String raw) {
		String text = raw.trim();
		if (text.startsWith("\"")) {
			int end = closingQuote(text, 1);
			if (end > 0) {
				return stripQuotes(text.substring(0, end + 1));
			}
		}
		int space = text.indexOf(' ');
		return space < 0 ? text : text.substring(0, space);
	}

	/** 取整串去掉第一个词后剩下的部分。 */
	private static String restAfterFirst(String raw) {
		String text = raw.trim();
		int consumed;
		if (text.startsWith("\"")) {
			int end = closingQuote(text, 1);
			consumed = end > 0 ? end + 1 : text.length();
		} else {
			int space = text.indexOf(' ');
			consumed = space < 0 ? text.length() : space;
		}
		return text.substring(consumed).trim();
	}

	/** 取整串的最后一个词。 */
	private static String lastToken(String raw) {
		String text = raw.trim();
		if (text.endsWith("\"")) {
			int start = text.lastIndexOf(" \"");
			if (start >= 0) {
				return stripQuotes(text.substring(start + 1).trim());
			}
			return stripQuotes(text);
		}
		int space = text.lastIndexOf(' ');
		return space < 0 ? text : text.substring(space + 1);
	}

	/** 取整串去掉最后一个词后剩下的部分。 */
	private static String beforeLast(String raw) {
		String text = raw.trim();
		if (text.endsWith("\"")) {
			int start = text.lastIndexOf(" \"");
			return start >= 0 ? text.substring(0, start).trim() : "";
		}
		int space = text.lastIndexOf(' ');
		return space < 0 ? "" : text.substring(0, space).trim();
	}

	private static String stripQuotes(String token) {
		if (token.length() >= 2 && token.startsWith("\"") && token.endsWith("\"")) {
			return token.substring(1, token.length() - 1).replace("\\\"", "\"");
		}
		return token;
	}

	private static int closingQuote(String text, int from) {
		for (int i = from; i < text.length(); i++) {
			if (text.charAt(i) == '"' && text.charAt(i - 1) != '\\') {
				return i;
			}
		}
		return -1;
	}

	private static int trailingInt(String raw, int fallback) {
		String trimmed = raw.trim();
		if (trimmed.isEmpty()) {
			return fallback;
		}
		try {
			return Integer.parseInt(trimmed);
		} catch (NumberFormatException ignored) {
			return fallback;
		}
	}

	/** 取整串的第一个词（旧名保留给上方调用）。 */
	private static LiteralArgumentBuilder<CommandSourceStack> buildRail() {
		// 短路径：日常操作都收在 /Transport rail 下，不用每次都敲 drawing railline + 记 id。
		return Commands.literal("rail")
				.executes(context -> railShortHelp(context.getSource()))
				.then(Commands.literal("here")
						.executes(context -> railLineHere(context.getSource(), null))
						.then(Commands.argument("id", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
								.executes(context -> railLineHere(context.getSource(),
										StringArgumentType.getString(context, "id")))))
				.then(Commands.literal("create").requires(GM)
						.executes(context -> railLineCreate(context.getSource(), "", 0))
						.then(Commands.argument("radius", IntegerArgumentType.integer(16, 512))
								.executes(context -> railLineCreate(context.getSource(), "",
										IntegerArgumentType.getInteger(context, "radius"))))
						.then(Commands.argument("name", StringArgumentType.greedyString())
								.executes(context -> railLineCreate(context.getSource(),
										StringArgumentType.getString(context, "name"), 0))))
				.then(Commands.literal("speed")
						.executes(context -> railSpeedCommand(context.getSource(), null))
						.then(Commands.literal("auto")
								.executes(context -> railSpeedCommand(context.getSource(), -1)))
						.then(Commands.argument("value", IntegerArgumentType.integer(1, 1000))
								.executes(context -> railSpeedCommand(context.getSource(),
										IntegerArgumentType.getInteger(context, "value")))))
				.then(Commands.literal("on")
						.executes(context -> railAutopilot(context.getSource(), true)))
				.then(Commands.literal("off")
						.executes(context -> railAutopilot(context.getSource(), false)))
				.then(Commands.literal("info").requires(GM)
						.executes(context -> railQuickInfo(context.getSource()))
						.then(Commands.argument("line", StringArgumentType.greedyString())
								.suggests(RAIL_LINE_IDS)
								.executes(context -> railLineInfo(context.getSource(),
										StringArgumentType.getString(context, "line")))))
				.then(Commands.literal("map")
						.executes(context -> railMapArt(context.getSource(), null))
						.then(Commands.argument("line", StringArgumentType.greedyString())
								.suggests(RAIL_LINE_IDS)
								.executes(context -> railMapArt(context.getSource(),
										StringArgumentType.getString(context, "line")))))
				.then(Commands.literal("list").requires(GM)
						.executes(context -> railLineList(context.getSource())))
				.then(Commands.literal("station").requires(GM)
						.then(Commands.literal("remove")
								.then(Commands.argument("name", StringArgumentType.greedyString())
										.suggests(RAIL_CURRENT_STATIONS)
										.executes(context -> railQuickStationRemove(context.getSource(),
												StringArgumentType.getString(context, "name")))))
						.then(Commands.literal("list")
								.executes(context -> railQuickStationList(context.getSource())))
						.then(Commands.argument("name", StringArgumentType.greedyString())
								.executes(context -> railQuickStation(context.getSource(),
										StringArgumentType.getString(context, "name")))))
				.then(Commands.literal("lock").requires(GM)
						.executes(context -> railQuickLock(context.getSource(), true)))
				.then(Commands.literal("unlock").requires(GM)
						.executes(context -> railQuickLock(context.getSource(), false)))
				.then(Commands.literal("go")
						.executes(context -> railQuickGoList(context.getSource()))
						.then(Commands.argument("station", StringArgumentType.greedyString())
								.suggests(RAIL_CURRENT_STATIONS)
								.executes(context -> railQuickGo(context.getSource(),
										StringArgumentType.getString(context, "station")))))
				.then(Commands.literal("stop")
						.executes(context -> railLineStationCancel(context.getSource())))
				.then(Commands.literal("on")
						.executes(context -> railFollow(context.getSource(), true)))
				.then(Commands.literal("off")
						.executes(context -> railFollow(context.getSource(), false)));
	}

		/** /Transport rail 的简短说明：8 条短指令，玩家不用记长路径。 */
	private static int railShortHelp(CommandSourceStack source) {
		line(source, Tr.of("railline.rail_help_title"), ChatFormatting.GOLD);
		line(source, Tr.of("railline.rail_help_line1"), ChatFormatting.GRAY);
		line(source, Tr.of("railline.rail_help_line2"), ChatFormatting.GRAY);
		line(source, Tr.of("railline.rail_help_line3"), ChatFormatting.GRAY);
		line(source, Tr.of("railline.rail_help_line4"), ChatFormatting.GRAY);
		return 1;
	}

	/** 最近线路提示（无线路 / 无铁轨）的节流间隔：同一个玩家 5 秒最多提示一次。 */
	private static final long NO_LINE_NOTICE_INTERVAL_MS = 5000L;
	private static final java.util.Map<java.util.UUID, Long> NO_LINE_NOTICE = new java.util.HashMap<>();

	/**
	 * 发送「附近没有线路 / 没有铁轨」的失败提示，并对玩家按 5 秒节流。
	 *
	 * <p>这些提示不仅会在真正执行指令时出现，补全 provider 每次 Tab 都会调用 {@link #nearestRailLine}
	 * （没有缓存），不节流的话在命令框里按补全就会一直刷聊天栏。控制台/命令方块不受影响。
	 */
	private static void replyNoLine(CommandSourceStack source, String key) {
		var player = source.getPlayer();
		if (player != null) {
			long now = System.currentTimeMillis();
			Long last = NO_LINE_NOTICE.get(player.getUUID());
			if (last != null && now - last < NO_LINE_NOTICE_INTERVAL_MS) {
				return;
			}
			if (NO_LINE_NOTICE.size() > 1024) {
				NO_LINE_NOTICE.clear();
			}
			NO_LINE_NOTICE.put(player.getUUID(), now);
		}
		Localizer.replyFailure(source, Tr.of(key));
	}

	/** 线段探测结果：到连续折线（线段投影）的距离平方 + 该处前进方向（已考虑 reversed）。 */
	private record SegmentProbe(double distSq, double dirX, double dirZ) {
		boolean aligned(double moveX, double moveZ) {
			return dirX != 0.0 || dirZ != 0.0 ? moveX * dirX + moveZ * dirZ > 0.3 : false;
		}
	}

	/**
	 * 命令源附近（16 格内）最近的线路；找不到返回 null（提示已按 5 秒节流）。
	 *
	 * <p>与客户端 RailAccess 保持同一套选线规则：站在/坐在矿车上时先用脚下铁轨方块精准匹配线路
	 * （3D 距离 ≤2.5 格），双线并行不会因为“最近顶点”抖动选错轨道；走动时优先选前进方向一致的线路；
	 * 否则按到连续线段的投影距离选最近的线路（不是只看顶点）。
	 */
	private static dev.transport.route.RailLineData.RailLine nearestRailLine(CommandSourceStack source) {
		Vec3 origin = source.getPosition();
		double px = origin.x;
		double py = origin.y;
		double pz = origin.z;
		double moveX = 0.0;
		double moveZ = 0.0;
		boolean moving = false;
		BlockPos base = null;
		Entity entity = source.getEntity();
		if (entity != null) {
			Entity vehicle = entity.getVehicle() != null ? entity.getVehicle() : entity;
			Vec3 velocity = vehicle.getDeltaMovement();
			px = vehicle.getX();
			py = vehicle.getY();
			pz = vehicle.getZ();
			base = vehicle.blockPosition();
			double speed = Math.hypot(velocity.x, velocity.z);
			if (speed > 0.05) {
				moving = true;
				moveX = velocity.x / speed;
				moveZ = velocity.z / speed;
			} else {
				// 矿车停着（或没坐矿车）时按玩家朝向决定前进方向（与客户端 RailAccess 一致）。
				Vec3 look = entity.getLookAngle();
				double length = Math.hypot(look.x, look.z);
				if (length > 0.05) {
					moving = true;
					moveX = look.x / length;
					moveZ = look.z / length;
				}
			}
		}
		String dimension = source.getLevel().dimension().identifier().toString();
		BlockPos railBlock = null;
		if (base != null) {
			for (int dy = 0; dy >= -2; dy--) {
				BlockPos candidate = base.offset(0, dy, 0);
				if (source.getLevel().getBlockState(candidate).getBlock() instanceof BaseRailBlock) {
					railBlock = candidate;
					break;
				}
			}
		}
		var lines = dev.transport.route.RailLineData.get(source.getServer()).lines();
		dev.transport.route.RailLineData.RailLine best = null;
		if (railBlock != null) {
			double bestDistance = 2.5 * 2.5;
			double bestAligned = Double.MAX_VALUE;
			dev.transport.route.RailLineData.RailLine aligned = null;
			for (var line : lines) {
				if (!line.dimension().equals(dimension)) {
					continue;
				}
				SegmentProbe probe = probeTrack(line, railBlock);
				if (probe == null) {
					continue;
				}
				if (moving && probe.aligned(moveX, moveZ) && probe.distSq() < bestAligned) {
					bestAligned = probe.distSq();
					aligned = line;
				}
				if (probe.distSq() < bestDistance) {
					bestDistance = probe.distSq();
					best = line;
				}
			}
			if (aligned != null) {
				best = aligned;
			}
		}
		if (best == null) {
			double bestDistance = 16.0 * 16.0;
			double bestAligned = Double.MAX_VALUE;
			dev.transport.route.RailLineData.RailLine aligned = null;
			for (var line : lines) {
				if (!line.dimension().equals(dimension)) {
					continue;
				}
				SegmentProbe probe = probeLine(line, px, pz);
				if (probe.distSq() > bestDistance) {
					continue;
				}
				if (moving && probe.aligned(moveX, moveZ) && probe.distSq() < bestAligned) {
					bestAligned = probe.distSq();
					aligned = line;
				}
				if (probe.distSq() < bestDistance) {
					bestDistance = probe.distSq();
					best = line;
				}
			}
			if (aligned != null) {
				best = aligned;
			}
		}
		if (best == null) {
			replyNoLine(source, "railline.quick_no_line");
		}
		return best;
	}

	/** 到连续折线的最近距离（线段投影），方向按线路 reversed 处理。 */
	private static SegmentProbe probeLine(dev.transport.route.RailLineData.RailLine line,
			double x, double z) {
		var points = line.points();
		if (points.isEmpty()) {
			return new SegmentProbe(Double.MAX_VALUE, 0.0, 0.0);
		}
		if (points.size() == 1) {
			var point = points.get(0);
			double dx = point.x() + 0.5 - x;
			double dz = point.z() + 0.5 - z;
			return new SegmentProbe(dx * dx + dz * dz, 0.0, 0.0);
		}
		double best = Double.MAX_VALUE;
		double bestDirX = 0.0;
		double bestDirZ = 0.0;
		for (int i = 0; i + 1 < points.size(); i++) {
			var a = points.get(i);
			var b = points.get(i + 1);
			double ax = a.x() + 0.5;
			double az = a.z() + 0.5;
			double sx = b.x() - a.x();
			double sz = b.z() - a.z();
			double lengthSq = sx * sx + sz * sz;
			double t = lengthSq < 1.0e-9 ? 0.0
					: Math.max(0.0, Math.min(1.0, ((x - ax) * sx + (z - az) * sz) / lengthSq));
			double qx = ax + sx * t;
			double qz = az + sz * t;
			double dx = x - qx;
			double dz = z - qz;
			double distance = dx * dx + dz * dz;
			if (distance < best) {
				best = distance;
				double length = Math.sqrt(lengthSq);
				if (length > 1.0e-9) {
					bestDirX = sx / length;
					bestDirZ = sz / length;
				} else {
					bestDirX = 0.0;
					bestDirZ = 0.0;
				}
			}
		}
		if (line.reversed()) {
			bestDirX = -bestDirX;
			bestDirZ = -bestDirZ;
		}
		return new SegmentProbe(best, bestDirX, bestDirZ);
	}

	/** 脚下铁轨方块到线路点的最近距离（3D，≤2.5 格才算这条铁轨）。 */
	private static SegmentProbe probeTrack(dev.transport.route.RailLineData.RailLine line,
			BlockPos rail) {
		double best = 2.5 * 2.5;
		double bestDirX = 0.0;
		double bestDirZ = 0.0;
		var points = line.points();
		for (int i = 0; i < points.size(); i++) {
			var point = points.get(i);
			double dx = point.x() - rail.getX();
			double dy = point.y() - rail.getY();
			double dz = point.z() - rail.getZ();
			double distance = dx * dx + dy * dy + dz * dz;
			if (distance <= best) {
				best = distance;
				if (i + 1 < points.size()) {
					var next = points.get(i + 1);
					bestDirX = next.x() - point.x();
					bestDirZ = next.z() - point.z();
				} else if (i > 0) {
					var previous = points.get(i - 1);
					bestDirX = point.x() - previous.x();
					bestDirZ = point.z() - previous.z();
				} else {
					bestDirX = 0.0;
					bestDirZ = 0.0;
				}
			}
		}
		if (best > 2.5 * 2.5) {
			return null;
		}
		double length = Math.hypot(bestDirX, bestDirZ);
		if (length > 1.0e-9) {
			bestDirX /= length;
			bestDirZ /= length;
			if (line.reversed()) {
				bestDirX = -bestDirX;
				bestDirZ = -bestDirZ;
			}
		} else {
			bestDirX = 0.0;
			bestDirZ = 0.0;
		}
		return new SegmentProbe(best, bestDirX, bestDirZ);
	}

	/** /Transport rail station &lt;站名&gt;：把脚下位置（它所属线路最近点）设成站。 */
	private static int railQuickStationRemove(CommandSourceStack source, String name) {
		var line = nearestRailLine(source);
		if (line == null) {
			return 0;
		}
		return railLineStationRemove(source, line.id(), name);
	}

	private static int railQuickStationList(CommandSourceStack source) {
		var line = nearestRailLine(source);
		if (line == null) {
			return 0;
		}
		return railLineStationList(source, line.id());
	}

	/** `/Transport method rail info`：诊断脚下这段轨道到底连通多长、附近还剩多少没纳入。 */
	/** `/Transport method rail on|off`：玩家自己开关铁路自动驾驶。 */
	private static int railAutopilot(CommandSourceStack source, boolean enabled) {
		var player = source.getPlayer();
		if (player == null) {
			return 0;
		}
		dev.transport.route.RailFollower.toggle(player.getUUID(), enabled);
		Localizer.reply(source, Tr.of(enabled ? "railline.auto_on" : "railline.auto_off")
				.withStyle(ChatFormatting.GREEN), false);
		return 1;
	}

	/** 补全"当前脚下线路的站点"：导航只显示这条线能到的站。 */
	private static final SuggestionProvider<CommandSourceStack> RAIL_CURRENT_STATIONS = (context, builder) -> {
		var source = context.getSource();
		var line = nearestRailLine(source);
		if (line == null) {
			return builder.buildFuture();
		}
		for (var station : line.stationsOrEmpty()) {
			builder.suggest(station.name());
		}
		return builder.buildFuture();
	};

	/** `/Transport method rail go`（不带参数）：列出当前线路可到的站点。 */
	/** `/Transport method rail speed [格每秒]`：玩家自己的自动驾驶速度（不超过服务器上限）。 */
	private static int railSpeedCommand(CommandSourceStack source, Integer value) {
		var player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("railline.speed_player_only"));
			return 0;
		}
		double server = Math.max(0.05, dev.transport.TransportConfig.get().maxMinecartSpeed);
		if (value != null) {
			if (value < 0) {
				dev.transport.route.RailFollower.clearPlayerSpeed(player.getUUID());
			} else {
				dev.transport.route.RailFollower.setPlayerSpeed(player.getUUID(), value);
			}
		}
		double current = dev.transport.route.RailFollower.speedFor(player.getUUID());
		if (value != null && value < 0) {
			Localizer.reply(source, Tr.of("railline.speed_auto", String.format("%.0f", current))
					.withStyle(ChatFormatting.AQUA), false);
			return 1;
		}
		Localizer.reply(source, Tr.of("railline.speed_current", String.format("%.0f", current),
				String.format("%.0f", server)).withStyle(ChatFormatting.AQUA), false);
		return 1;
	}

	/** `/Transport method rail go`（不带参数）：列出当前线路可到的站点。 */
	private static int railQuickGoList(CommandSourceStack source) {
		var line = nearestRailLine(source);
		if (line == null) {
			return 0;
		}
		if (line.stationsOrEmpty().isEmpty()) {
			Localizer.replyFailure(source, Tr.of("railline.no_stations"));
			return 0;
		}
		// 在矿车上或站在铁轨上时标注哪些站能去（✅ 可前往，⛔ 反方向）；环线与接近但没上轨道时全部可前往。
		// 方向按矿车速度、静止时按玩家朝向判断，和客户端 RailAccess 保持一致。
		var player = source.getPlayer();
		boolean inCart = player != null
				&& player.getVehicle() instanceof net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
		boolean onRail = inCart || (player != null && (player.level().getBlockState(player.blockPosition())
				.getBlock() instanceof BaseRailBlock
				|| player.level().getBlockState(player.blockPosition().below())
						.getBlock() instanceof BaseRailBlock));
		boolean loop = dev.transport.route.RailFollower.isLoop(line);
		StringBuilder names = new StringBuilder();
		for (var station : line.stationsOrEmpty()) {
			boolean ahead = !onRail || loop || !destinationBehind(player, line, station);
			if (names.length() > 0) {
				names.append("  ·  ");
			}
			names.append(ahead ? "\u2705 " : "\u26d4 ").append(station.name());
		}
		Localizer.reply(source, Tr.of("railline.go_list", line.displayName(), names.toString())
				.withStyle(ChatFormatting.AQUA), false);
		return 1;
	}

	/** `/Transport method rail info <名称或id>`：线路信息 + 这个名称一共绑定了多少条铁路。 */
	private static int railLineInfo(CommandSourceStack source, String token) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var match = data.resolveMatch(token);
		if (match.line() == null) {
			Localizer.replyFailure(source, Tr.of(match.ambiguous()
					? "railline.ambiguous" : "railline.unknown", token));
			return 0;
		}
		var line = match.line();
		String name = line.displayName();
		java.util.List<dev.transport.route.RailLineData.RailLine> group = new java.util.ArrayList<>();
		for (var candidate : data.lines()) {
			if (candidate.displayName().equalsIgnoreCase(name)) {
				group.add(candidate);
			}
		}
		line(source, Tr.of("railline.info_header", name, String.valueOf(group.size())),
				ChatFormatting.GOLD);
		for (var candidate : group) {
			String direction = candidate.reversed() ? "<" : ">";
			line(source, Tr.of("railline.info_entry", candidate.id(), direction,
					String.valueOf(candidate.points().size()),
					candidate.locked() ? Tr.of("railline.info_locked").getString()
							: Tr.of("railline.info_unlocked").getString())
					.withStyle(candidate.id().equals(line.id()) ? ChatFormatting.WHITE
							: ChatFormatting.GRAY), ChatFormatting.WHITE);
		}
		line(source, Tr.of("railline.info_stations", String.valueOf(line.stationsOrEmpty().size())),
				ChatFormatting.AQUA);
		return 1;
	}

	private static int railQuickInfo(CommandSourceStack source) {
		var probe = dev.transport.route.RailLineScanner.probe(source.getLevel(),
				net.minecraft.core.BlockPos.containing(source.getPosition()));
		if (probe.size() == 0) {
			replyNoLine(source, "railline.quick_no_line");
			return 0;
		}
		Localizer.reply(source, Tr.of("railline.probe", String.valueOf(probe.size()),
				probe.capped() ? "YES" : "no", String.valueOf(probe.leftover()),
				probe.lastX() + " " + probe.lastY() + " " + probe.lastZ())
				.withStyle(ChatFormatting.AQUA), false);
		return 1;
	}

	private static int railQuickStation(CommandSourceStack source, String name) {
		var line = nearestRailLine(source);
		if (line == null) {
			return 0;
		}
		return railLineStationAdd(source, line.id(), name);
	}

	/** /Transport rail go &lt;站名&gt;：在当前线路上选目的站（车上用）。 */
	private static int railQuickGo(CommandSourceStack source, String station) {
		var line = nearestRailLine(source);
		if (line == null) {
			return 0;
		}
		return railLineStationGoto(source, line.id(), station);
	}

	/** /Transport rail lock|unlock：锁存/解锁最近的线路。 */
	private static int railQuickLock(CommandSourceStack source, boolean locked) {
		var line = nearestRailLine(source);
		if (line == null) {
			return 0;
		}
		var data = dev.transport.route.RailLineData.get(source.getServer());
		data.lock(line.id(), locked);
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of(locked ? "railline.locked" : "railline.unlocked", line.id())
				.withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}

	/** `/Transport port …`：港口相关功能（旧路径 `transportation port` 仍保留）。 */
	/** `/Transport port …`：港口相关功能（旧路径 `transportation port` 仍保留）。 */
	private static LiteralArgumentBuilder<CommandSourceStack> buildPort() {
		LiteralArgumentBuilder<CommandSourceStack> node = Commands.literal("port");
		node.executes(context -> {
			line(context.getSource(), Tr.of("help.port_tree"), net.minecraft.ChatFormatting.GOLD);
			line(context.getSource(), Tr.of("help.port_tree2"), net.minecraft.ChatFormatting.GRAY);
			return 1;
		});
		node.then(Commands.literal("list").executes(context -> list(context.getSource())));
		node.then(Commands.literal("info")
				.then(Commands.argument("id", StringArgumentType.word()).suggests(PORT_IDS)
						.executes(context -> info(context.getSource(),
								StringArgumentType.getString(context, "id")))));
		node.then(Commands.literal("create").requires(GM)
				.then(Commands.argument("id", StringArgumentType.word())
						.then(Commands.argument("x1", DoubleArgumentType.doubleArg()).suggests(SUGGEST_X)
								.then(Commands.argument("y1", DoubleArgumentType.doubleArg())
										.suggests(SUGGEST_Y)
										.then(Commands.argument("z1", DoubleArgumentType.doubleArg())
												.suggests(SUGGEST_Z)
												.then(Commands.argument("x2",
																DoubleArgumentType.doubleArg())
														.suggests(SUGGEST_X)
														.then(Commands.argument("y2",
																		DoubleArgumentType.doubleArg())
																.suggests(SUGGEST_Y)
																.then(Commands.argument("z2",
																				DoubleArgumentType
																						.doubleArg())
																		.suggests(SUGGEST_Z)
																		.then(Commands.argument("name",
																						StringArgumentType
																								.greedyString())
																				.executes(TransportCommand
																						::createFromCorners))))))))));
		node.then(Commands.literal("createhere").requires(GM)
				.then(Commands.argument("id", StringArgumentType.word())
						.then(Commands.argument("name", StringArgumentType.greedyString())
								.executes(context -> create(context,
										TransportConfig.get().defaultPortSizeX,
										TransportConfig.get().defaultPortSizeZ)))));
		node.then(Commands.literal("setpos").requires(GM)
				.then(Commands.argument("id", StringArgumentType.word()).suggests(PORT_IDS)
						.then(Commands.argument("x1", DoubleArgumentType.doubleArg()).suggests(SUGGEST_X)
								.then(Commands.argument("y1", DoubleArgumentType.doubleArg())
										.suggests(SUGGEST_Y)
										.then(Commands.argument("z1", DoubleArgumentType.doubleArg())
												.suggests(SUGGEST_Z)
												.then(Commands.argument("x2",
																DoubleArgumentType.doubleArg())
														.suggests(SUGGEST_X)
														.then(Commands.argument("y2",
																		DoubleArgumentType.doubleArg())
																.suggests(SUGGEST_Y)
																.then(Commands.argument("z2",
																				DoubleArgumentType
																						.doubleArg())
																		.suggests(SUGGEST_Z)
																		.executes(TransportCommand::setPos)))))))));
		node.then(Commands.literal("rename").requires(GM)
				.then(Commands.argument("id", StringArgumentType.word()).suggests(PORT_IDS)
						.then(Commands.argument("name", StringArgumentType.greedyString())
								.executes(context -> rename(context.getSource(),
										StringArgumentType.getString(context, "id"),
										StringArgumentType.getString(context, "name"))))));
		node.then(Commands.literal("area").requires(GM)
				.then(Commands.argument("id", StringArgumentType.word()).suggests(PORT_IDS)
						.executes(context -> portArea(context.getSource(),
								StringArgumentType.getString(context, "id"),
								TransportConfig.get().areaOutlineSeconds))
						.then(Commands.argument("seconds",
										com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 300))
								.executes(context -> portArea(context.getSource(),
										StringArgumentType.getString(context, "id"),
										com.mojang.brigadier.arguments.IntegerArgumentType
												.getInteger(context, "seconds"))))));
		node.then(Commands.literal("stop").requires(GM)
				.then(Commands.argument("id", StringArgumentType.word()).suggests(PORT_IDS)
						.then(Commands.literal("clear")
								.executes(context -> portStop(context.getSource(),
										StringArgumentType.getString(context, "id"), null)))
						.then(Commands.argument("x", DoubleArgumentType.doubleArg()).suggests(SUGGEST_X)
								.then(Commands.argument("y", DoubleArgumentType.doubleArg())
										.suggests(SUGGEST_Y)
										.then(Commands.argument("z", DoubleArgumentType.doubleArg())
												.suggests(SUGGEST_Z)
												.executes(context -> portStop(context.getSource(),
														StringArgumentType.getString(context, "id"),
														new Vec3(
																DoubleArgumentType
																		.getDouble(context, "x"),
																DoubleArgumentType
																		.getDouble(context, "y"),
																DoubleArgumentType
																		.getDouble(context, "z")))))))));
		node.then(Commands.literal("delete").requires(GM)
				.then(Commands.argument("id", StringArgumentType.word()).suggests(PORT_IDS)
						.executes(context -> remove(context.getSource(),
								StringArgumentType.getString(context, "id")))));
		// 航线挂在 port 下：/Transport method port route …
		node.then(buildRoute());
		return node;
	}

	/** `/Transport auto …`：自动驾驶（船=原 nav，飞行=fly）。 */
	private static LiteralArgumentBuilder<CommandSourceStack> buildAuto() {
		LiteralArgumentBuilder<CommandSourceStack> node = Commands.literal("auto");
		node.executes(context -> {
			line(context.getSource(), Tr.of("help.auto_tree"), net.minecraft.ChatFormatting.GOLD);
			line(context.getSource(), Tr.of("help.auto_tree2"), net.minecraft.ChatFormatting.GRAY);
			return 1;
		});
		node.then(Commands.literal("boat")
				.then(Commands.argument("id", StringArgumentType.word()).suggests(SEA_PORT_IDS)
						.executes(context -> nav(context.getSource(),
								StringArgumentType.getString(context, "id")))));
		node.then(Commands.literal("fly")
				.then(Commands.argument("id", StringArgumentType.word()).suggests(AIRPORT_IDS)
						.executes(context -> fly(context.getSource(),
								StringArgumentType.getString(context, "id")))));
		node.then(Commands.literal("stop").executes(context -> stop(context.getSource())));
		node.then(Commands.literal("on").executes(context -> autopilot(context.getSource(), true)));
		node.then(Commands.literal("off").executes(context -> autopilot(context.getSource(), false)));
		return node;
	}

	/** 乘客常用指令集中入口：/Transport ride {go|here|on|off|speed}。 */
	private static LiteralArgumentBuilder<CommandSourceStack> buildRide() {
		return Commands.literal("ride")
				.then(Commands.literal("go")
						.executes(context -> railQuickGoList(context.getSource()))
						.then(Commands.argument("station", StringArgumentType.greedyString())
								.suggests(RAIL_CURRENT_STATIONS)
								.executes(context -> railQuickGo(context.getSource(),
										StringArgumentType.getString(context, "station")))))
				.then(Commands.literal("here")
						.executes(context -> railLineHere(context.getSource(), null))
						.then(Commands.argument("id", StringArgumentType.greedyString())
								.suggests(RAIL_LINE_IDS)
								.executes(context -> railLineHere(context.getSource(),
										StringArgumentType.getString(context, "id")))))
				.then(Commands.literal("on")
						.executes(context -> railAutopilot(context.getSource(), true)))
				.then(Commands.literal("off")
						.executes(context -> railAutopilot(context.getSource(), false)))
				.then(Commands.literal("speed")
						.executes(context -> railSpeedCommand(context.getSource(), null))
						.then(Commands.literal("auto")
								.executes(context -> railSpeedCommand(context.getSource(), -1)))
						.then(Commands.argument("value", IntegerArgumentType.integer(1, 1000))
								.executes(context -> railSpeedCommand(context.getSource(),
										IntegerArgumentType.getInteger(context, "value")))));
	}

	/** 最常用指令的短入口：`/Transport go [站名]`，等价于 `/Transport method rail go …`。 */
	private static LiteralArgumentBuilder<CommandSourceStack> buildGoShortcut() {
		return Commands.literal("go")
				.executes(context -> railQuickGoList(context.getSource()))
				.then(Commands.argument("station", StringArgumentType.greedyString())
						.suggests(RAIL_CURRENT_STATIONS)
						.executes(context -> railQuickGo(context.getSource(),
								StringArgumentType.getString(context, "station"))));
	}

	/** `/Transport method …`：把 airport / port（含 route）/ rail 收进一个入口。 */
	private static LiteralArgumentBuilder<CommandSourceStack> buildMethod() {
		return Commands.literal("method")
				.then(buildPort())
				.then(buildAirport())
				.then(buildRail());
	}

	/** `/Transport route …`：记录航线（原来藏在 transportation 下）。 */
	private static LiteralArgumentBuilder<CommandSourceStack> buildRoute() {
		LiteralArgumentBuilder<CommandSourceStack> node = Commands.literal("route");
		node
		.then(Commands.literal("start")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("routeId", StringArgumentType.word())
		.then(Commands.argument("from", StringArgumentType.word()).suggests(SEA_PORT_IDS)
		.then(Commands.argument("to", StringArgumentType.word()).suggests(SEA_PORT_IDS)
		.executes(context -> routeStart(context.getSource(),
		StringArgumentType.getString(context, "routeId"),
		StringArgumentType.getString(context, "from"),
		StringArgumentType.getString(context, "to")))))))
		.then(Commands.literal("stop")
		.requires(ROUTE_EDITOR)
		.executes(context -> routeStop(context.getSource())))
		.then(Commands.literal("mark")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("port", StringArgumentType.word()).suggests(SEA_PORT_IDS)
		.executes(context -> routeMark(context.getSource(),
		StringArgumentType.getString(context, "port")))))
		.then(Commands.literal("relay")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("name", StringArgumentType.word())
		.executes(context -> routeRelay(context.getSource(),
		StringArgumentType.getString(context, "name")))))
		.then(Commands.literal("relays")
		.executes(context -> routeRelays(context.getSource())))
		.then(Commands.literal("duplicates")
		.executes(context -> routeDuplicates(context.getSource())))
		.then(Commands.literal("relaydelete")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("name", StringArgumentType.word())
		.executes(context -> routeRelayDelete(context.getSource(),
		StringArgumentType.getString(context, "name")))))
		.then(Commands.literal("list")
		.executes(context -> routeList(context.getSource())))
		.then(Commands.literal("info")
		.then(Commands.argument("routeId", StringArgumentType.word())
		.executes(context -> routeInfo(context.getSource(),
		StringArgumentType.getString(context, "routeId")))))
		.then(Commands.literal("delete")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("routeId", StringArgumentType.word())
		.executes(context -> routeDelete(context.getSource(),
		StringArgumentType.getString(context, "routeId")))))
		.then(Commands.literal("endpoints")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("routeId", StringArgumentType.word())
		.then(Commands.argument("from", StringArgumentType.word())
		.suggests(WAYPOINT_IDS)
		.then(Commands.argument("to", StringArgumentType.word())
		.suggests(WAYPOINT_IDS)
		.executes(context -> routeEndpoints(
		context.getSource(),
		StringArgumentType.getString(context, "routeId"),
		StringArgumentType.getString(context, "from"),
		StringArgumentType.getString(context, "to")))))));;
		return node;
	}

	/** `/Transport airport …`。 */
	private static LiteralArgumentBuilder<CommandSourceStack> buildAirport() {
		LiteralArgumentBuilder<CommandSourceStack> node = Commands.literal("airport");
		node
		.requires(GM)
		.then(Commands.literal("create")
		.then(Commands.argument("id", StringArgumentType.word())
		.then(Commands.argument("name", StringArgumentType.greedyString())
		.executes(context -> airportCreate(context.getSource(),
		StringArgumentType.getString(context, "id"),
		StringArgumentType.getString(context, "name"))))))
		.then(Commands.literal("delete")
		.then(Commands.argument("id", StringArgumentType.word())
		.executes(context -> airportDelete(context.getSource(),
		StringArgumentType.getString(context, "id")))))
		.then(Commands.literal("list")
		.executes(context -> airportList(context.getSource())));;
		return node;
	}

	private static LiteralArgumentBuilder<CommandSourceStack> buildDrawing() {
		return Commands.literal("drawing")
		.then(Commands.literal("railline")
		.requires(GM)
		.then(Commands.literal("scan")
				.executes(context -> railLineScan(context.getSource(), 256))
				.then(Commands.argument("radius", IntegerArgumentType.integer(16, 512))
						.executes(context -> railLineScan(context.getSource(),
								IntegerArgumentType.getInteger(context, "radius")))))
		.then(Commands.literal("create")
				.executes(context -> railLineCreate(context.getSource(), "", 0))
				.then(Commands.argument("radius", IntegerArgumentType.integer(16, 512))
						.executes(context -> railLineCreate(context.getSource(), "",
								IntegerArgumentType.getInteger(context, "radius"))))
				.then(Commands.argument("name", StringArgumentType.greedyString())
						.executes(context -> railLineCreate(context.getSource(),
								StringArgumentType.getString(context, "name"), 0))))
		.then(Commands.literal("update")
				.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> {
							String raw = StringArgumentType.getString(context, "args");
							int radius = trailingInt(restAfterFirst(raw), 0);
							return railLineUpdate(context.getSource(), firstToken(raw), radius);
						})))
		.then(Commands.literal("color")
				.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> {
							String raw = StringArgumentType.getString(context, "args");
							return railLineColor(context.getSource(), beforeLast(raw), lastToken(raw));
						})))
		.then(Commands.literal("bind")
				.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> {
							String raw = StringArgumentType.getString(context, "args");
							return railLineBind(context.getSource(), firstToken(raw), restAfterFirst(raw));
						})))
		.then(Commands.literal("bindnear")
				.executes(context -> railLineBindNear(context.getSource(), null, 32))
				.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> {
							String raw = StringArgumentType.getString(context, "args");
							return railLineBindNear(context.getSource(), firstToken(raw),
									trailingInt(restAfterFirst(raw), 32));
						})))
		.then(Commands.literal("unbind")
				.then(Commands.argument("id", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> railLineUnbind(context.getSource(),
								StringArgumentType.getString(context, "id")))))
		.then(Commands.literal("merge")
				.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> {
							String raw = StringArgumentType.getString(context, "args");
							return railLineMerge(context.getSource(), firstToken(raw), restAfterFirst(raw));
						})))
		.then(Commands.literal("alias")
				.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> {
							String raw = StringArgumentType.getString(context, "args");
							String alias = restAfterFirst(raw);
							return railLineAlias(context.getSource(), firstToken(raw),
									alias.equals("reset") ? "" : alias);
						})))
		.then(Commands.literal("here")
				.executes(context -> railLineHere(context.getSource(), null))
				.then(Commands.argument("id", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> railLineHere(context.getSource(),
								StringArgumentType.getString(context, "id")))))
		.then(Commands.literal("station")
				.then(Commands.literal("add")
						.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
								.executes(context -> {
									String raw = StringArgumentType.getString(context, "args");
									return railLineStationAdd(context.getSource(), firstToken(raw),
											restAfterFirst(raw));
								})))
				.then(Commands.literal("remove")
						.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
								.executes(context -> {
									String raw = StringArgumentType.getString(context, "args");
									return railLineStationRemove(context.getSource(), firstToken(raw),
											restAfterFirst(raw));
								})))
				.then(Commands.literal("goto")
						.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
								.executes(context -> {
									String raw = StringArgumentType.getString(context, "args");
									return railLineStationGoto(context.getSource(), firstToken(raw),
											restAfterFirst(raw));
								})))
				.then(Commands.literal("resume")
						.executes(context -> railLineStationResume(context.getSource())))
				.then(Commands.literal("cancel")
						.executes(context -> railLineStationCancel(context.getSource())))
				.then(Commands.literal("list")
						.then(Commands.argument("id", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
								.executes(context -> railLineStationList(context.getSource(),
										StringArgumentType.getString(context, "id"))))))
		.then(Commands.literal("list").executes(context -> railLineList(context.getSource())))
		.then(Commands.literal("dir")
				.then(Commands.argument("id", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> railLineDir(context.getSource(),
								StringArgumentType.getString(context, "id")))))
		.then(Commands.literal("rename")
				.then(Commands.argument("args", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> {
							String raw = StringArgumentType.getString(context, "args");
							return railLineRename(context.getSource(), firstToken(raw),
									restAfterFirst(raw));
						})))
		.then(Commands.literal("lock")
				.then(Commands.argument("id", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> railLineLock(context.getSource(),
								StringArgumentType.getString(context, "id"), true))))
		.then(Commands.literal("unlock")
				.then(Commands.argument("id", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> railLineLock(context.getSource(),
								StringArgumentType.getString(context, "id"), false))))
		.then(Commands.literal("delete")
				.then(Commands.argument("id", StringArgumentType.greedyString()).suggests(RAIL_LINE_IDS)
						.executes(context -> railLineDelete(context.getSource(),
								StringArgumentType.getString(context, "id"))))))		.then(Commands.literal("waypoint")
		.then(Commands.literal("create")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("id", StringArgumentType.word())
		.then(Commands.argument("name", StringArgumentType.greedyString())
		.executes(context -> waypointCreate(context.getSource(),
		StringArgumentType.getString(context, "id"),
		StringArgumentType.getString(context, "name"))))))
		.then(Commands.literal("delete")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("id", StringArgumentType.word())
		.suggests(WAYPOINT_IDS)
		.executes(context -> waypointDelete(context.getSource(),
		StringArgumentType.getString(context, "id")))))
		.then(Commands.literal("rename")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("id", StringArgumentType.word())
		.suggests(WAYPOINT_IDS)
		.then(Commands.argument("name", StringArgumentType.greedyString())
		.executes(context -> waypointRename(context.getSource(),
		StringArgumentType.getString(context, "id"),
		StringArgumentType.getString(context, "name"))))))
		.then(Commands.literal("link")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("port", StringArgumentType.word()).suggests(PORT_IDS)
		.then(Commands.argument("waypoint", StringArgumentType.word())
		.suggests(WAYPOINT_IDS)
		.executes(context -> waypointLink(context.getSource(),
		StringArgumentType.getString(context, "port"),
		StringArgumentType.getString(context, "waypoint"),
		true)))))
		.then(Commands.literal("unlink")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("port", StringArgumentType.word()).suggests(PORT_IDS)
		.then(Commands.argument("waypoint", StringArgumentType.word())
		.suggests(WAYPOINT_IDS)
		.executes(context -> waypointLink(context.getSource(),
		StringArgumentType.getString(context, "port"),
		StringArgumentType.getString(context, "waypoint"),
		false)))))
		.then(Commands.literal("list")
		.executes(context -> waypointList(context.getSource())))
		.then(Commands.literal("migrate")
		.requires(ROUTE_EDITOR)
		.executes(context -> waypointMigrate(context.getSource())))
		.then(Commands.literal("lock")
		.requires(ROUTE_EDITOR)
		.executes(context -> waypointLock(context.getSource(),
		(int) dev.transport.route.NetworkGraph.AUTO_LINK_RADIUS))
		.then(Commands.argument("radius", IntegerArgumentType.integer(8, 512))
		.executes(context -> waypointLock(context.getSource(),
		IntegerArgumentType.getInteger(context, "radius")))))
		.then(Commands.literal("autolink")
		.requires(ROUTE_EDITOR)
		.executes(context -> waypointAutolink(context.getSource(),
		dev.transport.TransportConfig.get().autoLinkRadius))
		.then(Commands.argument("radius", IntegerArgumentType.integer(8, 256))
		.executes(context -> waypointAutolink(context.getSource(),
		IntegerArgumentType.getInteger(context, "radius")))))
		.then(Commands.literal("kind")
		.requires(ROUTE_EDITOR)
		.then(Commands.argument("id", StringArgumentType.word())
		.suggests(WAYPOINT_IDS)
		.then(Commands.argument("kind", StringArgumentType.word())
		.suggests((context, builder) ->
		SharedSuggestionProvider.suggest(
		java.util.List.of("sea", "air"), builder))
		.executes(context -> waypointKind(context.getSource(),
		StringArgumentType.getString(context, "id"),
		StringArgumentType.getString(context, "kind"))))))
		.then(Commands.literal("info")
		.then(Commands.argument("id", StringArgumentType.word())
		.suggests(WAYPOINT_IDS)
		.executes(context -> waypointInfo(context.getSource(),
		StringArgumentType.getString(context, "id"))))))
				
		.then(buildLine())
				
		.then(Commands.literal("editor")
		.requires(GM)
		.then(Commands.literal("add")
		.then(Commands.argument("player", StringArgumentType.word())
		.suggests(ONLINE_PLAYERS)
		.executes(context -> editorAdd(context.getSource(),
		StringArgumentType.getString(context, "player")))))
		.then(Commands.literal("remove")
		.then(Commands.argument("player", StringArgumentType.word())
		.suggests(EDITOR_NAMES)
		.executes(context -> editorRemove(context.getSource(),
		StringArgumentType.getString(context, "player")))))
		.then(Commands.literal("list")
		.executes(context -> editorList(context.getSource()))))
				
		.then(Commands.literal("sketch")
		.requires(GM)
		.then(Commands.literal("marker")
		.then(Commands.argument("line", StringArgumentType.string())
		.then(Commands.argument("x", IntegerArgumentType.integer())
		.then(Commands.argument("z", IntegerArgumentType.integer())
		.executes(context -> sketchMarker(context.getSource(),
		StringArgumentType.getString(context, "line"),
		IntegerArgumentType.getInteger(context, "x"),
		IntegerArgumentType.getInteger(context, "z")))))))
		.then(Commands.literal("point")
		.then(Commands.argument("line", StringArgumentType.word())
		.then(Commands.argument("x", DoubleArgumentType.doubleArg())
		.then(Commands.argument("z", DoubleArgumentType.doubleArg())
		.executes(context -> sketchPoint(context.getSource(),
		StringArgumentType.getString(context, "line"),
		DoubleArgumentType.getDouble(context, "x"),
		DoubleArgumentType.getDouble(context, "z")))))))
		.then(Commands.literal("rename")
		.then(Commands.argument("line", StringArgumentType.string())
		.then(Commands.argument("name", StringArgumentType.greedyString())
		.executes(context -> sketchRename(context.getSource(),
		StringArgumentType.getString(context, "line"),
		StringArgumentType.getString(context, "name"))))))
		.then(Commands.literal("join")
		.requires(GM)
		.then(Commands.argument("target", StringArgumentType.string())
		.then(Commands.argument("source", StringArgumentType.string())
		.executes(context -> sketchJoin(context.getSource(),
		StringArgumentType.getString(context, "target"),
		StringArgumentType.getString(context, "source"),
		false))
		.then(Commands.literal("reverse")
		.executes(context -> sketchJoin(context.getSource(),
		StringArgumentType.getString(context, "target"),
		StringArgumentType.getString(context, "source"),
		true))))))
		.then(Commands.literal("movepoint")
		.requires(GM)
		.then(Commands.argument("line", StringArgumentType.string())
		.then(Commands.argument("index", IntegerArgumentType.integer(0))
		.then(Commands.argument("x", IntegerArgumentType.integer())
		.then(Commands.argument("z", IntegerArgumentType.integer())
		.executes(context -> sketchMovePoint(context.getSource(),
		StringArgumentType.getString(context, "line"),
		IntegerArgumentType.getInteger(context, "index"),
		IntegerArgumentType.getInteger(context, "x"),
		IntegerArgumentType.getInteger(context, "z"))))))))
		.then(Commands.literal("delpoint")
		.requires(GM)
		.then(Commands.argument("line", StringArgumentType.string())
		.then(Commands.argument("index", IntegerArgumentType.integer(0))
		.executes(context -> sketchDelPoint(context.getSource(),
		StringArgumentType.getString(context, "line"),
		IntegerArgumentType.getInteger(context, "index"))))))
		.then(Commands.literal("insert")
		.then(Commands.argument("line", StringArgumentType.string())
		.then(Commands.argument("index", IntegerArgumentType.integer(0))
		.then(Commands.argument("x", IntegerArgumentType.integer())
		.then(Commands.argument("z", IntegerArgumentType.integer())
		.executes(context -> sketchInsert(context.getSource(),
		StringArgumentType.getString(context, "line"),
		IntegerArgumentType.getInteger(context, "index"),
		IntegerArgumentType.getInteger(context, "x"),
		IntegerArgumentType.getInteger(context, "z"))))))))
		.then(Commands.literal("list")
		.executes(context -> sketchList(context.getSource())))
		.then(Commands.literal("clear")
		.then(Commands.argument("line", StringArgumentType.word())
		.executes(context -> sketchClear(context.getSource(),
		StringArgumentType.getString(context, "line"))))))
				
		.then(Commands.literal("sign")
		.requires(GM)
		.then(Commands.literal("add")
		.then(Commands.argument("text", StringArgumentType.greedyString())
		.executes(context -> signAdd(context.getSource(),
		StringArgumentType.getString(context, "text")))))
		.then(Commands.literal("addat")
		.requires(GM)
		.then(Commands.argument("x", IntegerArgumentType.integer())
		.then(Commands.argument("z", IntegerArgumentType.integer())
		.then(Commands.argument("text", StringArgumentType.greedyString())
		.executes(context -> signAddAt(context.getSource(),
		IntegerArgumentType.getInteger(context, "x"),
		IntegerArgumentType.getInteger(context, "z"),
		StringArgumentType.getString(context, "text")))))))
		.then(Commands.literal("edit")
		.requires(GM)
		.then(Commands.argument("id", StringArgumentType.word())
		.then(Commands.argument("text", StringArgumentType.greedyString())
		.executes(context -> signEdit(context.getSource(),
		StringArgumentType.getString(context, "id"),
		StringArgumentType.getString(context, "text"))))))
		.then(Commands.literal("remove")
		.then(Commands.argument("id", StringArgumentType.word())
		.executes(context -> signRemove(context.getSource(),
		StringArgumentType.getString(context, "id")))))
		.then(Commands.literal("list").executes(context -> signList(context.getSource()))))
				;
	}

	private static LiteralArgumentBuilder<CommandSourceStack> buildSystem() {
		return Commands.literal("system")
		// /Transport system version：所有人都能查（客户端/服务端版本不一致是常见故障，先看这个）。
		.then(Commands.literal("version").executes(context -> version(context.getSource())))
		.then(Commands.literal("guide").executes(context -> guide(context.getSource())))
				
		.then(Commands.literal("minecart")
		.requires(GM)
		.executes(context -> minecartStatus(context.getSource()))
		.then(Commands.argument("multiplier", DoubleArgumentType.doubleArg(1.0, 1000.0))
		.executes(context -> minecartSpeed(context.getSource(),
		DoubleArgumentType.getDouble(context, "multiplier")))))
				
		.then(Commands.literal("railfollow")
		.then(Commands.literal("on").executes(context -> railFollow(context.getSource(), true)))
		.then(Commands.literal("off").executes(context -> railFollow(context.getSource(), false)))
		)
		.then(Commands.literal("reload")
		.requires(ADMIN)
		.executes(context -> reload(context.getSource())))
				
		.then(Commands.literal("refresh").executes(context -> {
		dev.transport.route.SketchMapService.markDirty();
		dev.transport.route.SignData.get(context.getSource().getServer()).markDirty();
		dev.transport.route.WaypointMapService.markDirty();
		dev.transport.route.LineMapService.markDirty();
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(context.getSource(), Tr.of("refresh.done").withStyle(ChatFormatting.GREEN), true);
		return 1;
		}))
				
		.then(Commands.literal("debug")
		.requires(ADMIN)
		.executes(context -> debug(context.getSource()))
		.then(Commands.literal("log")
		.then(Commands.literal("on").executes(context -> logToggle(context.getSource(), true)))
		.then(Commands.literal("off").executes(context -> logToggle(context.getSource(), false))))
		.then(Commands.literal("speed")
		.executes(context -> speedCheck(context.getSource(), null))
		.then(Commands.literal("on").executes(context -> speedCheck(context.getSource(), true)))
		.then(Commands.literal("off").executes(context -> speedCheck(context.getSource(), false)))));
	}


	// ---------------------------------------------------------------- help

	private static void section(CommandSourceStack source, String key) {
		line(source, Tr.of(key), ChatFormatting.AQUA);
	}

	/** 根帮助：只列三个分类入口，详细指令分层到子页。 */
	private static int helpRoot(CommandSourceStack source) {
		line(source, Tr.of("help3.title"), ChatFormatting.GOLD);
		line(source, Tr.of("help3.root_desc"), ChatFormatting.GRAY);
		row(source, "Transport help player", "help3.cat_player");
		row(source, "Transport help build", "help3.cat_build");
		row(source, "Transport help system", "help3.cat_system");
		line(source, Tr.of("help3.tip"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	private static int helpPlayer(CommandSourceStack source) {
		line(source, Tr.of("help3.player_title"), ChatFormatting.GOLD);
		section(source, "help3.g_travel");
		row(source, "Transport go <" + arg(source, "station") + ">", "help2.d_go_list");
		row(source, "Transport ride go|here|on|off|speed", "help2.d_ride");
		row(source, "Transport auto boat <" + arg(source, "port") + ">", "help2.d_boat");
		row(source, "Transport auto fly <" + arg(source, "airport") + ">", "help2.d_fly");
		row(source, "Transport auto stop|on|off", "help3.d_auto_manage");
		section(source, "help3.g_rail");
		row(source, "Transport method rail here [" + arg(source, "line") + "]", "help2.d_here");
		row(source, "Transport method rail go [" + arg(source, "station") + "]", "help3.d_rail_go");
		row(source, "Transport method rail stop", "help3.d_rail_stop");
		row(source, "Transport method rail on|off", "help2.d_auto_toggle");
		row(source, "Transport method rail speed [" + arg(source, "speed") + "|auto]", "help3.d_rail_speed");
		row(source, "Transport method rail map", "help3.d_rail_map");
		section(source, "help3.g_query");
		row(source, "Transport method port list|info <" + arg(source, "port") + ">", "help3.d_port_query");
		row(source, "Transport method port route list|info <" + arg(source, "route") + ">", "help3.d_route_query");
		row(source, "Transport system version|guide", "help2.d_version");
		line(source, Tr.of("help3.player_tip"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	private static int helpBuild(CommandSourceStack source) {
		line(source, Tr.of("help3.build_title"), ChatFormatting.GOLD);
		section(source, "help3.g_build");
		row(source, "Transport help build port", "help3.cat_port");
		row(source, "Transport help build route", "help3.cat_route");
		row(source, "Transport help build airport", "help3.cat_airport");
		row(source, "Transport help build rail", "help3.cat_rail");
		row(source, "Transport help build drawing", "help3.cat_drawing");
		line(source, Tr.of("help3.build_tip"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	private static int helpBuildPort(CommandSourceStack source) {
		line(source, Tr.of("help3.port_title"), ChatFormatting.GOLD);
		row(source, "Transport method port list|info <id>", "help3.d_port_query");
		row(source, "Transport method port create <id> <x1 y1 z1> <x2 y2 z2> <" + arg(source, "name") + ">", "help3.d_port_create");
		row(source, "Transport method port createhere <id> <" + arg(source, "name") + ">", "help3.d_port_createhere");
		row(source, "Transport method port setpos <id> <x1 y1 z1> <x2 y2 z2>", "help3.d_port_setpos");
		row(source, "Transport method port rename <id> <" + arg(source, "name") + ">", "help3.d_port_rename");
		row(source, "Transport method port area <id> [" + arg(source, "seconds") + "]", "help3.d_port_area");
		row(source, "Transport method port stop <id> [clear|x y z]", "help3.d_port_stop");
		row(source, "Transport method port delete <id>", "help3.d_port_delete");
		row(source, "Transport help build route", "help3.cat_route");
		line(source, Tr.of("help3.port_tip"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	private static int helpBuildRoute(CommandSourceStack source) {
		line(source, Tr.of("help3.route_title"), ChatFormatting.GOLD);
		row(source, "Transport method port route start <id> <" + arg(source, "from") + "> <" + arg(source, "to") + ">", "help3.d_route_start");
		row(source, "Transport method port route stop", "help3.d_route_stop");
		row(source, "Transport method port route mark <" + arg(source, "port") + ">", "help3.d_route_mark");
		row(source, "Transport method port route relay <" + arg(source, "name") + ">", "help3.d_route_relay");
		row(source, "Transport method port route relays|duplicates", "help3.d_route_relays");
		row(source, "Transport method port route relaydelete <" + arg(source, "name") + ">", "help3.d_route_relaydelete");
		row(source, "Transport method port route list|info <id>", "help3.d_route_query");
		row(source, "Transport method port route endpoints <id> <" + arg(source, "from") + "> <" + arg(source, "to") + ">", "help3.d_route_endpoints");
		row(source, "Transport method port route delete <id>", "help3.d_route_delete");
		line(source, Tr.of("help3.route_perm"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	private static int helpBuildAirport(CommandSourceStack source) {
		line(source, Tr.of("help3.airport_title"), ChatFormatting.GOLD);
		row(source, "Transport method airport list", "help3.d_airport_list");
		row(source, "Transport method airport create <id> <" + arg(source, "name") + ">", "help3.d_airport_create");
		row(source, "Transport method airport delete <id>", "help3.d_airport_delete");
		line(source, Tr.of("help3.airport_perm"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	private static int helpBuildRail(CommandSourceStack source) {
		line(source, Tr.of("help3.rail_title"), ChatFormatting.GOLD);
		row(source, "Transport method rail here [" + arg(source, "line") + "]", "help2.d_here");
		row(source, "Transport method rail go [" + arg(source, "station") + "]", "help3.d_rail_go");
		row(source, "Transport method rail stop", "help3.d_rail_stop");
		row(source, "Transport method rail on|off", "help2.d_auto_toggle");
		row(source, "Transport method rail speed [" + arg(source, "speed") + "|auto]", "help3.d_rail_speed");
		row(source, "Transport method rail map", "help3.d_rail_map");
		row(source, "Transport method rail create [" + arg(source, "radius") + "] [" + arg(source, "name") + "]", "help3.d_rail_create");
		row(source, "Transport method rail list", "help3.d_rail_list");
		row(source, "Transport method rail info [" + arg(source, "line") + "]", "help3.d_rail_info");
		row(source, "Transport method rail station <" + arg(source, "station") + ">|list|remove <" + arg(source, "station") + ">", "help3.d_rail_station");
		row(source, "Transport method rail lock|unlock", "help3.d_rail_lock");
		line(source, Tr.of("help3.rail_perm"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	private static int helpBuildDrawing(CommandSourceStack source) {
		line(source, Tr.of("help3.drawing_title"), ChatFormatting.GOLD);
		row(source, "Transport drawing railline scan|create|update", "help3.d_drawing_rail1");
		row(source, "Transport drawing railline color|bind|unbind|merge|alias", "help3.d_drawing_rail2");
		row(source, "Transport drawing railline here|station|list|dir|rename", "help3.d_drawing_rail3");
		row(source, "Transport drawing railline lock|unlock|delete", "help3.d_drawing_rail4");
		row(source, "Transport drawing waypoint create|list|info|link|unlink|…", "help3.d_drawing_waypoint");
		row(source, "Transport drawing line list|create|delete|rename", "help3.d_drawing_line");
		row(source, "Transport drawing editor add|remove|list", "help3.d_drawing_editor");
		row(source, "Transport drawing sketch marker|point|join|movepoint|…", "help3.d_drawing_sketch");
		row(source, "Transport drawing sign add|addat|edit|remove|list", "help3.d_drawing_sign");
		line(source, Tr.of("help3.drawing_note"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	private static int helpSystem(CommandSourceStack source) {
		line(source, Tr.of("help3.system_title"), ChatFormatting.GOLD);
		row(source, "Transport system version", "help2.d_version");
		row(source, "Transport system guide", "help2.d_guide");
		row(source, "Transport system refresh", "help3.d_refresh");
		row(source, "Transport system railfollow on|off", "help3.d_railfollow");
		row(source, "Transport system minecart [" + arg(source, "multiplier") + "]", "help3.d_minecart");
		row(source, "Transport system debug [log|speed]", "help2.d_debug");
		row(source, "Transport system reload", "help3.d_reload");
		line(source, Tr.of("help3.system_perm"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	/** 帮助行里的参数占位符（例如 <站名>）按玩家语言显示。 */
	private static String arg(CommandSourceStack source, String key) {
		return Localizer.text(Localizer.localeOf(source), "transport.help3.arg_" + key);
	}

	/** 一行"命令 + 说明"：命令左对齐到固定显示宽度（中文按 2 个字符宽），说明用灰色。 */
	private static void row(CommandSourceStack source, String command, String descriptionKey) {
		String padded = pad("/" + command, 34);
		Localizer.reply(source, Component.literal("  " + padded + " ")
				.withStyle(ChatFormatting.WHITE)
				.append(Tr.of(descriptionKey).copy().withStyle(ChatFormatting.GRAY)), false);
	}

	/** 按显示宽度补空格：中日韩字符算 2 格。 */
	private static String pad(String text, int width) {
		int display = 0;
		for (int i = 0; i < text.length(); i++) {
			display += text.charAt(i) > 0x2E7F ? 2 : 1;
		}
		StringBuilder builder = new StringBuilder(text);
		for (int i = display; i < width; i++) {
			builder.append(' ');
		}
		return builder.toString();
	}

	private static void line(CommandSourceStack source, Component text, ChatFormatting color) {
		Localizer.reply(source, text.copy().withStyle(color), false);
	}

	// ---------------------------------------------------------------- queries

	private static int list(CommandSourceStack source) {
		MinecraftServer server = source.getServer();
		List<Port> ports = PortManager.all(server);
		if (ports.isEmpty()) {
			line(source, Tr.of("list.empty"), ChatFormatting.GRAY);
			return 0;
		}
		var airportIds = new java.util.HashSet<String>();
		PortManager.airports(server).forEach(port -> airportIds.add(port.id()));
		long air = ports.stream().filter(port -> airportIds.contains(port.id())).count();
		long sea = ports.size() - air;
		line(source, Tr.of("list.header", ports.size(), sea, air), ChatFormatting.GOLD);
		Vec3 at = source.getPosition();
		for (Port port : ports) {
			boolean sameDim = source.getLevel().dimension().equals(port.dimension());
			Component where = sameDim
					? Geo.describe(port.horizontalDistanceTo(at), port.bearingFrom(at))
					: Component.literal(port.dimension().identifier().toString());
			String marker = airportIds.contains(port.id()) ? "\u2708 " : "\u2693 ";
			Localizer.reply(source, Tr.of("list.entry", marker + port.id(), port.name(), where)
					.withStyle(ChatFormatting.WHITE), false);
		}
		return ports.size();
	}

	private static int info(CommandSourceStack source, String rawId) {
		Optional<Port> found = PortManager.byId(source.getServer(), rawId);
		if (found.isEmpty()) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", rawId));
			return 0;
		}
		Port port = found.get();
		Vec3 at = source.getPosition();
		line(source, Tr.of("info.title", port.name(), port.id()), ChatFormatting.GOLD);
		line(source, Tr.of("info.dimension", port.dimension().identifier().toString()), ChatFormatting.GRAY);
		line(source, Tr.of("info.range",
				Tr.num(port.area().minX, 1), Tr.num(port.area().maxX, 1),
				Tr.num(port.area().minY, 1), Tr.num(port.area().maxY, 1),
				Tr.num(port.area().minZ, 1), Tr.num(port.area().maxZ, 1),
				Tr.num(port.area().getXsize(), 0), Tr.num(port.area().getYsize(), 0),
				Tr.num(port.area().getZsize(), 0)), ChatFormatting.GRAY);
		line(source, Tr.of("info.center",
				Tr.num(port.center().x, 1), Tr.num(port.center().y, 1), Tr.num(port.center().z, 1)),
				ChatFormatting.GRAY);
		line(source, Tr.of("info.dock", port.dock().toShortString()), ChatFormatting.GRAY);
		if (port.hasStop()) {
			line(source, Tr.of("info.stop", Tr.num(port.stop().x, 1), Tr.num(port.stop().y, 1),
					Tr.num(port.stop().z, 1)), ChatFormatting.AQUA);
		}
		// Waypoint entrances: a harbour can join the network at several nodes, and without this line the
		// only way to see the links was to inspect every waypoint.
		java.util.List<String> linked = dev.transport.route.WaypointData.get(source.getServer())
				.linksOf(port.id());
		line(source, Tr.of("info.waypoints", linked.isEmpty() ? "-" : String.join(", ", linked)),
				linked.isEmpty() ? ChatFormatting.RED : ChatFormatting.GREEN);
		line(source, Tr.of("info.exit", Geo.heading(port.exitYaw())), ChatFormatting.GRAY);
		if (source.getLevel().dimension().equals(port.dimension())) {
			double distance = port.horizontalDistanceTo(at);
			line(source, Tr.of("info.distance", Geo.describe(distance, port.bearingFrom(at))), ChatFormatting.GRAY);
		}
		return 1;
	}

	// ---------------------------------------------------------------- port maintenance

	/** /Transport port create &lt;id&gt; &lt;x1&gt; &lt;y1&gt; &lt;z1&gt; &lt;x2&gt; &lt;y2&gt; &lt;z2&gt; &lt;name...&gt; */
	private static int createFromCorners(CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		String id = StringArgumentType.getString(context, "id");
		if (PortManager.byId(source.getServer(), id).isPresent()) {
			Localizer.replyFailure(source, Tr.of("err.id_exists", Port.normalizeId(id)));
			return 0;
		}
		ServerPlayer player = source.getPlayer();
		Port port = PortManager.createBox(
				source.getServer(),
				source.getLevel().dimension(),
				id,
				StringArgumentType.getString(context, "name"),
				DoubleArgumentType.getDouble(context, "x1"),
				DoubleArgumentType.getDouble(context, "y1"),
				DoubleArgumentType.getDouble(context, "z1"),
				DoubleArgumentType.getDouble(context, "x2"),
				DoubleArgumentType.getDouble(context, "y2"),
				DoubleArgumentType.getDouble(context, "z2"),
				player != null ? player.getYRot() : 0.0F,
				null
		);
		Localizer.reply(source, Tr.of("msg.created", describeBox(port)).withStyle(ChatFormatting.GREEN), true);
		hintWaypoint(source, port);
		return 1;
	}

	/** /Transport port create &lt;id&gt; &lt;name...&gt; - anchor on the command source. */
	private static int create(CommandContext<CommandSourceStack> context, double sizeX, double sizeZ) {
		CommandSourceStack source = context.getSource();
		ServerPlayer player = source.getPlayer();
		String id = StringArgumentType.getString(context, "id");
		String name = StringArgumentType.getString(context, "name");
		if (PortManager.byId(source.getServer(), id).isPresent()) {
			Localizer.replyFailure(source, Tr.of("err.id_exists", Port.normalizeId(id)));
			return 0;
		}
		Vec3 anchor = player != null ? player.position() : source.getPosition();
		Port port = PortManager.create(
				source.getServer(),
				source.getLevel().dimension(),
				id,
				name,
				anchor,
				sizeX,
				sizeZ,
				player != null ? player.getYRot() : 0.0F,
				player != null
						? player.blockPosition().below()
						: net.minecraft.core.BlockPos.containing(source.getPosition()).below()
		);
		Localizer.reply(source, Tr.of("msg.created_quick", port.name(), port.id(),
						Tr.num(anchor.x, 0), Tr.num(anchor.y, 0), Tr.num(anchor.z, 0),
						Tr.num(sizeX, 0), Tr.num(sizeZ, 0), Tr.num(sizeX * 2, 0), Tr.num(sizeZ * 2, 0))
				.withStyle(ChatFormatting.GREEN), true);
		hintWaypoint(source, port);
		return 1;
	}

	/** /Transport port setpos &lt;id&gt; &lt;x1&gt; &lt;y1&gt; &lt;z1&gt; &lt;x2&gt; &lt;y2&gt; &lt;z2&gt; */
	private static int setPos(CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		String id = StringArgumentType.getString(context, "id");
		boolean ok = PortManager.setBox(source.getServer(), id,
				DoubleArgumentType.getDouble(context, "x1"),
				DoubleArgumentType.getDouble(context, "y1"),
				DoubleArgumentType.getDouble(context, "z1"),
				DoubleArgumentType.getDouble(context, "x2"),
				DoubleArgumentType.getDouble(context, "y2"),
				DoubleArgumentType.getDouble(context, "z2"));
		if (!ok) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", id));
			return 0;
		}
		Optional<Port> updated = PortManager.byId(source.getServer(), id);
		Localizer.reply(source, Tr.of("msg.updated",
				updated.map(TransportCommand::describeBox).orElse(Component.empty()))
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/** /Transport port rename &lt;id&gt; &lt;name...&gt; - 中文 and spaces are fine. */
	private static int rename(CommandSourceStack source, String id, String name) {
		if (PortManager.rename(source.getServer(), id, name)) {
			Localizer.reply(source, Tr.of("msg.renamed", name).withStyle(ChatFormatting.GREEN), true);
			return 1;
		}
		Localizer.replyFailure(source, Tr.of("err.unknown_port", id));
		return 0;
	}

	/** /Transport port delete &lt;id&gt; - also clears routes pointing at it. */
	private static int remove(CommandSourceStack source, String id) {
		if (PortManager.remove(source.getServer(), id)) {
			source.sendSuccess(() -> Tr.of("msg.deleted", Port.normalizeId(id))
					.withStyle(ChatFormatting.GREEN), true);
			return 1;
		}
		Localizer.replyFailure(source, Tr.of("err.unknown_port", id));
		return 0;
	}

	// ---------------------------------------------------------------- recorded routes


	/**
	 * Resolves a node argument.
	 *
	 * <p>Relay names may be typed with or without the {@code #} sigil: requiring the prefix was a trap -
	 * {@code /Transport route mark midbc} answered "unknown port" even though the relay existed.
	 *
	 * @return {@code #name} for a relay, the normalised port id for a port, or {@code null}
	 */
	private static String resolveNode(net.minecraft.server.MinecraftServer server, String raw) {
		// Waypoints are the network nodes now; ports and relays remain valid for older recordings.
		if (dev.transport.route.WaypointData.get(server).byId(raw).isPresent()) {
			return raw;
		}
		var data = dev.transport.route.RouteData.get(server);
		String bare = raw.startsWith("#") ? raw.substring(1) : raw;
		if (data.relay(bare).isPresent()) {
			return "#" + bare;
		}
		String id = Port.normalizeId(raw);
		return PortManager.byId(server, id).isPresent() ? id : null;
	}

	private static int routeStart(CommandSourceStack source, String routeId, String fromId, String toId) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		String fromNode = resolveNode(source.getServer(), fromId);
		String toNode = resolveNode(source.getServer(), toId);
		if (fromNode == null || toNode == null) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", fromNode == null ? fromId : toId));
			return 0;
		}
		// Sea routes are sailed: an airport as an endpoint is always a mistake, and offering it in
		// tab-completion just invites that mistake.
		if (PortManager.isAirport(source.getServer(), fromNode)
				|| PortManager.isAirport(source.getServer(), toNode)) {
			Localizer.replyFailure(source, Tr.of("air.not_airport",
					PortManager.isAirport(source.getServer(), fromNode) ? fromId : toId));
			return 0;
		}
		boolean started = dev.transport.route.RouteRecorder.start(player, routeId, fromNode, toNode);
		return started ? 1 : 0;
	}

	private static int routeStop(CommandSourceStack source) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		Optional<dev.transport.route.RecordedRoute> finished =
				dev.transport.route.RouteRecorder.stop(player);
		if (finished.isEmpty()) {
			return 0;
		}
		dev.transport.route.RouteRecorder.save(source.getServer(), finished.get());
		dev.transport.route.RouteMapService.broadcast(source.getServer());
		Localizer.reply(source, Tr.of("route.saved", finished.get().id(),
				String.valueOf(finished.get().steps().size()),
				Tr.num(finished.get().totalBlocks(), 0)).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/** /Transport route mark &lt;port&gt;: while recording, tag the spot where that harbour joins. */
	private static int routeMark(CommandSourceStack source, String portId) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		String nodeId = resolveNode(source.getServer(), portId);
		if (nodeId == null) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", portId));
			return 0;
		}
		if (PortManager.isAirport(source.getServer(), nodeId)) {
			Localizer.replyFailure(source, Tr.of("air.not_airport", portId));
			return 0;
		}
		return dev.transport.route.RouteRecorder.mark(player, nodeId) ? 1 : 0;
	}

	/** /Transport route relay &lt;name&gt;: mark a relay node where the boat is now. */
	private static int routeRelay(CommandSourceStack source, String name) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		return dev.transport.route.RouteRecorder.relayAt(player, name) ? 1 : 0;
	}

	private static int routeRelays(CommandSourceStack source) {
		var relays = dev.transport.route.RouteData.get(source.getServer()).relayList();
		if (relays.isEmpty()) {
			line(source, Tr.of("route.relays_empty"), ChatFormatting.GRAY);
			return 0;
		}
		line(source, Tr.of("route.relays_header", relays.size()), ChatFormatting.GOLD);
		for (var relay : relays) {
			line(source, Tr.of("route.relays_entry", relay.name(),
					String.format("%.0f %.0f %.0f", relay.x(), relay.y(), relay.z()),
					relay.dimension()), ChatFormatting.GRAY);
		}
		return relays.size();
	}

	private static int routeRelayDelete(CommandSourceStack source, String name) {
		boolean removed = dev.transport.route.RouteData.get(source.getServer()).removeRelay(name);
		Localizer.reply(source, Tr.of(removed ? "route.relay_deleted" : "route.relay_unknown", name)
				.withStyle(removed ? ChatFormatting.GREEN : ChatFormatting.YELLOW), true);
		return removed ? 1 : 0;
	}

	private static int routeList(CommandSourceStack source) {
		var routes = dev.transport.route.RouteData.get(source.getServer()).routeList();
		if (routes.isEmpty()) {
			line(source, Tr.of("route.list_empty"), ChatFormatting.GRAY);
			return 0;
		}
		line(source, Tr.of("route.list_header", routes.size()), ChatFormatting.GOLD);
		for (var route : routes) {
			line(source, Tr.of("route.list_entry", route.id(), route.fromPort(), route.toPort(),
					String.valueOf(route.steps().size()), Tr.num(route.totalBlocks(), 0)), ChatFormatting.GRAY);
		}
		return routes.size();
	}

	private static int routeInfo(CommandSourceStack source, String routeId) {
		var found = dev.transport.route.RouteData.get(source.getServer()).byId(routeId);
		if (found.isEmpty()) {
			Localizer.replyFailure(source, Tr.of("route.unknown", routeId));
			return 0;
		}
		var route = found.get();
		line(source, Tr.of("route.info_header", route.id()).withStyle(ChatFormatting.GOLD).getString().isEmpty()
				? Tr.of("route.info_header", route.id()) : Tr.of("route.info_header", route.id()), ChatFormatting.GOLD);
		line(source, Tr.of("route.info_body", route.fromPort(), route.toPort(),
				String.valueOf(route.steps().size()), Tr.num(route.totalBlocks(), 0), route.author()),
				ChatFormatting.GRAY);
		return 1;
	}

	private static int routeDelete(CommandSourceStack source, String routeId) {
		if (!dev.transport.route.RouteData.get(source.getServer()).remove(routeId)) {
			Localizer.replyFailure(source, Tr.of("route.unknown", routeId));
			return 0;
		}
		dev.transport.route.RouteMapService.broadcast(source.getServer());
		Localizer.reply(source, Tr.of("route.deleted", routeId).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/** /Transport port stop &lt;id&gt; &lt;x y z&gt; pins the docking point; {@code clear} restores automatic. */
	private static int portStop(CommandSourceStack source, String rawId, Vec3 point) {
		if (PortManager.byId(source.getServer(), rawId).isEmpty()) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", rawId));
			return 0;
		}
		PortManager.setStop(source.getServer(), rawId, point);
		Localizer.reply(source, point == null
				? Tr.of("msg.stop_cleared", Port.normalizeId(rawId)).withStyle(ChatFormatting.GREEN)
				: Tr.of("msg.stop_set", Port.normalizeId(rawId),
						Tr.num(point.x, 1), Tr.num(point.y, 1), Tr.num(point.z, 1)).withStyle(ChatFormatting.GREEN),
				true);
		return 1;
	}

	/** /Transport port area <id> [seconds]: outline the box in orange particles. */
	private static int portArea(CommandSourceStack source, String rawId, int seconds) {
		Optional<Port> found = PortManager.byId(source.getServer(), rawId);
		if (found.isEmpty()) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", rawId));
			return 0;
		}
		Port port = found.get();
		PortOutlines.show(port, seconds, source.getServer().overworld().getGameTime());
		Localizer.reply(source, Tr.of("msg.area_shown", port.name(), seconds)
				.withStyle(ChatFormatting.GOLD), false);
		return 1;
	}

	/** "name [id]: X .. Y .. Z .. (w x h x d)" as one translatable phrase. */
	private static Component describeBox(Port port) {
		return Tr.of("msg.box", port.name(), port.id(),
				Tr.num(port.area().minX, 1), Tr.num(port.area().maxX, 1),
				Tr.num(port.area().minY, 1), Tr.num(port.area().maxY, 1),
				Tr.num(port.area().minZ, 1), Tr.num(port.area().maxZ, 1),
				Tr.num(port.area().getXsize(), 0), Tr.num(port.area().getYsize(), 0),
				Tr.num(port.area().getZsize(), 0));
	}

	// ---------------------------------------------------------------- navigation

	private static int nav(CommandSourceStack source, String rawId) {
		ServerPlayer player;
		try {
			player = source.getPlayerOrException();
		} catch (Exception e) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		Optional<Port> port = PortManager.byId(source.getServer(), rawId);
		if (port.isEmpty()) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", rawId));
			return 0;
		}
		if (!port.get().dimension().equals(player.level().dimension())) {
			Localizer.replyFailure(source, Tr.of("err.wrong_dimension"));
			return 0;
		}
		if (PortManager.isAirport(source.getServer(), port.get().id())) {
			Localizer.replyFailure(source, Tr.of("air.use_fly", port.get().name()));
			return 0;
		}

		// The destination is all the player needs to name. The route graph works out which recordings
		// (and which relay nodes) connect here to there, and the autopilot follows them in order.
		if (player.level() instanceof net.minecraft.server.level.ServerLevel routeLevel) {
			var routeData = dev.transport.route.RouteData.get(source.getServer());
			var waypoints = dev.transport.route.WaypointData.get(source.getServer());
			String dimension = routeLevel.dimension().identifier().toString();
			var here = PortManager.portAt(routeLevel, player.position());
			// Destination: the harbour's linked waypoints (waypoint model), or the harbour id itself for
			// legacy recordings that used harbours as graph nodes.
			java.util.List<String> targetNodes = new java.util.ArrayList<>(waypoints.linksOf(port.get().id()));
			if (targetNodes.isEmpty()) {
				targetNodes.add(port.get().id());
			}
			java.util.List<String> startNodes = new java.util.ArrayList<>();
			if (here.isPresent()) {
				startNodes.addAll(waypoints.linksOf(here.get().id()));
				if (startNodes.isEmpty()) {
					startNodes.add(here.get().id());
				}
			}
			if (startNodes.isEmpty()) {
				// A relay is a legitimate place to start a voyage from - it is where the previous
				// recording ended, so the boat is already on the network there.
				routeData.relayNear(dimension, player.getX(), player.getZ(), 24.0)
						.ifPresent(relay -> startNodes.add(
								dev.transport.route.RouteGraph.relayNode(relay.name())));
			}
			String startNode = startNodes.isEmpty() ? null : startNodes.get(0);
			if (startNode == null) {
				// Mid-voyage diversion: the player is already on a recorded line and wants to switch at
				// the next node instead of sailing back to a harbour.
				dev.transport.route.RouteGraph.Leg current =
						dev.transport.route.RouteNavigator.currentLeg(player.getUUID());
				if (current == null) {
					Localizer.replyFailure(source, Tr.of("nav.need_port", port.get().name()));
					return 0;
				}
				var legs = dev.transport.route.RoutePlanner.plan(routeLevel,
						java.util.List.of(current.toNode()), targetNodes);
				if (legs.isEmpty()) {
					legs = dev.transport.route.RouteGraph.findPathAny(routeData,
							java.util.List.of(current.toNode()), targetNodes);
				}
				if (legs.isEmpty()) {
					String targetViaRelay = dev.transport.route.RouteGraph.relayNodeNear(routeData, dimension,
							port.get().dock().getX() + 0.5, port.get().dock().getZ() + 0.5, 32.0);
					if (targetViaRelay != null) {
						legs = dev.transport.route.RouteGraph.findPath(routeData,
								dev.transport.route.RouteGraph.node(current.toNode()), targetViaRelay);
					}
				}
				if (legs.isEmpty()) {
					// Last resort: a clear straight line needs no recording at all.
					var direct = dev.transport.route.DirectLegs.find(routeLevel,
							java.util.List.of(current.toNode()), targetNodes);
					if (direct.isPresent()) {
						legs = java.util.List.of(direct.get());
					}
				}
				if (legs.isEmpty()) {
					Localizer.replyFailure(source, Tr.of("nav.needs_route", port.get().name()));
					return 0;
				}
				// Keep the rest of the current leg as the first leg: the chain must start where the hull
				// actually is. Dropping it made the boat leave the channel and drive straight at the
				// junction node, which is normally behind a bank - the reported "it just sits there".
				var plan = dev.transport.route.RouteNavigator.activePlan(player.getUUID());
				if (plan != null && player.getVehicle()
						instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat boat) {
					double arc = dev.transport.route.RouteNavigator.currentArc(
							player.getUUID(), boat, plan);
					if (arc < current.stopArc() - 2.0) {
						java.util.List<dev.transport.route.RouteGraph.Leg> chain = new java.util.ArrayList<>();
						chain.add(new dev.transport.route.RouteGraph.Leg(current.routeId(),
								current.reversed(), current.fromNode(), current.toNode(), arc,
								current.stopArc()));
						chain.addAll(legs);
						legs = chain;
					}
				}
				PortManager.startNav(player, port.get());
				dev.transport.route.RouteNavigator.setVoyage(player.getUUID(), legs);
				dev.transport.ship.AutopilotService.clearCooldown(player);
				if (player.getVehicle() instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat boat
						&& dev.transport.ship.ShipTracker.isInWater(boat)) {
					dev.transport.ship.AutopilotService.engage(player);
				}
				Localizer.reply(source, Tr.of("nav.legs", legs.size(), port.get().name())
						.withStyle(ChatFormatting.AQUA), false);
				return 1;
			}
			// Legacy fallback: a recording whose endpoints are harbours/relays still resolves through the
			// harbour id or the relay next to the dock.
			String startViaRelay = dev.transport.route.RouteGraph.relayNodeNear(routeData, dimension,
					player.getX(), player.getZ(), 32.0);
			String targetViaRelay = dev.transport.route.RouteGraph.relayNodeNear(routeData, dimension,
					port.get().dock().getX() + 0.5, port.get().dock().getZ() + 0.5, 32.0);
			java.util.List<dev.transport.route.RouteGraph.Leg> legs =
					dev.transport.route.RoutePlanner.plan(routeLevel, startNodes, targetNodes);
			if (legs.isEmpty()) {
				legs = dev.transport.route.RouteGraph.findPathAny(routeData, startNodes, targetNodes);
			}
			if (legs.isEmpty() && startViaRelay != null) {
				legs = dev.transport.route.RouteGraph.findPathAny(routeData,
						java.util.List.of(startViaRelay), targetNodes);
			}
			if (legs.isEmpty() && targetViaRelay != null) {
				legs = dev.transport.route.RouteGraph.findPathAny(routeData, startNodes,
						java.util.List.of(targetViaRelay));
			}
			if (legs.isEmpty()) {
				// No recording connects these harbours: sail the straight line if it is open water.
				var direct = dev.transport.route.DirectLegs.find(routeLevel, startNodes, targetNodes);
				if (direct.isPresent()) {
					legs = java.util.List.of(direct.get());
				}
			}
			if (legs.isEmpty()) {
				Localizer.replyFailure(source, Tr.of("nav.needs_route", port.get().name()));
				return 0;
			}
			PortManager.startNav(player, port.get());
			// startNav resets the follower, so the chain has to be installed after it.
			dev.transport.route.RouteNavigator.setVoyage(player.getUUID(), legs);
			dev.transport.ship.AutopilotService.clearCooldown(player);
			if (player.getVehicle() instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat boat
					&& dev.transport.ship.ShipTracker.isInWater(boat)) {
				dev.transport.ship.AutopilotService.engage(player);
			}
			Localizer.reply(source, Tr.of("nav.legs", legs.size(), port.get().name())
					.withStyle(ChatFormatting.AQUA), false);
			return 1;
		}
		Localizer.replyFailure(source, Tr.of("nav.needs_route", port.get().name()));
		Localizer.replyFailure(source, Tr.of("nav.needs_route", port.get().name()));
		return 0;
	}

	/** /Transport fly &lt;airport&gt;: the air counterpart of nav; sea ports are refused. */
	private static int fly(CommandSourceStack source, String rawId) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		var found = PortManager.byId(source.getServer(), rawId);
		if (found.isEmpty()) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", rawId));
			return 0;
		}
		Port port = found.get();
		if (!PortManager.isAirport(source.getServer(), port.id())) {
			Localizer.replyFailure(source, Tr.of("air.not_airport", port.name()));
			return 0;
		}
		if (!(player.getVehicle() instanceof net.minecraft.world.entity.Entity mount)
				|| mount.getType() != net.minecraft.world.entity.EntityType.HAPPY_GHAST) {
			Localizer.replyFailure(source, Tr.of("air.need_ghast", port.name()));
			return 0;
		}
		PortManager.startNav(player, port);
		dev.transport.ship.AirNavigator.begin(player, port);
		Localizer.reply(source, Tr.of("air.depart", port.name())
				.withStyle(ChatFormatting.AQUA), false);
		return 1;
	}

	private static int stop(CommandSourceStack source) {
		ServerPlayer player;
		try {
			player = source.getPlayerOrException();
		} catch (Exception e) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		PortManager.stopNav(player);
		dev.transport.ship.AirNavigator.stop(player);
		line(source, Tr.of("nav.stopped"), ChatFormatting.GRAY);
		return 1;
	}

	/** /Transport autopilot [on|off]. */
	private static int autopilot(CommandSourceStack source, boolean engage) {
		ServerPlayer player;
		try {
			player = source.getPlayerOrException();
		} catch (Exception e) {
			Localizer.replyFailure(source, Tr.of("err.need_player_boat"));
			return 0;
		}
		if (!engage) {
			dev.transport.ship.AutopilotService.disengage(player, Tr.of("autopilot.off"));
			return 1;
		}
		return dev.transport.ship.AutopilotService.engage(player) ? 1 : 0;
	}

	// ---------------------------------------------------------------- misc

	/**
	 * /Transport minecart [multiplier]: scale every minecart's speed cap.
	 *
	 * <p>Persisted to config; applies immediately because the mixin reads the field each call.
	 */
	/** /Transport waypoint create &lt;id&gt; &lt;name&gt;: a network node at the player's feet. */
	private static int waypointCreate(CommandSourceStack source, String id, String name) {
		String normalized = id.toLowerCase(java.util.Locale.ROOT);
		dev.transport.route.WaypointData data =
				dev.transport.route.WaypointData.get(source.getServer());
		if (data.byId(normalized).isPresent()) {
			Localizer.replyFailure(source, Tr.of("waypoint.exists", normalized));
			return 0;
		}
		ServerPlayer player = source.getPlayer();
		Vec3 at = player != null ? player.position() : source.getPosition();
		String dimension = source.getLevel().dimension().identifier().toString();
		// Duplicate guard: two nodes on the same block make the map lie (two parallel links, zero-length
		// distances) and are almost always a mis-click.
		double spacing = dev.transport.TransportConfig.get().waypointMinSpacing;
		if (spacing > 0.0) {
			var nearest = data.nearest(dimension, at.x, at.z, spacing);
			if (nearest.isPresent()) {
				Localizer.replyFailure(source, Tr.of("waypoint.too_close", nearest.get().id(),
						Tr.num(Math.sqrt(Math.pow(nearest.get().x() - at.x, 2)
								+ Math.pow(nearest.get().z() - at.z, 2)), 1)));
				return 0;
			}
		}
		data.put(new dev.transport.route.WaypointData.Waypoint(normalized, name, dimension,
				at.x, at.y, at.z, dev.transport.route.WaypointData.Kind.SEA));
		Localizer.reply(source, Tr.of("waypoint.created", normalized, normalized).withStyle(ChatFormatting.GREEN),
				true);
		dev.transport.route.WaypointMapService.markDirty();
		return 1;
	}

	private static int waypointDelete(CommandSourceStack source, String id) {
		if (!dev.transport.route.WaypointData.get(source.getServer()).remove(id)) {
			Localizer.replyFailure(source, Tr.of("waypoint.unknown", id));
			return 0;
		}
		Localizer.reply(source, Tr.of("waypoint.deleted", id).withStyle(ChatFormatting.YELLOW), true);
		dev.transport.route.WaypointMapService.markDirty();
		return 1;
	}

	private static int waypointRename(CommandSourceStack source, String id, String name) {
		if (!dev.transport.route.WaypointData.get(source.getServer()).rename(id, name)) {
			Localizer.replyFailure(source, Tr.of("waypoint.unknown", id));
			return 0;
		}
		Localizer.reply(source, Tr.of("waypoint.renamed", id, name)
				.withStyle(ChatFormatting.GREEN), true);
		dev.transport.route.WaypointMapService.markDirty();
		return 1;
	}

	/** /Transport waypoint link|unlink &lt;port&gt; &lt;waypoint&gt;: harbour entrance. */
	private static int waypointLink(CommandSourceStack source, String portId, String waypointId,
			boolean link) {
		if (PortManager.byId(source.getServer(), portId).isEmpty()) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", portId));
			return 0;
		}
		dev.transport.route.WaypointData data =
				dev.transport.route.WaypointData.get(source.getServer());
		if (data.byId(waypointId).isEmpty()) {
			Localizer.replyFailure(source, Tr.of("waypoint.unknown", waypointId));
			return 0;
		}
		boolean changed = link
				? data.link(Port.normalizeId(portId), waypointId)
				: data.unlink(Port.normalizeId(portId), waypointId);
		if (!changed) {
			Localizer.replyFailure(source, Tr.of(link ? "waypoint.already_linked" : "waypoint.not_linked",
					portId, waypointId));
			return 0;
		}
		Localizer.reply(source, Tr.of(link ? "waypoint.linked" : "waypoint.unlinked",
				portId, waypointId).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int waypointList(CommandSourceStack source) {
		java.util.List<dev.transport.route.WaypointData.Waypoint> all =
				dev.transport.route.WaypointData.get(source.getServer()).waypointList();
		if (all.isEmpty()) {
			Localizer.reply(source, Tr.of("waypoint.empty").withStyle(ChatFormatting.GRAY), false);
			return 0;
		}
		line(source, Tr.of("waypoint.list_header", String.valueOf(all.size())), ChatFormatting.GOLD);
		for (var waypoint : all) {
			line(source, Tr.of("waypoint.list_entry", waypoint.id(), waypoint.displayName(),
					Tr.num(waypoint.x(), 0), Tr.num(waypoint.z(), 0)), ChatFormatting.GRAY);
		}
		return all.size();
	}

	private static int waypointInfo(CommandSourceStack source, String id) {
		var data = dev.transport.route.WaypointData.get(source.getServer());
		var waypoint = data.byId(id).orElse(null);
		if (waypoint == null) {
			Localizer.replyFailure(source, Tr.of("waypoint.unknown", id));
			return 0;
		}
		line(source, Tr.of("waypoint.info_header", waypoint.id(), waypoint.displayName()),
				ChatFormatting.GOLD);
		line(source, Tr.of("waypoint.info_pos", Tr.num(waypoint.x(), 0), Tr.num(waypoint.y(), 0),
				Tr.num(waypoint.z(), 0), waypoint.dimension()), ChatFormatting.GRAY);
		java.util.List<String> ports = new java.util.ArrayList<>();
		data.linkMap().forEach((port, ids) -> {
			if (ids.contains(waypoint.id())) {
				ports.add(port);
			}
		});
		line(source, Tr.of("waypoint.info_ports", ports.isEmpty() ? "-" : String.join(", ", ports)),
				ChatFormatting.GRAY);
		// Edges are recordings, not links: show which legs touch this node so "what is connected" has an
		// answer without opening the route list.
		java.util.List<String> legs = new java.util.ArrayList<>();
		for (var route : dev.transport.route.RouteData.get(source.getServer()).routeList()) {
			if (route.fromPort().equals(waypoint.id())) {
				legs.add(route.id() + " -> " + route.toPort());
			} else if (route.toPort().equals(waypoint.id())) {
				legs.add(route.id() + " <- " + route.fromPort());
			}
		}
		line(source, Tr.of("waypoint.info_legs", legs.isEmpty() ? "-" : String.join(", ", legs)),
				ChatFormatting.GRAY);
		if (waypoint.kind() == dev.transport.route.WaypointData.Kind.SEA) {
			// The one outgoing auto link this node would take: nearest sea node with a clear water line.
			// Incoming links are not listed here - they belong to the other nodes' entries.
			var level = dev.transport.route.WaypointMapService.levelOf(source.getServer(),
					waypoint.dimension());
			java.util.List<String> linked = new java.util.ArrayList<>();
			if (level != null) {
				double limit = dev.transport.route.NetworkGraph.AUTO_LINK_RADIUS;
				for (var other : data.waypointList()) {
					if (other.id().equals(waypoint.id())
							|| other.kind() != dev.transport.route.WaypointData.Kind.SEA
							|| !other.dimension().equals(waypoint.dimension())) {
						continue;
					}
					double dx = other.x() - waypoint.x();
					double dz = other.z() - waypoint.z();
					if (dx * dx + dz * dz > limit * limit) {
						continue;
					}
					if (dev.transport.route.DirectLegs.visible(level, waypoint, other)) {
						linked.add(other.id());
					}
				}
			}			line(source, Tr.of("waypoint.info_straight", linked.isEmpty() ? "-" : String.join(", ", linked)),
					ChatFormatting.AQUA);
		}
		return 1;
	}

	/**
	 * After a harbour is created, name the nearest waypoint so linking is one obvious command.
	 *
	 * <p>Links are deliberately manual - proximity is not connectivity: the nearest node may be across a
	 * river or belong to another channel. The hint only removes the "which waypoint was it" lookup.
	 */
	private static void hintWaypoint(CommandSourceStack source, Port port) {
		String dimension = port.dimension().identifier().toString();
		int radius = dev.transport.TransportConfig.get().autoLinkRadius;
		var waypoint = dev.transport.route.WaypointData.get(source.getServer())
				.nearest(dimension, port.center().x, port.center().z, radius);
		if (waypoint.isEmpty()) {
			return;
		}
		var found = waypoint.get();
		if (dev.transport.TransportConfig.get().autoLinkPorts
				&& dev.transport.route.WaypointData.get(source.getServer())
						.link(port.id(), found.id())) {
			Localizer.reply(source, Tr.of("waypoint.auto_linked", port.id(), found.id())
					.withStyle(ChatFormatting.GREEN), false);
			dev.transport.route.WaypointMapService.markDirty();
			return;
		}
		Localizer.reply(source,
				Tr.of("waypoint.link_hint", found.displayName(), found.id(), port.id(), found.id())
						.withStyle(ChatFormatting.GRAY), false);
	}

	/** /Transport waypoint lock [radius]: freeze the current automatic waypoint edges. */
	private static int waypointLock(CommandSourceStack source, int radius) {
		var server = source.getServer();
		var data = dev.transport.route.WaypointData.get(server);
		java.util.List<dev.transport.route.WaypointData.Waypoint> sea = new java.util.ArrayList<>();
		for (var waypoint : data.waypointList()) {
			if (waypoint.kind() == dev.transport.route.WaypointData.Kind.SEA) {
				sea.add(waypoint);
			}
		}
		int locked = 0;
		for (int i = 0; i < sea.size(); i++) {
			for (int j = i + 1; j < sea.size(); j++) {
				var a = sea.get(i);
				var b = sea.get(j);
				if (!a.dimension().equals(b.dimension())) {
					continue;
				}
				double dx = a.x() - b.x();
				double dz = a.z() - b.z();
				if (dx * dx + dz * dz > (double) radius * radius) {
					continue;
				}
				var level = dev.transport.route.WaypointMapService.levelOf(server, a.dimension());
				if (level == null || !dev.transport.route.DirectLegs.visible(level, a, b)) {
					continue;
				}
				if (data.lockEdge(a.id(), b.id())) {
					locked++;
				}
			}
		}
		dev.transport.route.WaypointMapService.markDirty();
		Localizer.reply(source, Tr.of("waypoint.locked", String.valueOf(locked), String.valueOf(radius))
				.withStyle(ChatFormatting.GREEN), true);
		return locked;
	}

	/** /Transport waypoint autolink [radius]: link every harbour to its nearest waypoint. */
	private static int waypointAutolink(CommandSourceStack source, int radius) {
		var server = source.getServer();
		var waypoints = dev.transport.route.WaypointData.get(server);
		int linked = 0;
		int skipped = 0;
		for (Port port : PortManager.all(server)) {
			String dimension = port.dimension().identifier().toString();
			var found = waypoints.nearest(dimension, port.center().x, port.center().z, radius);
			if (found.isEmpty() || !waypoints.link(port.id(), found.get().id())) {
				skipped++;
				continue;
			}
			linked++;
		}
		dev.transport.route.WaypointMapService.markDirty();
		Localizer.reply(source, Tr.of("waypoint.autolink_done", String.valueOf(linked),
				String.valueOf(skipped), String.valueOf(radius))
				.withStyle(ChatFormatting.GREEN), true);
		return linked;
	}

	/** /Transport route duplicates: recordings that connect the same two nodes. */
	private static int routeDuplicates(CommandSourceStack source) {
		java.util.Map<String, java.util.List<String>> byPair = new java.util.LinkedHashMap<>();
		for (var route : dev.transport.route.RouteData.get(source.getServer()).routeList()) {
			String a = route.fromPort();
			String b = route.toPort();
			String pair = a.compareTo(b) <= 0 ? a + " <-> " + b : b + " <-> " + a;
			byPair.computeIfAbsent(pair, key -> new java.util.ArrayList<>()).add(route.id());
		}
		int found = 0;
		for (var entry : byPair.entrySet()) {
			if (entry.getValue().size() < 2) {
				continue;
			}
			found++;
			line(source, Tr.of("route.duplicates_entry", entry.getKey(),
					String.join(", ", entry.getValue())), ChatFormatting.YELLOW);
		}
		if (found == 0) {
			Localizer.reply(source, Tr.of("route.duplicates_none").withStyle(ChatFormatting.GRAY), false);
			return 0;
		}
		line(source, Tr.of("route.duplicates_header", String.valueOf(found)), ChatFormatting.GOLD);
		return found;
	}

	/** /Transport route endpoints &lt;id&gt; &lt;from&gt; &lt;to&gt;: bind a sailed leg to its nodes. */
	private static int routeEndpoints(CommandSourceStack source, String routeId, String fromId,
			String toId) {
		String fromNode = resolveNode(source.getServer(), fromId);
		String toNode = resolveNode(source.getServer(), toId);
		if (fromNode == null || toNode == null) {
			Localizer.replyFailure(source, Tr.of("err.unknown_port", fromNode == null ? fromId : toId));
			return 0;
		}
		var updated = dev.transport.route.RouteData.get(source.getServer())
				.setEndpoints(routeId, fromNode, toNode);
		if (updated.isEmpty()) {
			Localizer.replyFailure(source, Tr.of("route.unknown", routeId));
			return 0;
		}
		dev.transport.route.RouteMapService.broadcast(source.getServer());
		Localizer.reply(source, Tr.of("route.endpoints_set", routeId, fromNode, toNode)
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/** /Transport line create &lt;id&gt; &lt;name&gt;: a named ordered list of legs. */
	private static int lineCreate(CommandSourceStack source, String rawId, String name) {
		String id = rawId.toLowerCase(java.util.Locale.ROOT);
		var data = dev.transport.route.LineData.get(source.getServer());
		if (data.byId(id).isPresent()) {
			Localizer.replyFailure(source, Tr.of("line.exists", id));
			return 0;
		}
		data.put(new dev.transport.route.LineData.Line(id, name, java.util.List.of()));
		Localizer.reply(source, Tr.of("line.created", id, name).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int lineExtend(CommandSourceStack source, String lineId, String segment, boolean reverse) {
		var data = dev.transport.route.LineData.get(source.getServer());
		if (dev.transport.route.RouteData.get(source.getServer()).byId(segment).isEmpty()) {
			Localizer.replyFailure(source, Tr.of("line.segment_unknown", segment));
			return 0;
		}
		if (data.byId(lineId).isEmpty()) {
			Localizer.replyFailure(source, Tr.of("line.unknown", lineId));
			return 0;
		}
		if (!data.extend(lineId, segment, reverse)) {
			Localizer.replyFailure(source, Tr.of("line.already_contains", segment));
			return 0;
		}
		Integer size = data.byId(lineId).map(line -> line.legs().size()).orElse(0);
		Localizer.reply(source, Tr.of("line.updated", lineId, String.valueOf(size))
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int lineInsert(CommandSourceStack source, String lineId, String after, String segment) {
		var data = dev.transport.route.LineData.get(source.getServer());
		if (dev.transport.route.RouteData.get(source.getServer()).byId(segment).isEmpty()) {
			Localizer.replyFailure(source, Tr.of("line.segment_unknown", segment));
			return 0;
		}
		if (!data.insertAfter(lineId, after, segment, false)) {
			Localizer.replyFailure(source, Tr.of("line.no_anchor", after));
			return 0;
		}
		Integer size = data.byId(lineId).map(line -> line.legs().size()).orElse(0);
		Localizer.reply(source, Tr.of("line.updated", lineId, String.valueOf(size))
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int lineDetach(CommandSourceStack source, String lineId, String segment) {
		if (!dev.transport.route.LineData.get(source.getServer()).detach(lineId, segment)) {
			Localizer.replyFailure(source, Tr.of("line.detach_failed", lineId, segment));
			return 0;
		}
		Localizer.reply(source, Tr.of("line.detached", lineId, segment)
				.withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}

	private static int lineRename(CommandSourceStack source, String lineId, String name) {
		if (!dev.transport.route.LineData.get(source.getServer()).rename(lineId, name)) {
			Localizer.replyFailure(source, Tr.of("line.unknown", lineId));
			return 0;
		}
		Localizer.reply(source, Tr.of("line.renamed", lineId, name).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int lineDelete(CommandSourceStack source, String lineId) {
		if (!dev.transport.route.LineData.get(source.getServer()).remove(lineId)) {
			Localizer.replyFailure(source, Tr.of("line.unknown", lineId));
			return 0;
		}
		Localizer.reply(source, Tr.of("line.deleted", lineId).withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}

	private static int lineList(CommandSourceStack source) {
		var all = dev.transport.route.LineData.get(source.getServer()).lineList();
		if (all.isEmpty()) {
			Localizer.reply(source, Tr.of("line.list_empty").withStyle(ChatFormatting.GRAY), false);
			return 0;
		}
		line(source, Tr.of("line.list_header", String.valueOf(all.size())), ChatFormatting.GOLD);
		for (var line : all) {
			line(source, Tr.of("line.list_entry", line.id(), line.displayName(),
					String.valueOf(line.legs().size())), ChatFormatting.GRAY);
		}
		return all.size();
	}

	private static int lineInfo(CommandSourceStack source, String lineId) {
		var line = dev.transport.route.LineData.get(source.getServer()).byId(lineId).orElse(null);
		if (line == null) {
			Localizer.replyFailure(source, Tr.of("line.unknown", lineId));
			return 0;
		}
		line(source, Tr.of("line.info_header", line.id(), line.displayName()), ChatFormatting.GOLD);
		if (line.legs().isEmpty()) {
			line(source, Tr.of("line.info_empty"), ChatFormatting.GRAY);
			return 1;
		}
		java.util.List<String> legs = new java.util.ArrayList<>();
		for (var leg : line.legs()) {
			legs.add(leg.segment() + (leg.reverse() ? " (反向)" : ""));
		}
		line(source, Tr.of("line.info_legs", String.join(" → ", legs)), ChatFormatting.GRAY);
		return 1;
	}

	/** /Transport waypoint kind &lt;id&gt; &lt;sea|air&gt;: which network the node belongs to. */
	private static int waypointKind(CommandSourceStack source, String id, String kindName) {
		dev.transport.route.WaypointData.Kind kind =
				"air".equalsIgnoreCase(kindName) ? dev.transport.route.WaypointData.Kind.AIR
						: dev.transport.route.WaypointData.Kind.SEA;
		if (!dev.transport.route.WaypointData.get(source.getServer()).setKind(id, kind)) {
			Localizer.replyFailure(source, Tr.of("waypoint.unknown", id));
			return 0;
		}
		dev.transport.route.WaypointMapService.markDirty();
		Localizer.reply(source, Tr.of("waypoint.kind_set", id,
				kind.name().toLowerCase(java.util.Locale.ROOT)).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/** /Transport waypoint migrate: legacy ports/relays become waypoints, harbours get links. */
	private static int waypointMigrate(CommandSourceStack source) {
		net.minecraft.server.MinecraftServer server = source.getServer();
		dev.transport.route.RouteData routes = dev.transport.route.RouteData.get(server);
		dev.transport.route.WaypointData waypoints = dev.transport.route.WaypointData.get(server);
		int created = 0;
		int linked = 0;
		for (dev.transport.route.RecordedRoute route : routes.routeList()) {
			String dimension = migrationDimension(server, route);
			String from = stripSigil(route.fromPort());
			String to = stripSigil(route.toPort());
			if (waypoints.byId(from).isEmpty()) {
				Vec3 start = route.start();
				waypoints.put(new dev.transport.route.WaypointData.Waypoint(from, from, dimension,
						start.x, start.y, start.z, dev.transport.route.WaypointData.Kind.SEA));
				created++;
			}
			if (waypoints.byId(to).isEmpty()) {
				Vec3 end = route.pointAt(route.totalBlocks());
				waypoints.put(new dev.transport.route.WaypointData.Waypoint(to, to, dimension,
						end.x, end.y, end.z, dev.transport.route.WaypointData.Kind.SEA));
				created++;
			}
			if (PortManager.byId(server, from).isPresent() && waypoints.link(from, from)) {
				linked++;
			}
			if (PortManager.byId(server, to).isPresent() && waypoints.link(to, to)) {
				linked++;
			}
			for (var junction : route.junctions().entrySet()) {
				String portId = stripSigil(junction.getKey());
				if (waypoints.byId(portId).isEmpty()) {
					Vec3 point = route.pointAt(junction.getValue());
					waypoints.put(new dev.transport.route.WaypointData.Waypoint(portId, portId,
							dimension, point.x, point.y, point.z, dev.transport.route.WaypointData.Kind.SEA));
					created++;
				}
				if (PortManager.byId(server, portId).isPresent() && waypoints.link(portId, portId)) {
					linked++;
				}
			}
		}
		for (var relay : routes.relayList()) {
			String id = "wp_" + relay.name();
			if (waypoints.byId(id).isEmpty()) {
				waypoints.put(new dev.transport.route.WaypointData.Waypoint(id, relay.name(),
						relay.dimension(), relay.x(), relay.y(), relay.z(), dev.transport.route.WaypointData.Kind.SEA));
				created++;
			}
		}
		dev.transport.route.WaypointMapService.markDirty();
		dev.transport.route.RouteMapService.broadcast(server);
		Localizer.reply(source, Tr.of("waypoint.migrated", String.valueOf(created),
				String.valueOf(linked)).withStyle(ChatFormatting.GREEN), true);
		return created + linked;
	}

	private static String stripSigil(String id) {
		return id != null && id.startsWith("#") ? id.substring(1) : id;
	}

	/** Dimension of a legacy recording: taken from one of its harbour endpoints, else the overworld. */
	private static String migrationDimension(net.minecraft.server.MinecraftServer server,
			dev.transport.route.RecordedRoute route) {
		var from = PortManager.byId(server, route.fromPort());
		if (from.isPresent()) {
			return from.get().dimension().identifier().toString();
		}
		var to = PortManager.byId(server, route.toPort());
		return to.map(port -> port.dimension().identifier().toString())
				.orElse("minecraft:overworld");
	}

	/** /Transport editor add &lt;player&gt;: let a builder maintain routes without GM. */
	private static int editorAdd(CommandSourceStack source, String name) {
		ServerPlayer target = source.getServer().getPlayerList().getPlayerByName(name);
		if (target == null) {
			Localizer.replyFailure(source, Tr.of("editor.unknown_player", name));
			return 0;
		}
		dev.transport.permission.RouteEditors.get(source.getServer())
				.add(target.getUUID(), target.getScoreboardName());
		Localizer.reply(source, Tr.of("editor.added", target.getScoreboardName())
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/** /Transport editor remove &lt;player&gt;: accepts the roster name or the raw UUID. */
	private static int editorRemove(CommandSourceStack source, String name) {
		dev.transport.permission.RouteEditors editors =
				dev.transport.permission.RouteEditors.get(source.getServer());
		java.util.UUID found = editors.entries().stream()
				.filter(entry -> entry.name().equalsIgnoreCase(name)
						|| entry.id().toString().equalsIgnoreCase(name))
				.map(dev.transport.permission.RouteEditors.Editor::id)
				.findFirst()
				.orElse(null);
		if (found == null || !editors.remove(found)) {
			Localizer.replyFailure(source, Tr.of("editor.not_found", name));
			return 0;
		}
		Localizer.reply(source, Tr.of("editor.removed", name).withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}

	private static int editorList(CommandSourceStack source) {
		java.util.List<String> names = dev.transport.permission.RouteEditors
				.get(source.getServer()).names();
		if (names.isEmpty()) {
			Localizer.reply(source, Tr.of("editor.empty").withStyle(ChatFormatting.GRAY), false);
			return 0;
		}
		Localizer.reply(source, Tr.of("editor.list", String.join(", ", names))
				.withStyle(ChatFormatting.AQUA), false);
		return names.size();
	}

	/**
	 * /Transport sketch marker &lt;line&gt; &lt;x&gt; &lt;z&gt;: 在线路上加一个方块标记；同一位置已有标记则删除。
	 *
	 * <p>和客户端 Shift+左键是同一套规则（6 格内算同一个标记），方便管理员在没有客户端时也能摆标记。
	 */
	private static int sketchMarker(CommandSourceStack source, String line, int x, int z) {
		var data = dev.transport.route.SketchData.get(source.getServer());
		boolean removed = data.removeMarkerNear(line, x, z, 6.0);
		if (!removed && !data.addMarker(line, x, z)) {
			Localizer.replyFailure(source, Tr.of("sketch.marker_unknown", line));
			return 0;
		}
		dev.transport.route.SketchMapService.markDirty();
		Localizer.reply(source, Tr.of(removed ? "sketch.marker_removed" : "sketch.marker_added",
				line, String.valueOf(x), String.valueOf(z)).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/** /Transport sketch point &lt;line&gt; &lt;x&gt; &lt;z&gt;: append a vertex to a hand-drawn line. */
	private static int sketchPoint(CommandSourceStack source, String line, double x, double z) {
		// 维度取命令源所在的维度：同一个控制台点出来的点不该跑到别的世界去。
		var sketch = dev.transport.route.SketchData.get(source.getServer())
				.appendPoint(line, (int) Math.round(x), (int) Math.round(z), 0,
						dev.transport.route.SketchKind.SEA, false,
						source.getLevel().dimension().identifier().toString());
		dev.transport.route.SketchMapService.markDirty();
		Localizer.reply(source, Tr.of("sketch.point", line, String.valueOf(sketch.points().size()))
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int sketchJoin(CommandSourceStack source, String target, String sourceLine,
			boolean reverse) {
		if (!dev.transport.route.SketchData.get(source.getServer()).join(target, sourceLine, reverse)) {
			Localizer.replyFailure(source, Tr.of("sketch.join_failed", target, sourceLine));
			return 0;
		}
		dev.transport.route.SketchMapService.markDirty();
		Localizer.reply(source, Tr.of("sketch.joined", sourceLine, target)
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int sketchMovePoint(CommandSourceStack source, String line, int index, int x, int z) {
		if (!dev.transport.route.SketchData.get(source.getServer()).setPoint(line, index, x, z)) {
			Localizer.replyFailure(source, Tr.of("sketch.point_unknown", line, String.valueOf(index)));
			return 0;
		}
		dev.transport.route.SketchMapService.markDirty();
		Localizer.reply(source, Tr.of("sketch.point_moved", line, String.valueOf(index))
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int sketchDelPoint(CommandSourceStack source, String line, int index) {
		if (!dev.transport.route.SketchData.get(source.getServer()).removePoint(line, index)) {
			Localizer.replyFailure(source, Tr.of("sketch.point_unknown", line, String.valueOf(index)));
			return 0;
		}
		dev.transport.route.SketchMapService.markDirty();
		Localizer.reply(source, Tr.of("sketch.point_deleted", line, String.valueOf(index))
				.withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}

	private static int sketchInsert(CommandSourceStack source, String line, int index, int x, int z) {
		var sketch = dev.transport.route.SketchData.get(source.getServer()).insertPoint(line, index, x, z);
		if (sketch == null) {
			Localizer.replyFailure(source, Tr.of("sketch.unknown", line));
			return 0;
		}
		dev.transport.route.SketchMapService.markDirty();
		Localizer.reply(source, Tr.of("sketch.inserted", line, String.valueOf(index))
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int sketchRename(CommandSourceStack source, String oldName, String newName) {
		if (!dev.transport.route.SketchData.get(source.getServer()).rename(oldName, newName)) {
			Localizer.replyFailure(source, Tr.of("sketch.rename_failed", oldName, newName));
			return 0;
		}
		dev.transport.route.SketchMapService.markDirty();
		Localizer.reply(source, Tr.of("sketch.renamed", oldName, newName)
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int sketchList(CommandSourceStack source) {
		var sketches = dev.transport.route.SketchData.get(source.getServer()).sketchList();
		if (sketches.isEmpty()) {
			line(source, Tr.of("sketch.empty"), ChatFormatting.GRAY);
			return 0;
		}
		for (var sketch : sketches) {
			// 维度 + 类型一起显示：同名线在三个世界里各画一条时，光看名字分不出是哪一条。
			String where = sketch.dimensionOrOverworld() + " · "
					+ sketch.kind().name().toLowerCase(java.util.Locale.ROOT);
			line(source, Tr.of("sketch.entry", sketch.name(),
					String.valueOf(sketch.points().size()), where), ChatFormatting.GRAY);
		}
		return sketches.size();
	}

	private static int sketchClear(CommandSourceStack source, String line) {
		boolean removed = dev.transport.route.SketchData.get(source.getServer()).clear(line);
		dev.transport.route.SketchMapService.markDirty();
		Localizer.reply(source, Tr.of(removed ? "sketch.cleared" : "sketch.unknown", line)
				.withStyle(removed ? ChatFormatting.GREEN : ChatFormatting.YELLOW), true);
		return removed ? 1 : 0;
	}

	/** /Transport airport create &lt;id&gt; &lt;name&gt;: an air-only station at the player's feet. */
	private static int airportCreate(CommandSourceStack source, String id, String name) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		PortManager.createAirport(source.getServer(), id, name, player.position(), player.level().dimension());
		Localizer.reply(source, Tr.of("air.created", name, Port.normalizeId(id))
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int airportList(CommandSourceStack source) {
		var airports = PortManager.airports(source.getServer());
		if (airports.isEmpty()) {
			line(source, Tr.of("air.empty"), ChatFormatting.GRAY);
			return 0;
		}
		line(source, Tr.of("air.header", airports.size()), ChatFormatting.GOLD);
		for (Port port : airports) {
			line(source, Tr.of("air.entry", port.name(), port.id(),
					String.format("%.0f %.0f %.0f", port.dock().getX(), port.dock().getY(), port.dock().getZ())),
					ChatFormatting.GRAY);
		}
		return airports.size();
	}

	/** /Transport minecart with no argument: show the current multiplier and mode. */
	private static int minecartStatus(CommandSourceStack source) {
		TransportConfig config = TransportConfig.get();
		Localizer.reply(source, Tr.of("minecart.status", Tr.num(config.maxMinecartSpeed, 1))
				.withStyle(ChatFormatting.GRAY), false);
		return 1;
	}

	private static int minecartSpeed(CommandSourceStack source, double speed) {
		TransportConfig config = TransportConfig.get();
		config.maxMinecartSpeed = speed;
		config.normalize();
		TransportConfig.save();
		double applied = config.maxMinecartSpeed;
		Localizer.reply(source, Tr.of("minecart.set", Tr.num(applied, 1)).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int reload(CommandSourceStack source) {
		TransportConfig.load();
		ChunkPreloader.resetTicketType();
		Localizer.reply(source, Tr.of("reload.done").withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int portDock(CommandSourceStack source, String port, double x, double y, double z) {
		dev.transport.route.DockData.get(source.getServer()).put(
				new dev.transport.route.DockData.Dock(port, x, y, z));
		Localizer.reply(source, Tr.of("port.dock_set", port, Tr.num(x, 1), Tr.num(y, 1)
				+ " " + Tr.num(z, 1)).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int portUndock(CommandSourceStack source, String port) {
		boolean removed = dev.transport.route.DockData.get(source.getServer()).remove(port);
		Localizer.reply(source, Tr.of(removed ? "port.dock_removed" : "port.dock_none", port)
				.withStyle(ChatFormatting.YELLOW), true);
		return removed ? 1 : 0;
	}

	private static int airportDelete(CommandSourceStack source, String id) {
		if (!PortManager.remove(source.getServer(), id)) {
			Localizer.replyFailure(source, Tr.of("port.unknown", id));
			return 0;
		}
		Localizer.reply(source, Tr.of("port.deleted", id).withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}

	private static int signAdd(CommandSourceStack source, String text) {
		var level = source.getLevel();
		var pos = source.getPosition();
		String id = "sign_" + System.currentTimeMillis() % 100000;
		// Whole-block coordinates keep the map marker on the block, not half a block off.
		dev.transport.route.SignData.get(source.getServer()).put(new dev.transport.route.SignData.Sign(
				id, level.dimension().identifier().toString(),
				(int) Math.floor(pos.x), (int) Math.floor(pos.y), (int) Math.floor(pos.z), text, 0xFFD7B27A));
		Localizer.reply(source, Tr.of("sign.added", id, text).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int signAddAt(CommandSourceStack source, int x, int z, String text) {
		var level = source.getLevel();
		String id = "sign_" + System.currentTimeMillis() % 100000;
		dev.transport.route.SignData.get(source.getServer()).put(new dev.transport.route.SignData.Sign(
				id, level.dimension().identifier().toString(), x,
				(int) Math.floor(source.getPosition().y), z, text, 0xFFD7B27A));
		Localizer.reply(source, Tr.of("sign.added", id, text).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int signEdit(CommandSourceStack source, String id, String text) {
		var data = dev.transport.route.SignData.get(source.getServer());
		var sign = data.byId(id).orElse(null);
		if (sign == null) {
			Localizer.replyFailure(source, Tr.of("sign.unknown", id));
			return 0;
		}
		data.put(new dev.transport.route.SignData.Sign(sign.id(), sign.dimension(), sign.x(), sign.y(),
				sign.z(), text, sign.color()));
		Localizer.reply(source, Tr.of("sign.added", id, text).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int signRemove(CommandSourceStack source, String id) {
		if (!dev.transport.route.SignData.get(source.getServer()).remove(id)) {
			Localizer.replyFailure(source, Tr.of("sign.unknown", id));
			return 0;
		}
		Localizer.reply(source, Tr.of("sign.removed", id).withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}

	private static int signList(CommandSourceStack source) {
		var all = dev.transport.route.SignData.get(source.getServer()).signList();
		line(source, Tr.of("sign.list_header", String.valueOf(all.size())), ChatFormatting.GOLD);
		for (var sign : all) {
			line(source, Tr.of("sign.list_entry", sign.id(), sign.text()), ChatFormatting.GRAY);
		}
		return all.size();
	}

	/** /Transport speedcheck [on|off]: toggles the "moved too quickly" check. */
	private static int railFollow(CommandSourceStack source, boolean on) {
		var config = dev.transport.TransportConfig.get();
		config.railFollow = on;
		dev.transport.TransportConfig.save();
		Localizer.reply(source, Tr.of(on ? "railfollow.on" : "railfollow.off")
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int railLineScan(CommandSourceStack source, int radius) {
		var level = source.getLevel();
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var result = dev.transport.route.RailLineScanner.scan(level,
				net.minecraft.core.BlockPos.containing(source.getPosition()), radius, data);
		// 扫描结果要立刻上图：标记脏，下一个 tick 统一广播给所有客户端。
		if (result.added() > 0) {
			dev.transport.route.RailLineMapService.markDirty();
		}
		Localizer.reply(source, Tr.of("railline.scan", String.valueOf(result.added()),
				String.valueOf(radius), String.valueOf(result.chunksScanned()))
				.withStyle(ChatFormatting.GREEN), true);
		return result.added();
	}

	/**
	 * /Transport drawing railline update &lt;id&gt; [radius]：重扫并更新一条已有线路（**包括锁存的**）。
	 *
	 * <p>锁存的本意是"重扫不覆盖"，但线路改道/延长后就再也没法更新。这个入口以线路包围盒中心为原点，
	 * 重扫一次，把折线换成新轨道，同时保留 id / 名称 / 方向 / 锁存状态。
	 */
		/**
	 * /Transport drawing railline create [名称] [半径]：只把**你脚下这一段**轨道建成线路。
	 *
	 * <p>比 {@code scan} 省事：不用先扫一堆无关线路、再去 {@code list} 里找 id——
	 * 直接从最近的铁轨出发取连通块，建完直接告诉你 id 和点数。
	 */
	private static int railLineCreate(CommandSourceStack source, String name, int radius) {
		// 不要求是玩家：控制台/命令方块用 execute positioned 也能建线（方便远程维护）。
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var result = dev.transport.route.RailLineScanner.createHere(source.getLevel(),
				net.minecraft.core.BlockPos.containing(source.getPosition()), radius, data, name);
		if (result.id().isEmpty()) {
			replyNoLine(source, "railline.create_no_rail");
			return 0;
		}
		dev.transport.route.RailLineMapService.markDirty();
		var line = data.byId(result.id());
		String display = line == null ? result.id() : line.displayName();
		Localizer.reply(source, Tr.of(result.created() ? "railline.create_ok" : "railline.create_updated",
				display, String.valueOf(result.points()))
				.withStyle(ChatFormatting.GREEN), true);
		Localizer.reply(source, Tr.of("railline.create_id", result.id())
				.withStyle(ChatFormatting.GRAY), false);
		if (result.capped()) {
			Localizer.replyFailure(source, Tr.of("railline.create_capped"));
		}
		Localizer.reply(source, Tr.of("railline.create_hint", result.id(), result.id(), result.id())
				.withStyle(ChatFormatting.GRAY), false);
		return 1;
	}

	private static int railLineUpdate(CommandSourceStack source, String id, int radius) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		String lineId = line.id();
		int minX = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE;
		int minY = Integer.MAX_VALUE;
		int maxY = Integer.MIN_VALUE;
		int minZ = Integer.MAX_VALUE;
		int maxZ = Integer.MIN_VALUE;
		for (var point : line.points()) {
			minX = Math.min(minX, point.x());
			maxX = Math.max(maxX, point.x());
			minY = Math.min(minY, point.y());
			maxY = Math.max(maxY, point.y());
			minZ = Math.min(minZ, point.z());
			maxZ = Math.max(maxZ, point.z());
		}
		var centre = new net.minecraft.core.BlockPos((minX + maxX) / 2, (minY + maxY) / 2,
				(minZ + maxZ) / 2);
		int scanRadius = radius > 0 ? radius
				: Math.max(32, Math.min(512, Math.max(maxX - minX, maxZ - minZ) / 2 + 48));
		var result = dev.transport.route.RailLineScanner.update(source.getLevel(), centre, scanRadius,
				data, lineId);
		if (!result.updated()) {
			Localizer.replyFailure(source, Tr.of("railline.update_failed", lineId,
					String.valueOf(result.chunksScanned())));
			return 0;
		}
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of("railline.updated", lineId, String.valueOf(result.points()),
				String.valueOf(scanRadius)).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/**
	 * /Transport drawing railline color &lt;id&gt; &lt;RRGGBB | reset&gt;：给单条线路自定义色号。
	 *
	 * <p>地图上默认未锁存钢灰、锁存琥珀；自定义色优先。`reset`（或 `默认`）恢复默认配色。
	 */
	private static int railLineColor(CommandSourceStack source, String id, String hex) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		String lineId = line.id();
		if ("reset".equalsIgnoreCase(hex) || "默认".equals(hex)) {
			data.setColor(lineId, 0);
			dev.transport.route.RailLineMapService.markDirty();
			Localizer.reply(source, Tr.of("railline.color_reset", lineId)
					.withStyle(ChatFormatting.GREEN), true);
			return 1;
		}
		int color;
		try {
			String value = hex.startsWith("#") ? hex.substring(1) : hex;
			if (value.length() != 6) {
				throw new NumberFormatException("length");
			}
			color = (int) Long.parseLong(value, 16) & 0xFFFFFF;
		} catch (RuntimeException error) {
			Localizer.replyFailure(source, Tr.of("railline.color_bad", hex));
			return 0;
		}
		data.setColor(lineId, color | 0xFF000000);
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of("railline.color_set", lineId, String.format("%06X", color))
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/** /Transport drawing railline bind &lt;id&gt; &lt;other&gt;：把两条反向线路绑成一条（缩小只画一条）。 */
	private static int railLineBind(CommandSourceStack source, String id, String other) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var first = resolveRailLine(source, id);
		if (first == null) {
			return 0;
		}
		var second = resolveRailLine(source, other);
		if (second == null) {
			return 0;
		}
		String idA = first.id();
		String idB = second.id();
		String problem = data.bind(idA, idB);
		if (!problem.isEmpty()) {
			String key = switch (problem) {
				case "same" -> "railline.bind_same";
				case "dimension" -> "railline.bind_dimension";
				case "already" -> "railline.bind_already";
				default -> "railline.unknown";
			};
			Localizer.replyFailure(source, Tr.of(key, idA, idB));
			return 0;
		}
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of("railline.bound", idA, idB).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

		/**
	 * /Transport drawing railline bindnear [线路] [半径]：把这条线和**附近最近的另一条线**绑定。
	 *
	 * <p>体验优化：不用再记两个 id。不给线路时以玩家脚下最近的线为准。
	 */
	private static int railLineBindNear(CommandSourceStack source, String id, int radius) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		String dimension = source.getLevel().dimension().identifier().toString();
		var origin = source.getPosition();
		dev.transport.route.RailLineData.RailLine base = id == null ? null : resolveRailLine(source, id);
		if (id != null && base == null) {
			return 0;
		}
		if (base == null) {
			double best = 16.0 * 16.0;
			for (var candidate : data.lines()) {
				if (!candidate.dimension().equals(dimension)) {
					continue;
				}
				for (var point : candidate.points()) {
					double dx = point.x() + 0.5 - origin.x;
					double dz = point.z() + 0.5 - origin.z;
					double distance = dx * dx + dz * dz;
					if (distance < best) {
						best = distance;
						base = candidate;
					}
				}
			}
			if (base == null) {
				Localizer.replyFailure(source, Tr.of("railline.bind_near_none", String.valueOf(radius)));
				return 0;
			}
		}
		if (!base.linkOrEmpty().isEmpty()) {
			Localizer.replyFailure(source, Tr.of("railline.bind_near_bound", base.id()));
			return 0;
		}
		dev.transport.route.RailLineData.RailLine best = null;
		double bestDistance = radius * (double) radius;
		for (var candidate : data.lines()) {
			if (candidate.id().equals(base.id()) || !candidate.dimension().equals(base.dimension())
					|| !candidate.linkOrEmpty().isEmpty()) {
				continue;
			}
			double distance = lineDistanceSqr(base, candidate);
			if (distance < bestDistance) {
				bestDistance = distance;
				best = candidate;
			}
		}
		if (best == null) {
			Localizer.replyFailure(source, Tr.of("railline.bind_near_none", String.valueOf(radius)));
			return 0;
		}
		String problem = data.bind(base.id(), best.id());
		if (!problem.isEmpty()) {
			Localizer.replyFailure(source, Tr.of("railline.bind_failed"));
			return 0;
		}
		Localizer.reply(source, Tr.of("railline.bind_near", base.id(), best.id(),
				String.format("%.0f", Math.sqrt(bestDistance))).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/** 两条折线之间的最近距离平方（每 2 个点采样一次，够用且快）。 */
	private static double lineDistanceSqr(dev.transport.route.RailLineData.RailLine a,
			dev.transport.route.RailLineData.RailLine b) {
		double best = Double.MAX_VALUE;
		var pointsA = a.points();
		var pointsB = b.points();
		int stepA = Math.max(1, pointsA.size() / 96);
		int stepB = Math.max(1, pointsB.size() / 96);
		for (int i = 0; i < pointsA.size(); i += stepA) {
			var pa = pointsA.get(i);
			for (int j = 0; j < pointsB.size(); j += stepB) {
				var pb = pointsB.get(j);
				double dx = pa.x() - pb.x();
				double dz = pa.z() - pb.z();
				double distance = dx * dx + dz * dz;
				if (distance < best) {
					best = distance;
				}
			}
		}
		return best;
	}

	private static int railLineUnbind(CommandSourceStack source, String id) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		if (!data.unbind(line.id())) {
			Localizer.replyFailure(source, Tr.of("railline.unbind_none", line.id()));
			return 0;
		}
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of("railline.unbound", line.id()).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	/**
	 * /Transport drawing railline station add &lt;line&gt; &lt;name&gt;：把"你现在站的地方"设成线路站点。
	 *
	 * <p>位置吸附到线路折线上最近的点（12 格内），这样站点一定落在轨道上而不是旁边的方块。
	 * 站点只是标注 + 地图上的小方块与名字，目前不参与自动驾驶停车（那是后续可做的）。
	 */
	private static int railLineStationAdd(CommandSourceStack source, String id, String name) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		if (!line.dimension().equals(source.getLevel().dimension().identifier().toString())) {
			Localizer.replyFailure(source, Tr.of("railline.station_dimension", line.id()));
			return 0;
		}
		var origin = source.getPosition();
		dev.transport.route.RailLineData.Point nearest = null;
		double best = 12.0 * 12.0;
		for (var point : line.points()) {
			double dx = point.x() + 0.5 - origin.x;
			double dy = point.y() - origin.y;
			double dz = point.z() + 0.5 - origin.z;
			double distance = dx * dx + dy * dy + dz * dz;
			if (distance <= best) {
				best = distance;
				nearest = point;
			}
		}
		if (nearest == null) {
			Localizer.replyFailure(source, Tr.of("railline.station_too_far", line.id()));
			return 0;
		}
		data.addStation(line.id(), name, nearest.x(), nearest.y(), nearest.z());
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of("railline.station_added", line.id(), name,
				String.valueOf(nearest.x()), String.valueOf(nearest.z()))
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int railLineStationRemove(CommandSourceStack source, String id, String name) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		if (!data.removeStation(line.id(), name)) {
			Localizer.replyFailure(source, Tr.of("railline.station_unknown", line.id(), name));
			return 0;
		}
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of("railline.station_removed", line.id(), name)
				.withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}

	/**
	 * /Transport drawing railline here [线路]：**纯文字导航**，给没装客户端模组的玩家用。
	 *
	 * <p>地图叠加需要客户端渲染；原版客户端只能靠聊天框。这条指令把"我在哪、往哪走、
	 * 下一站多远"全部算成文字：最近线路、距离与方位、沿线进度、上一站/下一站、剩余格数。
	 */
	private static int railLineHere(CommandSourceStack source, String id) {
		// 不要求是玩家：控制台/命令方块用 execute positioned 也能查，
		// 只有"是否在车上"那一行需要玩家实体。
		var player = source.getPlayer();
		var server = source.getServer();
		var data = dev.transport.route.RailLineData.get(server);
		String dimension = source.getLevel().dimension().identifier().toString();
		var origin = source.getPosition();
		dev.transport.route.RailLineData.RailLine line = null;
		if (id != null) {
			line = resolveRailLine(source, id);
			if (line == null) {
				return 0;
			}
		} else {
			double best = 64.0 * 64.0;
			for (var candidate : data.lines()) {
				if (!candidate.dimension().equals(dimension) || candidate.points().size() < 2) {
					continue;
				}
				double distance = distanceToLine(candidate, origin);
				if (distance < best) {
					best = distance;
					line = candidate;
				}
			}
			if (line == null) {
				Localizer.replyFailure(source, Tr.of("railline.here_none"));
				return 0;
			}
		}
		if (!line.dimension().equals(dimension)) {
			Localizer.replyFailure(source, Tr.of("railline.here_dimension", line.id()));
			return 0;
		}
		var points = line.points();
		int nearest = nearestSegmentIndex(line, origin);
		var target = nearestPoint(points, nearest, origin);
		double distance = Math.hypot(target.x() + 0.5 - origin.x, target.z() + 0.5 - origin.z);
		// 导航提示要的是"往哪走能回到线上"，所以方向是"玩家 → 线路"，不是反过来。
		String label = line.displayName();
		if (!label.equals(line.id())) {
			label = label + "（" + line.id() + "）";
		}
		line(source, Tr.of("railline.here_line", label), ChatFormatting.GOLD);
		line(source, Tr.of("railline.here_distance", String.format("%.1f", distance),
				compass(target.x() + 0.5 - origin.x, target.z() + 0.5 - origin.z)),
				ChatFormatting.GRAY);
		// 沿线进度：从第一个点算到最近点
		double travelled = 0;
		for (int i = 1; i <= nearest && i < points.size(); i++) {
			travelled += hypot(points.get(i - 1), points.get(i));
		}
		double total = 0;
		for (int i = 1; i < points.size(); i++) {
			total += hypot(points.get(i - 1), points.get(i));
		}
		line(source, Tr.of("railline.here_progress", String.format("%.0f", travelled),
				String.format("%.0f", total), line.reversed() ? "◀" : "▶"), ChatFormatting.GRAY);
		// 上一站 / 下一站：按线路运行方向（reversed）判断前后
		var stations = line.stationsOrEmpty();
		if (stations.isEmpty()) {
			line(source, Tr.of("railline.here_no_station"), ChatFormatting.DARK_GRAY);
		} else {
			int nearestStation = -1;
			int nextStation = -1;
			double nextDistance = Double.MAX_VALUE;
			double prevDistance = Double.MAX_VALUE;
			for (var station : stations) {
				int index = nearestSegmentIndex(line, new Vec3(station.x() + 0.5, station.y(),
						station.z() + 0.5));
				if (line.reversed()) {
					if (index < nearest - 0) {
						double gap = pathLength(points, index, nearest);
						if (gap < prevDistance) {
							prevDistance = gap;
							nearestStation = index;
						}
					} else if (index > nearest) {
						double gap = pathLength(points, nearest, index);
						if (gap < nextDistance) {
							nextDistance = gap;
							nextStation = index;
						}
					}
				} else {
					if (index <= nearest) {
						double gap = pathLength(points, index, nearest);
						if (gap < prevDistance) {
							prevDistance = gap;
							nearestStation = index;
						}
					} else {
						double gap = pathLength(points, nearest, index);
						if (gap < nextDistance) {
							nextDistance = gap;
							nextStation = index;
						}
					}
				}
			}
			if (nearestStation >= 0) {
				line(source, Tr.of("railline.here_prev", stationNameAt(line, points, nearestStation)),
						ChatFormatting.GRAY);
			}
			if (nextStation >= 0) {
				line(source, Tr.of("railline.here_next", stationNameAt(line, points, nextStation),
						String.format("%.0f", nextDistance)), ChatFormatting.GREEN);
			} else {
				line(source, Tr.of("railline.here_no_next"), ChatFormatting.DARK_GRAY);
			}
		}
		if (player != null
				&& player.getVehicle() instanceof net.minecraft.world.entity.vehicle.minecart.AbstractMinecart) {
			line(source, Tr.of("railline.here_riding"), ChatFormatting.AQUA);
		}
		return 1;
	}

	private static String stationNameAt(dev.transport.route.RailLineData.RailLine line,
			List<dev.transport.route.RailLineData.Point> points, int index) {
		var point = points.get(index);
		for (var station : line.stationsOrEmpty()) {
			if (station.x() == point.x() && station.y() == point.y() && station.z() == point.z()) {
				return station.name();
			}
		}
		return "?";
	}

	private static double hypot(dev.transport.route.RailLineData.Point a,
			dev.transport.route.RailLineData.Point b) {
		return Math.hypot(b.x() - a.x(), b.z() - a.z());
	}

	/** 折线上从 from 到 to 的路径长度（格）。 */
	private static double pathLength(List<dev.transport.route.RailLineData.Point> points, int from,
			int to) {
		int low = Math.min(from, to);
		int high = Math.max(from, to);
		double length = 0;
		for (int i = low + 1; i <= high && i < points.size(); i++) {
			length += hypot(points.get(i - 1), points.get(i));
		}
		return length;
	}

	/** 离给定位置最近的折线段，返回起点下标。 */
	private static int nearestSegmentIndex(dev.transport.route.RailLineData.RailLine line, Vec3 pos) {
		var points = line.points();
		int best = 0;
		double bestDistance = Double.MAX_VALUE;
		for (int i = 0; i < points.size(); i++) {
			var point = points.get(i);
			double distance = Math.hypot(point.x() + 0.5 - pos.x, point.z() + 0.5 - pos.z);
			if (distance < bestDistance) {
				bestDistance = distance;
				best = i;
			}
		}
		return best;
	}

	private static dev.transport.route.RailLineData.Point nearestPoint(
			List<dev.transport.route.RailLineData.Point> points, int index, Vec3 pos) {
		var point = points.get(Math.max(0, Math.min(points.size() - 1, index)));
		return point;
	}

	private static double distanceToLine(dev.transport.route.RailLineData.RailLine line, Vec3 pos) {
		return Math.hypot(nearestPoint(line.points(), nearestSegmentIndex(line, pos), pos).x() + 0.5
				- pos.x, nearestPoint(line.points(), nearestSegmentIndex(line, pos), pos).z() + 0.5
				- pos.z);
	}

	/** 八方位 */
	private static String compass(double dx, double dz) {
		if (Math.abs(dx) < 0.01 && Math.abs(dz) < 0.01) {
			return "脚下";
		}
		double angle = Math.toDegrees(Math.atan2(dx, -dz));
		String[] names = {"北", "东北", "东", "东南", "南", "西南", "西", "西北"};
		int index = (int) Math.round(angle / 45.0);
		index = ((index % 8) + 8) % 8;
		return names[index];
	}

	private static int railLineStationList(CommandSourceStack source, String id) {
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		var stations = line.stationsOrEmpty();
		if (stations.isEmpty()) {
			line(source, Tr.of("railline.station_empty", line.id()), ChatFormatting.GRAY);
			return 0;
		}
		line(source, Tr.of("railline.station_header", String.valueOf(stations.size())),
				ChatFormatting.GOLD);
		for (var station : stations) {
			line(source, Tr.of("railline.station_entry", station.name(),
					String.valueOf(station.x()), String.valueOf(station.z())), ChatFormatting.GRAY);
		}
		return stations.size();
	}

	/**
	 * `/Transport method rail map [列x行] [线路]`：把线路示意图绘成可放进物品展示框的原版地图画。
	 *
	 * <p>不给线路参数时画当前维度全部线路；不给尺寸时画一张（1×1）。
	 * 尺寸写成 {@code 列x行}（如 {@code 2x2}、{@code 3x2}，每边最大 10），会生成多张地图按左上→右下切块，
	 * 物品名里带列/行标注。地图是锁定的，地形更新不会覆盖自绘内容。
	 */
	private static int railMapArt(CommandSourceStack source, String token) {
		int columns = 1;
		int rows = 1;
		String lineToken = token == null ? "" : token.trim();
		java.util.regex.Matcher size = java.util.regex.Pattern
				.compile("(?i)(?:^|\\s)(\\d{1,2})\\s*[xX×*]\\s*(\\d{1,2})(?=\\s|$)")
				.matcher(lineToken);
		if (size.find()) {
			try {
				columns = Integer.parseInt(size.group(1));
				rows = Integer.parseInt(size.group(2));
			} catch (NumberFormatException ignored) {
				columns = 0;
				rows = 0;
			}
			int max = dev.transport.route.RailMapArt.MAX_SIDE;
			if (columns < 1 || rows < 1 || columns > max || rows > max) {
				Localizer.replyFailure(source, Tr.of("railline.map_bad_size", String.valueOf(max)));
				return 0;
			}
			lineToken = (lineToken.substring(0, size.start()) + " " + lineToken.substring(size.end()))
					.trim();
		}
		var player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		var data = dev.transport.route.RailLineData.get(source.getServer());
		String dimension = source.getLevel().dimension().identifier().toString();
		java.util.List<dev.transport.route.RailLineData.RailLine> selected = new java.util.ArrayList<>();
		if (!lineToken.isEmpty()) {
			var line = resolveRailLine(source, lineToken);
			if (line == null) {
				return 0;
			}
			selected.add(line);
		} else {
			for (var line : data.lines()) {
				if (line.dimension().equals(dimension)) {
					selected.add(line);
				}
			}
		}
		if (selected.isEmpty()) {
			Localizer.replyFailure(source, Tr.of("railline.map_no_lines"));
			return 0;
		}
		java.util.List<dev.transport.route.RailSchematic.Input> inputs = new java.util.ArrayList<>();
		java.util.Map<String, Integer> colors = new java.util.HashMap<>();
		java.util.Map<String, String> names = new java.util.HashMap<>();
		for (var line : selected) {
			names.put(line.id(), line.displayName());
			var points = new java.util.ArrayList<dev.transport.route.RailSchematic.RawPoint>(line.points().size());
			for (var point : line.points()) {
				points.add(new dev.transport.route.RailSchematic.RawPoint(point.x() + 0.5, point.z() + 0.5));
			}
			var stations = new java.util.ArrayList<dev.transport.route.RailSchematic.InputStation>();
			for (var station : line.stationsOrEmpty()) {
				stations.add(new dev.transport.route.RailSchematic.InputStation(station.x() + 0.5,
						station.z() + 0.5, station.name()));
			}
			inputs.add(new dev.transport.route.RailSchematic.Input(line.id(), line.reversed(), points, stations));
			colors.put(line.id(), line.color() != 0 ? (line.color() | 0xFF000000)
					: (line.locked() ? 0xFFFFC107 : 0xFFC5D3DB));
		}
		var layout = dev.transport.route.RailSchematic.layout(inputs);
		if (layout.isEmpty()) {
			Localizer.replyFailure(source, Tr.of("railline.map_no_lines"));
			return 0;
		}
		var level = source.getLevel();
		var tiles = dev.transport.route.RailMapArt.paintTiles(layout, colors, names, columns, rows);
		int centerX = (int) Math.round((layout.minX() + layout.maxX()) / 2.0);
		int centerZ = (int) Math.round((layout.minY() + layout.maxY()) / 2.0);
		boolean single = !lineToken.isEmpty();
		Component label = single ? Tr.of("railline.map_item_name", selected.get(0).displayName())
				: Tr.of("railline.map_item_name_all");
		for (var tile : tiles) {
			var stack = MapItem.create(level, centerX + tile.column() * dev.transport.route.RailMapArt.SIZE,
					centerZ + tile.row() * dev.transport.route.RailMapArt.SIZE, (byte) 0, false, false);
			MapId mapId = stack.get(DataComponents.MAP_ID);
			var saved = mapId == null ? null : MapItem.getSavedData(mapId, level);
			if (saved == null) {
				Localizer.replyFailure(source, Tr.of("railline.map_failed"));
				return 0;
			}
			var locked = saved.locked();
			System.arraycopy(tile.colors(), 0, locked.colors, 0, tile.colors().length);
			level.setMapData(mapId, locked);
			locked.setDirty();
			if (tiles.size() > 1) {
				stack.set(DataComponents.CUSTOM_NAME, Tr.of("railline.map_item_tile", label,
						String.valueOf(tile.column() + 1), String.valueOf(tile.row() + 1)));
			} else {
				stack.set(DataComponents.CUSTOM_NAME, label);
			}
			if (!player.getInventory().add(stack)) {
				player.drop(stack, false);
			}
		}
		if (tiles.size() > 1) {
			Localizer.reply(source, Tr.of("railline.map_given_tiles",
					String.valueOf(columns), String.valueOf(rows),
					String.valueOf(selected.size()), String.valueOf(tiles.size()))
					.withStyle(ChatFormatting.GREEN), true);
		} else {
			Localizer.reply(source, Tr.of("railline.map_given", label,
					String.valueOf(selected.size())).withStyle(ChatFormatting.GREEN), true);
		}
		return 1;
	}

	/**
	 * /Transport drawing railline station goto &lt;线路&gt; &lt;站点&gt;：把这趟车的**目的站**设成它。
	 *
	 * <p>"跨站不停车"就是这么实现的：自动驾驶只在这个目的站停车，沿途其它站点直接通过。
	 * 目的站在当前行进方向后面时不允许倒着开，也不再用绑定伙伴线改道（V 键/M 键上逆向站已不可点），
	 * 环线可以沿运行方向绕过去（不会反转线路方向）。
	 */
	private static int railLineStationGoto(CommandSourceStack source, String id, String stationName) {
		var player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		dev.transport.route.RailLineData.Station station = null;
		for (var candidate : line.stationsOrEmpty()) {
			if (candidate.name().equalsIgnoreCase(stationName)) {
				station = candidate;
				break;
			}
		}
		if (station == null) {
			Localizer.replyFailure(source, Tr.of("railline.station_unknown", line.id(), stationName));
			return 0;
		}
		boolean behind = destinationBehind(player, line, station);
		boolean backwards = false;
		dev.transport.route.RailLineData.RailLine travelLine = line;
		if (behind) {
			// 自动驾驶只往运行方向开，终点站也不允许折返（否则会倒车、和当前方向冲突）。
			// 环线没有"终点站"的概念：任何站的站都可以去（沿运行方向绕过去）。
			if (!dev.transport.route.RailFollower.isLoop(line)) {
				Localizer.replyFailure(source, Tr.of("railline.station_wrong_direction",
						station.name(), line.id()));
				return 0;
			}
		}
		String problem = dev.transport.route.RailFollower.setDestination(player, travelLine, station,
				backwards);
		if (!problem.isEmpty()) {
			Localizer.replyFailure(source, Tr.of(switch (problem) {
				case "need_cart" -> "railline.station_need_cart";
				case "autopilot_off" -> "railline.station_need_autopilot";
				default -> "railline.station_need_cart";
			}));
			return 0;
		}
		Localizer.reply(source, Tr.of("railline.station_goto", station.name(),
				travelLine.displayName())
				.withStyle(ChatFormatting.GREEN), true);
		// 发车提示音（只给本人）
		player.level().playSound(null, player.blockPosition(),
				net.minecraft.sounds.SoundEvents.NOTE_BLOCK_BELL.value(), net.minecraft.sounds.SoundSource.NEUTRAL,
				1.0f, 1.5f);
		return 1;
	}

	/** 目的站是不是在"当前行进方向"的后面：按折线索引比较，并考虑线路的 reversed 与玩家朝向。 */
	private static boolean destinationBehind(net.minecraft.server.level.ServerPlayer player,
			dev.transport.route.RailLineData.RailLine line,
			dev.transport.route.RailLineData.Station station) {
		var cart = player.getVehicle();
		Vec3 pos = cart != null ? cart.position() : player.position();
		int cartIndex = nearestIndex(line, pos.x, pos.z);
		int stationIndex = nearestIndex(line, station.x() + 0.5, station.z() + 0.5);
		if (cartIndex < 0 || stationIndex < 0) {
			return line.reversed();
		}
		boolean ahead = line.reversed() ? stationIndex < cartIndex : stationIndex > cartIndex;
		double moveX = 0.0;
		double moveZ = 0.0;
		boolean moving = false;
		if (cart != null) {
			Vec3 velocity = cart.getDeltaMovement();
			double speed = Math.hypot(velocity.x, velocity.z);
			if (speed > 0.05) {
				moving = true;
				moveX = velocity.x / speed;
				moveZ = velocity.z / speed;
			}
		}
		if (!moving) {
			Vec3 look = player.getLookAngle();
			double length = Math.hypot(look.x, look.z);
			if (length > 0.05) {
				moving = true;
				moveX = look.x / length;
				moveZ = look.z / length;
			}
		}
		if (moving) {
			BlockPos base = BlockPos.containing(pos.x, pos.y, pos.z);
			SegmentProbe probe = null;
			for (int dy = 0; dy >= -2; dy--) {
				BlockPos candidate = base.offset(0, dy, 0);
				if (player.level().getBlockState(candidate).getBlock() instanceof BaseRailBlock) {
					probe = probeTrack(line, candidate);
					break;
				}
			}
			if (probe == null) {
				probe = probeLine(line, pos.x, pos.z);
			}
			if (probe != null && moveX * probe.dirX() + moveZ * probe.dirZ() < -0.3) {
				ahead = !ahead;
			}
		}
		return !ahead;
	}

	private static int nearestIndex(dev.transport.route.RailLineData.RailLine line, double x,
			double z) {
		var points = line.points();
		int best = -1;
		double bestDistance = Double.MAX_VALUE;
		for (int i = 0; i < points.size(); i++) {
			var point = points.get(i);
			double dx = point.x() + 0.5 - x;
			double dz = point.z() + 0.5 - z;
			double distance = dx * dx + dz * dz;
			if (distance < bestDistance) {
				bestDistance = distance;
				best = i;
			}
		}
		return best;
	}

	private static int railLineStationResume(CommandSourceStack source) {
		var player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		String station = dev.transport.route.RailFollower.heldStation(player);
		if (!dev.transport.route.RailFollower.resume(player)) {
			Localizer.replyFailure(source, Tr.of("railline.station_not_held"));
			return 0;
		}
		Localizer.reply(source, Tr.of("railline.station_resumed", station == null ? "" : station)
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int railLineStationCancel(CommandSourceStack source) {
		var player = source.getPlayer();
		if (player == null) {
			Localizer.replyFailure(source, Tr.of("err.need_player"));
			return 0;
		}
		dev.transport.route.RailFollower.cancelDestination(player);
		Localizer.reply(source, Tr.of("railline.station_cancelled")
				.withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}

	/**
	 * /Transport drawing railline alias &lt;线路&gt; &lt;别名&gt;：给一对绑定线起一个共用名字。
	 *
	 * <p>之后 {@code dir/color/station/here/goto <别名>} 都能用，方向/颜色/站点本来就会联动；
	 * 传 {@code reset}（或空串）清除。
	 */
		/**
	 * /Transport drawing railline merge &lt;主线&gt; &lt;续线&gt;：把两条线拼成一条。
	 *
	 * <p>单次 `scan/update` 半径上限 512，长线路只能分段扫；这里按"端点最近"的方向拼接，
	 * 保留主线的 id/名字/颜色/方向并合并站点，续线被吸收后删除。
	 */
	private static int railLineMerge(CommandSourceStack source, String id, String otherId) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var first = resolveRailLine(source, id);
		if (first == null) {
			return 0;
		}
		var second = resolveRailLine(source, otherId);
		if (second == null) {
			return 0;
		}
		String problem = data.merge(first.id(), second.id());
		if (!problem.isEmpty()) {
			Localizer.replyFailure(source, Tr.of(switch (problem) {
				case "same" -> "railline.merge_same";
				case "dimension" -> "railline.merge_dimension";
				case "bound" -> "railline.merge_bound";
				case "far" -> "railline.merge_far";
				case "too_long" -> "railline.merge_too_long";
				default -> "railline.merge_failed";
			}));
			return 0;
		}
		var merged = data.byId(first.id());
		int points = merged == null ? 0 : merged.points().size();
		Localizer.reply(source, Tr.of("railline.merged", first.id(), second.id(),
				String.valueOf(points)).withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int railLineAlias(CommandSourceStack source, String id, String alias) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		String value = alias == null ? "" : alias.trim();
		data.setAlias(line.id(), value);
		String partner = line.linkOrEmpty();
		if (!partner.isEmpty()) {
			data.setAlias(partner, value);
		}
		if (value.isEmpty()) {
			Localizer.reply(source, Tr.of("railline.alias_cleared", line.id())
					.withStyle(ChatFormatting.YELLOW), true);
		} else {
			Localizer.reply(source, Tr.of("railline.alias_set", value, line.id())
					.withStyle(ChatFormatting.GREEN), true);
		}
		return 1;
	}

	private static int railLineList(CommandSourceStack source) {
		var lines = dev.transport.route.RailLineData.get(source.getServer()).lines();
		if (lines.isEmpty()) {
			Localizer.reply(source, Tr.of("railline.empty").withStyle(ChatFormatting.GRAY), false);
			return 0;
		}
		var data = dev.transport.route.RailLineData.get(source.getServer());
		line(source, Tr.of("railline.header", String.valueOf(lines.size())), ChatFormatting.GOLD);
		java.util.Set<String> shown = new java.util.HashSet<>();
		for (var line : lines) {
			if (!shown.add(line.id())) {
				continue;
			}
			// 复线：把绑定的一对合成一行显示（⇄ 两边 id 都在），命令里用任一侧的 id/名字都行。
			String label = line.displayName();
			String ids = line.id();
			String direction = line.reversed() ? "<" : ">";
			int points = line.points().size();
			String otherId = line.linkOrEmpty();
			if (!otherId.isEmpty()) {
				var other = data.byId(otherId);
				if (other != null) {
					shown.add(otherId);
					ids = line.id() + " ⇄ " + otherId;
					points = Math.max(points, other.points().size());
					direction = (line.reversed() ? "<" : ">") + (other.reversed() ? "<" : ">");
				}
			}
			String alias = data.alias(line.id());
			String extra = "";
			if (line.color() != 0) {
				extra += " #" + String.format("%06X", line.color() & 0xFFFFFF);
			}
			if (!alias.isBlank()) {
				extra += " [" + alias + "]";
			}
			Localizer.reply(source, Tr.of("railline.entry", ids, label,
					String.valueOf(points), direction, line.locked() ? "LOCKED" : "", extra), false);
		}
		return lines.size();
	}

	/**
	 * 把玩家输入的 token 解析成线路：id、名称、唯一前缀都行。
	 *
	 * @return 解析到的线路；找不到或有多条匹配时返回 null（并已在聊天里给出原因）
	 */
	private static dev.transport.route.RailLineData.RailLine resolveRailLine(CommandSourceStack source,
			String token) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var match = data.resolveMatch(token);
		if (match.ambiguous()) {
			Localizer.replyFailure(source, Tr.of("railline.ambiguous", token));
			return null;
		}
		if (match.line() == null) {
			Localizer.replyFailure(source, Tr.of("railline.unknown", token));
			return null;
		}
		return match.line();
	}

	private static int railLineDir(CommandSourceStack source, String id) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		data.setReversed(line.id());
		var updated = data.byId(line.id());
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of("railline.dir", line.id(), updated.reversed() ? "<" : ">")
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int railLineRename(CommandSourceStack source, String id, String name) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		data.rename(line.id(), name);
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of("railline.renamed", line.id(), name)
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int railLineLock(CommandSourceStack source, String id, boolean locked) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		data.lock(line.id(), locked);
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of(locked ? "railline.locked" : "railline.unlocked", line.id())
				.withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int railLineDelete(CommandSourceStack source, String id) {
		var data = dev.transport.route.RailLineData.get(source.getServer());
		var line = resolveRailLine(source, id);
		if (line == null) {
			return 0;
		}
		if (!data.remove(line.id())) {
			Localizer.replyFailure(source, Tr.of("railline.delete_failed", line.id()));
			return 0;
		}
		dev.transport.route.RailLineMapService.markDirty();
		Localizer.reply(source, Tr.of("railline.deleted", line.id()).withStyle(ChatFormatting.YELLOW), true);
		return 1;
	}
	private static int logToggle(CommandSourceStack source, boolean on) {
		dev.transport.TransportConfig config = dev.transport.TransportConfig.get();
		config.logSpeed = on;
		dev.transport.TransportConfig.save();
		Localizer.reply(source, Tr.of("log.set", on ? "on" : "off").withStyle(ChatFormatting.GREEN), true);
		return 1;
	}

	private static int speedCheck(CommandSourceStack source, Boolean value) {
		dev.transport.TransportConfig config = dev.transport.TransportConfig.get();
		if (value != null) {
			config.disableMovedTooQuickly = value;
			dev.transport.TransportConfig.save();
		}
		Localizer.reply(source, Tr.of("speedcheck.status",
				config.disableMovedTooQuickly ? "off" : "on").withStyle(ChatFormatting.AQUA), false);
		return 1;
	}

	/**
	 * /Transport system version：模组/平台版本 + 本服数据量概览。
	 *
	 * <p>这个指令存在的理由：本模组没有协议握手，客户端和服务端版本不一致时会表现为"地图没反应/线路不刷新"，
	 * 所以先给一条**人人可用**的自查命令，把模组版本、协议号、游戏与 Loader 版本一次列清楚。
	 */
	/**
	 * /Transport system guide：聊天框里的快速上手（原版客户端也能看，不需要客户端模组）。
	 *
	 * <p>完整版见 {@code docs/GUIDE.md}；这里只给最短的七步，避免一次刷屏太多。
	 */
	private static int guide(CommandSourceStack source) {
		line(source, Tr.of("guide.title"), ChatFormatting.GOLD);
		line(source, Tr.of("guide.scan"), ChatFormatting.GRAY);
		line(source, Tr.of("guide.station"), ChatFormatting.GRAY);
		line(source, Tr.of("guide.dir"), ChatFormatting.GRAY);
		line(source, Tr.of("guide.board"), ChatFormatting.GRAY);
		line(source, Tr.of("guide.goto"), ChatFormatting.GRAY);
		line(source, Tr.of("guide.here"), ChatFormatting.GRAY);
		line(source, Tr.of("guide.map"), ChatFormatting.GRAY);
		line(source, Tr.of("guide.quote"), ChatFormatting.DARK_GRAY);
		return 1;
	}

	private static int version(CommandSourceStack source) {
		var loader = net.fabricmc.loader.api.FabricLoader.getInstance();
		String modVersion = loader.getModContainer("transport")
				.map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse("?");
		String loaderVersion = loader.getModContainer("fabricloader")
				.map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse("?");
		String apiVersion = loader.getModContainer("fabric-api")
				.map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse("?");
		var server = source.getServer();
		line(source, Tr.of("version.title"), ChatFormatting.GOLD);
		line(source, Tr.of("version.mod", modVersion,
				String.valueOf(dev.transport.TransportMod.PROTOCOL_VERSION)), ChatFormatting.GRAY);
		line(source, Tr.of("version.platform", server.getServerVersion(), loaderVersion, apiVersion),
				ChatFormatting.GRAY);
		int rails = dev.transport.route.RailLineData.get(server).lines().size();
		int sketches = dev.transport.route.SketchData.get(server).sketchList().size();
		int ports = PortManager.all(server).size();
		line(source, Tr.of("version.data", String.valueOf(rails), String.valueOf(sketches),
				String.valueOf(ports)), ChatFormatting.GRAY);
		line(source, Tr.of("version.players", String.valueOf(server.getPlayerCount()),
				String.valueOf(server.getPlayerList().getMaxPlayers())), ChatFormatting.GRAY);
		return 1;
	}

	private static int debug(CommandSourceStack source) {
		ChunkPreloader.Stats stats = ChunkPreloader.stats();
		float mspt = source.getServer().getCurrentSmoothedTickTime();
		line(source, Tr.of("debug.title"), ChatFormatting.GOLD);
		line(source, Tr.of("debug.mspt", Tr.num(mspt, 1)), ChatFormatting.GRAY);
		line(source, Tr.of("debug.preload",
				stats.inFlight(), stats.usedThisWindow(), stats.paused(),
				stats.requestedTotal(), stats.pauseCount()), ChatFormatting.GRAY);
		line(source, Tr.of("debug.boats", ShipTracker.tracked(),
				dev.transport.ship.AutopilotService.activeCount()), ChatFormatting.GRAY);
		line(source, Tr.of("debug.ports", PortManager.all(source.getServer()).size()), ChatFormatting.GRAY);
		var graph = dev.transport.route.NetworkGraph.get(source.getServer());
		line(source, Tr.of("debug.network", String.valueOf(graph.display().size()),
				String.valueOf(graph.travel().size())), ChatFormatting.GRAY);
		line(source, Tr.of("debug.minecart", Tr.num(TransportConfig.get().maxMinecartSpeed, 1)),
				ChatFormatting.GRAY);
		return 1;
	}
}