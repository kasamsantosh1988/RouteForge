package com.rsa.routeforge.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rsa.routeforge.audit.AuditPayloadSanitizer;
import com.rsa.routeforge.audit.RouteAuditWriter;
import com.rsa.routeforge.audit.StepCallAuditWriter;
import com.rsa.routeforge.auth.AuthTokenProvider;
import com.rsa.routeforge.crypto.CipherRegistry;
import com.rsa.routeforge.error.ErrorEnvelopeFactory;
import com.rsa.routeforge.error.ExceptionTranslator;
import com.rsa.routeforge.error.OrchestrationException;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Route response controls: {@code responseEnvelope}, {@code responseHttpStatus}, error response
 * JOLTs, {@code finallySteps}, and call {@code retry} / {@code record}.
 */
class RouteResponseControlTest {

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
        engine = new OrchestrationEngine(
                new ExceptionTranslator(500),
                producer,
                beans,
                new JoltTransformer(),
                mapper,
                new EngineProperties(),
                new ErrorEnvelopeFactory(mapper),
                mock(EngineMetrics.class),
                mock(StepCallAuditWriter.class),
                mock(RouteAuditWriter.class),
                sanitizer,
                new CipherRegistry(List.of()),
                mock(AuthTokenProvider.class),
                mock(ExecutorService.class),
                mock(PartnerResolverService.class),
                mock(OpenApiValidatorRegistry.class));
    }

    @AfterEach
    void tearDown() {
        camelContext.stop();
    }

    // ------------------------------------------------------------------ response envelope and status

    @Test
    void rawResponseIsTheJoltOutputWithTheRouteStatus() throws Exception {
        bean("setOut", ctx -> ctx.put("out", Map.of("Quote", Map.of("QuoteStatus", 1))));
        TransactionConfig cfg = route(List.of(OrchestrationStep.businessLogic("s1", "setOut")),
                "none", 201, null, null, null);

        Exchange ex = run(cfg, "{}");

        assertEquals(201, ex.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE));
        assertEquals(200, ex.getIn().getHeader("X-Engine-Status"));
        JsonNode body = body(ex);
        assertEquals(List.of("Quote"), names(body));
        assertEquals(1, body.get("Quote").get("QuoteStatus").asInt());
    }

    @Test
    void standardEnvelopeIsUnchangedWhenTheRouteSetsNothing() throws Exception {
        bean("setOut", ctx -> ctx.put("out", Map.of("a", 1)));
        TransactionConfig cfg = route(List.of(OrchestrationStep.businessLogic("s1", "setOut")),
                null, null, null, null, null);

        Exchange ex = run(cfg, "{}");

        assertEquals(200, ex.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE));
        assertEquals(List.of("uuid", "status_code", "error", "data"), names(body(ex)));
    }

    // ------------------------------------------------------------------ error response JOLT

    @Test
    void stepFailureUsesTheErrorJoltWithTheRouteStatus() throws Exception {
        bean("fails", ctx -> { throw new OrchestrationException("MASTER_DATA", "Please maintain the Master Data", 400); });
        TransactionConfig cfg = route(List.of(OrchestrationStep.businessLogic("masterData", "fails")),
                "none", 201, "jolt-test/error-generic.jolt.json", null, null);

        Exchange ex = run(cfg, "{}");

        assertEquals(201, ex.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE));
        assertEquals(400, ex.getIn().getHeader("X-Engine-Status"));
        JsonNode body = body(ex);
        assertEquals("Please maintain the Master Data", body.get("Remarks").asText());
        assertEquals("masterData", body.get("Step").asText());
        assertEquals("MASTER_DATA", body.get("Code").asText());
        assertEquals("0", body.get("Status").asText());
    }

    @Test
    void errorRuleOnTheFailedStepPicksItsJoltAndSeesEveryValidationMessage() throws Exception {
        OrchestrationStep validate = new OrchestrationStep("validateMandatory", "validation", null, null, null,
                null, null, null, null, null, null, null, null, List.of("input.A", "input.B", "input.C"),
                null, null, null, null, null);
        TransactionConfig cfg = route(List.of(validate), "none", null, "jolt-test/error-generic.jolt.json",
                List.of(new ConditionalJoltSpec("error['step'] == 'validateMandatory'", "jolt-test/error-mandatory.jolt.json")),
                null);

        Exchange ex = run(cfg, "{\"B\":\"x\"}");

        assertEquals("Mandatory Fields: A is required,C is required", body(ex).get("Remarks").asText());
    }

    @Test
    void withoutAnErrorJoltTheStandardErrorEnvelopeIsSent() throws Exception {
        bean("fails", ctx -> { throw new OrchestrationException("X", "nope", 400); });
        TransactionConfig cfg = route(List.of(OrchestrationStep.businessLogic("s1", "fails")),
                "none", null, null, null, null);

        Exchange ex = run(cfg, "{}");

        assertEquals("X", body(ex).get("error").get("code").asText());
    }

    // ------------------------------------------------------------------ finally steps

    @Test
    void finallyStepsSeeTheResponseOnSuccess() throws Exception {
        List<Object> seen = new ArrayList<>();
        bean("setOut", ctx -> ctx.put("out", Map.of("a", 1)));
        bean("persist", ctx -> { seen.add(ctx.get("response")); seen.add(ctx.get("error")); });
        TransactionConfig cfg = route(List.of(OrchestrationStep.businessLogic("s1", "setOut")),
                "none", null, null, null, List.of(OrchestrationStep.businessLogic("save", "persist")));

        run(cfg, "{}");

        assertEquals(Map.of("a", 1), mapper.convertValue(seen.get(0), Map.class));
        assertNull(seen.get(1));
    }

    @Test
    @SuppressWarnings("unchecked")
    void finallyStepsSeeTheErrorAndTheErrorBodyOnFailure() throws Exception {
        List<Object> seen = new ArrayList<>();
        bean("fails", ctx -> { throw new OrchestrationException("X", "nope", 400); });
        bean("persist", ctx -> { seen.add(ctx.get("response")); seen.add(ctx.get("error")); });
        TransactionConfig cfg = route(List.of(OrchestrationStep.businessLogic("s1", "fails")),
                "none", null, "jolt-test/error-generic.jolt.json", null,
                List.of(OrchestrationStep.businessLogic("save", "persist")));

        run(cfg, "{}");

        assertEquals("nope", ((Map<String, Object>) seen.get(0)).get("Remarks"));
        assertEquals("s1", ((Map<String, Object>) seen.get(1)).get("step"));
    }

    @Test
    void aFailingFinallyStepDoesNotChangeTheResponse() throws Exception {
        bean("setOut", ctx -> ctx.put("out", Map.of("a", 1)));
        bean("broken", ctx -> { throw new IllegalStateException("db down"); });
        TransactionConfig cfg = route(List.of(OrchestrationStep.businessLogic("s1", "setOut")),
                "none", null, null, null, List.of(OrchestrationStep.businessLogic("save", "broken")));

        Exchange ex = run(cfg, "{}");

        assertEquals(1, body(ex).get("a").asInt());
        assertEquals(200, ex.getIn().getHeader("X-Engine-Status"));
    }

    // ------------------------------------------------------------------ retry and record

    @Test
    @SuppressWarnings("unchecked")
    void callIsRepeatedWhileTheRetryConditionHoldsAndRecorded() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(
                reply("{\"status\":{\"statusCode\":\"E-1\",\"message\":\"UNABLE TO PROCESS REQUEST\"}}"),
                reply("{\"status\":{\"statusCode\":\"S-0002\",\"message\":\"ok\"},\"data\":{\"quoteId\":\"Q1\"}}"));
        bean("copy", ctx -> ctx.put("out", Map.of("calls", ctx.get("calls"), "quoteId",
                ((Map<String, Object>) ((Map<String, Object>) ctx.get("d2c")).get("data")).get("quoteId"))));
        OrchestrationStep call = call(new RetryConfig(3,
                "['status']['message'] == 'UNABLE TO PROCESS REQUEST'", true, null));
        TransactionConfig cfg = route(List.of(call, OrchestrationStep.businessLogic("s2", "copy")),
                "none", null, null, null, null);

        Exchange ex = run(cfg, "{\"x\":1}");

        verify(producer, times(2)).request(anyString(), any(Processor.class));
        JsonNode body = body(ex);
        assertEquals("Q1", body.get("quoteId").asText());
        assertEquals(2, body.get("calls").get("d2cQuote").get("attempts").asInt());
        assertEquals(1, body.get("calls").get("d2cQuote").get("request").get("x").asInt());
    }

    @Test
    void callIsRepeatedAfterAFailureWhenOnErrorIsSet() throws Exception {
        when(producer.request(anyString(), any(Processor.class)))
                .thenThrow(new RuntimeException("connection reset"))
                .thenReturn(reply("{\"status\":{\"statusCode\":\"S-0002\"}}"));
        TransactionConfig cfg = route(List.of(call(new RetryConfig(3, null, true, null))),
                "none", null, null, null, null);

        Exchange ex = run(cfg, "{}");

        verify(producer, times(2)).request(anyString(), any(Processor.class));
        assertEquals(200, ex.getIn().getHeader("X-Engine-Status"));
    }

    @Test
    void errorCheckSeesTheLastAttemptWhenRetriesRunOut() throws Exception {
        String failing = "{\"status\":{\"statusCode\":\"E-1\",\"message\":\"UNABLE TO PROCESS REQUEST\"}}";
        when(producer.request(anyString(), any(Processor.class)))
                .thenReturn(reply(failing), reply(failing), reply(failing));
        OrchestrationStep call = withErrorCheck(call(new RetryConfig(3,
                "['status']['message'] == 'UNABLE TO PROCESS REQUEST'", true, null)));
        TransactionConfig cfg = route(List.of(call), "none", null, "jolt-test/error-generic.jolt.json", null, null);

        Exchange ex = run(cfg, "{}");

        verify(producer, times(3)).request(anyString(), any(Processor.class));
        assertEquals("UNABLE TO PROCESS REQUEST", body(ex).get("Remarks").asText());
    }

    // ------------------------------------------------------------------ helpers

    private void bean(String name, OrchestrationBusinessLogic logic) {
        when(beans.getBean(name)).thenReturn(logic);
    }

    private Exchange run(TransactionConfig cfg, String body) {
        Exchange ex = new DefaultExchange(camelContext);
        ex.getIn().setBody(body);
        engine.execute(cfg, ex);
        return ex;
    }

    private Exchange reply(String json) {
        Exchange ex = new DefaultExchange(camelContext);
        ex.getMessage().setBody(json);
        ex.getMessage().setHeader(Exchange.HTTP_RESPONSE_CODE, 200);
        return ex;
    }

    private static OrchestrationStep call(RetryConfig retry) {
        return new OrchestrationStep("d2cQuote", "call", "http://d2c/quote", "POST", null, null, "d2c", null,
                null, null, null, null, null, null, null, null, null, null, null, retry, true);
    }

    private static OrchestrationStep withErrorCheck(OrchestrationStep s) {
        return new OrchestrationStep(s.id(), s.type(), s.uri(), s.method(), null, null, s.responseVariable(), null,
                null, null, null, null, null, null,
                new ErrorCheckConfig("['status']['statusCode'] != 'S-0002'", "status.statusCode", "status.message", null, 200),
                null, null, null, null, s.retry(), s.record());
    }

    private static TransactionConfig route(List<OrchestrationStep> steps, String envelope, Integer status,
                                           String errorSpec, List<ConditionalJoltSpec> errorRules,
                                           List<OrchestrationStep> finallySteps) {
        return new TransactionConfig("quote", "/test/quote", null, null, steps, "jolt-test/out-to-root.jolt.json",
                null, "POST", null, null, null, null, envelope, status, errorSpec, errorRules, finallySteps);
    }

    private JsonNode body(Exchange ex) throws Exception {
        return mapper.readTree(ex.getIn().getBody(String.class));
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
