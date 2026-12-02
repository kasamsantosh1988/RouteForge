package com.rsa.routeforge.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class RouteResponseConfigTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void newRouteKeysAreReadFromJson() throws Exception {
        String json = """
                {"routeId":"r","path":"/r","httpMethod":"POST",
                 "responseEnvelope":"none","responseHttpStatus":201,
                 "errorResponseJoltSpec":"e.json",
                 "errorResponseJoltSpecRules":[{"condition":"error['step'] == 'v'","joltSpec":"m.json"}],
                 "finallySteps":[{"id":"save","type":"businessLogic","beanRef":"persist"}],
                 "steps":[{"id":"c","type":"call","uri":"http://x","record":true,
                           "retry":{"maxAttempts":3,"when":"['a'] == 1","onError":true,"delayMs":100}}]}
                """;
        TransactionConfig cfg = mapper.readValue(json, TransactionConfig.class);

        assertTrue(cfg.isRawResponse());
        assertEquals(201, cfg.responseHttpStatus());
        assertTrue(cfg.hasErrorResponseJolt());
        assertEquals("m.json", cfg.errorResponseJoltSpecRules().get(0).joltSpec());
        assertEquals("persist", cfg.finallySteps().get(0).beanRef());
        OrchestrationStep call = cfg.steps().get(0);
        assertEquals(3, call.retry().attempts());
        assertTrue(call.retry().retriesOnError());
        assertTrue(call.record());
        assertFalse(mapper.readTree(mapper.writeValueAsString(cfg)).has("rawResponse"));
    }

    @Test
    void withStepsKeepsTheResponseControls() {
        TransactionConfig cfg = new TransactionConfig("r", "/r", null, null, List.of(), null, null, "POST",
                null, null, null, null, "none", 201, "e.json", null, List.of());
        TransactionConfig copy = cfg.withSteps(List.of(), List.of(), null);
        assertEquals("none", copy.responseEnvelope());
        assertEquals(201, copy.responseHttpStatus());
        assertEquals("e.json", copy.errorResponseJoltSpec());
    }

    @Test
    void validatorRejectsBadResponseControls() {
        RouteConfigValidator validator = new RouteConfigValidator(new JoltTransformer(), mock(ApplicationContext.class));
        OrchestrationStep businessWithRetry = new OrchestrationStep("b", "businessLogic", null, null, null, null,
                null, null, "x", null, null, null, null, null, null, null, null, null, null,
                new RetryConfig(3, null, true, null), null);
        TransactionConfig cfg = new TransactionConfig("r", "/r", null, null, List.of(businessWithRetry), null, null,
                "POST", null, null, null, null, "bare", 42, null, null, null);

        List<String> errors = validator.validate(cfg, "r.json");

        assertTrue(errors.stream().anyMatch(e -> e.contains("unknown responseEnvelope 'bare'")), errors.toString());
        assertTrue(errors.stream().anyMatch(e -> e.contains("responseHttpStatus must be between")), errors.toString());
        assertTrue(errors.stream().anyMatch(e -> e.contains("retry and record apply to call steps only")), errors.toString());
    }
}
