package org.luminants.client.rendering.player;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Fetches only public Ely.by skin assets, with bounded responses and no credentials. */
final class ElySkinLoader {
    private static final int MAX_SKIN_BYTES = 512 * 1024;
    private static final class ClientHolder {
        private static final HttpClient HTTP = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    record Skin(byte[] png, boolean slim) {}

    static boolean validNickname(String nickname) {
        return nickname != null && nickname.matches("[A-Za-z0-9_]{1,16}");
    }

    static Skin fetch(String nickname) throws IOException, InterruptedException {
        if (!validNickname(nickname)) throw new IllegalArgumentException("Invalid player nickname");
        boolean slim = false;
        try {
            HttpResponse<byte[]> response = get(
                    URI.create("https://skinsystem.ely.by/textures/" + nickname), 8192);
            if (response.statusCode() == 200) {
                JsonObject root = JsonParser.parseString(new String(response.body(),
                        StandardCharsets.UTF_8)).getAsJsonObject();
                if (root.has("SKIN") && root.get("SKIN").isJsonObject()) {
                    JsonObject skin = root.getAsJsonObject("SKIN");
                    if (skin.has("metadata") && skin.get("metadata").isJsonObject()) {
                        JsonObject metadata = skin.getAsJsonObject("metadata");
                        slim = metadata.has("model") && metadata.get("model").isJsonPrimitive()
                                && "slim".equals(metadata.get("model").getAsString());
                    }
                }
            }
        } catch (IOException | RuntimeException unavailable) {
            // Metadata is optional; a valid PNG remains usable as the classic model.
        }

        HttpResponse<byte[]> response = get(
                URI.create("https://skinsystem.ely.by/skins/" + nickname + ".png"), MAX_SKIN_BYTES);
        if (response.statusCode() == 301 || response.statusCode() == 302) {
            // Ely.by may redirect to its historical HTTP storage URL. Upgrade
            // only its exact public skin path to HTTPS, and never follow further redirects.
            URI target = secureStorageRedirect(response.headers().firstValue("Location").orElse(""));
            response = get(target, MAX_SKIN_BYTES);
        }
        if (response.statusCode() != 200) throw new IOException("Skin is unavailable");
        byte[] png = response.body();
        int height = validateSkinHeader(png);
        return new Skin(png, slim && height == 64);
    }

    static URI secureStorageRedirect(String location) throws IOException {
        try {
            URI redirect = URI.create(location);
            if ((!"http".equalsIgnoreCase(redirect.getScheme())
                    && !"https".equalsIgnoreCase(redirect.getScheme()))
                    || !"ely.by".equalsIgnoreCase(redirect.getHost())
                    || redirect.getPort() != -1 || redirect.getRawUserInfo() != null
                    || redirect.getRawQuery() != null || redirect.getRawFragment() != null
                    || redirect.getRawPath() == null
                    || !redirect.getRawPath().matches("/storage/skins/[0-9a-f]{32}\\.png")) {
                throw new IOException("Untrusted skin redirect");
            }
            return URI.create("https://ely.by" + redirect.getRawPath());
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Malformed skin redirect", malformed);
        }
    }

    /** Check dimensions before passing any remote PNG to a native image decoder. */
    static int validateSkinHeader(byte[] png) throws IOException {
        if (png.length < 33 || png.length > MAX_SKIN_BYTES) {
            throw new IOException("Invalid skin size");
        }
        ByteBuffer bytes = ByteBuffer.wrap(png);
        if (bytes.getLong(0) != 0x89504E470D0A1A0AL
                || bytes.getInt(8) != 13 || bytes.getInt(12) != 0x49484452
                || bytes.getInt(16) != 64
                || (bytes.getInt(20) != 64 && bytes.getInt(20) != 32)) {
            throw new IOException("Expected a 64x64 or 64x32 PNG skin");
        }
        return bytes.getInt(20);
    }

    private static HttpResponse<byte[]> get(URI uri, int limit) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(7)).GET().build();
        CompletableFuture<HttpResponse<byte[]>> future = ClientHolder.HTTP.sendAsync(request,
                info -> info.statusCode() == 200
                        ? new LimitedSubscriber(limit)
                        : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            return future.get(8, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            throw new IOException("Skin request timed out", timeout);
        } catch (ExecutionException failed) {
            throw new IOException("Skin request failed", failed.getCause());
        } finally {
            if (!future.isDone()) future.cancel(true);
        }
    }

    private static final class LimitedSubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final int limit;
        private Flow.Subscription subscription;

        LimitedSubscriber(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (this.subscription != null) {
                subscription.cancel();
                return;
            }
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                int remaining = buffer.remaining();
                if (remaining > limit - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("Skin response exceeded size limit"));
                    return;
                }
                byte[] chunk = new byte[remaining];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            body.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            body.complete(bytes.toByteArray());
        }
    }
}
