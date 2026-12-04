package org.luminants.client;

import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class LocalUiSecurityTest {
    private static final String ORIGIN = "http://127.0.0.1:41417";
    private static final String COOKIE = "lm_ui=screen-only-cookie";

    private static Headers browserRequest() {
        Headers headers = new Headers();
        headers.set("Cookie", "other=value; " + COOKIE);
        headers.set("Sec-Fetch-Site", "same-origin");
        return headers;
    }

    @Test void sameOriginSkinRequestWithoutOriginIsAuthorized() {
        Headers headers = browserRequest();
        assertNull(headers.getFirst("Origin"));
        assertTrue(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));
        headers.set("Origin", ORIGIN);
        assertTrue(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));
    }

    @Test void rejectsForgedOrAbsentSkinCookie() {
        Headers headers = browserRequest();
        headers.remove("Cookie");
        assertFalse(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));

        headers.set("Cookie", "lm_ui=different");
        assertFalse(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));

    }

    @Test void rejectsCrossOriginAndOpaqueSkinOrigin() {
        Headers headers = browserRequest();
        headers.set("Origin", "http://malicious.example");
        assertFalse(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));

        headers.set("Origin", "null");
        assertFalse(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));

    }

    @Test void staticServerDoesNotServeRetiredStateOrActionEndpoints() throws Exception {
        try (LocalUiServer server = new LocalUiServer(null)) {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            URI root = URI.create(server.url());
            var home = http.send(HttpRequest.newBuilder(root).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, home.statusCode());
            assertTrue(server.documentServed());
            assertTrue(home.body().contains("Luminants"));
            assertTrue(home.headers().firstValue("Set-Cookie").orElse("").startsWith("lm_ui="));
            var directIndex = http.send(HttpRequest.newBuilder(root.resolve("/index.html")).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(200, directIndex.statusCode());
            assertTrue(directIndex.headers().firstValue("Set-Cookie").orElse("").startsWith("lm_ui="));
            for (String path : new String[]{"/api/state", "/api/perf"}) {
                var response = http.send(HttpRequest.newBuilder(root.resolve(path)).GET().build(),
                        HttpResponse.BodyHandlers.discarding());
                assertEquals(404, response.statusCode(), path);
            }
            var action = http.send(HttpRequest.newBuilder(root.resolve("/api/action"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"type\":\"exit\"}")).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(405, action.statusCode());
            var skin = http.send(HttpRequest.newBuilder(root.resolve("/api/skin")).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(403, skin.statusCode());
        }
    }
}
