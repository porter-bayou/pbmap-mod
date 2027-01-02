package contour.map;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.rcon.RconConsoleSource;
import net.minecraft.world.level.GameRules;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static contour.map.Receiver.CHALLENGE;
import static contour.map.Receiver.REVOKE;
import static contour.map.Receiver.SHARE;
import static contour.map.Receiver.STATUS;

/** Runs the registered commands against a loopback receiver. Only the drawing of the map is replaced. */
final class CommandWitness {
    private static final String MAP = "https://porterbayou.com/atm-map?id=";
    private static final String GENERATING = "Generating your map… ", UPDATING = "Updating map… ",
            CHECKING = "Checking the shared map… ";
    private static final String READY = "Your map is ready: ", UPDATED = "Your map is updated: ";
    private static final String NO_MAP = "No shared map exists. Run /contour share to create one.";
    private static final String INCOMPLETE = "Contour could not complete the request. Run the same command again to retry.";
    private static final byte[] DRAWN = {1, 2, 3};

    private CommandWitness() {}

    static void run() throws Exception {
        Game.boot();
        console();
        coverage();
        tooSoon();
        held();
        rcon();
        for (boolean feedback : new boolean[] {true, false}) player(feedback);
        stages();
        moved();
        revoke();
        revokeDuringUpload();
    }

    /** One world on one server with one receiver. */
    private static final class Fixture implements AutoCloseable {
        final Receiver receiver = new Receiver();
        final List<Snapshot.Coverage> drawn = new CopyOnWriteArrayList<>();
        final ShareCommands commands = new ShareCommands(key -> new ShareClient(key, receiver.api),
                (level, coverage, spawnX, spawnZ, stopping, progress) -> {
            drawn.add(coverage);
            progress.accept(coverage.count());
            return DRAWN;
        });
        final Path world, folder;
        final Game game;

        Fixture() throws Exception { this(Files.createTempDirectory(Path.of("."), "world-").toAbsolutePath()); }

        Fixture(Path world) throws Exception {
            this.world = world;
            folder = world.resolve("contour-share");
            game = new Game(world, commands);
        }

        String id() throws Exception { return ShareIdentity.open(folder).id; }
        String link() throws Exception { return MAP + id(); }

        /** Shares a world that has no key yet. Returns its link. */
        String first() throws Exception {
            game.server.said.clear();
            if (!ShareIdentity.absent(folder) || game.run(game.stack(game.server), "contour share") != 1) throw new AssertionError();
            String link = link();
            expect(game.server.said, GENERATING + link);
            game.settle();
            if (!lines(game.server.said).getLast().equals(READY + link)) throw new AssertionError(lines(game.server.said));
            game.server.said.clear();
            return link;
        }

        /** The replies to one console command: those sent during it, then all of them. */
        List<String> console(int result, String command, String... during) throws Exception {
            game.server.said.clear();
            if (game.run(game.stack(game.server), command) != result) throw new AssertionError(command);
            expect(game.server.said, during);
            game.settle();
            return lines(game.server.said);
        }

        @Override public void close() { receiver.close(); }
    }

    private static List<String> lines(List<Component> said) { return said.stream().map(ShareWitness::line).toList(); }

    private static void expect(List<Component> said, String... expected) {
        if (!lines(said).equals(List.of(expected))) throw new AssertionError("Expected " + List.of(expected) + " but saw " + lines(said));
    }

    private static Snapshot.Coverage around(int side) { return new Snapshot.Coverage(Snapshot.Scope.around(0, 0, side)); }

    private static void console() throws Exception {
        try (var fixture = new Fixture()) {
            var receiver = fixture.receiver;
            var answer = new Semaphore(0);
            var game = fixture.game;
            receiver.arrived = path -> {
                answer.acquireUninterruptibly();
                if (path.equals(SHARE)) game.flush();
            };
            if (game.run(game.stack(game.server), "contour share") != 1) throw new AssertionError();
            String link = fixture.link();
            expect(game.server.said, GENERATING + link);
            if (!game.server.said.getFirst().getSiblings().isEmpty()) throw new AssertionError("The console cannot click.");
            answer.release(100);
            game.settle();
            expect(game.server.said, GENERATING + link, "Generating map [....................] 0% 0/64",
                    "Generating map [||||||||||||||||||||] 100% 64/64", "Uploading…", READY + link);
            receiver.happened(CHALLENGE, STATUS, CHALLENGE, SHARE);
            if (!fixture.drawn.equals(List.of(around(8))) || !Arrays.equals(receiver.uploaded, DRAWN)
                    || !receiver.maps.keySet().equals(Set.of(fixture.id()))) throw new AssertionError(fixture.drawn);
        }
        System.out.println("The console got the link before the receiver answered, then one completion line.");
    }

    private static void coverage() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.console(0, "contour generate 4096 0 4096 0", NO_MAP);
            if (Files.exists(fixture.folder, NOFOLLOW_LINKS)) throw new AssertionError("Adding land must not create a key.");
            fixture.receiver.happened();
            String link = fixture.first();
            var extended = around(8).with(Snapshot.Selection.ofBlocks(4096, 0, 4096, 0));
            for (String command : List.of("contour generate 4096 0 4096 0", "contour share", "contour share 4", "contour share")) {
                fixture.receiver.events.clear();
                if (!fixture.console(1, command, UPDATING + link).getLast().equals(UPDATED + link)) throw new AssertionError(command);
                fixture.receiver.happened(CHALLENGE, STATUS, CHALLENGE, SHARE);
            }
            if (!fixture.drawn.equals(List.of(around(8), extended, extended, around(4), around(4))) || fixture.receiver.maps.size() != 1)
                throw new AssertionError("Share refreshes the recorded area, and a width resets it: " + fixture.drawn);

            fixture.receiver.maps.clear();
            if (!fixture.console(1, "contour generate 4096 0 4096 0", UPDATING + link).getLast().equals(NO_MAP)) throw new AssertionError();
            if (!fixture.console(1, "contour share", UPDATING + link).getLast().equals(READY + link)
                    || !fixture.drawn.getLast().equals(around(4))) throw new AssertionError("An expired map comes back with its area and link.");

            Files.delete(fixture.folder.resolve("world"));
            if (!fixture.console(1, "contour generate 4096 0 4096 0", UPDATING + link).getLast().startsWith("Contour has no record of the area"))
                throw new AssertionError("Land cannot join an unknown area.");
            fixture.receiver.claimed = "a0000000-0000-4000-8000-000000000001";
            if (!fixture.console(1, "contour share", GENERATING + link).getLast().equals(INCOMPLETE))
                throw new AssertionError("Another map's ID is a failed request.");
        }
        System.out.println("Share refreshed added land at the same link, and a width reset it.");
    }

    private static void tooSoon() throws Exception {
        try (var fixture = new Fixture()) {
            var receiver = fixture.receiver;
            receiver.refreshAt = Instant.now().getEpochSecond() + 3600;
            String link = fixture.first();
            receiver.events.clear();
            for (String command : List.of("share", "share 4", "generate 4096 0 4096 0")) {
                if (fixture.console(0, "contour " + command, "You can update your map again in 60 minutes. " + link).size() != 1)
                    throw new AssertionError(command);
            }
            var identity = ShareIdentity.open(fixture.folder);
            for (int seconds : new int[] {50, 100}) {
                identity.record(new ShareIdentity.State(new ShareClient.Upload(Instant.now().getEpochSecond() + seconds, false), around(8), null));
                fixture.console(0, "contour share", "You can update your map again in " + (seconds == 50 ? "1 minute" : "2 minutes") + ". " + link);
            }
            receiver.happened();

            if (fixture.drawn.size() != 1) throw new AssertionError("A refresh that is too soon must not draw.");
        }
        System.out.println("A share that was too soon got its answer at once and uploaded nothing.");
    }

    /** The last upload waits for its human check, as far as this server knows. */
    private static void held() throws Exception {
        try (var fixture = new Fixture()) {
            var receiver = fixture.receiver;
            receiver.held = true;
            receiver.refreshAt = Instant.now().getEpochSecond() + 3600;
            String link = fixture.first(), id = fixture.id();
            var identity = ShareIdentity.open(fixture.folder);
            if (!identity.state().unchecked()) throw new AssertionError("The mod must remember that the upload was held.");
            receiver.events.clear();
            var commands = List.of("contour share", "contour share 4", "contour generate 4096 0 4096 0");
            for (int age : new int[] {5, 29}) {
                for (String command : commands) {
                    var upload = new ShareClient.Upload(Instant.now().getEpochSecond() + 3600 - age * 60, true);
                    receiver.maps.put(id, upload);
                    identity.record(new ShareIdentity.State(upload, around(8), null));
                    if (!fixture.console(1, command, CHECKING + link).equals(List.of(CHECKING + link,
                            "Open the link within " + (age == 5 ? "25 minutes" : "1 minute") + " to finish sharing your map. " + link)))
                        throw new AssertionError(command + lines(fixture.game.server.said));
                    receiver.happened(CHALLENGE, STATUS);
                }
            }
            fixture.game.rules.getRule(GameRules.RULE_SENDCOMMANDFEEDBACK).set(false, null);
            var owner = fixture.game.join(new UUID(1, 2));
            fixture.game.run(fixture.game.stack(owner), "contour share");
            fixture.game.settle();
            expect(owner.said, CHECKING + "Open map | Check progress", "Open the link within 1 minute to finish sharing your map. Open map");
            clicks(owner.said.getFirst(), link, "/contour progress");
            clicks(owner.said.getLast(), link);
            receiver.events.clear();

            for (String command : commands) {
                long refreshAt = Instant.now().getEpochSecond() + 1230;
                String soon = "You can update your map again in 21 minutes. " + link;
                receiver.maps.put(id, new ShareClient.Upload(refreshAt, false));
                identity.record(new ShareIdentity.State(new ShareClient.Upload(refreshAt, true), around(8), null));
                if (!fixture.console(1, command, CHECKING + link).equals(List.of(CHECKING + link, soon))) throw new AssertionError(command);
                receiver.happened(CHALLENGE, STATUS);
                fixture.console(0, command, soon);
                receiver.happened();
            }
            if (fixture.drawn.size() != 1) throw new AssertionError("Nothing may be drawn before the receiver allows an upload.");

            receiver.held = false;
            long past = Instant.now().getEpochSecond() - 60;
            receiver.maps.put(id, new ShareClient.Upload(past, false));
            identity.record(new ShareIdentity.State(new ShareClient.Upload(past, true), around(8), null));
            receiver.answer = 503;
            var failed = fixture.console(1, "contour share", CHECKING + link);
            if (!failed.get(1).equals(UPDATING + link) || !failed.getLast().equals(INCOMPLETE) || identity.state().unchecked())
                throw new AssertionError("A map that became visible is recorded, then refreshed: " + failed);
            receiver.answer = 200;
            identity.record(new ShareIdentity.State(new ShareClient.Upload(past, true), around(8), null));
            receiver.events.clear();
            var refreshed = fixture.console(1, "contour share", CHECKING + link);
            if (!refreshed.get(1).equals(UPDATING + link) || !refreshed.getLast().equals(UPDATED + link)) throw new AssertionError(refreshed);
            receiver.happened(CHALLENGE, STATUS, CHALLENGE, SHARE);

            receiver.maps.clear();
            identity.record(new ShareIdentity.State(new ShareClient.Upload(Instant.now().getEpochSecond() + 1740, true), around(4), null));
            if (!fixture.console(1, "contour generate 4096 0 4096 0", CHECKING + link).equals(List.of(CHECKING + link, NO_MAP)))
                throw new AssertionError("Land cannot join a lapsed map.");
            receiver.events.clear();
            var again = fixture.console(1, "contour share", CHECKING + link);
            if (!again.get(1).equals(GENERATING + link) || !again.getLast().equals(READY + link) || !fixture.drawn.getLast().equals(around(4)))
                throw new AssertionError("A lapsed map can be shared again at once: " + again);
            receiver.happened(CHALLENGE, STATUS, CHALLENGE, SHARE);
        }
        System.out.println("A held upload asked the receiver once, then named its deadline, its next refresh or a new share.");
    }

    private static void rcon() throws Exception {
        try (var fixture = new Fixture()) {
            var game = fixture.game;
            var rcon = new RconConsoleSource(game.server);
            for (String[] step : new String[][] {{"contour share", GENERATING}, {"contour generate 4096 0 4096 0", UPDATING}, {"contour share", UPDATING}}) {
                rcon.prepareForCommand();
                game.run(rcon.createCommandSourceStack(), step[0]);
                if (!rcon.getCommandResponse().stripTrailing().equals("[Contour] " + step[1] + fixture.link())) throw new AssertionError(rcon.getCommandResponse());
                game.settle();
            }
            if (!game.server.said.isEmpty()) throw new AssertionError(lines(game.server.said));
        }
        System.out.println("RCON returned the link with the command.");
    }

    private static void player(boolean feedback) throws Exception {
        try (var fixture = new Fixture()) {
            var receiver = fixture.receiver;
            var game = fixture.game;
            game.rules.getRule(GameRules.RULE_SENDCOMMANDFEEDBACK).set(feedback, null);
            var owner = game.join(new UUID(1, 2));
            var other = game.join(new UUID(3, 4));
            var plain = game.stack(owner);
            var source = plain.withEntity(other);
            plain.sendSuccess(() -> Component.literal("[Contour] vanilla"), false);
            if (owner.said.size() != (feedback ? 1 : 0)) throw new AssertionError("The gamerule must hide vanilla feedback here.");
            owner.said.clear();

            game.run(source, "contour share");
            String map = fixture.link();
            expect(owner.said, GENERATING + "Open map | Check progress");
            clicks(owner.said.getFirst(), map, "/contour progress");
            game.settle();
            expect(owner.said, GENERATING + "Open map | Check progress", READY + "Open map");
            clicks(owner.said.getLast(), map);

            owner.said.clear();
            game.run(source, "contour share");
            game.settle();
            expect(owner.said, UPDATING + "Open map | Check progress", UPDATED + "Open map");
            clicks(owner.said.getFirst(), map, "/contour progress");

            owner.said.clear();
            receiver.answer = 413;
            game.run(source, "contour share 4");
            game.settle();
            expect(owner.said, UPDATING + "Open map | Check progress", "This snapshot is too large. Try again with fewer tiles.");

            for (String[] step : new String[][] {{"503", INCOMPLETE}, {"429", "Contour cannot make that change yet. Try again later."},
                    {"413", "This map is too large to share."}}) {
                owner.said.clear();
                receiver.answer = Integer.parseInt(step[0]);
                game.run(source, "contour share");
                game.settle();
                expect(owner.said, UPDATING + "Open map | Check progress", step[1]);
            }
            receiver.answer = 200;

            owner.said.clear();
            game.run(source, "contour progress");
            game.run(source, "contour stop");
            game.settle();
            expect(owner.overlay, "You do not have a sharing request in progress.");
            expect(owner.said, "This world is still sharing a map. Run /contour revoke to stop sharing it.");

            var identity = ShareIdentity.open(fixture.folder);
            identity.record(new ShareIdentity.State(new ShareClient.Upload(Instant.now().getEpochSecond() + 3600, false), around(8), null));
            owner.said.clear();
            game.run(source, "contour share");
            expect(owner.said, "You can update your map again in 60 minutes. Open map");
            clicks(owner.said.getFirst(), map);

            owner.said.clear();
            Files.writeString(fixture.folder.resolve("world"), "damaged");
            game.run(source, "contour share");
            expect(owner.said, INCOMPLETE);
            Files.delete(fixture.folder.resolve("world"));
            owner.said.clear();
            game.run(source, "contour revoke");
            expect(owner.said, "Checking the shared map…");
            game.settle();
            expect(owner.said, "Checking the shared map…", "Shared map revoked.");
            if (!other.said.isEmpty() || !other.overlay.isEmpty() || !game.server.said.isEmpty())
                throw new AssertionError("Only the operator who ran the command may get its replies.");
        }
        System.out.println("A player got every reply with sendCommandFeedback " + feedback + ", and nobody else did.");
    }

    private static void clicks(Component line, String map, String... commands) {
        var links = line.getSiblings().stream().map(Component::getStyle).filter(style -> style.getClickEvent() != null).toList();
        if (line.getStyle().getClickEvent() != null || links.size() != 1 + commands.length || !links.stream().allMatch(style -> style.isUnderlined()))
            throw new AssertionError(line);
        var expected = new ArrayList<ClickEvent>();
        expected.add(new ClickEvent(ClickEvent.Action.OPEN_URL, map));
        for (String command : commands) expected.add(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
        if (!links.stream().map(style -> style.getClickEvent()).toList().equals(expected)) throw new AssertionError(line);
    }

    /** A first share waits at each step while its operator and another one ask for progress. */
    private static void stages() throws Exception {
        var reached = new Semaphore(0);
        var resume = new Semaphore(0);
        Runnable hold = () -> { reached.release(); resume.acquireUninterruptibly(); };
        try (var receiver = new Receiver()) {
            receiver.arrived = path -> { if (path.equals(STATUS) || path.equals(SHARE)) hold.run(); };
            var commands = new ShareCommands(key -> new ShareClient(key, receiver.api),
                    (level, coverage, spawnX, spawnZ, stopping, progress) -> {
                hold.run();
                for (int i = 1; i <= coverage.count(); i++) {
                    progress.accept(i);
                    if (i == 26) hold.run();
                }
                return DRAWN;
            });
            var game = new Game(Files.createTempDirectory(Path.of("."), "stages-").toAbsolutePath(), commands);
            var owner = game.join(new UUID(1, 2));
            var other = game.join(new UUID(3, 4));
            game.run(game.stack(owner), "contour share");
            for (String stage : List.of("Checking the shared map…", "Generating map [....................] 0% 0/64",
                    "Generating map [||||||||............] 40% 26/64", "Uploading…")) {
                if (!reached.tryAcquire(10, TimeUnit.SECONDS)) throw new AssertionError("Never reached: " + stage);
                owner.overlay.clear();
                other.overlay.clear();
                game.run(game.stack(owner), "contour progress");
                game.run(game.stack(other), "contour progress");
                expect(owner.overlay, stage);
                expect(other.overlay, "You do not have a sharing request in progress.");
                resume.release();
            }
            game.settle();
            if (owner.said.size() != 2) throw new AssertionError("Progress must stay out of the chat until asked: " + lines(owner.said));
            receiver.happened(CHALLENGE, STATUS, CHALLENGE, SHARE);
        }
        System.out.println("The operator, and nobody else, could follow each step of a first share.");
    }

    private static void moved() throws Exception {
        try (var fixture = new Fixture()) {
            String link = fixture.first();
            for (String mode : List.of("rwxr-xr-x rw-r--r--", "rwxrwxrwx r--r--r--")) {
                Path world = Files.createTempDirectory(Path.of("."), "moved-").toAbsolutePath();
                ShareWitness.copy(fixture.folder, world.resolve("contour-share"), mode);
                try (var restored = new Fixture(world)) {
                    restored.receiver.maps.putAll(fixture.receiver.maps);
                    if (!restored.console(1, "contour share", UPDATING + link).getLast().equals(UPDATED + link)
                            || !restored.drawn.equals(List.of(around(8)))) throw new AssertionError(mode);
                }
            }
        }
        System.out.println("A world restored to another path, with any permissions, refreshed the same link.");
    }

    private static void revoke() throws Exception {
        try (var fixture = new Fixture()) {
            var receiver = fixture.receiver;
            if (!fixture.console(1, "contour revoke", "Checking the shared map…").getLast().equals(NO_MAP)) throw new AssertionError();
            receiver.happened();
            fixture.first();
            String first = fixture.id();
            for (int missing : new int[] {Integer.MAX_VALUE, 1}) {
                receiver.missing.set(missing);
                if (!fixture.console(1, "contour revoke", "Checking the shared map…").getLast().equals(INCOMPLETE) || !fixture.id().equals(first)
                        || receiver.maps.isEmpty()) throw new AssertionError("A 404 from in front of the receiver must keep the key.");
                receiver.missing.set(0);
            }
            for (int refused : new int[] {503, 403, 404, Receiver.DROP}) {
                receiver.answer = refused;
                if (!fixture.console(1, "contour revoke", "Checking the shared map…").getLast().equals(INCOMPLETE) || !fixture.id().equals(first))
                    throw new AssertionError("A failed revoke must keep the key.");
            }
            receiver.answer = 200;
            receiver.events.clear();
            if (!fixture.console(1, "contour revoke", "Checking the shared map…").getLast().equals("Shared map revoked.")
                    || Files.exists(fixture.folder, NOFOLLOW_LINKS) || !receiver.maps.isEmpty()) throw new AssertionError();
            receiver.happened(CHALLENGE, REVOKE);
            if (fixture.first().equals(MAP + first)) throw new AssertionError("A revoked link must not return.");

            receiver.maps.clear();
            receiver.events.clear();
            if (!fixture.console(1, "contour revoke", "Checking the shared map…").getLast().equals(NO_MAP)
                    || Files.exists(fixture.folder, NOFOLLOW_LINKS)) throw new AssertionError("An expired map's link must end too.");
            receiver.happened(CHALLENGE, REVOKE, CHALLENGE, STATUS);
        }

        try (var receiver = new Receiver()) {
            Path folder = Files.createTempDirectory(Path.of("."), "late-").toAbsolutePath().resolve("contour-share");
            var identity = ShareIdentity.create(folder);
            var published = receiver.land(identity.id);
            identity.record(new ShareIdentity.State(published, around(8), around(4)));
            var reply = ShareCommands.revoke(folder, key -> new ShareClient(key, receiver.api), () -> {
                if (!receiver.maps.isEmpty() || ShareIdentity.absent(folder)) throw new AssertionError("Delete the map first and the key last.");
                receiver.land(identity.id);
            }, () -> {}, stage -> {});
            if (!ShareWitness.line(reply).equals("Shared map revoked.") || !receiver.maps.isEmpty() || Files.exists(folder, NOFOLLOW_LINKS))
                throw new AssertionError("A late upload must not outlive the key that can delete it.");
            receiver.happened(CHALLENGE, REVOKE, CHALLENGE, REVOKE);
        }
        System.out.println("Revoke deleted the map, then the key. A failure kept the key, and the next share had a new link.");
    }

    private static void revokeDuringUpload() throws Exception {
        try (var fixture = new Fixture()) {
            var game = fixture.game;
            String link = fixture.first();
            var sending = new Semaphore(0);
            var land = new Semaphore(0);
            var folder = new AtomicReference<Boolean>();
            fixture.receiver.arrived = path -> {
                if (path.equals(SHARE)) { sending.release(); land.acquireUninterruptibly(); }
                if (path.equals(REVOKE)) folder.set(Files.exists(fixture.folder, NOFOLLOW_LINKS));
            };
            var source = game.stack(game.server);
            game.run(source, "contour share");
            if (!sending.tryAcquire(10, TimeUnit.SECONDS) || game.run(source, "contour revoke") != 1 || game.run(source, "contour stop") != 0
                    || game.run(source, "contour share") != 0) throw new AssertionError();
            land.release();
            game.settle();
            var said = lines(game.server.said);
            if (!said.containsAll(List.of("This request can no longer be stopped. Wait for it to finish.", "A sharing request is already running."))
                    || !said.subList(said.size() - 2, said.size()).equals(List.of(UPDATED + link, "Shared map revoked."))
                    || !folder.get() || !fixture.receiver.maps.isEmpty() || Files.exists(fixture.folder, NOFOLLOW_LINKS)) throw new AssertionError(said);
        }
        System.out.println("A refresh already on its way settled before the revoke that followed it.");
    }
}
