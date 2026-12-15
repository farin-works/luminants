package org.luminants.client.match;

import org.junit.jupiter.api.Test;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class MatchTransportTest {
    @Test void onlyExplicitHostPortAccepted() {
        assertEquals(25565, MatchTransport.parseEndpoint("127.0.0.1:25565").getPort());
        assertEquals("example.org", MatchTransport.parseEndpoint("example.org:25566").getHost());
        assertNotNull(MatchTransport.parseEndpoint("[::1]:25565"));
        for (String invalid : new String[]{"https://example.org:443", "example.org", "example.org:0",
                "example.org:65536", "user@example.org:25565", "example.org:25565/path",
                " example.org:25565", "example.org:25565?token=x", "example.org:abc"}) {
            assertNull(MatchTransport.parseEndpoint(invalid), invalid);
        }
    }

    @Test void wireCodecUsesRawUtf8WithoutLengthPrefixAndBoundsInput() {
        byte[] data = "{\"v\":1,\"type\":\"state\"}".getBytes(StandardCharsets.UTF_8);
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            MatchTransport.Payload.CODEC.encode(buf, new MatchTransport.Payload(data));
            assertEquals(data.length, buf.readableBytes());
            byte[] encoded = new byte[data.length];
            buf.getBytes(buf.readerIndex(), encoded);
            assertArrayEquals(data, encoded);
            assertArrayEquals(data, MatchTransport.Payload.CODEC.decode(buf).bytes);
            assertEquals(0, buf.readableBytes());
            buf.writeBytes(new byte[MatchState.MAX_BYTES + 1]);
            assertEquals(0, MatchTransport.Payload.CODEC.decode(buf).bytes.length);
            assertEquals(0, buf.readableBytes());
        } finally {
            buf.release();
        }
    }

    @Test void deadlineUsesMonotonicDifferenceEvenAcrossNanoTimeWrap() {
        assertFalse(MatchTransport.expired(100, 101));
        assertTrue(MatchTransport.expired(101, 101));
        assertTrue(MatchTransport.expired(102, 101));
        assertFalse(MatchTransport.expired(Long.MAX_VALUE, Long.MIN_VALUE + 1));
        assertTrue(MatchTransport.expired(Long.MIN_VALUE + 2, Long.MIN_VALUE + 1));
    }
}
