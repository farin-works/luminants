package org.luminants.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RealtimeClientTest {
    @Test void backendRequiresTlsOutsideLoopback() {
        assertEquals("https://luminants.example", RealtimeClient.validatedBase("https://luminants.example/").toString());
        assertEquals("http://127.0.0.1:8080", RealtimeClient.validatedBase("http://127.0.0.1:8080").toString());
        assertThrows(IllegalArgumentException.class, () -> RealtimeClient.validatedBase("http://luminants.example"));
        assertThrows(IllegalArgumentException.class, () -> RealtimeClient.validatedBase("https://admin:pass@luminants.example"));
        assertThrows(IllegalArgumentException.class, () -> RealtimeClient.validatedBase("https://luminants.example/v1/realtime"));
        assertThrows(IllegalArgumentException.class, () -> RealtimeClient.validatedBase("https://luminants.example?token=secret"));
    }
}
