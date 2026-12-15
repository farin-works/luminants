package org.luminants.client;

import net.minecraft.client.Minecraft;
import org.luminants.client.net.BackendClient;
import org.luminants.client.net.BackendModels;
import org.luminants.client.net.BackendRestClient;
import org.luminants.client.net.JdkWebSocketTransport;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns the platform session across screen changes. Credentials remain inside Minecraft's
 * authlib session service; the platform receives only challenge proof. */
public final class ClientRuntime {
    private static ClientRuntime instance;
    private static UUID returningMatch;
    private static final LinkedHashSet<UUID> acknowledgedResults = new LinkedHashSet<>();
    private final ExecutorService background = Executors.newFixedThreadPool(3, task -> {
        Thread thread = new Thread(task, "luminants-network");
        thread.setDaemon(true);
        return thread;
    });
    private final BackendClient backend;

    private ClientRuntime(Minecraft minecraft) {
        var user = minecraft.getUser();
        URI base = URI.create(System.getProperty("luminants.backend.url",
                System.getenv().getOrDefault("LUMINANTS_BACKEND_URL", "http://127.0.0.1:8080")));
        String scheme = "https".equalsIgnoreCase(base.getScheme()) ? "wss" : "ws";
        URI realtime = URI.create(scheme + "://" + base.getRawAuthority() + "/v1/realtime");
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER).executor(background).build();
        backend = new BackendClient(new BackendModels.Profile(user.getName(), user.getProfileId()),
                new JdkWebSocketTransport(realtime, http), new BackendRestClient(base, http, background),
                (serverId, expiresAt) -> CompletableFuture.runAsync(() -> {
                    if (!Instant.now().isBefore(expiresAt)) throw new IllegalStateException("Proof expired");
                    try {
                        minecraft.services().sessionService().joinServer(user.getProfileId(), user.getAccessToken(), serverId);
                    } catch (Exception e) {
                        throw new IllegalStateException("Session proof failed");
                    }
                }, background), background, Clock.systemUTC());
        backend.connect();
    }

    public static synchronized BackendClient backend(Minecraft minecraft) {
        if (instance == null) instance = new ClientRuntime(minecraft);
        return instance.backend;
    }

    /** Retain only a match identifier across screen replacement; no permit or credential. */
    public static synchronized void rememberMatch(UUID id) { returningMatch = id; }
    public static synchronized UUID returningMatch() { return returningMatch; }
    public static synchronized boolean acknowledgedResult(UUID id) { return acknowledgedResults.contains(id); }
    public static synchronized void acknowledgeResult(UUID id) {
        if (id.equals(returningMatch)) returningMatch = null;
        acknowledgedResults.add(id);
        if (acknowledgedResults.size() > 32) acknowledgedResults.remove(acknowledgedResults.iterator().next());
    }

    public static synchronized void stop() {
        returningMatch = null;
        acknowledgedResults.clear();
        if (instance == null) return;
        var current = instance;
        instance = null;
        current.backend.shutdown().whenComplete((unused, failure) -> current.background.shutdown());
    }
}
