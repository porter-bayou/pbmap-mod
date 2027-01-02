package contour.map;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

public final class ShareCommands {
    private static final int DEFAULT_SIDE = 8;
    /** The receiver allows 90 seconds for the challenge, 30 for the body and 12 for validation. */
    private static final int UPLOAD_LIFETIME_SECONDS = 150;
    /** The receiver deletes an unchecked map 30 minutes after its upload, which is 30 minutes before its refreshAt. */
    private static final int HELD_LAPSE_SECONDS = 1800;
    private static final String INCOMPLETE = "Contour could not complete the request. Run the same command again to retry.";
    private static final String CHANGED = "The shared map changed during the check. Run the same command again.";
    private static final String NO_MAP = "No shared map exists. Run /contour share to create one.";
    enum Action { SHARE, GENERATE, REVOKE, STOP, PROGRESS }
    /** Side 0 keeps the current coverage. */
    record Request(Action action, int side, Snapshot.Selection area) {
        Request(Action action, int side) { this(action, side, null); }
    }
    @FunctionalInterface interface Start { int run(CommandSourceStack source, Request request); }
    @FunctionalInterface interface Pause { void run() throws InterruptedException; }
    @FunctionalInterface interface Capture { byte[] run(Snapshot.Coverage coverage, Consumer<ShareStage> progress) throws IOException; }
    @FunctionalInterface interface Draw {
        byte[] run(ServerLevel level, Snapshot.Coverage coverage, int spawnX, int spawnZ, BooleanSupplier stopping, IntConsumer progress)
                throws IOException;
    }
    @FunctionalInterface private interface Work { Component run() throws IOException, GeneralSecurityException, InterruptedException; }
    private final Function<KeyPair, ShareClient> clients;
    private final Draw draw;
    private volatile Job running;
    private Job pendingRevoke;
    private boolean committing;
    private volatile MinecraftServer active;

    public ShareCommands() { this(ShareClient::new, Snapshot::capture); }

    ShareCommands(Function<KeyPair, ShareClient> clients, Draw draw) {
        this.clients = clients;
        this.draw = draw;
    }

    final class Job extends Thread {
        private final Action action;
        /** Null for the server console. */
        private final UUID requester;
        private final Consumer<Job> work;
        private volatile ShareStage stage = ShareStage.QUEUED;
        private volatile boolean ended;

        private Job(Action action, UUID requester, Consumer<Job> work) {
            super("contour-share");
            setDaemon(true);
            this.action = action;
            this.requester = requester;
            this.work = work;
        }

        @Override public void run() {
            try {
                enter(ShareStage.CHECKING);
                work.accept(this);
            } finally { finished(); }
        }

        void enter(ShareStage next) { stage = next; }

        private void cancel() {
            ended = true;
            interrupt();
        }

        private boolean reportsTo(UUID asker) { return !ended && Objects.equals(requester, asker); }
    }

    public void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(commands(this::start));
    }

    static LiteralArgumentBuilder<CommandSourceStack> commands(Start start) {
        return Commands.literal("contour").requires(source -> source.hasPermission(4))
                .then(Commands.literal("share").executes(c -> start.run(c.getSource(), new Request(Action.SHARE, 0)))
                        .then(Commands.argument("tiles", IntegerArgumentType.integer(1, Snapshot.MAX_SIDE))
                                .executes(c -> start.run(c.getSource(),
                                        new Request(Action.SHARE, IntegerArgumentType.getInteger(c, "tiles"))))))
                .then(Commands.literal("generate").then(corner("x1").then(corner("z1").then(corner("x2").then(corner("z2")
                        .executes(c -> generate(c, start)))))))
                .then(Commands.literal("progress").executes(c -> start.run(c.getSource(), new Request(Action.PROGRESS, 0))))
                .then(Commands.literal("revoke").executes(c -> start.run(c.getSource(), new Request(Action.REVOKE, 0))))
                .then(Commands.literal("stop").executes(c -> start.run(c.getSource(), new Request(Action.STOP, 0))));
    }

    private static RequiredArgumentBuilder<CommandSourceStack, Integer> corner(String name) {
        return Commands.argument(name, IntegerArgumentType.integer(Snapshot.MIN_BLOCK, Snapshot.MAX_BLOCK));
    }

    private static int generate(CommandContext<CommandSourceStack> context, Start start) {
        var source = context.getSource();
        int x1 = IntegerArgumentType.getInteger(context, "x1"), z1 = IntegerArgumentType.getInteger(context, "z1");
        int x2 = IntegerArgumentType.getInteger(context, "x2"), z2 = IntegerArgumentType.getInteger(context, "z2");
        var area = Snapshot.Selection.ofBlocks(x1, z1, x2, z2);
        if (area.count() > Snapshot.MAX_SELECTION) return fail(source, "That area is " + area.count()
                + " map tiles. You can add at most " + Snapshot.MAX_SELECTION + " at a time.");
        return start.run(source, new Request(Action.GENERATE, 0, area));
    }

    /** The sender receives every reply, even when the command runs as another player. */
    private static UUID requester(CommandSourceStack source) {
        return source.source instanceof ServerPlayer player ? player.getUUID() : null;
    }

    private synchronized int start(CommandSourceStack source, Request request) {
        var requester = requester(source);
        if (request.action() == Action.PROGRESS) {
            var report = report(requester);
            if (!(source.source instanceof ServerPlayer player)) reply(source, report);
            else if (!source.isSilent()) player.displayClientMessage(report, true);
            return 1;
        }
        boolean stop = request.action() == Action.STOP;
        if (stop && running != null && running.action != Action.STOP) {
            if (committing || pendingRevoke != null)
                return fail(source, "This request can no longer be stopped. Wait for it to finish.");
            running.cancel();
            return 1;
        }
        var server = source.getServer();
        ServerLevel level = server.overworld();
        if (active != server || !server.isRunning() || level == null) return fail(source, "The overworld is not ready.");
        Path folder = server.getWorldPath(LevelResource.ROOT).resolve("contour-share");
        if (stop || request.action() == Action.REVOKE) {
            if (!submit(request.action(), requester, job -> finish(source, request, job, () -> stop ? sharing(folder, clients)
                    : revoke(folder, clients, () -> pause(source, job, "An earlier upload may still finish. Contour will check again in "
                            + UPLOAD_LIFETIME_SECONDS + " seconds."), () -> beginCommit(level), job::enter)))) return busy(source);
            if (!stop) reply(source, Chat.line(ShareStage.CHECKING.text()));
            return 1;
        }
        if (running != null) return busy(source);
        ShareIdentity identity;
        ShareIdentity.State state;
        try {
            if (request.action() == Action.GENERATE && ShareIdentity.absent(folder)) return fail(source, NO_MAP);
            identity = ShareIdentity.create(folder);
            state = identity.state();
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            return fail(source, INCOMPLETE);
        }
        boolean plain = requester == null;
        long now = Instant.now().getEpochSecond();
        if (state.tooSoon(now)) {
            reply(source, tooSoon(state.upload(), now, identity.map(), plain));
            return 0;
        }
        var spawn = level.getSharedSpawnPos();
        submit(request.action(), requester, job -> finish(source, request, job,
                () -> update(source, level, spawn.getX(), spawn.getZ(), request, identity, job)));
        boolean first = request.action() == Action.SHARE && state.published() == null;
        reply(source, state.unchecked() ? started(ShareStage.CHECKING.text() + " ", identity.map(), plain)
                : started(first, identity.map(), plain));
        return 1;
    }

    private int busy(CommandSourceStack source) {
        return fail(source, running.action == Action.STOP ? "Already checking whether a map is shared. Try again in a moment."
                : "A sharing request is already running.");
    }

    /** Another operator's request looks the same as no request. */
    synchronized Component report(UUID asker) {
        if (running != null && running.reportsTo(asker)) return running.stage.line();
        if (pendingRevoke != null && pendingRevoke.reportsTo(asker)) return pendingRevoke.stage.line();
        return Chat.line("You do not have a sharing request in progress.");
    }

    synchronized boolean submit(Action action, UUID requester, Consumer<Job> work) {
        if (running != null && (action != Action.REVOKE || running.action == Action.REVOKE || pendingRevoke != null))
            return false;
        var next = new Job(action, requester, work);
        if (running == null) {
            running = next;
            next.start();
        } else {
            // An upload that was already sent must settle first, because it would create the map again after the revoke.
            pendingRevoke = next;
            if (running.action != Action.STOP && !committing) running.cancel();
        }
        return true;
    }

    private synchronized void finished() {
        committing = false;
        running = pendingRevoke;
        pendingRevoke = null;
        if (running != null) running.start();
    }

    private void finish(CommandSourceStack source, Request request, Job job, Work work) {
        var reply = outcome(request, work);
        job.ended = true;
        say(source, job.requester, reply);
    }

    private static Component outcome(Request request, Work work) {
        try {
            return work.run();
        } catch (CancellationException | InterruptedException | StorageWait.Stopped stopped) {
            return Chat.line("Sharing request stopped.");
        } catch (Snapshot.TooLarge tooLarge) {
            return Chat.line(tooLarge(request));
        } catch (ShareClient.Failure failure) {
            return Chat.line(switch (failure.status) {
                case 409, 429 -> "Contour cannot make that change yet. Try again later.";
                case 413 -> tooLarge(request);
                default -> INCOMPLETE;
            });
        } catch (IOException | GeneralSecurityException | RuntimeException | LinkageError failure) {
            return Chat.line(INCOMPLETE);
        }
    }

    private static String tooLarge(Request request) {
        return request.action() == Action.SHARE && request.side() == 0 ? "This map is too large to share."
                : "This snapshot is too large. Try again with fewer tiles.";
    }

    /** Whether this world shares a map, without creating a key. */
    static Component sharing(Path folder, Function<KeyPair, ShareClient> clients) throws InterruptedException {
        if (!ShareIdentity.absent(folder)) try {
            var identity = ShareIdentity.open(folder);
            var settled = settled();
            if (clients.apply(identity.key).status() != null)
                return Chat.line("This world is still sharing a map. Run /contour revoke to stop sharing it.");
            if (identity.unanswered(settled)) return Chat.line("An earlier upload may still finish. Run /contour stop again in "
                    + UPLOAD_LIFETIME_SECONDS + " seconds to check.");
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            return Chat.line("Could not check whether a map is still shared. Run /contour stop again to retry.");
        }
        return Chat.line("Not sharing anything currently 👍");
    }

    /** An upload sent before this time can no longer land. */
    static Instant settled() { return Instant.now().minusSeconds(UPLOAD_LIFETIME_SECONDS); }

    /** Delete the key last: a late upload could create the map again, and only this key can delete it. */
    static Component revoke(Path folder, Function<KeyPair, ShareClient> clients, Pause pause, Runnable commit,
                            Consumer<ShareStage> progress) throws IOException, GeneralSecurityException, InterruptedException {
        if (ShareIdentity.absent(folder)) return Chat.line(NO_MAP);
        var identity = ShareIdentity.open(folder);
        var client = clients.apply(identity.key);
        progress.accept(ShareStage.REVOKING);
        var settled = settled();
        boolean removed = remove(client, commit);
        if (identity.unanswered(settled)) {
            pause.run();
            progress.accept(ShareStage.REVOKING);
            removed |= remove(client, commit);
        }
        identity.delete();
        return Chat.line(removed ? "Shared map revoked." : NO_MAP);
    }

    private static boolean remove(ShareClient client, Runnable commit) throws IOException, GeneralSecurityException, InterruptedException {
        try {
            client.revoke(commit);
            return true;
        } catch (ShareClient.Failure failure) {
            if (failure.status != 404 || client.status() != null) throw failure;
            return false;
        }
    }

    /** Null when there is no record of the tiles that a selection would be added to. */
    static Snapshot.Coverage coverage(Request request, ShareIdentity.State state, ShareClient.Upload current, int spawnX, int spawnZ)
            throws Snapshot.TooLarge {
        var shared = state.covered(current);
        if (request.action() == Action.GENERATE) return shared == null ? null : shared.with(request.area());
        if (request.side() == 0 && shared != null) return shared;
        if (request.side() == 0 && state.pending() != null) return state.pending();
        int side = request.side() == 0 ? DEFAULT_SIDE : request.side();
        return new Snapshot.Coverage(Snapshot.Scope.around(spawnX, spawnZ, side));
    }

    /**
     * Outlast an unanswered upload of different coverage. False when the map changed in the meantime.
     * An upload sent before settled, which must predate current, can no longer land.
     */
    static boolean settle(ShareIdentity identity, ShareClient client, ShareClient.Upload current, Instant settled,
                          Snapshot.Coverage coverage, Pause pause)
            throws IOException, GeneralSecurityException, InterruptedException {
        var state = identity.state();
        if (!state.mayLand(current) || coverage.equals(state.pending())) return true;
        if (identity.unanswered(settled)) {
            pause.run();
            var latest = client.status();
            if (latest == null ? current != null : !latest.same(current)) return false;
        }
        identity.discard();
        return true;
    }

    /** Create or refresh the map. Returns the reply that ends the request. */
    static Component update(ShareIdentity identity, ShareClient client, Request request, int spawnX, int spawnZ, boolean plain,
                            Consumer<Component> announce, Capture capture, Pause pause, Runnable commit, Consumer<ShareStage> progress)
            throws IOException, GeneralSecurityException, InterruptedException {
        var settled = settled();
        var current = client.status();
        if (current == null && request.action() == Action.GENERATE) return Chat.line(NO_MAP);
        var state = identity.state();
        var covered = state.covered(current);
        long now = Instant.now().getEpochSecond();
        if (current != null) {
            if (!current.equals(state.upload())) identity.record(new ShareIdentity.State(current, covered, null));
            if (current.held()) return mapLink("Open the link within " + minutes(current.refreshAt() - HELD_LAPSE_SECONDS - now)
                    + " to finish sharing your map. ", identity.map(), plain);
            if (current.refreshAt() > now) return tooSoon(current, now, identity.map(), plain);
        }
        var coverage = coverage(request, state, current, spawnX, spawnZ);
        if (coverage == null) return Chat.line("Contour has no record of the area that this map covers. "
                + "Run /contour share first. You can add this area an hour after that.");
        if (state.unchecked()) announce.accept(started(current == null, identity.map(), plain));
        if (!settle(identity, client, current, settled, coverage, pause)) return Chat.line(CHANGED);
        byte[] body = capture.run(coverage, progress);
        progress.accept(ShareStage.UPLOADING);
        upload(identity, client, current, covered, coverage, body, commit);
        return mapLink(current == null ? "Your map is ready: " : "Your map is updated: ", identity.map(), plain);
    }

    static IntConsumer steps(int total, Consumer<ShareStage> progress) {
        progress.accept(ShareStage.predicting(0, total));
        return done -> progress.accept(ShareStage.predicting(done, total));
    }

    static void upload(ShareIdentity identity, ShareClient client, ShareClient.Upload current, Snapshot.Coverage covered,
                       Snapshot.Coverage coverage, byte[] body, Runnable commit)
            throws IOException, GeneralSecurityException, InterruptedException {
        boolean retry = identity.state().mayLand(current);
        ShareClient.Upload published;
        try {
            published = client.publish(body, () -> {
                commit.run();
                try { identity.record(new ShareIdentity.State(current, covered, coverage)); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            });
        } catch (ShareClient.Failure failure) {
            // A refused retry says nothing about the first attempt, which may have landed and caused the refusal.
            if (!retry && failure.status >= 400 && failure.status < 500 && failure.status != 408) identity.discard();
            throw failure;
        }
        identity.record(new ShareIdentity.State(published, coverage, null));
    }

    private Component update(CommandSourceStack source, ServerLevel level, int x, int z, Request request, ShareIdentity identity, Job job)
            throws IOException, GeneralSecurityException, InterruptedException {
        boolean plain = job.requester == null;
        Consumer<ShareStage> progress = stage -> {
            job.enter(stage);
            if (plain && stage.logged()) tell(source, job, stage.line());
        };
        return update(identity, clients.apply(identity.key), request, x, z, plain, text -> say(source, job.requester, text),
                (coverage, shown) -> draw.run(level, coverage, x, z, () -> stopping(level), steps(coverage.count(), shown)),
                () -> pause(source, job, "An earlier upload with a different area may still finish. Contour will check again in "
                        + UPLOAD_LIFETIME_SECONDS + " seconds. Run /contour stop to cancel."),
                () -> beginCommit(level), progress);
    }

    private void pause(CommandSourceStack source, Job job, String reason) throws InterruptedException {
        job.enter(ShareStage.SETTLING);
        say(source, job.requester, Chat.line(reason));
        TimeUnit.SECONDS.sleep(UPLOAD_LIFETIME_SECONDS);
        job.enter(ShareStage.CHECKING);
    }

    private boolean stopping(ServerLevel level) {
        return active != level.getServer() || !level.getServer().isRunning() || Thread.currentThread().isInterrupted();
    }

    private synchronized void beginCommit(ServerLevel level) {
        Snapshot.check(() -> pendingRevoke != null || stopping(level));
        committing = true;
    }

    public void ready(MinecraftServer server) { active = server; }

    public synchronized void shutdown() {
        active = null;
        pendingRevoke = null;
        if (running != null) running.cancel();
    }

    /** The console prints progress on its own and cannot click. */
    static Component started(boolean first, URI map, boolean plain) {
        return started(first ? "Generating your map… " : "Updating map… ", map, plain);
    }

    private static Component started(String stem, URI map, boolean plain) {
        return plain ? Chat.line(stem + map) : Chat.line(stem).append(link("Open map", map)).append(" | ")
                .append(click("Check progress", new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/contour progress")));
    }

    private static Component tooSoon(ShareClient.Upload upload, long now, URI map, boolean plain) {
        return mapLink("You can update your map again in " + minutes(upload.refreshAt() - now) + ". ", map, plain);
    }

    private static String minutes(long seconds) {
        long minutes = Math.max(1, Math.ceilDiv(seconds, 60));
        return minutes == 1 ? "1 minute" : minutes + " minutes";
    }

    private static Component mapLink(String label, URI map, boolean plain) {
        return plain ? Chat.line(label + map) : Chat.line(label).append(link("Open map", map));
    }

    private static Component link(String label, URI url) {
        return click(label, new ClickEvent(ClickEvent.Action.OPEN_URL, url.toString()));
    }

    private static Component click(String label, ClickEvent event) {
        return Component.literal(label).setStyle(Style.EMPTY.withUnderlined(true).withClickEvent(event));
    }

    /** The console's own progress, only while the job is live. */
    private void tell(CommandSourceStack source, Job job, Component text) {
        var server = source.getServer();
        server.execute(() -> {
            if (active == server && running == job && !job.ended) reply(source, text);
        });
    }

    /** Only to the operator who ran the command. A respawn replaces the player object. */
    private void say(CommandSourceStack source, UUID requester, Component text) {
        var server = source.getServer();
        server.execute(() -> {
            if (active != server) return;
            if (requester == null) {
                reply(source, text);
                return;
            }
            var player = server.getPlayerList().getPlayer(requester);
            if (player != null && player.hasPermissions(4) && !source.isSilent()) player.sendSystemMessage(text);
        });
    }

    /** Unlike sendSuccess, this reaches a player when the sendCommandFeedback gamerule is false. */
    private static void reply(CommandSourceStack source, Component text) {
        if (!source.isSilent()) source.source.sendSystemMessage(text);
    }

    private static int fail(CommandSourceStack source, String message) {
        source.sendFailure(Chat.line(message));
        return 0;
    }
}
