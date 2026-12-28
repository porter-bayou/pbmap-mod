package pbmap.map;

import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import pbmap.Prediction;
import pbmap.structure.Layout;
import pbmap.terrain.BiomeColours;
import pbmap.terrain.TerrainSampler;
import pbmap.terrain.TerrainTile;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;
import static pbmap.Prediction.State.EMPTY;
import static pbmap.Prediction.State.POSSIBLE;
import static pbmap.Prediction.State.SURE;

public final class ShareWitness {
    private static final URI TEST_API = endpoint("PBMAP_TEST_API", 8080), TEST_SITE = endpoint("PBMAP_TEST_SITE", 8081);
    private static final String ID = "a0000000-0000-4000-8000-000000000001", NONCE = "A".repeat(43);
    private static final String BIOME = "minecraft:plains";
    private static final String GENERATING = "Generating your map…", CLICK = "Check progress";
    private static final String NO_REQUEST = "You do not have a sharing request in progress.";

    public static void main(String[] args) {
        try {
            if (args.length == 0) {
                identity();
                areas();
                PipelineWitness.run();
                gatekeepers();
                unanswered();
                firstShare();
                commands();
                signed(edges());
                approval();
                archive();
                limits();
                revocation(() -> !Thread.currentThread().isInterrupted());
                stopping();
                stopChecks();
            } else if (args.length == 3 && args[0].equals("export")) {
                Files.write(Path.of(args[2]), fixture(Path.of(args[1])), CREATE_NEW, WRITE);
            } else if (args.length == 3 && args[0].equals("export-area")) {
                Files.write(Path.of(args[2]), sparseFixture(Path.of(args[1])), CREATE_NEW, WRITE);
            } else if (args.length == 1) {
                integration(fixture(Path.of(args[0])));
            } else {
                throw new IllegalArgumentException("Usage: ShareWitness [<capture map directory> | (export | export-area) <capture map directory> <new output file>]");
            }
        } catch (Exception | AssertionError failure) {
            failure.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static URI endpoint(String variable, int port) {
        return URI.create(System.getenv().getOrDefault(variable, "http://127.0.0.1:" + port));
    }

    private static String line(Component message) {
        String prefix = "[PBMap] ", text = message.getString();
        if (!text.startsWith(prefix) || text.lastIndexOf("[PBMap]") != 0) throw new AssertionError("Expected one prefix: " + text);
        return text.substring(prefix.length());
    }

    private static CommandSourceStack operator(List<String> messages, List<String> failures) {
        return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, 4,
                "Console", Component.literal("Console"), null, null) {
            @Override public void sendSuccess(Supplier<Component> message, boolean broadcast) {
                if (broadcast) throw new AssertionError("Sharing messages are private to the operator.");
                messages.add(line(message.get()));
            }
            @Override public void sendFailure(Component message) { failures.add(line(message)); }
        };
    }

    private static String answer(CommandDispatcher<CommandSourceStack> dispatcher, CommandSourceStack source,
                                 List<String> messages, String command) throws CommandSyntaxException {
        messages.clear();
        if (dispatcher.execute(command, source) != 1 || messages.size() != 1)
            throw new AssertionError("Expected one reply to " + command + ": " + messages);
        return messages.removeFirst();
    }

    private static void commands() throws Exception {
        var messages = new ArrayList<String>();
        var failures = new ArrayList<String>();
        var jobs = new ArrayList<String>();
        var last = new AtomicReference<ShareCommands.Request>();
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        dispatcher.register(ShareCommands.commands((source, request) -> {
            jobs.add(request.action() + ":" + request.side());
            last.set(request);
            return 1;
        }));
        var source = operator(messages, failures);
        dispatcher.execute("pbmap share", source);
        if (!jobs.equals(List.of("SHARE:8")) || !messages.isEmpty())
            throw new AssertionError("Share must start at once without a warning: " + jobs + messages);
        if (dispatcher.getSmartUsage(dispatcher.findNode(List.of("pbmap", "share")), source).size() != 0)
            throw new AssertionError("Share must not offer an argument.");
        for (String size : List.of("", " 1", " 16")) {
            String command = "pbmap update" + size;
            boolean resets = !size.isEmpty();
            jobs.clear();
            dispatcher.execute(command, source);
            if (!jobs.equals(List.of("UPDATE:" + (resets ? size.trim() : "0"))) || last.get().area() != null
                    || !messages.isEmpty()) throw new AssertionError(command + jobs + messages);
            accepted(last.get(), resets ? "Updating map and removing areas added with /pbmap generate…" : "Updating map…");
        }
        var block = new Snapshot.Selection(new TilePos(-1, -2), new TilePos(1, 0));
        var tile = new Snapshot.Selection(new TilePos(4, 0), new TilePos(4, 0));
        for (String corners : List.of("-1 -513 512 0", "512 0 -1 -513", "2048 0 2559 511", "2559 511 2048 0")) {
            String command = "pbmap generate " + corners;
            boolean single = corners.contains("2048");
            jobs.clear();
            dispatcher.execute(command, source);
            var area = last.get().area();
            if (!jobs.equals(List.of("GENERATE:0")) || !area.equals(single ? tile : block) || area.count() != (single ? 1 : 9)
                    || !messages.isEmpty()) throw new AssertionError(command + jobs + area + messages);
            accepted(last.get(), "Updating map…");
        }
        jobs.clear();
        dispatcher.execute("pbmap generate 0 0 131071 511", source);
        dispatcher.execute("pbmap generate -29999616 29999615 -29999616 29999615", source);
        if (jobs.size() != 2 || !messages.isEmpty() || !failures.isEmpty())
            throw new AssertionError("256 tiles and the outermost full tiles are allowed.");
        jobs.clear();
        dispatcher.execute("pbmap revoke", source);
        if (!jobs.equals(List.of("REVOKE:0")) || !messages.isEmpty()) throw new AssertionError("" + jobs + messages);
        jobs.clear();
        dispatcher.execute("pbmap stop", source);
        if (!jobs.equals(List.of("STOP:0")) || !messages.isEmpty()) throw new AssertionError("Stop must not add its own line: " + messages);
        jobs.clear();
        for (String corners : List.of("0 0 131072 0", "0 0 0 131072", "-29999616 -29999616 29999615 29999615")) {
            dispatcher.execute("pbmap generate " + corners, source);
        }
        if (failures.size() != 3 || !failures.getFirst().contains("257 map tiles")
                || !failures.getLast().contains("13732558596 map tiles")) throw new AssertionError(failures);
        for (String command : List.of("share 1", "share 8", "share 16", "share confirm", "share 8 confirm",
                "update 0", "update 17", "update yes", "update confirm", "update 4 confirm",
                "generate", "generate 0 0 511", "generate 0 0 511 511 4", "generate 0 0 511 511 confirm",
                "generate -29999617 0 0 0", "generate 0 0 0 29999616", "revoke confirm", "stop confirm", "progress confirm")) {
            expect(CommandSyntaxException.class, () -> dispatcher.execute("pbmap " + command, source));
        }
        for (String command : List.of("share", "update", "update 4", "generate 0 0 511 511", "revoke", "stop", "progress")) {
            expect(CommandSyntaxException.class, () -> dispatcher.execute("pbmap " + command, source.withPermission(3)));
        }
        if (!jobs.isEmpty() || !messages.isEmpty()) throw new AssertionError("An invalid or unprivileged command dispatched a request.");
        System.out.println("One operator command dispatched each request. Invalid and unprivileged commands dispatched none.");
    }

    /** A player gets one line with a progress link. The console gets the same line without the link. */
    private static void accepted(ShareCommands.Request request, String text) {
        var player = ShareCommands.accepted(request, false);
        var console = ShareCommands.accepted(request, true);
        if (!clicked(player, text).equals("pbmap progress") || !line(console).equals(text)
                || !console.getSiblings().isEmpty() || console.getStyle().getClickEvent() != null) throw new AssertionError(console);
        System.out.println(player.getString());
    }

    private static void integration(byte[] body) throws Exception {
        try (var identity = ShareIdentity.open(Path.of(".pbmap-share").toAbsolutePath())) {
            var client = new ShareClient(identity.key, TEST_API, TEST_SITE);
            var current = client.status(url -> System.out.println("Open within " + ShareClient.ACTIVATION_MINUTES + " minutes: " + url));
            if (current != null) throw new AssertionError();
            var first = client.publish(null, body, () -> {});
            if (!first.equals(client.status(null))) throw new AssertionError();
            try {
                client.publish(first.id(), body, () -> {});
                throw new AssertionError();
            } catch (ShareClient.Failure expected) {
                if (expected.status != 429) throw expected;
            }
            revocation(() -> {
                client.revoke(first.id(), () -> {});
                return client.status(null) == null;
            });
            System.out.println("Revoked: " + client.view(first));
            var published = client.publish(null, body, () -> {});
            if (first.id().equals(published.id()) || !published.equals(client.status(null))) throw new AssertionError();
            System.out.println("Shared: " + client.view(published));
        }
    }

    private static void approval() throws Exception {
        var calls = new AtomicInteger();
        var pending = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/pending", exchange -> {
            try (exchange) {
                pending.incrementAndGet();
                byte[] body = "{\"active\":false,\"siteKey\":\"site\"}".getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/poll", exchange -> {
            try (exchange) {
                int n = calls.incrementAndGet();
                if (n == 1 || n == 3) { exchange.sendResponseHeaders(n == 1 ? 503 : 429, -1); return; }
                if (n == 5) { exchange.sendResponseHeaders(200, 10); exchange.getResponseBody().write('{'); return; }
                if (n > 6) { exchange.sendResponseHeaders(404, -1); return; }
                byte[] body = "{\"active\":true,\"siteKey\":\"site\"}".getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var poll = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/poll");
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            ShareClient.awaitApproval(poll, until, 1_000_000);
            if (calls.get() != 2) throw new AssertionError();
            ShareClient.awaitApproval(poll, until, 1_000_000);
            if (calls.get() != 4) throw new AssertionError();
            ShareClient.awaitApproval(poll, until, 1_000_000);
            if (calls.get() != 6) throw new AssertionError();
            try { ShareClient.awaitApproval(poll, until, 1_000_000); throw new AssertionError(); }
            catch (ShareClient.Failure expired) {
                if (expired.status != 404 || calls.get() != 7) throw expired;
            }
            calls.set(1);
            ShareClient.awaitApproval(poll, System.nanoTime(), 1_000_000);
            if (calls.get() != 2) throw new AssertionError();
            try {
                ShareClient.awaitApproval(poll.resolve("/pending"), System.nanoTime(), 1_000_000);
                throw new AssertionError();
            } catch (ShareClient.Failure expired) {
                if (expired.status != 404 || pending.get() != 1) throw expired;
            }
        } finally { server.stop(0); }
        System.out.println("Activation survived 503, 429 and a dropped response; one poll after the deadline collected an approval; expiry stopped polling.");
    }

    private record Request(String path, String method, String type, byte[] body, String nonce, String signature) {}

    private static void signed(byte[] body) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = new LinkedBlockingQueue<Request>();
        var activating = new AtomicBoolean();
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                String path = exchange.getRequestURI().getPath();
                received.add(new Request(path, exchange.getRequestMethod(), headers.getFirst("Content-Type"),
                        exchange.getRequestBody().readAllBytes(), headers.getFirst("X-PBMap-Nonce"), headers.getFirst("X-PBMap-Signature")));
                String reply = path.equals("/v1/challenge")
                        ? "{\"" + (activating.get() ? "activation" : "nonce") + "\":\"" + NONCE + "\"}"
                        : path.equals("/v1/share") || path.equals("/v1/update/" + ID)
                                ? "{\"id\":\"" + ID + "\",\"expiresAt\":2592000,\"refreshAt\":3600}" : "{}";
                byte[] bytes = reply.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var api = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var client = new ShareClient(key, api, TEST_SITE);
            if (client.status(null) != null) throw new AssertionError();
            var first = client.publish(null, body, () -> {});
            if (!first.id().equals(ID) || !client.view(first).equals(TEST_SITE.resolve("/atm-map?id=" + ID))) throw new AssertionError();
            if (!client.publish(ID, body, () -> {}).equals(first)) throw new AssertionError();
            client.revoke(ID, () -> {});
            expect(CancellationException.class, () -> client.publish(null, body, () -> { throw new CancellationException(); }));
            activating.set(true);
            expect(CancellationException.class, () -> client.status(url -> {
                if (!url.equals(TEST_SITE.resolve("/atm-map?sharing=activate#activate=" + NONCE))) throw new AssertionError(url);
                throw new CancellationException();
            }));

            for (String path : List.of("/v1/status", "/v1/share", "/v1/update/" + ID, "/v1/revoke/" + ID)) {
                expectChallenge(received.remove(), key.getPublic().getEncoded());
                Request request = received.remove();
                boolean map = path.equals("/v1/share") || path.startsWith("/v1/update/");
                byte[] expected = map ? body : new byte[0];
                if (!request.path().equals(path) || !request.method().equals("POST")
                        || !request.type().equals(map ? "application/octet-stream" : "application/json")
                        || !NONCE.equals(request.nonce()) || !Arrays.equals(request.body(), expected)) throw new AssertionError(path);
                var verifier = Signature.getInstance("Ed25519");
                verifier.initVerify(key.getPublic());
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(request.body()));
                verifier.update(("PBMap/1\n" + path + "\n" + NONCE + "\n" + digest).getBytes(UTF_8));
                if (!verifier.verify(Base64.getUrlDecoder().decode(request.signature()))) throw new AssertionError(path);
            }
            expectChallenge(received.remove(), key.getPublic().getEncoded());
            expectChallenge(received.remove(), key.getPublic().getEncoded());
            if (!received.isEmpty()) throw new AssertionError("Cancelled requests must not send a snapshot.");
        } finally { server.stop(0); }
        System.out.println("Map requests sent signed binary; control requests stayed JSON and cancellation stopped upload.");
    }

    private static void expectChallenge(Request request, byte[] publicKey) {
        String encoded = JsonParser.parseString(new String(request.body(), UTF_8)).getAsJsonObject().get("key").getAsString();
        if (!request.path().equals("/v1/challenge") || !request.method().equals("POST") || !request.type().equals("application/json")
                || request.nonce() != null || request.signature() != null
                || !Arrays.equals(Base64.getUrlDecoder().decode(encoded), publicKey)) throw new AssertionError();
    }

    private static void revocation(Callable<Boolean> remove) throws Exception {
        var jobs = new ShareCommands();
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new Semaphore(0);
        var revoked = new FutureTask<>(remove);
        try {
            if (!jobs.submit(ShareCommands.Action.UPDATE, null, job -> {
                started.countDown();
                try { release.acquire(); }
                catch (InterruptedException cancelled) { interrupted.countDown(); release.acquireUninterruptibly(); }
            })) throw new AssertionError();
            if (!started.await(2, TimeUnit.SECONDS) || !jobs.submit(ShareCommands.Action.REVOKE, null, job -> revoked.run())
                    || !interrupted.await(2, TimeUnit.SECONDS) || revoked.isDone()
                    || jobs.submit(ShareCommands.Action.SHARE, null, job -> revoked.run())
                    || jobs.submit(ShareCommands.Action.REVOKE, null, job -> revoked.run())) throw new AssertionError();
        } finally { release.release(); }
        if (!revoked.get(10, TimeUnit.SECONDS)) throw new AssertionError();
        System.out.println("Revoke interrupted generation and ran next without a separate stop.");
    }

    private static void stopping() throws Exception {
        var messages = new ArrayList<String>();
        var failures = new ArrayList<String>();
        var source = operator(messages, failures);
        var jobs = new ShareCommands();
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        jobs.register(dispatcher);
        var player = new UUID(1, 2);
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new Semaphore(0);
        var revoking = new CountDownLatch(1);
        var revoke = new AtomicReference<Thread>();
        try {
            if (!jobs.submit(ShareCommands.Action.UPDATE, player, job -> {
                job.enter(ShareStage.predicting(26, 64));
                started.countDown();
                try { release.acquire(); }
                catch (InterruptedException cancelled) {
                    job.enter(ShareStage.predicting(27, 64));
                    interrupted.countDown();
                    release.acquireUninterruptibly();
                }
            }) || !started.await(2, TimeUnit.SECONDS)) throw new AssertionError();
            if (!line(jobs.report(player)).equals("Generating map [||||||||............] 40% 26/64")
                    || !answer(dispatcher, source, messages, "pbmap progress").equals(NO_REQUEST))
                throw new AssertionError("Only the operator who started a request may see its progress.");
            if (dispatcher.execute("pbmap stop", source) != 1 || !interrupted.await(2, TimeUnit.SECONDS)
                    || !messages.isEmpty() || !failures.isEmpty()) throw new AssertionError("Stop must cancel a running request.");
            if (!line(jobs.report(player)).equals(NO_REQUEST))
                throw new AssertionError("A stopped request must not report progress while it winds down.");
            if (!jobs.submit(ShareCommands.Action.REVOKE, null, job -> {
                job.enter(ShareStage.REVOKING);
                revoke.set(job);
                revoking.countDown();
                release.acquireUninterruptibly();
            }) || dispatcher.execute("pbmap stop", source) != 0 || !messages.isEmpty()
                    || !failures.equals(List.of("This request can no longer be stopped. Wait for it to finish.")))
                throw new AssertionError("Stop must not cancel or hide a queued revoke: " + messages + failures);
            if (!answer(dispatcher, source, messages, "pbmap progress").equals("Waiting to start…")
                    || !line(jobs.report(player)).equals(NO_REQUEST))
                throw new AssertionError("A queued revoke must not report the request that it replaces.");
        } finally { release.release(); }
        if (!revoking.await(10, TimeUnit.SECONDS)
                || !answer(dispatcher, source, messages, "pbmap progress").equals("Revoking the shared map…")
                || !line(jobs.report(player)).equals(NO_REQUEST)) throw new AssertionError("The queued revoke must run and report itself.");
        release.release();
        if (!revoke.get().join(Duration.ofSeconds(10))
                || !answer(dispatcher, source, messages, "pbmap progress").equals(NO_REQUEST))
            throw new AssertionError("A finished revoke must not leave progress behind.");

        var uploading = new CountDownLatch(1);
        try {
            if (!jobs.submit(ShareCommands.Action.SHARE, null, job -> {
                job.enter(ShareStage.UPLOADING);
                uploading.countDown();
                release.acquireUninterruptibly();
            }) || !uploading.await(2, TimeUnit.SECONDS)
                    || !answer(dispatcher, source, messages, "pbmap progress").equals("Uploading…")) throw new AssertionError();
            jobs.shutdown();
            if (!answer(dispatcher, source, messages, "pbmap progress").equals(NO_REQUEST))
                throw new AssertionError("The next world must not report a request from the world that closed.");
        } finally { release.release(); }

        var checks = new ShareCommands();
        var finishCheck = new Semaphore(0);
        var disturbed = new AtomicBoolean();
        var afterCheck = new FutureTask<>(() -> !disturbed.get());
        try {
            if (!checks.submit(ShareCommands.Action.STOP, null, job -> {
                try { finishCheck.acquire(); }
                catch (InterruptedException cancelled) { disturbed.set(true); }
            }) || checks.submit(ShareCommands.Action.SHARE, null, job -> afterCheck.run())
                    || !checks.submit(ShareCommands.Action.REVOKE, null, job -> afterCheck.run())) throw new AssertionError();
        } finally { finishCheck.release(); }
        if (!afterCheck.get(10, TimeUnit.SECONDS)) throw new AssertionError("Revoke must wait for a stop check to report.");
        System.out.println("Stop cancelled a running request and its progress, and could not cancel a queued revoke.");
    }

    private static void stopChecks() throws Exception {
        String idle = "Not sharing anything currently 👍";
        String shared = "This installation is still sharing a map. Run /pbmap revoke to stop sharing it.";
        String pending = "An earlier upload may still finish. Run /pbmap stop again in 150 seconds to check.";
        String unknown = "Could not check whether a map is still shared. Run /pbmap stop again to retry.";
        String nonce = "{\"nonce\":\"" + NONCE + "\"}", activation = "{\"activation\":\"" + NONCE + "\"}";
        String live = "{\"id\":\"" + ID + "\",\"expiresAt\":2592000,\"refreshAt\":3600}";
        var challenge = new AtomicReference<>(nonce);
        var status = new AtomicReference<>("{}");
        var code = new AtomicInteger(200);
        var requests = new LinkedBlockingQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String path = exchange.getRequestURI().getPath();
                requests.add(path);
                boolean challenged = path.equals("/v1/challenge");
                byte[] bytes = (challenged ? challenge : status).get().getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(challenged ? 200 : code.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var api = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            Path state = Files.createTempDirectory(Path.of("."), "stopped-").toAbsolutePath().resolve("state");
            Callable<String> stop = () -> {
                requests.clear();
                var reply = ShareCommands.sharing(state, key -> new ShareClient(key, api, TEST_SITE));
                if (!reply.getSiblings().isEmpty() || reply.getStyle().getClickEvent() != null) throw new AssertionError(reply);
                return line(reply);
            };
            if (!stop.call().equals(idle) || !requests.isEmpty() || Files.exists(state, NOFOLLOW_LINKS))
                throw new AssertionError("An installation that never shared must not create an identity or contact the receiver.");

            ShareIdentity.open(state).close();
            var asked = List.of("/v1/challenge", "/v1/status");
            if (!stop.call().equals(idle) || !List.copyOf(requests).equals(asked)) throw new AssertionError(requests);
            challenge.set(activation);
            if (!stop.call().equals(idle) || !List.copyOf(requests).equals(List.of("/v1/challenge")))
                throw new AssertionError("Stop must not wait for approval: " + requests);
            challenge.set(nonce);

            for (int refused : new int[] {401, 429, 503}) {
                code.set(refused);
                if (!stop.call().equals(unknown)) throw new AssertionError("A failed check must not claim that nothing is shared: " + refused);
            }
            code.set(200);
            status.set("[]");
            if (!stop.call().equals(unknown)) throw new AssertionError("A malformed reply must not claim that nothing is shared.");

            var coverage = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 1, 1));
            try (var identity = ShareIdentity.open(state)) { identity.bind("f".repeat(64), null, null, coverage); }
            Path binding = state.resolve("world");
            String bound = Files.readString(binding);
            status.set(live);
            if (!stop.call().equals(shared) || !List.copyOf(requests).equals(asked))
                throw new AssertionError("Stop must report a live map without changing it: " + requests);
            status.set("{}");
            if (!stop.call().equals(pending)) throw new AssertionError("An unanswered first share may still land.");
            Files.setLastModifiedTime(binding, FileTime.from(Instant.now().minusSeconds(200)));
            if (!stop.call().equals(idle) || !Files.readString(binding).equals(bound))
                throw new AssertionError("An upload that can no longer land is not shared, and a check must not edit its record.");
        } finally { server.stop(0); }
        System.out.println("Stop reported idle, live, unanswered and unknown sharing without changing any of them.");
    }

    private static byte[] fixture(Path root) throws IOException {
        var map = new MapStore(root);
        return archived(root, map, new Snapshot.Coverage(bounds(map)));
    }

    /** One quarter of an archive as the base, with the other corners and up to eight saved surface tiles as extras. */
    private static byte[] sparseFixture(Path root) throws IOException {
        var map = new MapStore(root);
        var all = bounds(map);
        if (all.width() < 2 || all.height() < 2) throw new IOException("Archive must be at least 2 by 2 tiles.");
        var base = new Snapshot.Scope(all.x(), all.z(), all.width() / 2, all.height() / 2);
        Path surfaces = root.resolve(MapLayer.SURFACE.folder);
        List<TilePos> extras = new ArrayList<>();
        int baseSurfaces = 0, extraSurfaces = 0;
        for (int i = 0; i < all.count(); i++) {
            var tile = all.tile(i);
            boolean dense = base.contains(tile);
            boolean surface = (dense || extraSurfaces < 8) && archivedSurface(surfaces, tile) != null;
            if (dense) {
                if (surface) baseSurfaces++;
                continue;
            }
            boolean corner = (tile.x() == all.x() || tile.x() == all.x() + all.width() - 1)
                    && (tile.z() == all.z() || tile.z() == all.z() + all.height() - 1);
            if (surface) extraSurfaces++;
            if (surface || corner) extras.add(tile);
        }
        if (baseSurfaces + extraSurfaces == 0) throw new IOException("Archive has no saved surface.");
        byte[] body = archived(root, map, new Snapshot.Coverage(base, extras));
        System.out.println("Exported PBEX v4: " + base + ", extras " + extras + ", surface tiles "
                + baseSurfaces + " in the base and " + extraSurfaces + " in the extras.");
        return body;
    }

    private static Snapshot.Scope bounds(MapStore map) throws IOException {
        var tiles = map.tiles(MapLayer.TERRAIN);
        if (tiles.isEmpty()) throw new IOException("Archive has no terrain tiles.");
        int x = Integer.MAX_VALUE, z = x, right = Integer.MIN_VALUE, bottom = right;
        for (var tile : tiles) {
            x = Math.min(x, tile.x()); z = Math.min(z, tile.z());
            right = Math.max(right, tile.x()); bottom = Math.max(bottom, tile.z());
        }
        return new Snapshot.Scope(x, z, right - x + 1, bottom - z + 1);
    }

    private static byte[] archived(Path root, MapStore map, Snapshot.Coverage coverage) throws IOException {
        var out = new Snapshot.Writer(coverage);
        for (int i = 0; i < coverage.count(); i++) {
            var tile = coverage.tile(i);
            var terrain = map.terrain(tile);
            String text = map.structureRows(tile);
            var land = text == null ? null : TileFile.read(text, tile);
            if (terrain == null || land == null) throw new IOException("Archive is missing usable rows or terrain for " + tile.file());
            out.tile(terrain, archivedSurface(root.resolve(MapLayer.SURFACE.folder), tile));
            var states = new ArrayList<Prediction.State>(land.candidates().size());
            if (!TileFile.pins(text, tile, (name, state, box) -> states.add(state))) throw new IOException("Invalid archived pins.");
            for (int j = 0; j < states.size(); j++) {
                var candidate = land.candidates().get(j);
                out.pin(i, candidate.structure(), states.get(j), candidate.saved(), candidate.gatekeeper(), candidate.layout().pieceBox());
            }
        }
        return out.finish(() -> false);
    }

    private static SurfaceFile.Tile archivedSurface(Path directory, TilePos tile) throws IOException {
        if (Files.notExists(directory, NOFOLLOW_LINKS)) return null;
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw new IOException("Invalid archive surface directory.");
        Path file = directory.resolve(tile.file());
        if (Files.notExists(file, NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException("Invalid archive surface tile.");
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            var surface = SurfaceFile.read(input.readNBytes(MapStore.MOST_TILE_BYTES + 1));
            if (surface == null) throw new IOException("Invalid archive surface for " + tile.file());
            return surface;
        }
    }

    private static void identity() throws Exception {
        Path state = Path.of(".pbmap-share").toAbsolutePath();
        var world = "a".repeat(64);
        java.security.PublicKey original;
        var before = new ShareClient.Link(ID, 2_592_000, 3600);
        var after = new ShareClient.Link(ID, 2_595_600, 7200);
        var other = new ShareClient.Link("0" + ID.substring(1), 2_595_600, 7200);
        var dense = new Snapshot.Coverage(new Snapshot.Scope(-8, -8, 16, 16));
        var full = dense.with(Snapshot.Selection.ofBlocks(-65536, -8192, 65535, -8192));
        var published = new ShareIdentity.Shared(0, dense);
        var legacy = new ShareIdentity.Shared(16, null);
        try (var identity = ShareIdentity.open(state)) {
            original = identity.key.getPublic();
            if (identity.shared(world, before) != null) throw new AssertionError();
            identity.bind(world, null, null, dense);
        }
        try (var identity = ShareIdentity.open(state)) {
            if (!original.equals(identity.key.getPublic()) || !published.equals(identity.shared(world, before)))
                throw new AssertionError("A first share must survive a lost reply.");
            identity.bind(world, before, published, full);
        }
        try (var identity = ShareIdentity.open(state)) {
            if (full.count() != 512 || !published.equals(identity.shared(world, before)))
                throw new AssertionError("A rejected upload must keep the published coverage.");
            if (!new ShareIdentity.Shared(0, full).equals(identity.shared(world, after)))
                throw new AssertionError("An accepted upload must survive a lost reply.");
            if (identity.shared("b".repeat(64), after) != null || identity.shared(world, other) != null)
                throw new AssertionError("Coverage must stay bound to its world and map.");
            identity.bind(world, after, new ShareIdentity.Shared(0, full), null);
        }
        try (var identity = ShareIdentity.open(state)) {
            if (!full.equals(identity.shared(world, after).coverage())) throw new AssertionError();
            Files.writeString(state.resolve("world"), world + ":16");
            if (!legacy.equals(identity.shared(world, before))) throw new AssertionError();
            identity.bind(world, before, legacy, dense);
            if (!legacy.equals(identity.shared(world, before)) || !published.equals(identity.shared(world, after)))
                throw new AssertionError("The first refresh of an older map must record its exact coverage.");
            Files.writeString(state.resolve("world"), world + ":0\n" + ID + " 3600\n0 0 1 1 0 0\n");
            expect(IllegalArgumentException.class, () -> identity.shared(world, before));
        }
        if (!ShareClient.validId(ID) || ShareClient.validId("F" + ID.substring(1))) throw new AssertionError();
        System.out.println("Shared coverage survived restarts, lost replies and rejected uploads.");
    }

    /** Every call reopens the saved identity, as a restarted server would. */
    private record Owner(Path state, URI api, String world) {
        boolean settle(Snapshot.Coverage coverage, ShareCommands.Pause pause) throws Exception {
            try (var identity = ShareIdentity.open(state)) {
                var client = new ShareClient(identity.key, api, TEST_SITE);
                var current = client.status(null);
                var prior = current == null ? null : identity.shared(world, current);
                return ShareCommands.settle(identity, client, world, current, prior, coverage, pause);
            }
        }

        void upload(Snapshot.Coverage coverage) throws Exception {
            publish(coverage, progress -> new byte[] {1}, () -> {}, new ArrayList<>());
        }

        void publish(Snapshot.Coverage coverage, ShareCommands.Capture capture, Runnable commit, List<Component> chat) throws Exception {
            try (var identity = ShareIdentity.open(state)) {
                var client = new ShareClient(identity.key, api, TEST_SITE);
                var current = client.status(null);
                var prior = current == null ? null : identity.shared(world, current);
                Consumer<ShareStage> console = stage -> { if (stage.logged()) chat.add(stage.line()); };
                byte[] body = capture.run(console);
                chat.add(ShareCommands.publish(identity, client, world, current, prior, coverage, body, commit, console));
            }
        }

        Component share(Snapshot.Coverage coverage, ShareCommands.Capture capture, ShareClient.Activation verify,
                        ShareCommands.Pause pause, Runnable commit, List<Component> chat, Consumer<ShareStage> progress) throws Exception {
            try (var identity = ShareIdentity.open(state)) {
                return ShareCommands.share(identity, new ShareClient(identity.key, api, TEST_SITE), world, coverage,
                        capture, verify, pause, commit, text -> chat.add(ShareCommands.started(text, false)), progress);
            }
        }

        Component existing() throws Exception {
            try (var identity = ShareIdentity.open(state)) {
                var client = new ShareClient(identity.key, api, TEST_SITE);
                var current = client.status(null);
                return ShareCommands.existing(identity.shared(world, current), client, current);
            }
        }

        Snapshot.Coverage published() throws Exception {
            try (var identity = ShareIdentity.open(state)) {
                return identity.shared(world, new ShareClient(identity.key, api, TEST_SITE).status(null)).coverage();
            }
        }
    }

    private static ShareClient.Link accepted(ShareClient.Link prior) {
        return prior == null ? new ShareClient.Link(ID, 2_592_000, 3600)
                : new ShareClient.Link(ID, prior.expiresAt() + 3600, prior.refreshAt() + 3600);
    }

    private static String json(ShareClient.Link link) {
        return link == null ? "{}" : "{\"id\":\"" + link.id() + "\",\"expiresAt\":" + link.expiresAt()
                + ",\"refreshAt\":" + link.refreshAt() + "}";
    }

    private static void firstShare() throws Exception {
        var events = new LinkedBlockingQueue<String>();
        var approved = new AtomicBoolean();
        var expired = new AtomicBoolean();
        var live = new AtomicReference<ShareClient.Link>();
        var uploaded = new AtomicReference<byte[]>();
        var arrived = new AtomicReference<Consumer<String>>(path -> {});
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                String path = exchange.getRequestURI().getPath();
                events.add(path);
                arrived.get().accept(path);
                String reply;
                if (path.equals("/v1/challenge")) {
                    reply = "{\"" + (approved.get() ? "nonce" : "activation") + "\":\"" + NONCE + "\"}";
                } else if (path.equals("/v1/activation/" + NONCE)) {
                    if (expired.get()) { exchange.sendResponseHeaders(404, -1); return; }
                    approved.set(true);
                    reply = "{\"active\":true,\"siteKey\":\"site\"}";
                } else {
                    if (path.equals("/v1/share")) {
                        uploaded.set(body);
                        live.updateAndGet(ShareWitness::accepted);
                    }
                    reply = json(live.get());
                }
                byte[] bytes = reply.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var api = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            Path state = Files.createTempDirectory(Path.of("."), "first-").toAbsolutePath().resolve("state");
            Path binding = state.resolve("world");
            var owner = new Owner(state, api, "1".repeat(64));
            var other = new Owner(state, api, "2".repeat(64));
            var area = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 1, 1));
            var elsewhere = new Snapshot.Coverage(new Snapshot.Scope(4, 4, 1, 1));
            byte[] snapshot = {1, 2, 3};
            var chat = new ArrayList<Component>();
            var stages = new ArrayList<ShareStage>();
            Consumer<ShareStage> progress = stages::add;
            ShareCommands.Capture capture = shown -> {
                events.add("capture");
                ShareCommands.steps(1, shown).accept(1);
                return snapshot;
            };
            ShareClient.Activation verify = url -> {
                if (!("activate=" + NONCE).equals(url.getFragment())) throw new AssertionError(url);
                events.add("verify");
            };
            ShareClient.Activation cancelled = url -> {
                verify.open(url);
                Thread.currentThread().interrupt();
            };
            ShareCommands.Pause never = () -> { throw new AssertionError("No earlier upload can still land."); };
            Runnable commit = () -> events.add("commit");

            expect(CancellationException.class, () -> owner.share(area, shown -> {
                events.add("capture");
                throw new CancellationException();
            }, verify, never, commit, chat, progress));
            happened(events, "capture");
            expect(InterruptedException.class, () -> owner.share(area, capture, cancelled, never, commit, chat, progress));
            happened(events, "capture", "/v1/challenge", "verify");
            expired.set(true);
            try {
                owner.share(area, capture, verify, never, commit, chat, progress);
                throw new AssertionError("An expired verification must end the request.");
            } catch (ShareClient.Failure failure) {
                if (failure.status != 404) throw failure;
            }
            happened(events, "capture", "/v1/challenge", "verify", "/v1/activation/" + NONCE);
            expired.set(false);
            approved.set(true);
            expect(CancellationException.class, () -> owner.share(area, capture, verify, never, () -> {
                events.add("commit");
                throw new CancellationException();
            }, chat, progress));
            happened(events, "capture", "/v1/challenge", "/v1/status", "/v1/challenge", "commit");
            if (live.get() != null || Files.exists(binding, NOFOLLOW_LINKS)
                    || !chat.stream().map(ShareWitness::line).toList().equals(Collections.nCopies(4, GENERATING + " " + CLICK)))
                throw new AssertionError("A cancelled first share must leave no map: " + chat);

            approved.set(false);
            chat.clear();
            stages.clear();
            var ready = owner.share(area, capture, verify, never, commit, chat, progress);
            happened(events, "capture", "/v1/challenge", "verify", "/v1/activation/" + NONCE, "/v1/challenge", "/v1/status",
                    "/v1/challenge", "commit", "/v1/share");
            linked(List.of(ready), "Your map is ready: ", owner, live.get());
            if (!Arrays.equals(uploaded.get(), snapshot) || !owner.published().equals(area)
                    || !chat.stream().map(ShareWitness::line).toList().equals(List.of(GENERATING + " " + CLICK))
                    || !stages.stream().filter(ShareStage::logged).map(stage -> line(stage.line())).toList().equals(List.of(
                            "Generating map [....................] 0% 0/1", "Generating map [||||||||||||||||||||] 100% 1/1", "Uploading…")))
                throw new AssertionError("The first share must upload its one capture and stay quiet: " + chat + stages);

            events.clear();
            chat.clear();
            stages.clear();
            var shared = live.get();
            linked(List.of(owner.share(area, capture, verify, never, commit, chat, progress)),
                    "This world already has a shared map: ", owner, shared);
            happened(events, "/v1/challenge", "/v1/status");
            unshared(other.share(elsewhere, capture, verify, never, commit, chat, progress));
            happened(events, "/v1/challenge", "/v1/status");
            if (!chat.isEmpty() || !stages.isEmpty() || !shared.equals(live.get()))
                throw new AssertionError("An existing map must be reported without generating or uploading: " + chat + stages);

            live.set(null);
            try (var identity = ShareIdentity.open(state)) { identity.bind(owner.world(), null, null, area); }
            linked(List.of(owner.share(area, shown -> {
                live.set(shared);
                return capture.run(shown);
            }, verify, never, commit, chat, progress)), "This world already has a shared map: ", owner, shared);
            happened(events, "/v1/challenge", "/v1/status", "capture", "/v1/challenge", "/v1/status");

            live.set(null);
            String bound = Files.readString(binding);
            unshared(other.share(elsewhere, shown -> {
                live.set(shared);
                return capture.run(shown);
            }, verify, never, commit, chat, progress));
            happened(events, "/v1/challenge", "/v1/status", "capture", "/v1/challenge", "/v1/status");

            live.set(null);
            expect(InterruptedException.class, () -> other.share(elsewhere, capture, verify, () -> {
                events.add("pause");
                throw new InterruptedException();
            }, commit, chat, progress));
            happened(events, "/v1/challenge", "/v1/status", "capture", "/v1/challenge", "/v1/status", "pause");
            approved.set(false);
            expect(InterruptedException.class, () -> other.share(elsewhere, capture, cancelled, never, commit, chat, progress));
            happened(events, "/v1/challenge", "capture", "/v1/challenge", "verify");
            if (live.get() != null || !Files.readString(binding).equals(bound))
                throw new AssertionError("Another world must not replace an upload that may still land.");
            progress(new Owner(state.resolveSibling("progress"), api, "3".repeat(64)), live, events, arrived);
        } finally { server.stop(0); }
        System.out.println("A first share captured once, then verified, then uploaded. Cancelled, expired and existing shares uploaded nothing.");
    }

    /** A real first share waits at each step while the operator clicks the link in the chat. */
    private static void progress(Owner owner, AtomicReference<ShareClient.Link> live, LinkedBlockingQueue<String> events,
                                 AtomicReference<Consumer<String>> arrived) throws Exception {
        var messages = new ArrayList<String>();
        var failures = new ArrayList<String>();
        var source = operator(messages, failures);
        var jobs = new ShareCommands();
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        jobs.register(dispatcher);
        String command = "pbmap progress";
        if (!answer(dispatcher, source, messages, command).equals(NO_REQUEST)) throw new AssertionError("Nothing is running yet.");

        var area = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 8, 8));
        var bystander = new UUID(3, 4);
        var chat = new ArrayList<Component>();
        var reached = new Semaphore(0);
        var resume = new Semaphore(0);
        Runnable hold = () -> { reached.release(); resume.acquireUninterruptibly(); };
        arrived.set(path -> { if (path.startsWith("/v1/activation/") || path.equals("/v1/share")) hold.run(); });
        var worker = new AtomicReference<Thread>();
        var reply = new CompletableFuture<Component>();
        if (!jobs.submit(ShareCommands.Action.SHARE, null, job -> {
            worker.set(job);
            hold.run();
            try {
                reply.complete(owner.share(area, shown -> {
                    var step = ShareCommands.steps(area.count(), shown);
                    hold.run();
                    for (int i = 1; i <= area.count(); i++) {
                        step.accept(i);
                        if (i == 26) hold.run();
                    }
                    return new byte[] {1};
                }, url -> {}, () -> { throw new AssertionError("No earlier upload can still land."); }, () -> {}, chat, job::enter));
            } catch (Exception | AssertionError failure) { reply.completeExceptionally(failure); }
        })) throw new AssertionError("Checking progress must not hold up a request.");

        for (String stage : List.of("Checking the shared map…", "Generating map [....................] 0% 0/64",
                "Generating map [||||||||............] 40% 26/64", "Waiting for you to verify the upload.", "Uploading…")) {
            if (!reached.tryAcquire(10, TimeUnit.SECONDS)) throw new AssertionError("Never reached: " + stage + " " + reply);
            if (!chat.isEmpty()) command = clicked(chat.getFirst(), GENERATING);
            String answer = answer(dispatcher, source, messages, command);
            if (!answer.equals(stage)) throw new AssertionError("Expected " + stage + " but saw " + answer);
            if (!line(jobs.report(bystander)).equals(NO_REQUEST)) throw new AssertionError("Another operator saw: " + stage);
            resume.release();
        }
        linked(List.of(reply.get(10, TimeUnit.SECONDS)), "Your map is ready: ", owner, live.get());
        if (!worker.get().join(Duration.ofSeconds(10)) || !answer(dispatcher, source, messages, command).equals(NO_REQUEST))
            throw new AssertionError("An old link must not report a finished request.");
        if (chat.size() != 1 || !failures.isEmpty()) throw new AssertionError("Progress must stay out of the chat until asked: " + chat + failures);
        happened(events, "/v1/challenge", "/v1/activation/" + NONCE, "/v1/challenge", "/v1/status", "/v1/challenge", "/v1/share");
        if (!line(ShareCommands.started(GENERATING, true)).equals(GENERATING))
            throw new AssertionError("The console cannot click, so its line must not offer a link.");
        System.out.println("One link in the chat reported each step of a first share to its operator only, and nothing after it finished.");
    }

    /** The command that the game client sends for a click. It refuses a value without the slash. */
    private static String clicked(Component line, String text) {
        var links = line.getSiblings().stream().filter(part -> part.getStyle().getClickEvent() != null).toList();
        if (!line(line).equals(text + " " + CLICK) || line.getStyle().getClickEvent() != null || links.size() != 1)
            throw new AssertionError(line);
        var link = links.getFirst();
        var click = link.getStyle().getClickEvent();
        if (!link.getString().equals(CLICK) || !link.getStyle().isUnderlined() || click.getAction() != ClickEvent.Action.RUN_COMMAND
                || !click.getValue().startsWith("/")) throw new AssertionError(link);
        return click.getValue().substring(1);
    }

    private static void happened(LinkedBlockingQueue<String> events, String... expected) {
        var seen = List.copyOf(events);
        if (!seen.equals(List.of(expected))) throw new AssertionError("Expected " + List.of(expected) + " but saw " + seen);
        events.clear();
    }

    private static void unshared(Component reply) {
        if (!line(reply).equals("This installation already shares another world. Run /pbmap revoke first.")
                || !reply.getSiblings().isEmpty() || reply.getStyle().getClickEvent() != null)
            throw new AssertionError("Another world's link must stay private: " + reply);
    }

    private static void unanswered() throws Exception {
        final int accept = 200, interrupt = 0;
        var live = new AtomicReference<ShareClient.Link>();
        var mode = new AtomicInteger(accept);
        var dropped = new Semaphore(0);
        var worker = Thread.currentThread();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/v1/share") || path.startsWith("/v1/update/")) {
                    if (mode.get() == interrupt) {
                        worker.interrupt();
                        dropped.acquireUninterruptibly();
                        return;
                    }
                    if (mode.get() != accept) { exchange.sendResponseHeaders(mode.get(), -1); return; }
                    live.updateAndGet(ShareWitness::accepted);
                }
                String reply = path.equals("/v1/challenge") ? "{\"nonce\":\"" + NONCE + "\"}" : json(live.get());
                byte[] bytes = reply.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var api = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            Path state = Files.createTempDirectory(Path.of("."), "unanswered-").toAbsolutePath().resolve("state");
            var owner = new Owner(state, api, "c".repeat(64));
            var base = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 1, 1));
            var east = base.with(Snapshot.Selection.ofBlocks(512, 0, 512, 0));
            var south = base.with(Snapshot.Selection.ofBlocks(0, 512, 0, 512));
            var both = east.with(Snapshot.Selection.ofBlocks(0, 512, 0, 512));
            var waits = new AtomicInteger();
            ShareCommands.Pause never = () -> { throw new AssertionError("No other upload can still land."); };
            ShareCommands.Pause lost = waits::incrementAndGet;
            ShareCommands.Pause lands = () -> { waits.incrementAndGet(); live.updateAndGet(ShareWitness::accepted); };
            Attempt interrupted = () -> {
                mode.set(interrupt);
                try { owner.upload(east); }
                finally { dropped.release(); }
            };

            expect(InterruptedException.class, () -> {
                mode.set(interrupt);
                try { owner.upload(base); }
                finally { dropped.release(); }
            });
            if (owner.settle(east, lands) || waits.get() != 1 || !owner.published().equals(base))
                throw new AssertionError("A late first share must keep its own coverage.");

            expect(InterruptedException.class, interrupted);
            if (!owner.published().equals(base) || !owner.settle(east, never))
                throw new AssertionError("The same area can be retried at once.");
            if (owner.settle(south, lands) || waits.get() != 2 || !owner.published().equals(east))
                throw new AssertionError("A late upload must not be recorded as a different selection.");

            mode.set(503);
            expect(ShareClient.Failure.class, () -> owner.upload(both));
            if (!owner.settle(south, lost) || waits.get() != 3 || !owner.settle(base, never) || !owner.published().equals(east))
                throw new AssertionError("An upload that never landed must release the map after one wait.");

            mode.set(409);
            expect(ShareClient.Failure.class, () -> owner.upload(both));
            if (!owner.settle(south, never) || !owner.published().equals(east))
                throw new AssertionError("A refused upload needs no wait.");

            mode.set(503);
            expect(ShareClient.Failure.class, () -> owner.upload(both));
            mode.set(429);
            expect(ShareClient.Failure.class, () -> owner.upload(both));
            if (owner.settle(south, lands) || waits.get() != 4 || !owner.published().equals(both))
                throw new AssertionError("A refused retry must not discard the first attempt.");

            mode.set(accept);
            owner.upload(south);
            if (!owner.settle(base, never) || !owner.published().equals(south)) throw new AssertionError();

            live.set(null);
            expect(InterruptedException.class, interrupted);
            var other = new Owner(state, api, "d".repeat(64));
            if (!other.settle(east, lost) || waits.get() != 5 || !other.settle(east, never))
                throw new AssertionError("A first share from another world must be settled first.");
            mode.set(accept);
            chat(new Owner(state.resolveSibling("chat"), api, "e".repeat(64)), live, mode);
        } finally { server.stop(0); }
        System.out.println("Unanswered uploads kept their own coverage across restarts, and refused uploads did not block the next.");
    }

    private record Shown(int tiles, int lines, String example) {}

    private static void chat(Owner owner, AtomicReference<ShareClient.Link> live, AtomicInteger mode) throws Exception {
        var base = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 1, 1));
        var chat = new ArrayList<Component>();
        for (var shown : List.of(
                new Shown(1, 2, "Generating map [||||||||||||||||||||] 100% 1/1"),
                new Shown(4, 5, "Generating map [|||||...............] 25% 1/4"),
                new Shown(23, 11, "Generating map [||..................] 13% 3/23"),
                new Shown(64, 11, "Generating map [||||||||............] 40% 26/64"),
                new Shown(512, 21, "Generating map [|...................] 5% 26/512"))) {
            int total = shown.tiles();
            var coverage = base.with(Snapshot.Selection.ofBlocks(0, 0, total * TilePos.BLOCKS - 1, 0));
            live.set(null);
            chat.clear();
            owner.publish(coverage, progress -> {
                var step = ShareCommands.steps(total, progress);
                for (int i = 1; i <= total; i++) step.accept(i);
                return new byte[] {1};
            }, () -> {}, chat);
            var text = chat.stream().map(ShareWitness::line).toList();
            var bar = chat.getFirst().getSiblings();
            if (!TextColor.fromRgb(0x55FF55).equals(bar.get(0).getStyle().getColor())
                    || !TextColor.fromRgb(0xAAAAAA).equals(bar.get(1).getStyle().getColor())) throw new AssertionError(bar);
            var lines = text.subList(0, text.size() - 2);
            if (lines.size() != shown.lines() || lines.stream().distinct().count() != lines.size()
                    || !lines.getFirst().equals("Generating map [....................] 0% 0/" + total)
                    || !lines.getLast().equals("Generating map [||||||||||||||||||||] 100% " + total + "/" + total)
                    || !lines.contains(shown.example()) || !text.get(lines.size()).equals("Uploading…")) throw new AssertionError(text);
            linked(chat, "Your map is ready: ", owner, live.get());
            var every = new ArrayList<ShareStage>();
            var step = ShareCommands.steps(total, every::add);
            for (int i = 1; i <= total; i++) step.accept(i);
            if (every.size() != total + 1 || !line(every.getLast().line()).equals(lines.getLast()))
                throw new AssertionError("Progress on demand must follow every tile: " + every.size());
            System.out.println(shown.example());
        }
        chat.clear();
        owner.publish(base, progress -> new byte[] {1}, () -> {}, chat);
        linked(chat, "Your map is updated: ", owner, live.get());
        chat.forEach(line -> System.out.println(line.getString()));

        var current = live.get();
        chat.clear();
        chat.add(owner.existing());
        linked(chat, "This world already has a shared map: ", owner, current);
        unshared(new Owner(owner.state(), owner.api(), "f".repeat(64)).existing());
        if (!current.equals(live.get())) throw new AssertionError("Looking up a shared map must not change it.");

        live.set(null);
        chat.clear();
        expect(CancellationException.class, () -> owner.publish(base, progress -> {
            ShareCommands.steps(1, progress);
            throw new CancellationException();
        }, () -> {}, chat));
        if (chat.size() != 1 || !chat.getFirst().getString().endsWith(" 0% 0/1")) throw new AssertionError(chat);
        expect(CancellationException.class, () -> owner.publish(base, progress -> new byte[] {1},
                () -> { throw new CancellationException(); }, chat));
        mode.set(503);
        expect(ShareClient.Failure.class, () -> owner.publish(base, progress -> new byte[] {1}, () -> {}, chat));
        if (live.get() != null || chat.stream().anyMatch(line -> line.getString().contains("Your map")))
            throw new AssertionError("A stopped or failed upload must not announce a map.");
        System.out.println("Progress stayed short and truthful, and only an accepted upload announced its link.");
    }

    private static void linked(List<Component> chat, String label, Owner owner, ShareClient.Link link) {
        String url = new ShareClient(null, owner.api(), TEST_SITE).view(link).toString();
        var last = chat.getLast();
        var click = last.getSiblings().getFirst().getStyle().getClickEvent();
        if (!line(last).equals(label + url) || last.getStyle().getClickEvent() != null || click == null || click.getAction() != ClickEvent.Action.OPEN_URL
                || !click.getValue().equals(url)) throw new AssertionError(last);
    }

    private static void areas() throws Exception {
        var base = new Snapshot.Scope(-2, -2, 2, 2);
        var selection = Snapshot.Selection.ofBlocks(1023, 0, -1, -1);
        var coverage = new Snapshot.Coverage(base).with(selection);
        var expected = List.of(new TilePos(0, -1), new TilePos(1, -1), new TilePos(-1, 0), new TilePos(0, 0), new TilePos(1, 0));
        if (!coverage.base().equals(base) || !coverage.extras().equals(expected) || !coverage.with(selection).equals(coverage))
            throw new AssertionError("Selections must add each missing tile once and keep the base.");
        var far = coverage.with(Snapshot.Selection.ofBlocks(-29_999_616, 29_999_615, -29_999_616, 29_999_615));
        if (far.count() != 10 || !far.tile(9).equals(new TilePos(-58593, 58592)) || !far.extras().containsAll(expected))
            throw new AssertionError();
        if (!coverage.covers(-64, -64, -1, -1) || !coverage.covers(-1, -1, 0, 0)
                || coverage.covers(-1, -33, 0, -33) || coverage.covers(-33, 0, -32, 0) || coverage.covers(-64, -64, 63, 31)
                || far.covers(0, 0, 64, 0)) throw new AssertionError("Holes in the coverage are not known land.");

        var prior = new ShareIdentity.Shared(0, coverage);
        var refresh = new ShareCommands.Request(ShareCommands.Action.UPDATE, 0);
        var resize = new ShareCommands.Request(ShareCommands.Action.UPDATE, 4);
        var add = new ShareCommands.Request(ShareCommands.Action.GENERATE, 0, selection);
        var legacy = new ShareIdentity.Shared(8, null);
        if (!ShareCommands.coverage(refresh, prior, 90_000, 90_000).equals(coverage)
                || !ShareCommands.coverage(add, new ShareIdentity.Shared(0, new Snapshot.Coverage(base)), 90_000, 90_000).equals(coverage)
                || !ShareCommands.coverage(resize, prior, 0, 0).equals(new Snapshot.Coverage(new Snapshot.Scope(-2, -2, 4, 4)))
                || !ShareCommands.coverage(refresh, legacy, 0, 0).equals(new Snapshot.Coverage(new Snapshot.Scope(-4, -4, 8, 8)))
                || ShareCommands.coverage(add, legacy, 0, 0) != null) throw new AssertionError("Only a resize may reset coverage.");

        var row = Snapshot.Selection.ofBlocks(8192, 0, 139_263, 0);
        var full = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 16, 16)).with(row);
        if (full.count() != 512 || !full.with(row).equals(full)) throw new AssertionError();
        expect(Snapshot.TooLarge.class, () -> full.with(Snapshot.Selection.ofBlocks(-1, 0, -1, 0)));
        for (var extras : List.of(List.of(new TilePos(-1, -1)), List.of(new TilePos(1, 0), new TilePos(0, 0)),
                List.of(new TilePos(0, 0), new TilePos(0, 0)), List.of(new TilePos(58593, 0)))) {
            expect(IllegalArgumentException.class, () -> new Snapshot.Coverage(base, extras));
        }

        var sparse = new Snapshot.Coverage(new Snapshot.Scope(-1, -1, 1, 1), List.of(new TilePos(1, -1), new TilePos(-1, 1)));
        var out = new Snapshot.Writer(sparse);
        var surface = surface(true);
        for (int i = 0; i < sparse.count(); i++) out.tile(terrain(sparse.tile(i)), i == 2 ? surface : null);
        out.pin(1, "mod:a", POSSIBLE, false, 0, point(600, -3));
        out.pin(2, "mod:a", SURE, true, 0, point(-2, 600));
        var body = header(out.finish(() -> false), sparse, "mod:a");
        section(body, sparse.tile(0), null, 0, 0);
        section(body, sparse.tile(1), null, 1, 0);
        pin(body, 600, -3, 0);
        section(body, sparse.tile(2), surface, 1, 1);
        pin(body, -2, 600, 1);
        if (body.getShort() != 0) throw new AssertionError();
        padding(body);
        if (body.hasRemaining()) throw new AssertionError();
        System.out.println("Checked selection bounds, exact unions, holes, tile limits and PBEX v4 order.");
    }

    private static void gatekeepers() throws Exception {
        String portal = "eternal_starlight:portal_ruins_common";
        var one = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 1, 1));
        var tile = one.tile(0);
        var out = new Snapshot.Writer(one);
        out.tile(terrain(tile), null);
        for (Attempt refused : List.<Attempt>of(() -> out.pin(0, "mod:a", SURE, true, 4, point(1, 1)),
                () -> out.pin(0, portal, SURE, false, 4, point(1, 1)), () -> out.pin(0, portal, POSSIBLE, false, 4, point(1, 1)),
                () -> out.pin(0, portal, SURE, true, 19, point(1, 1)), () -> out.pin(0, portal, SURE, true, -1, point(1, 1)))) {
            expect(IOException.class, refused);
        }
        out.pin(0, portal, SURE, true, 4, point(5000, 1));
        out.pin(0, portal, SURE, true, 0, point(1, 1));
        var plain = header(3, out.finish(() -> false), one, portal);
        section(plain, tile, null, 1, 1);
        pin(plain, 1, 1, 1);
        if (plain.getShort() != 0) throw new AssertionError();
        padding(plain);
        if (plain.hasRemaining()) throw new AssertionError("A name on a pin outside the share must not change its version.");

        out.pin(0, "mod:a", SURE, false, 0, point(2, 2));
        out.pin(0, portal, SURE, true, 4, point(58, 29));
        var named = header(5, out.finish(() -> false), one, "eternal_starlight:portal_ruins_common", "mod:a");
        section(named, tile, null, 3, 2);
        pin(named, 1, 1, 1);
        pin(named, 2, 2, 3);
        pin(named, 58, 29, 1);
        if (named.getShort() != 0 || named.getShort() != (4 << 11 | 2)) throw new AssertionError("Names sit above the saved pin's index.");
        padding(named);
        if (named.hasRemaining()) throw new AssertionError();

        var sparse = new Snapshot.Coverage(one.base(), List.of(new TilePos(2, 0)));
        var last = new Snapshot.Writer(sparse);
        for (int i = 0; i < sparse.count(); i++) last.tile(terrain(sparse.tile(i)), null);
        for (int i = 0; i < 2047; i++) last.pin(1, portal, SURE, false, 0, point(1024, 0));
        last.pin(1, portal, SURE, true, 18, point(1024, 0));
        var body = header(5, last.finish(() -> false), sparse, portal);
        section(body, sparse.tile(0), null, 0, 0);
        section(body, sparse.tile(1), null, 2048, 1);
        for (int i = 0; i < 2048; i++) pin(body, 1024, 0, 1);
        if (Short.toUnsignedInt(body.getShort()) != (18 << 11 | 2047)) throw new AssertionError();
        padding(body);
        if (body.hasRemaining()) throw new AssertionError();
        System.out.println("Checked PBEX v5 Gatekeepers, with and without extra tiles.");
    }

    private static byte[] edges() throws Exception {
        if (!Snapshot.Scope.around(-1, 0, 1).equals(new Snapshot.Scope(-1, 0, 1, 1))
                || Snapshot.Scope.around(-30_000_000, 30_000_000, 16).x() != -58593
                || Snapshot.Scope.around(-30_000_000, 30_000_000, 16).z() != 58577) throw new AssertionError();
        expect(IllegalArgumentException.class, () -> new Snapshot.Scope(-58594, 0, 1, 1));
        expect(IllegalArgumentException.class, () -> new Snapshot.Scope(58592, 0, 2, 1));
        var scope = new Snapshot.Coverage(new Snapshot.Scope(-1, -1, 2, 2));
        var out = new Snapshot.Writer(scope);
        expect(IOException.class, () -> out.finish(() -> false));
        var full = surface(false);
        var partial = surface(true);
        for (int i = 0; i < scope.count(); i++) {
            out.tile(terrain(scope.tile(i)), i == 0 ? full : i == 1 ? partial : null);
        }
        var box = new BoundingBox(-4, 0, -5, -1, 4, -2);
        out.pin(0, "mod:absent", EMPTY, true, 0, box);
        out.pin(0, "mod:z", SURE, false, 0, box);
        out.pin(0, "mod:a", SURE, true, 0, box);
        out.pin(0, "mod:a", POSSIBLE, false, 0, box);
        out.pin(0, "mod:z", SURE, true, 0, box);
        out.pin(0, "mod:too_far", SURE, true, 0, point(1793, -3));
        out.pin(0, "mod:at_edge", SURE, false, 0, point(1792, -3));
        out.pin(1, "mod:a", SURE, true, 0, box);
        expect(IOException.class, () -> out.pin(0, "mod:a", POSSIBLE, true, 0, box));
        expect(IOException.class, () -> out.pin(0, "wrong name", SURE, false, 0, box));
        var checks = new AtomicInteger();
        expect(CancellationException.class, () -> out.finish(() -> checks.incrementAndGet() == 3));

        byte[] bytes = out.finish(() -> false);
        var body = header(bytes, scope, "mod:a", "mod:at_edge", "mod:z");
        section(body, scope.tile(0), full, 5, 2);
        pin(body, -2, -3, 5);
        pin(body, -2, -3, 1);
        pin(body, -2, -3, 0);
        pin(body, -2, -3, 5);
        pin(body, 1792, -3, 3);
        if (body.getShort() != 1 || body.getShort() != 3) throw new AssertionError("Saved pins are a sorted, zero-based subset.");
        section(body, scope.tile(1), partial, 1, 1);
        pin(body, -2, -3, 1);
        if (body.getShort() != 0) throw new AssertionError();
        padding(body);
        section(body, scope.tile(2), null, 0, 0);
        section(body, scope.tile(3), null, 0, 0);
        if (body.hasRemaining()) throw new AssertionError("The upload must not have a biome appendix.");

        var malformed = new Snapshot.Writer(scope);
        var invalid = new SurfaceFile.Tile(full.colours(), new byte[SurfaceFile.PIXELS]);
        expect(IOException.class, () -> malformed.tile(terrain(scope.tile(0)), invalid));
        expect(IOException.class, () -> malformed.tile(terrain(scope.tile(1)), null));
        System.out.println("Checked PBEX v3 ordering, zero padding, pin states, negative bounds, and full, partial and absent surface.");
        return bytes;
    }

    private static void archive() throws Exception {
        var scope = new Snapshot.Coverage(new Snapshot.Scope(-1, -1, 1, 1));
        var tile = scope.tile(0);
        Path root = Files.createTempDirectory(Path.of("."), "capture-");
        var map = new MapStore(root);
        var savedBox = point(-2, -3);
        var guessedBox = point(-2, -18);
        var saved = new Prediction(-1, -1, "mod:a", new Layout(savedBox, savedBox, 1, 1), -1, true, false, false, false, false, 0);
        var guessed = new Prediction(-1, -2, "mod:a", new Layout(guessedBox, guessedBox, 1, 1), -1, false, false, false, false, false, 0);
        var decided = new BitSet();
        decided.set(TilePos.slot(-1, -1));
        decided.set(TilePos.slot(-2, -2));
        Path structures = Files.createDirectory(root.resolve(MapLayer.STRUCTURES.folder));
        Files.writeString(structures.resolve(tile.file()), TileFile.text(decided, List.of(guessed, saved)));
        Files.createDirectory(root.resolve(MapLayer.TERRAIN.folder));
        map.writeTerrain(terrain(tile));
        Files.createDirectory(root.resolve(MapLayer.SURFACE.folder));
        var surface = surface(true);
        map.writeSurface(tile, surface);
        var body = header(fixture(root), scope, "mod:a");
        section(body, tile, surface, 2, 1);
        pin(body, -2, -18, 1);
        pin(body, -2, -3, 1);
        if (body.getShort() != 1) throw new AssertionError("A predicted sure pin is not a saved pin.");
        padding(body);
        if (body.hasRemaining()) throw new AssertionError();
        System.out.println("Archive export preserved the original structure verdicts and saved bitmap.");
    }

    private static void limits() throws Exception {
        var one = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 1, 1));
        var tileLimit = new Snapshot.Writer(one);
        tileLimit.tile(terrain(one.tile(0)), null);
        for (int i = 0; i < 2048; i++) tileLimit.pin(0, BIOME, SURE, false, 0, point(0, 0));
        expect(Snapshot.TooLarge.class, () -> tileLimit.pin(0, BIOME, SURE, false, 0, point(0, 0)));

        var scope = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 16, 3));
        var names = new Snapshot.Writer(scope);
        var pins = new Snapshot.Writer(scope);
        for (int i = 0; i < scope.count(); i++) {
            var tile = scope.tile(i);
            var box = point(tile.x() * 512, tile.z() * 512);
            var terrain = terrain(tile);
            names.tile(terrain, null);
            pins.tile(terrain, null);
            if (i < 4) {
                for (int j = 0; j < 2048; j++) {
                    int index = i * 2048 + j;
                    names.pin(i, index == 0 ? BIOME : "mod:pin_" + index, SURE, false, 0, box);
                }
            }
            if (i < 32) for (int j = 0; j < 2048; j++) pins.pin(i, BIOME, SURE, false, 0, box);
        }
        expect(Snapshot.TooLarge.class, () -> names.pin(4, "mod:one_more", SURE, false, 0, point(2048, 0)));
        expect(Snapshot.TooLarge.class, () -> pins.pin(32, BIOME, SURE, false, 0, point(0, 1024)));
        var max = new Snapshot.Coverage(new Snapshot.Scope(0, 0, 16, 16));
        var large = new Snapshot.Writer(max);
        var random = new Random(107);
        var pixels = new byte[SurfaceFile.PIXELS];
        for (int i = 0; i < pixels.length; i++) pixels[i] = (byte)(4 + random.nextInt(252));
        List<SurfaceFile.Colour> colours = new ArrayList<>();
        for (int i = 0; i < 63; i++) colours.add(new SurfaceFile.Colour(0, 0x827000 + i));
        var noisySurface = new SurfaceFile.Tile(colours, pixels);
        var terrain = terrain(max.tile(0));
        for (int i = 0; i < terrain.floor().length; i++) terrain.floor()[i] = (short)random.nextInt(14000);
        expect(Snapshot.TooLarge.class, () -> {
            for (int i = 0; i < max.count(); i++) {
                var tile = max.tile(i);
                large.tile(new TerrainTile(tile.x(), tile.z(), 64, -64, terrain.floor(), terrain.biome(), terrain.biomes()), noisySurface);
            }
        });
        System.out.println("Tile, snapshot, palette and 16 MiB limits stopped further accumulation.");
    }

    static TerrainTile terrain(TilePos pos) {
        var floor = new short[TerrainSampler.HEIGHT_SIZE * TerrainSampler.HEIGHT_SIZE];
        Arrays.fill(floor, (short)61);
        return new TerrainTile(pos.x(), pos.z(), 64, -64, floor, new short[TerrainSampler.SIZE * TerrainSampler.SIZE],
                List.of(new BiomeColours.Entry(BIOME, 0x91BD59, 0x3F76E4)));
    }

    private static SurfaceFile.Tile surface(boolean partial) {
        var pixels = new byte[SurfaceFile.PIXELS];
        Arrays.fill(pixels, 0, partial ? SurfaceFile.PIXELS / 2 : SurfaceFile.PIXELS, (byte)5);
        return new SurfaceFile.Tile(List.of(new SurfaceFile.Colour(0, 0x777777)), pixels);
    }

    private static BoundingBox point(int x, int z) { return new BoundingBox(x, 0, z, x, 1, z); }

    private static ByteBuffer header(byte[] bytes, Snapshot.Coverage coverage, String... names) {
        return header(coverage.extras().isEmpty() ? 3 : 4, bytes, coverage, names);
    }

    private static ByteBuffer header(int version, byte[] bytes, Snapshot.Coverage coverage, String... names) {
        var body = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        var base = coverage.base();
        var extras = coverage.extras();
        if (body.getInt() != 0x58454250 || body.getShort() != version || body.getShort() != names.length
                || body.getInt() != base.x() || body.getInt() != base.z()
                || body.getShort() != base.width() || body.getShort() != base.height()) throw new AssertionError("Invalid PBEX header.");
        if (version != 3) {
            if (body.getShort() != extras.size() || body.getShort() != 0) throw new AssertionError("Invalid extra tile count.");
            for (var tile : extras) {
                if (body.getInt() != tile.x() || body.getInt() != tile.z()) throw new AssertionError("Extra tiles must keep row order.");
            }
        }
        for (String name : names) {
            byte[] encoded = new byte[Byte.toUnsignedInt(body.get())];
            body.get(encoded);
            if (!new String(encoded, UTF_8).equals(name)) throw new AssertionError("Structure names must be sorted and used.");
        }
        padding(body);
        return body;
    }

    private static void section(ByteBuffer body, TilePos tile, SurfaceFile.Tile surface, int pins, int saved) {
        byte[] terrain = new byte[body.getInt()], colours = new byte[body.getInt()];
        if (body.getShort() != pins || body.getShort() != saved) throw new AssertionError("Invalid tile section.");
        body.get(terrain).get(colours);
        if (TerrainFile.read(terrain, tile) == null) throw new AssertionError("Missing PBTR payload.");
        if (surface == null) {
            if (colours.length != 0) throw new AssertionError("Missing surface must have length zero.");
        } else {
            var decoded = SurfaceFile.read(colours);
            if (decoded == null || !decoded.colours().equals(surface.colours()) || !Arrays.equals(decoded.pixels(), surface.pixels()))
                throw new AssertionError("Saved surface differs from source.");
        }
        padding(body);
    }

    private static void pin(ByteBuffer body, int x, int z, int code) {
        if (body.getInt() != x || body.getInt() != z || body.getInt() != code) throw new AssertionError("Incorrect pin coordinates or code.");
    }

    private static void padding(ByteBuffer body) {
        while (body.position() % 4 != 0) if (body.get() != 0) throw new AssertionError("Nonzero alignment byte.");
    }

    @FunctionalInterface private interface Attempt { void run() throws Exception; }

    private static void expect(Class<? extends Exception> kind, Attempt attempt) throws Exception {
        try { attempt.run(); }
        catch (Exception failure) {
            if (kind.isInstance(failure)) return;
            throw failure;
        }
        throw new AssertionError("Expected " + kind.getSimpleName());
    }
}
