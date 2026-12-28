package pbmap.map;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

final class ShareClient {
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]");
    private static final Base64.Encoder URL64 = Base64.getUrlEncoder().withoutPadding();
    private static final HttpClient HTTP = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final byte[] EMPTY = {};
    private static final String JSON = "application/json", BINARY = "application/octet-stream";
    private static final long REQUEST_NS = TimeUnit.SECONDS.toNanos(25);
    static final int ACTIVATION_MINUTES = 30;
    private final URI api, site;
    private final KeyPair identity;

    ShareClient(KeyPair identity) {
        this(identity, URI.create("https://maps.porterbayou.com"), URI.create("https://porterbayou.com"));
    }

    ShareClient(KeyPair identity, URI api, URI site) {
        this.identity = identity;
        this.api = api;
        this.site = site;
    }

    @FunctionalInterface interface Activation { void open(URI link) throws IOException; }
    record Link(String id, long expiresAt, long refreshAt) {}

    static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;
        Failure(int status) { this.status = status; }
    }

    static boolean validId(String id) { return ID.matcher(id).matches(); }
    URI view(Link link) { return site.resolve("/atm-map?id=" + link.id()); }

    Link status(Activation activation) throws IOException, InterruptedException, GeneralSecurityException {
        JsonObject json = signed("/v1/status", EMPTY, JSON, activation, null);
        return json.size() == 0 ? null : link(json);
    }

    Link publish(String id, byte[] body, Runnable beforeSend) throws IOException, InterruptedException, GeneralSecurityException {
        Link result = link(signed(id == null ? "/v1/share" : "/v1/update/" + id, body, BINARY, null, beforeSend));
        if (id != null && !id.equals(result.id())) throw new IOException();
        return result;
    }

    void revoke(String id, Runnable beforeSend) throws IOException, InterruptedException, GeneralSecurityException {
        if (signed("/v1/revoke/" + id, EMPTY, JSON, null, beforeSend).size() != 0) throw new IOException();
    }

    private JsonObject signed(String path, byte[] body, String contentType, Activation activation, Runnable beforeSend)
            throws IOException, InterruptedException, GeneralSecurityException {
        String nonce = nonce(activation);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(identity.getPrivate());
        signer.update(("PBMap/1\n" + path + "\n" + nonce + "\n" + Stamp.sha256(body)).getBytes(StandardCharsets.UTF_8));
        var signed = HttpRequest.newBuilder(api.resolve(path))
                .header("X-PBMap-Nonce", nonce).header("X-PBMap-Signature", URL64.encodeToString(signer.sign()));
        if (beforeSend != null) beforeSend.run();
        return post(signed, body, contentType);
    }

    private JsonObject challenge() throws IOException, InterruptedException {
        var key = new JsonObject();
        key.addProperty("key", URL64.encodeToString(identity.getPublic().getEncoded()));
        return post(HttpRequest.newBuilder(api.resolve("/v1/challenge")), key.toString().getBytes(StandardCharsets.UTF_8), JSON);
    }

    private String nonce(Activation activation) throws IOException, InterruptedException {
        JsonObject json = challenge();
        if (json.has("nonce")) return token(json, "nonce");
        String code = token(json, "activation");
        if (activation == null) throw new Failure(401);
        long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(ACTIVATION_MINUTES);
        activation.open(site.resolve("/atm-map?sharing=activate#activate=" + code));
        awaitApproval(api.resolve("/v1/activation/" + code), until, TimeUnit.SECONDS.toNanos(3));
        return token(challenge(), "nonce");
    }

    /** The poll after the deadline only collects an approval that the receiver accepted before it. */
    static void awaitApproval(URI poll, long until, long interval) throws IOException, InterruptedException {
        boolean last;
        do {
            TimeUnit.NANOSECONDS.sleep(interval);
            long left = until - System.nanoTime();
            last = left <= 0;
            JsonObject state;
            try {
                state = request(HttpRequest.newBuilder(poll).GET(), last ? REQUEST_NS : Math.min(left, REQUEST_NS));
            } catch (IOException failure) {
                // Only repeat the read, never the challenge, a signed write or a malformed reply.
                if (failure.getCause() instanceof TimeoutException || failure.getCause() instanceof IOException) continue;
                if (failure instanceof Failure http && switch (http.status) {
                    case 408, 429, 500, 502, 503, 504 -> true;
                    default -> false;
                }) continue;
                throw failure;
            }
            var active = state.getAsJsonPrimitive("active");
            string(state, "siteKey");
            if (active == null || !active.isBoolean()) throw new IOException();
            if (active.getAsBoolean()) return;
        } while (!last);
        throw new Failure(404);
    }

    private static String string(JsonObject json, String key) throws IOException {
        var value = json.getAsJsonPrimitive(key);
        if (value == null || !value.isString()) throw new IOException();
        return value.getAsString();
    }

    private static String token(JsonObject json, String key) throws IOException {
        String value = string(json, key);
        if (!TOKEN.matcher(value).matches()) throw new IOException();
        return value;
    }

    private static long seconds(JsonObject json, String field) throws IOException {
        var value = json.getAsJsonPrimitive(field);
        if (value == null || !value.isNumber()) throw new IOException();
        long seconds = value.getAsBigDecimal().longValueExact();
        if (seconds < 0 || seconds > 253402300799L) throw new IOException();
        return seconds;
    }

    private static Link link(JsonObject json) throws IOException {
        String id = string(json, "id");
        if (!validId(id)) throw new IOException();
        return new Link(id, seconds(json, "expiresAt"), seconds(json, "refreshAt"));
    }

    private static JsonObject post(HttpRequest.Builder builder, byte[] body, String contentType)
            throws IOException, InterruptedException {
        return request(builder.header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofByteArray(body)), REQUEST_NS);
    }

    private static JsonObject request(HttpRequest.Builder builder, long timeout) throws IOException, InterruptedException {
        builder.timeout(Duration.ofNanos(timeout)).header("Accept", JSON);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        var pending = HTTP.sendAsync(builder.build(), ignored -> new SmallReply());
        try {
            var reply = pending.get(timeout, TimeUnit.NANOSECONDS);
            int status = reply.statusCode();
            if (status < 200 || status >= 300) throw new Failure(status);
            String mime = reply.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            String text = MapStore.decodeUtf8(reply.body());
            if (!mime.equalsIgnoreCase(JSON) || reply.headers().firstValue("Content-Encoding").isPresent()
                    || text == null) throw new IOException();
            return JsonParser.parseString(text).getAsJsonObject();
        } catch (ExecutionException failure) {
            throw new IOException(failure.getCause());
        } catch (TimeoutException | RuntimeException failure) {
            throw new IOException(failure);
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private static final class SmallReply implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> bounded = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription upstream;
        private long remaining = 8192;
        @Override public CompletionStage<byte[]> getBody() { return bounded.getBody(); }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            upstream = subscription;
            bounded.onSubscribe(subscription);
        }
        @Override public void onNext(List<ByteBuffer> chunks) {
            for (var chunk : chunks) remaining -= chunk.remaining();
            if (remaining < 0) {
                upstream.cancel();
                bounded.onError(new IllegalArgumentException("Oversized PBMap response"));
            } else bounded.onNext(chunks);
        }
        @Override public void onError(Throwable failure) { bounded.onError(failure); }
        @Override public void onComplete() { bounded.onComplete(); }
    }
}
