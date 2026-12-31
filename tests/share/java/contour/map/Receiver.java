package contour.map;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A loopback receiver. It serves one signed request at a time and fails the witness on any path outside the contract. */
final class Receiver implements AutoCloseable {
    static final String NONCE = "A".repeat(43);
    static final String CHALLENGE = "/v1/challenge", STATUS = "/v1/status", SHARE = "/v1/share", REVOKE = "/v1/revoke";
    private static final Set<String> PATHS = Set.of(CHALLENGE, STATUS, SHARE, REVOKE);
    final LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
    final Map<String, ShareClient.Upload> maps = new ConcurrentHashMap<>();
    /** Called before the receiver acts on a request. */
    volatile Consumer<String> arrived = path -> {};
    /** HTTP status for each upload and revoke, or DROP to close the connection. */
    volatile int answer = 200;
    /** How many of the next requests something in front of the receiver answers with 404. */
    final AtomicInteger missing = new AtomicInteger();
    /** Each upload moves this on, so an accepted upload never looks like the one before it. */
    volatile long refreshAt = 3600;
    volatile boolean held;
    volatile byte[] uploaded;
    volatile String claimed, unexpected;
    private volatile String id;
    private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    final URI api = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    static final int DROP = 0;

    Receiver() throws IOException {
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                String path = exchange.getRequestURI().toString();
                events.add(path);
                if (!PATHS.contains(path) || !exchange.getRequestMethod().equals("POST")) unexpected = exchange.getRequestMethod() + " " + path;
                int verdict = answer, code = 200;
                arrived.accept(path);
                String reply = "{}";
                if (missing.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                switch (path) {
                    case CHALLENGE -> {
                        String key = JsonParser.parseString(new String(body, UTF_8)).getAsJsonObject().get("key").getAsString();
                        id = ShareIdentity.mapId(Base64.getUrlDecoder().decode(key));
                        reply = "{\"nonce\":\"" + NONCE + "\"}";
                    }
                    case SHARE -> {
                        if (verdict == DROP) return;
                        code = verdict;
                        if (code == 200) {
                            uploaded = body;
                            land(id);
                            reply = json();
                        }
                    }
                    case REVOKE -> {
                        if (verdict == DROP) return;
                        code = verdict;
                        if (code == 200 && maps.remove(id) == null) code = 404;
                    }
                    case STATUS -> reply = json();
                    default -> code = 404;
                }
                byte[] bytes = reply.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(code, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    ShareClient.Upload land(String map) {
        var upload = new ShareClient.Upload(refreshAt++, held);
        maps.put(map, upload);
        return upload;
    }

    private String json() {
        var upload = maps.get(id);
        return upload == null ? "{}" : "{\"id\":\"" + (claimed == null ? id : claimed) + "\",\"expiresAt\":"
                + (upload.refreshAt() + 2_588_400) + ",\"refreshAt\":" + upload.refreshAt() + ",\"held\":" + upload.held() + "}";
    }

    void happened(String... expected) {
        var seen = List.copyOf(events);
        if (!seen.equals(List.of(expected))) throw new AssertionError("Expected " + List.of(expected) + " but saw " + seen);
        events.clear();
    }

    @Override public void close() {
        server.stop(0);
        if (unexpected != null) throw new AssertionError("The mod must not send " + unexpected);
    }
}
