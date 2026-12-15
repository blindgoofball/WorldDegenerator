package com.worlddegenerator;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.LongArgument;
import net.minecraft.commands.arguments.StringArgument;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ColumnPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.util.Util;
import net.minecraft.world.level.border.WorldBorder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * /degenerate <filter> [<filter> ...]
 *
 * Filters can be chained in any order and are ANDed together:
 *   chunks <minChunkX> <minChunkZ> <maxChunkX> <maxChunkZ>
 *   area   <minX> <minZ> <maxX> <maxZ>      (block coordinates, supports ~)
 *   inhabited <maxTicks>                          (InhabitedTime <= maxTicks)
 *   in <dimension>                                (e.g. minecraft:the_nether; default: where the command runs)
 *   older_than <age>                              (last saved at least this long ago, e.g. 30d, 24h, 3d5h)
 *   outside_border <margin>                       (only chunks fully outside the world border plus margin blocks)
 *   exclude chunks|area <...>                     (never select chunks in this rectangle; repeatable)
 *
 * At least one chunks/area filter is required to bound the search.
 * Running a filter chain is a dry run: it reports the matches and the space that would be freed.
 * /degenerate confirm then deletes them (within CONFIRM_WINDOW_MS, same command source).
 */
public final class DegenerateCommand {
	/** Safety cap on how many chunk positions a single command may scan. */
	private static final long MAX_SCANNED_CHUNKS = 67_108_864L;
	private static final long CONFIRM_WINDOW_MS = 60_000L;

	private record Pending(ServerLevel level, Selection selection, long createdMs) {}

	private static final Map<String, Pending> PENDING = new ConcurrentHashMap<>();

	private static CommandDispatcher<CommandSourceStack> dispatcher;

	private DegenerateCommand() {}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		DegenerateCommand.dispatcher = dispatcher;
		LiteralCommandNode<CommandSourceStack> root = dispatcher.register(Commands.literal("degenerate")
			.requires(Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_ADMIN))));

		root.addChild(Commands.literal("confirm").executes(DegenerateCommand::confirm).build());

		// Each filter ends by redirecting back to root, so filters can be chained in any order.
		// A command is runnable after any filter; run() rejects chains without an area.
		root.addChild(chunksNode(root).build());
		root.addChild(areaNode(root).build());

		root.addChild(Commands.literal("exclude")
			.then(chunksNode(root))
			.then(areaNode(root))
			.build());

		root.addChild(Commands.literal("outside_border")
			.then(Commands.argument("margin", IntegerArgument.integer(0))
				.executes(DegenerateCommand::run).redirect(root))
			.build());

		root.addChild(Commands.literal("older_than")
			.then(Commands.argument("age", StringArgument.word())
				.executes(DegenerateCommand::run).redirect(root))
			.build());

		root.addChild(Commands.literal("in")
			.then(Commands.argument("dimension", DimensionArgument.dimension())
				.executes(DegenerateCommand::run).redirect(root))
			.build());

		root.addChild(Commands.literal("inhabited")
			.then(Commands.argument("maxTicks", LongArgument.longArg(0))
				.executes(DegenerateCommand::run).redirect(root))
			.build());
	}

	private static LiteralArgumentBuilder<CommandSourceStack> chunksNode(LiteralCommandNode<CommandSourceStack> root) {
		return Commands.literal("chunks")
			.then(Commands.argument("minX", IntegerArgument.integer())
			.then(Commands.argument("minZ", IntegerArgument.integer())
			.then(Commands.argument("maxX", IntegerArgument.integer())
			.then(Commands.argument("maxZ", IntegerArgument.integer())
				.executes(DegenerateCommand::run).redirect(root)))));
	}

	private static LiteralArgumentBuilder<CommandSourceStack> areaNode(LiteralCommandNode<CommandSourceStack> root) {
		return Commands.literal("area")
			.then(Commands.argument("min", ColumnPosArgument.columnPos())
			.then(Commands.argument("max", ColumnPosArgument.columnPos())
				.executes(DegenerateCommand::run).redirect(root)));
	}

	/**
	 * Chunks that touch the world border, grown by {@code margin} blocks. Uses the larger of the current and
	 * target border size so a border that is currently growing or shrinking never exposes chunks that are about
	 * to be inside it.
	 */
	private static ChunkFilter.Area borderArea(ServerLevel level, int margin) {
		WorldBorder border = level.getWorldBorder();
		double half = Math.max(border.getSize(), border.getLerpTarget()) / 2.0;
		int minX = (int) Math.floor(border.getCenterX() - half) - margin;
		int minZ = (int) Math.floor(border.getCenterZ() - half) - margin;
		// The max edge is exclusive: a border ending at 3000.0 contains blocks up to 2999.
		int maxX = (int) Math.ceil(border.getCenterX() + half) - 1 + margin;
		int maxZ = (int) Math.ceil(border.getCenterZ() + half) - 1 + margin;
		return ChunkFilter.Area.ofBlocks(minX, minZ, maxX, maxZ);
	}

	/** Walks the redirect chain, collecting one filter per chained literal. */
	private static List<ChunkFilter> parseFilters(CommandContext<CommandSourceStack> ctx) {
		List<ChunkFilter> filters = new ArrayList<>();
		// A redirect chain executes with only its last link; re-parse the whole input to see every filter.
		var parsed0 = dispatcher.parse(ctx.getInput(), ctx.getSource());
		CommandContext<CommandSourceStack> full = parsed0.getContext().build(ctx.getInput());
		for (CommandContext<CommandSourceStack> c = full; c != null; c = c.getChild()) {
			boolean excluding = false; // "exclude" is followed by a chunks/area node in the same context
			for (var parsed : c.getNodes()) {
				CommandNode<CommandSourceStack> node = parsed.getNode();
				switch (node.getName()) {
					case "exclude" -> excluding = true;
					case "outside_border" -> filters.add(new ChunkFilter.OutsideBorder(c.getArgument("margin", Integer.class)));
					case "older_than" -> filters.add(new ChunkFilter.OlderThan(Durations.parseSeconds(StringArgument.getString(c, "age"))));
					case "chunks" -> {
						var area = new ChunkFilter.Area(
							c.getArgument("minX", Integer.class), c.getArgument("minZ", Integer.class),
							c.getArgument("maxX", Integer.class), c.getArgument("maxZ", Integer.class));
						filters.add(excluding ? new ChunkFilter.Exclude(area) : area);
						excluding = false;
					}
					case "area" -> {
						ColumnPos a = ColumnPosArgument.getColumnPos(c, "min");
						ColumnPos b = ColumnPosArgument.getColumnPos(c, "max");
						var area = ChunkFilter.Area.ofBlocks(a.x(), a.z(), b.x(), b.z());
						filters.add(excluding ? new ChunkFilter.Exclude(area) : area);
						excluding = false;
					}
					case "in" -> {
						try {
							filters.add(new ChunkFilter.In(DimensionArgument.getDimension(c, "dimension")));
						} catch (CommandSyntaxException e) {
							throw new IllegalArgumentException(e.getMessage(), e);
						}
					}
					case "inhabited" -> filters.add(new ChunkFilter.Inhabited(c.getArgument("maxTicks", Long.class)));
					default -> { }
				}
			}
		}
		return filters;
	}

	private static String size(long bytes) {
		if (bytes < 1024) return bytes + " B";
		String[] units = {"KiB", "MiB", "GiB", "TiB"};
		double v = bytes;
		int u = -1;
		while (v >= 1024 && u < units.length - 1) {
			v /= 1024;
			u++;
		}
		return String.format("%.1f %s", v, units[u]);
	}

	private static int run(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		List<ChunkFilter> filters;
		try {
			filters = parseFilters(ctx);
		} catch (IllegalArgumentException e) {
			source.sendFailure(Component.literal(e.getMessage()));
			return 0;
		}

		if (filters.stream().noneMatch(f -> f instanceof ChunkFilter.Area)) {
			source.sendFailure(Component.literal("Add a chunks or area filter to bound the search."));
			return 0;
		}
		List<ServerLevel> levels = filters.stream().filter(f -> f instanceof ChunkFilter.In).map(f -> ((ChunkFilter.In) f).level()).distinct().toList();
		if (levels.size() > 1) {
			source.sendFailure(Component.literal("Only one dimension can be given with \"in\"."));
			return 0;
		}
		ServerLevel level = levels.isEmpty() ? source.getLevel() : levels.get(0);

		// outside_border keeps everything the border (plus margin) touches, i.e. it is an exclusion of that rectangle.
		List<ChunkFilter> resolved = new ArrayList<>();
		for (ChunkFilter f : filters) {
			resolved.add(f instanceof ChunkFilter.OutsideBorder b ? new ChunkFilter.Exclude(borderArea(level, b.margin())) : f);
		}
		Selection sel = Selection.of(resolved).orElse(null);
		if (sel == null) {
			source.sendFailure(Component.literal("The chained areas do not overlap; nothing to do."));
			return 0;
		}
		if (sel.chunkCount() > MAX_SCANNED_CHUNKS) {
			source.sendFailure(Component.literal("Area covers " + sel.chunkCount() + " chunks; the limit is " + MAX_SCANNED_CHUNKS + "."));
			return 0;
		}

		source.sendSuccess(() -> Component.literal("Scanning " + sel.chunkCount() + " chunks in " + level.dimension().identifier() + "..."), false);

		// Read chunk data off the server thread; report back on it when finished.
		CompletableFuture.supplyAsync(() -> ChunkOps.scan(level, sel), Util.backgroundExecutor())
			.whenComplete((result, error) -> source.getServer().execute(() -> {
				if (error != null) {
					WorldDegenerator.LOGGER.error("degenerate scan failed", error);
					source.sendFailure(Component.literal("Scan failed: " + error.getMessage()));
					return;
				}
				int loaded = ChunkOps.countLoaded(level, result);
				int deletable = result.count() - loaded;
				long freed = ChunkOps.bytesOfUnloaded(level, result);
				if (deletable == 0) {
					source.sendSuccess(() -> Component.literal("Nothing to delete. " + result.count() + " matched ("
						+ loaded + " currently loaded), " + result.kept() + " kept, " + result.notGenerated() + " never generated."), false);
					return;
				}
				PENDING.put(source.getTextName(), new Pending(level, sel, System.currentTimeMillis()));
				source.sendSuccess(() -> Component.literal(deletable + " chunks would be deleted, freeing at least " + size(freed)
					+ " on disk (chunks + entities + POI). " + loaded + " matching chunks are currently loaded and would be skipped; "
					+ result.kept() + " kept, " + result.notGenerated() + " never generated"
					+ (result.unreadable() > 0 ? ", " + result.unreadable() + " unreadable (kept)" : "") + ". Scan took " + result.elapsedMs() + " ms.\n"
					+ "Back up the world first. Run /degenerate confirm within " + CONFIRM_WINDOW_MS / 1000 + "s to delete."), false);
			}));
		return 1;
	}

	private static int confirm(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		Pending pending = PENDING.remove(source.getTextName());
		if (pending == null || System.currentTimeMillis() - pending.createdMs() > CONFIRM_WINDOW_MS) {
			source.sendFailure(Component.literal("Nothing to confirm. Run a /degenerate filter chain first (confirmation expires after "
				+ CONFIRM_WINDOW_MS / 1000 + "s)."));
			return 0;
		}
		ServerLevel level = pending.level();
		source.sendSuccess(() -> Component.literal("Re-scanning and deleting..."), true);

		// Re-scan so the deletion reflects the world as it is now, not as it was at the dry run.
		CompletableFuture.supplyAsync(() -> ChunkOps.scan(level, pending.selection()), Util.backgroundExecutor())
			.whenComplete((result, error) -> source.getServer().execute(() -> {
				if (error != null) {
					WorldDegenerator.LOGGER.error("degenerate scan failed", error);
					source.sendFailure(Component.literal("Scan failed: " + error.getMessage()));
					return;
				}
				CompletableFuture<Void> done = new CompletableFuture<>();
				ChunkOps.DeleteResult r = ChunkOps.delete(level, result, done);
				done.whenComplete((v, t) -> source.getServer().execute(() -> {
					if (t != null) {
						WorldDegenerator.LOGGER.error("degenerate delete failed", t);
						source.sendFailure(Component.literal("Some deletions failed; see the server log."));
						return;
					}
					source.sendSuccess(() -> Component.literal("Deleted " + r.deleted() + " chunks; compacting " + r.regions().size() + " region(s) to free disk space..."), false);
					ChunkOps.compact(level, r.regions()).whenComplete((reclaimed, ct) -> source.getServer().execute(() -> {
						if (ct != null) {
							WorldDegenerator.LOGGER.error("degenerate compaction failed", ct);
							source.sendFailure(Component.literal("Chunks were deleted but compaction failed; see the server log."));
							return;
						}
						WorldDegenerator.LOGGER.info("{} deleted {} chunks in {}, reclaimed {} on disk", source.getTextName(), r.deleted(), level.dimension().identifier(), size(reclaimed));
						source.sendSuccess(() -> Component.literal("Freed " + size(reclaimed) + " of disk space. " + r.skippedLoaded() + " chunks skipped because they are loaded. Deleted chunks regenerate when next loaded."), true);
					}));
				}));
			}));
		return 1;
	}
}
