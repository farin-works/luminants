package org.luminants.client;

import com.google.gson.JsonObject;

import java.util.function.LongSupplier;

/** Main-thread-owned, monotonic deadline for a single provisional screen change. */
final class FullscreenConfirmation {
    static final long TIMEOUT_MILLIS = 12_000;
    private final LongSupplier clock;
    private long nextId;
    private Pending pending;

    record Pending(long id, boolean previous, boolean target, long deadline) {
        JsonObject asJson() {
            JsonObject json = new JsonObject();
            json.addProperty("id", id);
            json.addProperty("previous", previous);
            json.addProperty("target", target);
            json.addProperty("timeoutMs", TIMEOUT_MILLIS);
            return json;
        }
    }

    FullscreenConfirmation(LongSupplier clock) { this.clock = clock; }

    Pending pending() { return pending; }

    void start(boolean previous, boolean target) {
        if (previous == target || pending != null) throw new IllegalStateException("Invalid provisional fullscreen change");
        pending = new Pending(++nextId, previous, target, clock.getAsLong() + TIMEOUT_MILLIS * 1_000_000L);
    }

    boolean expired() { return pending != null && clock.getAsLong() - pending.deadline() >= 0; }

    Pending take(long id) {
        if (pending == null || pending.id() != id) return null;
        return clear();
    }

    Pending clear() {
        Pending result = pending;
        pending = null;
        return result;
    }
}
