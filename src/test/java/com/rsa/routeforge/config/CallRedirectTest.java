package com.rsa.routeforge.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rsa.routeforge.audit.AuditPayloadSanitizer;
import com.rsa.routeforge.audit.RouteAuditWriter;
import com.rsa.routeforge.audit.StepCallAuditWriter;
import com.rsa.routeforge.auth.AuthTokenProvider;
import com.rsa.routeforge.crypto.CipherRegistry;
import com.rsa.routeforge.crypto.EncryptedEnvelope;
import com.rsa.routeforge.crypto.PayloadCipher;
import com.rsa.routeforge.error.ErrorEnvelopeFactory;
import com.rsa.routeforge.error.ExceptionTranslator;
import com.rsa.routeforge.openapi.OpenApiValidatorRegistry;
import com.rsa.routeforge.partner.PartnerResolverService;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** A call answered with a redirect (302, no body) is a normal answer: status and Location are kept and the route goes on. */
class CallRedirectTest {

    private static final String PROFILE = "partner-test";
    private final ObjectMapper mapper = new ObjectMapper();
    private DefaultCamelContext camelContext;
    private ApplicationContext beans;
    private ProducerTemplate producer;
    private OrchestrationEngine engine;

    @BeforeEach
    void setUp() {
        camelContext = new DefaultCamelContext();
        beans = mock(ApplicationContext.class);
        producer = mock(ProducerTemplate.class);
        AuditPayloadSanitizer sanitizer = mock(AuditPayloadSanitizer.class);
        when(sanitizer.sanitizeHeaders(any())).thenReturn("{}");
        engine = new OrchestrationEngine(new ExceptionTranslator(500), producer, beans, new JoltTransformer(), mapper,
                new EngineProperties(), new ErrorEnvelopeFactory(mapper), mock(EngineMetrics.class),
                mock(StepCallAuditWriter.class), mock(RouteAuditWriter.class), sanitizer,
                new CipherRegistry(List.of(new NoDecryptCipher())), mock(AuthTokenProvider.class),
                mock(ExecutorService.class), mock(PartnerResolverService.class), mock(OpenApiValidatorRegistry.class));
        // runs after the call: proves the route went on, and exposes what the call stored
        when(beans.getBean("next")).thenReturn((OrchestrationBusinessLogic) ctx -> ctx.put("out", Map.of("pay", ctx.get("pay"))));
    }

    @AfterEach
    void tearDown() {
        camelContext.stop();
    }

    @Test
    void redirectWithEmptyBodyIsStoredAndTheRouteGoesOn() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(redirect());

        JsonNode pay = body(run(call(null))).get("pay");

        assertEquals(302, pay.get("httpStatus").asInt(), pay.toString());
        assertEquals("https://partner.example/return?txn=T1", pay.get("location").asText());
    }

    @Test
    void redirectOnAnEncryptedCallIsNotDecrypted() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(redirect());

        Exchange ex = run(call(PROFILE));

        assertEquals(200, ex.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE), ex.getIn().getBody(String.class));
        JsonNode pay = body(ex).get("pay");
        assertEquals(302, pay.get("httpStatus").asInt());
        assertEquals("https://partner.example/return?txn=T1", pay.get("location").asText());
    }

    private Exchange redirect() {
        Exchange ex = new DefaultExchange(camelContext);
        ex.getMessage().setBody("");
        ex.getMessage().setHeader(Exchange.HTTP_RESPONSE_CODE, 302);
        ex.getMessage().setHeader("Location", "https://partner.example/return?txn=T1");
        return ex;
    }

    private Exchange run(OrchestrationStep call) {
        TransactionConfig cfg = new TransactionConfig("pay", "/test/pay", null, null,
                List.of(call, OrchestrationStep.businessLogic("next", "next")), "jolt-test/out-to-root.jolt.json",
                null, "POST", null, null, null, null, "none", null, null, null, null);
        Exchange ex = new DefaultExchange(camelContext);
        ex.getIn().setBody("{}");
        engine.execute(cfg, ex);
        return ex;
    }

    private static OrchestrationStep call(String encryptionProfile) {
        return new OrchestrationStep("payInit", "call", "http://partner/pay", "POST", null, null, "pay", null,
                null, null, null, null, null, null, null, null, null, null, encryptionProfile);
    }

    private JsonNode body(Exchange ex) throws Exception {
        return mapper.readTree(ex.getIn().getBody(String.class));
    }

    /** Encrypts requests; decrypting a response must not happen for a body-less redirect. */
    private static final class NoDecryptCipher implements PayloadCipher {
        @Override public String name() { return PROFILE; }
        @Override public EncryptedEnvelope encrypt(String plaintext) { throw new UnsupportedOperationException(); }
        @Override public String decrypt(EncryptedEnvelope envelope) { throw new UnsupportedOperationException(); }
        @Override public EncryptedEnvelope encryptByPartnerKey(String plaintext) { return new EncryptedEnvelope("x", "k1"); }
        @Override public String decryptByPartnerKey(EncryptedEnvelope envelope) { throw new AssertionError("decrypted an empty body"); }
        @Override public String decrypt(String data, String keyId) { throw new UnsupportedOperationException(); }
    }
}
