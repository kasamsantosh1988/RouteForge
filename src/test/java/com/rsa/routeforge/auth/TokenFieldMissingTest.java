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
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class TokenFieldMissingTest {
    @Test
    void messageNamesStatusAndFieldsButNoValues() {
        DefaultCamelContext camel = new DefaultCamelContext();
        ProducerTemplate producer = mock(ProducerTemplate.class);
        Exchange res = new DefaultExchange(camel);
        res.getMessage().setBody("{\"status_code\":\"401\",\"error\":{\"code\":\"E1\",\"message\":\"secret-ish text\"},\"data\":null}");
        res.getMessage().setHeader(Exchange.HTTP_RESPONSE_CODE, 200);
        when(producer.request(anyString(), any(Processor.class))).thenReturn(res);
        AuthTokenProvider p = new AuthTokenProvider(mock(SecretStoreClient.class), producer, new ObjectMapper(),
                new ExceptionTranslator(500));
        ReflectionTestUtils.setField(p, "env", new MockEnvironment().withProperty("bs.oauth.url", "https://auth.example.com/oauth"));
        AuthConfig auth = new AuthConfig("bimaSugamOAuth", "${bs.oauth.url}", "POST", Map.of("grant_type", "x"),
                null, null, "json", "data.access_token", "expires_in", 30, null, null, null);
        OrchestrationException e = assertThrows(OrchestrationException.class, () -> p.getToken(auth));
        String detail = e.internalDetail();
        assertTrue(detail.contains("HTTP 200, response fields: status_code, error{code, message}, data)"), detail);
        assertFalse(detail.contains("secret-ish"), detail);
        camel.stop();
    }
}
