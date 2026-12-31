package contour.map;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.loading.LoadingModList;

/** The game's own command, chat and gamerule code on a server, a level and players that skip their constructors. */
final class Game {
    final Server server = blank(Server.class);
    final GameRules rules;
    final World level = blank(World.class);
    private final CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();

    Game(Path world, ShareCommands commands) throws ReflectiveOperationException {
        rules = new GameRules();
        level.rules = rules;
        level.server = server;
        server.world = world;
        server.said = new ArrayList<>();
        server.tasks = new LinkedBlockingQueue<>();
        server.online = blank(Online.class);
        server.online.players = new ArrayList<>();
        var levels = MinecraftServer.class.getDeclaredField("levels");
        levels.setAccessible(true);
        levels.set(server, Map.of(Level.OVERWORLD, level));
        commands.register(dispatcher);
        commands.ready(server);
    }

    static void boot() {
        var out = System.out;
        var err = System.err;
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        System.setOut(out);
        System.setErr(err);
    }

    Player join(UUID id) throws ReflectiveOperationException {
        var player = blank(Player.class);
        player.id = id;
        player.level = level;
        player.said = new ArrayList<>();
        player.overlay = new ArrayList<>();
        server.online.players.add(player);
        return player;
    }

    CommandSourceStack stack(CommandSource source) {
        return new CommandSourceStack(source, Vec3.ZERO, Vec2.ZERO, level, 4, "Operator", Component.literal("Operator"),
                server, source instanceof Player player ? player : null);
    }

    /** Runs only the command. Later replies wait in the server's queue, as they do behind a real command. */
    int run(CommandSourceStack source, String command) throws CommandSyntaxException { return dispatcher.execute(command, source); }

    /** Runs the server's queue until every sharing request has ended and said everything. */
    void settle() throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (Thread.getAllStackTraces().keySet().stream().anyMatch(thread -> thread.getName().equals("contour-share"))) {
            if (System.nanoTime() > until) throw new AssertionError("A sharing request did not end.");
            var task = server.tasks.poll(5, TimeUnit.MILLISECONDS);
            if (task != null) task.run();
        }
        while (!server.tasks.isEmpty()) server.tasks.remove().run();
    }

    /** Called off the server's thread. Returns once the server has run everything queued so far. */
    void flush() {
        var ran = new CountDownLatch(1);
        server.execute(ran::countDown);
        try { if (!ran.await(10, TimeUnit.SECONDS)) throw new AssertionError("The server's queue stopped."); }
        catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
    }

    /** Constructing these classes needs a complete installed world. */
    private static <T> T blank(Class<T> kind) throws ReflectiveOperationException {
        var unsafe = Class.forName("sun.misc.Unsafe");
        var instance = unsafe.getDeclaredField("theUnsafe");
        instance.setAccessible(true);
        return kind.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(instance.get(null), kind));
    }

    static final class Server extends DedicatedServer {
        private Path world;
        private Online online;
        private LinkedBlockingQueue<Runnable> tasks;
        List<Component> said;

        private Server() { super(null, null, null, null, null, null, null, null); }

        @Override public boolean isRunning() { return true; }
        @Override public Path getWorldPath(LevelResource resource) { return world.resolve(resource.getId()); }
        @Override public DedicatedPlayerList getPlayerList() { return online; }
        @Override public void execute(Runnable task) { tasks.add(task); }
        @Override public void sendSystemMessage(Component message) { said.add(message); }
    }

    static final class Online extends DedicatedPlayerList {
        private List<Player> players;

        private Online() { super(null, null, null); }

        @Override public ServerPlayer getPlayer(UUID id) {
            return players.stream().filter(player -> player.id.equals(id)).findFirst().orElse(null);
        }
    }

    static final class World extends ServerLevel {
        private GameRules rules;
        private Server server;

        private World() { super(null, null, null, null, null, null, null, false, 0, null, false, null); }

        @Override public MinecraftServer getServer() { return server; }
        @Override public GameRules getGameRules() { return rules; }
        @Override public BlockPos getSharedSpawnPos() { return BlockPos.ZERO; }
    }

    static final class Player extends ServerPlayer {
        private UUID id;
        private World level;
        List<Component> said, overlay;

        private Player() { super(null, null, null, null); }

        @Override public UUID getUUID() { return id; }
        @Override public Component getName() { return Component.literal("Player"); }
        @Override public Component getDisplayName() { return getName(); }
        @Override public Level level() { return level; }
        @Override public boolean hasPermissions(int permission) { return true; }
        @Override public void sendSystemMessage(Component message) { said.add(message); }
        @Override public void displayClientMessage(Component message, boolean actionBar) { (actionBar ? overlay : said).add(message); }
    }
}
