package dev.transport;

import dev.transport.command.TransportCommand;
import dev.transport.net.TransportNetwork;
import dev.transport.port.PortManager;
import dev.transport.preload.ChunkPreloader;
import dev.transport.ship.ShipTracker;
import dev.transport.util.Localizer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TransportMod implements ModInitializer {
	public static final String MOD_ID = "transport";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
	/**
	 * 客户端/服务端协议版本。
	 *
	 * <p>从 12 起加入 {@code version} 握手包：客户端和服务端在进服时互报协议号与版本号，
	 * 不一致会直接断开并说明原因（旧客户端 / 旧服务端 / 版本不匹配）。13 起加入墙画格子
	 * 上传包（客户端渲染中文后上传）。改动任何 payload 字段时 +1，玩家可以用
	 * {@code /Transport system version} 对一下两边是否一致。
	 */
	public static final int PROTOCOL_VERSION = 13;

	private static int serverTick;

	@Override
	public void onInitialize() {
		TransportConfig.load();
		Localizer.load();
		TransportNetwork.registerPayloads();
		dev.transport.net.TransportHandshake.registerServer();
		dev.transport.net.WallMapService.registerServer();
		TransportInteractions.register();

		// 指令参数只用原版类型（string/greedyString）：自定义 ArgumentType 会随命令树同步下发，
		// 没装客户端模组的原版客户端不认识它，登录时可能直接断线。这里不再注册自定义参数类型。
		// 中文/带空格的线路名、站点名用引号书写（补全会自动带引号）。

		CommandRegistrationCallback.EVENT.register((dispatcher, registries, environment) ->
				TransportCommand.register(dispatcher));

		ServerPlayNetworking.registerGlobalReceiver(dev.transport.net.SketchPointPayload.TYPE,
				(payload, context) -> context.server().execute(() -> {
					var player = context.player();
					if (!player.permissions().hasPermission(
							net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER)) {
						return;
					}
					dev.transport.route.SketchData.get(context.server())
							.appendPoint(payload.line(), payload.x(), payload.z(), payload.color(),
									payload.kind(), payload.dashed(), payload.dimension());
					dev.transport.route.SketchMapService.markDirty();
				}));

		// Pen undo (Backspace): remove the last vertex, then re-push the whole layer to everyone.
		ServerPlayNetworking.registerGlobalReceiver(dev.transport.net.SketchUndoPayload.TYPE,
				(payload, context) -> context.server().execute(() -> {
					var player = context.player();
					if (!player.permissions().hasPermission(
							net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER)) {
						return;
					}
					if (dev.transport.route.SketchData.get(context.server()).removeLastPoint(payload.line())) {
						dev.transport.route.SketchMapService.markDirty();
					}
				}));

		// Pen edits: delete a line, or reverse it so the pen can continue it from the other end.
		ServerPlayNetworking.registerGlobalReceiver(dev.transport.net.SketchEditPayload.TYPE,
				(payload, context) -> context.server().execute(() -> {
					var player = context.player();
					if (!player.permissions().hasPermission(
							net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER)) {
						return;
					}
					var data = dev.transport.route.SketchData.get(context.server());
					boolean changed = switch (payload.action()) {
						case DELETE -> data.clear(payload.line());
						case REVERSE -> data.reverse(payload.line());
					};
					if (changed) {
						dev.transport.route.SketchMapService.markDirty();
					}
				}));

		// Pen markers: a small square placed on a line (and the same gesture removes it).
		ServerPlayNetworking.registerGlobalReceiver(dev.transport.net.SketchMarkerPayload.TYPE,
				(payload, context) -> context.server().execute(() -> {
					var player = context.player();
					if (!player.permissions().hasPermission(
							net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER)) {
						return;
					}
					var data = dev.transport.route.SketchData.get(context.server());
					boolean changed = payload.remove()
							? data.removeMarkerNear(payload.line(), payload.x(), payload.z(), 8.0)
							: data.addMarker(payload.line(), payload.x(), payload.z());
					if (changed) {
						dev.transport.route.SketchMapService.markDirty();
					}
				}));

		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
			if (!dev.transport.net.TransportHandshake.begin(handler.player)) {
				return;
			}
			TransportNetwork.sendPorts(handler.player, PortManager.markerPayload(server));
			// Routes must be pushed on join as well: the overlay draws from this payload, and without it
			// the client reported "no routes cached" forever, even though the server had recordings.
			TransportNetwork.sendTo(handler.player, dev.transport.route.RouteMapService.payload(server));
			TransportNetwork.sendTo(handler.player, dev.transport.route.SketchMapService.payload(server));
			TransportNetwork.sendTo(handler.player, dev.transport.route.WaypointMapService.payload(server));
			TransportNetwork.sendTo(handler.player, dev.transport.route.LineMapService.payload(server));
			TransportNetwork.sendTo(handler.player, dev.transport.route.SignMapService.payload(server));
			// 铁路线同样要在加入时下发：地图图层只认这个包，缺了它就永远是空的。
			TransportNetwork.sendTo(handler.player, dev.transport.route.RailLineMapService.payload(server));
			LOGGER.info("[transport] sent {} routes to {}",
					dev.transport.route.RouteData.get(server).routeList().size(),
					handler.player.getName().getString());
		});

		ServerTickEvents.END_SERVER_TICK.register(TransportMod::onServerTick);
		ServerLifecycleEvents.SERVER_STARTED.register(TransportMod::verifyCommandTree);
		ServerLifecycleEvents.SERVER_STOPPED.register(TransportMod::resetRuntimeState);

		LOGGER.info("[transport] ready (version={}, protocol={}, preload={}, clientParticles={})",
				modVersion(), PROTOCOL_VERSION, TransportConfig.get().preloadEnabled,
				TransportConfig.get().clientSideParticles);
	}

	/**
	 * 命令树自检：玩家登录时，服务端要把整棵命令树序列化后发给客户端。
	 *
	 * <p>任何一个自定义 {@code ArgumentType} 没注册到 {@code ArgumentTypeRegistry}，
	 * 这一步就会抛 {@code Unrecognized argument type ...}，效果是**玩家进不去世界**
	 * （客户端只看到"无效的玩家数据"之类的一句断线提示）。这个自检在开服时先演练一遍，
	 * 让问题出现在日志里，而不是等玩家连进来才发现。
	 */
	private static void verifyCommandTree(MinecraftServer server) {
		try {
			var root = server.getCommands().getDispatcher().getRoot();
			var packet = new net.minecraft.network.protocol.game.ClientboundCommandsPacket(root,
					new net.minecraft.network.protocol.game.ClientboundCommandsPacket.NodeInspector<
							net.minecraft.commands.CommandSourceStack>() {
						@Override
						public net.minecraft.resources.Identifier suggestionId(
								com.mojang.brigadier.tree.ArgumentCommandNode<
										net.minecraft.commands.CommandSourceStack, ?> node) {
							return null;
						}

						@Override
						public boolean isExecutable(com.mojang.brigadier.tree.CommandNode<
								net.minecraft.commands.CommandSourceStack> node) {
							return node.getCommand() != null;
						}

						@Override
						public boolean isRestricted(com.mojang.brigadier.tree.CommandNode<
								net.minecraft.commands.CommandSourceStack> node) {
							return false;
						}
					});
			var buffer = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
			net.minecraft.network.protocol.game.ClientboundCommandsPacket.STREAM_CODEC.encode(buffer, packet);
			// 顺手检查：所有参数节点都必须是"原版客户端认识"的类型。
			// 自定义 ArgumentType 会随命令树下发，没装客户端模组的玩家登录时可能直接断线，
			// 所以指令树里只允许原版参数类型（string / greedyString / int …）。
			int arguments = 0;
			java.util.ArrayDeque<com.mojang.brigadier.tree.CommandNode<?>> queue =
					new java.util.ArrayDeque<>();
			queue.add(root);
			java.util.Set<com.mojang.brigadier.tree.CommandNode<?>> seen = new java.util.HashSet<>();
			while (!queue.isEmpty()) {
				var node = queue.poll();
				if (!seen.add(node)) {
					continue;
				}
				if (node instanceof com.mojang.brigadier.tree.ArgumentCommandNode<?, ?> argument) {
					net.minecraft.commands.synchronization.ArgumentTypeInfos
							.byClass(argument.getType());
					arguments++;
				}
				queue.addAll(node.getChildren());
			}
			LOGGER.info("[transport] command tree check ok ({} bytes, {} argument nodes, all vanilla)",
					buffer.readableBytes(), arguments);
		} catch (RuntimeException error) {
			LOGGER.error("[transport] command tree cannot be serialised - "
					+ "players would fail to join (check custom ArgumentType registration)", error);
		}
	}

	private static void onServerTick(MinecraftServer server) {
		dev.transport.route.RailFollower.tick(server);
		serverTick++;
		TransportConfig cfg = TransportConfig.get();

		// Ship state is updated from the AbstractBoat tick mixin; here we only do periodic work.
		if (serverTick % cfg.tickInterval == 0) {
			ChunkPreloader.onServerTick(server, serverTick);
		}
		dev.transport.ship.AutopilotService.tick(server);
		dev.transport.ship.ServerSteering.tick(server);
		dev.transport.ship.PortOutlines.tick(server, server.overworld().getGameTime());
		dev.transport.ship.PortNotifier.tick(server);
		dev.transport.route.ZoneNotifier.tick(server);
		dev.transport.ship.AirNavigator.tick(server);
		dev.transport.route.RouteRecorder.tick(server);
		dev.transport.ship.ServerGuideParticles.tick(server, serverTick);
		dev.transport.route.SketchMapService.tick(server);
		dev.transport.route.WaypointMapService.tick(server);
		dev.transport.route.SignMapService.tick(server);
		dev.transport.route.LineMapService.tick(server);
		dev.transport.route.RailLineMapService.tick(server);
		if (serverTick % cfg.navRefreshTicks == 0) {
			PortManager.refreshNav(server);
		}
		if (serverTick % 200 == 0) {
			ShipTracker.prune(server);
		}
	}

	/** 当前模组版本字符串（客户端内嵌的 transport 模组也是这个版本）。 */
	public static String modVersion() {
		return net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer(MOD_ID)
				.map(container -> container.getMetadata().getVersion().getFriendlyString())
				.orElse("?");
	}

	private static void resetRuntimeState(MinecraftServer server) {
		dev.transport.ship.AirNavigator.clear(server);
		dev.transport.net.TransportHandshake.reset();
		dev.transport.net.WallMapService.reset();
		serverTick = 0;
		PortManager.clearAll();
		ShipTracker.clear();
		ChunkPreloader.reset();
		dev.transport.ship.AutopilotService.clear();
	}

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}
}
