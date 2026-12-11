package com.rsa.integrationengine.cors;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.CorsFilter;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PieCorsConfigTest {

    private static final String PAY = "/rsa/payments/callback";
    private static final String KYC = "/rsa/kyc/callback/datafetch";
    private static final String GATEWAY = "https://pg.partner.example";

    private final CorsFilter filter = new CorsFilter(PieCorsConfig.corsSource(new PieCorsConfig.CorsProperties(
            List.of(PAY, KYC), List.of(GATEWAY, "kyc.partner.example"), null, null, null)));

    @Test
    void listedOriginsAreAllowedOnEveryListedPath() throws Exception {
        MockHttpServletResponse pay = preflight(PAY, GATEWAY, "POST");
        MockHttpServletResponse kyc = preflight(KYC, "https://kyc.partner.example", "POST");

        assertEquals(200, pay.getStatus());
        assertEquals(GATEWAY, pay.getHeader("Access-Control-Allow-Origin"));
        assertNull(pay.getHeader("Access-Control-Allow-Credentials"));
        assertEquals("https://kyc.partner.example", kyc.getHeader("Access-Control-Allow-Origin"),
                "a bare domain is taken as https://");
    }

    @Test
    void otherOriginsAreRefused() throws Exception {
        MockHttpServletResponse res = preflight(PAY, "https://evil.example.net", "POST");

        assertEquals(403, res.getStatus());
        assertNull(res.getHeader("Access-Control-Allow-Origin"));
    }

    @Test
    void lookalikeOriginsAreRefused() throws Exception {
        assertEquals(403, preflight(PAY, "https://pg.partner.example.evil.net", "POST").getStatus());
        assertEquals(403, preflight(PAY, "http://pg.partner.example", "POST").getStatus());
    }

    @Test
    void otherMethodsAreRefused() throws Exception {
        assertEquals(403, preflight(PAY, GATEWAY, "DELETE").getStatus());
    }

    @Test
    void otherPathsGetNoCorsHeaders() throws Exception {
        MockHttpServletResponse res = preflight("/admin/routes/reload/x", GATEWAY, "POST");

        assertNull(res.getHeader("Access-Control-Allow-Origin"));
    }

    @Test
    void requestsWithoutOriginPassUntouched() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", PAY);
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, chain);

        assertNotNull(chain.getRequest(), "server-to-server callback reaches the application");
        assertNull(res.getHeader("Access-Control-Allow-Origin"));
    }

    @Test
    void unsafeSettingsStopStartup() {
        assertThrows(IllegalStateException.class, () -> PieCorsConfig.toOrigin("*"));
        assertThrows(IllegalStateException.class, () -> PieCorsConfig.toOrigin("https://*.partner.example"));
        assertThrows(IllegalStateException.class, () -> PieCorsConfig.toOrigin("null"));
        assertThrows(IllegalStateException.class, () -> PieCorsConfig.toOrigin("https://pg.partner.example/pay"));
        assertThrows(IllegalStateException.class, () -> PieCorsConfig.corsSource(
                new PieCorsConfig.CorsProperties(List.of(PAY), List.of(), null, null, null)));
        assertEquals("https://pg.partner.example", PieCorsConfig.toOrigin("https://pg.partner.example/"));
        assertEquals("http://localhost:4200", PieCorsConfig.toOrigin("http://localhost:4200"));
    }

    private MockHttpServletResponse preflight(String path, String origin, String method) throws ServletException, IOException {
        MockHttpServletRequest req = new MockHttpServletRequest("OPTIONS", path);
        req.addHeader("Origin", origin);
        req.addHeader("Access-Control-Request-Method", method);
        req.addHeader("Access-Control-Request-Headers", "Content-Type");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        return res;
    }
}
