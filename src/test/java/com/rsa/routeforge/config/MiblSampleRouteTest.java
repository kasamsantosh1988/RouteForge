package com.rsa.routeforge.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rsa.routeforge.audit.AuditPayloadSanitizer;
import com.rsa.routeforge.audit.RouteAuditWriter;
import com.rsa.routeforge.audit.StepCallAuditWriter;
import com.rsa.routeforge.auth.AuthTokenProvider;
import com.rsa.routeforge.crypto.CipherRegistry;
import com.rsa.routeforge.error.ErrorEnvelopeFactory;
import com.rsa.routeforge.error.ExceptionTranslator;
import com.rsa.routeforge.openapi.OpenApiValidatorRegistry;
import com.rsa.routeforge.partner.PartnerResolverService;
import com.rsa.routeforge.validation.ConditionalRequiredValidator;
import com.rsa.routeforge.validation.RuleValidator;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Runs the MIBL generateQuote route (route JSON and JOLTs as shipped to PIE) end to end, D2C mocked. */
class MiblSampleRouteTest {

    private static final String SUFFIX = ". Please reach out to 'supporthub@royalsundaram.in' for any clarifications.";
    private final ObjectMapper mapper = new ObjectMapper();
    private DefaultCamelContext camelContext;
    private ApplicationContext beans;
    private ProducerTemplate producer;
    private OrchestrationEngine engine;
    private final AtomicReference<Map<String, Object>> finallyCtx = new AtomicReference<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        camelContext = new DefaultCamelContext();
        beans = mock(ApplicationContext.class);
        producer = mock(ProducerTemplate.class);
        AuditPayloadSanitizer sanitizer = mock(AuditPayloadSanitizer.class);
        when(sanitizer.sanitizeHeaders(any())).thenReturn("{}");
        engine = new OrchestrationEngine(new ExceptionTranslator(500), producer, beans, new JoltTransformer(), mapper,
                new EngineProperties(), new ErrorEnvelopeFactory(mapper), mock(EngineMetrics.class),
                mock(StepCallAuditWriter.class), mock(RouteAuditWriter.class), sanitizer,
                new CipherRegistry(List.of()), mock(AuthTokenProvider.class), mock(ExecutorService.class),
                mock(PartnerResolverService.class), mock(OpenApiValidatorRegistry.class));
        when(beans.getBean("ruleValidator")).thenReturn(new RuleValidator());
        when(beans.getBean("conditionalRequiredValidator")).thenReturn(new ConditionalRequiredValidator());
        when(beans.getBean("miblQuoteApiCheck")).thenReturn((OrchestrationBusinessLogic) ctx -> { });
        when(beans.getBean("miblMasterData")).thenReturn((OrchestrationBusinessLogic) ctx -> {
            String product = String.valueOf(((Map<String, Object>) ((Map<String, Object>) ctx.get("input")).get("Vehicle"))
                    .get("VehicleType")).toLowerCase();
            try {
                ctx.put("master", mapper.readValue(resource("master-" + product + ".json"), Map.class));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        when(beans.getBean("miblQuotePersist")).thenReturn((OrchestrationBusinessLogic) finallyCtx::set);
    }

    @AfterEach
    void tearDown() {
        camelContext.stop();
    }

    @Test
    void routeConfigIsValid() throws Exception {
        List<String> errors = new RouteConfigValidator(new JoltTransformer(), beans).validate(config(), "route.json");
        assertEquals(List.of(), errors);
    }

    @Test
    @SuppressWarnings("unchecked")
    void privateCarQuoteIsMappedBothWays() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(reply(resource("d2c-pcp-success.json")));

        Exchange ex = run(resource("request-pcp.json"));

        assertEquals(201, ex.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE));
        JsonNode body = body(ex);
        assertEquals(List.of("Quote", "TotalOD Premium", "TP Premium", "TotalPremiunAndGST"), names(body), body.toString());
        assertEquals("QVPC0000001", body.at("/Quote/InsQuoteNo").asText());
        assertEquals(1, body.at("/Quote/QuoteStatus").asInt());
        assertEquals("", body.at("/Quote/Remarks").asText());
        JsonNode tenure = body.at("/TotalOD Premium/ODPremTenureWise/0");
        assertEquals(8123, tenure.get("VehiclePremium").asLong());
        assertEquals(3.19, tenure.get("TariffRate").asDouble());
        List<String> codes = tenure.get("AddonsPremium").findValuesAsText("ADDONCODE");
        assertEquals(List.of("NIL", "TYC", "RSA", "LAC"), codes);
        assertEquals(3416, body.at("/TP Premium/TotalTP").asLong());
        assertEquals(9.0, body.at("/TotalPremiunAndGST/SGSTPer").asDouble());

        Map<String, Object> ctx = finallyCtx.get();
        assertNotNull(ctx, "finally step ran");
        Map<String, Object> call = (Map<String, Object>) ((Map<String, Object>) ctx.get("calls")).get("d2cQuotePCP");
        Map<String, Object> d2cRequest = (Map<String, Object>) call.get("request");
        assertEquals("test-api-key", ((Map<String, Object>) d2cRequest.get("authenticationDetails")).get("apikey"),
                d2cRequest.toString());
        assertNotNull(ctx.get("response"));
    }

    @Test
    void singleRoadsideAssistanceIsOneRow() throws Exception {
        ObjectNode req = (ObjectNode) mapper.readTree(resource("request-pcp.json"));
        com.fasterxml.jackson.databind.node.ArrayNode addons = mapper.createArrayNode();
        addons.addObject().put("AddonCode", "RSA");
        ((ObjectNode) req.get("Addons")).set("AddonsList", addons);
        when(producer.request(anyString(), any(Processor.class))).thenReturn(reply(resource("d2c-pcp-success.json")));

        JsonNode rows = body(run(req.toString())).at("/TotalOD Premium/ODPremTenureWise/0/AddonsPremium");

        assertEquals(1, rows.size(), rows.toString());
        assertEquals("RSA", rows.get(0).get("ADDONCODE").asText());
        assertEquals(150, rows.get(0).get("ADDON_PREM_AMT").asLong());
    }

    @Test
    void goodsCarryingQuoteIsMapped() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenReturn(reply(resource("d2c-gcv-success.json")));

        JsonNode body = body(run(resource("request-gcv.json")));

        assertEquals(List.of("Quote", "TotalOD Premium", "TP Premium", "TotalPremiunAndGST"), names(body), body.toString());
        assertEquals("QVGCV01", body.at("/Quote/InsQuoteNo").asText());
        assertEquals(7567, body.at("/TP Premium/TotalTP").asLong());
        assertEquals(18.0, body.at("/TotalPremiunAndGST/IGSTPer").asDouble());
        assertEquals(12.0, body.at("/TotalPremiunAndGST/TPIGSTPer").asDouble());
    }

    @Test
    void d2cBusinessErrorIsRetriedAndAnswered() throws Exception {
        String failing = "{\"status\":{\"statusCode\":\"E-0001\",\"message\":\"UNABLE TO PROCESS REQUEST\"}}";
        when(producer.request(anyString(), any(Processor.class))).thenReturn(reply(failing), reply(failing), reply(failing));

        Exchange ex = run(resource("request-pcp.json"));

        verify(producer, times(3)).request(anyString(), any(Processor.class));
        assertEquals(201, ex.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE));
        JsonNode body = body(ex);
        assertEquals(0, body.at("/Quote/QuoteStatus").asInt());
        assertEquals("UNABLE TO PROCESS REQUEST" + SUFFIX, body.at("/Quote/Remarks").asText());
        assertEquals("TESTQ0001", body.at("/Quote/VISoFQuoteReqNo").asText());
        assertNotNull(finallyCtx.get().get("error"));
    }

    @Test
    void goodsCarryingBusinessErrorUsesTheWireStatusBlock() throws Exception {
        String failing = "{\"Status\":{\"StatusCode\":\"E-0005\",\"Message\":\"Premium Calculated Failed\"}}";
        when(producer.request(anyString(), any(Processor.class))).thenReturn(reply(failing), reply(failing), reply(failing));

        JsonNode body = body(run(resource("request-gcv.json")));

        verify(producer, times(3)).request(anyString(), any(Processor.class));
        assertEquals("Premium Calculated Failed" + SUFFIX, body.at("/Quote/Remarks").asText());
    }

    @Test
    void d2cNotReachableIsRetriedAndAnswered() throws Exception {
        when(producer.request(anyString(), any(Processor.class))).thenThrow(new RuntimeException("connection reset"));

        JsonNode body = body(run(resource("request-pcp.json")));

        verify(producer, times(3)).request(anyString(), any(Processor.class));
        assertEquals("Failed to process the Quote Request" + SUFFIX, body.at("/Quote/Remarks").asText());
    }

    @Test
    void missingMandatoryFieldsAreListed() throws Exception {
        ObjectNode req = (ObjectNode) mapper.readTree(resource("request-pcp.json"));
        ((ObjectNode) req.get("Quote")).remove("VISoFQuoteReqTime");
        ((ObjectNode) req.get("Previous Policy")).put("isBreakin", "");
        ((ObjectNode) req.get("Vehicle")).remove("CC");

        JsonNode body = body(run(req.toString()));

        verifyNoInteractions(producer);
        assertEquals("Mandatory Fields: VISoFQuoteReqTime,IsBreakin,CC" + SUFFIX, body.at("/Quote/Remarks").asText());
    }

    @Test
    void firstFailingRuleIsAnswered() throws Exception {
        ObjectNode req = (ObjectNode) mapper.readTree(resource("request-pcp.json"));
        ((ObjectNode) req.get("Liability")).put("NoOfPaidDriverLL", "3");
        req.remove("Dealer");

        JsonNode body = body(run(req.toString()));

        assertEquals("Legal Liability to Paid Driver can't be more than 2" + SUFFIX, body.at("/Quote/Remarks").asText());
    }

    @Test
    void d2cWithoutDataAnswersFailed() throws Exception {
        when(producer.request(anyString(), any(Processor.class)))
                .thenReturn(reply("{\"status\":{\"statusCode\":\"S-0002\",\"message\":\"ok\"}}"));

        JsonNode body = body(run(resource("request-pcp.json")));

        assertEquals("Failed" + SUFFIX, body.at("/Quote/Remarks").asText());
        assertEquals(0, body.at("/Quote/QuoteStatus").asInt());
    }

    // ------------------------------------------------------------------ helpers

    private TransactionConfig config() throws Exception {
        String json = resource("route.json").replaceAll("\\$\\{mibl\\.d2c\\.([a-z]+)-quote-url}", "http://d2c/$1");
        return mapper.readValue(json, TransactionConfig.class);
    }

    private Exchange run(String body) throws Exception {
        Exchange ex = new DefaultExchange(camelContext);
        ex.getIn().setBody(body);
        engine.execute(config(), ex);
        return ex;
    }

    private Exchange reply(String json) {
        Exchange ex = new DefaultExchange(camelContext);
        ex.getMessage().setBody(json);
        ex.getMessage().setHeader(Exchange.HTTP_RESPONSE_CODE, 200);
        return ex;
    }

    private JsonNode body(Exchange ex) throws Exception {
        return mapper.readTree(ex.getIn().getBody(String.class));
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String resource(String name) throws Exception {
        try (InputStream in = MiblSampleRouteTest.class.getClassLoader().getResourceAsStream("mibl-sample/" + name)) {
            assertNotNull(in, name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
