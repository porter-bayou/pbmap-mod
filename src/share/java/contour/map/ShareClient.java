package contour.map;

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
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]");
    private static final Base64.Encoder URL64 = Base64.getUrlEncoder().withoutPadding();
    private static final HttpClient HTTP = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final byte[] EMPTY = {};
    private static final String JSON = "application/json", BINARY = "application/octet-stream";
    private static final Duration TIMEOUT = Duration.ofSeconds(25);
    private final URI api;
    private final KeyPair key;
    private final String id;

    ShareClient(KeyPair key) { this(key, URI.create("https://maps.porterbayou.com")); }

    ShareClient(KeyPair key, URI api) {
        this.key = key;
        this.api = api;
        id = ShareIdentity.mapId(key.getPublic().getEncoded());
    }

    /** One accepted upload. Passing the human check changes held, not the upload. */
    record Upload(long refreshAt, boolean held) {
        boolean same(Upload other) { return other != null && refreshAt == other.refreshAt; }
    }

    static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;
        Failure(int status) { this.status = status; }
    }

    /** Null when this key has no map. */
    Upload status() throws IOException, InterruptedException, GeneralSecurityException {
        JsonObject json = signed("/v1/status", EMPTY, JSON, null);
        return json.size() == 0 ? null : upload(json);
    }

    Upload publish(byte[] body, Runnable beforeSend) throws IOException, InterruptedException, GeneralSecurityException {
        return upload(signed("/v1/share", body, BINARY, beforeSend));
    }

    void revoke(Runnable beforeSend) throws IOException, InterruptedException, GeneralSecurityException {
        if (signed("/v1/revoke", EMPTY, JSON, beforeSend).size() != 0) throw new IOException();
    }

    private JsonObject signed(String path, byte[] body, String contentType, Runnable beforeSend)
            throws IOException, InterruptedException, GeneralSecurityException {
        String nonce = nonce();
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        signer.update(("PBMap/1\n" + path + "\n" + nonce + "\n" + Stamp.sha256(body)).getBytes(StandardCharsets.UTF_8));
        var signed = HttpRequest.newBuilder(api.resolve(path))
                .header("X-PBMap-Nonce", nonce).header("X-PBMap-Signature", URL64.encodeToString(signer.sign()));
        if (beforeSend != null) beforeSend.run();
        return post(signed, body, contentType);
    }

    private String nonce() throws IOException, InterruptedException {
        var challenge = new JsonObject();
        challenge.addProperty("key", URL64.encodeToString(key.getPublic().getEncoded()));
        try {
            String nonce = string(post(HttpRequest.newBuilder(api.resolve("/v1/challenge")),
                    challenge.toString().getBytes(StandardCharsets.UTF_8), JSON), "nonce");
            if (!TOKEN.matcher(nonce).matches()) throw new IOException();
            return nonce;
        } catch (Failure failure) {
            // Only a signed request can say that this key has no map.
            if (failure.status == 404) throw new IOException(failure);
            throw failure;
        }
    }

    private static String string(JsonObject json, String key) throws IOException {
        var value = json.getAsJsonPrimitive(key);
        if (value == null || !value.isString()) throw new IOException();
        return value.getAsString();
    }

    private static long seconds(JsonObject json, String field) throws IOException {
        var value = json.getAsJsonPrimitive(field);
        if (value == null || !value.isNumber()) throw new IOException();
        long seconds = value.getAsBigDecimal().longValueExact();
        if (seconds < 0 || seconds > 253402300799L) throw new IOException();
        return seconds;
    }

    private Upload upload(JsonObject json) throws IOException {
        var held = json.getAsJsonPrimitive("held");
        if (!string(json, "id").equals(id) || held == null || !held.isBoolean()) throw new IOException();
        return new Upload(seconds(json, "refreshAt"), held.getAsBoolean());
    }

    private static JsonObject post(HttpRequest.Builder builder, byte[] body, String contentType)
            throws IOException, InterruptedException {
        builder.timeout(TIMEOUT).header("Accept", JSON).header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        var pending = HTTP.sendAsync(builder.build(), ignored -> new SmallReply());
        try {
            var reply = pending.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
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
                bounded.onError(new IllegalArgumentException("Oversized Contour response"));
            } else bounded.onNext(chunks);
        }
        @Override public void onError(Throwable failure) { bounded.onError(failure); }
        @Override public void onComplete() { bounded.onComplete(); }
    }
}
