package contour.map;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import java.io.IOException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.ResourceLocationArgument;
import net.minecraft.resources.ResourceLocation;

/**
 * The dashboard sends {@code contour generate}, {@code contour find} and {@code contour stop} through the server's
 * console; an operator may also type them.
 */
public final class MapCommand {
    /** Where the world ends. */
    static final int FARTHEST = 30_000_000;
    private static final String REQUEST_ID = "requestID";
    private static final SimpleCommandExceptionType INVALID_REQUEST_ID =
            new SimpleCommandExceptionType(Chat.line("A request ID must contain exactly 16 lowercase hexadecimal characters."));

    private MapCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, MapJobs jobs) {
        dispatcher.register(Commands.literal("contour")
                // The console, and operators of the highest level.
                .requires(source -> source.hasPermission(4))
                .then(Commands.literal("generate").then(corner("x1").then(corner("z1").then(corner("x2").then(corner("z2")
                        .executes(context -> generate(context, jobs, null))
                        .then(request((context, id) -> generate(context, jobs, id))))))))
                .then(Commands.literal("find")
                        .then(Commands.literal("structure").then(name()
                                .executes(context -> find(context, jobs, MapFind.Kind.STRUCTURE, false, null))
                                .then(request((context, id) -> find(context, jobs, MapFind.Kind.STRUCTURE, false, id)))
                                .then(Commands.literal("sure")
                                        .executes(context -> find(context, jobs, MapFind.Kind.STRUCTURE, true, null))
                                        .then(request((context, id) -> find(context, jobs, MapFind.Kind.STRUCTURE, true, id))))))
                        .then(Commands.literal("biome").then(name()
                                .executes(context -> find(context, jobs, MapFind.Kind.BIOME, false, null))
                                .then(request((context, id) -> find(context, jobs, MapFind.Kind.BIOME, false, id))))))
                .then(Commands.literal("stop").executes(context -> stop(context.getSource(), jobs))));
    }

    private static RequiredArgumentBuilder<CommandSourceStack, Integer> corner(String name) {
        return Commands.argument(name, IntegerArgumentType.integer(-FARTHEST, FARTHEST));
    }

    @FunctionalInterface
    private interface RequestedCommand {
        int run(CommandContext<CommandSourceStack> context, String requestID);
    }

    private static RequiredArgumentBuilder<CommandSourceStack, String> request(RequestedCommand command) {
        return Commands.argument(REQUEST_ID, StringArgumentType.word()).executes(context -> {
            String id = StringArgumentType.getString(context, REQUEST_ID);
            if (!Status.validRequestID(id)) throw INVALID_REQUEST_ID.create();
            return command.run(context, id);
        });
    }

    private static int generate(CommandContext<CommandSourceStack> context, MapJobs jobs, String requestID) {
        CommandSourceStack source = context.getSource();
        int x1 = IntegerArgumentType.getInteger(context, "x1"), z1 = IntegerArgumentType.getInteger(context, "z1");
        int x2 = IntegerArgumentType.getInteger(context, "x2"), z2 = IntegerArgumentType.getInteger(context, "z2");
        // Whole tiles: every tile the rectangle touches.
        TilePos low = TilePos.ofChunk(Math.min(x1, x2) >> 4, Math.min(z1, z2) >> 4);
        TilePos high = TilePos.ofChunk(Math.max(x1, x2) >> 4, Math.max(z1, z2) >> 4);
        long tiles = (long)(high.x() - low.x() + 1) * (high.z() - low.z() + 1);
        if (tiles > MapJobs.MOST_TILES) {
            int side = (int)Math.sqrt(MapJobs.MOST_TILES) * TilePos.BLOCKS;
            return fail(source, "That area is " + tiles + " map tiles. One job maps at most "
                    + MapJobs.MOST_TILES + ", an area of " + side + " by " + side + " blocks.");
        }
        MapJobs.Generation generation;
        try {
            generation = jobs.generate(source.getServer(), low.x(), low.z(), high.x(), high.z(), requestID);
        } catch (IOException failure) {
            return fail(source, "The map's tiles could not be listed: " + failure.getMessage());
        }
        if (generation.outcome() != MapJobs.Outcome.STARTED) return fail(source, generation.failure());
        source.sendSuccess(() -> Chat.line("Mapping " + tiles + " tiles: blocks "
                + low.x() * TilePos.BLOCKS + "," + low.z() * TilePos.BLOCKS + " to "
                + (high.x() * TilePos.BLOCKS + TilePos.BLOCKS - 1) + ","
                + (high.z() * TilePos.BLOCKS + TilePos.BLOCKS - 1) + "."), false);
        return 1;
    }

    private static RequiredArgumentBuilder<CommandSourceStack, ResourceLocation> name() {
        return Commands.argument("name", ResourceLocationArgument.id());
    }

    private static int find(CommandContext<CommandSourceStack> context, MapJobs jobs, MapFind.Kind kind, boolean sure,
                            String requestID) {
        CommandSourceStack source = context.getSource();
        // The vanilla argument is transmitted to clients, but its implicit minecraft namespace is not a wire name.
        String name = context.getNodes().stream().filter(node -> node.getNode().getName().equals("name"))
                .findFirst().orElseThrow().getRange().get(context.getInput());
        MapFind.Query query = new MapFind.Query(kind, name, sure);
        MapJobs.FindOutcome outcome = jobs.find(source.getServer(), query, requestID);
        if (outcome != MapJobs.FindOutcome.STARTED) return fail(source, outcome.failure(query));
        source.sendSuccess(() -> Chat.line("Searching the map for " + name + (sure ? " (sure only)." : ".")), false);
        return 1;
    }

    private static int stop(CommandSourceStack source, MapJobs jobs) {
        if (!jobs.stop()) return fail(source, "No map job is running.");
        source.sendSuccess(() -> Chat.line("Stopping the map job."), false);
        return 1;
    }

    private static int fail(CommandSourceStack source, String message) {
        source.sendFailure(Chat.line(message));
        return 0;
    }
}
