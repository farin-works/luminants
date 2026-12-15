package org.luminants.client.net;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** JDK HttpClient WebSocket transport; text-only v1, bounded fragments, no compression. */
public final class JdkWebSocketTransport implements ClientTransport {
    private static final int MAX_MESSAGE = 16 * 1024;
    private final URI url;
    private final HttpClient http;
    private volatile WebSocket socket;
    /** JDK WebSocket permits only one unfinished text/binary send at a time. */
    private CompletableFuture<Void> sendTail = CompletableFuture.completedFuture(null);
    private long connectionId;
    private boolean closed;

    public JdkWebSocketTransport(URI url, HttpClient http) {
        this.url = Objects.requireNonNull(url);
        this.http = Objects.requireNonNull(http);
        String scheme = url.getScheme();
        if ((!"wss".equalsIgnoreCase(scheme) && !"ws".equalsIgnoreCase(scheme))
                || url.getHost() == null || url.getRawUserInfo() != null
                || url.getQuery() != null || url.getFragment() != null
                || !"/v1/realtime".equals(url.getPath())
                || ("ws".equalsIgnoreCase(scheme) && !loopback(url.getHost()))) {
            throw new IllegalArgumentException("Only WSS /v1/realtime or local loopback WS is supported");
        }
    }

    private static boolean loopback(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                || "::1".equals(host) || "[::1]".equals(host);
    }

    @Override
    public synchronized CompletableFuture<Void> connect(Listener listener) {
        Objects.requireNonNull(listener);
        if (closed) return CompletableFuture.failedFuture(new BackendError(BackendError.Code.CLOSED));
        if (socket != null && !socket.isOutputClosed()) {
            return CompletableFuture.failedFuture(new BackendError(BackendError.Code.CONFLICT));
        }
        long openingId = ++connectionId;
        return http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(8))
                .buildAsync(url, new WebSocket.Listener() {
                    private final StringBuilder fragments = new StringBuilder();
                    private boolean messageTooLarge;

                    @Override public void onOpen(WebSocket webSocket) { webSocket.request(1); }

                    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence text, boolean last) {
                        if (!messageTooLarge) {
                            // Upper bound in UTF-16 chars plus UTF-8 byte check at final boundary.
                            if (fragments.length() + text.length() > MAX_MESSAGE) {
                                messageTooLarge = true;
                            } else {
                                fragments.append(text);
                            }
                        }
                        if (last) {
                            if (messageTooLarge || fragments.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_MESSAGE) {
                                ws.sendClose(WebSocket.NORMAL_CLOSURE, "message limit");
                                listener.onDisconnect();
                            } else {
                                listener.onMessage(fragments.toString());
                            }
                            fragments.setLength(0);
                            messageTooLarge = false;
                        }
                        ws.request(1);
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override public CompletionStage<?> onBinary(WebSocket ws, java.nio.ByteBuffer data, boolean last) {
                        ws.sendClose(WebSocket.NORMAL_CLOSURE, "text required");
                        listener.onDisconnect();
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override public CompletionStage<?> onPing(WebSocket ws, java.nio.ByteBuffer data) {
                        // Java WebSocket implementations send the matching Pong automatically.
                        ws.request(1);
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override public CompletionStage<?> onPong(WebSocket ws, java.nio.ByteBuffer data) {
                        ws.request(1);
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
                        if (socket == ws) socket = null;
                        listener.onDisconnect();
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override public void onError(WebSocket ws, Throwable failure) {
                        if (socket == ws) socket = null;
                        listener.onDisconnect();
                    }
                }).thenAccept(ws -> {
                    synchronized (JdkWebSocketTransport.this) {
                        if (closed || openingId != connectionId) {
                            ws.abort(); // an obsolete in-flight connect cannot revive a closed client
                            return;
                        }
                        socket = ws;
                        sendTail = CompletableFuture.completedFuture(null);
                    }
                });
    }

    @Override public synchronized CompletableFuture<Void> send(String text) {
        WebSocket ws = socket;
        if (ws == null || ws.isOutputClosed()) return CompletableFuture.failedFuture(new BackendError(BackendError.Code.OFFLINE));
        if (text == null || text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_MESSAGE) {
            return CompletableFuture.failedFuture(new BackendError(BackendError.Code.INVALID_MESSAGE));
        }
        CompletableFuture<Void> next = sendTail.handle((ok, failure) -> null).thenCompose(ignored -> {
            if (closed || socket != ws || ws.isOutputClosed()) {
                return CompletableFuture.failedFuture(new BackendError(BackendError.Code.OFFLINE));
            }
            return ws.sendText(text, true).thenApply(sent -> null);
        });
        sendTail = next;
        return next;
    }

    @Override public synchronized CompletableFuture<Void> disconnect() {
        ++connectionId;
        WebSocket ws = socket;
        socket = null;
        CompletableFuture<Void> previous = sendTail;
        sendTail = CompletableFuture.completedFuture(null);
        if (ws == null || ws.isOutputClosed()) return CompletableFuture.completedFuture(null);
        return previous.handle((ok, failure) -> null)
                .thenCompose(ignored -> ws.sendClose(WebSocket.NORMAL_CLOSURE, "reconnect"))
                .thenApply(ignored -> null);
    }

    @Override public synchronized void close() {
        closed = true;
        ++connectionId;
        WebSocket ws = socket;
        socket = null;
        sendTail = CompletableFuture.completedFuture(null);
        if (ws != null) ws.abort();
    }
}
