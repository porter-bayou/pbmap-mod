package pbmap.map;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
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
import net.neoforged.fml.loading.FMLPaths;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class ShareCommands {
    private static final int DEFAULT_SIDE = 8;
    /** The receiver allows 90 seconds for the challenge, 30 for the body and 12 for validation. */
    private static final int UPLOAD_LIFETIME_SECONDS = 150;
    private static final String INCOMPLETE = "PBMap could not complete the request. Run the same command again to retry.";
    private static final String CHANGED = "The shared map changed during the check. Run the same command again.";
    enum Action { SHARE, UPDATE, GENERATE, REVOKE, STOP, PROGRESS }
    record Request(Action action, int side, Snapshot.Selection area) {
        Request(Action action, int side) { this(action, side, null); }
    }
    @FunctionalInterface interface Start { int run(CommandSourceStack source, Request request); }
    @FunctionalInterface interface Pause { void run() throws InterruptedException; }
    @FunctionalInterface interface Capture { byte[] run(Consumer<ShareStage> progress) throws IOException; }
    private static final class NotApproved extends IOException {
        private static final long serialVersionUID = 1L;
    }
    private volatile Job running;
    private Job pendingRevoke;
    private boolean committing;
    private volatile MinecraftServer active;

    final class Job extends Thread {
        private final Action action;
        /** Null for the server console. */
        private final UUID requester;
        private final Consumer<Job> work;
        private volatile ShareStage stage = ShareStage.QUEUED;
        private volatile boolean ended;

        private Job(Action action, UUID requester, Consumer<Job> work) {
            super("pbmap-share");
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
        return Commands.literal("pbmap").requires(source -> source.hasPermission(4))
                .then(Commands.literal("share").executes(c -> start.run(c.getSource(), new Request(Action.SHARE, DEFAULT_SIDE))))
                .then(Commands.literal("update").executes(c -> start.run(c.getSource(), new Request(Action.UPDATE, 0)))
                        .then(Commands.argument("tiles", IntegerArgumentType.integer(1, Snapshot.MAX_SIDE))
                                .executes(c -> start.run(c.getSource(),
                                        new Request(Action.UPDATE, IntegerArgumentType.getInteger(c, "tiles"))))))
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
            if (source.source instanceof ServerPlayer player) {
                if (player.acceptsSuccess() && !source.isSilent()) player.displayClientMessage(report, true);
            } else source.sendSuccess(() -> report, false);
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
        var spawn = level.getSharedSpawnPos();
        if (!submit(request.action(), requester, job -> {
            var reply = run(source, level, spawn.getX(), spawn.getZ(), request, job);
            job.ended = true;
            say(source, reply);
        })) return fail(source, running.action == Action.STOP
                ? "Already checking whether a map is shared. Try again in a moment."
                : "A sharing request is already running.");
        if (!stop && request.action() != Action.SHARE)
            source.sendSuccess(() -> accepted(request, requester == null), false);
        return 1;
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
            // Revoke gets the identity lock next. An update cannot recreate a deleted ID,
            // but a first share already sent must settle before we look up its new ID.
            pendingRevoke = next;
            if (running.action != Action.STOP && (!committing || running.action != Action.SHARE)) running.cancel();
        }
        return true;
    }

    private synchronized void finished() {
        committing = false;
        running = pendingRevoke;
        pendingRevoke = null;
        if (running != null) running.start();
    }

    private Component run(CommandSourceStack source, ServerLevel level, int x, int z, Request request, Job job) {
        try {
            Path game = FMLPaths.GAMEDIR.get().toRealPath();
            Path world = source.getServer().getWorldPath(LevelResource.ROOT).toRealPath();
            Path root = game.resolve(".pbmap-share");
            if (root.startsWith(world)) throw new IOException();
            if (request.action() == Action.STOP) return sharing(root, ShareClient::new);
            // lint-ok: tick-thread-blocking-io run executes on the sharing job's worker, not the command thread.
            var directoryKey = java.nio.file.Files.readAttributes(world, BasicFileAttributes.class).fileKey();
            String fingerprint = Stamp.sha256((world + "\n" + directoryKey + "\n" + level.getSeed()).getBytes(UTF_8));
            try (var identity = ShareIdentity.open(root)) {
                return operate(source, level, x, z, request, fingerprint, identity, job);
            }
        } catch (CancellationException | InterruptedException | StorageWait.Stopped stopped) {
            return Chat.line("Sharing request stopped.");
        } catch (Snapshot.TooLarge tooLarge) {
            return Chat.line(tooLarge(request));
        } catch (ShareClient.Failure failure) {
            return Chat.line(switch (failure.status) {
                case 401 -> request.action() == Action.SHARE ? INCOMPLETE
                        : "Sharing is not active. Run /pbmap share to create a shared map or get the link to an existing one.";
                case 404 -> request.action() == Action.SHARE
                        ? "Verification expired. Run /pbmap share to try again."
                        : "The shared map no longer exists. Run /pbmap share to create a new one.";
                case 409, 429 -> "PBMap cannot make that change yet. Try again later.";
                case 413 -> tooLarge(request);
                default -> INCOMPLETE;
            });
        } catch (IOException | GeneralSecurityException | RuntimeException | LinkageError failure) {
            return Chat.line(INCOMPLETE);
        }
    }

    private static String tooLarge(Request request) {
        return request.action() == Action.SHARE ? "This map is too large to share."
                : "This snapshot is too large. Try again with fewer tiles.";
    }

    /** Whether this installation shares a map, without creating an identity or asking for approval. */
    static Component sharing(Path root, Function<KeyPair, ShareClient> clients) throws InterruptedException {
        if (!ShareIdentity.absent(root)) try (var identity = ShareIdentity.open(root)) {
            var settled = Instant.now().minusSeconds(UPLOAD_LIFETIME_SECONDS);
            if (live(clients.apply(identity.key)) != null)
                return Chat.line("This installation is still sharing a map. Run /pbmap revoke to stop sharing it.");
            if (identity.unanswered(settled)) return Chat.line("An earlier upload may still finish. Run /pbmap stop again in "
                    + UPLOAD_LIFETIME_SECONDS + " seconds to check.");
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            return Chat.line("Could not check whether a map is still shared. Run /pbmap stop again to retry.");
        }
        return Chat.line("Not sharing anything currently 👍");
    }

    private static ShareClient.Link live(ShareClient client) throws IOException, GeneralSecurityException, InterruptedException {
        try {
            return client.status(url -> { throw new NotApproved(); });
        } catch (NotApproved unapproved) {
            // The receiver asks for approval only when this installation has no live map.
            return null;
        }
    }

    /** Null when an older release did not record which tiles a selection would be added to. */
    static Snapshot.Coverage coverage(Request request, ShareIdentity.Shared prior, int spawnX, int spawnZ) throws Snapshot.TooLarge {
        var shared = prior == null ? null : prior.coverage();
        if (request.action() == Action.GENERATE) return shared == null ? null : shared.with(request.area());
        if (request.side() == 0 && shared != null) return shared;
        int side = request.side() == 0 ? prior.side() : request.side();
        return new Snapshot.Coverage(Snapshot.Scope.around(spawnX, spawnZ, side));
    }

    /** Outlast an unanswered upload of different coverage. False when the map changed in the meantime. */
    static boolean settle(ShareIdentity identity, ShareClient client, String world, ShareClient.Link current,
                          ShareIdentity.Shared prior, Snapshot.Coverage coverage, Pause pause)
            throws IOException, GeneralSecurityException, InterruptedException {
        if (identity.earlier(world, current, coverage) != ShareIdentity.Earlier.OTHER) return true;
        pause.run();
        if (!Objects.equals(client.status(null), current)) return false;
        identity.discard(world, current, prior);
        return true;
    }

    /** Predict before asking for verification, because its link expires. Returns the reply that ends the request. */
    static Component share(ShareIdentity identity, ShareClient client, String world, Snapshot.Coverage coverage,
                           Capture capture, ShareClient.Activation verify, Pause pause, Runnable commit,
                           Consumer<String> announce, Consumer<ShareStage> progress)
            throws IOException, GeneralSecurityException, InterruptedException {
        var current = identity.bound() ? live(client) : null;
        if (current == null) {
            announce.accept("Generating your map…");
            byte[] body = capture.run(progress);
            current = client.status(url -> {
                progress.accept(ShareStage.VERIFYING);
                verify.open(url);
            });
            if (current == null) {
                if (!settle(identity, client, world, null, null, coverage, pause)) return Chat.line(CHANGED);
                return publish(identity, client, world, null, null, coverage, body, commit, progress);
            }
        }
        return existing(identity.shared(world, current), client, current);
    }

    static Component publish(ShareIdentity identity, ShareClient client, String world, ShareClient.Link current,
                             ShareIdentity.Shared prior, Snapshot.Coverage coverage, byte[] body, Runnable commit,
                             Consumer<ShareStage> progress) throws IOException, GeneralSecurityException, InterruptedException {
        progress.accept(ShareStage.UPLOADING);
        var published = upload(identity, client, world, current, prior, coverage, body, commit);
        return mapLink(current == null ? "Your map is ready: " : "Your map is updated: ", client.view(published));
    }

    static IntConsumer steps(int total, Consumer<ShareStage> progress) {
        progress.accept(ShareStage.predicting(0, total));
        return done -> progress.accept(ShareStage.predicting(done, total));
    }

    private static ShareClient.Link upload(ShareIdentity identity, ShareClient client, String world, ShareClient.Link current,
                                           ShareIdentity.Shared prior, Snapshot.Coverage coverage, byte[] body, Runnable commit)
            throws IOException, GeneralSecurityException, InterruptedException {
        boolean retry = identity.earlier(world, current, coverage) == ShareIdentity.Earlier.SAME;
        ShareClient.Link published;
        try {
            published = client.publish(current == null ? null : current.id(), body, () -> {
                commit.run();
                try { identity.bind(world, current, prior, coverage); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            });
        } catch (ShareClient.Failure failure) {
            // A refused retry says nothing about the first attempt, which may have landed and caused the refusal.
            if (!retry && failure.status >= 400 && failure.status < 500 && failure.status != 408)
                identity.discard(world, current, prior);
            throw failure;
        }
        identity.bind(world, published, new ShareIdentity.Shared(0, coverage), null);
        return published;
    }

    static Component existing(ShareIdentity.Shared prior, ShareClient client, ShareClient.Link current) {
        return prior == null ? Chat.line("This installation already shares another world. Run /pbmap revoke first.")
                : mapLink("This world already has a shared map: ", client.view(current));
    }

    private Component operate(CommandSourceStack source, ServerLevel level, int x, int z, Request request,
                              String fingerprint, ShareIdentity identity, Job job)
            throws IOException, GeneralSecurityException, InterruptedException {
        Action action = request.action();
        var client = new ShareClient(identity.key);
        boolean console = job.requester == null;
        Consumer<ShareStage> progress = stage -> {
            job.enter(stage);
            if (console && stage.logged()) tell(source, job, stage.line());
        };
        Pause pause = () -> {
            progress.accept(ShareStage.SETTLING);
            say(source, Chat.line("An earlier upload with a different area may still finish. "
                    + "PBMap will check again in " + UPLOAD_LIFETIME_SECONDS + " seconds. Run /pbmap stop to cancel."));
            TimeUnit.SECONDS.sleep(UPLOAD_LIFETIME_SECONDS);
            progress.accept(ShareStage.CHECKING);
        };
        if (action == Action.SHARE) {
            var coverage = coverage(request, null, x, z);
            var label = "Verify to upload (" + ShareClient.ACTIVATION_MINUTES + " min)";
            ShareClient.Activation verify = url -> tell(source, job, console
                    ? Chat.line(label + ": " + url)
                    : Chat.line("").append(link(label, url)));
            return share(identity, client, fingerprint, coverage, capture(level, coverage), verify, pause,
                    () -> beginCommit(level), text -> say(source, started(text, console)), progress);
        }
        var current = client.status(null);
        if (current == null) return Chat.line("No shared map exists. Run /pbmap share to create one.");
        if (action == Action.REVOKE) {
            progress.accept(ShareStage.REVOKING);
            client.revoke(current.id(), () -> beginCommit(level));
            return Chat.line("Shared map revoked.");
        }
        var prior = identity.shared(fingerprint, current);
        if (prior == null) return existing(null, client, current);
        var coverage = coverage(request, prior, x, z);
        if (coverage == null) return Chat.line("An earlier PBMap version shared this map without recording its exact area. "
                + "Run /pbmap update first. You can add this area an hour after that update.");
        if (current.refreshAt() > Instant.now().getEpochSecond())
            return Chat.line("This map can be updated after " + Instant.ofEpochSecond(current.refreshAt()) + ".");
        if (!settle(identity, client, fingerprint, current, prior, coverage, pause)) return Chat.line(CHANGED);
        byte[] body = capture(level, coverage).run(progress);
        return publish(identity, client, fingerprint, current, prior, coverage, body, () -> beginCommit(level), progress);
    }

    private Capture capture(ServerLevel level, Snapshot.Coverage coverage) {
        return progress -> Snapshot.capture(level, coverage, () -> stopping(level), steps(coverage.count(), progress));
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

    static Component accepted(Request request, boolean console) {
        if (request.action() == Action.REVOKE) return started(ShareStage.CHECKING.text(), true);
        return started(request.side() == 0 ? "Updating map…"
                : "Updating map and removing areas added with /pbmap generate…", console);
    }

    /** The console prints progress on its own and cannot click. */
    static Component started(String text, boolean plain) {
        var line = Chat.line(text);
        return plain ? line : line.append(" ")
                .append(click("Check progress", new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/pbmap progress")));
    }

    private static Component mapLink(String label, URI url) {
        return Chat.line(label).append(link(url.toString(), url));
    }

    private static Component link(String label, URI url) {
        return click(label, new ClickEvent(ClickEvent.Action.OPEN_URL, url.toString()));
    }

    private static Component click(String label, ClickEvent event) {
        return Component.literal(label).setStyle(Style.EMPTY.withUnderlined(true).withClickEvent(event));
    }

    /** Only while the job is live, and only to the operator who ran the command. A respawn replaces the player object. */
    private void tell(CommandSourceStack source, Job job, Component text) {
        var server = source.getServer();
        server.execute(() -> {
            if (active != server || running != job || job.ended) return;
            if (job.requester == null) {
                source.sendSuccess(() -> text, false);
                return;
            }
            var player = server.getPlayerList().getPlayer(job.requester);
            if (player != null && player.hasPermissions(4)) player.displayClientMessage(text, false);
        });
    }

    private void say(CommandSourceStack source, Component text) {
        source.getServer().execute(() -> {
            if (active == source.getServer()) source.sendSuccess(() -> text, false);
        });
    }

    private static int fail(CommandSourceStack source, String message) {
        source.sendFailure(Chat.line(message));
        return 0;
    }
}
