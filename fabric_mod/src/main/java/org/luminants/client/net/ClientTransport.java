package org.luminants.client.net;

import java.util.concurrent.CompletableFuture;

/** Tiny injectable asynchronous WebSocket seam; no Minecraft or render-thread API. */
public interface ClientTransport extends AutoCloseable {
    interface Listener {
        void onMessage(String message);
        void onDisconnect();
    }

    CompletableFuture<Void> connect(Listener listener);
    CompletableFuture<Void> send(String text);
    CompletableFuture<Void> disconnect();
    @Override void close();
}
