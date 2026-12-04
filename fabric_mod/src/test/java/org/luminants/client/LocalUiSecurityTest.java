package org.luminants.client;

import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LocalUiSecurityTest {
    private static final String ORIGIN = "http://127.0.0.1:41417";
    private static final String COOKIE = "lm_ui=screen-only-cookie";
    private static final String TOKEN = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG";

    private static Headers browserRequest() {
        Headers headers = new Headers();
        headers.set("Cookie", "other=value; " + COOKIE);
        headers.set("Sec-Fetch-Site", "same-origin");
        headers.set("X-Luminants-Action-Token", TOKEN);
        return headers;
    }

    @Test void mcefSameOriginPostWithoutOriginIsAuthorizedWhenCsrfMatches() {
        // MCEF Chromium can omit Origin when --disable-web-security is present.
        Headers headers = browserRequest();
        assertNull(headers.getFirst("Origin"));
        assertTrue(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));
        assertTrue(LocalUiServer.acceptsActionHeaders(headers, TOKEN));

        headers.set("Origin", ORIGIN);
        assertTrue(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));
        assertTrue(LocalUiServer.acceptsActionHeaders(headers, TOKEN));
    }

    @Test void rejectsForgedOrAbsentCookieAndCsrf() {
        Headers headers = browserRequest();
        headers.remove("Cookie");
        assertFalse(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));

        headers.set("Cookie", "lm_ui=different");
        assertFalse(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));

        headers.set("Cookie", COOKIE);
        headers.remove("X-Luminants-Action-Token");
        assertFalse(LocalUiServer.acceptsActionHeaders(headers, TOKEN));

        headers.set("X-Luminants-Action-Token", "invalid");
        assertFalse(LocalUiServer.acceptsActionHeaders(headers, TOKEN));

        headers.set("X-Luminants-Action-Token", TOKEN.replace('a', 'x'));
        assertFalse(LocalUiServer.acceptsActionHeaders(headers, TOKEN));
    }

    @Test void rejectsCrossOriginAndOpaqueOriginEvenWithValidCsrf() {
        Headers headers = browserRequest();
        headers.set("Origin", "http://malicious.example");
        assertFalse(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));

        headers.set("Origin", "null");
        assertFalse(LocalUiServer.authorizedHeaders(headers, COOKIE, ORIGIN));

        headers.remove("Origin");
        headers.set("Sec-Fetch-Site", "cross-site");
        assertFalse(LocalUiServer.acceptsActionHeaders(headers, TOKEN));

        headers.set("Sec-Fetch-Site", "same-site");
        assertFalse(LocalUiServer.acceptsActionHeaders(headers, TOKEN));
    }
}
