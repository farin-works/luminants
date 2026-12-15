package org.luminants.client.match;

import com.google.common.net.HostAndPort;
import com.google.common.net.InetAddresses;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.Connection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.luminants.client.net.BackendModels;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Client-thread-owned one-use permit and connection-bound match state. */
public final class MatchTransport {
    public enum Phase { IDLE, CONNECTING, AWAITING_CONFIRMATION, PLAYING, FINISHED, FAILED }

    public record Snapshot(Phase phase, UUID matchId, UUID playerId, UUID playerAId,
                           UUID playerBId, Integer scoreA, Integer scoreB, UUID winnerId,
                           long sequence) {
        static Snapshot idle() {
            return new Snapshot(Phase.IDLE, null, null, null, null, null, null, null, 0);
        }
        public boolean confirmed() { return phase == Phase.PLAYING || phase == Phase.FINISHED; }
    }

    private static final Identifier CHANNEL = Identifier.fromNamespaceAndPath("luminants", "match");
    private static final MatchState STATE = new MatchState();
    private static boolean registered;
    private static Pending pending;
    private static Connection bound;
    private static ServerData ownedData;
    private static ClientPacketListener joinedListener;
    private static PacketSender joinedSender;
    private static long confirmationDeadline;

    private MatchTransport() {}

    // Server plugin messaging is raw UTF-8, not a Minecraft UTF string or byte-array prefix.
    static final class Payload implements CustomPacketPayload {
        static final Type<Payload> TYPE = new Type<>(CHANNEL);
        static final StreamCodec<RegistryFriendlyByteBuf, Payload> CODEC = StreamCodec.of(
                (buf, value) -> buf.writeBytes(value.bytes),
                buf -> {
                    int count = buf.readableBytes();
                    if (count > MatchState.MAX_BYTES) {
                        buf.skipBytes(count);
                        return new Payload(new byte[0]);
                    }
                    byte[] bytes = new byte[count];
                    buf.readBytes(bytes);
                    return new Payload(bytes);
                });
        final byte[] bytes;
        Payload(byte[] bytes) { this.bytes = bytes; }
        @Override public Type<Payload> type() { return TYPE; }
        @Override public String toString() { return "MatchPayload[REDACTED]"; }
    }

    private record Pending(ServerData data, ServerAddress address, UUID profileId,
                           BackendModels.ConnectPermit permit, UUID playerId, long deadline,
                           CompletableFuture<List<InetAddress>> resolved) {
        @Override public String toString() { return "PendingMatch[REDACTED]"; }
    }

    public static void register() {
        if (registered) return;
        registered = true;
        PayloadTypeRegistry.serverboundPlay().register(Payload.TYPE, Payload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Payload.TYPE, Payload.CODEC);
        ClientPlayNetworking.registerGlobalReceiver(Payload.TYPE, (payload, context) -> {
            // Fabric's response sender is the addon owned by this particular
            // packet listener. The Context.player() accessor is a global lookup.
            PacketSender source = context.responseSender();
            Minecraft client = context.client();
            client.execute(() -> {
                if (source == joinedSender && bound != null && client.getConnection() == joinedListener
                        && joinedListener.getConnection() == bound && bound.isConnected()) {
                    STATE.receive(payload.bytes);
                }
            });
        });
        ClientPlayConnectionEvents.JOIN.register((listener, sender, client) -> client.execute(() -> {
            if (pending == null) return;
            if (!matches(pending, listener)) {
                if (client.getConnection() == listener) fail();
                return;
            }
            joinedListener = listener;
            joinedSender = sender;
            // Do not send inside JOIN: Fabric advertises client receive channels
            // immediately after that callback. END_CLIENT_TICK sends when ready.
        }));
        ClientPlayConnectionEvents.DISCONNECT.register((listener, client) -> client.execute(() -> {
            if (bound == listener.getConnection()
                    || ownedData != null && listener.getServerData() == ownedData) clear();
        }));
        ClientTickEvents.END_CLIENT_TICK.register(MatchTransport::tick);
        // Inherit the vanilla HUD's render condition, including F1.
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("luminants", "match_score"), MatchHud::extract);
    }

    public static Snapshot snapshot() { return STATE.snapshot(); }

    /** Called on the Minecraft client thread after the backend authorizes this match. */
    public static boolean begin(Minecraft client, Screen parent, BackendModels.ConnectPermit permit, UUID playerId) {
        return begin(client, parent, permit, playerId, System.nanoTime());
    }

    /** requestStartedNanos is captured before requesting the permit, conservatively
     * accounting for HTTP latency as part of the local one-use deadline. */
    public static boolean begin(Minecraft client, Screen parent, BackendModels.ConnectPermit permit,
                                UUID playerId, long requestStartedNanos) {
        if (!registered || !client.isSameThread() || permit == null || !nonzero(playerId)
                || parent == null || client.gui.screen() != parent
                || !nonzero(permit.matchId()) || !nonzero(permit.serverId()) || !nonzero(permit.arenaId())
                || client.getConnection() != null || client.level != null
                || client.gui.screen() instanceof ConnectScreen
                || pending != null || bound != null || !permit.token().matches("[A-Za-z0-9_-]{43}")) return false;
        long now = System.nanoTime();
        long deadline = requestStartedNanos + TimeUnit.SECONDS.toNanos(permit.expiresInSeconds());
        if (now - requestStartedNanos < 0 || expired(now, deadline)) return false;
        ServerAddress address = parseEndpoint(permit.serverAddress());
        if (address == null || client.getGameProfile() == null || !nonzero(client.getGameProfile().id())) return false;
        ServerData data = new ServerData("Luminants", permit.serverAddress(), ServerData.Type.OTHER);
        data.setResourcePackStatus(ServerData.ServerPackStatus.DISABLED);
        STATE.start(permit.matchId(), playerId);
        ownedData = data;
        pending = new Pending(data, address, client.getGameProfile().id(), permit, playerId,
                deadline, resolveEndpoint(address.getHost()));
        try {
            ConnectScreen.startConnecting(parent, client, address, data, false, null);
            return true;
        } catch (RuntimeException failure) {
            fail();
            return false;
        }
    }

    static ServerAddress parseEndpoint(String raw) {
        // A backend match assignment is a host:port, never a URI or arbitrary command.
        if (raw == null || raw.length() > 260 || !raw.matches("[A-Za-z0-9.\\-:\\[\\]]+")) return null;
        try {
            HostAndPort parsed = HostAndPort.fromString(raw).requireBracketsForIPv6();
            if (!parsed.hasPort() || parsed.getPort() < 1 || parsed.getPort() > 65535
                    || parsed.getHost().isBlank() || !ServerAddress.isValidAddress(raw)) return null;
            return ServerAddress.parseString(raw);
        } catch (IllegalArgumentException invalid) { return null; }
    }

    private static CompletableFuture<List<InetAddress>> resolveEndpoint(String host) {
        if (InetAddresses.isInetAddress(host)) {
            return CompletableFuture.completedFuture(List.of(InetAddresses.forString(host)));
        }
        // Resolve the assigned hostname independently off the client thread.
        // Reject a connection whose actual peer IP does not belong to it.
        var result = new CompletableFuture<List<InetAddress>>();
        Thread.startVirtualThread(() -> {
            try {
                result.complete(Arrays.asList(InetAddress.getAllByName(host)));
            } catch (UnknownHostException | SecurityException failure) {
                result.complete(List.of());
            }
        });
        return result;
    }

    private static boolean nonzero(UUID value) {
        return value != null && (value.getMostSignificantBits() != 0 || value.getLeastSignificantBits() != 0);
    }

    private static boolean matches(Pending attempt, ClientPacketListener listener) {
        if (listener.getServerData() != attempt.data() || listener.getServerData() == null
                || !attempt.address().equals(parseEndpoint(listener.getServerData().ip))
                || !attempt.profileId().equals(listener.getLocalGameProfile().id())
                || !listener.getConnection().isConnected()
                || !(listener.getConnection().getRemoteAddress() instanceof InetSocketAddress remote)
                || remote.getPort() != attempt.address().getPort()) return false;
        return true;
    }

    private static void trySend(Minecraft client, ClientPacketListener listener) {
        Pending attempt = pending;
        if (attempt == null || listener == null || client.getConnection() != listener
                || joinedListener != listener || joinedSender == null) return;
        if (expired(System.nanoTime(), attempt.deadline()) || !matches(attempt, listener)) {
            fail();
            return;
        }
        if (!attempt.resolved().isDone()) return;
        if (!(listener.getConnection().getRemoteAddress() instanceof InetSocketAddress peer)
                || !attempt.resolved().getNow(List.of()).contains(peer.getAddress())) {
            fail();
            return;
        }
        // Bukkit advertises its plugin channel after login; wait for registration.
        if (!ClientPlayNetworking.canSend(Payload.TYPE)) return;
        JsonObject json = new JsonObject();
        json.addProperty("v", 1);
        json.addProperty("type", "permit");
        json.addProperty("matchId", attempt.permit().matchId().toString());
        json.addProperty("playerId", attempt.playerId().toString());
        json.addProperty("token", attempt.permit().token());
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        pending = null; // Never retry a single-use bearer.
        bound = listener.getConnection();
        confirmationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        STATE.sent();
        try {
            // Explicit listener rather than a global connection lookup during send.
            listener.send(new ServerboundCustomPayloadPacket(new Payload(bytes)));
        } catch (RuntimeException failure) {
            fail();
        }
    }

    static boolean expired(long now, long deadline) { return now - deadline >= 0; }

    private static void tick(Minecraft client) {
        if (pending != null) {
            if (expired(System.nanoTime(), pending.deadline())) {
                fail();
            } else if (client.getConnection() != null) {
                trySend(client, client.getConnection());
            } else if (!(client.gui.screen() instanceof ConnectScreen)
                    && !(client.gui.screen() instanceof LevelLoadingScreen)) {
                // Cancelled or failed before the play disconnect event exists.
                clear();
            }
        } else if (bound != null) {
            if (client.getConnection() == null || client.getConnection().getConnection() != bound
                    || !bound.isConnected()) clear();
            else if (STATE.snapshot().phase() == Phase.AWAITING_CONFIRMATION
                    && expired(System.nanoTime(), confirmationDeadline)) fail();
        }
    }

    /** Call on the Minecraft client thread. Discards all local match state and bearer data. */
    public static void clear() {
        pending = null;
        bound = null;
        ownedData = null;
        joinedListener = null;
        joinedSender = null;
        STATE.clear();
    }

    private static void fail() {
        pending = null;
        bound = null;
        joinedListener = null;
        joinedSender = null;
        STATE.fail();
    }

    static boolean hudVisible(Minecraft client) {
        return bound != null && client.getConnection() != null
                && client.getConnection().getConnection() == bound && bound.isConnected()
                && client.level != null && client.player != null
                && client.gui.screen() == null && client.gui.overlay() == null
                && !client.gui.hud.isHidden() && !client.options.keyPlayerList.isDown()
                && !client.getDebugOverlay().showDebugScreen()
                && STATE.snapshot().phase() == Phase.PLAYING;
    }
}
