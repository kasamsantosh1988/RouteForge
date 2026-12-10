package com.rsa.routeforge.config;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.CorsFilter;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CorsConfigTest {

    private static final String PATH = "/rsa/payments/callback";
    private static final String PARTNER = "https://partner.example.com";

    private final CorsFilter filter = new CorsFilter(CorsConfig.corsSource(
            new CorsConfig.CorsProperties(true, List.of(PATH), List.of(PARTNER), null, null, null)));

    @Test
    void listedOriginMayCallAndReadTheAnswer() throws Exception {
        MockHttpServletResponse res = preflight(PARTNER, "POST");

        assertEquals(200, res.getStatus());
        assertEquals(PARTNER, res.getHeader("Access-Control-Allow-Origin"));
        assertNull(res.getHeader("Access-Control-Allow-Credentials"));
    }

    @Test
    void anyOtherOriginIsRefused() throws Exception {
        MockHttpServletResponse res = preflight("https://evil.example.net", "POST");

        assertEquals(403, res.getStatus());
        assertNull(res.getHeader("Access-Control-Allow-Origin"));
    }

    @Test
    void onlyTheAllowedMethodIsAccepted() throws Exception {
        assertEquals(403, preflight(PARTNER, "DELETE").getStatus());
    }

    @Test
    void wildcardOriginStopsStartup() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> CorsConfig.corsSource(
                new CorsConfig.CorsProperties(true, List.of(PATH), List.of("*"), null, null, null)));
        assertTrue(e.getMessage().contains("wildcard"));
        assertThrows(IllegalStateException.class, () -> CorsConfig.corsSource(
                new CorsConfig.CorsProperties(true, List.of(PATH), List.of("https://*.example.com"), null, null, null)));
    }

    @Test
    void enabledWithoutOriginsStopsStartup() {
        assertThrows(IllegalStateException.class, () -> CorsConfig.corsSource(
                new CorsConfig.CorsProperties(true, List.of(PATH), List.of(), null, null, null)));
    }

    private MockHttpServletResponse preflight(String origin, String method) throws ServletException, IOException {
        MockHttpServletRequest req = new MockHttpServletRequest("OPTIONS", PATH);
        req.addHeader("Origin", origin);
        req.addHeader("Access-Control-Request-Method", method);
        req.addHeader("Access-Control-Request-Headers", "Content-Type");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        return res;
    }
}
