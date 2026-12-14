package com.rsa.routeforge.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rsa.routeforge.crypto.SecretStoreClient;
import com.rsa.routeforge.error.ExceptionTranslator;
import com.rsa.routeforge.error.OrchestrationException;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** The token request report used for the step-call audit: what was sent and received, minus secrets. */
class AuthTokenProviderAuditTest {

    private static final String SECRET = "synthetic-secret-123";
    private static final String TOKEN = "synthetic-token-abc";

    private final DefaultCamelContext camel = new DefaultCamelContext();
    private ProducerTemplate producer;
    private AuthTokenProvider provider;
    private final List<AuthTokenProvider.TokenFetch> reports = new ArrayList<>();

    @BeforeEach
    void setUp() {
        SecretStoreClient secrets = mock(SecretStoreClient.class);
        when(secrets.fetchSecretValue("partner-secret")).thenReturn(SECRET);
        producer = mock(ProducerTemplate.class);
        provider = new AuthTokenProvider(secrets, producer, new ObjectMapper(), new ExceptionTranslator(500));
        ReflectionTestUtils.setField(provider, "env",
                new MockEnvironment().withProperty("auth.host", "https://auth.example.com"));
    }

    @AfterEach
    void tearDown() {
        camel.stop();
    }

    @Test
    void successfulFetchIsReportedWithSecretAndTokenMasked() {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(response(200,
                "{\"access_token\":\"" + TOKEN + "\",\"expires_in\":600,\"echo\":\"" + SECRET + "\"}"));

        String token = provider.getToken(auth("form"), reports::add);

        assertEquals(TOKEN, token);
        assertEquals(1, reports.size());
        AuthTokenProvider.TokenFetch fetch = reports.get(0);
        assertTrue(fetch.success());
        assertEquals(200, fetch.httpStatus());
        assertEquals("https://auth.example.com/token", fetch.uri());
        assertEquals("POST", fetch.method());
        assertTrue(fetch.requestBody().contains("client_secret=****"), fetch.requestBody());
        assertTrue(fetch.requestBody().contains("grant_type=client_credentials"));
        assertFalse(fetch.requestBody().contains(SECRET));
        assertFalse(fetch.responseBody().contains(TOKEN), fetch.responseBody());
        assertFalse(fetch.responseBody().contains(SECRET), fetch.responseBody());
        assertTrue(fetch.responseBody().contains("expires_in"));
    }

    @Test
    void cachedTokenIsNotReported() {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(response(200,
                "{\"access_token\":\"" + TOKEN + "\",\"expires_in\":600}"));

        provider.getToken(auth("json"), reports::add);
        provider.getToken(auth("json"), reports::add);

        assertEquals(1, reports.size());
        verify(producer, times(1)).request(anyString(), any(Processor.class));
        assertTrue(reports.get(0).requestBody().contains("\"client_secret\":\"****\""), reports.get(0).requestBody());
    }

    @Test
    void failedFetchIsReportedWithEchoedSecretRemoved() {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(response(401,
                "invalid_client: " + SECRET + " is not valid"));

        assertThrows(OrchestrationException.class, () -> provider.getToken(auth("form"), reports::add));

        AuthTokenProvider.TokenFetch fetch = reports.get(0);
        assertFalse(fetch.success());
        assertEquals(401, fetch.httpStatus());
        assertEquals("invalid_client: **** is not valid", fetch.responseBody());
    }

    private static AuthConfig auth(String bodyType) {
        return new AuthConfig("partner-" + bodyType, "${auth.host}/token", "POST",
                Map.of("grant_type", "client_credentials", "client_secret", "${partner-secret}"),
                null, null, bodyType, "access_token", "expires_in", 30, null, null, null);
    }

    private Exchange response(int status, String body) {
        Exchange ex = new DefaultExchange(camel);
        ex.getMessage().setBody(body);
        ex.getMessage().setHeader(Exchange.HTTP_RESPONSE_CODE, status);
        return ex;
    }
}
