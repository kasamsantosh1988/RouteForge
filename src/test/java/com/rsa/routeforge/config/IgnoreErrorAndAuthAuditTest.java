package com.rsa.routeforge.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rsa.routeforge.audit.AuditPayloadSanitizer;
import com.rsa.routeforge.audit.RouteAuditWriter;
import com.rsa.routeforge.audit.StepCallAuditRecord;
import com.rsa.routeforge.audit.StepCallAuditWriter;
import com.rsa.routeforge.auth.AuthConfig;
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
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** ignoreError on steps, and the step-call audit row for a step's token request. */
class IgnoreErrorAndAuthAuditTest {

    private static final AuthConfig AUTH = new AuthConfig("partner-auth", "https://auth.example.com/token", "POST",
            Map.of("grant_type", "client_credentials"), null, null, "form", "access_token", "expires_in",
            30, null, null, null);

    private final ObjectMapper mapper = new ObjectMapper();
    private DefaultCamelContext camelContext;
    private ApplicationContext beans;
    private ProducerTemplate producer;
    private AuthTokenProvider tokens;
    private StepCallAuditWriter stepAudit;
    private OrchestrationEngine engine;

    @BeforeEach
    void setUp() {
        camelContext = new DefaultCamelContext();
        beans = mock(ApplicationContext.class);
        producer = mock(ProducerTemplate.class);
        tokens = mock(AuthTokenProvider.class);
        stepAudit = mock(StepCallAuditWriter.class);
        AuditPayloadSanitizer sanitizer = mock(AuditPayloadSanitizer.class);
        when(sanitizer.sanitizeHeaders(any())).thenReturn("{}");
        engine = new OrchestrationEngine(new ExceptionTranslator(500), producer, beans, new JoltTransformer(), mapper,
                new EngineProperties(), new ErrorEnvelopeFactory(mapper), mock(EngineMetrics.class),
                stepAudit, mock(RouteAuditWriter.class), sanitizer,
                new CipherRegistry(List.of()), tokens,
                mock(ExecutorService.class), mock(PartnerResolverService.class), mock(OpenApiValidatorRegistry.class));
        when(beans.getBean("after")).thenReturn((OrchestrationBusinessLogic) ctx -> ctx.put("afterRan", true));
        when(beans.getBean("onFailure")).thenReturn((OrchestrationBusinessLogic) ctx -> ctx.put("handled", true));
    }

    @AfterEach
    void tearDown() {
        camelContext.stop();
    }

    // ---- ignoreError ------------------------------------------------------

    @Test
    void failedCallWithIgnoreErrorIsStoredAndTheRouteGoesOn() throws Exception {
        when(producer.request(anyString(), any(Processor.class)))
                .thenReturn(response(500, "{\"errCode\":\"E42\",\"errMsg\":\"policy locked\"}"));

        JsonNode body = run(call(true, null), OrchestrationStep.businessLogic("after", "after"));

        assertEquals("200", body.at("/status_code").asText(), body.toString());
        JsonNode failure = body.at("/data/callPartner");
        assertFalse(failure.get("success").asBoolean());
        assertEquals("DOWNSTREAM_ERROR", failure.get("errorCode").asText());
        assertEquals(500, failure.get("httpStatus").asInt());
        assertEquals("E42", failure.at("/response/errCode").asText());
        assertTrue(body.at("/data/afterRan").asBoolean(), "the next step still runs");
    }

    @Test
    void failedCallWithoutIgnoreErrorStillFailsTheRoute() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(response(500, "{}"));

        JsonNode body = run(call(null, null), OrchestrationStep.businessLogic("after", "after"));

        assertEquals("DOWNSTREAM_ERROR", body.at("/error/code").asText(), body.toString());
        assertTrue(body.at("/data/afterRan").isMissingNode() || body.at("/data").isNull());
    }

    @Test
    void conditionCanBranchOnTheFailure() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(response(404, "{}"));

        JsonNode body = run(call(true, null), OrchestrationStep.conditional("check", "callPartner['success'] == false",
                List.of(OrchestrationStep.businessLogic("onFailure", "onFailure")), null));

        assertTrue(body.at("/data/handled").asBoolean(), body.toString());
    }

    @Test
    void sameConditionIsFalseWhenTheCallSucceeds() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(response(200, "{\"policyNo\":\"P1\"}"));

        JsonNode body = run(call(true, null), OrchestrationStep.conditional("check", "callPartner['success'] == false",
                List.of(OrchestrationStep.businessLogic("onFailure", "onFailure")), null));

        assertEquals("P1", body.at("/data/callPartner/policyNo").asText(), body.toString());
        assertTrue(body.at("/data/handled").isMissingNode());
    }

    @Test
    void ignoreErrorWorksOnOtherStepTypes() throws Exception {
        when(beans.getBean("broken")).thenReturn((OrchestrationBusinessLogic) ctx -> {
            throw new OrchestrationException("LOOKUP_FAILED", "no such policy", 404);
        });
        OrchestrationStep broken = new OrchestrationStep("lookup", "businessLogic", null, null, null, null, null, null,
                "broken", null, null, null, null, null, null, null, null, null, null, true);

        JsonNode body = run(broken, OrchestrationStep.businessLogic("after", "after"));

        assertEquals("LOOKUP_FAILED", body.at("/data/lookup/errorCode").asText(), body.toString());
        assertEquals("no such policy", body.at("/data/lookup/errorMessage").asText());
        assertTrue(body.at("/data/afterRan").asBoolean());
    }

    // ---- auth audit -------------------------------------------------------

    @Test
    void tokenRequestIsAuditedAsItsOwnStepRow() throws Exception {
        tokenAnswers(new AuthTokenProvider.TokenFetch("https://auth.example.com/token", "POST",
                "grant_type=client_credentials&client_secret=****", "{\"access_token\":\"****\"}", 200, true, 12), "tok");
        when(producer.request(anyString(), any(Processor.class))).thenReturn(response(200, "{\"ok\":true}"));

        run(call(null, AUTH));

        List<StepCallAuditRecord> rows = auditRows();
        assertEquals(List.of("callPartner:auth", "callPartner"), rows.stream().map(StepCallAuditRecord::getStepId).toList());
        StepCallAuditRecord auth = rows.get(0);
        assertEquals("https://auth.example.com/token", auth.getUri());
        assertEquals(200, auth.getHttpStatus());
        assertEquals(StepCallAuditRecord.OUTCOME_SUCCESS, auth.getOutcome());
        assertEquals("grant_type=client_credentials&client_secret=****", auth.getRequestBody());
        assertEquals(auth.getAuditId(), rows.get(1).getAuditId());
    }

    @Test
    void failedTokenRequestIsAuditedAndCanBeIgnored() throws Exception {
        doAnswer(inv -> {
            Consumer<AuthTokenProvider.TokenFetch> report = inv.getArgument(1);
            report.accept(new AuthTokenProvider.TokenFetch("https://auth.example.com/token", "POST", "x", "denied",
                    401, false, 5));
            throw new OrchestrationException("DOWNSTREAM_INVALID_RESPONSE", "status 401", 502);
        }).when(tokens).getToken(any(AuthConfig.class), any());

        JsonNode body = run(call(true, AUTH), OrchestrationStep.businessLogic("after", "after"));

        verify(producer, never()).request(anyString(), any(Processor.class));
        assertEquals("AUTH_FAILURE", body.at("/data/callPartner/errorCode").asText(), body.toString());
        assertTrue(body.at("/data/afterRan").asBoolean());
        List<StepCallAuditRecord> rows = auditRows();
        assertEquals("callPartner:auth", rows.get(0).getStepId());
        assertEquals(StepCallAuditRecord.OUTCOME_FAILURE, rows.get(0).getOutcome());
        assertEquals(401, rows.get(0).getHttpStatus());
        assertEquals("callPartner", rows.get(1).getStepId());
        assertEquals(StepCallAuditRecord.OUTCOME_FAILURE, rows.get(1).getOutcome());
    }

    @Test
    void cachedTokenWritesNoAuthRow() throws Exception {
        when(tokens.getToken(any(AuthConfig.class), any())).thenReturn("tok");   // no report: nothing was sent
        when(producer.request(anyString(), any(Processor.class))).thenReturn(response(200, "{}"));

        run(call(null, AUTH));

        assertEquals(List.of("callPartner"), auditRows().stream().map(StepCallAuditRecord::getStepId).toList());
    }

    @Test
    void failedCallAuditKeepsThePartnersStatusAndBody() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(response(503, "{\"msg\":\"down\"}"));

        run(call(null, null));

        StepCallAuditRecord row = auditRows().get(0);
        assertEquals(503, row.getHttpStatus());
        assertEquals("{\"msg\":\"down\"}", row.getResponseBody());
        assertEquals(StepCallAuditRecord.OUTCOME_FAILURE, row.getOutcome());
    }

    // ---- helpers ----------------------------------------------------------

    private static OrchestrationStep call(Boolean ignoreError, AuthConfig auth) {
        return new OrchestrationStep("callPartner", "call", "https://partner.example.com/api", "POST", null, null,
                null, null, null, null, null, null, null, null, null, null, null, auth, null, ignoreError);
    }

    private void tokenAnswers(AuthTokenProvider.TokenFetch fetch, String token) {
        doAnswer(inv -> {
            Consumer<AuthTokenProvider.TokenFetch> report = inv.getArgument(1);
            report.accept(fetch);
            return token;
        }).when(tokens).getToken(any(AuthConfig.class), any());
    }

    private List<StepCallAuditRecord> auditRows() {
        ArgumentCaptor<StepCallAuditRecord> rows = ArgumentCaptor.forClass(StepCallAuditRecord.class);
        verify(stepAudit, atLeastOnce()).write(rows.capture());
        return rows.getAllValues();
    }

    private JsonNode run(OrchestrationStep... steps) throws Exception {
        TransactionConfig cfg = new TransactionConfig("ignore-error", "/test/ignore", null, null,
                List.of(steps), null, null, "POST", null, null);
        Exchange ex = new DefaultExchange(camelContext);
        ex.getIn().setBody("{\"id\":\"1\"}");
        engine.execute(cfg, ex);
        return mapper.readTree(ex.getIn().getBody(String.class));
    }

    private Exchange response(int status, String body) {
        Exchange ex = new DefaultExchange(camelContext);
        ex.getMessage().setBody(body);
        ex.getMessage().setHeader(Exchange.HTTP_RESPONSE_CODE, status);
        return ex;
    }
}
